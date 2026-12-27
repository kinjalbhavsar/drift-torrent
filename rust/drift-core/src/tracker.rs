use crate::bencode::{self, BValue};
use crate::error::{DriftError, Result};
use crate::metainfo::{percent_encode_raw, InfoHash};
use crate::proxy::{connect_tracker_tcp, NetworkGate};
use crate::wire::{decode_compact_v4, decode_compact_v6};
use rand::rngs::OsRng;
use rand::RngCore;
use rustls::ClientConfig;
use rustls_pki_types::ServerName;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::UdpSocket;
use tokio_rustls::TlsConnector;
use url::Url;

const UDP_MAGIC_PROTOCOL_ID: u64 = 0x41727101980;
const TRACKER_TIMEOUT: Duration = Duration::from_secs(12);
const MAX_REDIRECTS: usize = 5;
const MAX_TRACKER_BODY: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AnnounceEvent {
    None = 0,
    Completed = 1,
    Started = 2,
    Stopped = 3,
}

impl AnnounceEvent {
    fn as_str(&self) -> Option<&'static str> {
        match self {
            AnnounceEvent::None => None,
            AnnounceEvent::Completed => Some("completed"),
            AnnounceEvent::Started => Some("started"),
            AnnounceEvent::Stopped => Some("stopped"),
        }
    }
}

#[derive(Debug, Clone)]
pub struct AnnounceParams {
    pub info_hash: InfoHash,
    pub peer_id: [u8; 20],
    pub port: u16,
    pub uploaded: u64,
    pub downloaded: u64,
    pub left: u64,
    pub event: AnnounceEvent,
    pub num_want: u32,
    pub anonymous: bool,
    pub https_only: bool,
}

#[derive(Debug, Clone)]
pub struct AnnounceResponse {
    pub interval: Duration,
    pub seeders: u32,
    pub leechers: u32,
    pub peers: Vec<SocketAddr>,
}

static TLS_CONFIG: OnceLock<Arc<ClientConfig>> = OnceLock::new();

fn tls_client_config() -> Arc<ClientConfig> {
    TLS_CONFIG
        .get_or_init(|| {
            let mut roots = rustls::RootCertStore::empty();
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            let config = ClientConfig::builder_with_provider(Arc::new(
                rustls::crypto::ring::default_provider(),
            ))
            .with_safe_default_protocol_versions()
            .expect("valid TLS protocol versions")
            .with_root_certificates(roots)
            .with_no_client_auth();
            Arc::new(config)
        })
        .clone()
}

pub async fn announce(
    tracker_url: &str,
    params: &AnnounceParams,
    gate: &NetworkGate,
) -> Result<AnnounceResponse> {
    gate.check_vpn()?;
    let url = Url::parse(tracker_url)
        .map_err(|e| DriftError::Tracker(format!("invalid tracker URL: {e}")))?;
    match url.scheme() {
        "http" => {
            if params.https_only {
                return Err(DriftError::Tracker(
                    "blocked plain HTTP tracker (HTTPS-only enabled)".into(),
                ));
            }
            announce_http(url, params, gate).await
        }
        "https" => announce_http(url, params, gate).await,
        "udp" => {
            if params.https_only {
                return Err(DriftError::Tracker(
                    "blocked UDP tracker (HTTPS-only enabled)".into(),
                ));
            }
            // Enforce strict proxy mode: skip unproxied UDP trackers when tracker proxy is active.
            if gate.proxy_config().is_active_for_trackers() {
                return Err(DriftError::Tracker(
                    "skipped UDP tracker while tracker proxy is active (leak protection)".into(),
                ));
            }
            announce_udp(&url, params, gate).await
        }
        other => Err(DriftError::Tracker(format!(
            "unsupported tracker scheme '{other}'"
        ))),
    }
}

async fn announce_http(
    mut url: Url,
    params: &AnnounceParams,
    gate: &NetworkGate,
) -> Result<AnnounceResponse> {
    for _ in 0..=MAX_REDIRECTS {
        let is_https = url.scheme() == "https";
        if params.https_only && !is_https {
            return Err(DriftError::Tracker(
                "blocked redirect to non-HTTPS tracker".into(),
            ));
        }
        let host = url
            .host_str()
            .ok_or_else(|| DriftError::Tracker("tracker URL missing host".into()))?
            .to_string();
        let port = url.port_or_known_default().unwrap_or(if is_https { 443 } else { 80 });

        let mut query = String::new();
        if let Some(existing) = url.query() {
            if !existing.is_empty() {
                query.push_str(existing);
                query.push('&');
            }
        }
        query.push_str(&format!(
            "info_hash={}&peer_id={}&port={}&uploaded={}&downloaded={}&left={}&compact=1&numwant={}",
            percent_encode_raw(&params.info_hash),
            percent_encode_raw(&params.peer_id),
            params.port,
            params.uploaded,
            params.downloaded,
            params.left,
            params.num_want,
        ));
        if let Some(ev) = params.event.as_str() {
            query.push_str(&format!("&event={ev}"));
        }

        let path_and_query = format!("{}?{query}", url.path());
        let host_hdr = if url.port().is_some() {
            format!("{host}:{port}")
        } else {
            host.clone()
        };
        let ua = if params.anonymous { "" } else { "User-Agent: Drift/0.1.0\r\n" };
        let req = format!(
            "GET {path_and_query} HTTP/1.1\r\nHost: {host_hdr}\r\n{ua}Connection: close\r\nAccept-Encoding: identity\r\n\r\n"
        );

        let tcp = connect_tracker_tcp(gate, &host, port, TRACKER_TIMEOUT).await?;
        let raw_resp = if is_https {
            let connector = TlsConnector::from(tls_client_config());
            let server_name = ServerName::try_from(host.clone())
                .map_err(|_| DriftError::Tracker("invalid TLS hostname".into()))?;
            let mut tls = tokio::time::timeout(TRACKER_TIMEOUT, connector.connect(server_name, tcp))
                .await
                .map_err(|_| DriftError::Tracker("TLS handshake timed out".into()))?
                .map_err(|e| DriftError::Tracker(format!("TLS handshake failed: {e}")))?;
            http_roundtrip(&mut tls, req.as_bytes()).await?
        } else {
            let mut tcp = tcp;
            http_roundtrip(&mut tcp, req.as_bytes()).await?
        };

        let (status, location, body) = parse_http_response(&raw_resp)?;
        if (301..=308).contains(&status) {
            let loc = location
                .ok_or_else(|| DriftError::Tracker("redirect missing Location header".into()))?;
            url = url
                .join(&loc)
                .map_err(|e| DriftError::Tracker(format!("invalid redirect URL: {e}")))?;
            continue;
        }
        if status != 200 {
            return Err(DriftError::Tracker(format!("HTTP tracker status {status}")));
        }
        return parse_bencode_tracker_body(&body);
    }
    Err(DriftError::Tracker("too many tracker redirects".into()))
}

async fn http_roundtrip<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    req: &[u8],
) -> Result<Vec<u8>> {
    stream.write_all(req).await?;
    stream.flush().await?;
    let mut buf = Vec::with_capacity(4096);
    let mut chunk = [0u8; 4096];
    loop {
        let n = tokio::time::timeout(TRACKER_TIMEOUT, stream.read(&mut chunk))
            .await
            .map_err(|_| DriftError::Tracker("tracker read timed out".into()))??;
        if n == 0 {
            break;
        }
        if buf.len() + n > MAX_TRACKER_BODY {
            return Err(DriftError::Tracker("tracker response too large".into()));
        }
        buf.extend_from_slice(&chunk[..n]);
    }
    Ok(buf)
}

fn parse_http_response(raw: &[u8]) -> Result<(u16, Option<String>, Vec<u8>)> {
    let split = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| DriftError::Tracker("malformed HTTP response".into()))?;
    let headers_str = std::str::from_utf8(&raw[..split])
        .map_err(|_| DriftError::Tracker("non-UTF8 HTTP headers".into()))?;
    let mut lines = headers_str.lines();
    let status_line = lines.next().unwrap_or("");
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| DriftError::Tracker("invalid HTTP status line".into()))?;
    let mut location = None;
    let mut is_chunked = false;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            if k.eq_ignore_ascii_case("location") {
                location = Some(v.trim().to_string());
            } else if k.eq_ignore_ascii_case("transfer-encoding")
                && v.to_ascii_lowercase().contains("chunked")
            {
                is_chunked = true;
            }
        }
    }
    let body_raw = &raw[split + 4..];
    let body = if is_chunked {
        decode_chunked(body_raw)?
    } else {
        body_raw.to_vec()
    };
    Ok((status, location, body))
}

fn decode_chunked(mut data: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    loop {
        let Some(pos) = data.windows(2).position(|w| w == b"\r\n") else {
            break;
        };
        let size_str = std::str::from_utf8(&data[..pos])
            .map_err(|_| DriftError::Tracker("invalid chunk size".into()))?
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        let size = usize::from_str_radix(size_str, 16)
            .map_err(|_| DriftError::Tracker("invalid hex chunk size".into()))?;
        data = &data[pos + 2..];
        if size == 0 {
            break;
        }
        if data.len() < size {
            return Err(DriftError::Tracker("truncated chunked body".into()));
        }
        out.extend_from_slice(&data[..size]);
        data = &data[size..];
        if data.starts_with(b"\r\n") {
            data = &data[2..];
        }
    }
    Ok(out)
}

pub fn parse_bencode_tracker_body(body: &[u8]) -> Result<AnnounceResponse> {
    let val = bencode::decode_relaxed(body)?;
    if let Some(reason) = val.dict_get_str(b"failure reason") {
        return Err(DriftError::Tracker(reason.to_string()));
    }
    let interval_secs = val.dict_get_int(b"interval").unwrap_or(1800).clamp(30, 7200) as u64;
    let seeders = val.dict_get_int(b"complete").unwrap_or(0).max(0) as u32;
    let leechers = val.dict_get_int(b"incomplete").unwrap_or(0).max(0) as u32;

    let mut peers = Vec::new();
    match val.dict_get(b"peers") {
        Some(BValue::Bytes(compact)) => {
            peers.extend(decode_compact_v4(compact));
        }
        Some(BValue::List(list)) => {
            for item in list {
                if let (Some(ip_s), Some(port)) = (item.dict_get_str(b"ip"), item.dict_get_int(b"port")) {
                    if let (Ok(ip), Ok(p)) = (ip_s.parse::<IpAddr>(), u16::try_from(port)) {
                        if p > 0 {
                            peers.push(SocketAddr::new(ip, p));
                        }
                    }
                }
            }
        }
        _ => {}
    }
    if let Some(BValue::Bytes(compact6)) = val.dict_get(b"peers6") {
        peers.extend(decode_compact_v6(compact6));
    }

    Ok(AnnounceResponse {
        interval: Duration::from_secs(interval_secs),
        seeders,
        leechers,
        peers,
    })
}

/// BEP 15 UDP tracker protocol (`connect` + `announce`).
async fn announce_udp(
    url: &Url,
    params: &AnnounceParams,
    gate: &NetworkGate,
) -> Result<AnnounceResponse> {
    let host = url
        .host_str()
        .ok_or_else(|| DriftError::Tracker("UDP tracker missing host".into()))?;
    let port = url.port().unwrap_or(80);
    let addr = tokio::time::timeout(TRACKER_TIMEOUT, tokio::net::lookup_host((host, port)))
        .await
        .map_err(|_| DriftError::Tracker("UDP tracker DNS timed out".into()))?
        .map_err(|e| DriftError::Tracker(format!("UDP tracker DNS failed: {e}")))?
        .find(|a| !gate.is_ip_blocked(a.ip()))
        .ok_or_else(|| DriftError::Tracker("no reachable UDP tracker IP".into()))?;

    gate.check_ip(addr.ip())?;
    let bind_addr = if addr.is_ipv6() { "[::]:0" } else { "0.0.0.0:0" };
    let socket = UdpSocket::bind(bind_addr).await?;
    socket.connect(addr).await?;

    // 1. Connect request
    let tx_id = OsRng.next_u32();
    let mut connect_req = [0u8; 16];
    connect_req[0..8].copy_from_slice(&UDP_MAGIC_PROTOCOL_ID.to_be_bytes());
    connect_req[8..12].copy_from_slice(&0u32.to_be_bytes()); // action = connect
    connect_req[12..16].copy_from_slice(&tx_id.to_be_bytes());
    socket.send(&connect_req).await?;

    let mut connect_resp = [0u8; 64];
    let n = tokio::time::timeout(Duration::from_secs(6), socket.recv(&mut connect_resp))
        .await
        .map_err(|_| DriftError::Tracker("UDP connect timed out".into()))??;
    if n < 16 {
        return Err(DriftError::Tracker("UDP connect response too short".into()));
    }
    let action = u32::from_be_bytes(connect_resp[0..4].try_into().unwrap());
    let resp_tx = u32::from_be_bytes(connect_resp[4..8].try_into().unwrap());
    if action != 0 || resp_tx != tx_id {
        return Err(DriftError::Tracker("UDP connect validation failed".into()));
    }
    let connection_id = u64::from_be_bytes(connect_resp[8..16].try_into().unwrap());

    // 2. Announce request
    let tx_id2 = OsRng.next_u32();
    let key = OsRng.next_u32();
    let mut req = [0u8; 98];
    req[0..8].copy_from_slice(&connection_id.to_be_bytes());
    req[8..12].copy_from_slice(&1u32.to_be_bytes()); // action = announce
    req[12..16].copy_from_slice(&tx_id2.to_be_bytes());
    req[16..36].copy_from_slice(&params.info_hash);
    req[36..56].copy_from_slice(&params.peer_id);
    req[56..64].copy_from_slice(&params.downloaded.to_be_bytes());
    req[64..72].copy_from_slice(&params.left.to_be_bytes());
    req[72..80].copy_from_slice(&params.uploaded.to_be_bytes());
    req[80..84].copy_from_slice(&(params.event as u32).to_be_bytes());
    req[84..88].copy_from_slice(&u32::from(Ipv4Addr::UNSPECIFIED).to_be_bytes());
    req[88..92].copy_from_slice(&key.to_be_bytes());
    req[92..96].copy_from_slice(&(params.num_want as i32).to_be_bytes());
    req[96..98].copy_from_slice(&params.port.to_be_bytes());
    socket.send(&req).await?;

    let mut resp = vec![0u8; 2048];
    let n = tokio::time::timeout(Duration::from_secs(6), socket.recv(&mut resp))
        .await
        .map_err(|_| DriftError::Tracker("UDP announce timed out".into()))??;
    if n < 20 {
        return Err(DriftError::Tracker("UDP announce response too short".into()));
    }
    let act = u32::from_be_bytes(resp[0..4].try_into().unwrap());
    let rtx = u32::from_be_bytes(resp[4..8].try_into().unwrap());
    if rtx != tx_id2 {
        return Err(DriftError::Tracker("UDP announce transaction mismatch".into()));
    }
    if act == 3 {
        let msg = String::from_utf8_lossy(&resp[8..n]);
        return Err(DriftError::Tracker(msg.to_string()));
    }
    if act != 1 {
        return Err(DriftError::Tracker(format!("unexpected UDP action {act}")));
    }
    let interval = u32::from_be_bytes(resp[8..12].try_into().unwrap()).clamp(30, 7200) as u64;
    let leechers = u32::from_be_bytes(resp[12..16].try_into().unwrap());
    let seeders = u32::from_be_bytes(resp[16..20].try_into().unwrap());
    let peers = if addr.is_ipv6() {
        decode_compact_v6(&resp[20..n])
    } else {
        decode_compact_v4(&resp[20..n])
    };

    Ok(AnnounceResponse {
        interval: Duration::from_secs(interval),
        seeders,
        leechers,
        peers,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn udp_tracker_loopback_handshake() {
        let server_sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server_sock.local_addr().unwrap();
        let expected_peer: SocketAddr = "127.0.0.1:51413".parse().unwrap();

        let srv = tokio::spawn(async move {
            let mut buf = [0u8; 256];
            let (n, src) = server_sock.recv_from(&mut buf).await.unwrap();
            assert_eq!(n, 16);
            let tx = &buf[12..16];
            let mut crep = [0u8; 16];
            crep[0..4].copy_from_slice(&0u32.to_be_bytes());
            crep[4..8].copy_from_slice(tx);
            crep[8..16].copy_from_slice(&0x1122334455667788u64.to_be_bytes());
            server_sock.send_to(&crep, src).await.unwrap();

            let (n2, src2) = server_sock.recv_from(&mut buf).await.unwrap();
            assert_eq!(n2, 98);
            let tx2 = &buf[12..16];
            let mut arep = [0u8; 26];
            arep[0..4].copy_from_slice(&1u32.to_be_bytes());
            arep[4..8].copy_from_slice(tx2);
            arep[8..12].copy_from_slice(&600u32.to_be_bytes());
            arep[12..16].copy_from_slice(&2u32.to_be_bytes()); // leechers
            arep[16..20].copy_from_slice(&5u32.to_be_bytes()); // seeders
            arep[20..24].copy_from_slice(&[127, 0, 0, 1]);
            arep[24..26].copy_from_slice(&51413u16.to_be_bytes());
            server_sock.send_to(&arep, src2).await.unwrap();
        });

        let gate = NetworkGate::new();
        let params = AnnounceParams {
            info_hash: [0x11; 20],
            peer_id: *b"-DR0100-0123456789ab",
            port: 6881,
            uploaded: 0,
            downloaded: 0,
            left: 1000,
            event: AnnounceEvent::Started,
            num_want: 50,
            anonymous: false,
            https_only: false,
        };
        let resp = announce(&format!("udp://{addr}/announce"), &params, &gate)
            .await
            .unwrap();
        assert_eq!(resp.seeders, 5);
        assert_eq!(resp.leechers, 2);
        assert_eq!(resp.peers, vec![expected_peer]);
        srv.await.unwrap();
    }
}
