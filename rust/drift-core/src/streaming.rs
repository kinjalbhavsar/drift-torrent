use crate::metainfo::{InfoHash, TorrentMeta};
use crate::storage::StorageBackend;
use parking_lot::RwLock;
use rand::rngs::OsRng;
use rand::RngCore;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use subtle::ConstantTimeEq;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Notify;

pub struct StreamTarget {
    pub meta: TorrentMeta,
    pub storage: Arc<dyn StorageBackend>,
    pub have_fn: Arc<dyn Fn() -> Vec<bool> + Send + Sync>,
    pub set_cursor_fn: Arc<dyn Fn(usize, usize) + Send + Sync>,
    pub piece_notify: Arc<Notify>,
}

/// Localhost-only (`127.0.0.1:0`) capability-token HTTP/1.1 streaming server.
/// Supports `HEAD`, `GET`, and `Range: bytes=start-end` (`206 Partial Content`).
pub struct StreamingServer {
    pub port: u16,
    token: String,
    targets: Arc<RwLock<HashMap<InfoHash, Arc<StreamTarget>>>>,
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

        let server = Arc::new(Self {
            port,
            token: token.clone(),
            targets: targets.clone(),
        });

        tokio::spawn(async move {
            loop {
                let Ok((stream, _)) = listener.accept().await else {
                    continue;
                };
                let t = targets.clone();
                let tok = token.clone();
                tokio::spawn(async move {
                    let _ = handle_client(stream, &tok, t).await;
                });
            }
        });

        Ok(server)
    }

    pub fn register(&self, target: Arc<StreamTarget>) {
        self.targets.write().insert(target.meta.info_hash, target);
    }

    pub fn unregister(&self, info_hash: &InfoHash) {
        self.targets.write().remove(info_hash);
    }

    pub fn stream_url(&self, info_hash_hex: &str, file_index: usize, filename: &str) -> String {
        let safe_name: String = filename
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        format!(
            "http://127.0.0.1:{}/stream/{}/{}/{}/{}",
            self.port, self.token, info_hash_hex, file_index, safe_name
        )
    }
}

async fn handle_client(
    mut stream: TcpStream,
    expected_token: &str,
    targets: Arc<RwLock<HashMap<InfoHash, Arc<StreamTarget>>>>,
) -> std::io::Result<()> {
    let mut header_buf = Vec::with_capacity(1024);
    let mut b = [0u8; 256];
    loop {
        let n = stream.read(&mut b).await?;
        if n == 0 {
            return Ok(());
        }
        header_buf.extend_from_slice(&b[..n]);
        if header_buf.windows(4).any(|w| w == b"\r\n\r\n") || header_buf.len() > 8192 {
            break;
        }
    }
    let req_text = String::from_utf8_lossy(&header_buf);
    let mut lines = req_text.lines();
    let request_line = lines.next().unwrap_or("");
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");

    if method != "GET" && method != "HEAD" {
        return send_simple(&mut stream, "405 Method Not Allowed", "Method not allowed").await;
    }

    let segs: Vec<&str> = path.trim_start_matches('/').split('/').collect();
    if segs.len() < 4 || segs[0] != "stream" {
        return send_simple(&mut stream, "404 Not Found", "Not found").await;
    }
    let token_ok: bool = segs[1].as_bytes().ct_eq(expected_token.as_bytes()).into();
    if !token_ok {
        return send_simple(&mut stream, "403 Forbidden", "Invalid stream token").await;
    }
    let Ok(ih_bytes) = hex::decode(segs[2]) else {
        return send_simple(&mut stream, "400 Bad Request", "Invalid info hash").await;
    };
    if ih_bytes.len() != 20 {
        return send_simple(&mut stream, "400 Bad Request", "Invalid info hash").await;
    }
    let mut ih = [0u8; 20];
    ih.copy_from_slice(&ih_bytes);
    let Ok(file_idx) = segs[3].parse::<usize>() else {
        return send_simple(&mut stream, "400 Bad Request", "Invalid file index").await;
    };

    let target = {
        let guard = targets.read();
        guard.get(&ih).cloned()
    };
    let Some(target) = target else {
        return send_simple(&mut stream, "404 Not Found", "Torrent not found").await;
    };
    let Some(file) = target.meta.files.get(file_idx).cloned() else {
        return send_simple(&mut stream, "404 Not Found", "File not found").await;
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
        stream.write_all(hdr.as_bytes()).await?;
        return Ok(());
    }

    let (start, end, is_partial) = match parse_range(range_hdr.as_deref(), total) {
        Some((s, e)) => (s, e, true),
        None if range_hdr.is_some() => {
            let hdr = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total}\r\nConnection: close\r\n\r\n"
            );
            stream.write_all(hdr.as_bytes()).await?;
            return Ok(());
        }
        None => (0, total - 1, false),
    };

    let content_len = end - start + 1;
    let mime = guess_mime(&file.relative_path);
    let status = if is_partial {
        "206 Partial Content"
    } else {
        "200 OK"
    };
    let mut hdr = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {mime}\r\nAccept-Ranges: bytes\r\nContent-Length: {content_len}\r\nCache-Control: no-store\r\nConnection: close\r\n"
    );
    if is_partial {
        hdr.push_str(&format!("Content-Range: bytes {start}-{end}/{total}\r\n"));
    }
    hdr.push_str("\r\n");
    stream.write_all(hdr.as_bytes()).await?;

    if method == "HEAD" {
        return Ok(());
    }

    let mut pos = start;
    let piece_len = target.meta.piece_length;
    let chunk_size: u64 = 64 * 1024;

    while pos <= end {
        let abs_byte = file.offset + pos;
        let needed_piece = (abs_byte / piece_len) as usize;
        // Inform picker to prioritize streaming cursor + lookahead window (~8 pieces).
        (target.set_cursor_fn)(needed_piece, 8);

        // Wait until the piece containing `abs_byte` is verified.
        let mut waited = 0u32;
        loop {
            let have = (target.have_fn)();
            if have.get(needed_piece).copied().unwrap_or(false) {
                break;
            }
            if waited >= 120 {
                // Timed out waiting for peer data after 60s
                return Ok(());
            }
            let _ = tokio::time::timeout(
                Duration::from_millis(500),
                target.piece_notify.notified(),
            )
            .await;
            waited += 1;
        }

        let piece_end_in_file = (((needed_piece as u64 + 1) * piece_len).saturating_sub(file.offset))
            .min(file.length);
        let max_here = (end + 1).min(piece_end_in_file);
        let mut cur = pos;
        while cur < max_here {
            let take = chunk_size.min(max_here - cur);
            let data = target
                .storage
                .read_file_range(file_idx, cur, take)
                .unwrap_or_default();
            if data.is_empty() {
                return Ok(());
            }
            if stream.write_all(&data).await.is_err() {
                // Media player seeked away or closed connection.
                return Ok(());
            }
            cur += data.len() as u64;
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

async fn send_simple(stream: &mut TcpStream, status: &str, body: &str) -> std::io::Result<()> {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(resp.as_bytes()).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metainfo::{create_torrent, CreateTorrentOptions, FilePriority};
    use crate::storage::PosixStorage;
    use std::fs;
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[tokio::test]
    async fn streaming_server_serves_206_range_and_rejects_bad_token() {
        let src = tempfile::tempdir().unwrap();
        let file_path = src.path().join("video.mp4");
        let payload: Vec<u8> = (0..40_000u32).map(|i| (i % 251) as u8).collect();
        fs::write(&file_path, &payload).unwrap();

        let (_, meta, _) = create_torrent(
            &file_path,
            CreateTorrentOptions {
                piece_length: 16_384,
                trackers: vec![],
                comment: None,
                is_private: false,
                name_override: None,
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
        let lc = last_cursor.clone();
        let server = StreamingServer::start().await.unwrap();
        server.register(Arc::new(StreamTarget {
            meta: meta.clone(),
            storage,
            have_fn: Arc::new(move || vec![true; 3]),
            set_cursor_fn: Arc::new(move |start, _| {
                lc.store(start, Ordering::SeqCst);
            }),
            piece_notify: Arc::new(Notify::new()),
        }));

        let url = server.stream_url(&meta.info_hash_hex(), 0, "video.mp4");
        let path = url.split(&format!(":{}", server.port)).nth(1).unwrap();

        // Valid Range request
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
        assert!(hdr.contains("Content-Range: bytes 20000-20099/40000"));
        assert_eq!(&resp[split + 4..], &payload[20_000..20_100]);
        assert_eq!(last_cursor.load(Ordering::SeqCst), 1);

        // Bad token rejected with 403
        let bad_path = format!("/stream/deadbeefdeadbeef/{}/0/video.mp4", meta.info_hash_hex());
        let mut s2 = TcpStream::connect(("127.0.0.1", server.port)).await.unwrap();
        s2.write_all(format!("GET {bad_path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").as_bytes())
            .await
            .unwrap();
        let mut resp2 = String::new();
        s2.read_to_string(&mut resp2).await.unwrap();
        assert!(resp2.starts_with("HTTP/1.1 403 Forbidden"));
    }
}
