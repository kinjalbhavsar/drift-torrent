use flate2::read::GzDecoder;
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

/// Fast O(log N) IP range blocklist supporting PeerGuardian `.p2p`, eMule `.dat`
/// (respecting access levels `< 128`), CIDR notation, and gzip-compressed `.gz` lists.
#[derive(Debug, Clone, Default)]
pub struct IpFilter {
    v4_ranges: Vec<(u32, u32)>,
    v6_ranges: Vec<(u128, u128)>,
    rejected_lines: usize,
}

impl IpFilter {
    pub fn empty() -> Self {
        Self::default()
    }

    /// Fail-closed filter that blocks every IPv4 and IPv6 address.
    pub fn block_all() -> Self {
        Self {
            v4_ranges: vec![(0, u32::MAX)],
            v6_ranges: vec![(0, u128::MAX)],
            rejected_lines: 0,
        }
    }

    /// Auto-detect gzip magic (`0x1f 0x8b`) and parse rules (capped at 64 MiB decompressed).
    pub fn from_rules_bytes(bytes: &[u8]) -> Self {
        Self::from_rules_bytes_checked(bytes).unwrap_or_else(|e| {
            log::warn!("Failed to parse IP filter bytes: {e}");
            Self::empty()
        })
    }

    /// Strict variant that fails closed on corrupt gzip or decompressed payloads exceeding 64 MiB.
    pub fn from_rules_bytes_checked(bytes: &[u8]) -> crate::error::Result<Self> {
        const MAX_RULES_BYTES: usize = 64 * 1024 * 1024;
        if bytes.len() >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b {
            let mut dec = GzDecoder::new(bytes).take(MAX_RULES_BYTES as u64 + 1);
            let mut raw = Vec::new();
            dec.read_to_end(&mut raw).map_err(|e| {
                crate::error::DriftError::InvalidArgument(format!("corrupt gzip IP filter: {e}"))
            })?;
            if raw.len() > MAX_RULES_BYTES {
                return Err(crate::error::DriftError::InvalidArgument(
                    "decompressed IP filter exceeds 64 MiB limit".into(),
                ));
            }
            let text = String::from_utf8_lossy(&raw);
            return Ok(Self::from_rules_text(&text));
        }
        if bytes.len() > MAX_RULES_BYTES {
            return Err(crate::error::DriftError::InvalidArgument(
                "IP filter exceeds 64 MiB limit".into(),
            ));
        }
        let text = String::from_utf8_lossy(bytes);
        Ok(Self::from_rules_text(&text))
    }

    pub fn from_rules_text(text: &str) -> Self {
        let mut v4 = Vec::new();
        let mut v6 = Vec::new();
        let mut rejected_lines = 0usize;

        for raw_line in text.lines() {
            let line = raw_line.trim();
            if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
                continue;
            }

            // 1. PeerGuardian `.p2p`: "Description (may contain commas/colons):start-end"
            // Scan ':' delimiters so IPv6 addresses containing colons parse cleanly.
            let mut matched_p2p = false;
            for (idx, _) in line.match_indices(':') {
                let candidate = line[idx + 1..].trim();
                if parse_range_into(candidate, &mut v4, &mut v6) {
                    matched_p2p = true;
                    break;
                }
            }
            if matched_p2p {
                continue;
            }

            // 2. eMule `.dat`: "start - end , level , description" (block only level < 128)
            if let Some((left, rest)) = line.split_once(',') {
                let level_ok = rest
                    .split(',')
                    .next()
                    .and_then(|s| s.trim().parse::<u32>().ok())
                    .map(|lvl| lvl < 128)
                    .unwrap_or(true);
                if !level_ok {
                    continue;
                }
                if parse_range_into(left.trim(), &mut v4, &mut v6) {
                    continue;
                }
            }

            // 3. Bare range or CIDR ("start-end" or "192.0.2.0/24" or "2001:db8::/32").
            if parse_range_into(line, &mut v4, &mut v6) || parse_cidr_into(line, &mut v4, &mut v6) {
                continue;
            }
            rejected_lines += 1;
        }

        if rejected_lines > 0 {
            log::warn!("IP filter ignored {rejected_lines} unrecognized line(s)");
        }

        Self {
            v4_ranges: merge_u32(v4),
            v6_ranges: merge_u128(v6),
            rejected_lines,
        }
    }

    pub fn is_blocked(&self, ip: IpAddr) -> bool {
        match ip {
            IpAddr::V4(v4) => contains_u32(&self.v4_ranges, u32::from(v4)),
            IpAddr::V6(v6) => {
                if let Some(mapped) = v6.to_ipv4_mapped() {
                    if contains_u32(&self.v4_ranges, u32::from(mapped)) {
                        return true;
                    }
                }
                contains_u128(&self.v6_ranges, u128::from(v6))
            }
        }
    }

    pub fn rule_count(&self) -> usize {
        self.v4_ranges.len() + self.v6_ranges.len()
    }

    pub fn rejected_count(&self) -> usize {
        self.rejected_lines
    }
}

/// Parse an IPv4 address allowing standard eMule `.dat` zero-padded decimal octets
/// (e.g. `064.094.089.000`). Octets are strictly decimal `0..=255` (never octal).
fn parse_ipv4_lenient(s: &str) -> Option<Ipv4Addr> {
    if let Ok(ip) = s.parse::<Ipv4Addr>() {
        return Some(ip);
    }
    let mut parts = s.split('.');
    let mut octets = [0u8; 4];
    for slot in &mut octets {
        let p = parts.next()?;
        if p.is_empty() || p.len() > 3 || !p.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let val = p.parse::<u16>().ok()?;
        if val > 255 {
            return None;
        }
        *slot = val as u8;
    }
    if parts.next().is_some() {
        return None;
    }
    Some(Ipv4Addr::from(octets))
}

fn parse_range_into(range_part: &str, v4: &mut Vec<(u32, u32)>, v6: &mut Vec<(u128, u128)>) -> bool {
    let Some((start_s, end_s)) = range_part.split_once('-') else {
        return false;
    };
    let start_s = start_s.trim();
    let end_s = end_s.trim();
    if let (Some(a), Some(b)) = (parse_ipv4_lenient(start_s), parse_ipv4_lenient(end_s)) {
        v4.push((u32::from(a).min(u32::from(b)), u32::from(a).max(u32::from(b))));
        return true;
    }
    if let (Ok(a), Ok(b)) = (start_s.parse::<Ipv6Addr>(), end_s.parse::<Ipv6Addr>()) {
        v6.push((u128::from(a).min(u128::from(b)), u128::from(a).max(u128::from(b))));
        return true;
    }
    false
}

fn parse_cidr_into(s: &str, v4: &mut Vec<(u32, u32)>, v6: &mut Vec<(u128, u128)>) -> bool {
    let Some((ip_s, prefix_s)) = s.split_once('/') else {
        return false;
    };
    let Ok(prefix) = prefix_s.trim().parse::<u32>() else {
        return false;
    };
    if let Some(ip) = parse_ipv4_lenient(ip_s.trim()) {
        if prefix > 32 {
            return false;
        }
        let val = u32::from(ip);
        let mask = if prefix == 0 { 0 } else { u32::MAX << (32 - prefix) };
        let lo = val & mask;
        let hi = lo | !mask;
        v4.push((lo, hi));
        return true;
    }
    if let Ok(ip) = ip_s.trim().parse::<Ipv6Addr>() {
        if prefix > 128 {
            return false;
        }
        let val = u128::from(ip);
        let mask = if prefix == 0 { 0 } else { u128::MAX << (128 - prefix) };
        let lo = val & mask;
        let hi = lo | !mask;
        v6.push((lo, hi));
        return true;
    }
    false
}

fn merge_u32(mut ranges: Vec<(u32, u32)>) -> Vec<(u32, u32)> {
    if ranges.is_empty() {
        return ranges;
    }
    ranges.sort_unstable();
    let mut merged = Vec::with_capacity(ranges.len());
    let mut cur = ranges[0];
    for (lo, hi) in ranges.into_iter().skip(1) {
        if lo <= cur.1.saturating_add(1) {
            cur.1 = cur.1.max(hi);
        } else {
            merged.push(cur);
            cur = (lo, hi);
        }
    }
    merged.push(cur);
    merged
}

fn merge_u128(mut ranges: Vec<(u128, u128)>) -> Vec<(u128, u128)> {
    if ranges.is_empty() {
        return ranges;
    }
    ranges.sort_unstable();
    let mut merged = Vec::with_capacity(ranges.len());
    let mut cur = ranges[0];
    for (lo, hi) in ranges.into_iter().skip(1) {
        if lo <= cur.1.saturating_add(1) {
            cur.1 = cur.1.max(hi);
        } else {
            merged.push(cur);
            cur = (lo, hi);
        }
    }
    merged.push(cur);
    merged
}

fn contains_u32(ranges: &[(u32, u32)], val: u32) -> bool {
    let idx = ranges.partition_point(|r| r.0 <= val);
    idx > 0 && val <= ranges[idx - 1].1
}

fn contains_u128(ranges: &[(u128, u128)], val: u128) -> bool {
    let idx = ranges.partition_point(|r| r.0 <= val);
    idx > 0 && val <= ranges[idx - 1].1
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::{write::GzEncoder, Compression};
    use std::io::Write;

    #[test]
    fn parses_p2p_commas_emule_levels_cidr_and_gzip() {
        let rules = r#"
# comment
BadCorp, LLC:192.0.2.1-192.0.2.10
Overlap:192.0.2.5-192.0.2.20
198.51.100.0 - 198.51.100.255 , 000 , Bogon range
064.094.089.000 - 064.094.089.255 , 000 , Zero-padded eMule range
203.0.113.0 - 203.0.113.255 , 200 , Allowed high level
10.20.30.0/24
2001:db8::/120
not a valid line
"#;
        let filter = IpFilter::from_rules_text(rules);
        assert_eq!(filter.rule_count(), 5);
        assert_eq!(filter.rejected_count(), 1);
        assert!(filter.is_blocked("192.0.2.15".parse().unwrap()));
        assert!(!filter.is_blocked("192.0.2.21".parse().unwrap()));
        assert!(filter.is_blocked("198.51.100.42".parse().unwrap()));
        assert!(filter.is_blocked("::ffff:198.51.100.42".parse().unwrap()));
        assert!(filter.is_blocked("64.94.89.12".parse().unwrap()));
        assert!(!filter.is_blocked("64.94.90.1".parse().unwrap()));
        assert!(!filter.is_blocked("203.0.113.5".parse().unwrap()));
        assert!(filter.is_blocked("10.20.30.99".parse().unwrap()));
        assert!(filter.is_blocked("2001:db8::10".parse().unwrap()));
        assert!(!filter.is_blocked("2001:db8::100".parse().unwrap()));

        let mut enc = GzEncoder::new(Vec::new(), Compression::fast());
        enc.write_all(rules.as_bytes()).unwrap();
        let gz = enc.finish().unwrap();
        let filter_gz = IpFilter::from_rules_bytes(&gz);
        assert_eq!(filter_gz.rule_count(), 5);
        assert!(filter_gz.is_blocked("192.0.2.7".parse().unwrap()));

        let v6_p2p = "IPv6Test:2001:db8::1-2001:db8::10\n";
        let f6 = IpFilter::from_rules_text(v6_p2p);
        assert!(f6.is_blocked("2001:db8::5".parse().unwrap()));
        assert!(!f6.is_blocked("2001:db8::11".parse().unwrap()));

        assert!(IpFilter::from_rules_bytes_checked(&[0x1f, 0x8b, 0x08, 0x00, 0xde, 0xad]).is_err());

        let deny = IpFilter::block_all();
        assert!(deny.is_blocked("1.1.1.1".parse().unwrap()));
        assert!(deny.is_blocked("127.0.0.1".parse().unwrap()));
        assert!(deny.is_blocked("2606:4700:4700::1111".parse().unwrap()));
        assert!(deny.is_blocked("::1".parse().unwrap()));
    }
}
