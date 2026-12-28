use crate::error::{DriftError, Result};
use std::collections::BTreeMap;

/// Hard security limits preventing DoS / stack overflow on hostile .torrent / tracker payloads.
pub const MAX_DEPTH: usize = 64;
pub const MAX_INPUT_BYTES: usize = 32 * 1024 * 1024;
pub const MAX_ITEMS: usize = 500_000;

/// Strict Bencode value representation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BValue {
    Int(i64),
    Bytes(Vec<u8>),
    List(Vec<BValue>),
    Dict(BTreeMap<Vec<u8>, BValue>),
}

impl BValue {
    pub fn as_int(&self) -> Option<i64> {
        match self {
            BValue::Int(v) => Some(*v),
            _ => None,
        }
    }

    pub fn as_bytes(&self) -> Option<&[u8]> {
        match self {
            BValue::Bytes(v) => Some(v.as_slice()),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        self.as_bytes().and_then(|b| std::str::from_utf8(b).ok())
    }

    pub fn as_list(&self) -> Option<&[BValue]> {
        match self {
            BValue::List(v) => Some(v.as_slice()),
            _ => None,
        }
    }

    pub fn as_dict(&self) -> Option<&BTreeMap<Vec<u8>, BValue>> {
        match self {
            BValue::Dict(v) => Some(v),
            _ => None,
        }
    }

    pub fn dict_get(&self, key: &[u8]) -> Option<&BValue> {
        self.as_dict().and_then(|d| d.get(key))
    }

    pub fn dict_get_str(&self, key: &[u8]) -> Option<&str> {
        self.dict_get(key).and_then(|v| v.as_str())
    }

    pub fn dict_get_int(&self, key: &[u8]) -> Option<i64> {
        self.dict_get(key).and_then(|v| v.as_int())
    }

    /// Encode this value into canonical Bencode (dictionary keys sorted lexicographically by BTreeMap).
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::new();
        self.encode_into(&mut out);
        out
    }

    pub fn encode_into(&self, out: &mut Vec<u8>) {
        match self {
            BValue::Int(v) => {
                out.push(b'i');
                out.extend_from_slice(v.to_string().as_bytes());
                out.push(b'e');
            }
            BValue::Bytes(b) => {
                out.extend_from_slice(b.len().to_string().as_bytes());
                out.push(b':');
                out.extend_from_slice(b);
            }
            BValue::List(items) => {
                out.push(b'l');
                for item in items {
                    item.encode_into(out);
                }
                out.push(b'e');
            }
            BValue::Dict(map) => {
                out.push(b'd');
                for (k, v) in map {
                    out.extend_from_slice(k.len().to_string().as_bytes());
                    out.push(b':');
                    out.extend_from_slice(k);
                    v.encode_into(out);
                }
                out.push(b'e');
            }
        }
    }
}

struct Decoder<'a> {
    data: &'a [u8],
    pos: usize,
    items: usize,
    strict_keys: bool,
}

impl<'a> Decoder<'a> {
    fn new(data: &'a [u8], strict_keys: bool) -> Self {
        Self {
            data,
            pos: 0,
            items: 0,
            strict_keys,
        }
    }

    fn peek(&self) -> Result<u8> {
        self.data
            .get(self.pos)
            .copied()
            .ok_or_else(|| DriftError::Bencode("unexpected EOF".into()))
    }

    fn bump_item(&mut self) -> Result<()> {
        self.items += 1;
        if self.items > MAX_ITEMS {
            return Err(DriftError::Bencode("item limit exceeded".into()));
        }
        Ok(())
    }

    fn decode(&mut self, depth: usize) -> Result<BValue> {
        if depth > MAX_DEPTH {
            return Err(DriftError::Bencode("nesting depth exceeded".into()));
        }
        self.bump_item()?;
        match self.peek()? {
            b'i' => self.decode_int(),
            b'l' => self.decode_list(depth + 1),
            b'd' => self.decode_dict(depth + 1),
            b'0'..=b'9' => self.decode_bytes(),
            other => Err(DriftError::Bencode(format!(
                "unexpected byte 0x{other:02x} at offset {}",
                self.pos
            ))),
        }
    }

    fn decode_int(&mut self) -> Result<BValue> {
        self.pos += 1; // skip 'i'
        let start = self.pos;
        let end = self.data[start..]
            .iter()
            .position(|&b| b == b'e')
            .map(|rel| start + rel)
            .ok_or_else(|| DriftError::Bencode("unterminated integer".into()))?;
        let raw = &self.data[start..end];
        if raw.is_empty() {
            return Err(DriftError::Bencode("empty integer".into()));
        }
        let digits_ok = raw.iter().all(u8::is_ascii_digit)
            || (raw.len() > 1 && raw[0] == b'-' && raw[1..].iter().all(u8::is_ascii_digit));
        if !digits_ok {
            return Err(DriftError::Bencode("invalid integer syntax".into()));
        }
        if raw == b"-0" || (raw.len() > 1 && raw[0] == b'0') || (raw.len() > 2 && raw[0] == b'-' && raw[1] == b'0') {
            return Err(DriftError::Bencode("non-canonical integer".into()));
        }
        let s = std::str::from_utf8(raw)
            .map_err(|_| DriftError::Bencode("non-utf8 integer".into()))?;
        let val = s
            .parse::<i64>()
            .map_err(|e| DriftError::Bencode(format!("invalid integer '{s}': {e}")))?;
        self.pos = end + 1;
        Ok(BValue::Int(val))
    }

    fn decode_bytes_vec(&mut self) -> Result<Vec<u8>> {
        let start = self.pos;
        let colon = self.data[start..]
            .iter()
            .position(|&b| b == b':')
            .map(|rel| start + rel)
            .ok_or_else(|| DriftError::Bencode("missing ':' in byte string".into()))?;
        let len_raw = &self.data[start..colon];
        if len_raw.is_empty()
            || !len_raw.iter().all(u8::is_ascii_digit)
            || (len_raw.len() > 1 && len_raw[0] == b'0')
        {
            return Err(DriftError::Bencode("invalid byte string length".into()));
        }
        let len_str = std::str::from_utf8(len_raw)
            .map_err(|_| DriftError::Bencode("non-utf8 string length".into()))?;
        let len = len_str
            .parse::<usize>()
            .map_err(|_| DriftError::Bencode("byte string length overflow".into()))?;
        let data_start = colon + 1;
        let data_end = data_start
            .checked_add(len)
            .ok_or_else(|| DriftError::Bencode("byte string end overflow".into()))?;
        if data_end > self.data.len() {
            return Err(DriftError::Bencode("byte string truncated".into()));
        }
        self.pos = data_end;
        Ok(self.data[data_start..data_end].to_vec())
    }

    fn decode_bytes(&mut self) -> Result<BValue> {
        Ok(BValue::Bytes(self.decode_bytes_vec()?))
    }

    fn decode_list(&mut self, depth: usize) -> Result<BValue> {
        self.pos += 1; // skip 'l'
        let mut items = Vec::new();
        while self.peek()? != b'e' {
            items.push(self.decode(depth)?);
        }
        self.pos += 1; // skip 'e'
        Ok(BValue::List(items))
    }

    fn decode_dict(&mut self, depth: usize) -> Result<BValue> {
        self.pos += 1; // skip 'd'
        let mut map = BTreeMap::new();
        let mut prev_key: Option<Vec<u8>> = None;
        while self.peek()? != b'e' {
            self.bump_item()?;
            if !self.peek()?.is_ascii_digit() {
                return Err(DriftError::Bencode("dictionary key must be byte string".into()));
            }
            let key = self.decode_bytes_vec()?;
            if self.strict_keys {
                if let Some(ref prev) = prev_key {
                    if key <= *prev {
                        return Err(DriftError::Bencode("dictionary keys not strictly sorted".into()));
                    }
                }
            }
            if map.contains_key(&key) {
                return Err(DriftError::Bencode("duplicate dictionary key".into()));
            }
            prev_key = Some(key.clone());
            let val = self.decode(depth)?;
            map.insert(key, val);
        }
        self.pos += 1; // skip 'e'
        Ok(BValue::Dict(map))
    }
}

/// Strictly decode an entire Bencode buffer (rejects trailing garbage and unsorted dict keys).
pub fn decode(input: &[u8]) -> Result<BValue> {
    if input.len() > MAX_INPUT_BYTES {
        return Err(DriftError::Bencode("input exceeds max size limit".into()));
    }
    let mut decoder = Decoder::new(input, true);
    let value = decoder.decode(0)?;
    if decoder.pos != input.len() {
        return Err(DriftError::Bencode(format!(
            "trailing bytes starting at offset {}",
            decoder.pos
        )));
    }
    Ok(value)
}

/// Decode a Bencode value from the front of a buffer, returning `(value, bytes_consumed)`.
/// Allows slightly relaxed dict key order for compatibility with quirky trackers/peers.
pub fn decode_prefix(input: &[u8]) -> Result<(BValue, usize)> {
    if input.len() > MAX_INPUT_BYTES {
        return Err(DriftError::Bencode("input exceeds max size limit".into()));
    }
    let mut decoder = Decoder::new(input, false);
    let value = decoder.decode(0)?;
    Ok((value, decoder.pos))
}

/// Decode a relaxed Bencode buffer (tolerates unsorted dict keys from real-world trackers/torrents).
pub fn decode_relaxed(input: &[u8]) -> Result<BValue> {
    if input.len() > MAX_INPUT_BYTES {
        return Err(DriftError::Bencode("input exceeds max size limit".into()));
    }
    let mut decoder = Decoder::new(input, false);
    let value = decoder.decode(0)?;
    if decoder.pos != input.len() {
        return Err(DriftError::Bencode(format!(
            "trailing bytes starting at offset {}",
            decoder.pos
        )));
    }
    Ok(value)
}

/// Extract the exact raw wire bytes of the top-level `"info"` dictionary value from a `.torrent`
/// file so we can compute the exact SHA-1 `info_hash` without risking re-encoding mismatches.
pub fn extract_raw_info_bytes(input: &[u8]) -> Result<&[u8]> {
    if input.len() > MAX_INPUT_BYTES {
        return Err(DriftError::Bencode("input exceeds max size limit".into()));
    }
    let mut decoder = Decoder::new(input, false);
    if decoder.peek()? != b'd' {
        return Err(DriftError::Bencode("torrent root must be a dictionary".into()));
    }
    decoder.pos += 1;
    let mut found: Option<&[u8]> = None;
    while decoder.peek()? != b'e' {
        if !decoder.peek()?.is_ascii_digit() {
            return Err(DriftError::Bencode("dictionary key must be byte string".into()));
        }
        let key = decoder.decode_bytes_vec()?;
        let val_start = decoder.pos;
        let _ = decoder.decode(1)?;
        let val_end = decoder.pos;
        if key == b"info" {
            if found.is_some() {
                return Err(DriftError::Metainfo("duplicate 'info' dictionary".into()));
            }
            found = Some(&input[val_start..val_end]);
        }
    }
    found.ok_or_else(|| DriftError::Metainfo("missing 'info' dictionary".into()))
}

/// Decode a `.torrent` root dictionary in a single pass while capturing the verbatim `"info"`
/// wire bytes (rejecting duplicate keys and trailing garbage).
pub fn decode_torrent_with_raw_info(input: &[u8]) -> Result<(BValue, Vec<u8>)> {
    if input.len() > MAX_INPUT_BYTES {
        return Err(DriftError::Bencode("input exceeds max size limit".into()));
    }
    let mut decoder = Decoder::new(input, false);
    if decoder.peek()? != b'd' {
        return Err(DriftError::Bencode("torrent root must be a dictionary".into()));
    }
    decoder.pos += 1;
    let mut map = BTreeMap::new();
    let mut raw_info: Option<Vec<u8>> = None;
    while decoder.peek()? != b'e' {
        decoder.bump_item()?;
        if !decoder.peek()?.is_ascii_digit() {
            return Err(DriftError::Bencode("dictionary key must be byte string".into()));
        }
        let key = decoder.decode_bytes_vec()?;
        if map.contains_key(&key) {
            return Err(DriftError::Bencode("duplicate dictionary key".into()));
        }
        let val_start = decoder.pos;
        let val = decoder.decode(1)?;
        let val_end = decoder.pos;
        if key == b"info" {
            if raw_info.is_some() {
                return Err(DriftError::Metainfo("duplicate 'info' dictionary".into()));
            }
            raw_info = Some(input[val_start..val_end].to_vec());
        }
        map.insert(key, val);
    }
    decoder.pos += 1; // skip 'e'
    if decoder.pos != input.len() {
        return Err(DriftError::Bencode(format!(
            "trailing bytes starting at offset {}",
            decoder.pos
        )));
    }
    let info_bytes =
        raw_info.ok_or_else(|| DriftError::Metainfo("missing 'info' dictionary".into()))?;
    Ok((BValue::Dict(map), info_bytes))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_canonical_encoding() {
        let mut dict = BTreeMap::new();
        dict.insert(b"z".to_vec(), BValue::Int(-42));
        dict.insert(b"a".to_vec(), BValue::Bytes(b"hello".to_vec()));
        dict.insert(
            b"list".to_vec(),
            BValue::List(vec![BValue::Int(0), BValue::Bytes(b"".to_vec())]),
        );
        let original = BValue::Dict(dict);
        let encoded = original.encode();
        assert_eq!(encoded, b"d1:a5:hello4:listli0e0:e1:zi-42ee");
        assert_eq!(decode(&encoded).unwrap(), original);
    }

    #[test]
    fn rejects_depth_bomb_and_leading_zeros() {
        assert!(decode(b"i01e").is_err());
        assert!(decode(b"i-0e").is_err());
        assert!(decode(b"i0e").is_ok());
        let mut bomb = vec![b'l'; MAX_DEPTH + 5];
        bomb.resize(bomb.len() + MAX_DEPTH + 5, b'e');
        assert!(decode(&bomb).is_err());
    }

    #[test]
    fn extracts_raw_info_slice_verbatim() {
        // Deliberately unsorted outer keys to verify we preserve exact inner info bytes.
        let torrent = b"d4:infod6:lengthi10e4:name4:test12:piece lengthi16384e6:pieces20:01234567890123456789e8:announce15:http://a.b/annce";
        let raw_info = extract_raw_info_bytes(torrent).unwrap();
        assert_eq!(
            raw_info,
            b"d6:lengthi10e4:name4:test12:piece lengthi16384e6:pieces20:01234567890123456789e"
        );
        assert!(decode(b"i+5e").is_err());
        assert!(decode(b"d+1:ai1ee").is_err());
        let dup = b"d4:infod6:lengthi1ee4:infod6:lengthi2eee";
        assert!(extract_raw_info_bytes(dup).is_err());
        assert!(decode_relaxed(b"d1:ai1e1:ai2ee").is_err());
        assert!(decode_torrent_with_raw_info(b"d1:ai1e1:ai2e4:infod1:xi1eee").is_err());
    }
}
