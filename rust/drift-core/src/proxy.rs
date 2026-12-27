use crate::error::{DriftError, Result};
use crate::ip_filter::IpFilter;
use base64::Engine;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ProxyKind {
    None,
    Socks5,
    HttpConnect,
}

impl Default for ProxyKind {
    fn default() -> Self {
        ProxyKind::None
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ProxyConfig {
    pub kind: ProxyKind,
    pub host: String,
    pub port: u16,
    pub username: Option<String>,
    pub password: Option<String>,
    pub proxy_peers: bool,
    pub proxy_trackers: bool,
    pub proxy_hostnames: bool,
}

impl ProxyConfig {
    pub fn is_active_for_peers(&self) -> bool {
        self.kind != ProxyKind::None && self.proxy_peers && !self.host.is_empty() && self.port > 0
    }

    pub fn is_active_for_trackers(&self) -> bool {
        self.kind != ProxyKind::None && self.proxy_trackers && !self.host.is_empty() && self.port > 0
    }
}

/// Shared security gate enforced on every outbound dial, UDP packet, and incoming peer accept.
pub struct NetworkGate {
    vpn_blocked: AtomicBool,
    filter: RwLock<Arc<IpFilter>>,
    proxy: RwLock<ProxyConfig>,
}

impl NetworkGate {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            vpn_blocked: AtomicBool::new(false),
            filter: RwLock::new(Arc::new(IpFilter::empty())),
            proxy: RwLock::new(ProxyConfig::default()),
        })
    }

    pub fn set_vpn_blocked(&self, blocked: bool) {
        self.vpn_blocked.store(blocked, Ordering::SeqCst);
    }

    pub fn is_vpn_blocked(&self) -> bool {
        self.vpn_blocked.load(Ordering::SeqCst)
    }

    pub fn set_ip_filter(&self, filter: IpFilter) {
        *self.filter.write() = Arc::new(filter);
    }

    pub fn ip_filter_rule_count(&self) -> usize {
        self.filter.read().rule_count()
    }

    pub fn is_ip_blocked(&self, ip: IpAddr) -> bool {
        self.filter.read().is_blocked(ip)
    }

    pub fn set_proxy(&self, cfg: ProxyConfig) {
        *self.proxy.write() = cfg;
    }

    pub fn proxy_config(&self) -> ProxyConfig {
        self.proxy.read().clone()
    }

    /// Check kill switch + IP filter before any network operation to a known IP.
    pub fn check_ip(&self, ip: IpAddr) -> Result<()> {
        if self.is_vpn_blocked() {
            return Err(DriftError::BlockedByVpn);
        }
        if self.is_ip_blocked(ip) {
            return Err(DriftError::BlockedByFilter);
        }
        Ok(())
    }

    pub fn check_vpn(&self) -> Result<()> {
        if self.is_vpn_blocked() {
            return Err(DriftError::BlockedByVpn);
        }
        Ok(())
    }
}

/// Dial a TCP peer (honoring VPN kill switch, IP filter, and SOCKS5/HTTP proxy).
pub async fn connect_peer_tcp(
    gate: &NetworkGate,
    addr: SocketAddr,
    timeout: Duration,
) -> Result<TcpStream> {
    gate.check_ip(addr.ip())?;
    let proxy = gate.proxy_config();
    if proxy.is_active_for_peers() {
        connect_via_proxy(gate, &proxy, &addr.ip().to_string(), addr.port(), timeout).await
    } else {
        let stream = tokio::time::timeout(timeout, TcpStream::connect(addr))
            .await
            .map_err(|_| DriftError::Network("peer connect timed out".into()))?
            .map_err(|e| DriftError::Network(format!("peer connect failed: {e}")))?;
        let _ = stream.set_nodelay(true);
        Ok(stream)
    }
}

/// Dial a TCP hostname/port for trackers (honoring VPN kill switch and DNS-leak-safe proxy tunneling).
pub async fn connect_tracker_tcp(
    gate: &NetworkGate,
    host: &str,
    port: u16,
    timeout: Duration,
) -> Result<TcpStream> {
    gate.check_vpn()?;
    if let Ok(ip) = host.parse::<IpAddr>() {
        gate.check_ip(ip)?;
    }
    let proxy = gate.proxy_config();
    if proxy.is_active_for_trackers() {
        return connect_via_proxy(gate, &proxy, host, port, timeout).await;
    }
    let resolved = tokio::time::timeout(timeout, tokio::net::lookup_host((host, port)))
        .await
        .map_err(|_| DriftError::Network("DNS lookup timed out".into()))?
        .map_err(|e| DriftError::Network(format!("DNS lookup failed: {e}")))?;
    let mut last_err = None;
    for addr in resolved {
        if gate.is_vpn_blocked() {
            return Err(DriftError::BlockedByVpn);
        }
        if gate.is_ip_blocked(addr.ip()) {
            last_err = Some(DriftError::BlockedByFilter);
            continue;
        }
        match tokio::time::timeout(timeout, TcpStream::connect(addr)).await {
            Ok(Ok(stream)) => {
                let _ = stream.set_nodelay(true);
                return Ok(stream);
            }
            Ok(Err(e)) => last_err = Some(DriftError::Network(e.to_string())),
            Err(_) => last_err = Some(DriftError::Network("connect timed out".into())),
        }
    }
    Err(last_err.unwrap_or_else(|| DriftError::Network("no reachable address".into())))
}

async fn connect_via_proxy(
    gate: &NetworkGate,
    proxy: &ProxyConfig,
    target_host: &str,
    target_port: u16,
    timeout: Duration,
) -> Result<TcpStream> {
    gate.check_vpn()?;
    let proxy_addr = format!("{}:{}", proxy.host, proxy.port);
    let mut stream = tokio::time::timeout(timeout, TcpStream::connect(&proxy_addr))
        .await
        .map_err(|_| DriftError::Proxy("proxy connect timed out".into()))?
        .map_err(|e| DriftError::Proxy(format!("proxy connect failed: {e}")))?;
    let _ = stream.set_nodelay(true);

    match proxy.kind {
        ProxyKind::Socks5 => {
            tokio::time::timeout(
                timeout,
                socks5_handshake(&mut stream, proxy, target_host, target_port),
            )
            .await
            .map_err(|_| DriftError::Proxy("SOCKS5 handshake timed out".into()))??;
        }
        ProxyKind::HttpConnect => {
            tokio::time::timeout(
                timeout,
                http_connect_handshake(&mut stream, proxy, target_host, target_port),
            )
            .await
            .map_err(|_| DriftError::Proxy("HTTP CONNECT handshake timed out".into()))??;
        }
        ProxyKind::None => unreachable!(),
    }
    Ok(stream)
}

/// RFC 1928 + RFC 1929 SOCKS5 client handshake with ATYP=0x03 domain tunneling to prevent DNS leaks.
async fn socks5_handshake(
    stream: &mut TcpStream,
    proxy: &ProxyConfig,
    target_host: &str,
    target_port: u16,
) -> Result<()> {
    let has_auth = proxy
        .username
        .as_deref()
        .map(|u| !u.is_empty())
        .unwrap_or(false);
    if has_auth {
        stream.write_all(&[0x05, 0x02, 0x00, 0x02]).await?;
    } else {
        stream.write_all(&[0x05, 0x01, 0x00]).await?;
    }
    let mut reply = [0u8; 2];
    stream.read_exact(&mut reply).await?;
    if reply[0] != 0x05 {
        return Err(DriftError::Proxy("invalid SOCKS5 version".into()));
    }
    match reply[1] {
        0x00 => {}
        0x02 if has_auth => {
            let user = proxy.username.as_deref().unwrap_or("").as_bytes();
            let pass = proxy.password.as_deref().unwrap_or("").as_bytes();
            if user.len() > 255 || pass.len() > 255 {
                return Err(DriftError::Proxy("SOCKS5 credentials too long".into()));
            }
            let mut buf = Vec::with_capacity(3 + user.len() + pass.len());
            buf.push(0x01);
            buf.push(user.len() as u8);
            buf.extend_from_slice(user);
            buf.push(pass.len() as u8);
            buf.extend_from_slice(pass);
            stream.write_all(&buf).await?;
            let mut auth_rep = [0u8; 2];
            stream.read_exact(&mut auth_rep).await?;
            if auth_rep[1] != 0x00 {
                return Err(DriftError::Proxy("SOCKS5 auth failed".into()));
            }
        }
        0xFF => return Err(DriftError::Proxy("SOCKS5 no acceptable auth method".into())),
        other => {
            return Err(DriftError::Proxy(format!(
                "unsupported SOCKS5 auth method 0x{other:02x}"
            )))
        }
    }

    let mut req = Vec::with_capacity(262);
    req.extend_from_slice(&[0x05, 0x01, 0x00]); // VER, CONNECT, RSV
    if let Ok(ip) = target_host.parse::<IpAddr>() {
        match ip {
            IpAddr::V4(v4) => {
                req.push(0x01);
                req.extend_from_slice(&v4.octets());
            }
            IpAddr::V6(v6) => {
                req.push(0x04);
                req.extend_from_slice(&v6.octets());
            }
        }
    } else {
        let host_bytes = target_host.as_bytes();
        if host_bytes.is_empty() || host_bytes.len() > 255 {
            return Err(DriftError::Proxy("invalid hostname for SOCKS5".into()));
        }
        req.push(0x03); // Domain name (remote DNS resolution)
        req.push(host_bytes.len() as u8);
        req.extend_from_slice(host_bytes);
    }
    req.extend_from_slice(&target_port.to_be_bytes());
    stream.write_all(&req).await?;

    let mut hdr = [0u8; 4];
    stream.read_exact(&mut hdr).await?;
    if hdr[0] != 0x05 || hdr[1] != 0x00 {
        return Err(DriftError::Proxy(format!(
            "SOCKS5 CONNECT rejected: code 0x{:02x}",
            hdr[1]
        )));
    }
    match hdr[3] {
        0x01 => {
            let mut rest = [0u8; 6];
            stream.read_exact(&mut rest).await?;
        }
        0x04 => {
            let mut rest = [0u8; 18];
            stream.read_exact(&mut rest).await?;
        }
        0x03 => {
            let mut len = [0u8; 1];
            stream.read_exact(&mut len).await?;
            let mut rest = vec![0u8; len[0] as usize + 2];
            stream.read_exact(&mut rest).await?;
        }
        other => {
            return Err(DriftError::Proxy(format!(
                "invalid SOCKS5 ATYP 0x{other:02x}"
            )))
        }
    }
    Ok(())
}

async fn http_connect_handshake(
    stream: &mut TcpStream,
    proxy: &ProxyConfig,
    target_host: &str,
    target_port: u16,
) -> Result<()> {
    let authority = if target_host.contains(':') && !target_host.starts_with('[') {
        format!("[{target_host}]:{target_port}")
    } else {
        format!("{target_host}:{target_port}")
    };
    let mut req = format!("CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\n");
    if let Some(ref user) = proxy.username {
        if !user.is_empty() {
            let pass = proxy.password.as_deref().unwrap_or("");
            let encoded = base64::engine::general_purpose::STANDARD
                .encode(format!("{user}:{pass}").as_bytes());
            req.push_str(&format!("Proxy-Authorization: Basic {encoded}\r\n"));
        }
    }
    req.push_str("\r\n");
    stream.write_all(req.as_bytes()).await?;

    let mut resp = Vec::with_capacity(512);
    let mut byte = [0u8; 1];
    while !resp.ends_with(b"\r\n\r\n") {
        if resp.len() > 8192 {
            return Err(DriftError::Proxy("HTTP CONNECT response too large".into()));
        }
        let n = stream.read(&mut byte).await?;
        if n == 0 {
            return Err(DriftError::Proxy("HTTP CONNECT closed prematurely".into()));
        }
        resp.push(byte[0]);
    }
    let header = String::from_utf8_lossy(&resp);
    let status_line = header.lines().next().unwrap_or("");
    if !status_line.contains(" 200") {
        return Err(DriftError::Proxy(format!(
            "HTTP CONNECT rejected: {status_line}"
        )));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vpn_gate_and_filter_enforce_block() {
        let gate = NetworkGate::new();
        assert!(gate.check_ip("8.8.8.8".parse().unwrap()).is_ok());
        gate.set_vpn_blocked(true);
        assert!(matches!(
            gate.check_ip("8.8.8.8".parse().unwrap()),
            Err(DriftError::BlockedByVpn)
        ));
        gate.set_vpn_blocked(false);
        gate.set_ip_filter(IpFilter::from_rules_text("Test:8.8.8.0-8.8.8.255"));
        assert!(matches!(
            gate.check_ip("8.8.8.8".parse().unwrap()),
            Err(DriftError::BlockedByFilter)
        ));
    }
}
