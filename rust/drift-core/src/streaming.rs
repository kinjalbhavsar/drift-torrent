use crate::metainfo::{InfoHash, TorrentMeta};
use crate::storage::StorageBackend;
use parking_lot::RwLock;
use rand::rngs::OsRng;
use rand::RngCore;
use std::collections::HashMap;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{watch, Notify};

const HEADER_READ_TIMEOUT: Duration = Duration::from_secs(10);
const WRITE_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_CAST_LISTENERS_PER_TORRENT: usize = 8;
const MAX_LOCAL_STREAM_CONNS: usize = 32;
const MAX_CAST_STREAM_CONNS: usize = 16;

pub struct StreamTarget {
    pub meta: Arc<TorrentMeta>,
    pub storage: Arc<dyn StorageBackend>,
    pub has_piece_fn: Arc<dyn Fn(usize) -> bool + Send + Sync>,
    pub set_cursor_fn: Arc<dyn Fn(usize, usize) + Send + Sync>,
    pub clear_cursor_fn: Arc<dyn Fn() + Send + Sync>,
    pub ensure_unskipped_fn:
        Arc<dyn Fn(usize, Instant) -> std::result::Result<(), String> + Send + Sync>,
    pub piece_notify: Arc<Notify>,
    pub active_streams: AtomicUsize,
}

struct StreamWindowGuard {
    target: Arc<StreamTarget>,
}

impl StreamWindowGuard {
    fn acquire(target: Arc<StreamTarget>) -> Self {
        target.active_streams.fetch_add(1, Ordering::SeqCst);
        Self { target }
    }
}

impl Drop for StreamWindowGuard {
    fn drop(&mut self) {
        if self.target.active_streams.fetch_sub(1, Ordering::SeqCst) == 1 {
            (self.target.clear_cursor_fn)();
        }
    }
}

/// Localhost-only (`127.0.0.1:0`) capability-token HTTP/1.1 streaming server.
/// Supports `HEAD`, `GET`, `Range: bytes=start-end` (`206 Partial Content`), auto-unskip,
/// header/write timeouts, `spawn_blocking` disk reads, ref-counted seek-window cleanup, and bounded LAN cast URLs.
pub struct StreamingServer {
    pub port: u16,
    token: String,
    targets: Arc<RwLock<HashMap<InfoHash, Arc<StreamTarget>>>>,
    cast_stops: Arc<RwLock<HashMap<InfoHash, Vec<watch::Sender<bool>>>>>,
    shutdown_tx: watch::Sender<bool>,
}

fn is_allowed_lan_bind_ip(ip: std::net::IpAddr) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => v4.is_loopback() || v4.is_private() || v4.is_link_local(),
        std::net::IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return mapped.is_loopback() || mapped.is_private() || mapped.is_link_local();
            }
            let s0 = v6.segments()[0];
            v6.is_loopback() || (s0 & 0xfe00) == 0xfc00 || (s0 & 0xffc0) == 0xfe80
        }
    }
}

impl StreamingServer {
    pub async fn start() -> std::io::Result<Arc<Self>> {
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let port = listener.local_addr()?.port();
        let mut tok_bytes = [0u8; 16];
        OsRng.fill_bytes(&mut tok_bytes);
        let token = hex::encode(tok_bytes);
        let targets: Arc<RwLock<HashMap<InfoHash, Arc<StreamTarget>>>> =
            Arc::new(RwLock::new(HashMap::new()));
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let conn_sem = Arc::new(tokio::sync::Semaphore::new(MAX_LOCAL_STREAM_CONNS));

        let server = Arc::new(Self {
            port,
            token: token.clone(),
            targets: targets.clone(),
            cast_stops: Arc::new(RwLock::new(HashMap::new())),
            shutdown_tx,
        });

        let stop_parent = server.shutdown_tx.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    res = listener.accept() => {
                        let Ok((stream, _)) = res else {
                            tokio::time::sleep(Duration::from_millis(50)).await;
                            continue;
                        };
                        let Ok(permit) = conn_sem.clone().try_acquire_owned() else {
                            drop(stream);
                            continue;
                        };
                        let t = targets.clone();
                        let tok = token.clone();
                        let c_stop = stop_parent.subscribe();
                        tokio::spawn(async move {
                            let _permit = permit;
                            let _ = handle_client(stream, &tok, None, t, c_stop, None, None).await;
                        });
                    }
                }
            }
        });

        Ok(server)
    }

    pub fn register(&self, target: Arc<StreamTarget>) {
        self.targets.write().insert(target.meta.info_hash, target);
    }

    pub fn unregister(&self, info_hash: &InfoHash) {
        self.targets.write().remove(info_hash);
        if let Some(stops) = self.cast_stops.write().remove(info_hash) {
            for tx in stops {
                let _ = tx.send(true);
            }
        }
    }

    /// Immediately terminate all active LAN cast listeners and in-flight cast streams (VPN/proxy kill switch).
    pub fn stop_all_casts(&self) {
        for (_, stops) in self.cast_stops.write().drain() {
            for tx in stops {
                let _ = tx.send(true);
            }
        }
    }

    pub fn shutdown(&self) {
        let _ = self.shutdown_tx.send(true);
        self.targets.write().clear();
        self.stop_all_casts();
    }

    pub fn stream_url(&self, info_hash_hex: &str, file_index: usize, filename: &str) -> String {
        let safe_name = sanitize_stream_name(filename);
        format!(
            "http://127.0.0.1:{}/stream/{}/{}/{}/{}",
            self.port, self.token, info_hash_hex, file_index, safe_name
        )
    }

    /// Spawn an ephemeral, expiring, single-file LAN cast HTTP endpoint bound only to `bind_ip:0`.
    /// Never exposes the localhost primary token or other torrents/files, and stops on `unregister()` or `stop_all_casts()`.
    #[allow(clippy::too_many_arguments)]
    pub async fn create_lan_cast_url(
        &self,
        bind_ip: &str,
        info_hash: InfoHash,
        info_hash_hex: &str,
        file_index: usize,
        filename: &str,
        ttl_secs: u64,
        gate: Arc<crate::proxy::NetworkGate>,
    ) -> std::io::Result<String> {
        if gate.is_lan_discovery_blocked() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                "LAN cast blocked by VPN or proxy settings",
            ));
        }
        let parsed_ip: std::net::IpAddr = bind_ip
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']')
            .parse()
            .map_err(|_| std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid LAN bind IP"))?;
        if parsed_ip.is_unspecified() || !is_allowed_lan_bind_ip(parsed_ip) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "LAN cast bind IP must be a private, link-local, or loopback address",
            ));
        }
        let target = self
            .targets
            .read()
            .get(&info_hash)
            .cloned()
            .ok_or_else(|| std::io::Error::new(std::io::ErrorKind::NotFound, "torrent not found"))?;
        let listener = TcpListener::bind(std::net::SocketAddr::new(parsed_ip, 0)).await?;
        let port = listener.local_addr()?.port();
        let mut tok_bytes = [0u8; 16];
        OsRng.fill_bytes(&mut tok_bytes);
        let cast_token = hex::encode(tok_bytes);
        let expires_at = Instant::now() + Duration::from_secs(ttl_secs.clamp(30, 86_400));
        let mut scoped: HashMap<InfoHash, Arc<StreamTarget>> = HashMap::new();
        scoped.insert(info_hash, target);
        let scoped_arc = Arc::new(RwLock::new(scoped));
        let tok_c = cast_token.clone();
        let (stop_tx, mut stop_rx) = watch::channel(false);
        let cast_sem = Arc::new(tokio::sync::Semaphore::new(MAX_CAST_STREAM_CONNS));
        {
            let mut map = self.cast_stops.write();
            let list = map.entry(info_hash).or_default();
            list.retain(|tx| !tx.is_closed());
            if list.len() >= MAX_CAST_LISTENERS_PER_TORRENT {
                let oldest = list.remove(0);
                let _ = oldest.send(true);
            }
            list.push(stop_tx.clone());
        }

        let gate_c = gate.clone();
        tokio::spawn(async move {
            loop {
                if Instant::now() >= expires_at || *stop_rx.borrow() || gate_c.is_lan_discovery_blocked() {
                    break;
                }
                let remaining = expires_at.saturating_duration_since(Instant::now());
                tokio::select! {
                    _ = stop_rx.changed() => {
                        if *stop_rx.borrow() {
                            break;
                        }
                    }
                    r = tokio::time::timeout(remaining, listener.accept()) => {
                        match r {
                            Ok(Ok((stream, _))) => {
                                if gate_c.is_lan_discovery_blocked() || Instant::now() >= expires_at {
                                    drop(stream);
                                    break;
                                }
                                let Ok(permit) = cast_sem.clone().try_acquire_owned() else {
                                    drop(stream);
                                    continue;
                                };
                                let t = scoped_arc.clone();
                                let tok = tok_c.clone();
                                let c_stop = stop_tx.subscribe();
                                let g_client = gate_c.clone();
                                tokio::spawn(async move {
                                    let _permit = permit;
                                    let _ = handle_client(
                                        stream,
                                        &tok,
                                        Some((info_hash, file_index)),
                                        t,
                                        c_stop,
                                        Some(expires_at),
                                        Some(g_client),
                                    )
                                    .await;
                                });
                            }
                            Ok(Err(_)) => {
                                tokio::time::sleep(Duration::from_millis(50)).await;
                                continue;
                            }
                            Err(_) => break,
                        }
                    }
                }
            }
        });

        let safe_name = sanitize_stream_name(filename);
        let host_fmt = match parsed_ip {
            std::net::IpAddr::V6(v6) => format!("[{v6}]"),
            std::net::IpAddr::V4(v4) => v4.to_string(),
        };
        Ok(format!(
            "http://{host_fmt}:{port}/stream/{cast_token}/{info_hash_hex}/{file_index}/{safe_name}"
        ))
    }
}

fn sanitize_stream_name(filename: &str) -> String {
    filename
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
                c
            } else {
                '_'
            }
        })
        .collect()
}

async fn write_with_timeout(stream: &mut TcpStream, data: &[u8]) -> std::io::Result<()> {
    tokio::time::timeout(WRITE_TIMEOUT, stream.write_all(data))
        .await
        .map_err(|_| std::io::Error::new(std::io::ErrorKind::TimedOut, "stream write timeout"))?
}

async fn handle_client(
    mut stream: TcpStream,
    expected_token: &str,
    scope_lock: Option<(InfoHash, usize)>,
    targets: Arc<RwLock<HashMap<InfoHash, Arc<StreamTarget>>>>,
    mut stop_rx: watch::Receiver<bool>,
    expires_at: Option<Instant>,
    gate: Option<Arc<crate::proxy::NetworkGate>>,
) -> std::io::Result<()> {
    let mut header_buf = Vec::with_capacity(1024);
    let mut b = [0u8; 256];
    let deadline = tokio::time::sleep(HEADER_READ_TIMEOUT);
    tokio::pin!(deadline);
    loop {
        if *stop_rx.borrow()
            || expires_at.is_some_and(|t| Instant::now() >= t)
            || gate.as_ref().is_some_and(|g| g.is_lan_discovery_blocked())
        {
            return Ok(());
        }
        tokio::select! {
            biased;
            _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
            _ = &mut deadline => return Ok(()),
            r = stream.read(&mut b) => {
                let n = r?;
                if n == 0 {
                    return Ok(());
                }
                header_buf.extend_from_slice(&b[..n]);
                if header_buf.windows(4).any(|w| w == b"\r\n\r\n") {
                    break;
                }
                if header_buf.len() > 8192 {
                    return send_simple(
                        &mut stream,
                        "431 Request Header Fields Too Large",
                        "Headers too large",
                        &mut stop_rx,
                    )
                    .await;
                }
            }
        }
    }
    let req_text = String::from_utf8_lossy(&header_buf);
    let mut lines = req_text.lines();
    let request_line = lines.next().unwrap_or("");
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");

    if method != "GET" && method != "HEAD" {
        return send_simple(&mut stream, "405 Method Not Allowed", "Method not allowed", &mut stop_rx).await;
    }

    let segs: Vec<&str> = path.trim_start_matches('/').split('/').collect();
    if segs.len() < 4 || segs[0] != "stream" {
        return send_simple(&mut stream, "404 Not Found", "Not found", &mut stop_rx).await;
    }
    let token_ok: bool = segs[1].as_bytes().ct_eq(expected_token.as_bytes()).into();
    if !token_ok {
        return send_simple(&mut stream, "403 Forbidden", "Invalid stream token", &mut stop_rx).await;
    }
    let Ok(ih_bytes) = hex::decode(segs[2]) else {
        return send_simple(&mut stream, "400 Bad Request", "Invalid info hash", &mut stop_rx).await;
    };
    if ih_bytes.len() != 20 {
        return send_simple(&mut stream, "400 Bad Request", "Invalid info hash", &mut stop_rx).await;
    }
    let mut ih = [0u8; 20];
    ih.copy_from_slice(&ih_bytes);
    let Ok(file_idx) = segs[3].parse::<usize>() else {
        return send_simple(&mut stream, "400 Bad Request", "Invalid file index", &mut stop_rx).await;
    };
    if let Some((allowed_ih, allowed_file)) = scope_lock {
        if ih != allowed_ih || file_idx != allowed_file {
            return send_simple(&mut stream, "403 Forbidden", "Out of cast scope", &mut stop_rx).await;
        }
    }

    let target = targets.read().get(&ih).cloned();
    let Some(target) = target else {
        return send_simple(&mut stream, "404 Not Found", "Torrent not found", &mut stop_rx).await;
    };
    let Some(file) = target.meta.files.get(file_idx).cloned() else {
        return send_simple(&mut stream, "404 Not Found", "File not found", &mut stop_rx).await;
    };

    let range_hdr = lines.find_map(|line| {
        let (k, v) = line.split_once(':')?;
        if k.eq_ignore_ascii_case("range") {
            Some(v.trim().to_string())
        } else {
            None
        }
    });

    let total = file.length;
    if total == 0 {
        let hdr = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        tokio::select! {
            biased;
            _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
            r = write_with_timeout(&mut stream, hdr.as_bytes()) => r?,
        }
        return Ok(());
    }

    let (start, end, is_partial) = match parse_range(range_hdr.as_deref(), total) {
        Some((s, e)) => (s, e, true),
        None if range_hdr.is_some() => {
            let hdr = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total}\r\nConnection: close\r\n\r\n"
            );
            tokio::select! {
                biased;
                _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
                r = write_with_timeout(&mut stream, hdr.as_bytes()) => r?,
            }
            return Ok(());
        }
        None => (0, total - 1, false),
    };

    // Ensure auto-unskip completes before sending headers so materialization finishes cleanly.
    if method != "HEAD" {
        let cb = target.ensure_unskipped_fn.clone();
        let deadline = Instant::now() + Duration::from_secs(3);
        let unskip_res = tokio::select! {
            biased;
            _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
            r = tokio::time::timeout(
                Duration::from_secs(3),
                tokio::task::spawn_blocking(move || (cb)(file_idx, deadline)),
            ) => r,
        };
        match unskip_res {
            Ok(Ok(Ok(()))) => {}
            _ => {
                let hdr = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nConnection: close\r\n\r\n";
                tokio::select! {
                    biased;
                    _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
                    r = write_with_timeout(&mut stream, hdr.as_bytes()) => r?,
                }
                return Ok(());
            }
        }
    }

    let content_len = end - start + 1;
    let mime = guess_mime(&file.relative_path);
    let status = if is_partial {
        "206 Partial Content"
    } else {
        "200 OK"
    };
    let mut hdr = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {mime}\r\nAccept-Ranges: bytes\r\nContent-Length: {content_len}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n"
    );
    if is_partial {
        hdr.push_str(&format!("Content-Range: bytes {start}-{end}/{total}\r\n"));
    }
    hdr.push_str("\r\n");
    tokio::select! {
        biased;
        _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
        r = write_with_timeout(&mut stream, hdr.as_bytes()) => r?,
    }

    if method == "HEAD" {
        return Ok(());
    }

    let _guard = StreamWindowGuard::acquire(target.clone());

    let mut pos = start;
    let piece_len = target.meta.piece_length;
    let chunk_size: u64 = 64 * 1024;

    while pos <= end {
        if *stop_rx.borrow()
            || expires_at.is_some_and(|t| Instant::now() >= t)
            || gate.as_ref().is_some_and(|g| g.is_lan_discovery_blocked())
        {
            return Ok(());
        }
        let abs_byte = file.offset + pos;
        let needed_piece = (abs_byte / piece_len) as usize;
        (target.set_cursor_fn)(needed_piece, 8);

        let wait_deadline = Instant::now() + Duration::from_secs(60);
        loop {
            if *stop_rx.borrow()
                || expires_at.is_some_and(|t| Instant::now() >= t)
                || gate.as_ref().is_some_and(|g| g.is_lan_discovery_blocked())
            {
                return Ok(());
            }
            if (target.has_piece_fn)(needed_piece) {
                break;
            }
            if Instant::now() >= wait_deadline {
                return Ok(());
            }
            let _ = tokio::time::timeout(
                Duration::from_millis(500).min(wait_deadline.saturating_duration_since(Instant::now())),
                target.piece_notify.notified(),
            )
            .await;
        }

        let piece_end_in_file = (((needed_piece as u64 + 1) * piece_len).saturating_sub(file.offset))
            .min(file.length);
        let max_here = (end + 1).min(piece_end_in_file);
        let mut cur = pos;
        while cur < max_here {
            if *stop_rx.borrow()
                || expires_at.is_some_and(|t| Instant::now() >= t)
                || gate.as_ref().is_some_and(|g| g.is_lan_discovery_blocked())
            {
                return Ok(());
            }
            let take = chunk_size.min(max_here - cur);
            // Retry briefly if async sidecar materialization after unskip is still completing (P2-R1).
            let mut read_res = Vec::new();
            let mat_deadline = Instant::now() + Duration::from_secs(2);
            loop {
                let st = target.storage.clone();
                let res = tokio::task::spawn_blocking(move || st.read_file_range(file_idx, cur, take))
                    .await
                    .ok()
                    .and_then(|r| r.ok())
                    .unwrap_or_default();
                if !res.is_empty() {
                    read_res = res;
                    break;
                }
                if Instant::now() >= mat_deadline || *stop_rx.borrow() {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
            if read_res.is_empty() {
                return Ok(());
            }
            let wr = tokio::select! {
                biased;
                _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => return Ok(()),
                r = write_with_timeout(&mut stream, &read_res) => r,
            };
            if wr.is_err() {
                return Ok(());
            }
            cur += read_res.len() as u64;
        }
        pos = max_here;
    }

    Ok(())
}

fn parse_range(hdr: Option<&str>, total: u64) -> Option<(u64, u64)> {
    let h = hdr?.trim();
    let spec = h.strip_prefix("bytes=")?;
    let first = spec.split(',').next()?.trim();
    let (s_str, e_str) = first.split_once('-')?;
    if s_str.is_empty() {
        let suffix = e_str.parse::<u64>().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = total.saturating_sub(suffix);
        Some((start, total - 1))
    } else {
        let start = s_str.parse::<u64>().ok()?;
        if start >= total {
            return None;
        }
        let end = if e_str.is_empty() {
            total - 1
        } else {
            e_str.parse::<u64>().ok()?.min(total - 1)
        };
        if end < start {
            None
        } else {
            Some((start, end))
        }
    }
}

fn guess_mime(path: &str) -> &'static str {
    let lower = path.to_ascii_lowercase();
    if lower.ends_with(".mp4") || lower.ends_with(".m4v") {
        "video/mp4"
    } else if lower.ends_with(".mkv") {
        "video/x-matroska"
    } else if lower.ends_with(".webm") {
        "video/webm"
    } else if lower.ends_with(".avi") {
        "video/x-msvideo"
    } else if lower.ends_with(".mp3") {
        "audio/mpeg"
    } else if lower.ends_with(".flac") {
        "audio/flac"
    } else if lower.ends_with(".ogg") {
        "audio/ogg"
    } else if lower.ends_with(".wav") {
        "audio/wav"
    } else if lower.ends_with(".m4a") {
        "audio/mp4"
    } else if lower.ends_with(".srt") {
        "application/x-subrip"
    } else if lower.ends_with(".vtt") {
        "text/vtt"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".png") {
        "image/png"
    } else if lower.ends_with(".pdf") {
        "application/pdf"
    } else {
        "application/octet-stream"
    }
}

async fn send_simple(
    stream: &mut TcpStream,
    status: &str,
    body: &str,
    stop_rx: &mut watch::Receiver<bool>,
) -> std::io::Result<()> {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    tokio::select! {
        biased;
        _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => Ok(()),
        r = tokio::time::timeout(Duration::from_secs(10), stream.write_all(resp.as_bytes())) => {
            r.map_err(|_| std::io::Error::new(std::io::ErrorKind::TimedOut, "stream response write timed out"))?
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metainfo::{create_torrent, CreateTorrentOptions, FilePriority};
    use crate::storage::PosixStorage;
    use std::fs;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    #[tokio::test]
    async fn streaming_server_serves_206_range_clears_window_and_casts() {
        let src = tempfile::tempdir().unwrap();
        let file_path = src.path().join("video.mp4");
        let payload: Vec<u8> = (0..40_000u32).map(|i| (i % 251) as u8).collect();
        fs::write(&file_path, &payload).unwrap();

        let (_, meta, _) = create_torrent(
            &file_path,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();

        let storage = PosixStorage::new(
            src.path().to_path_buf(),
            &meta,
            vec![FilePriority::Normal],
        )
        .unwrap();
        let last_cursor = Arc::new(AtomicUsize::new(999));
        let cleared = Arc::new(AtomicBool::new(false));
        let unskipped = Arc::new(AtomicBool::new(false));
        let lc = last_cursor.clone();
        let cl = cleared.clone();
        let us = unskipped.clone();

        let server = StreamingServer::start().await.unwrap();
        server.register(Arc::new(StreamTarget {
            meta: Arc::new(meta.clone()),
            storage,
            has_piece_fn: Arc::new(|idx| idx < 3),
            set_cursor_fn: Arc::new(move |start, _| {
                lc.store(start, Ordering::SeqCst);
            }),
            clear_cursor_fn: Arc::new(move || {
                cl.store(true, Ordering::SeqCst);
            }),
            ensure_unskipped_fn: Arc::new(move |_, _| {
                us.store(true, Ordering::SeqCst);
                Ok(())
            }),
            piece_notify: Arc::new(Notify::new()),
            active_streams: AtomicUsize::new(0),
        }));

        let url = server.stream_url(&meta.info_hash_hex(), 0, "video.mp4");
        let path = url.split(&format!(":{}", server.port)).nth(1).unwrap();

        let mut s = TcpStream::connect(("127.0.0.1", server.port)).await.unwrap();
        let req = format!(
            "GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=20000-20099\r\n\r\n"
        );
        s.write_all(req.as_bytes()).await.unwrap();
        let mut resp = Vec::new();
        s.read_to_end(&mut resp).await.unwrap();
        let split = resp.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
        let hdr = String::from_utf8_lossy(&resp[..split]);
        assert!(hdr.starts_with("HTTP/1.1 206 Partial Content"));
        assert_eq!(&resp[split + 4..], &payload[20_000..20_100]);
        assert_eq!(last_cursor.load(Ordering::SeqCst), 1);
        tokio::time::sleep(Duration::from_millis(20)).await;
        assert!(cleared.load(Ordering::SeqCst));
        assert!(unskipped.load(Ordering::SeqCst));

        // Ephemeral cast URL scoped strictly to file 0
        let gate = crate::proxy::NetworkGate::new();
        assert!(server
            .create_lan_cast_url("8.8.8.8", meta.info_hash, &meta.info_hash_hex(), 0, "video.mp4", 60, gate.clone())
            .await
            .is_err());
        let cast_url = server
            .create_lan_cast_url("127.0.0.1", meta.info_hash, &meta.info_hash_hex(), 0, "video.mp4", 60, gate)
            .await
            .unwrap();
        assert!(cast_url.contains("http://127.0.0.1:"));
    }

    #[tokio::test]
    async fn streaming_server_returns_503_when_unskip_fails() {
        let src = tempfile::tempdir().unwrap();
        let file_path = src.path().join("video.mp4");
        fs::write(&file_path, vec![1u8; 32_768]).unwrap();
        let (_, meta, _) = create_torrent(
            &file_path,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let storage = PosixStorage::new(
            src.path().to_path_buf(),
            &meta,
            vec![FilePriority::Skip],
        )
        .unwrap();
        let server = StreamingServer::start().await.unwrap();
        server.register(Arc::new(StreamTarget {
            meta: Arc::new(meta.clone()),
            storage,
            has_piece_fn: Arc::new(|_| true),
            set_cursor_fn: Arc::new(|_, _| {}),
            clear_cursor_fn: Arc::new(|| {}),
            ensure_unskipped_fn: Arc::new(|_, _| Err("disk full".into())),
            piece_notify: Arc::new(Notify::new()),
            active_streams: AtomicUsize::new(0),
        }));
        let url = server.stream_url(&meta.info_hash_hex(), 0, "video.mp4");
        let path = url.split(&format!(":{}", server.port)).nth(1).unwrap();
        let mut s = TcpStream::connect(("127.0.0.1", server.port)).await.unwrap();
        let req = format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
        s.write_all(req.as_bytes()).await.unwrap();
        let mut resp = Vec::new();
        s.read_to_end(&mut resp).await.unwrap();
        let hdr = String::from_utf8_lossy(&resp);
        assert!(hdr.starts_with("HTTP/1.1 503 Service Unavailable"), "got: {hdr}");
    }
}
