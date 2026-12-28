use crate::error::{DriftError, Result};
use crate::metainfo::{sha256_bytes, FilePriority};
use crate::session::{Session, TorrentState};
use base64::Engine;
use hmac::Hmac;
use parking_lot::Mutex;
use rand::rngs::OsRng;
use rand::RngCore;
use rustls::ServerConfig;
use rustls_pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::HashMap;
use std::net::IpAddr;
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tokio::task::JoinHandle;
use tokio_rustls::TlsAcceptor;
use url::Url;

const MAX_FAILED_ATTEMPTS: u32 = 5;
const LOCKOUT_SECS: u64 = 300;
const SESSION_TTL_SECS: u64 = 3600;
const PBKDF2_ITERS: u32 = 100_000;
const MAX_TRACKED_IPS: usize = 2048;
const MAX_SESSIONS: usize = 128;
const MAX_CONNS_PER_IP: usize = 8;
const MAX_QBT_ADD_ITEMS: usize = 64;

trait AsyncWebIo: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> AsyncWebIo for T {}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebUiSettings {
    pub enabled: bool,
    pub bind_addr: String,
    pub port: u16,
    pub username: String,
    /// Password hash encoded as `pbkdf2$<salt_hex>$<hash_hex>`.
    pub password_hash: String,
    #[serde(default)]
    pub use_tls: bool,
}

impl Default for WebUiSettings {
    fn default() -> Self {
        Self {
            enabled: false,
            bind_addr: "127.0.0.1".into(),
            port: 8080,
            username: "admin".into(),
            password_hash: String::new(),
            use_tls: false,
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

/// Constant-time PBKDF2 password verification (enforces salt >= 16 bytes, hash == 32 bytes).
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
    if salt.len() < 16 || expected.len() != 32 {
        return false;
    }
    let mut derived = [0u8; 32];
    if pbkdf2::pbkdf2::<Hmac<Sha256>>(password.as_bytes(), &salt, PBKDF2_ITERS, &mut derived)
        .is_err()
    {
        return false;
    }
    derived.ct_eq(&expected).into()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
enum LockoutKey {
    Loopback,
    V4(std::net::Ipv4Addr),
    V6Prefix64(u64),
}

fn lockout_key(ip: IpAddr) -> LockoutKey {
    match ip {
        IpAddr::V4(v4) if v4.is_loopback() => LockoutKey::Loopback,
        IpAddr::V4(v4) => LockoutKey::V4(v4),
        IpAddr::V6(v6) => {
            if v6.is_loopback() {
                return LockoutKey::Loopback;
            }
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return if mapped.is_loopback() {
                    LockoutKey::Loopback
                } else {
                    LockoutKey::V4(mapped)
                };
            }
            let segs = v6.segments();
            let prefix = ((segs[0] as u64) << 48)
                | ((segs[1] as u64) << 32)
                | ((segs[2] as u64) << 16)
                | (segs[3] as u64);
            LockoutKey::V6Prefix64(prefix)
        }
    }
}

struct AuthState {
    failures: HashMap<LockoutKey, (u32, Instant)>,
    in_flight: HashMap<LockoutKey, u32>,
    locked_until: HashMap<LockoutKey, Instant>,
    global_backoff_until: Option<Instant>,
    sessions: HashMap<String, Instant>,
}

impl AuthState {
    fn new() -> Self {
        Self {
            failures: HashMap::new(),
            in_flight: HashMap::new(),
            locked_until: HashMap::new(),
            global_backoff_until: None,
            sessions: HashMap::new(),
        }
    }

    fn prune(&mut self) {
        let now = Instant::now();
        self.locked_until.retain(|_, &mut until| until > now);
        self.failures
            .retain(|_, &mut (_, ts)| now.duration_since(ts) <= Duration::from_secs(LOCKOUT_SECS));
        self.sessions.retain(|_, &mut exp| exp > now);
        if self.global_backoff_until.is_some_and(|u| u <= now) {
            self.global_backoff_until = None;
        }
    }

    fn is_locked(&mut self, key: LockoutKey) -> bool {
        if self.global_backoff_until.is_some_and(|u| Instant::now() < u) {
            return true;
        }
        if let Some(&until) = self.locked_until.get(&key) {
            if Instant::now() < until {
                return true;
            }
            self.locked_until.remove(&key);
            self.failures.remove(&key);
        }
        false
    }

    fn try_begin_login(&mut self, ip: IpAddr) -> bool {
        let key = lockout_key(ip);
        self.prune();
        if self.is_locked(key) {
            return false;
        }
        let fails = self.failures.get(&key).map(|(c, _)| *c).unwrap_or(0);
        let inflight = self.in_flight.get(&key).copied().unwrap_or(0);
        if fails.saturating_add(inflight) >= MAX_FAILED_ATTEMPTS {
            return false;
        }
        if self.in_flight.len() >= MAX_TRACKED_IPS && !self.in_flight.contains_key(&key) {
            return false;
        }
        *self.in_flight.entry(key).or_insert(0) += 1;
        true
    }

    fn end_login(&mut self, ip: IpAddr) {
        let key = lockout_key(ip);
        if let Some(c) = self.in_flight.get_mut(&key) {
            if *c <= 1 {
                self.in_flight.remove(&key);
            } else {
                *c -= 1;
            }
        }
    }

    fn record_failure(&mut self, ip: IpAddr) {
        let key = lockout_key(ip);
        self.prune();
        if self.failures.len() >= MAX_TRACKED_IPS && !self.failures.contains_key(&key) {
            if let Some(oldest_k) = self
                .failures
                .iter()
                .filter(|(k, _)| !self.locked_until.contains_key(*k))
                .min_by_key(|(_, (_, ts))| *ts)
                .map(|(k, _)| *k)
            {
                self.failures.remove(&oldest_k);
            } else {
                // Never evict active locks; engage brief global backoff instead.
                self.global_backoff_until = Some(Instant::now() + Duration::from_secs(30));
                return;
            }
        }
        let now = Instant::now();
        let entry = self.failures.entry(key).or_insert((0, now));
        if now.duration_since(entry.1) > Duration::from_secs(LOCKOUT_SECS) {
            *entry = (0, now);
        }
        entry.0 += 1;
        if entry.0 >= MAX_FAILED_ATTEMPTS {
            if self.locked_until.len() >= MAX_TRACKED_IPS && !self.locked_until.contains_key(&key) {
                self.global_backoff_until = Some(now + Duration::from_secs(60));
                return;
            }
            self.locked_until
                .insert(key, now + Duration::from_secs(LOCKOUT_SECS));
        }
    }

    fn record_success(&mut self, ip: IpAddr) -> String {
        let key = lockout_key(ip);
        self.prune();
        self.failures.remove(&key);
        self.locked_until.remove(&key);
        if self.sessions.len() >= MAX_SESSIONS {
            if let Some(evict) = self
                .sessions
                .iter()
                .min_by_key(|(_, exp)| **exp)
                .map(|(k, _)| k.clone())
            {
                self.sessions.remove(&evict);
            }
        }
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

struct LoginGuard {
    auth: Arc<Mutex<AuthState>>,
    ip: IpAddr,
}

impl Drop for LoginGuard {
    fn drop(&mut self) {
        self.auth.lock().end_login(self.ip);
    }
}

struct IpConnGuard {
    map: Arc<Mutex<HashMap<LockoutKey, usize>>>,
    key: LockoutKey,
}

impl Drop for IpConnGuard {
    fn drop(&mut self) {
        let mut m = self.map.lock();
        if let Some(c) = m.get_mut(&self.key) {
            if *c <= 1 {
                m.remove(&self.key);
            } else {
                *c -= 1;
            }
        }
    }
}

pub struct WebUiServer {
    pub bound_port: u16,
    pub use_tls: bool,
    pub cert_fingerprint: Option<String>,
    shutdown_tx: Option<oneshot::Sender<()>>,
    accept_handle: Option<JoinHandle<()>>,
}

impl WebUiServer {
    pub async fn start(session: Arc<Session>, settings: WebUiSettings) -> Result<Self> {
        if settings.username.trim().is_empty() || settings.password_hash.is_empty() {
            return Err(DriftError::InvalidArgument(
                "WebUI requires a non-empty username and password".into(),
            ));
        }

        let state_dir = session.config().state_dir;
        let (tls_acceptor, cert_fingerprint) = if settings.use_tls {
            let (acc, fp) = build_or_load_self_signed_tls(&settings.bind_addr, Some(&state_dir))?;
            (Some(acc), Some(fp))
        } else {
            (None, None)
        };

        let bind_host = if settings.bind_addr.contains(':') && !settings.bind_addr.starts_with('[') {
            format!("[{}]", settings.bind_addr)
        } else {
            settings.bind_addr.clone()
        };
        let addr = format!("{bind_host}:{}", settings.port);
        let listener = TcpListener::bind(&addr)
            .await
            .map_err(|e| DriftError::Network(format!("WebUI bind failed: {e}")))?;
        let bound_port = listener.local_addr()?.port();
        let auth = Arc::new(Mutex::new(AuthState::new()));
        let conn_sem = Arc::new(tokio::sync::Semaphore::new(64));
        let conns_per_ip: Arc<Mutex<HashMap<LockoutKey, usize>>> =
            Arc::new(Mutex::new(HashMap::new()));
        let login_sem = Arc::new(tokio::sync::Semaphore::new(4));
        let (tx, mut rx) = oneshot::channel::<()>();
        let bound_ip = settings.bind_addr.clone();
        let use_tls = settings.use_tls;

        let handle = tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut rx => break,
                    res = listener.accept() => {
                        let Ok((tcp, peer_addr)) = res else {
                            tokio::time::sleep(Duration::from_millis(50)).await;
                            continue;
                        };
                        let Ok(conn_permit) = conn_sem.clone().try_acquire_owned() else {
                            drop(tcp);
                            continue;
                        };
                        let ip = peer_addr.ip();
                        let lk = lockout_key(ip);
                        let ip_ok = {
                            let mut m = conns_per_ip.lock();
                            let c = m.entry(lk).or_insert(0);
                            if *c >= MAX_CONNS_PER_IP {
                                false
                            } else {
                                *c += 1;
                                true
                            }
                        };
                        if !ip_ok {
                            drop(conn_permit);
                            drop(tcp);
                            continue;
                        }
                        let ip_guard = IpConnGuard { map: conns_per_ip.clone(), key: lk };
                        let sess = session.clone();
                        let auth_c = auth.clone();
                        let login_c = login_sem.clone();
                        let cfg = settings.clone();
                        let acc_opt = tls_acceptor.clone();
                        let bip = bound_ip.clone();
                        tokio::spawn(async move {
                            let _conn_permit = conn_permit;
                            let _ip_guard = ip_guard;
                            let io_stream: Box<dyn AsyncWebIo> = if let Some(acc) = acc_opt {
                                match tokio::time::timeout(Duration::from_secs(8), acc.accept(tcp)).await {
                                    Ok(Ok(tls)) => Box::new(tls),
                                    _ => return,
                                }
                            } else {
                                Box::new(tcp)
                            };
                            let _ = handle_http(
                                io_stream,
                                ip,
                                &bip,
                                bound_port,
                                sess,
                                auth_c,
                                login_c,
                                cfg,
                            )
                            .await;
                        });
                    }
                }
            }
        });

        Ok(Self {
            bound_port,
            use_tls,
            cert_fingerprint,
            shutdown_tx: Some(tx),
            accept_handle: Some(handle),
        })
    }

    pub fn stop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }

    /// Gracefully signal shutdown and await the accept loop exit so immediate restarts never hit EADDRINUSE.
    pub async fn stop_and_wait(&mut self) {
        self.stop();
        if let Some(handle) = self.accept_handle.take() {
            let _ = tokio::time::timeout(Duration::from_secs(2), handle).await;
        }
    }
}

impl Drop for WebUiServer {
    fn drop(&mut self) {
        self.stop();
    }
}

fn tls_acceptor_from_der(der_bytes: Vec<u8>, key_der: Vec<u8>) -> Result<(TlsAcceptor, String)> {
    let fp = hex::encode(sha256_bytes(&der_bytes));
    let certs = vec![CertificateDer::from(der_bytes)];
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_der));
    #[allow(deprecated)]
    let provider = rustls::crypto::ring::default_provider();
    let cfg = ServerConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .map_err(|e| DriftError::Crypto(e.to_string()))?
        .with_no_client_auth()
        .with_single_cert(certs, key)
        .map_err(|e| DriftError::Crypto(e.to_string()))?;
    Ok((TlsAcceptor::from(Arc::new(cfg)), fp))
}

fn build_or_load_self_signed_tls(bind_addr: &str, state_dir: Option<&Path>) -> Result<(TlsAcceptor, String)> {
    let mut sans = vec!["localhost".to_string(), "127.0.0.1".to_string(), "::1".to_string()];
    let clean_bind = bind_addr.trim().trim_start_matches('[').trim_end_matches(']');
    if !clean_bind.is_empty() && clean_bind != "0.0.0.0" && clean_bind != "::" && !sans.iter().any(|s| s == clean_bind) {
        sans.push(clean_bind.to_string());
    }
    let sans_key = sans.join(",");
    if let Some(dir) = state_dir {
        let tls_dir = dir.join("webui_tls");
        let cert_path = tls_dir.join("cert.der");
        let key_path = tls_dir.join("key.der");
        let sans_path = tls_dir.join("sans.txt");
        if let (Ok(saved_sans), Ok(c), Ok(k)) = (
            std::fs::read_to_string(&sans_path),
            std::fs::read(&cert_path),
            std::fs::read(&key_path),
        ) {
            if saved_sans.trim() == sans_key && !c.is_empty() && !k.is_empty() {
                if let Ok(loaded) = tls_acceptor_from_der(c, k) {
                    return Ok(loaded);
                }
            }
        }
        let cert_key = rcgen::generate_simple_self_signed(sans)
            .map_err(|e| DriftError::Crypto(format!("TLS cert generation failed: {e}")))?;
        let der_bytes = cert_key.cert.der().to_vec();
        let key_der = cert_key.signing_key.serialize_der();
        if std::fs::create_dir_all(&tls_dir).is_ok() {
            let _ = std::fs::write(&cert_path, &der_bytes);
            #[cfg(unix)]
            {
                use std::io::Write;
                use std::os::unix::fs::OpenOptionsExt;
                if let Ok(mut f) = std::fs::OpenOptions::new()
                    .write(true)
                    .create(true)
                    .truncate(true)
                    .mode(0o600)
                    .open(&key_path)
                {
                    let _ = f.write_all(&key_der);
                }
            }
            #[cfg(not(unix))]
            {
                let _ = std::fs::write(&key_path, &key_der);
            }
            let _ = std::fs::write(&sans_path, sans_key.as_bytes());
        }
        return tls_acceptor_from_der(der_bytes, key_der);
    }

    let cert_key = rcgen::generate_simple_self_signed(sans)
        .map_err(|e| DriftError::Crypto(format!("TLS cert generation failed: {e}")))?;
    tls_acceptor_from_der(cert_key.cert.der().to_vec(), cert_key.signing_key.serialize_der())
}

fn split_host_and_port(raw_host: &str) -> (&str, Option<u16>) {
    let trimmed = raw_host.trim();
    if let Some(rest) = trimmed.strip_prefix('[') {
        if let Some((host, after)) = rest.split_once(']') {
            let port = after.strip_prefix(':').and_then(|p| p.parse::<u16>().ok());
            return (host, port);
        }
        return (rest, None);
    }
    if let Some((host, port_s)) = trimmed.rsplit_once(':') {
        if !host.contains(':') {
            if let Ok(port) = port_s.parse::<u16>() {
                return (host, Some(port));
            }
        }
    }
    (trimmed, None)
}

fn is_loopback_host(lower: &str) -> bool {
    if lower == "localhost" {
        return true;
    }
    if let Ok(ip) = lower.parse::<IpAddr>() {
        return match ip {
            IpAddr::V4(v4) => v4.is_loopback(),
            IpAddr::V6(v6) => v6.is_loopback() || v6.to_ipv4_mapped().is_some_and(|v4| v4.is_loopback()),
        };
    }
    false
}

fn is_allowed_host_tls(raw_host: &str, bound_addr: &str, bound_port: u16, use_tls: bool) -> bool {
    let (host_part, port_opt) = split_host_and_port(raw_host);
    if bound_port > 0 {
        let default_port = if use_tls { 443 } else { 80 };
        let effective = port_opt.unwrap_or(default_port);
        if effective != bound_port {
            return false;
        }
    }
    let lower = host_part.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return false;
    }
    let bound_clean = bound_addr
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    let is_wildcard = bound_clean.is_empty() || bound_clean == "0.0.0.0" || bound_clean == "::";
    let is_loopback_bind = is_loopback_host(&bound_clean);

    if is_loopback_bind {
        return is_loopback_host(&lower);
    }
    if lower == "localhost" || (!bound_clean.is_empty() && !is_wildcard && lower == bound_clean) {
        return true;
    }
    if is_loopback_host(&lower) {
        return true;
    }
    if !is_wildcard {
        return false;
    }
    if let Ok(ip) = lower.parse::<IpAddr>() {
        return match ip {
            IpAddr::V4(v4) => v4.is_loopback() || v4.is_private() || v4.is_link_local(),
            IpAddr::V6(v6) => {
                if let Some(mapped) = v6.to_ipv4_mapped() {
                    return mapped.is_loopback() || mapped.is_private() || mapped.is_link_local();
                }
                let seg0 = v6.segments()[0];
                v6.is_loopback()
                    || (seg0 & 0xfe00) == 0xfc00
                    || (seg0 & 0xffc0) == 0xfe80
            }
        };
    }
    false
}

fn is_allowed_origin(origin: &str, request_host: &str, bound_addr: &str, bound_port: u16, use_tls: bool) -> bool {
    if origin.is_empty() || origin == "null" {
        return false;
    }
    let Ok(url) = Url::parse(origin) else {
        return false;
    };
    let expected_scheme = if use_tls { "https" } else { "http" };
    if url.scheme() != expected_scheme {
        return false;
    }
    let default_port = if use_tls { 443 } else { 80 };
    let origin_port = url.port_or_known_default().unwrap_or(default_port);
    if bound_port > 0 && origin_port != bound_port {
        return false;
    }
    let (req_host_part, req_port_opt) = split_host_and_port(request_host);
    let req_port = req_port_opt.unwrap_or(default_port);
    let origin_host = match url.host_str() {
        Some(h) => h.trim_start_matches('[').trim_end_matches(']').to_ascii_lowercase(),
        None => return false,
    };
    let req_host_norm = req_host_part
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    if origin_host != req_host_norm || origin_port != req_port {
        return false;
    }
    is_allowed_host_tls(request_host, bound_addr, bound_port, use_tls)
}

fn resolve_jailed_save_dir(default_dir: &Path, requested: Option<&str>) -> Result<Option<String>> {
    let Some(req) = requested.map(|s| s.trim()).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    let req_path = Path::new(req);
    if req_path
        .components()
        .any(|c| matches!(c, std::path::Component::ParentDir))
    {
        return Err(DriftError::PathTraversal(
            "save_dir must not contain '..'".into(),
        ));
    }
    let base_canon = std::fs::canonicalize(default_dir)
        .map_err(|_| DriftError::PathTraversal("invalid default save_dir".into()))?;
    let rel = if req_path.is_absolute() {
        req_path
            .strip_prefix(&base_canon)
            .or_else(|_| req_path.strip_prefix(default_dir))
            .map_err(|_| DriftError::PathTraversal("save_dir must reside inside default download directory".into()))?
    } else {
        req_path
    };
    let mut cur = base_canon.clone();
    let mut existing_prefix = base_canon.clone();
    let mut remaining_tail = std::path::PathBuf::new();
    let mut still_exists = true;
    for comp in rel.components() {
        match comp {
            std::path::Component::Normal(seg) => {
                cur.push(seg);
                match std::fs::symlink_metadata(&cur) {
                    Ok(meta) => {
                        if meta.file_type().is_symlink() {
                            return Err(DriftError::PathTraversal(
                                "symlinks not permitted inside save_dir".into(),
                            ));
                        }
                        if still_exists {
                            existing_prefix = cur.clone();
                        } else {
                            remaining_tail.push(seg);
                        }
                    }
                    Err(_) => {
                        still_exists = false;
                        remaining_tail.push(seg);
                    }
                }
            }
            std::path::Component::CurDir => {}
            _ => {
                return Err(DriftError::PathTraversal(
                    "invalid save_dir component".into(),
                ));
            }
        }
    }
    let canon_existing = std::fs::canonicalize(&existing_prefix)
        .map_err(|_| DriftError::PathTraversal("invalid save_dir".into()))?;
    if !canon_existing.starts_with(&base_canon) {
        return Err(DriftError::PathTraversal(
            "save_dir escaped allowed download root".into(),
        ));
    }
    let final_path = if remaining_tail.as_os_str().is_empty() {
        canon_existing
    } else {
        canon_existing.join(remaining_tail)
    };
    Ok(Some(final_path.to_string_lossy().to_string()))
}

#[allow(clippy::too_many_arguments)]
async fn handle_http(
    mut stream: Box<dyn AsyncWebIo>,
    client_ip: IpAddr,
    bound_addr: &str,
    bound_port: u16,
    session: Arc<Session>,
    auth: Arc<Mutex<AuthState>>,
    login_sem: Arc<tokio::sync::Semaphore>,
    cfg: WebUiSettings,
) -> std::io::Result<()> {
    let mut buf = Vec::with_capacity(2048);
    let mut tmp = [0u8; 2048];
    let header_deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    let header_end = loop {
        let n = match tokio::time::timeout_at(header_deadline, stream.read(&mut tmp)).await {
            Ok(Ok(n)) if n > 0 => n,
            _ => return Ok(()),
        };
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos;
        }
        if buf.len() > 16_384 {
            return send_json(&mut *stream, "413 Payload Too Large", r#"{"error":"headers too large"}"#).await;
        }
    };

    let headers_str = String::from_utf8_lossy(&buf[..header_end]).to_string();
    let mut lines = headers_str.lines();
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let target = parts.next().unwrap_or("/");
    let (path, query_str) = match target.split_once('?') {
        Some((p, q)) => (p, q),
        None => (target, ""),
    };

    let mut content_len = 0usize;
    let mut saw_content_len = false;
    let mut content_type = String::new();
    let mut cookie_token = None;
    let mut host_hdr: Option<String> = None;
    let mut origin_hdr: Option<String> = None;
    let mut referer_hdr: Option<String> = None;
    let mut sec_fetch_site: Option<String> = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let val = v.trim();
            if k.eq_ignore_ascii_case("content-length") {
                if saw_content_len {
                    return send_json(&mut *stream, "400 Bad Request", r#"{"error":"duplicate Content-Length"}"#).await;
                }
                saw_content_len = true;
                match val.parse::<usize>() {
                    Ok(n) => content_len = n,
                    Err(_) => {
                        return send_json(&mut *stream, "400 Bad Request", r#"{"error":"invalid Content-Length"}"#).await;
                    }
                }
            } else if k.eq_ignore_ascii_case("transfer-encoding") {
                return send_json(&mut *stream, "501 Not Implemented", r#"{"error":"Transfer-Encoding not supported"}"#).await;
            } else if k.eq_ignore_ascii_case("content-type") {
                content_type = val.to_string();
            } else if k.eq_ignore_ascii_case("host") {
                if host_hdr.is_some() {
                    return send_json(&mut *stream, "400 Bad Request", r#"{"error":"duplicate Host header"}"#).await;
                }
                host_hdr = Some(val.to_string());
            } else if k.eq_ignore_ascii_case("origin") {
                origin_hdr = Some(val.to_string());
            } else if k.eq_ignore_ascii_case("referer") {
                referer_hdr = Some(val.to_string());
            } else if k.eq_ignore_ascii_case("sec-fetch-site") {
                sec_fetch_site = Some(val.to_ascii_lowercase());
            } else if k.eq_ignore_ascii_case("cookie") {
                for pair in val.split(';') {
                    if let Some((ck, cv)) = pair.trim().split_once('=') {
                        if ck == "drift_sid" || ck == "SID" {
                            cookie_token = Some(cv.trim().to_string());
                        }
                    }
                }
            }
        }
    }

    // Anti-DNS-rebinding & CSRF protection.
    let req_host = match host_hdr.as_deref() {
        Some(h) if is_allowed_host_tls(h, bound_addr, bound_port, cfg.use_tls) => h,
        _ => {
            return send_json(&mut *stream, "403 Forbidden", r#"{"error":"missing or disallowed Host header"}"#).await;
        }
    };
    if let Some(ref sfs) = sec_fetch_site {
        if sfs != "same-origin" && sfs != "none" {
            return send_json(&mut *stream, "403 Forbidden", r#"{"error":"cross-site request blocked"}"#).await;
        }
    }
    if let Some(ref o) = origin_hdr {
        if !is_allowed_origin(o, req_host, bound_addr, bound_port, cfg.use_tls) {
            return send_json(&mut *stream, "403 Forbidden", r#"{"error":"disallowed Origin header"}"#).await;
        }
    } else if let Some(ref r) = referer_hdr {
        if !is_allowed_origin(r, req_host, bound_addr, bound_port, cfg.use_tls) {
            return send_json(&mut *stream, "403 Forbidden", r#"{"error":"disallowed Referer header"}"#).await;
        }
    }

    let initial_body = &buf[header_end + 4..];
    let secure_attr = if cfg.use_tls { "; Secure" } else { "" };

    // Public asset: embedded SPA dashboard (zero external CDN dependencies).
    if method == "GET" && (path == "/" || path == "/index.html") {
        let resp = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{INDEX_HTML}",
            INDEX_HTML.len()
        );
        return stream.write_all(resp.as_bytes()).await;
    }

    // Native login & qBittorrent v2 login: check lockout & read <= 4 KiB body (5s deadline) BEFORE
    // acquiring global login_sem so idle connections cannot starve legitimate logins.
    if method == "POST" && (path == "/api/login" || path == "/api/v2/auth/login") {
        let lk = lockout_key(client_ip);
        if auth.lock().is_locked(lk) {
            return send_json(
                &mut *stream,
                "429 Too Many Requests",
                r#"{"error":"too many failed logins; locked out for 5 minutes"}"#,
            )
            .await;
        }
        let body_res = tokio::time::timeout(
            Duration::from_secs(5),
            read_body_capped(&mut *stream, initial_body, content_len, 4 * 1024, &mut tmp),
        )
        .await;
        let Some(body) = (match body_res {
            Ok(Ok(b)) => b,
            Ok(Err(e)) => return Err(e),
            Err(_) => {
                return send_json(&mut *stream, "408 Request Timeout", r#"{"error":"login body timeout"}"#).await;
            }
        }) else {
            return send_json(&mut *stream, "413 Payload Too Large", r#"{"error":"login body too large"}"#).await;
        };
        let is_qbt = path.starts_with("/api/v2/");
        let (username, password) = if is_qbt {
            let map = parse_form_urlencoded(&body);
            (
                map.get("username").cloned().unwrap_or_default(),
                map.get("password").cloned().unwrap_or_default(),
            )
        } else {
            #[derive(Deserialize)]
            struct LoginBody {
                username: String,
                password: String,
            }
            let Ok(creds) = serde_json::from_slice::<LoginBody>(&body) else {
                return send_json(&mut *stream, "400 Bad Request", r#"{"error":"invalid JSON"}"#).await;
            };
            (creds.username, creds.password)
        };
        let Ok(_login_permit) = login_sem.clone().try_acquire_owned() else {
            return send_json(
                &mut *stream,
                "429 Too Many Requests",
                r#"{"error":"login busy; retry shortly"}"#,
            )
            .await;
        };
        if !auth.lock().try_begin_login(client_ip) {
            return send_json(
                &mut *stream,
                "429 Too Many Requests",
                r#"{"error":"too many failed logins; locked out for 5 minutes"}"#,
            )
            .await;
        }
        let _login_guard = LoginGuard {
            auth: auth.clone(),
            ip: client_ip,
        };
        let expected_user = cfg.username.clone();
        let stored_hash = cfg.password_hash.clone();
        let user_ok: bool = username.as_bytes().ct_eq(expected_user.as_bytes()).into();
        let pass_ok = tokio::task::spawn_blocking(move || verify_password(&password, &stored_hash))
            .await
            .unwrap_or(false);
        if user_ok && pass_ok {
            let sid = auth.lock().record_success(client_ip);
            let (cookie_name, out_body, ctype) = if is_qbt {
                ("SID", "Ok.", "text/plain")
            } else {
                ("drift_sid", r#"{"ok":true}"#, "application/json")
            };
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: {ctype}\r\nSet-Cookie: {cookie_name}={sid}; HttpOnly; SameSite=Strict; Path=/; Max-Age={SESSION_TTL_SECS}{secure_attr}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{out_body}",
                out_body.len()
            );
            return stream.write_all(resp.as_bytes()).await;
        } else {
            auth.lock().record_failure(client_ip);
            if is_qbt {
                return send_text(&mut *stream, "401 Unauthorized", "Fails.").await;
            }
            return send_json(&mut *stream, "401 Unauthorized", r#"{"error":"invalid credentials"}"#).await;
        }
    }

    if method == "POST" && (path == "/api/logout" || path == "/api/v2/auth/logout") {
        if let Some(tok) = cookie_token {
            auth.lock().logout(&tok);
        }
        let body = r#"{"ok":true}"#;
        let resp = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nSet-Cookie: drift_sid=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0{secure_attr}\r\nSet-Cookie: SID=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0{secure_attr}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        return stream.write_all(resp.as_bytes()).await;
    }

    // All remaining /api/* endpoints require an authenticated session cookie BEFORE reading body.
    let authed = cookie_token
        .as_deref()
        .map(|t| auth.lock().valid_session(t))
        .unwrap_or(false);
    if !authed {
        return send_json(&mut *stream, "401 Unauthorized", r#"{"error":"authentication required"}"#).await;
    }

    // Tight per-route body caps: 8 MiB only for authenticated torrent upload, 64 KiB for control POSTs, 0 for GET/DELETE.
    let body_cap = if method == "POST" && (path == "/api/torrents/add" || path == "/api/v2/torrents/add") {
        8 * 1024 * 1024
    } else if method == "POST" {
        64 * 1024
    } else {
        0
    };
    let body = if body_cap == 0 {
        if content_len > 0 {
            return send_json(&mut *stream, "413 Payload Too Large", r#"{"error":"unexpected request body"}"#).await;
        }
        Vec::new()
    } else {
        let Some(b) = read_body_capped(&mut *stream, initial_body, content_len, body_cap, &mut tmp).await? else {
            return send_json(&mut *stream, "413 Payload Too Large", r#"{"error":"body too large"}"#).await;
        };
        b
    };

    // qBittorrent v2 API compatibility shim (Sonar/Radarr/Transdrone/qBittorrent remotes).
    if path.starts_with("/api/v2/") {
        return handle_qbt_v2(stream, method, path, query_str, &content_type, &body, session).await;
    }

    match (method, path) {
        ("GET", "/api/status") | ("GET", "/api/torrents") => {
            let snap = session.snapshot();
            let json = serde_json::to_string(&snap).unwrap_or_else(|_| "{}".into());
            send_json(&mut *stream, "200 OK", &json).await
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
                return send_json(&mut *stream, "400 Bad Request", r#"{"error":"invalid JSON"}"#).await;
            };
            let default_dir = session.config().default_save_dir;
            let jailed_dir = match resolve_jailed_save_dir(&default_dir, req.save_dir.as_deref()) {
                Ok(d) => d,
                Err(e) => {
                    return send_json(
                        &mut *stream,
                        "403 Forbidden",
                        &serde_json::json!({ "error": e.to_string() }).to_string(),
                    )
                    .await;
                }
            };
            let res = if let Some(magnet) = req.magnet {
                session
                    .add_magnet(&magnet, jailed_dir, req.sequential.unwrap_or(false), true)
                    .await
            } else if let Some(b64) = req.torrent_base64 {
                match base64::engine::general_purpose::STANDARD.decode(b64.trim()) {
                    Ok(bytes) => {
                        session
                            .add_torrent_bytes(
                                &bytes,
                                jailed_dir,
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
                Ok(hash) => send_json(&mut *stream, "200 OK", &format!(r#"{{"info_hash":"{hash}"}}"#)).await,
                Err(e) => {
                    let msg = serde_json::json!({ "error": e.to_string() }).to_string();
                    send_json(&mut *stream, "400 Bad Request", &msg).await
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
                return send_json(&mut *stream, "400 Bad Request", r#"{"error":"invalid JSON"}"#).await;
            };
            session.set_global_limits(req.download_limit_bps, req.upload_limit_bps);
            send_json(&mut *stream, "200 OK", r#"{"ok":true}"#).await
        }
        _ if path.starts_with("/api/torrents/") => {
            let rest: Vec<&str> = path["/api/torrents/".len()..].split('/').collect();
            let hash = rest[0];
            if method == "GET" && rest.len() == 1 {
                match session.torrent_detail(hash) {
                    Some(d) => send_json(&mut *stream, "200 OK", &serde_json::to_string(&d).unwrap_or_default()).await,
                    None => send_json(&mut *stream, "404 Not Found", r#"{"error":"not found"}"#).await,
                }
            } else if method == "DELETE" && rest.len() == 1 {
                match session.remove(hash, false).await {
                    Ok(()) => send_json(&mut *stream, "200 OK", r#"{"ok":true}"#).await,
                    Err(e) => send_json(&mut *stream, "400 Bad Request", &serde_json::json!({"error": e.to_string()}).to_string()).await,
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
                    _ => return send_json(&mut *stream, "404 Not Found", r#"{"error":"unknown action"}"#).await,
                };
                match res {
                    Ok(()) => send_json(&mut *stream, "200 OK", r#"{"ok":true}"#).await,
                    Err(e) => send_json(&mut *stream, "400 Bad Request", &serde_json::json!({ "error": e.to_string() }).to_string()).await,
                }
            } else {
                send_json(&mut *stream, "404 Not Found", r#"{"error":"not found"}"#).await
            }
        }
        _ => send_json(&mut *stream, "404 Not Found", r#"{"error":"not found"}"#).await,
    }
}

async fn handle_qbt_v2(
    mut stream: Box<dyn AsyncWebIo>,
    method: &str,
    path: &str,
    _query: &str,
    content_type: &str,
    body: &[u8],
    session: Arc<Session>,
) -> std::io::Result<()> {
    match (method, path) {
        ("GET", "/api/v2/app/version") => send_text(&mut *stream, "200 OK", "v4.6.5").await,
        ("GET", "/api/v2/transfer/info") => {
            let snap = session.snapshot();
            let obj = serde_json::json!({
                "dl_info_speed": snap.download_speed_bps,
                "dl_info_data": snap.total_downloaded_bytes,
                "up_info_speed": snap.upload_speed_bps,
                "up_info_data": snap.total_uploaded_bytes,
                "dht_nodes": snap.dht_nodes,
                "connection_status": if snap.vpn_blocked { "disconnected" } else { "connected" }
            });
            send_json(&mut *stream, "200 OK", &obj.to_string()).await
        }
        ("GET", "/api/v2/torrents/info") => {
            let snap = session.snapshot();
            let arr: Vec<serde_json::Value> = snap
                .torrents
                .into_iter()
                .map(|t| {
                    let qbt_state = match t.state {
                        TorrentState::Downloading => "downloading",
                        TorrentState::Seeding => "uploading",
                        TorrentState::Completed => "stalledUP",
                        TorrentState::Paused => "pausedDL",
                        TorrentState::ConstraintPaused => "pausedDL",
                        TorrentState::Queued => "queuedDL",
                        TorrentState::Checking => "checkingDL",
                        TorrentState::FetchingMetadata => "metaDL",
                        TorrentState::BlockedByVpn => "pausedDL",
                        TorrentState::Error => "error",
                    };
                    serde_json::json!({
                        "hash": t.info_hash,
                        "name": t.name,
                        "size": t.total_bytes,
                        "progress": t.progress,
                        "dlspeed": t.download_speed_bps,
                        "upspeed": t.upload_speed_bps,
                        "num_seeds": t.connected_peers,
                        "num_leechs": 0,
                        "ratio": t.ratio,
                        "eta": t.eta_secs.unwrap_or(8_640_000),
                        "state": qbt_state,
                        "save_path": t.save_dir,
                        "added_on": t.added_at_epoch_secs
                    })
                })
                .collect();
            send_json(&mut *stream, "200 OK", &serde_json::Value::Array(arr).to_string()).await
        }
        ("POST", "/api/v2/torrents/add") => {
            let default_dir = session.config().default_save_dir;
            let mut added = 0u32;
            if content_type.to_ascii_lowercase().contains("multipart/form-data") {
                if let Some(boundary) = extract_boundary(content_type) {
                    let parts = parse_multipart(body, &boundary, MAX_QBT_ADD_ITEMS);
                    let req_save = parts
                        .iter()
                        .find(|(n, _, _)| n == "savepath")
                        .and_then(|(_, _, d)| std::str::from_utf8(d).ok())
                        .map(|s| s.trim().to_string());
                    let jailed = match resolve_jailed_save_dir(&default_dir, req_save.as_deref()) {
                        Ok(d) => d,
                        Err(e) => {
                            return send_text(&mut *stream, "403 Forbidden", &e.to_string()).await;
                        }
                    };
                    let mut total_items = 0usize;
                    for (name, filename, data) in parts.into_iter().take(MAX_QBT_ADD_ITEMS) {
                        if total_items >= MAX_QBT_ADD_ITEMS {
                            break;
                        }
                        if name == "urls" {
                            if let Ok(txt) = std::str::from_utf8(&data) {
                                for line in txt.lines().map(|l| l.trim()).filter(|l| !l.is_empty()) {
                                    if total_items >= MAX_QBT_ADD_ITEMS {
                                        break;
                                    }
                                    total_items += 1;
                                    let ok = if line.starts_with("http://") || line.starts_with("https://") {
                                        match session.fetch_url_gated(line, 16 * 1024 * 1024, true).await {
                                            Ok(bytes) => session.add_torrent_bytes(&bytes, jailed.clone(), None, false, true).await.is_ok(),
                                            Err(_) => false,
                                        }
                                    } else {
                                        session.add_magnet(line, jailed.clone(), false, true).await.is_ok()
                                    };
                                    if ok {
                                        added += 1;
                                    }
                                }
                            }
                        } else if name == "torrents" || filename.ends_with(".torrent") {
                            total_items += 1;
                            if session
                                .add_torrent_bytes(&data, jailed.clone(), None, false, true)
                                .await
                                .is_ok()
                            {
                                added += 1;
                            }
                        }
                    }
                }
            } else {
                let form = parse_form_urlencoded(body);
                let jailed = match resolve_jailed_save_dir(&default_dir, form.get("savepath").map(|s| s.as_str())) {
                    Ok(d) => d,
                    Err(e) => return send_text(&mut *stream, "403 Forbidden", &e.to_string()).await,
                };
                if let Some(urls) = form.get("urls") {
                    for line in urls
                        .lines()
                        .map(|l| l.trim())
                        .filter(|l| !l.is_empty())
                        .take(MAX_QBT_ADD_ITEMS)
                    {
                        let ok = if line.starts_with("http://") || line.starts_with("https://") {
                            match session.fetch_url_gated(line, 16 * 1024 * 1024, true).await {
                                Ok(bytes) => session.add_torrent_bytes(&bytes, jailed.clone(), None, false, true).await.is_ok(),
                                Err(_) => false,
                            }
                        } else {
                            session.add_magnet(line, jailed.clone(), false, true).await.is_ok()
                        };
                        if ok {
                            added += 1;
                        }
                    }
                }
            }
            if added > 0 {
                send_text(&mut *stream, "200 OK", "Ok.").await
            } else {
                send_text(&mut *stream, "415 Unsupported Media Type", "Fails.").await
            }
        }
        ("POST", "/api/v2/torrents/pause") | ("POST", "/api/v2/torrents/stop") => {
            let form = parse_form_urlencoded(body);
            let hashes = form.get("hashes").map(|s| s.as_str()).unwrap_or("");
            if hashes == "all" {
                session.pause_all().await;
            } else {
                for h in hashes.split('|').filter(|s| !s.is_empty()) {
                    let _ = session.pause(h).await;
                }
            }
            send_text(&mut *stream, "200 OK", "Ok.").await
        }
        ("POST", "/api/v2/torrents/resume") | ("POST", "/api/v2/torrents/start") => {
            let form = parse_form_urlencoded(body);
            let hashes = form.get("hashes").map(|s| s.as_str()).unwrap_or("");
            if hashes == "all" {
                session.resume_all().await;
            } else {
                for h in hashes.split('|').filter(|s| !s.is_empty()) {
                    let _ = session.resume(h).await;
                }
            }
            send_text(&mut *stream, "200 OK", "Ok.").await
        }
        ("POST", "/api/v2/torrents/delete") => {
            let form = parse_form_urlencoded(body);
            let delete_files = form
                .get("deleteFiles")
                .map(|v| v == "true" || v == "1")
                .unwrap_or(false);
            let hashes = form.get("hashes").map(|s| s.as_str()).unwrap_or("");
            if hashes == "all" {
                let all_hashes: Vec<String> = session
                    .snapshot()
                    .torrents
                    .into_iter()
                    .map(|t| t.info_hash)
                    .collect();
                for h in all_hashes {
                    let _ = session.remove(&h, delete_files).await;
                }
            } else {
                for h in hashes.split('|').filter(|s| !s.is_empty()) {
                    let _ = session.remove(h, delete_files).await;
                }
            }
            send_text(&mut *stream, "200 OK", "Ok.").await
        }
        _ => send_text(&mut *stream, "404 Not Found", "Not Found").await,
    }
}

fn parse_form_urlencoded(body: &[u8]) -> HashMap<String, String> {
    let text = String::from_utf8_lossy(body);
    let mut map = HashMap::new();
    for (k, v) in url::form_urlencoded::parse(text.as_bytes()) {
        map.insert(k.into_owned(), v.into_owned());
    }
    map
}

fn extract_boundary(content_type: &str) -> Option<String> {
    for part in content_type.split(';') {
        let p = part.trim();
        if let Some(val) = p.strip_prefix("boundary=") {
            return Some(val.trim_matches('"').to_string());
        }
    }
    None
}

fn parse_multipart(body: &[u8], boundary: &str, max_parts: usize) -> Vec<(String, String, Vec<u8>)> {
    let delim = format!("--{boundary}").into_bytes();
    let mut out = Vec::new();
    let mut pos = 0;
    while out.len() < max_parts {
        let Some(rel) = find_subslice(&body[pos..], &delim) else {
            break;
        };
        let start = pos + rel + delim.len();
        if start + 2 <= body.len() && &body[start..start + 2] == b"--" {
            break;
        }
        let part_start = if start + 2 <= body.len() && &body[start..start + 2] == b"\r\n" {
            start + 2
        } else {
            start
        };
        let Some(next_rel) = find_subslice(&body[part_start..], &delim) else {
            break;
        };
        let mut part_end = part_start + next_rel;
        if part_end >= part_start + 2 && &body[part_end - 2..part_end] == b"\r\n" {
            part_end -= 2;
        }
        let part = &body[part_start..part_end];
        if let Some(hdr_end) = find_subslice(part, b"\r\n\r\n") {
            let hdr_str = String::from_utf8_lossy(&part[..hdr_end]);
            let data = part[hdr_end + 4..].to_vec();
            let mut field_name = String::new();
            let mut filename = String::new();
            for line in hdr_str.lines() {
                if line.to_ascii_lowercase().starts_with("content-disposition:") {
                    for seg in line.split(';') {
                        let s = seg.trim();
                        if let Some(n) = s.strip_prefix("name=") {
                            field_name = n.trim_matches('"').to_string();
                        } else if let Some(fn_) = s.strip_prefix("filename=") {
                            filename = fn_.trim_matches('"').to_string();
                        }
                    }
                }
            }
            if !field_name.is_empty() {
                out.push((field_name, filename, data));
            }
        }
        pos = part_start + next_rel;
    }
    out
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

async fn send_json<S: AsyncWrite + Unpin + ?Sized>(
    stream: &mut S,
    status: &str,
    body: &str,
) -> std::io::Result<()> {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(resp.as_bytes()).await
}

async fn send_text<S: AsyncWrite + Unpin + ?Sized>(
    stream: &mut S,
    status: &str,
    body: &str,
) -> std::io::Result<()> {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/plain; charset=utf-8\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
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
*{box-sizing:border-box}body{margin:0;font-family:system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--fg);padding:20px;max-width:980px;margin:auto}
header{display:flex;justify-content:space-between;align-items:center;margin-bottom:20px;flex-wrap:wrap;gap:12px}
h1{margin:0;font-size:1.5rem;letter-spacing:-.02em}
.card{background:var(--card);border:1px solid var(--border);border-radius:16px;padding:16px;margin-bottom:14px}
.row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
input,button,select{border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--fg);padding:9px 12px;font-size:.92rem}
input[type=text],input[type=password],input:not([type]){flex:1;min-width:160px}
button{background:var(--accent);color:#041114;border:none;font-weight:600;cursor:pointer}
button.ghost{background:transparent;color:var(--fg);border:1px solid var(--border)}
button.danger{background:var(--danger);color:#fff}
.bar{height:8px;background:var(--border);border-radius:99px;overflow:hidden;margin:8px 0}.bar>div{height:100%;background:var(--accent)}
.muted{color:var(--muted);font-size:.85rem}.hide{display:none}.files{margin-top:10px;border-top:1px solid var(--border);padding-top:8px}
.file-row{display:flex;justify-content:space-between;align-items:center;gap:8px;padding:4px 0;font-size:.85rem}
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
  <div class="card">
    <form id="addForm" class="row">
      <input id="magnet" placeholder="Paste magnet:? link...">
      <input id="torrentFile" type="file" accept=".torrent">
      <button type="submit">Add</button>
    </form>
  </div>
  <div class="card">
    <form id="limitForm" class="row">
      <span class="muted">Limits (KB/s, 0=unlimited):</span>
      <input id="dlLim" type="number" min="0" value="0" style="max-width:110px" placeholder="DL">
      <input id="ulLim" type="number" min="0" value="0" style="max-width:110px" placeholder="UL">
      <button type="submit" class="ghost">Apply</button>
      <label class="muted"><input id="delFilesChk" type="checkbox"> Delete files on remove</label>
    </form>
  </div>
  <div id="list"></div>
</div>
<script>
const fmt=b=>{const u=['B','KB','MB','GB','TB'];let i=0;while(b>=1024&&i<4){b/=1024;i++}return b.toFixed(i?1:0)+' '+u[i]};
const openDetails=new Set();
async function toggleFiles(hash,container){
  if(openDetails.has(hash)){openDetails.delete(hash);container.innerHTML='';return}
  openDetails.add(hash);
  const r=await fetch(`/api/torrents/${hash}`);if(!r.ok)return;
  const d=await r.json();const prios=d.files.map(f=>({Skip:0,Low:1,Normal:2,High:3}[f.priority]??2));
  container.innerHTML='';
  d.files.forEach((f,i)=>{
    const row=document.createElement('div');row.className='file-row';
    const lbl=document.createElement('span');lbl.textContent=`${f.path} (${fmt(f.length)})`;
    const sel=document.createElement('select');
    [['Skip',0],['Low',1],['Normal',2],['High',3]].forEach(([t,v])=>{const o=document.createElement('option');o.value=v;o.textContent=t;if(prios[i]===v)o.selected=true;sel.append(o)});
    sel.onchange=async()=>{prios[i]=Number(sel.value);await fetch(`/api/torrents/${hash}/files`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({priorities:prios})})};
    row.append(lbl,sel);container.append(row);
  });
}
async function refresh(){
  const r=await fetch('/api/status');
  if(r.status===401){app.classList.add('hide');logoutBtn.classList.add('hide');loginBox.classList.remove('hide');return}
  loginBox.classList.add('hide');app.classList.remove('hide');logoutBtn.classList.remove('hide');
  const d=await r.json();
  stats.textContent=`↓ ${fmt(d.download_speed_bps)}/s  ↑ ${fmt(d.upload_speed_bps)}/s`+(d.vpn_blocked?'  [VPN BLOCKED]':'');
  if(document.activeElement&&document.activeElement.tagName==='SELECT'&&list.contains(document.activeElement))return;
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
    const filesBox=document.createElement('div');filesBox.className='files';
    const btns=document.createElement('div');btns.className='row';
    const fb=document.createElement('button');fb.className='ghost';fb.textContent='Files';fb.onclick=()=>toggleFiles(t.info_hash,filesBox);
    const p=document.createElement('button');p.className='ghost';p.textContent=t.state==='Paused'?'Resume':'Pause';
    p.onclick=async()=>{await fetch(`/api/torrents/${t.info_hash}/${t.state==='Paused'?'resume':'pause'}`,{method:'POST'});refresh()};
    const del=document.createElement('button');del.className='danger';del.textContent='Remove';
    del.onclick=async()=>{const df=delFilesChk.checked;if(confirm(df?'Remove torrent AND delete files?':'Remove torrent?')){await fetch(`/api/torrents/${t.info_hash}/delete`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({delete_files:df})});refresh()}};
    btns.append(fb,p,del);meta.append(info,btns);div.append(title,bar,meta,filesBox);list.append(div);
    if(openDetails.has(t.info_hash)){openDetails.delete(t.info_hash);toggleFiles(t.info_hash,filesBox)}
  }
  if(!d.torrents.length)list.innerHTML='<div class="card muted">No torrents yet. Add a magnet link or .torrent file above.</div>';
}
loginForm.onsubmit=async e=>{e.preventDefault();loginErr.textContent='';
  const r=await fetch('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({username:user.value,password:pass.value})});
  if(!r.ok){const j=await r.json().catch(()=>({}));loginErr.textContent=j.error||'Login failed';return}pass.value='';refresh()};
addForm.onsubmit=async e=>{e.preventDefault();
  if(torrentFile.files.length){
    const f=torrentFile.files[0];const rd=new FileReader();
    rd.onload=async()=>{const b64=rd.result.split(',')[1];await fetch('/api/torrents/add',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({torrent_base64:b64})});torrentFile.value='';refresh()};
    rd.readAsDataURL(f);return;
  }
  if(!magnet.value.trim())return;
  await fetch('/api/torrents/add',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({magnet:magnet.value})});
  magnet.value='';refresh()};
limitForm.onsubmit=async e=>{e.preventDefault();
  await fetch('/api/limits',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({download_limit_bps:Number(dlLim.value||0)*1024,upload_limit_bps:Number(ulLim.value||0)*1024})});refresh()};
logoutBtn.onclick=async()=>{await fetch('/api/logout',{method:'POST'});refresh()};
refresh();setInterval(refresh,2000);
</script>
</body>
</html>
"#;

async fn read_body_capped<S: AsyncRead + Unpin + ?Sized>(
    stream: &mut S,
    initial: &[u8],
    content_len: usize,
    cap: usize,
    tmp: &mut [u8],
) -> std::io::Result<Option<Vec<u8>>> {
    if content_len > cap {
        return Ok(None);
    }
    let mut body = Vec::new();
    if body.try_reserve(content_len.min(cap)).is_err() {
        return Ok(None);
    }
    let take_init = initial.len().min(content_len);
    body.extend_from_slice(&initial[..take_init]);
    let body_deadline = tokio::time::Instant::now() + Duration::from_secs(20);
    while body.len() < content_len {
        let n = match tokio::time::timeout_at(body_deadline, stream.read(tmp)).await {
            Ok(Ok(n)) if n > 0 => n,
            _ => {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "incomplete request body",
                ));
            }
        };
        let need = (content_len - body.len()).min(n);
        body.extend_from_slice(&tmp[..need]);
    }
    Ok(Some(body))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn password_hash_host_validation_and_jail_work() {
        let h = hash_password("s3cr3t-drift!");
        assert!(verify_password("s3cr3t-drift!", &h));
        assert!(!verify_password("wrong", &h));
        // Short salt or wrong-length hash must be rejected.
        assert!(!verify_password("pw", "pbkdf2$00112233$00112233"));

        assert!(is_allowed_host_tls("127.0.0.1:8080", "127.0.0.1", 8080, false));
        assert!(!is_allowed_host_tls("127.0.0.1", "127.0.0.1", 8080, false));
        assert!(!is_allowed_host_tls("127.0.0.1:9090", "127.0.0.1", 8080, false));
        assert!(!is_allowed_host_tls("192.168.1.10:8080", "127.0.0.1", 8080, false));
        assert!(is_allowed_host_tls("[::ffff:127.0.0.1]:8080", "127.0.0.1", 8080, false));
        assert!(is_allowed_host_tls("localhost:8080", "0.0.0.0", 8080, false));
        assert!(is_allowed_host_tls("192.168.1.10:8080", "0.0.0.0", 8080, false));
        assert!(!is_allowed_host_tls("evil-rebind.example.com:8080", "0.0.0.0", 8080, false));

        assert!(is_allowed_origin("http://127.0.0.1:8080", "127.0.0.1:8080", "127.0.0.1", 8080, false));
        assert!(!is_allowed_origin("http://192.168.1.50:8080", "192.168.1.10:8080", "0.0.0.0", 8080, false));
        assert!(!is_allowed_origin("http://127.0.0.1:9999", "127.0.0.1:8080", "127.0.0.1", 8080, false));
        assert!(!is_allowed_origin("https://127.0.0.1:8080", "127.0.0.1:8080", "127.0.0.1", 8080, false));

        // Lockout key unifies loopback variants and IPv6 /64 prefixes.
        assert_eq!(
            lockout_key("127.0.0.1".parse().unwrap()),
            lockout_key("127.0.0.2".parse().unwrap())
        );
        assert_eq!(
            lockout_key("127.0.0.1".parse().unwrap()),
            lockout_key("::1".parse().unwrap())
        );
        assert_eq!(
            lockout_key("2001:db8:1:2::1".parse().unwrap()),
            lockout_key("2001:db8:1:2::9999".parse().unwrap())
        );

        // Empty multipart part must not panic.
        assert!(parse_multipart(b"--B\r\n--B--", "B", MAX_QBT_ADD_ITEMS).is_empty());
        let multi = b"--B\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n1\r\n--B\r\nContent-Disposition: form-data; name=\"b\"\r\n\r\n2\r\n--B\r\nContent-Disposition: form-data; name=\"c\"\r\n\r\n3\r\n--B--";
        assert_eq!(parse_multipart(multi, "B", 2).len(), 2);

        let tmp = tempfile::tempdir().unwrap();
        assert!(resolve_jailed_save_dir(tmp.path(), Some("../escape")).is_err());
        assert!(resolve_jailed_save_dir(tmp.path(), Some("/etc")).is_err());
        assert!(resolve_jailed_save_dir(tmp.path(), Some("movies")).is_ok());
    }
}
