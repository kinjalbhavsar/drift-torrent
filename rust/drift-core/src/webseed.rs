use crate::error::{DriftError, Result};
use crate::http_client::{http_get, HttpGetOptions};
use crate::metainfo::TorrentMeta;
use crate::proxy::NetworkGate;
use std::time::Duration;

const WEBSEED_TIMEOUT: Duration = Duration::from_secs(15);

/// Download and hash-verify a single piece from a BEP 19 HTTP/HTTPS GetRight web seed.
pub async fn fetch_piece(
    base_url: &str,
    meta: &TorrentMeta,
    piece_index: usize,
    gate: &NetworkGate,
    anonymous: bool,
    https_only: bool,
    block_private_ips: bool,
) -> Result<Vec<u8>> {
    gate.check_vpn()?;
    let piece_len = meta.piece_size(piece_index) as usize;
    if piece_len == 0 {
        return Err(DriftError::InvalidArgument("empty piece".into()));
    }
    let abs_start = piece_index as u64 * meta.piece_length;
    let abs_end = abs_start + piece_len as u64;
    let mut piece_buf = vec![0u8; piece_len];

    for f in &meta.files {
        if f.length == 0 {
            continue;
        }
        let f_end = f.offset + f.length;
        if f_end <= abs_start {
            continue;
        }
        if f.offset >= abs_end {
            break;
        }
        let ov_start = abs_start.max(f.offset);
        let ov_end = abs_end.min(f_end);
        if f.is_padding {
            continue; // BEP 47 padding stays zero-filled
        }
        let file_start = ov_start - f.offset;
        let file_end_inclusive = ov_end - f.offset - 1;
        let need_len = (ov_end - ov_start) as usize;
        let target_url = if meta.is_multi_file || base_url.ends_with('/') {
            let mut parsed = url::Url::parse(base_url)
                .map_err(|e| DriftError::Network(format!("invalid webseed URL: {e}")))?;
            {
                let mut segs = parsed
                    .path_segments_mut()
                    .map_err(|_| DriftError::Network("webseed URL cannot be a base".into()))?;
                segs.pop_if_empty();
                if !f.raw_path.is_empty() {
                    for part in &f.raw_path {
                        if !part.is_empty() {
                            segs.push(part);
                        }
                    }
                } else {
                    for part in f.relative_path.split('/') {
                        if !part.is_empty() {
                            segs.push(part);
                        }
                    }
                }
            }
            parsed.to_string()
        } else {
            base_url.to_string()
        };
        let range = format!("bytes={file_start}-{file_end_inclusive}");
        let resp = http_get(
            &target_url,
            gate,
            HttpGetOptions {
                max_bytes: need_len + 1024,
                timeout: WEBSEED_TIMEOUT,
                anonymous,
                https_only,
                block_private_ips,
                range_header: Some(&range),
                accept_gzip: false,
                follow_redirects: true,
            },
        )
        .await?;
        if resp.status != 206 && !(resp.status == 200 && file_start == 0 && resp.body.len() == need_len) {
            return Err(DriftError::Network(format!(
                "webseed HTTP status {} for range {range}",
                resp.status
            )));
        }
        if resp.body.len() != need_len {
            return Err(DriftError::Network("webseed short/oversized range body".into()));
        }
        let buf_off = (ov_start - abs_start) as usize;
        piece_buf[buf_off..buf_off + need_len].copy_from_slice(&resp.body);
    }

    if !meta.verify_piece_bytes(piece_index, &piece_buf) {
        return Err(DriftError::Network(format!(
            "webseed piece {piece_index} failed integrity check"
        )));
    }
    Ok(piece_buf)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metainfo::{create_torrent, CreateTorrentOptions};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn webseed_fetches_and_verifies_piece_range() {
        let tmp = tempfile::tempdir().unwrap();
        let fp = tmp.path().join("asset.bin");
        let payload: Vec<u8> = (0..40_000u32).map(|i| (i % 241) as u8).collect();
        std::fs::write(&fp, &payload).unwrap();
        let (_, meta, _) = create_torrent(
            &fp,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let data = payload.clone();
        let srv = tokio::spawn(async move {
            let (mut s, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 1024];
            let n = s.read(&mut buf).await.unwrap();
            let req = String::from_utf8_lossy(&buf[..n]);
            assert!(req.contains("Range: bytes=16384-32767"));
            let slice = &data[16_384..32_768];
            let hdr = format!(
                "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 16384-32767/40000\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                slice.len()
            );
            s.write_all(hdr.as_bytes()).await.unwrap();
            s.write_all(slice).await.unwrap();
        });

        let gate = NetworkGate::new();
        let got = fetch_piece(
            &format!("http://127.0.0.1:{port}/asset.bin"),
            &meta,
            1,
            &gate,
            true,
            false,
            false,
        )
        .await
        .unwrap();
        assert_eq!(got, &payload[16_384..32_768]);
        srv.await.unwrap();
    }
}
