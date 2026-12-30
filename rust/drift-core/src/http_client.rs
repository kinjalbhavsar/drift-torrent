use crate::error::{DriftError, Result};
use crate::proxy::{connect_tracker_tcp_checked, NetworkGate};
use flate2::read::GzDecoder;
use rustls::ClientConfig;
use rustls_pki_types::ServerName;
use std::io::Read;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio_rustls::TlsConnector;
use url::Url;

const DEFAULT_TIMEOUT: Duration = Duration::from_secs(12);
const MAX_REDIRECTS: usize = 5;

static TLS_CONFIG: OnceLock<Arc<ClientConfig>> = OnceLock::new();

pub fn tls_client_config() -> Arc<ClientConfig> {
    TLS_CONFIG
        .get_or_init(|| {
            let mut roots = rustls::RootCertStore::empty();
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            #[allow(deprecated)]
            let provider = rustls::crypto::ring::default_provider();
            let config = ClientConfig::builder_with_provider(Arc::new(provider))
                .with_safe_default_protocol_versions()
                .expect("valid TLS protocol versions")
                .with_root_certificates(roots)
                .with_no_client_auth();
            Arc::new(config)
        })
        .clone()
}

/// Returns `true` if `ip` is loopback, private (RFC 1918), link-local, metadata,
/// multicast, unspecified, or IPv6 ULA — blocked by SSRF protection on user-supplied URLs.
pub fn is_non_public_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            o[0] == 0 // 0.0.0.0/8 ("this host on this network")
                || v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_unspecified()
                || v4.is_broadcast()
                || v4.is_multicast()
                || (o[0] == 100 && (o[1] & 0xc0) == 64) // CGNAT 100.64.0.0/10
                || (o[0] == 192 && o[1] == 0 && o[2] == 0) // 192.0.0.0/24
                || (o[0] == 192 && o[1] == 0 && o[2] == 2) // TEST-NET-1 192.0.2.0/24
                || (o[0] == 198 && (o[1] == 18 || o[1] == 19)) // 198.18.0.0/15
                || (o[0] == 198 && o[1] == 51 && o[2] == 100) // TEST-NET-2 198.51.100.0/24
                || (o[0] == 203 && o[1] == 0 && o[2] == 113) // TEST-NET-3 203.0.113.0/24
                || o[0] >= 240 // 240.0.0.0/4 reserved
        }
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return is_non_public_ip(IpAddr::V4(mapped));
            }
            let s = v6.segments();
            v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                || (s[0] == 0 && s[1] == 0 && s[2] == 0 && s[3] == 0 && s[4] == 0 && s[5] == 0) // deprecated IPv4-compatible ::/96
                || (s[0] & 0xfe00) == 0xfc00 // ULA fc00::/7
                || (s[0] & 0xffc0) == 0xfe80 // link-local fe80::/10
                || (s[0] & 0xffc0) == 0xfec0 // deprecated site-local fec0::/10
                || (s[0] == 0x0100 && s[1] == 0 && s[2] == 0 && s[3] == 0) // discard 100::/64
                || s[0] == 0x2002 // 6to4 2002::/16
                || (s[0] == 0x0064 && s[1] == 0xff9b && s[2] == 0 && s[3] == 0 && s[4] == 0 && s[5] == 0) // NAT64 64:ff9b::/96
                || (s[0] == 0x0064 && s[1] == 0xff9b && s[2] == 0x0001) // local-use NAT64 64:ff9b:1::/48
                || (s[0] == 0x2001 && s[1] == 0x0db8) // documentation 2001:db8::/32
        }
    }
}

pub struct HttpResponse {
    pub status: u16,
    pub final_url: Url,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

pub struct HttpGetOptions<'a> {
    pub max_bytes: usize,
    pub timeout: Duration,
    pub anonymous: bool,
    pub https_only: bool,
    pub block_private_ips: bool,
    pub range_header: Option<&'a str>,
    pub accept_gzip: bool,
    pub follow_redirects: bool,
}

#[derive(Debug)]
struct PinnedLeafCertVerifier {
    expected_sha256: [u8; 32],
    provider: Arc<rustls::crypto::CryptoProvider>,
}

impl rustls::client::danger::ServerCertVerifier for PinnedLeafCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &rustls_pki_types::CertificateDer<'_>,
        _intermediates: &[rustls_pki_types::CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: rustls_pki_types::UnixTime,
    ) -> std::result::Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        use sha2::{Digest, Sha256};
        use subtle::ConstantTimeEq;
        let digest = Sha256::digest(end_entity.as_ref());
        if digest.ct_eq(&self.expected_sha256).into() {
            Ok(rustls::client::danger::ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::General("pinned TLS certificate SHA-256 mismatch".into()))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &rustls_pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> std::result::Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &rustls_pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> std::result::Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        self.provider.signature_verification_algorithms.supported_schemes()
    }
}

pub fn tls_client_config_with_pin(pin_hex: &str) -> Result<Arc<ClientConfig>> {
    let cleaned: String = pin_hex.chars().filter(|c| *c != ':' && !c.is_whitespace()).collect();
    if cleaned.is_empty() {
        return Ok(tls_client_config());
    }
    let decoded = hex::decode(&cleaned)
        .map_err(|_| DriftError::Network("invalid SHA-256 cert pin hex".into()))?;
    let expected_sha256: [u8; 32] = decoded
        .try_into()
        .map_err(|_| DriftError::Network("SHA-256 cert pin must be 32 bytes".into()))?;
    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let verifier = Arc::new(PinnedLeafCertVerifier {
        expected_sha256,
        provider: provider.clone(),
    });
    let cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| DriftError::Network(format!("TLS config error: {e}")))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();
    Ok(Arc::new(cfg))
}

/// Gated HTTP/HTTPS GET honoring VPN kill switch, proxy kill switch, SOCKS5/HTTP proxy (`ATYP=0x03`),
/// IP blocklist, optional SSRF protection, redirect limit, and max body cap.
pub async fn http_get(
    raw_url: &str,
    gate: &NetworkGate,
    opts: HttpGetOptions<'_>,
) -> Result<HttpResponse> {
    http_request(raw_url, "GET", &[], None, gate, opts, None).await
}

fn is_tchar(b: u8) -> bool {
    matches!(
        b,
        b'!' | b'#' | b'$' | b'%' | b'&' | b'\'' | b'*' | b'+' | b'-' | b'.'
            | b'^' | b'_' | b'`' | b'|' | b'~'
    ) || b.is_ascii_alphanumeric()
}

fn is_valid_http_method(method: &str) -> bool {
    !method.is_empty() && method.len() <= 32 && method.bytes().all(is_tchar)
}

fn is_valid_header_name(name: &str) -> bool {
    !name.is_empty() && name.len() <= 128 && name.bytes().all(is_tchar)
}

fn is_forbidden_extra_header(name: &str) -> bool {
    name.eq_ignore_ascii_case("host")
        || name.eq_ignore_ascii_case("content-length")
        || name.eq_ignore_ascii_case("transfer-encoding")
        || name.eq_ignore_ascii_case("connection")
}

/// Gated HTTP/HTTPS request supporting custom method, headers, body, and optional SHA-256 leaf cert pin.
pub async fn http_request(
    raw_url: &str,
    method: &str,
    extra_headers: &[(String, String)],
    body_bytes: Option<&[u8]>,
    gate: &NetworkGate,
    opts: HttpGetOptions<'_>,
    pinned_cert_sha256: Option<&str>,
) -> Result<HttpResponse> {
    gate.check_vpn()?;
    if !is_valid_http_method(method) {
        return Err(DriftError::InvalidArgument(format!(
            "invalid HTTP method token '{method}'"
        )));
    }
    let mut url =
        Url::parse(raw_url).map_err(|e| DriftError::Network(format!("invalid URL: {e}")))?;
    let norm_host = |h: &str| h.trim_end_matches('.').to_ascii_lowercase();
    let orig_origin = (
        url.scheme().to_string(),
        norm_host(url.host_str().unwrap_or("")),
        url.port_or_known_default(),
    );

    for _ in 0..=MAX_REDIRECTS {
        let is_https = match url.scheme() {
            "https" => true,
            "http" => {
                if opts.https_only {
                    return Err(DriftError::Network(
                        "blocked non-HTTPS URL (HTTPS-only enabled)".into(),
                    ));
                }
                if pinned_cert_sha256.is_some_and(|s| !s.trim().is_empty()) {
                    return Err(DriftError::Network(
                        "certificate pin requires https:// URL".into(),
                    ));
                }
                false
            }
            other => {
                return Err(DriftError::Network(format!(
                    "unsupported URL scheme '{other}'"
                )));
            }
        };

        let host = url
            .host_str()
            .ok_or_else(|| DriftError::Network("URL missing host".into()))?
            .to_string();
        let bare_host = host
            .trim_start_matches('[')
            .trim_end_matches(']')
            .to_string();
        let port = url
            .port_or_known_default()
            .unwrap_or(if is_https { 443 } else { 80 });
        let cur_origin = (
            url.scheme().to_string(),
            norm_host(&host),
            url.port_or_known_default(),
        );
        let same_origin = cur_origin == orig_origin;
        let block_private = opts.block_private_ips || !same_origin;

        if block_private {
            let lower = bare_host.trim_end_matches('.').to_ascii_lowercase();
            if lower == "localhost" || lower.ends_with(".local") || lower.ends_with(".localhost") {
                return Err(DriftError::Network(
                    "blocked local hostname (SSRF protection)".into(),
                ));
            }
            if let Ok(ip) = bare_host.parse::<IpAddr>() {
                if is_non_public_ip(ip) {
                    return Err(DriftError::Network(
                        "blocked non-public IP (SSRF protection)".into(),
                    ));
                }
            }
        }

        // Enforce proxy kill switch strictly before considering direct SSRF-checked connect.
        let proxy = gate.proxy_config();
        if proxy.is_misconfigured_kill_switch() {
            return Err(DriftError::Proxy(
                "proxy kill switch active with incomplete proxy settings".into(),
            ));
        }
        if proxy.proxy_kill_switch
            && proxy.kind != crate::proxy::ProxyKind::None
            && !proxy.is_active_for_trackers()
        {
            return Err(DriftError::Proxy(
                "blocked direct HTTP request (proxy kill switch enabled)".into(),
            ));
        }

        let tcp = if block_private && !proxy.is_active_for_trackers() {
            connect_public_checked(gate, &bare_host, port, opts.timeout).await?
        } else {
            connect_tracker_tcp_checked(gate, &bare_host, port, opts.timeout, block_private)
                .await?
        };

        let path_and_query = match url.query() {
            Some(q) if !q.is_empty() => format!("{}?{q}", url.path()),
            _ => url.path().to_string(),
        };
        let host_hdr = if url.port().is_some() {
            format!("{host}:{port}")
        } else {
            host.clone()
        };
        let ua = if opts.anonymous {
            ""
        } else {
            "User-Agent: Drift/0.2.0\r\n"
        };
        let range_line = opts
            .range_header
            .filter(|r| !r.contains('\r') && !r.contains('\n') && !r.contains('\0'))
            .map(|r| format!("Range: {r}\r\n"))
            .unwrap_or_default();
        let enc_hdr = if opts.accept_gzip {
            "Accept-Encoding: gzip, identity\r\n"
        } else {
            "Accept-Encoding: identity\r\n"
        };
        let mut custom_hdrs = String::new();
        for (k, v) in extra_headers {
            if !is_valid_header_name(k) {
                return Err(DriftError::InvalidArgument(format!(
                    "invalid HTTP header name '{k}'"
                )));
            }
            if is_forbidden_extra_header(k) {
                continue;
            }
            if !same_origin
                && (k.eq_ignore_ascii_case("cookie") || k.eq_ignore_ascii_case("authorization"))
            {
                continue;
            }
            if !v.contains('\r') && !v.contains('\n') && !v.contains('\0') {
                custom_hdrs.push_str(&format!("{k}: {v}\r\n"));
            }
        }
        if let Some(b) = body_bytes {
            custom_hdrs.push_str(&format!("Content-Length: {}\r\n", b.len()));
        }
        let head = format!(
            "{method} {path_and_query} HTTP/1.1\r\nHost: {host_hdr}\r\n{ua}{range_line}{enc_hdr}{custom_hdrs}Connection: close\r\n\r\n"
        );
        let mut req_buf = Vec::with_capacity(head.len().saturating_add(body_bytes.map_or(0, |b| b.len())));
        req_buf.extend_from_slice(head.as_bytes());
        if let Some(b) = body_bytes {
            req_buf.extend_from_slice(b);
        }

        let is_head = method.eq_ignore_ascii_case("HEAD");
        let raw = if is_https {
            let tls_cfg = match pinned_cert_sha256.filter(|s| !s.trim().is_empty()) {
                Some(pin) => tls_client_config_with_pin(pin)?,
                None => tls_client_config(),
            };
            let connector = TlsConnector::from(tls_cfg);
            let server_name = ServerName::try_from(bare_host.clone())
                .map_err(|_| DriftError::Network("invalid TLS hostname".into()))?;
            let mut tls = tokio::time::timeout(opts.timeout, connector.connect(server_name, tcp))
                .await
                .map_err(|_| DriftError::Network("TLS handshake timed out".into()))?
                .map_err(|e| DriftError::Network(format!("TLS handshake failed: {e}")))?;
            roundtrip(&mut tls, &req_buf, opts.max_bytes, opts.timeout, is_head).await?
        } else {
            let mut tcp = tcp;
            roundtrip(&mut tcp, &req_buf, opts.max_bytes, opts.timeout, is_head).await?
        };

        let (status, location, headers, body) = parse_response(&raw, opts.max_bytes, is_head)?;
        if opts.follow_redirects
            && matches!(status, 301 | 302 | 303 | 307 | 308)
            && method.eq_ignore_ascii_case("GET")
        {
            let loc = location
                .ok_or_else(|| DriftError::Network("redirect missing Location header".into()))?;
            let next_url = url
                .join(&loc)
                .map_err(|e| DriftError::Network(format!("invalid redirect URL: {e}")))?;
            if is_https && next_url.scheme() == "http" {
                return Err(DriftError::Network(
                    "blocked HTTPS-to-HTTP redirect downgrade".into(),
                ));
            }
            url = next_url;
            continue;
        }
        return Ok(HttpResponse {
            status,
            final_url: url,
            headers,
            body,
        });
    }
    Err(DriftError::Network("too many HTTP redirects".into()))
}

async fn connect_public_checked(
    gate: &NetworkGate,
    host: &str,
    port: u16,
    timeout: Duration,
) -> Result<tokio::net::TcpStream> {
    gate.check_vpn()?;
    let addrs: Vec<SocketAddr> = tokio::time::timeout(timeout, tokio::net::lookup_host((host, port)))
        .await
        .map_err(|_| DriftError::Network("DNS lookup timed out".into()))?
        .map_err(|e| DriftError::Network(format!("DNS lookup failed: {e}")))?
        .collect();
    let mut last_err = None;
    for addr in addrs {
        if is_non_public_ip(addr.ip()) {
            return Err(DriftError::Network("blocked non-public resolved IP (SSRF protection)".into()));
        }
        gate.check_ip(addr.ip())?;
        match tokio::time::timeout(timeout, tokio::net::TcpStream::connect(addr)).await {
            Ok(Ok(s)) => {
                let _ = s.set_nodelay(true);
                return Ok(s);
            }
            Ok(Err(e)) => last_err = Some(DriftError::Network(e.to_string())),
            Err(_) => last_err = Some(DriftError::Network("connect timed out".into())),
        }
    }
    Err(last_err.unwrap_or_else(|| DriftError::Network("no reachable public IP".into())))
}

async fn roundtrip<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    req: &[u8],
    max_bytes: usize,
    timeout: Duration,
    is_head: bool,
) -> Result<Vec<u8>> {
    let deadline = tokio::time::Instant::now() + timeout;
    tokio::time::timeout_at(deadline, stream.write_all(req))
        .await
        .map_err(|_| DriftError::Network("HTTP write timed out".into()))??;
    tokio::time::timeout_at(deadline, stream.flush())
        .await
        .map_err(|_| DriftError::Network("HTTP write timed out".into()))??;
    let max_total = max_bytes.saturating_add(max_bytes / 16).saturating_add(65_536);
    let mut buf = Vec::with_capacity(4096);
    let mut chunk = [0u8; 8192];
    let mut expected_total_len: Option<usize> = None;
    let mut headers_parsed = false;
    let mut is_chunked_resp = false;
    let mut chunk_state = ChunkedFramingState::default();
    loop {
        if let Some(target_len) = expected_total_len {
            if buf.len() >= target_len {
                break;
            }
        }
        if headers_parsed && is_chunked_resp && chunk_state.advance(&buf)? {
            break;
        }
        let n = tokio::time::timeout_at(deadline, stream.read(&mut chunk))
            .await
            .map_err(|_| DriftError::Network("HTTP read timed out".into()))??;
        if n == 0 {
            if headers_parsed && is_chunked_resp && !chunk_state.is_done() {
                return Err(DriftError::Network("truncated chunked HTTP response".into()));
            }
            break;
        }
        if buf.len().saturating_add(n) > max_total {
            return Err(DriftError::Network("HTTP response exceeds max size".into()));
        }
        buf.extend_from_slice(&chunk[..n]);
        while !headers_parsed {
            let Some(split) = buf.windows(4).position(|w| w == b"\r\n\r\n") else {
                if buf.len() > 65_536 {
                    return Err(DriftError::Network("HTTP headers exceed max size".into()));
                }
                break;
            };
            let body_start = split.saturating_add(4);
            let hdr_str = std::str::from_utf8(&buf[..split])
                .map_err(|_| DriftError::Network("non-UTF8 HTTP headers".into()))?;
            let mut lines = hdr_str.lines();
            let status = lines
                .next()
                .and_then(|l| l.split_whitespace().nth(1))
                .and_then(|s| s.parse::<u16>().ok())
                .unwrap_or(0);
            if status == 101 {
                return Err(DriftError::Network("HTTP 101 Switching Protocols is not supported".into()));
            }
            // Skip interim 1xx informational responses (e.g. 100 Continue, 103 Early Hints).
            if (100..200).contains(&status) {
                buf.drain(..body_start);
                continue;
            }
            headers_parsed = true;
            chunk_state = ChunkedFramingState::new(body_start);
            let no_body_status = is_head || matches!(status, 204 | 304);
            if no_body_status {
                return Ok(buf);
            }
            let mut is_chunked = false;
            let mut content_len: Option<usize> = None;
            for line in lines {
                if let Some((k, v)) = line.split_once(':') {
                    let kt = k.trim();
                    let vt = v.trim();
                    if kt.eq_ignore_ascii_case("transfer-encoding")
                        && vt.to_ascii_lowercase().contains("chunked")
                    {
                        is_chunked = true;
                    } else if kt.eq_ignore_ascii_case("content-length") {
                        let cl = vt.parse::<usize>().map_err(|_| {
                            DriftError::Network("invalid HTTP Content-Length header".into())
                        })?;
                        if let Some(prev) = content_len {
                            if prev != cl {
                                return Err(DriftError::Network(
                                    "conflicting duplicate HTTP Content-Length headers".into(),
                                ));
                            }
                        }
                        if cl > max_bytes {
                            return Err(DriftError::Network(
                                "HTTP Content-Length exceeds max size".into(),
                            ));
                        }
                        content_len = Some(cl);
                    }
                }
            }
            is_chunked_resp = is_chunked;
            if !is_chunked {
                if let Some(cl) = content_len {
                    expected_total_len = Some(body_start.saturating_add(cl));
                }
            }
        }
    }
    Ok(buf)
}

const MAX_CHUNK_LINE_BYTES: usize = 4096;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ChunkStage {
    SizeLine,
    Data(usize),
    Trailers,
    Done,
}

#[derive(Debug, Clone, Copy)]
struct ChunkedFramingState {
    pos: usize,
    stage: ChunkStage,
}

impl Default for ChunkedFramingState {
    fn default() -> Self {
        Self::new(0)
    }
}

impl ChunkedFramingState {
    fn new(body_start: usize) -> Self {
        Self {
            pos: body_start,
            stage: ChunkStage::SizeLine,
        }
    }

    fn is_done(&self) -> bool {
        self.stage == ChunkStage::Done
    }

    /// Incrementally advances chunk framing state in O(N) total time across reads.
    /// Returns `Ok(true)` once the terminating chunk and optional trailers are complete.
    fn advance(&mut self, buf: &[u8]) -> Result<bool> {
        loop {
            match self.stage {
                ChunkStage::Done => return Ok(true),
                ChunkStage::SizeLine => {
                    let rem = &buf[self.pos..];
                    let Some(rel_crlf) = rem.windows(2).position(|w| w == b"\r\n") else {
                        if rem.len() > MAX_CHUNK_LINE_BYTES + 1
                            || (rem.len() == MAX_CHUNK_LINE_BYTES + 1 && !rem.ends_with(b"\r"))
                        {
                            return Err(DriftError::Network("HTTP chunk size line exceeds limit".into()));
                        }
                        return Ok(false);
                    };
                    if rel_crlf > MAX_CHUNK_LINE_BYTES {
                        return Err(DriftError::Network("HTTP chunk size line exceeds limit".into()));
                    }
                    let line = std::str::from_utf8(&rem[..rel_crlf])
                        .map_err(|_| DriftError::Network("invalid UTF-8 in chunk size line".into()))?;
                    let hex_part = line.split(';').next().unwrap_or("").trim();
                    let chunk_len = usize::from_str_radix(hex_part, 16)
                        .map_err(|_| DriftError::Network("invalid HTTP chunk size".into()))?;
                    self.pos += rel_crlf + 2;
                    if chunk_len == 0 {
                        self.stage = ChunkStage::Trailers;
                    } else {
                        self.stage = ChunkStage::Data(chunk_len);
                    }
                }
                ChunkStage::Data(chunk_len) => {
                    let Some(after_data) = self.pos.checked_add(chunk_len).and_then(|v| v.checked_add(2)) else {
                        return Err(DriftError::Network("HTTP chunk size overflow".into()));
                    };
                    if buf.len() < after_data {
                        return Ok(false);
                    }
                    if &buf[self.pos + chunk_len..after_data] != b"\r\n" {
                        return Err(DriftError::Network("missing CRLF after HTTP chunk".into()));
                    }
                    self.pos = after_data;
                    self.stage = ChunkStage::SizeLine;
                }
                ChunkStage::Trailers => {
                    let rem = &buf[self.pos..];
                    if rem.len() < 2 {
                        return Ok(false);
                    }
                    if &rem[..2] == b"\r\n" {
                        self.pos += 2;
                        self.stage = ChunkStage::Done;
                        return Ok(true);
                    }
                    let Some(tr_rel) = rem.windows(2).position(|w| w == b"\r\n") else {
                        if rem.len() > MAX_CHUNK_LINE_BYTES + 1
                            || (rem.len() == MAX_CHUNK_LINE_BYTES + 1 && !rem.ends_with(b"\r"))
                        {
                            return Err(DriftError::Network("HTTP trailer line exceeds limit".into()));
                        }
                        return Ok(false);
                    };
                    if tr_rel > MAX_CHUNK_LINE_BYTES {
                        return Err(DriftError::Network("HTTP trailer line exceeds limit".into()));
                    }
                    self.pos += tr_rel + 2;
                }
            }
        }
    }
}

#[cfg(test)]
fn is_chunked_body_complete(body: &[u8]) -> Result<bool> {
    let mut state = ChunkedFramingState::new(0);
    state.advance(body)
}

type ParsedHttpResponse = (u16, Option<String>, Vec<(String, String)>, Vec<u8>);

fn parse_response(raw: &[u8], max_bytes: usize, is_head: bool) -> Result<ParsedHttpResponse> {
    let split = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| DriftError::Network("malformed HTTP response".into()))?;
    let headers_str = std::str::from_utf8(&raw[..split])
        .map_err(|_| DriftError::Network("non-UTF8 HTTP headers".into()))?;
    let mut lines = headers_str.lines();
    let status_line = lines.next().unwrap_or("");
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| DriftError::Network("invalid HTTP status line".into()))?;
    let mut location = None;
    let mut is_chunked = false;
    let mut is_gzip = false;
    let mut content_len: Option<usize> = None;
    let mut headers = Vec::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let kt = k.trim();
            let vt = v.trim();
            headers.push((kt.to_string(), vt.to_string()));
            if kt.eq_ignore_ascii_case("location") {
                location = Some(vt.to_string());
            } else if kt.eq_ignore_ascii_case("transfer-encoding")
                && vt.to_ascii_lowercase().contains("chunked")
            {
                is_chunked = true;
            } else if kt.eq_ignore_ascii_case("content-length") {
                let cl = vt.parse::<usize>().map_err(|_| {
                    DriftError::Network("invalid HTTP Content-Length header".into())
                })?;
                if let Some(prev) = content_len {
                    if prev != cl {
                        return Err(DriftError::Network(
                            "conflicting duplicate HTTP Content-Length headers".into(),
                        ));
                    }
                }
                content_len = Some(cl);
            } else if kt.eq_ignore_ascii_case("content-encoding")
                && vt.to_ascii_lowercase().contains("gzip")
            {
                is_gzip = true;
            }
        }
    }
    let no_body = is_head || matches!(status, 204 | 304) || (100..200).contains(&status);
    if no_body {
        return Ok((status, location, headers, Vec::new()));
    }
    let body_raw = &raw[split.saturating_add(4)..];
    let decoded = if is_chunked {
        decode_chunked(body_raw, max_bytes)?
    } else if let Some(cl) = content_len {
        if cl > max_bytes {
            return Err(DriftError::Network("HTTP Content-Length exceeds max size".into()));
        }
        if body_raw.len() < cl {
            return Err(DriftError::Network("truncated HTTP body".into()));
        }
        body_raw[..cl].to_vec()
    } else {
        body_raw.to_vec()
    };
    let final_body = if is_gzip {
        let mut dec = GzDecoder::new(decoded.as_slice()).take((max_bytes.saturating_add(1)) as u64);
        let mut out = Vec::new();
        dec.read_to_end(&mut out)
            .map_err(|e| DriftError::Network(format!("gzip decode error: {e}")))?;
        if out.len() > max_bytes {
            return Err(DriftError::Network("decompressed HTTP body too large".into()));
        }
        out
    } else if decoded.len() > max_bytes {
        return Err(DriftError::Network("HTTP body exceeds max size".into()));
    } else {
        decoded
    };
    Ok((status, location, headers, final_body))
}

fn decode_chunked(mut data: &[u8], max_bytes: usize) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    let mut saw_eof_chunk = false;
    while let Some(pos) = data.windows(2).position(|w| w == b"\r\n") {
        let size_str = std::str::from_utf8(&data[..pos])
            .map_err(|_| DriftError::Network("invalid chunk size".into()))?
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        let size = usize::from_str_radix(size_str, 16)
            .map_err(|_| DriftError::Network("invalid hex chunk size".into()))?;
        data = &data[pos + 2..];
        if size == 0 {
            saw_eof_chunk = true;
            break;
        }
        if data.len() < size {
            return Err(DriftError::Network("truncated chunked body".into()));
        }
        if out.len() + size > max_bytes {
            return Err(DriftError::Network("chunked HTTP body too large".into()));
        }
        out.extend_from_slice(&data[..size]);
        data = &data[size..];
        if !data.starts_with(b"\r\n") {
            return Err(DriftError::Network("malformed chunked terminator".into()));
        }
        data = &data[2..];
    }
    if !saw_eof_chunk {
        return Err(DriftError::Network("truncated chunked body".into()));
    }
    Ok(out)
}

pub fn default_timeout() -> Duration {
    DEFAULT_TIMEOUT
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ssrf_blocks_private_loopback_and_link_local() {
        assert!(is_non_public_ip("0.0.0.1".parse().unwrap()));
        assert!(is_non_public_ip("127.0.0.1".parse().unwrap()));
        assert!(is_non_public_ip("10.0.0.1".parse().unwrap()));
        assert!(is_non_public_ip("192.0.2.1".parse().unwrap()));
        assert!(is_non_public_ip("192.168.1.1".parse().unwrap()));
        assert!(is_non_public_ip("169.254.169.254".parse().unwrap()));
        assert!(is_non_public_ip("100.64.0.1".parse().unwrap()));
        assert!(is_non_public_ip("::1".parse().unwrap()));
        assert!(is_non_public_ip("fc00::1".parse().unwrap()));
        assert!(is_non_public_ip("fe80::1".parse().unwrap()));
        assert!(is_non_public_ip("::ffff:127.0.0.1".parse().unwrap()));
        assert!(is_non_public_ip("64:ff9b::1.1.1.1".parse().unwrap()));
        assert!(is_non_public_ip("2001:db8::1".parse().unwrap()));
        assert!(is_non_public_ip("::127.0.0.1".parse().unwrap()));
        assert!(is_non_public_ip("fec0::1".parse().unwrap()));
        assert!(is_non_public_ip("100::1".parse().unwrap()));
        assert!(is_non_public_ip("2002:7f00:0001::".parse().unwrap()));
        assert!(!is_non_public_ip("1.1.1.1".parse().unwrap()));
        assert!(!is_non_public_ip("2606:4700:4700::1111".parse().unwrap()));
        assert!(is_valid_http_method("GET"));
        assert!(!is_valid_http_method("GET\r\nX-Inject: 1"));
        assert!(!is_valid_header_name("Bad:Header"));
        assert!(is_forbidden_extra_header("Host"));
    }

    #[test]
    fn chunked_decoder_rejects_missing_terminator() {
        assert!(decode_chunked(b"5\r\nhello\r\n", 1024).is_err());
        assert!(decode_chunked(b"5\r\nhello0\r\n\r\n", 1024).is_err());
        assert_eq!(decode_chunked(b"5\r\nhello\r\n0\r\n\r\n", 1024).unwrap(), b"hello");
    }

    #[test]
    fn parse_response_enforces_content_length_truncation() {
        let truncated = b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nhello";
        assert!(parse_response(truncated, 1024, false).is_err());
        let ok = b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello";
        let (st, _, _, body) = parse_response(ok, 1024, false).unwrap();
        assert_eq!(st, 200);
        assert_eq!(body, b"hello");

        let bad_cl = b"HTTP/1.1 200 OK\r\nContent-Length: abc\r\n\r\nhello";
        assert!(parse_response(bad_cl, 1024, false).is_err());

        let dup_cl = b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 4\r\n\r\nhello";
        assert!(parse_response(dup_cl, 1024, false).is_err());
    }

    #[tokio::test]
    async fn blocks_ip_literal_cross_origin_redirect_and_http_pin_and_skips_1xx() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target_port = target.local_addr().unwrap().port();
        tokio::spawn(async move {
            if let Ok((mut s, _)) = target.accept().await {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf).await;
                let _ = s
                    .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nsecret")
                    .await;
            }
        });

        let redir = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let redir_port = redir.local_addr().unwrap().port();
        tokio::spawn(async move {
            if let Ok((mut s, _)) = redir.accept().await {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf).await;
                let resp = format!(
                    "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:{target_port}/secret\r\nContent-Length: 0\r\n\r\n"
                );
                let _ = s.write_all(resp.as_bytes()).await;
            }
        });

        let mk_opts = || HttpGetOptions {
            max_bytes: 1024,
            timeout: Duration::from_secs(3),
            anonymous: false,
            https_only: false,
            block_private_ips: false,
            range_header: None,
            accept_gzip: false,
            follow_redirects: true,
        };
        let gate = NetworkGate::new();
        let redir_url = format!("http://127.0.0.1:{redir_port}/start");
        let err = http_get(&redir_url, &gate, mk_opts()).await;
        assert!(err.is_err(), "cross-origin IP-literal redirect must be blocked");

        let pin = "00".repeat(32);
        let pin_err = http_request(
            &redir_url,
            "GET",
            &[],
            None,
            &gate,
            mk_opts(),
            Some(&pin),
        )
        .await;
        assert!(pin_err.is_err(), "pinned_cert_sha256 on http:// must fail");

        let cont = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cont_port = cont.local_addr().unwrap().port();
        tokio::spawn(async move {
            if let Ok((mut s, _)) = cont.accept().await {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf).await;
                let _ = s
                    .write_all(b"HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
                    .await;
            }
        });
        let cont_resp = http_get(&format!("http://127.0.0.1:{cont_port}/c"), &gate, mk_opts())
            .await
            .unwrap();
        assert_eq!(cont_resp.status, 200);
        assert_eq!(cont_resp.body, b"ok");
    }

    #[test]
    fn chunked_body_completeness_handles_embedded_terminator_and_trailers() {
        let embedded = b"a\r\nxx\r\n0\r\n\r\ny\r\n";
        assert!(!is_chunked_body_complete(embedded).unwrap());
        let with_ext_and_trailer = b"5;ext=1\r\nhello\r\n0\r\nX-Check: 1\r\n\r\n";
        assert!(is_chunked_body_complete(with_ext_and_trailer).unwrap());
        let incomplete_trailer = b"5\r\nhello\r\n0\r\nX-Check: 1\r\n";
        assert!(!is_chunked_body_complete(incomplete_trailer).unwrap());

        // Incremental byte-by-byte feeding matches full-buffer result.
        let mut inc = ChunkedFramingState::new(0);
        for i in 1..with_ext_and_trailer.len() {
            assert!(!inc.advance(&with_ext_and_trailer[..i]).unwrap());
        }
        assert!(inc.advance(with_ext_and_trailer).unwrap());

        // Oversized chunk size line must fail fast.
        let huge_line = vec![b'a'; MAX_CHUNK_LINE_BYTES + 16];
        assert!(is_chunked_body_complete(&huge_line).is_err());
    }

    #[tokio::test]
    async fn http_client_rejects_101_and_truncated_chunked_eof() {
        let gate = NetworkGate::new();
        let mk_opts = || HttpGetOptions {
            max_bytes: 1024,
            timeout: Duration::from_secs(3),
            anonymous: false,
            https_only: false,
            block_private_ips: false,
            range_header: None,
            accept_gzip: false,
            follow_redirects: false,
        };

        let srv101 = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let p101 = srv101.local_addr().unwrap().port();
        tokio::spawn(async move {
            if let Ok((mut s, _)) = srv101.accept().await {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf).await;
                let _ = s.write_all(b"HTTP/1.1 101 Switching Protocols\r\n\r\n").await;
            }
        });
        assert!(http_get(&format!("http://127.0.0.1:{p101}/ws"), &gate, mk_opts()).await.is_err());

        let srv_trunc = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let p_trunc = srv_trunc.local_addr().unwrap().port();
        tokio::spawn(async move {
            if let Ok((mut s, _)) = srv_trunc.accept().await {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf).await;
                let _ = s
                    .write_all(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhel")
                    .await;
            }
        });
        assert!(http_get(&format!("http://127.0.0.1:{p_trunc}/t"), &gate, mk_opts()).await.is_err());

        // Legal 4096-byte chunk size line split right after CR before LF arrives.
        let mut split_line = b"1;".to_vec();
        split_line.resize(MAX_CHUNK_LINE_BYTES, b'a');
        split_line.push(b'\r');
        let mut st = ChunkedFramingState::new(0);
        assert!(!st.advance(&split_line).unwrap(), "split after CR at max line length must be accepted");
        split_line.extend_from_slice(b"\nx\r\n0\r\n\r\n");
        assert!(st.advance(&split_line).unwrap(), "completing LF and body must finish cleanly");
    }
}
