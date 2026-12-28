use crate::metainfo::{parse_info_hash, InfoHash};
use crate::proxy::NetworkGate;
use rand::rngs::OsRng;
use rand::RngCore;
use socket2::{Domain, Protocol, Socket, Type};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::Arc;
use tokio::net::UdpSocket;
use tokio::sync::{mpsc, watch};

pub const LSD_MULTICAST_V4: Ipv4Addr = Ipv4Addr::new(239, 192, 152, 143);
pub const LSD_PORT: u16 = 6771;

#[derive(Debug, Clone)]
pub struct LsdPeerFound {
    pub info_hash: InfoHash,
    pub peer: SocketAddr,
}

pub struct LsdHandle {
    socket: Arc<UdpSocket>,
    listen_port: u16,
    cookie: String,
    gate: Arc<NetworkGate>,
    stop_tx: watch::Sender<bool>,
}

impl LsdHandle {
    /// Start BEP 14 Local Service Discovery multicast listener on `239.192.152.143:6771`.
    pub async fn start(
        listen_port: u16,
        gate: Arc<NetworkGate>,
    ) -> std::io::Result<(Arc<Self>, mpsc::Receiver<LsdPeerFound>)> {
        if gate.is_lan_discovery_blocked() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                "LAN discovery blocked by VPN or proxy settings",
            ));
        }
        let sock2 = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
        let _ = sock2.set_reuse_address(true);
        let bind_addr = SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, LSD_PORT);
        sock2.bind(&bind_addr.into())?;
        let _ = sock2.join_multicast_v4(&LSD_MULTICAST_V4, &Ipv4Addr::UNSPECIFIED);
        sock2.set_nonblocking(true)?;
        let std_sock: std::net::UdpSocket = sock2.into();
        let socket = Arc::new(UdpSocket::from_std(std_sock)?);

        let mut cookie_bytes = [0u8; 8];
        OsRng.fill_bytes(&mut cookie_bytes);
        let cookie = hex::encode(cookie_bytes);

        let (found_tx, found_rx) = mpsc::channel(256);
        let (stop_tx, mut stop_rx) = watch::channel(false);
        let sock_rx = socket.clone();
        let gate_rx = gate.clone();
        let self_cookie = cookie.clone();

        tokio::spawn(async move {
            let mut buf = [0u8; 1500];
            loop {
                tokio::select! {
                    _ = stop_rx.changed() => {
                        if *stop_rx.borrow() {
                            break;
                        }
                    }
                    r = sock_rx.recv_from(&mut buf) => {
                        let Ok((n, src)) = r else { continue };
                        if gate_rx.is_lan_discovery_blocked() {
                            continue;
                        }
                        if gate_rx.is_ip_blocked(src.ip()) {
                            continue;
                        }
                        let msg = String::from_utf8_lossy(&buf[..n]);
                        if let Some((ih, port, rx_cookie)) = parse_lsd_announce_with_cookie(&msg) {
                            let is_self_cookie = rx_cookie
                                .as_deref()
                                .is_some_and(|c| c == self_cookie);
                            let is_self_loopback = src.ip().is_loopback() && port == listen_port;
                            if port > 0 && !is_self_cookie && !is_self_loopback {
                                let _ = found_tx.try_send(LsdPeerFound {
                                    info_hash: ih,
                                    peer: SocketAddr::new(src.ip(), port),
                                });
                            }
                        }
                    }
                }
            }
        });

        Ok((
            Arc::new(Self {
                socket,
                listen_port,
                cookie,
                gate,
                stop_tx,
            }),
            found_rx,
        ))
    }

    pub async fn announce(&self, info_hash: InfoHash, is_private: bool) {
        if is_private || self.gate.is_lan_discovery_blocked() {
            return;
        }
        let payload = format_lsd_announce_with_cookie(
            self.listen_port,
            &hex::encode(info_hash),
            &self.cookie,
        );
        let dest = SocketAddrV4::new(LSD_MULTICAST_V4, LSD_PORT);
        let _ = self.socket.send_to(payload.as_bytes(), dest).await;
    }

    pub fn stop(&self) {
        let _ = self.stop_tx.send(true);
    }
}

pub fn format_lsd_announce(port: u16, info_hash_hex: &str) -> String {
    format!(
        "BT-SEARCH * HTTP/1.1\r\nHost: {LSD_MULTICAST_V4}:{LSD_PORT}\r\nPort: {port}\r\nInfohash: {info_hash_hex}\r\n\r\n"
    )
}

pub fn format_lsd_announce_with_cookie(port: u16, info_hash_hex: &str, cookie: &str) -> String {
    format!(
        "BT-SEARCH * HTTP/1.1\r\nHost: {LSD_MULTICAST_V4}:{LSD_PORT}\r\nPort: {port}\r\nInfohash: {info_hash_hex}\r\ncookie: {cookie}\r\n\r\n"
    )
}

pub fn parse_lsd_announce(msg: &str) -> Option<(InfoHash, u16)> {
    parse_lsd_announce_with_cookie(msg).map(|(ih, port, _)| (ih, port))
}

pub fn parse_lsd_announce_with_cookie(msg: &str) -> Option<(InfoHash, u16, Option<String>)> {
    let mut lines = msg.lines();
    let first = lines.next()?;
    if !first.starts_with("BT-SEARCH * HTTP/1.1") {
        return None;
    }
    let mut port: Option<u16> = None;
    let mut ih: Option<InfoHash> = None;
    let mut cookie: Option<String> = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let kt = k.trim();
            if kt.eq_ignore_ascii_case("port") {
                port = v.trim().parse::<u16>().ok();
            } else if kt.eq_ignore_ascii_case("infohash") {
                ih = parse_info_hash(v.trim()).ok();
            } else if kt.eq_ignore_ascii_case("cookie") {
                let c = v.trim();
                if !c.is_empty() && c.len() <= 64 {
                    cookie = Some(c.to_string());
                }
            }
        }
    }
    Some((ih?, port?, cookie))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_and_parses_bep14_announce() {
        let hex_ih = "0123456789abcdef0123456789abcdef01234567";
        let frame = format_lsd_announce(51413, hex_ih);
        let (ih, port) = parse_lsd_announce(&frame).unwrap();
        assert_eq!(hex::encode(ih), hex_ih);
        assert_eq!(port, 51413);

        let frame_c = format_lsd_announce_with_cookie(51413, hex_ih, "deadbeef01020304");
        let (ih2, port2, cookie) = parse_lsd_announce_with_cookie(&frame_c).unwrap();
        assert_eq!(hex::encode(ih2), hex_ih);
        assert_eq!(port2, 51413);
        assert_eq!(cookie.as_deref(), Some("deadbeef01020304"));
    }
}
