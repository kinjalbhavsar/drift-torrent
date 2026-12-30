use crate::bencode::{self, BValue};
use crate::error::{DriftError, Result};
use crate::http_client::{http_get, HttpGetOptions};
use crate::metainfo::{percent_encode_raw, InfoHash};
use crate::proxy::NetworkGate;
use crate::wire::{decode_compact_v4, decode_compact_v6};
use rand::rngs::OsRng;
use rand::RngCore;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::time::Duration;
use tokio::net::UdpSocket;
use url::Url;

const UDP_MAGIC_PROTOCOL_ID: u64 = 0x41727101980;
const TRACKER_TIMEOUT: Duration = Duration::from_secs(12);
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
    pub allow_private_ips: bool,
}

#[derive(Debug, Clone)]
pub struct AnnounceResponse {
    pub interval: Duration,
    pub min_interval: Duration,
    pub seeders: u32,
    pub leechers: u32,
    pub peers: Vec<SocketAddr>,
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
            if gate.proxy_config().is_active_for_trackers()
                || gate.proxy_config().is_misconfigured_kill_switch()
                || (gate.proxy_config().proxy_kill_switch
                    && gate.proxy_config().kind != crate::proxy::ProxyKind::None)
            {
                return Err(DriftError::Tracker(
                    "skipped UDP tracker while proxy is active (leak protection)".into(),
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
    url: Url,
    params: &AnnounceParams,
    gate: &NetworkGate,
) -> Result<AnnounceResponse> {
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
    let mut full = url.clone();
    full.set_query(Some(&query));

    let resp = http_get(
        full.as_str(),
        gate,
        HttpGetOptions {
            max_bytes: MAX_TRACKER_BODY,
            timeout: TRACKER_TIMEOUT,
            anonymous: params.anonymous,
            https_only: params.https_only,
            block_private_ips: !params.allow_private_ips,
            range_header: None,
            accept_gzip: true,
            follow_redirects: true,
        },
    )
    .await
    .map_err(|e| DriftError::Tracker(e.to_string()))?;

    if resp.status != 200 {
        return Err(DriftError::Tracker(format!(
            "HTTP tracker status {}",
            resp.status
        )));
    }
    parse_bencode_tracker_body(&resp.body)
}

pub fn parse_bencode_tracker_body(body: &[u8]) -> Result<AnnounceResponse> {
    let val = bencode::decode_relaxed(body)?;
    if let Some(reason) = val.dict_get_str(b"failure reason") {
        return Err(DriftError::Tracker(reason.to_string()));
    }
    let interval_secs = val.dict_get_int(b"interval").unwrap_or(1800).clamp(30, 7200) as u64;
    let min_interval_secs = val
        .dict_get_int(b"min interval")
        .unwrap_or(interval_secs as i64)
        .clamp(30, interval_secs as i64) as u64;
    let seeders = u32::try_from(val.dict_get_int(b"complete").unwrap_or(0).max(0)).unwrap_or(u32::MAX);
    let leechers = u32::try_from(val.dict_get_int(b"incomplete").unwrap_or(0).max(0)).unwrap_or(u32::MAX);

    const MAX_TRACKER_PEERS_PER_RESPONSE: usize = 200;
    const IPV6_RESERVE_SLOTS: usize = 50;
    let has_v6 = matches!(val.dict_get(b"peers6"), Some(BValue::Bytes(b)) if b.len() >= 18);
    let v4_cap = if has_v6 {
        MAX_TRACKER_PEERS_PER_RESPONSE - IPV6_RESERVE_SLOTS
    } else {
        MAX_TRACKER_PEERS_PER_RESPONSE
    };
    let mut peers = Vec::new();
    match val.dict_get(b"peers") {
        Some(BValue::Bytes(compact)) => {
            let max_bytes = (compact.len() / 6).min(v4_cap) * 6;
            peers.extend(decode_compact_v4(&compact[..max_bytes]));
        }
        Some(BValue::List(list)) => {
            for item in list {
                if peers.len() >= v4_cap {
                    break;
                }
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
        let rem = MAX_TRACKER_PEERS_PER_RESPONSE.saturating_sub(peers.len());
        if rem > 0 {
            let max_bytes6 = (compact6.len() / 18).min(rem) * 18;
            peers.extend(decode_compact_v6(&compact6[..max_bytes6]));
        }
    }

    Ok(AnnounceResponse {
        interval: Duration::from_secs(interval_secs),
        min_interval: Duration::from_secs(min_interval_secs),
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
        .ok_or_else(|| DriftError::Tracker("UDP tracker missing host".into()))?
        .trim_start_matches('[')
        .trim_end_matches(']');
    let port = url.port().unwrap_or(80);
    let block_private = !params.allow_private_ips;
    let addr = tokio::time::timeout(TRACKER_TIMEOUT, tokio::net::lookup_host((host, port)))
        .await
        .map_err(|_| DriftError::Tracker("UDP tracker DNS timed out".into()))?
        .map_err(|e| DriftError::Tracker(format!("UDP tracker DNS failed: {e}")))?
        .find(|a| {
            !gate.is_ip_blocked(a.ip())
                && (!block_private || !crate::http_client::is_non_public_ip(a.ip()))
        })
        .ok_or_else(|| DriftError::Tracker("no reachable public UDP tracker IP".into()))?;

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
    gate.check_vpn()?;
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
        min_interval: Duration::from_secs(interval),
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
            allow_private_ips: true,
        };
        let resp = announce(&format!("udp://{addr}/announce"), &params, &gate)
            .await
            .unwrap();
        assert_eq!(resp.seeders, 5);
        assert_eq!(resp.leechers, 2);
        assert_eq!(resp.peers, vec![expected_peer]);
        srv.await.unwrap();
    }

    #[test]
    fn compact_tracker_reserves_ipv6_slots() {
        let mut v4 = Vec::with_capacity(200 * 6);
        for i in 0..200u16 {
            v4.extend_from_slice(&[198, 51, 100, (i & 0xff) as u8]);
            v4.extend_from_slice(&(5000 + i).to_be_bytes());
        }
        let mut v6 = Vec::with_capacity(50 * 18);
        for i in 0..50u16 {
            v6.extend_from_slice(&[0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (i + 1) as u8]);
            v6.extend_from_slice(&(6000 + i).to_be_bytes());
        }
        let mut dict = std::collections::BTreeMap::new();
        dict.insert(b"interval".to_vec(), BValue::Int(600));
        dict.insert(b"peers".to_vec(), BValue::Bytes(v4));
        dict.insert(b"peers6".to_vec(), BValue::Bytes(v6));
        let raw = BValue::Dict(dict).encode();
        let parsed = parse_bencode_tracker_body(&raw).unwrap();
        assert_eq!(parsed.peers.len(), 200);
        assert_eq!(parsed.peers.iter().filter(|a| a.is_ipv6()).count(), 50);
    }
}
