use crate::bencode::{self, BValue};
use crate::error::{DriftError, Result};
use data_encoding::BASE32_NOPAD;
use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};
use std::collections::BTreeMap;
use std::fs::File;
use std::io::Read;
use std::net::SocketAddr;
use std::path::{Component, Path, PathBuf};
use url::Url;

pub type InfoHash = [u8; 20];

/// Per-file download priority.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub enum FilePriority {
    Skip = 0,
    Low = 1,
    Normal = 2,
    High = 3,
}

impl Default for FilePriority {
    fn default() -> Self {
        FilePriority::Normal
    }
}

/// Sanitized single file inside a torrent.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileEntry {
    pub index: usize,
    /// Relative UTF-8 path using `/` separators, guaranteed free of `..`, leading `/`, or drive prefixes.
    pub relative_path: String,
    pub path: PathBuf,
    pub length: u64,
    /// Byte offset inside the concatenated torrent payload.
    pub offset: u64,
}

/// Parsed BitTorrent v1 metainfo.
#[derive(Debug, Clone)]
pub struct TorrentMeta {
    pub info_hash: InfoHash,
    pub raw_info: Vec<u8>,
    pub name: String,
    pub piece_length: u64,
    pub pieces: Vec<[u8; 20]>,
    pub files: Vec<FileEntry>,
    pub total_length: u64,
    /// Tracker tiers (BEP 12 announce-list, or single announce URL).
    pub trackers: Vec<Vec<String>>,
    /// BEP 19 web seeds (`url-list`).
    pub web_seeds: Vec<String>,
    /// BEP 27 private flag — when true, DHT, PEX, and LSD MUST be disabled.
    pub is_private: bool,
    pub comment: Option<String>,
    pub created_by: Option<String>,
    pub creation_date: Option<i64>,
    pub is_multi_file: bool,
}

/// Sanitize a single torrent path segment to defeat CWE-22 path traversal attacks.
pub fn sanitize_segment(raw: &str) -> Result<String> {
    if raw.is_empty() {
        return Err(DriftError::PathTraversal("empty path segment".into()));
    }
    if raw == "." || raw == ".." {
        return Err(DriftError::PathTraversal(format!(
            "forbidden relative segment '{raw}'"
        )));
    }
    if raw.contains('\0') || raw.chars().any(|c| c.is_control()) {
        return Err(DriftError::PathTraversal(
            "control or NUL character in path segment".into(),
        ));
    }
    if raw.contains('/') || raw.contains('\\') {
        return Err(DriftError::PathTraversal(format!(
            "separator inside path segment '{raw}'"
        )));
    }
    // Reject Windows drive-letter prefixes like "C:" or UNC prefixes.
    let bytes = raw.as_bytes();
    if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        return Err(DriftError::PathTraversal(format!(
            "drive prefix in segment '{raw}'"
        )));
    }
    Ok(raw.to_string())
}

/// Sanitize a full sequence of path components into a safe relative `PathBuf`.
pub fn sanitize_relative_path(components: &[&str]) -> Result<PathBuf> {
    if components.is_empty() {
        return Err(DriftError::PathTraversal("empty path".into()));
    }
    let mut out = PathBuf::new();
    for seg in components {
        let clean = sanitize_segment(seg)?;
        let candidate = Path::new(&clean);
        for c in candidate.components() {
            match c {
                Component::Normal(part) => out.push(part),
                _ => {
                    return Err(DriftError::PathTraversal(format!(
                        "non-normal path component in '{clean}'"
                    )))
                }
            }
        }
    }
    if out.as_os_str().is_empty() {
        return Err(DriftError::PathTraversal("sanitized path is empty".into()));
    }
    Ok(out)
}

impl TorrentMeta {
    /// Parse a full `.torrent` file (Bencode root dictionary containing `info`).
    pub fn from_bencode(bytes: &[u8]) -> Result<Self> {
        let raw_info = bencode::extract_raw_info_bytes(bytes)?.to_vec();
        let root = bencode::decode_relaxed(bytes)?;
        let info = root
            .dict_get(b"info")
            .ok_or_else(|| DriftError::Metainfo("missing 'info' dictionary".into()))?;

        let mut trackers: Vec<Vec<String>> = Vec::new();
        if let Some(announce_list) = root.dict_get(b"announce-list").and_then(|v| v.as_list()) {
            for tier in announce_list {
                if let Some(list) = tier.as_list() {
                    let urls: Vec<String> = list
                        .iter()
                        .filter_map(|u| u.as_str().map(|s| s.trim().to_string()))
                        .filter(|s| !s.is_empty())
                        .collect();
                    if !urls.is_empty() {
                        trackers.push(urls);
                    }
                }
            }
        }
        if trackers.is_empty() {
            if let Some(announce) = root.dict_get_str(b"announce") {
                let trimmed = announce.trim();
                if !trimmed.is_empty() {
                    trackers.push(vec![trimmed.to_string()]);
                }
            }
        }

        let mut web_seeds = Vec::new();
        match root.dict_get(b"url-list") {
            Some(BValue::Bytes(b)) => {
                if let Ok(s) = std::str::from_utf8(b) {
                    if !s.trim().is_empty() {
                        web_seeds.push(s.trim().to_string());
                    }
                }
            }
            Some(BValue::List(items)) => {
                for item in items {
                    if let Some(s) = item.as_str() {
                        if !s.trim().is_empty() {
                            web_seeds.push(s.trim().to_string());
                        }
                    }
                }
            }
            _ => {}
        }

        let comment = root.dict_get_str(b"comment").map(|s| s.to_string());
        let created_by = root.dict_get_str(b"created by").map(|s| s.to_string());
        let creation_date = root.dict_get_int(b"creation date");

        Self::from_info_value(
            info,
            raw_info,
            trackers,
            web_seeds,
            comment,
            created_by,
            creation_date,
        )
    }

    /// Parse raw BEP 9 `ut_metadata` bytes (just the `info` dictionary).
    pub fn from_raw_info(
        raw_info: Vec<u8>,
        expected_hash: Option<InfoHash>,
        trackers: Vec<Vec<String>>,
        web_seeds: Vec<String>,
    ) -> Result<Self> {
        let computed = sha1_bytes(&raw_info);
        if let Some(expected) = expected_hash {
            if computed != expected {
                return Err(DriftError::Metainfo(
                    "metadata SHA-1 does not match magnet info_hash".into(),
                ));
            }
        }
        let info = bencode::decode_relaxed(&raw_info)?;
        Self::from_info_value(&info, raw_info, trackers, web_seeds, None, None, None)
    }

    fn from_info_value(
        info: &BValue,
        raw_info: Vec<u8>,
        trackers: Vec<Vec<String>>,
        web_seeds: Vec<String>,
        comment: Option<String>,
        created_by: Option<String>,
        creation_date: Option<i64>,
    ) -> Result<Self> {
        let info_hash = sha1_bytes(&raw_info);

        let raw_name = info
            .dict_get_str(b"name.utf-8")
            .or_else(|| info.dict_get_str(b"name"))
            .ok_or_else(|| DriftError::Metainfo("missing info.name".into()))?;
        let name = sanitize_segment(raw_name)?;

        let piece_length_i64 = info
            .dict_get_int(b"piece length")
            .ok_or_else(|| DriftError::Metainfo("missing info.'piece length'".into()))?;
        if piece_length_i64 <= 0 || piece_length_i64 > 64 * 1024 * 1024 {
            return Err(DriftError::Metainfo(format!(
                "invalid piece length {piece_length_i64}"
            )));
        }
        let piece_length = piece_length_i64 as u64;

        let pieces_raw = info
            .dict_get(b"pieces")
            .and_then(|v| v.as_bytes())
            .ok_or_else(|| DriftError::Metainfo("missing info.pieces".into()))?;
        if pieces_raw.is_empty() || pieces_raw.len() % 20 != 0 {
            return Err(DriftError::Metainfo(
                "info.pieces must be a non-empty multiple of 20 bytes".into(),
            ));
        }
        let pieces: Vec<[u8; 20]> = pieces_raw
            .chunks_exact(20)
            .map(|c| {
                let mut h = [0u8; 20];
                h.copy_from_slice(c);
                h
            })
            .collect();

        let is_private = info.dict_get_int(b"private").unwrap_or(0) == 1;

        let mut files = Vec::new();
        let mut total_length: u64 = 0;
        let is_multi_file: bool;

        if let Some(length_i64) = info.dict_get_int(b"length") {
            if length_i64 < 0 {
                return Err(DriftError::Metainfo("negative file length".into()));
            }
            let length = length_i64 as u64;
            is_multi_file = false;
            files.push(FileEntry {
                index: 0,
                relative_path: name.clone(),
                path: PathBuf::from(&name),
                length,
                offset: 0,
            });
            total_length = length;
        } else if let Some(file_list) = info.dict_get(b"files").and_then(|v| v.as_list()) {
            if file_list.is_empty() {
                return Err(DriftError::Metainfo("empty multi-file list".into()));
            }
            is_multi_file = true;
            for (idx, f) in file_list.iter().enumerate() {
                let length_i64 = f
                    .dict_get_int(b"length")
                    .ok_or_else(|| DriftError::Metainfo("file entry missing length".into()))?;
                if length_i64 < 0 {
                    return Err(DriftError::Metainfo("negative file length".into()));
                }
                let length = length_i64 as u64;
                let path_list = f
                    .dict_get(b"path.utf-8")
                    .or_else(|| f.dict_get(b"path"))
                    .and_then(|v| v.as_list())
                    .ok_or_else(|| DriftError::Metainfo("file entry missing path".into()))?;
                let mut parts: Vec<&str> = Vec::with_capacity(path_list.len() + 1);
                parts.push(&name);
                for p in path_list {
                    let s = p
                        .as_str()
                        .ok_or_else(|| DriftError::Metainfo("non-utf8 path component".into()))?;
                    parts.push(s);
                }
                let rel_path = sanitize_relative_path(&parts)?;
                let relative_str = rel_path
                    .components()
                    .map(|c| c.as_os_str().to_string_lossy().to_string())
                    .collect::<Vec<_>>()
                    .join("/");
                files.push(FileEntry {
                    index: idx,
                    relative_path: relative_str,
                    path: rel_path,
                    length,
                    offset: total_length,
                });
                total_length = total_length
                    .checked_add(length)
                    .ok_or_else(|| DriftError::Metainfo("total torrent length overflow".into()))?;
            }
        } else {
            return Err(DriftError::Metainfo(
                "info must contain either 'length' or 'files'".into(),
            ));
        }

        // Verify piece count matches total payload length.
        let expected_pieces = if total_length == 0 {
            0
        } else {
            (total_length + piece_length - 1) / piece_length
        };
        if pieces.len() as u64 != expected_pieces {
            return Err(DriftError::Metainfo(format!(
                "piece count mismatch: got {}, expected {expected_pieces}",
                pieces.len()
            )));
        }

        Ok(Self {
            info_hash,
            raw_info,
            name,
            piece_length,
            pieces,
            files,
            total_length,
            trackers,
            web_seeds,
            is_private,
            comment,
            created_by,
            creation_date,
            is_multi_file,
        })
    }

    pub fn info_hash_hex(&self) -> String {
        hex::encode(self.info_hash)
    }

    pub fn piece_count(&self) -> usize {
        self.pieces.len()
    }

    pub fn piece_size(&self, index: usize) -> u64 {
        if index + 1 < self.pieces.len() {
            self.piece_length
        } else {
            let rem = self.total_length % self.piece_length;
            if rem == 0 && self.total_length > 0 {
                self.piece_length
            } else {
                rem
            }
        }
    }

    /// Return the inclusive range of piece indices overlapping a file.
    pub fn file_piece_range(&self, file_index: usize) -> Option<(usize, usize)> {
        let f = self.files.get(file_index)?;
        if f.length == 0 || self.pieces.is_empty() {
            return None;
        }
        let start = (f.offset / self.piece_length) as usize;
        let end = ((f.offset + f.length - 1) / self.piece_length) as usize;
        Some((start, end.min(self.pieces.len() - 1)))
    }

    /// Reconstruct a full canonical `.torrent` file buffer.
    pub fn to_bencode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.raw_info.len() + 256);
        out.push(b'd');
        let mut entries: BTreeMap<Vec<u8>, Vec<u8>> = BTreeMap::new();
        if let Some(first) = self.trackers.first().and_then(|t| t.first()) {
            entries.insert(b"announce".to_vec(), BValue::Bytes(first.as_bytes().to_vec()).encode());
        }
        if !self.trackers.is_empty() {
            let tiers = self
                .trackers
                .iter()
                .map(|tier| {
                    BValue::List(
                        tier.iter()
                            .map(|u| BValue::Bytes(u.as_bytes().to_vec()))
                            .collect(),
                    )
                })
                .collect();
            entries.insert(b"announce-list".to_vec(), BValue::List(tiers).encode());
        }
        if let Some(ref comment) = self.comment {
            entries.insert(b"comment".to_vec(), BValue::Bytes(comment.as_bytes().to_vec()).encode());
        }
        if let Some(ref created_by) = self.created_by {
            entries.insert(
                b"created by".to_vec(),
                BValue::Bytes(created_by.as_bytes().to_vec()).encode(),
            );
        }
        if let Some(date) = self.creation_date {
            entries.insert(b"creation date".to_vec(), BValue::Int(date).encode());
        }
        entries.insert(b"info".to_vec(), self.raw_info.clone());
        if !self.web_seeds.is_empty() {
            let list = self
                .web_seeds
                .iter()
                .map(|u| BValue::Bytes(u.as_bytes().to_vec()))
                .collect();
            entries.insert(b"url-list".to_vec(), BValue::List(list).encode());
        }
        for (k, v) in entries {
            out.extend_from_slice(k.len().to_string().as_bytes());
            out.push(b':');
            out.extend_from_slice(&k);
            out.extend_from_slice(&v);
        }
        out.push(b'e');
        out
    }

    pub fn to_magnet_uri(&self) -> String {
        let mut s = format!("magnet:?xt=urn:btih:{}", self.info_hash_hex());
        s.push_str("&dn=");
        s.push_str(&percent_encode(&self.name));
        for tier in &self.trackers {
            for tr in tier {
                s.push_str("&tr=");
                s.push_str(&percent_encode(tr));
            }
        }
        s
    }

    pub fn flat_trackers(&self) -> Vec<String> {
        let mut seen = Vec::new();
        for tier in &self.trackers {
            for url in tier {
                if !seen.contains(url) {
                    seen.push(url.clone());
                }
            }
        }
        seen
    }
}

/// Parsed magnet link (BEP 9).
#[derive(Debug, Clone)]
pub struct MagnetLink {
    pub info_hash: InfoHash,
    pub display_name: Option<String>,
    pub trackers: Vec<String>,
    pub peers: Vec<SocketAddr>,
    pub web_seeds: Vec<String>,
    pub exact_length: Option<u64>,
}

impl MagnetLink {
    pub fn parse(uri: &str) -> Result<Self> {
        let trimmed = uri.trim();
        let url = Url::parse(trimmed)
            .map_err(|e| DriftError::InvalidArgument(format!("invalid magnet URI: {e}")))?;
        if url.scheme() != "magnet" {
            return Err(DriftError::InvalidArgument(
                "URI scheme must be 'magnet'".into(),
            ));
        }

        let mut info_hash: Option<InfoHash> = None;
        let mut display_name = None;
        let mut trackers = Vec::new();
        let mut peers = Vec::new();
        let mut web_seeds = Vec::new();
        let mut exact_length = None;

        for (k, v) in url.query_pairs() {
            match k.as_ref() {
                "xt" => {
                    if let Some(hash_str) = v.strip_prefix("urn:btih:") {
                        info_hash = Some(parse_info_hash(hash_str)?);
                    }
                }
                "dn" => {
                    if !v.is_empty() {
                        display_name = Some(v.into_owned());
                    }
                }
                "tr" => {
                    let s = v.trim();
                    if !s.is_empty() && !trackers.contains(&s.to_string()) {
                        trackers.push(s.to_string());
                    }
                }
                "x.pe" => {
                    if let Ok(addr) = v.parse::<SocketAddr>() {
                        peers.push(addr);
                    }
                }
                "ws" => {
                    if !v.is_empty() {
                        web_seeds.push(v.into_owned());
                    }
                }
                "xl" => {
                    exact_length = v.parse::<u64>().ok();
                }
                _ => {}
            }
        }

        let info_hash = info_hash
            .ok_or_else(|| DriftError::InvalidArgument("magnet URI missing urn:btih".into()))?;
        Ok(Self {
            info_hash,
            display_name,
            trackers,
            peers,
            web_seeds,
            exact_length,
        })
    }

    pub fn info_hash_hex(&self) -> String {
        hex::encode(self.info_hash)
    }
}

pub fn parse_info_hash(raw: &str) -> Result<InfoHash> {
    let s = raw.trim();
    if s.len() == 40 {
        let bytes = hex::decode(s)
            .map_err(|_| DriftError::InvalidArgument("invalid hex info_hash".into()))?;
        let mut out = [0u8; 20];
        out.copy_from_slice(&bytes);
        return Ok(out);
    }
    if s.len() == 32 {
        let upper = s.to_ascii_uppercase();
        let bytes = BASE32_NOPAD
            .decode(upper.as_bytes())
            .map_err(|_| DriftError::InvalidArgument("invalid base32 info_hash".into()))?;
        if bytes.len() == 20 {
            let mut out = [0u8; 20];
            out.copy_from_slice(&bytes);
            return Ok(out);
        }
    }
    Err(DriftError::InvalidArgument(format!(
        "info_hash must be 40 hex chars or 32 base32 chars, got len {}",
        s.len()
    )))
}

#[derive(Debug, Clone)]
pub struct CreateTorrentOptions {
    /// 0 means automatic piece size selection based on total size.
    pub piece_length: u64,
    pub trackers: Vec<String>,
    pub comment: Option<String>,
    pub is_private: bool,
    pub name_override: Option<String>,
}

/// Choose a sensible power-of-two piece length between 16 KiB and 16 MiB.
pub fn choose_piece_length(total_bytes: u64) -> u64 {
    let target = if total_bytes <= 16 * 1024 * 1024 {
        16 * 1024
    } else if total_bytes <= 64 * 1024 * 1024 {
        64 * 1024
    } else if total_bytes <= 256 * 1024 * 1024 {
        256 * 1024
    } else if total_bytes <= 1024 * 1024 * 1024 {
        512 * 1024
    } else if total_bytes <= 4 * 1024 * 1024 * 1024 {
        1024 * 1024
    } else if total_bytes <= 16 * 1024 * 1024 * 1024 {
        2 * 1024 * 1024
    } else {
        4 * 1024 * 1024
    };
    target.clamp(16 * 1024, 16 * 1024 * 1024)
}

/// Create a v1 `.torrent` file from a local file or directory, rejecting symlinks for safety.
pub fn create_torrent<F>(
    source_path: &Path,
    options: CreateTorrentOptions,
    mut on_progress: F,
) -> Result<(Vec<u8>, TorrentMeta, String)>
where
    F: FnMut(f32),
{
    let meta = std::fs::symlink_metadata(source_path)?;
    if meta.file_type().is_symlink() {
        return Err(DriftError::PathTraversal(
            "symlinks are not allowed when creating torrents".into(),
        ));
    }

    let raw_name = options
        .name_override
        .as_deref()
        .or_else(|| source_path.file_name().and_then(|n| n.to_str()))
        .ok_or_else(|| DriftError::InvalidArgument("source path has no valid UTF-8 name".into()))?;
    let name = sanitize_segment(raw_name)?;

    let mut entries: Vec<(PathBuf, Vec<String>, u64)> = Vec::new();
    let is_multi_file = meta.is_dir();

    if meta.is_file() {
        entries.push((source_path.to_path_buf(), vec![], meta.len()));
    } else if meta.is_dir() {
        collect_dir_files(source_path, &mut Vec::new(), &mut entries)?;
        if entries.is_empty() {
            return Err(DriftError::InvalidArgument(
                "directory contains no regular files".into(),
            ));
        }
        entries.sort_by(|a, b| a.1.cmp(&b.1));
    } else {
        return Err(DriftError::InvalidArgument(
            "source path must be a regular file or directory".into(),
        ));
    }

    let total_bytes: u64 = entries.iter().map(|e| e.2).sum();
    if total_bytes == 0 {
        return Err(DriftError::InvalidArgument(
            "cannot create torrent from 0-byte payload".into(),
        ));
    }

    let piece_length = if options.piece_length > 0 {
        if !options.piece_length.is_power_of_two()
            || options.piece_length < 16 * 1024
            || options.piece_length > 16 * 1024 * 1024
        {
            return Err(DriftError::InvalidArgument(
                "piece_length must be a power of two between 16 KiB and 16 MiB".into(),
            ));
        }
        options.piece_length
    } else {
        choose_piece_length(total_bytes)
    };

    // Stream SHA-1 hashing across all files seamlessly.
    let mut pieces_concat = Vec::new();
    let mut hasher = Sha1::new();
    let mut piece_filled: u64 = 0;
    let mut bytes_hashed: u64 = 0;
    let mut buf = vec![0u8; 64 * 1024];

    for (full_path, _, _) in &entries {
        let mut f = File::open(full_path)?;
        loop {
            let max_to_read = (piece_length - piece_filled).min(buf.len() as u64) as usize;
            let n = f.read(&mut buf[..max_to_read])?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            piece_filled += n as u64;
            bytes_hashed += n as u64;
            if piece_filled == piece_length {
                let digest = hasher.finalize_reset();
                pieces_concat.extend_from_slice(&digest);
                piece_filled = 0;
                on_progress((bytes_hashed as f32 / total_bytes as f32).clamp(0.0, 1.0));
            }
        }
    }
    if piece_filled > 0 {
        let digest = hasher.finalize();
        pieces_concat.extend_from_slice(&digest);
    }
    on_progress(1.0);

    let mut info = BTreeMap::new();
    info.insert(b"name".to_vec(), BValue::Bytes(name.as_bytes().to_vec()));
    info.insert(b"piece length".to_vec(), BValue::Int(piece_length as i64));
    info.insert(b"pieces".to_vec(), BValue::Bytes(pieces_concat));
    if options.is_private {
        info.insert(b"private".to_vec(), BValue::Int(1));
    }
    if is_multi_file {
        let file_vals = entries
            .iter()
            .map(|(_, rel_parts, len)| {
                let mut fdict = BTreeMap::new();
                fdict.insert(b"length".to_vec(), BValue::Int(*len as i64));
                fdict.insert(
                    b"path".to_vec(),
                    BValue::List(
                        rel_parts
                            .iter()
                            .map(|p| BValue::Bytes(p.as_bytes().to_vec()))
                            .collect(),
                    ),
                );
                BValue::Dict(fdict)
            })
            .collect();
        info.insert(b"files".to_vec(), BValue::List(file_vals));
    } else {
        info.insert(b"length".to_vec(), BValue::Int(total_bytes as i64));
    }

    let mut root = BTreeMap::new();
    let cleaned_trackers: Vec<String> = options
        .trackers
        .into_iter()
        .map(|t| t.trim().to_string())
        .filter(|t| !t.is_empty())
        .collect();
    if let Some(first) = cleaned_trackers.first() {
        root.insert(b"announce".to_vec(), BValue::Bytes(first.as_bytes().to_vec()));
        let tiers = cleaned_trackers
            .iter()
            .map(|t| BValue::List(vec![BValue::Bytes(t.as_bytes().to_vec())]))
            .collect();
        root.insert(b"announce-list".to_vec(), BValue::List(tiers));
    }
    if let Some(ref c) = options.comment {
        if !c.trim().is_empty() {
            root.insert(
                b"comment".to_vec(),
                BValue::Bytes(c.trim().as_bytes().to_vec()),
            );
        }
    }
    root.insert(b"created by".to_vec(), BValue::Bytes(b"Drift/0.1.0".to_vec()));
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64;
    root.insert(b"creation date".to_vec(), BValue::Int(now));
    root.insert(b"info".to_vec(), BValue::Dict(info));

    let torrent_bytes = BValue::Dict(root).encode();
    let parsed = TorrentMeta::from_bencode(&torrent_bytes)?;
    let magnet = parsed.to_magnet_uri();
    Ok((torrent_bytes, parsed, magnet))
}

fn collect_dir_files(
    dir: &Path,
    prefix: &mut Vec<String>,
    out: &mut Vec<(PathBuf, Vec<String>, u64)>,
) -> Result<()> {
    for entry in std::fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        let meta = std::fs::symlink_metadata(&path)?;
        if meta.file_type().is_symlink() {
            return Err(DriftError::PathTraversal(format!(
                "refusing symlink '{}'",
                path.display()
            )));
        }
        let fname = entry
            .file_name()
            .into_string()
            .map_err(|_| DriftError::InvalidArgument("non-UTF8 filename".into()))?;
        let clean = sanitize_segment(&fname)?;
        if meta.is_dir() {
            prefix.push(clean);
            collect_dir_files(&path, prefix, out)?;
            prefix.pop();
        } else if meta.is_file() {
            let mut rel = prefix.clone();
            rel.push(clean);
            out.push((path, rel, meta.len()));
        }
    }
    Ok(())
}

pub fn sha1_bytes(data: &[u8]) -> [u8; 20] {
    let mut h = Sha1::new();
    h.update(data);
    let d = h.finalize();
    let mut out = [0u8; 20];
    out.copy_from_slice(&d);
    out
}

pub fn percent_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push('%');
                const HEX: &[u8; 16] = b"0123456789ABCDEF";
                out.push(HEX[(b >> 4) as usize] as char);
                out.push(HEX[(b & 0x0f) as usize] as char);
            }
        }
    }
    out
}

pub fn percent_encode_raw(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 3);
    for &b in bytes {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push('%');
                const HEX: &[u8; 16] = b"0123456789ABCDEF";
                out.push(HEX[(b >> 4) as usize] as char);
                out.push(HEX[(b & 0x0f) as usize] as char);
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitizes_path_traversal_vectors() {
        assert!(sanitize_relative_path(&["dir", "..", "evil"]).is_err());
        assert!(sanitize_relative_path(&["/etc", "passwd"]).is_err());
        assert!(sanitize_relative_path(&["C:", "windows"]).is_err());
        assert!(sanitize_relative_path(&["foo\\bar"]).is_err());
        assert!(sanitize_relative_path(&["a\0b"]).is_err());
        assert!(sanitize_relative_path(&["."]).is_err());
        assert_eq!(
            sanitize_relative_path(&["Ubuntu", "24.04", "ubuntu.iso"]).unwrap(),
            PathBuf::from("Ubuntu/24.04/ubuntu.iso")
        );
    }

    #[test]
    fn parses_hex_and_base32_magnets() {
        let hex_hash = "0123456789abcdef0123456789abcdef01234567";
        let m = MagnetLink::parse(&format!(
            "magnet:?xt=urn:btih:{hex_hash}&dn=Ubuntu&tr=udp%3A%2F%2Ftracker.example%3A6969&x.pe=127.0.0.1:6881"
        ))
        .unwrap();
        assert_eq!(m.info_hash_hex(), hex_hash);
        assert_eq!(m.display_name.as_deref(), Some("Ubuntu"));
        assert_eq!(m.trackers, vec!["udp://tracker.example:6969"]);
        assert_eq!(m.peers.len(), 1);

        let b32 = BASE32_NOPAD.encode(&m.info_hash);
        let m2 = MagnetLink::parse(&format!("magnet:?xt=urn:btih:{b32}")).unwrap();
        assert_eq!(m2.info_hash, m.info_hash);
    }

    #[test]
    fn creates_and_roundtrips_multifile_torrent() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("bundle");
        std::fs::create_dir_all(dir.join("sub")).unwrap();
        std::fs::write(dir.join("a.bin"), vec![0xAA; 20_000]).unwrap();
        std::fs::write(dir.join("sub/b.bin"), vec![0xBB; 30_000]).unwrap();

        let (bytes, meta, magnet) = create_torrent(
            &dir,
            CreateTorrentOptions {
                piece_length: 16_384,
                trackers: vec!["udp://127.0.0.1:8000".into()],
                comment: Some("Drift test".into()),
                is_private: true,
                name_override: None,
            },
            |_| {},
        )
        .unwrap();
        assert!(meta.is_private);
        assert!(meta.is_multi_file);
        assert_eq!(meta.files.len(), 2);
        assert_eq!(meta.total_length, 50_000);
        assert!(magnet.starts_with("magnet:?xt=urn:btih:"));

        let reparsed = TorrentMeta::from_bencode(&bytes).unwrap();
        assert_eq!(reparsed.info_hash, meta.info_hash);
        assert_eq!(reparsed.pieces, meta.pieces);
    }
}
