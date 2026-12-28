use crate::error::{DriftError, Result};
use crate::proxy::NetworkGate;
use rand::rngs::OsRng;
use rand::RngCore;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpStream, UdpSocket};
use url::Url;

const SSDP_MULTICAST: &str = "239.255.255.250:1900";
const NATPMP_PORT: u16 = 5351;
const MAP_LIFETIME_SECS: u32 = 3600;

#[derive(Debug, Clone)]
pub enum MappingProtocol {
    NatPmp,
    Pcp { nonce: [u8; 12] },
    UpnpIgd { control_url: String, service_type: String, responder_ip: Ipv4Addr },
}

#[derive(Debug, Clone)]
pub struct PortMapping {
    pub external_port: u16,
    pub internal_port: u16,
    pub protocol: MappingProtocol,
}

/// Attempt NAT traversal in order: NAT-PMP (RFC 6886), PCP (RFC 6887), UPnP IGD.
/// Strictly skipped when VPN kill switch is blocked or a proxy is active.
pub async fn map_tcp_port(
    internal_port: u16,
    gateway_hint: Option<Ipv4Addr>,
    gate: &NetworkGate,
) -> Result<PortMapping> {
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network(
            "port mapping skipped while VPN or proxy is active".into(),
        ));
    }
    if let Some(gw) = gateway_hint {
        if let Ok(m) = natpmp_map(gw, internal_port, MAP_LIFETIME_SECS, gate).await {
            return Ok(m);
        }
        if let Ok(m) = pcp_map(gw, internal_port, MAP_LIFETIME_SECS, None, gate).await {
            return Ok(m);
        }
    }
    upnp_discover_and_map(internal_port, MAP_LIFETIME_SECS, gate).await
}

pub async fn renew_tcp_port(
    mapping: &PortMapping,
    gateway_hint: Option<Ipv4Addr>,
    gate: &NetworkGate,
) -> Result<PortMapping> {
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network(
            "port mapping renewal skipped while VPN or proxy is active".into(),
        ));
    }
    match &mapping.protocol {
        MappingProtocol::NatPmp => {
            let gw = gateway_hint.ok_or_else(|| DriftError::Network("missing gateway for NAT-PMP renewal".into()))?;
            natpmp_map(gw, mapping.internal_port, MAP_LIFETIME_SECS, gate).await
        }
        MappingProtocol::Pcp { nonce } => {
            let gw = gateway_hint.ok_or_else(|| DriftError::Network("missing gateway for PCP renewal".into()))?;
            pcp_map(gw, mapping.internal_port, MAP_LIFETIME_SECS, Some(*nonce), gate).await
        }
        MappingProtocol::UpnpIgd {
            control_url,
            service_type,
            responder_ip,
        } => {
            upnp_discover_and_map(mapping.internal_port, MAP_LIFETIME_SECS, gate)
                .await
                .map_err(|_| {
                    DriftError::Network(format!(
                        "UPnP renewal failed for {control_url} ({service_type}@{responder_ip})"
                    ))
                })
        }
    }
}

pub async fn unmap_tcp_port(mapping: &PortMapping, gateway_hint: Option<Ipv4Addr>, gate: &NetworkGate) {
    if gate.is_lan_discovery_blocked() {
        return;
    }
    match &mapping.protocol {
        MappingProtocol::NatPmp => {
            if let Some(gw) = gateway_hint {
                let _ = natpmp_map(gw, mapping.internal_port, 0, gate).await;
            }
        }
        MappingProtocol::Pcp { nonce } => {
            if let Some(gw) = gateway_hint {
                let _ = pcp_map(gw, mapping.internal_port, 0, Some(*nonce), gate).await;
            }
        }
        MappingProtocol::UpnpIgd {
            control_url,
            service_type,
            responder_ip,
        } => {
            let _ = upnp_delete_mapping(control_url, service_type, *responder_ip, mapping.external_port, gate).await;
        }
    }
}

pub async fn natpmp_map(
    gateway: Ipv4Addr,
    internal_port: u16,
    lifetime_secs: u32,
    gate: &NetworkGate,
) -> Result<PortMapping> {
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("NAT-PMP blocked by VPN/proxy gate".into()));
    }
    let sock = UdpSocket::bind("0.0.0.0:0").await?;
    let target = SocketAddr::new(IpAddr::V4(gateway), NATPMP_PORT);
    sock.connect(target).await?;
    let mut req = [0u8; 12];
    req[0] = 0; // version 0
    req[1] = 2; // opcode 2 = TCP
    req[4..6].copy_from_slice(&internal_port.to_be_bytes());
    req[6..8].copy_from_slice(&internal_port.to_be_bytes());
    req[8..12].copy_from_slice(&lifetime_secs.to_be_bytes());
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("NAT-PMP blocked by VPN/proxy gate".into()));
    }
    sock.send(&req).await?;

    let mut buf = [0u8; 32];
    let n = tokio::time::timeout(Duration::from_secs(2), sock.recv(&mut buf))
        .await
        .map_err(|_| DriftError::Network("NAT-PMP timeout".into()))??;
    let ext_port = parse_natpmp_response(&buf[..n])?;
    Ok(PortMapping {
        external_port: ext_port,
        internal_port,
        protocol: MappingProtocol::NatPmp,
    })
}

pub fn parse_natpmp_response(bytes: &[u8]) -> Result<u16> {
    if bytes.len() < 16 || bytes[0] != 0 || bytes[1] != 130 {
        return Err(DriftError::Network("invalid NAT-PMP response".into()));
    }
    let result_code = u16::from_be_bytes([bytes[2], bytes[3]]);
    if result_code != 0 {
        return Err(DriftError::Network(format!("NAT-PMP error code {result_code}")));
    }
    Ok(u16::from_be_bytes([bytes[10], bytes[11]]))
}

pub async fn pcp_map(
    gateway: Ipv4Addr,
    internal_port: u16,
    lifetime_secs: u32,
    existing_nonce: Option<[u8; 12]>,
    gate: &NetworkGate,
) -> Result<PortMapping> {
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("PCP blocked by VPN/proxy gate".into()));
    }
    let sock = UdpSocket::bind("0.0.0.0:0").await?;
    sock.connect((gateway, NATPMP_PORT)).await?;
    let local_ip = match sock.local_addr()?.ip() {
        IpAddr::V4(v4) => v4,
        IpAddr::V6(_) => Ipv4Addr::UNSPECIFIED,
    };
    let nonce = existing_nonce.unwrap_or_else(|| {
        let mut n = [0u8; 12];
        OsRng.fill_bytes(&mut n);
        n
    });
    let mut req = [0u8; 60];
    req[0] = 2; // PCP version 2
    req[1] = 1; // opcode MAP
    req[4..8].copy_from_slice(&lifetime_secs.to_be_bytes());
    // Client IPv4-mapped IPv6 address (bytes 8..24)
    req[18] = 0xff;
    req[19] = 0xff;
    req[20..24].copy_from_slice(&local_ip.octets());
    req[24..36].copy_from_slice(&nonce);
    req[36] = 6; // TCP
    req[40..42].copy_from_slice(&internal_port.to_be_bytes());
    req[42..44].copy_from_slice(&internal_port.to_be_bytes());
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("PCP blocked by VPN/proxy gate".into()));
    }
    sock.send(&req).await?;

    let mut buf = [0u8; 128];
    let n = tokio::time::timeout(Duration::from_secs(2), sock.recv(&mut buf))
        .await
        .map_err(|_| DriftError::Network("PCP timeout".into()))??;
    let ext_port = parse_pcp_response(&buf[..n], &nonce)?;
    Ok(PortMapping {
        external_port: ext_port,
        internal_port,
        protocol: MappingProtocol::Pcp { nonce },
    })
}

pub fn parse_pcp_response(bytes: &[u8], expected_nonce: &[u8; 12]) -> Result<u16> {
    if bytes.len() < 60 || bytes[0] != 2 || bytes[1] != 0x81 {
        return Err(DriftError::Network("invalid PCP MAP response".into()));
    }
    if &bytes[24..36] != expected_nonce {
        return Err(DriftError::Network("PCP mapping nonce mismatch".into()));
    }
    let result_code = bytes[3];
    if result_code != 0 {
        return Err(DriftError::Network(format!("PCP error code {result_code}")));
    }
    Ok(u16::from_be_bytes([bytes[42], bytes[43]]))
}

async fn upnp_discover_and_map(
    internal_port: u16,
    lifetime_secs: u32,
    gate: &NetworkGate,
) -> Result<PortMapping> {
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("UPnP blocked by VPN/proxy gate".into()));
    }
    let sock = UdpSocket::bind("0.0.0.0:0").await?;
    let msg = "M-SEARCH * HTTP/1.1\r\n\
        HOST: 239.255.255.250:1900\r\n\
        MAN: \"ssdp:discover\"\r\n\
        MX: 2\r\n\
        ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";
    let dest: SocketAddr = SSDP_MULTICAST.parse().unwrap();
    sock.send_to(msg.as_bytes(), dest).await?;

    let mut buf = [0u8; 2048];
    let deadline = tokio::time::Instant::now() + Duration::from_secs(2);
    let mut last_err: Option<DriftError> = None;
    let mut selected: Option<(Ipv4Addr, String, String, Ipv4Addr)> = None;
    for _ in 0..8 {
        if gate.is_lan_discovery_blocked() {
            return Err(DriftError::Network("UPnP blocked by VPN/proxy gate".into()));
        }
        let Ok(res) = tokio::time::timeout_at(deadline, sock.recv_from(&mut buf)).await else {
            break;
        };
        let (n, resp_addr) = match res {
            Ok(v) => v,
            Err(e) => {
                last_err = Some(e.into());
                continue;
            }
        };
        let IpAddr::V4(responder_ip) = resp_addr.ip() else {
            last_err = Some(DriftError::Network("UPnP non-IPv4 SSDP responder ignored".into()));
            continue;
        };
        if !responder_ip.is_private() {
            last_err = Some(DriftError::Network(
                "UPnP SSDP responder is not RFC1918 LAN IP (SSRF protection)".into(),
            ));
            continue;
        }
        let ssdp_resp = String::from_utf8_lossy(&buf[..n]);
        let Some(location) = parse_ssdp_location(&ssdp_resp) else {
            last_err = Some(DriftError::Network("UPnP SSDP missing LOCATION".into()));
            continue;
        };
        let (xml, client_ip) =
            match lan_http_request(&location, responder_ip, "GET", None, None, gate).await {
                Ok(v) => v,
                Err(e) => {
                    last_err = Some(e);
                    continue;
                }
            };
        let Some((control_rel, service_type)) = parse_upnp_control_url(&xml) else {
            last_err = Some(DriftError::Network("UPnP WANIPConnection service not found".into()));
            continue;
        };
        let control_url = match Url::parse(&location).and_then(|base| base.join(&control_rel)) {
            Ok(u) => u.to_string(),
            Err(e) => {
                last_err = Some(DriftError::Network(e.to_string()));
                continue;
            }
        };
        if client_ip.is_unspecified() || client_ip.is_loopback() {
            last_err = Some(DriftError::Network(
                "could not determine LAN client IP for UPnP".into(),
            ));
            continue;
        }
        selected = Some((responder_ip, control_url, service_type, client_ip));
        break;
    }
    let (responder_ip, control_url, service_type, client_ip) =
        selected.ok_or_else(|| last_err.unwrap_or_else(|| DriftError::Network("UPnP SSDP timeout".into())))?;
    let soap = format!(
        r#"<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:AddPortMapping xmlns:u="{service_type}"><NewRemoteHost></NewRemoteHost><NewExternalPort>{internal_port}</NewExternalPort><NewProtocol>TCP</NewProtocol><NewInternalPort>{internal_port}</NewInternalPort><NewInternalClient>{client_ip}</NewInternalClient><NewEnabled>1</NewEnabled><NewPortMappingDescription>Drift</NewPortMappingDescription><NewLeaseDuration>{lifetime_secs}</NewLeaseDuration></u:AddPortMapping></s:Body></s:Envelope>"#
    );
    let action = format!("\"{service_type}#AddPortMapping\"");
    lan_http_request(&control_url, responder_ip, "POST", Some(&action), Some(&soap), gate).await?;
    Ok(PortMapping {
        external_port: internal_port,
        internal_port,
        protocol: MappingProtocol::UpnpIgd {
            control_url,
            service_type,
            responder_ip,
        },
    })
}

async fn upnp_delete_mapping(
    control_url: &str,
    service_type: &str,
    responder_ip: Ipv4Addr,
    external_port: u16,
    gate: &NetworkGate,
) -> Result<()> {
    let soap = format!(
        r#"<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:DeletePortMapping xmlns:u="{service_type}"><NewRemoteHost></NewRemoteHost><NewExternalPort>{external_port}</NewExternalPort><NewProtocol>TCP</NewProtocol></u:DeletePortMapping></s:Body></s:Envelope>"#
    );
    let action = format!("\"{service_type}#DeletePortMapping\"");
    let _ = lan_http_request(control_url, responder_ip, "POST", Some(&action), Some(&soap), gate).await?;
    Ok(())
}

async fn lan_http_request(
    raw_url: &str,
    expected_ip: Ipv4Addr,
    method: &str,
    soap_action: Option<&str>,
    body: Option<&str>,
    gate: &NetworkGate,
) -> Result<(String, Ipv4Addr)> {
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("UPnP HTTP blocked by VPN/proxy gate".into()));
    }
    let url = Url::parse(raw_url).map_err(|e| DriftError::Network(e.to_string()))?;
    if url.scheme() != "http" {
        return Err(DriftError::Network("UPnP only supports LAN http".into()));
    }
    let host = url
        .host_str()
        .ok_or_else(|| DriftError::Network("missing host".into()))?;
    let host_ip = host
        .parse::<Ipv4Addr>()
        .map_err(|_| DriftError::Network("UPnP URL must target SSDP responder IP".into()))?;
    if !host_ip.is_private() || host_ip != expected_ip {
        return Err(DriftError::Network(
            "UPnP URL host does not match RFC1918 SSDP responder (SSRF protection)".into(),
        ));
    }
    let port = url.port().unwrap_or(80);
    let target = SocketAddr::new(IpAddr::V4(host_ip), port);
    let deadline = tokio::time::Instant::now() + Duration::from_secs(4);
    let mut stream = tokio::time::timeout_at(deadline, TcpStream::connect(target))
        .await
        .map_err(|_| DriftError::Network("UPnP connect timeout".into()))??;
    let local_ip = match stream.local_addr()?.ip() {
        IpAddr::V4(v4) => v4,
        IpAddr::V6(_) => Ipv4Addr::UNSPECIFIED,
    };
    let path_and_query = match url.query() {
        Some(q) if !q.is_empty() => format!("{}?{q}", url.path()),
        _ => url.path().to_string(),
    };
    let payload = body.unwrap_or("");
    let mut req = format!(
        "{method} {path_and_query} HTTP/1.1\r\nHost: {host_ip}:{port}\r\nConnection: close\r\n"
    );
    if let Some(act) = soap_action {
        req.push_str(&format!(
            "Content-Type: text/xml; charset=\"utf-8\"\r\nSOAPACTION: {act}\r\nContent-Length: {}\r\n",
            payload.len()
        ));
    }
    req.push_str("\r\n");
    req.push_str(payload);
    if gate.is_lan_discovery_blocked() {
        return Err(DriftError::Network("UPnP HTTP blocked by VPN/proxy gate".into()));
    }
    tokio::time::timeout_at(deadline, stream.write_all(req.as_bytes()))
        .await
        .map_err(|_| DriftError::Network("UPnP write timeout".into()))??;
    let mut buf = Vec::new();
    let mut tmp = [0u8; 2048];
    while buf.len() < 65_536 {
        let n = tokio::time::timeout_at(deadline, stream.read(&mut tmp))
            .await
            .map_err(|_| DriftError::Network("UPnP read timeout".into()))??;
        if n == 0 {
            break;
        }
        buf.extend_from_slice(&tmp[..n]);
    }
    let text = String::from_utf8_lossy(&buf).to_string();
    let status = text
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| DriftError::Network("invalid UPnP HTTP status line".into()))?;
    if !(200..300).contains(&status) {
        return Err(DriftError::Network(format!("UPnP HTTP error {status}")));
    }
    Ok((text, local_ip))
}

pub fn parse_ssdp_location(resp: &str) -> Option<String> {
    for line in resp.lines() {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("location") {
                return Some(v.trim().to_string());
            }
        }
    }
    None
}

pub fn parse_upnp_control_url(xml: &str) -> Option<(String, String)> {
    for svc in [
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
    ] {
        if let Some(pos) = xml.find(svc) {
            let slice = &xml[pos..];
            if let Some(start) = slice.find("<controlURL>") {
                let rest = &slice[start + "<controlURL>".len()..];
                if let Some(end) = rest.find("</controlURL>") {
                    return Some((rest[..end].trim().to_string(), svc.to_string()));
                }
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_ssdp_upnp_natpmp_and_pcp() {
        let ssdp = "HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.1:5000/rootDesc.xml\r\n";
        assert_eq!(
            parse_ssdp_location(ssdp).as_deref(),
            Some("http://192.168.1.1:5000/rootDesc.xml")
        );
        let xml = "<service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>/ctl/IPConn</controlURL></service>";
        let (url, svc) = parse_upnp_control_url(xml).unwrap();
        assert_eq!(url, "/ctl/IPConn");
        assert!(svc.contains("WANIPConnection:1"));

        let mut natpmp = [0u8; 16];
        natpmp[0] = 0;
        natpmp[1] = 130;
        natpmp[10..12].copy_from_slice(&51413u16.to_be_bytes());
        assert_eq!(parse_natpmp_response(&natpmp).unwrap(), 51413);

        let nonce = [0x11u8; 12];
        let mut pcp = [0u8; 60];
        pcp[0] = 2;
        pcp[1] = 0x81;
        pcp[24..36].copy_from_slice(&nonce);
        pcp[42..44].copy_from_slice(&51414u16.to_be_bytes());
        assert_eq!(parse_pcp_response(&pcp, &nonce).unwrap(), 51414);
        assert!(parse_pcp_response(&pcp, &[0x22u8; 12]).is_err());
    }
}
