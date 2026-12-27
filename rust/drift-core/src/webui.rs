use crate::error::{DriftError, Result};
use crate::metainfo::FilePriority;
use crate::session::Session;
use base64::Engine;
use hmac::Hmac;
use parking_lot::Mutex;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::oneshot;

const MAX_FAILED_ATTEMPTS: u32 = 5;
const LOCKOUT_SECS: u64 = 300;
const SESSION_TTL_SECS: u64 = 3600;
const PBKDF2_ITERS: u32 = 100_000;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebUiSettings {
    pub enabled: bool,
    pub bind_addr: String,
    pub port: u16,
    pub username: String,
    /// Password hash encoded as `pbkdf2$<salt_hex>$<hash_hex>`.
    pub password_hash: String,
}

impl Default for WebUiSettings {
    fn default() -> Self {
        Self {
            enabled: false,
            bind_addr: "0.0.0.0".into(),
            port: 8080,
            username: "admin".into(),
            password_hash: String::new(),
        }
    }
}

/// Hash a password with PBKDF2-HMAC-SHA256 + 16-byte random salt.
pub fn hash_password(password: &str) -> String {
    let mut salt = [0u8; 16];
    OsRng.fill_bytes(&mut salt);
    let mut derived = [0u8; 32];
    pbkdf2::pbkdf2::<Hmac<Sha256>>(password.as_bytes(), &salt, PBKDF2_ITERS, &mut derived)
        .expect("PBKDF2 key derivation");
    format!("pbkdf2${}${}", hex::encode(salt), hex::encode(derived))
}

/// Constant-time PBKDF2 password verification.
pub fn verify_password(password: &str, stored: &str) -> bool {
    let parts: Vec<&str> = stored.split('$').collect();
    if parts.len() != 3 || parts[0] != "pbkdf2" {
        return false;
    }
    let Ok(salt) = hex::decode(parts[1]) else {
        return false;
    };
    let Ok(expected) = hex::decode(parts[2]) else {
        return false;
    };
    let mut derived = vec![0u8; expected.len()];
    if pbkdf2::pbkdf2::<Hmac<Sha256>>(password.as_bytes(), &salt, PBKDF2_ITERS, &mut derived)
        .is_err()
    {
        return false;
    }
    derived.ct_eq(&expected).into()
}

struct AuthState {
    failures: HashMap<IpAddr, (u32, Instant)>,
    locked_until: HashMap<IpAddr, Instant>,
    sessions: HashMap<String, Instant>,
}

impl AuthState {
    fn new() -> Self {
        Self {
            failures: HashMap::new(),
            locked_until: HashMap::new(),
            sessions: HashMap::new(),
        }
    }

    fn is_locked(&mut self, ip: IpAddr) -> bool {
        if let Some(&until) = self.locked_until.get(&ip) {
            if Instant::now() < until {
                return true;
            }
            self.locked_until.remove(&ip);
            self.failures.remove(&ip);
        }
        false
    }

    fn record_failure(&mut self, ip: IpAddr) {
        let now = Instant::now();
        let entry = self.failures.entry(ip).or_insert((0, now));
        if now.duration_since(entry.1) > Duration::from_secs(LOCKOUT_SECS) {
            *entry = (0, now);
        }
        entry.0 += 1;
        if entry.0 >= MAX_FAILED_ATTEMPTS {
            self.locked_until
                .insert(ip, now + Duration::from_secs(LOCKOUT_SECS));
        }
    }

    fn record_success(&mut self, ip: IpAddr) -> String {
        self.failures.remove(&ip);
        self.locked_until.remove(&ip);
        let mut raw = [0u8; 24];
        OsRng.fill_bytes(&mut raw);
        let token = hex::encode(raw);
        self.sessions
            .insert(token.clone(), Instant::now() + Duration::from_secs(SESSION_TTL_SECS));
        token
    }

    fn valid_session(&mut self, token: &str) -> bool {
        let now = Instant::now();
        self.sessions.retain(|_, &mut exp| exp > now);
        if let Some(exp) = self.sessions.get_mut(token) {
            *exp = now + Duration::from_secs(SESSION_TTL_SECS);
            return true;
        }
        false
    }

    fn logout(&mut self, token: &str) {
        self.sessions.remove(token);
    }
}

pub struct WebUiServer {
    pub bound_port: u16,
    shutdown_tx: Option<oneshot::Sender<()>>,
}

impl WebUiServer {
    pub async fn start(session: Arc<Session>, settings: WebUiSettings) -> Result<Self> {
        if settings.username.trim().is_empty() || settings.password_hash.is_empty() {
            return Err(DriftError::InvalidArgument(
                "WebUI requires a non-empty username and password".into(),
            ));
        }
        let addr = format!("{}:{}", settings.bind_addr, settings.port);
        let listener = TcpListener::bind(&addr)
            .await
            .map_err(|e| DriftError::Network(format!("WebUI bind failed: {e}")))?;
        let bound_port = listener.local_addr()?.port();
        let auth = Arc::new(Mutex::new(AuthState::new()));
        let (tx, mut rx) = oneshot::channel::<()>();

        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut rx => break,
                    res = listener.accept() => {
                        let Ok((stream, peer_addr)) = res else {
                            continue;
                        };
                        let sess = session.clone();
                        let auth_c = auth.clone();
                        let cfg = settings.clone();
                        tokio::spawn(async move {
                            let _ = handle_http(stream, peer_addr.ip(), sess, auth_c, cfg).await;
                        });
                    }
                }
            }
        });

        Ok(Self {
            bound_port,
            shutdown_tx: Some(tx),
        })
    }

    pub fn stop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}

impl Drop for WebUiServer {
    fn drop(&mut self) {
        self.stop();
    }
}

async fn handle_http(
    mut stream: TcpStream,
    client_ip: IpAddr,
    session: Arc<Session>,
    auth: Arc<Mutex<AuthState>>,
    cfg: WebUiSettings,
) -> std::io::Result<()> {
    let mut buf = Vec::with_capacity(2048);
    let mut tmp = [0u8; 2048];
    let header_end = loop {
        let n = match tokio::time::timeout(Duration::from_secs(10), stream.read(&mut tmp)).await {
            Ok(Ok(n)) if n > 0 => n,
            _ => return Ok(()),
        };
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos;
        }
        if buf.len() > 16_384 {
            return send_json(&mut stream, "413 Payload Too Large", r#"{"error":"headers too large"}"#).await;
        }
    };

    let headers_str = String::from_utf8_lossy(&buf[..header_end]).to_string();
    let mut lines = headers_str.lines();
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let target = parts.next().unwrap_or("/");
    let path = target.split('?').next().unwrap_or("/");

    let mut content_len = 0usize;
    let mut cookie_token = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            if k.eq_ignore_ascii_case("content-length") {
                content_len = v.trim().parse::<usize>().unwrap_or(0);
            } else if k.eq_ignore_ascii_case("cookie") {
                for pair in v.split(';') {
                    if let Some((ck, cv)) = pair.trim().split_once('=') {
                        if ck == "drift_sid" {
                            cookie_token = Some(cv.trim().to_string());
                        }
                    }
                }
            }
        }
    }
    if content_len > 8 * 1024 * 1024 {
        return send_json(&mut stream, "413 Payload Too Large", r#"{"error":"body too large"}"#).await;
    }
    let mut body = buf[header_end + 4..].to_vec();
    while body.len() < content_len {
        let n = match tokio::time::timeout(Duration::from_secs(15), stream.read(&mut tmp)).await {
            Ok(Ok(n)) if n > 0 => n,
            _ => return Ok(()),
        };
        body.extend_from_slice(&tmp[..n]);
    }
    body.truncate(content_len);

    // Public asset: embedded SPA dashboard (zero external CDN dependencies).
    if method == "GET" && (path == "/" || path == "/index.html") {
        let resp = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'self' 'unsafe-inline'\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{INDEX_HTML}",
            INDEX_HTML.len()
        );
        return stream.write_all(resp.as_bytes()).await;
    }

    if method == "POST" && path == "/api/login" {
        if auth.lock().is_locked(client_ip) {
            return send_json(
                &mut stream,
                "429 Too Many Requests",
                r#"{"error":"too many failed logins; locked out for 5 minutes"}"#,
            )
            .await;
        }
        #[derive(Deserialize)]
        struct LoginBody {
            username: String,
            password: String,
        }
        let Ok(creds) = serde_json::from_slice::<LoginBody>(&body) else {
            return send_json(&mut stream, "400 Bad Request", r#"{"error":"invalid JSON"}"#).await;
        };
        let user_ok: bool = creds.username.as_bytes().ct_eq(cfg.username.as_bytes()).into();
        let pass_ok = verify_password(&creds.password, &cfg.password_hash);
        if user_ok && pass_ok {
            let sid = auth.lock().record_success(client_ip);
            let body = r#"{"ok":true}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nSet-Cookie: drift_sid={sid}; HttpOnly; SameSite=Strict; Path=/; Max-Age={SESSION_TTL_SECS}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
            return stream.write_all(resp.as_bytes()).await;
        } else {
            auth.lock().record_failure(client_ip);
            return send_json(&mut stream, "401 Unauthorized", r#"{"error":"invalid credentials"}"#).await;
        }
    }

    if method == "POST" && path == "/api/logout" {
        if let Some(tok) = cookie_token {
            auth.lock().logout(&tok);
        }
        let body = r#"{"ok":true}"#;
        let resp = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nSet-Cookie: drift_sid=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        return stream.write_all(resp.as_bytes()).await;
    }

    // All remaining /api/* endpoints require an authenticated session cookie.
    let authed = cookie_token
        .as_deref()
        .map(|t| auth.lock().valid_session(t))
        .unwrap_or(false);
    if !authed {
        return send_json(&mut stream, "401 Unauthorized", r#"{"error":"authentication required"}"#).await;
    }

    match (method, path) {
        ("GET", "/api/status") | ("GET", "/api/torrents") => {
            let snap = session.snapshot();
            let json = serde_json::to_string(&snap).unwrap_or_else(|_| "{}".into());
            send_json(&mut stream, "200 OK", &json).await
        }
        ("POST", "/api/torrents/add") => {
            #[derive(Deserialize)]
            struct AddReq {
                magnet: Option<String>,
                torrent_base64: Option<String>,
                save_dir: Option<String>,
                sequential: Option<bool>,
            }
            let Ok(req) = serde_json::from_slice::<AddReq>(&body) else {
                return send_json(&mut stream, "400 Bad Request", r#"{"error":"invalid JSON"}"#).await;
            };
            let res = if let Some(magnet) = req.magnet {
                session
                    .add_magnet(&magnet, req.save_dir, req.sequential.unwrap_or(false), true)
                    .await
            } else if let Some(b64) = req.torrent_base64 {
                match base64::engine::general_purpose::STANDARD.decode(b64.trim()) {
                    Ok(bytes) => {
                        session
                            .add_torrent_bytes(
                                &bytes,
                                req.save_dir,
                                None,
                                req.sequential.unwrap_or(false),
                                true,
                            )
                            .await
                    }
                    Err(e) => Err(DriftError::InvalidArgument(e.to_string())),
                }
            } else {
                Err(DriftError::InvalidArgument("provide magnet or torrent_base64".into()))
            };
            match res {
                Ok(hash) => send_json(&mut stream, "200 OK", &format!(r#"{{"info_hash":"{hash}"}}"#)).await,
                Err(e) => {
                    let msg = serde_json::json!({ "error": e.to_string() }).to_string();
                    send_json(&mut stream, "400 Bad Request", &msg).await
                }
            }
        }
        ("POST", "/api/limits") => {
            #[derive(Deserialize)]
            struct LimitsReq {
                download_limit_bps: u64,
                upload_limit_bps: u64,
            }
            let Ok(req) = serde_json::from_slice::<LimitsReq>(&body) else {
                return send_json(&mut stream, "400 Bad Request", r#"{"error":"invalid JSON"}"#).await;
            };
            session.set_global_limits(req.download_limit_bps, req.upload_limit_bps);
            send_json(&mut stream, "200 OK", r#"{"ok":true}"#).await
        }
        _ if path.starts_with("/api/torrents/") => {
            let rest: Vec<&str> = path["/api/torrents/".len()..].split('/').collect();
            let hash = rest[0];
            if method == "GET" && rest.len() == 1 {
                match session.torrent_detail(hash) {
                    Some(d) => send_json(&mut stream, "200 OK", &serde_json::to_string(&d).unwrap_or_default()).await,
                    None => send_json(&mut stream, "404 Not Found", r#"{"error":"not found"}"#).await,
                }
            } else if method == "POST" && rest.len() == 2 {
                let res = match rest[1] {
                    "pause" => session.pause(hash).await,
                    "resume" => session.resume(hash).await,
                    "delete" => {
                        #[derive(Deserialize, Default)]
                        struct DelReq {
                            #[serde(default)]
                            delete_files: bool,
                        }
                        let dr: DelReq = serde_json::from_slice(&body).unwrap_or_default();
                        session.remove(hash, dr.delete_files).await
                    }
                    "files" => {
                        #[derive(Deserialize)]
                        struct FilePrioReq {
                            priorities: Vec<u8>,
                        }
                        match serde_json::from_slice::<FilePrioReq>(&body) {
                            Ok(r) => {
                                let prios: Vec<FilePriority> = r
                                    .priorities
                                    .into_iter()
                                    .map(|p| match p {
                                        0 => FilePriority::Skip,
                                        1 => FilePriority::Low,
                                        3 => FilePriority::High,
                                        _ => FilePriority::Normal,
                                    })
                                    .collect();
                                session.set_file_priorities(hash, prios).await
                            }
                            Err(e) => Err(DriftError::InvalidArgument(e.to_string())),
                        }
                    }
                    _ => return send_json(&mut stream, "404 Not Found", r#"{"error":"unknown action"}"#).await,
                };
                match res {
                    Ok(()) => send_json(&mut stream, "200 OK", r#"{"ok":true}"#).await,
                    Err(e) => send_json(&mut stream, "400 Bad Request", &serde_json::json!({ "error": e.to_string() }).to_string()).await,
                }
            } else {
                send_json(&mut stream, "404 Not Found", r#"{"error":"not found"}"#).await
            }
        }
        _ => send_json(&mut stream, "404 Not Found", r#"{"error":"not found"}"#).await,
    }
}

async fn send_json(stream: &mut TcpStream, status: &str, body: &str) -> std::io::Result<()> {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(resp.as_bytes()).await
}

const INDEX_HTML: &str = r#"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Drift Remote</title>
<style>
:root{color-scheme:dark light;--bg:#0b0e14;--card:#151a24;--fg:#e8edf5;--muted:#8d99ae;--accent:#4fd1c5;--danger:#f56565;--border:#252d3d}
@media(prefers-color-scheme:light){:root{--bg:#f4f6fa;--card:#ffffff;--fg:#111827;--muted:#6b7280;--accent:#0d9488;--border:#e5e7eb}}
*{box-sizing:border-box}body{margin:0;font-family:system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--fg);padding:20px;max-width:960px;margin:auto}
header{display:flex;justify-content:space-between;align-items:center;margin-bottom:20px;flex-wrap:wrap;gap:12px}
h1{margin:0;font-size:1.5rem;letter-spacing:-.02em}
.card{background:var(--card);border:1px solid var(--border);border-radius:16px;padding:16px;margin-bottom:14px}
.row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
input,button{border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--fg);padding:10px 14px;font-size:.95rem}
input{flex:1;min-width:180px}button{background:var(--accent);color:#041114;border:none;font-weight:600;cursor:pointer}
button.ghost{background:transparent;color:var(--fg);border:1px solid var(--border)}
button.danger{background:var(--danger);color:#fff}
.bar{height:8px;background:var(--border);border-radius:99px;overflow:hidden;margin:8px 0}.bar>div{height:100%;background:var(--accent)}
.muted{color:var(--muted);font-size:.85rem}.hide{display:none}
</style>
</head>
<body>
<header><h1>Drift Remote</h1><div class="row"><span id="stats" class="muted"></span><button id="logoutBtn" class="ghost hide">Logout</button></div></header>
<div id="loginBox" class="card">
  <h3>Sign in</h3>
  <form id="loginForm" class="row"><input id="user" placeholder="Username" required><input id="pass" type="password" placeholder="Password" required><button type="submit">Unlock</button></form>
  <p id="loginErr" class="muted" style="color:var(--danger)"></p>
</div>
<div id="app" class="hide">
  <div class="card"><form id="addForm" class="row"><input id="magnet" placeholder="Paste magnet:? link..." required><button type="submit">Add Magnet</button></form></div>
  <div id="list"></div>
</div>
<script>
const fmt=b=>{const u=['B','KB','MB','GB','TB'];let i=0;while(b>=1024&&i<4){b/=1024;i++}return b.toFixed(i?1:0)+' '+u[i]};
async function refresh(){
  const r=await fetch('/api/status');
  if(r.status===401){app.classList.add('hide');logoutBtn.classList.add('hide');loginBox.classList.remove('hide');return}
  loginBox.classList.add('hide');app.classList.remove('hide');logoutBtn.classList.remove('hide');
  const d=await r.json();
  stats.textContent=`↓ ${fmt(d.download_speed_bps)}/s  ↑ ${fmt(d.upload_speed_bps)}/s`+(d.vpn_blocked?'  [VPN BLOCKED]':'');
  list.innerHTML='';
  for(const t of d.torrents){
    const div=document.createElement('div');div.className='card';
    const pct=(t.progress*100).toFixed(1);
    const title=document.createElement('div');title.className='row';title.style.justifyContent='space-between';
    const name=document.createElement('strong');name.textContent=t.name;
    const st=document.createElement('span');st.className='muted';st.textContent=`${t.state} · ${pct}%`;
    title.append(name,st);
    const bar=document.createElement('div');bar.className='bar';const fill=document.createElement('div');fill.style.width=pct+'%';bar.append(fill);
    const meta=document.createElement('div');meta.className='row';meta.style.justifyContent='space-between';
    const info=document.createElement('span');info.className='muted';
    info.textContent=`↓ ${fmt(t.download_speed_bps)}/s · ↑ ${fmt(t.upload_speed_bps)}/s · Peers ${t.connected_peers} · Ratio ${t.ratio.toFixed(2)}`;
    const btns=document.createElement('div');btns.className='row';
    const p=document.createElement('button');p.className='ghost';p.textContent=t.state==='Paused'?'Resume':'Pause';
    p.onclick=async()=>{await fetch(`/api/torrents/${t.info_hash}/${t.state==='Paused'?'resume':'pause'}`,{method:'POST'});refresh()};
    const del=document.createElement('button');del.className='danger';del.textContent='Remove';
    del.onclick=async()=>{if(confirm('Remove torrent?')){await fetch(`/api/torrents/${t.info_hash}/delete`,{method:'POST',headers:{'Content-Type':'application/json'},body:'{"delete_files":false}'});refresh()}};
    btns.append(p,del);meta.append(info,btns);div.append(title,bar,meta);list.append(div);
  }
  if(!d.torrents.length)list.innerHTML='<div class="card muted">No torrents yet. Add a magnet link above.</div>';
}
loginForm.onsubmit=async e=>{e.preventDefault();loginErr.textContent='';
  const r=await fetch('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({username:user.value,password:pass.value})});
  if(!r.ok){const j=await r.json().catch(()=>({}));loginErr.textContent=j.error||'Login failed';return}pass.value='';refresh()};
addForm.onsubmit=async e=>{e.preventDefault();
  await fetch('/api/torrents/add',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({magnet:magnet.value})});
  magnet.value='';refresh()};
logoutBtn.onclick=async()=>{await fetch('/api/logout',{method:'POST'});refresh()};
refresh();setInterval(refresh,1500);
</script>
</body>
</html>
"#;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn password_hash_and_lockout_work() {
        let h = hash_password("s3cr3t-drift!");
        assert!(verify_password("s3cr3t-drift!", &h));
        assert!(!verify_password("wrong", &h));

        let mut auth = AuthState::new();
        let ip: IpAddr = "192.168.1.42".parse().unwrap();
        for _ in 0..MAX_FAILED_ATTEMPTS {
            assert!(!auth.is_locked(ip));
            auth.record_failure(ip);
        }
        assert!(auth.is_locked(ip));
    }
}
