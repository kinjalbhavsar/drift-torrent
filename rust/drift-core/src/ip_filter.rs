use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

/// Fast O(log N) IP range blocklist supporting PeerGuardian `.p2p` and eMule `.dat` formats.
#[derive(Debug, Clone, Default)]
pub struct IpFilter {
    v4_ranges: Vec<(u32, u32)>,
    v6_ranges: Vec<(u128, u128)>,
}

impl IpFilter {
    pub fn empty() -> Self {
        Self::default()
    }

    pub fn from_rules_text(text: &str) -> Self {
        let mut v4 = Vec::new();
        let mut v6 = Vec::new();

        for raw_line in text.lines() {
            let line = raw_line.trim();
            if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
                continue;
            }
            // PeerGuardian .p2p: "Description:start-end" (take substring after last ':')
            // eMule .dat: "start - end , level , description"
            let range_part = if let Some((left, _rest)) = line.split_once(',') {
                left.trim()
            } else if let Some((_, right)) = line.rsplit_once(':') {
                // Watch out for IPv6 addresses containing ':' — if splitting produces only hex/port, check '-'
                if right.contains('-') {
                    right.trim()
                } else {
                    line
                }
            } else {
                line
            };

            let Some((start_s, end_s)) = range_part.split_once('-') else {
                continue;
            };
            let start_s = start_s.trim();
            let end_s = end_s.trim();

            if let (Ok(a), Ok(b)) = (start_s.parse::<Ipv4Addr>(), end_s.parse::<Ipv4Addr>()) {
                let lo = u32::from(a).min(u32::from(b));
                let hi = u32::from(a).max(u32::from(b));
                v4.push((lo, hi));
            } else if let (Ok(a), Ok(b)) = (start_s.parse::<Ipv6Addr>(), end_s.parse::<Ipv6Addr>()) {
                let lo = u128::from(a).min(u128::from(b));
                let hi = u128::from(a).max(u128::from(b));
                v6.push((lo, hi));
            }
        }

        Self {
            v4_ranges: merge_u32(v4),
            v6_ranges: merge_u128(v6),
        }
    }

    pub fn is_blocked(&self, ip: IpAddr) -> bool {
        match ip {
            IpAddr::V4(v4) => {
                let val = u32::from(v4);
                contains_u32(&self.v4_ranges, val)
            }
            IpAddr::V6(v6) => {
                if let Some(mapped) = v6.to_ipv4_mapped() {
                    if contains_u32(&self.v4_ranges, u32::from(mapped)) {
                        return true;
                    }
                }
                let val = u128::from(v6);
                contains_u128(&self.v6_ranges, val)
            }
        }
    }

    pub fn rule_count(&self) -> usize {
        self.v4_ranges.len() + self.v6_ranges.len()
    }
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

    #[test]
    fn parses_and_merges_p2p_and_emule() {
        let rules = r#"
# comment
BadPeers:192.0.2.1-192.0.2.10
Overlap:192.0.2.5-192.0.2.20
198.51.100.0 - 198.51.100.255 , 000 , Bogon range
2001:db8::1-2001:db8::ff
"#;
        let filter = IpFilter::from_rules_text(rules);
        assert_eq!(filter.rule_count(), 3);
        assert!(filter.is_blocked("192.0.2.15".parse().unwrap()));
        assert!(!filter.is_blocked("192.0.2.21".parse().unwrap()));
        assert!(filter.is_blocked("198.51.100.42".parse().unwrap()));
        assert!(filter.is_blocked("::ffff:198.51.100.42".parse().unwrap()));
        assert!(filter.is_blocked("2001:db8::10".parse().unwrap()));
        assert!(!filter.is_blocked("2001:db8::100".parse().unwrap()));
    }
}
