use crate::bencode::{self, BValue};
use crate::error::{DriftError, Result};
use data_encoding::BASE32_NOPAD;
use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};
use sha2::Sha256;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{File, OpenOptions};
use std::io::Read;
use std::net::SocketAddr;
use std::path::{Component, Path, PathBuf};
use url::Url;

pub type InfoHash = [u8; 20];
pub type InfoHashV2 = [u8; 32];

pub const V2_BLOCK_SIZE: usize = 16 * 1024;
pub const MAX_TORRENT_PIECES: usize = 2_000_000;
pub const MAX_TORRENT_TOTAL_BYTES: u64 = 100 * 1024 * 1024 * 1024 * 1024;

/// BitTorrent metainfo version (BEP 3 / BEP 52).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub enum TorrentVersion {
    #[default]
    V1,
    V2,
    Hybrid,
}

/// Per-file download priority.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize, Default)]
pub enum FilePriority {
    Skip = 0,
    Low = 1,
    #[default]
    Normal = 2,
    High = 3,
}

/// Sanitized single file inside a torrent.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileEntry {
    pub index: usize,
    /// Relative UTF-8 path using `/` separators, guaranteed free of `..`, leading `/`, or drive prefixes.
    pub relative_path: String,
    pub path: PathBuf,
    pub length: u64,
    /// Byte offset inside the concatenated torrent payload (v1) or aligned virtual offset (v2).
    pub offset: u64,
    /// BEP 47 padding file (`attr` contains `'p'` or `.pad` path segment).
    #[serde(default)]
    pub is_padding: bool,
    /// BEP 52 SHA-256 Merkle root of this file (non-empty files in v2/Hybrid torrents).
    #[serde(default)]
    pub pieces_root: Option<[u8; 32]>,
    /// Unsanitized UTF-8 path segments from torrent metainfo (for BEP 19 WebSeed URLs).
    #[serde(default)]
    pub raw_path: Vec<String>,
}

/// Parsed BitTorrent v1, v2, or Hybrid metainfo (BEP 3 / BEP 52).
#[derive(Debug, Clone)]
pub struct TorrentMeta {
    pub version: TorrentVersion,
    /// Primary 20-byte session key (SHA-1 of info for v1/Hybrid; truncated SHA-256 for pure v2).
    pub info_hash: InfoHash,
    /// Full 32-byte BEP 52 SHA-256 info hash when v2 or Hybrid.
    pub info_hash_v2: Option<InfoHashV2>,
    pub raw_info: Vec<u8>,
    pub name: String,
    pub piece_length: u64,
    /// v1 SHA-1 piece hashes (empty for pure v2 torrents), shared via Arc to avoid 3x cloning.
    pub pieces: std::sync::Arc<Vec<[u8; 20]>>,
    /// v2 SHA-256 piece hashes derived from `piece layers` / `pieces root`, shared via Arc.
    pub piece_hashes_v2: std::sync::Arc<Vec<[u8; 32]>>,
    /// Raw BEP 52 `piece layers` map (`pieces root` -> list of piece hashes).
    pub piece_layers: BTreeMap<[u8; 32], Vec<[u8; 32]>>,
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

/// Sanitize a single torrent path segment to defeat CWE-22 path traversal and exFAT invalid chars.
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
    // Replace exFAT/Android-illegal characters and trim trailing spaces/dots.
    let mut cleaned: String = raw
        .chars()
        .map(|c| match c {
            '*' | '?' | '"' | '<' | '>' | '|' | ':' => '_',
            other => other,
        })
        .collect();
    while cleaned.ends_with(' ') || cleaned.ends_with('.') {
        cleaned.pop();
    }
    if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
        return Err(DriftError::PathTraversal(format!(
            "segment '{raw}' reduced to invalid name"
        )));
    }
    Ok(cleaned)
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

fn open_readonly_nofollow(path: &Path) -> Result<File> {
    let mut opts = OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW);
    }
    match opts.open(path) {
        Ok(f) => Ok(f),
        Err(e) if e.raw_os_error() == Some(libc::ELOOP) => Err(DriftError::PathTraversal(
            format!("refusing symlink '{}'", path.display()),
        )),
        Err(e) => Err(e.into()),
    }
}

/// Deduplicate case-colliding relative paths on Android/exFAT case-insensitive filesystems.
fn dedup_case_path(
    rel_path: &mut PathBuf,
    seen_lower: &mut HashSet<String>,
    counters: &mut HashMap<String, usize>,
) -> String {
    let base_str = rel_path
        .components()
        .map(|c| c.as_os_str().to_string_lossy().to_string())
        .collect::<Vec<_>>()
        .join("/");
    let base_key = base_str.to_ascii_lowercase();
    if seen_lower.insert(base_key.clone()) {
        counters.entry(base_key).or_insert(2);
        return base_str;
    }
    let parent = rel_path.parent().map(|p| p.to_path_buf());
    let file_name = rel_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("file")
        .to_string();
    let (stem, ext) = match file_name.rfind('.') {
        Some(pos) if pos > 0 => (&file_name[..pos], &file_name[pos..]),
        _ => (file_name.as_str(), ""),
    };
    let counter_slot = counters.entry(base_key).or_insert(2);
    loop {
        let counter = *counter_slot;
        *counter_slot += 1;
        let candidate_name = format!("{stem} ({counter}){ext}");
        let candidate_pb = match &parent {
            Some(p) if !p.as_os_str().is_empty() => p.join(&candidate_name),
            _ => PathBuf::from(&candidate_name),
        };
        let cand_str = candidate_pb
            .components()
            .map(|c| c.as_os_str().to_string_lossy().to_string())
            .collect::<Vec<_>>()
            .join("/");
        if seen_lower.insert(cand_str.to_ascii_lowercase()) {
            *rel_path = candidate_pb;
            return cand_str;
        }
    }
}

fn is_pad_segment(raw_parts: &[&str]) -> bool {
    raw_parts.contains(&".pad")
}

impl TorrentMeta {
    /// Parse a full `.torrent` file (v1, v2, or Hybrid Bencode root dictionary containing `info`).
    pub fn from_bencode(bytes: &[u8]) -> Result<Self> {
        let (root, raw_info) = bencode::decode_torrent_with_raw_info(bytes)?;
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

        let mut piece_layers: BTreeMap<[u8; 32], Vec<[u8; 32]>> = BTreeMap::new();
        if let Some(layers_dict) = root.dict_get(b"piece layers").and_then(|v| v.as_dict()) {
            for (k, v) in layers_dict {
                if k.len() != 32 {
                    return Err(DriftError::Metainfo("invalid piece layers key length".into()));
                }
                let raw = v
                    .as_bytes()
                    .ok_or_else(|| DriftError::Metainfo("piece layer value must be bytes".into()))?;
                if raw.len() % 32 != 0 {
                    return Err(DriftError::Metainfo(
                        "piece layer hashes must be multiple of 32 bytes".into(),
                    ));
                }
                let mut key = [0u8; 32];
                key.copy_from_slice(k);
                let hashes = raw.as_chunks::<32>().0.to_vec();
                piece_layers.insert(key, hashes);
            }
        }

        let comment = root.dict_get_str(b"comment").map(|s| s.to_string());
        let created_by = root.dict_get_str(b"created by").map(|s| s.to_string());
        let creation_date = root.dict_get_int(b"creation date");

        Self::from_info_value(
            info,
            raw_info,
            trackers,
            web_seeds,
            piece_layers,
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
        Self::from_raw_info_with_layers(
            raw_info,
            expected_hash,
            trackers,
            web_seeds,
            BTreeMap::new(),
        )
    }

    /// Parse raw `info` dictionary bytes along with persisted BEP 52 `piece_layers`.
    pub fn from_raw_info_with_layers(
        raw_info: Vec<u8>,
        expected_hash: Option<InfoHash>,
        trackers: Vec<Vec<String>>,
        web_seeds: Vec<String>,
        piece_layers: BTreeMap<[u8; 32], Vec<[u8; 32]>>,
    ) -> Result<Self> {
        let info = bencode::decode_relaxed(&raw_info)?;
        let is_pure_v2 = info.dict_get_int(b"meta version") == Some(2)
            && info.dict_get(b"pieces").is_none();
        let computed = if is_pure_v2 {
            let v2 = sha256_bytes(&raw_info);
            let mut trunc = [0u8; 20];
            trunc.copy_from_slice(&v2[..20]);
            trunc
        } else {
            sha1_bytes(&raw_info)
        };
        if let Some(expected) = expected_hash {
            if computed != expected {
                return Err(DriftError::Metainfo(
                    "metadata hash does not match magnet info_hash".into(),
                ));
            }
        }
        Self::from_info_value(
            &info,
            raw_info,
            trackers,
            web_seeds,
            piece_layers,
            None,
            None,
            None,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn from_info_value(
        info: &BValue,
        raw_info: Vec<u8>,
        trackers: Vec<Vec<String>>,
        web_seeds: Vec<String>,
        piece_layers: BTreeMap<[u8; 32], Vec<[u8; 32]>>,
        comment: Option<String>,
        created_by: Option<String>,
        creation_date: Option<i64>,
    ) -> Result<Self> {
        let meta_version = info.dict_get_int(b"meta version");
        let has_v1_pieces = info.dict_get(b"pieces").is_some();
        let has_v2_tree = info.dict_get(b"file tree").is_some();

        let version = match (meta_version == Some(2) && has_v2_tree, has_v1_pieces) {
            (true, true) => TorrentVersion::Hybrid,
            (true, false) => TorrentVersion::V2,
            (false, _) => TorrentVersion::V1,
        };

        let info_hash_v2 = if matches!(version, TorrentVersion::V2 | TorrentVersion::Hybrid) {
            Some(sha256_bytes(&raw_info))
        } else {
            None
        };
        let info_hash = match (version, info_hash_v2) {
            (TorrentVersion::V2, Some(v2)) => {
                let mut trunc = [0u8; 20];
                trunc.copy_from_slice(&v2[..20]);
                trunc
            }
            _ => sha1_bytes(&raw_info),
        };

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
        if matches!(version, TorrentVersion::V2 | TorrentVersion::Hybrid)
            && (!piece_length.is_power_of_two() || piece_length < V2_BLOCK_SIZE as u64)
        {
            return Err(DriftError::Metainfo(
                "v2 piece length must be a power of two >= 16 KiB".into(),
            ));
        }

        let is_private = info.dict_get_int(b"private").unwrap_or(0) == 1;
        let mut seen_lower = HashSet::new();
        let mut dedup_counters = HashMap::new();

        let (pieces, piece_hashes_v2, files, total_length, is_multi_file) =
            if version == TorrentVersion::V2 {
                let tree = info
                    .dict_get(b"file tree")
                    .ok_or_else(|| DriftError::Metainfo("missing v2 'file tree'".into()))?;
                let is_single_leaf = tree
                    .as_dict()
                    .map(|d| {
                        d.len() == 1
                            && d.values()
                                .next()
                                .and_then(|v| v.as_dict())
                                .map(|sub| sub.contains_key(b"".as_slice()))
                                .unwrap_or(false)
                    })
                    .unwrap_or(false);
                let mut prefix = if is_single_leaf {
                    Vec::new()
                } else {
                    vec![name.clone()]
                };
                let mut v2_files: Vec<FileEntry> = Vec::new();
                let mut v2_piece_hashes: Vec<[u8; 32]> = Vec::new();
                let mut verified_roots: HashSet<[u8; 32]> = HashSet::new();
                let mut offset: u64 = 0;
                walk_v2_file_tree(
                    tree,
                    &mut prefix,
                    &piece_layers,
                    piece_length,
                    &mut seen_lower,
                    &mut dedup_counters,
                    &mut verified_roots,
                    &mut v2_files,
                    &mut v2_piece_hashes,
                    &mut offset,
                )?;
                if v2_files.is_empty() {
                    return Err(DriftError::Metainfo("v2 file tree is empty".into()));
                }
                let is_multi = !is_single_leaf;
                (Vec::new(), v2_piece_hashes, v2_files, offset, is_multi)
            } else {
                let pieces_raw = info
                    .dict_get(b"pieces")
                    .and_then(|v| v.as_bytes())
                    .ok_or_else(|| DriftError::Metainfo("missing info.pieces".into()))?;
                if pieces_raw.is_empty() || pieces_raw.len() % 20 != 0 {
                    return Err(DriftError::Metainfo(
                        "info.pieces must be a non-empty multiple of 20 bytes".into(),
                    ));
                }
                let pieces: Vec<[u8; 20]> = pieces_raw.as_chunks::<20>().0.to_vec();
                if pieces.len() > MAX_TORRENT_PIECES {
                    return Err(DriftError::Metainfo("torrent piece count exceeds limit".into()));
                }

                let mut files = Vec::new();
                let mut raw_rel_paths = Vec::new();
                let mut total_length: u64 = 0;
                let is_multi_file: bool;

                if let Some(length_i64) = info.dict_get_int(b"length") {
                    if length_i64 < 0 {
                        return Err(DriftError::Metainfo("negative file length".into()));
                    }
                    let length = length_i64 as u64;
                    if length > MAX_TORRENT_TOTAL_BYTES {
                        return Err(DriftError::Metainfo("torrent length exceeds limit".into()));
                    }
                    is_multi_file = false;
                    let mut pbuf = PathBuf::from(&name);
                    let raw_rel = pbuf.to_string_lossy().replace('\\', "/");
                    let rel_str = dedup_case_path(&mut pbuf, &mut seen_lower, &mut dedup_counters);
                    raw_rel_paths.push(raw_rel);
                    files.push(FileEntry {
                        index: 0,
                        relative_path: rel_str,
                        path: pbuf,
                        length,
                        offset: 0,
                        is_padding: false,
                        pieces_root: None,
                        raw_path: vec![raw_name.to_string()],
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
                        let mut raw_path: Vec<String> = Vec::with_capacity(path_list.len() + 1);
                        raw_path.push(raw_name.to_string());
                        for p in path_list {
                            let s = p
                                .as_str()
                                .ok_or_else(|| DriftError::Metainfo("non-utf8 path component".into()))?;
                            parts.push(s);
                            raw_path.push(s.to_string());
                        }
                        let is_padding = f
                            .dict_get_str(b"attr")
                            .map(|a| a.contains('p'))
                            .unwrap_or(false)
                            || is_pad_segment(&parts[1..]);

                        let mut rel_path = sanitize_relative_path(&parts)?;
                        let raw_rel = rel_path.to_string_lossy().replace('\\', "/");
                        let relative_str =
                            dedup_case_path(&mut rel_path, &mut seen_lower, &mut dedup_counters);
                        raw_rel_paths.push(raw_rel);
                        files.push(FileEntry {
                            index: idx,
                            relative_path: relative_str,
                            path: rel_path,
                            length,
                            offset: total_length,
                            is_padding,
                            pieces_root: None,
                            raw_path,
                        });
                        total_length = total_length
                            .checked_add(length)
                            .ok_or_else(|| DriftError::Metainfo("total torrent length overflow".into()))?;
                        if total_length > MAX_TORRENT_TOTAL_BYTES {
                            return Err(DriftError::Metainfo("torrent length exceeds limit".into()));
                        }
                    }
                } else {
                    return Err(DriftError::Metainfo(
                        "info must contain either 'length' or 'files'".into(),
                    ));
                }

                let expected_pieces = if total_length == 0 {
                    0
                } else {
                    total_length.div_ceil(piece_length)
                };
                if pieces.len() as u64 != expected_pieces {
                    return Err(DriftError::Metainfo(format!(
                        "piece count mismatch: got {}, expected {expected_pieces}",
                        pieces.len()
                    )));
                }

                // Populate and validate v2 piece roots/hashes on hybrid torrents when available.
                let mut v2_hashes = Vec::new();
                let mut verified_roots: HashSet<[u8; 32]> = HashSet::new();
                if version == TorrentVersion::Hybrid {
                    if let Some(tree) = info.dict_get(b"file tree") {
                        let mut roots_map = BTreeMap::new();
                        let mut prefix = if is_multi_file {
                            vec![name.clone()]
                        } else {
                            Vec::new()
                        };
                        collect_v2_roots(tree, &mut prefix, &mut roots_map);
                        let blocks_per_piece = (piece_length / V2_BLOCK_SIZE as u64).max(1);
                        let layer_height = blocks_per_piece.trailing_zeros() as usize;
                        for (idx, f) in files.iter_mut().enumerate() {
                            if !f.is_padding {
                                let key = raw_rel_paths
                                    .get(idx)
                                    .map(|s| s.as_str())
                                    .unwrap_or(f.relative_path.as_str());
                                if let Some(root) = roots_map.get(key) {
                                    f.pieces_root = Some(*root);
                                    if let Some(layer) = piece_layers.get(root) {
                                        let expected_fp_u64 = if f.length == 0 {
                                            0
                                        } else {
                                            f.length.div_ceil(piece_length)
                                        };
                                        if expected_fp_u64 > MAX_TORRENT_PIECES as u64 {
                                            return Err(DriftError::Metainfo(
                                                "hybrid piece layer exceeds limit".into(),
                                            ));
                                        }
                                        let expected_fp = usize::try_from(expected_fp_u64)
                                            .map_err(|_| {
                                                DriftError::Metainfo(
                                                    "hybrid piece count overflows platform usize"
                                                        .into(),
                                                )
                                            })?;
                                        if f.length > 0 && layer.len() != expected_fp {
                                            return Err(DriftError::Metainfo(format!(
                                                "hybrid piece layer count mismatch: expected {expected_fp}, got {}",
                                                layer.len()
                                            )));
                                        }
                                        if v2_hashes.len().saturating_add(layer.len())
                                            > MAX_TORRENT_PIECES
                                        {
                                            return Err(DriftError::Metainfo(
                                                "cumulative hybrid v2 piece count exceeds limit"
                                                    .into(),
                                            ));
                                        }
                                        if verified_roots.insert(*root) {
                                            if expected_fp == 1 {
                                                if layer[0] != *root {
                                                    return Err(DriftError::Metainfo(
                                                        "invalid single-piece hybrid layer".into(),
                                                    ));
                                                }
                                            } else if expected_fp > 1
                                                && compute_merkle_root_at_layer(layer, layer_height)
                                                    != *root
                                            {
                                                return Err(DriftError::Metainfo(
                                                    "hybrid piece layer Merkle root mismatch"
                                                        .into(),
                                                ));
                                            }
                                        }
                                        v2_hashes.extend_from_slice(layer);
                                    } else if f.length > 0 && f.length <= piece_length {
                                        if v2_hashes.len().saturating_add(1) > MAX_TORRENT_PIECES {
                                            return Err(DriftError::Metainfo(
                                                "cumulative hybrid v2 piece count exceeds limit"
                                                    .into(),
                                            ));
                                        }
                                        v2_hashes.push(*root);
                                    }
                                }
                            }
                        }
                    }
                }

                (pieces, v2_hashes, files, total_length, is_multi_file)
            };

        Ok(Self {
            version,
            info_hash,
            info_hash_v2,
            raw_info,
            name,
            piece_length,
            pieces: std::sync::Arc::new(pieces),
            piece_hashes_v2: std::sync::Arc::new(piece_hashes_v2),
            piece_layers,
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

    pub fn info_hash_v2_hex(&self) -> Option<String> {
        self.info_hash_v2.map(hex::encode)
    }

    pub fn piece_count(&self) -> usize {
        if !self.pieces.is_empty() {
            self.pieces.len()
        } else {
            self.piece_hashes_v2.len()
        }
    }

    pub fn piece_size(&self, index: usize) -> u64 {
        let count = self.piece_count();
        if count == 0 || index >= count {
            return 0;
        }
        if self.version == TorrentVersion::V2 {
            let p_start = index as u64 * self.piece_length;
            if let Some(f) = self
                .files
                .iter()
                .find(|f| f.length > 0 && f.offset <= p_start && p_start < f.offset + f.length)
            {
                return (f.offset + f.length - p_start).min(self.piece_length);
            }
            return 0;
        }
        if index + 1 < count {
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

    pub fn verify_piece_bytes(&self, index: usize, data: &[u8]) -> bool {
        if let Some(exp_v1) = self.pieces.get(index) {
            return &sha1_bytes(data) == exp_v1;
        }
        if let Some(exp_v2) = self.piece_hashes_v2.get(index) {
            let p_start = index as u64 * self.piece_length;
            if let Some(f) = self
                .files
                .iter()
                .find(|f| f.length > 0 && f.offset <= p_start && p_start < f.offset + f.length)
            {
                return &v2_piece_hash(data, self.piece_length, f.length) == exp_v2;
            }
        }
        false
    }

    /// Return the inclusive range of piece indices overlapping a file.
    pub fn file_piece_range(&self, file_index: usize) -> Option<(usize, usize)> {
        let f = self.files.get(file_index)?;
        let count = self.piece_count();
        if f.length == 0 || count == 0 {
            return None;
        }
        let start = (f.offset / self.piece_length) as usize;
        if start >= count {
            return None;
        }
        let end = ((f.offset + f.length - 1) / self.piece_length) as usize;
        Some((start, end.min(count - 1)))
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
        if !self.piece_layers.is_empty() {
            let mut layers_dict = BTreeMap::new();
            for (root, hashes) in &self.piece_layers {
                let mut concat = Vec::with_capacity(hashes.len() * 32);
                for h in hashes {
                    concat.extend_from_slice(h);
                }
                layers_dict.insert(root.to_vec(), BValue::Bytes(concat));
            }
            entries.insert(b"piece layers".to_vec(), BValue::Dict(layers_dict).encode());
        }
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
        let mut s = match (self.version, self.info_hash_v2) {
            (TorrentVersion::V2, Some(v2)) => format!("magnet:?xt=urn:btmh:1220{}", hex::encode(v2)),
            (TorrentVersion::Hybrid, Some(v2)) => format!(
                "magnet:?xt=urn:btih:{}&xt=urn:btmh:1220{}",
                self.info_hash_hex(),
                hex::encode(v2)
            ),
            _ => format!("magnet:?xt=urn:btih:{}", self.info_hash_hex()),
        };
        s.push_str("&dn=");
        s.push_str(&percent_encode(&self.name));
        for tier in &self.trackers {
            for tr in tier {
                s.push_str("&tr=");
                s.push_str(&percent_encode(tr));
            }
        }
        for ws in &self.web_seeds {
            s.push_str("&ws=");
            s.push_str(&percent_encode(ws));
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

#[allow(clippy::too_many_arguments)]
fn walk_v2_file_tree(
    node: &BValue,
    prefix: &mut Vec<String>,
    piece_layers: &BTreeMap<[u8; 32], Vec<[u8; 32]>>,
    piece_length: u64,
    seen_lower: &mut HashSet<String>,
    dedup_counters: &mut HashMap<String, usize>,
    verified_roots: &mut HashSet<[u8; 32]>,
    files: &mut Vec<FileEntry>,
    piece_hashes: &mut Vec<[u8; 32]>,
    offset: &mut u64,
) -> Result<()> {
    let dict = node
        .as_dict()
        .ok_or_else(|| DriftError::Metainfo("v2 file tree node must be dict".into()))?;
    for (k, v) in dict {
        if k.is_empty() {
            let length_i64 = v
                .dict_get_int(b"length")
                .ok_or_else(|| DriftError::Metainfo("v2 file missing length".into()))?;
            if length_i64 < 0 {
                return Err(DriftError::Metainfo("negative v2 file length".into()));
            }
            let length = length_i64 as u64;
            if length > MAX_TORRENT_TOTAL_BYTES {
                return Err(DriftError::Metainfo("v2 file length exceeds limit".into()));
            }
            let pieces_root = match v.dict_get(b"pieces root").and_then(|x| x.as_bytes()) {
                Some(b) if b.len() == 32 => {
                    let mut r = [0u8; 32];
                    r.copy_from_slice(b);
                    Some(r)
                }
                Some(_) => {
                    return Err(DriftError::Metainfo("v2 pieces root must be 32 bytes".into()))
                }
                None => None,
            };
            // Align non-empty v2 files to piece boundaries so piece indices map cleanly.
            if length > 0 {
                let rem = *offset % piece_length;
                if rem != 0 {
                    *offset = offset
                        .checked_add(piece_length - rem)
                        .ok_or_else(|| DriftError::Metainfo("v2 aligned offset overflow".into()))?;
                }
                let expected_pieces_u64 = length.div_ceil(piece_length);
                if expected_pieces_u64 > MAX_TORRENT_PIECES as u64 {
                    return Err(DriftError::Metainfo("v2 file piece count exceeds limit".into()));
                }
                let expected_pieces = usize::try_from(expected_pieces_u64).map_err(|_| {
                    DriftError::Metainfo("v2 piece count overflows platform usize".into())
                })?;
                if piece_hashes.len().saturating_add(expected_pieces) > MAX_TORRENT_PIECES {
                    return Err(DriftError::Metainfo(
                        "cumulative v2 piece count exceeds limit".into(),
                    ));
                }
                let root = pieces_root.ok_or_else(|| {
                    DriftError::Metainfo("non-empty v2 file missing pieces root".into())
                })?;
                if expected_pieces == 1 {
                    if let Some(layer) = piece_layers.get(&root) {
                        if layer.len() != 1 || layer[0] != root {
                            return Err(DriftError::Metainfo("invalid single-piece v2 layer".into()));
                        }
                    }
                    verified_roots.insert(root);
                    piece_hashes.push(root);
                } else if let Some(layer) = piece_layers.get(&root) {
                    if layer.len() != expected_pieces {
                        return Err(DriftError::Metainfo(format!(
                            "v2 piece layer count mismatch: expected {expected_pieces}, got {}",
                            layer.len()
                        )));
                    }
                    if verified_roots.insert(root) {
                        let blocks_per_piece = (piece_length / V2_BLOCK_SIZE as u64).max(1);
                        let layer_height = blocks_per_piece.trailing_zeros() as usize;
                        if compute_merkle_root_at_layer(layer, layer_height) != root {
                            return Err(DriftError::Metainfo(
                                "v2 piece layer Merkle root mismatch".into(),
                            ));
                        }
                    }
                    piece_hashes.extend_from_slice(layer);
                } else {
                    return Err(DriftError::Metainfo(
                        "multi-piece v2 file missing piece layer".into(),
                    ));
                }
            }
            let parts: Vec<&str> = prefix.iter().map(|s| s.as_str()).collect();
            let raw_path = prefix.clone();
            let mut rel_path = sanitize_relative_path(&parts)?;
            let relative_str = dedup_case_path(&mut rel_path, seen_lower, dedup_counters);
            files.push(FileEntry {
                index: files.len(),
                relative_path: relative_str,
                path: rel_path,
                length,
                offset: *offset,
                is_padding: false,
                pieces_root,
                raw_path,
            });
            *offset = offset
                .checked_add(length)
                .ok_or_else(|| DriftError::Metainfo("v2 total length overflow".into()))?;
            if *offset > MAX_TORRENT_TOTAL_BYTES {
                return Err(DriftError::Metainfo("v2 total length exceeds limit".into()));
            }
        } else {
            let seg = std::str::from_utf8(k)
                .map_err(|_| DriftError::Metainfo("non-utf8 v2 tree segment".into()))?;
            let clean = sanitize_segment(seg)?;
            prefix.push(clean);
            walk_v2_file_tree(
                v,
                prefix,
                piece_layers,
                piece_length,
                seen_lower,
                dedup_counters,
                verified_roots,
                files,
                piece_hashes,
                offset,
            )?;
            prefix.pop();
        }
    }
    Ok(())
}

fn collect_v2_roots(node: &BValue, prefix: &mut Vec<String>, out: &mut BTreeMap<String, [u8; 32]>) {
    let Some(dict) = node.as_dict() else {
        return;
    };
    for (k, v) in dict {
        if k.is_empty() {
            if let Some(b) = v.dict_get(b"pieces root").and_then(|x| x.as_bytes()) {
                if b.len() == 32 {
                    let mut r = [0u8; 32];
                    r.copy_from_slice(b);
                    out.insert(prefix.join("/"), r);
                }
            }
        } else if let Ok(seg) = std::str::from_utf8(k) {
            if let Ok(clean) = sanitize_segment(seg) {
                prefix.push(clean);
                collect_v2_roots(v, prefix, out);
                prefix.pop();
            }
        }
    }
}

/// Parsed magnet link (BEP 9 + BEP 52 `btmh`).
#[derive(Debug, Clone)]
pub struct MagnetLink {
    pub info_hash: InfoHash,
    pub info_hash_v2: Option<InfoHashV2>,
    pub has_v1: bool,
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
        let mut info_hash_v2: Option<InfoHashV2> = None;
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
                    } else if let Some(mh_str) = v.strip_prefix("urn:btmh:1220") {
                        info_hash_v2 = Some(parse_info_hash_v2(mh_str)?);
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

        let has_v1 = info_hash.is_some();
        let info_hash = match (info_hash, info_hash_v2) {
            (Some(v1), _) => v1,
            (None, Some(v2)) => {
                let mut trunc = [0u8; 20];
                trunc.copy_from_slice(&v2[..20]);
                trunc
            }
            (None, None) => {
                return Err(DriftError::InvalidArgument(
                    "magnet URI missing urn:btih or urn:btmh".into(),
                ))
            }
        };
        Ok(Self {
            info_hash,
            info_hash_v2,
            has_v1,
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

    pub fn info_hash_v2_hex(&self) -> Option<String> {
        self.info_hash_v2.map(hex::encode)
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

pub fn parse_info_hash_v2(raw: &str) -> Result<InfoHashV2> {
    let s = raw.trim();
    if s.len() != 64 {
        return Err(DriftError::InvalidArgument(format!(
            "v2 info_hash must be 64 hex chars, got len {}",
            s.len()
        )));
    }
    let bytes = hex::decode(s)
        .map_err(|_| DriftError::InvalidArgument("invalid hex v2 info_hash".into()))?;
    let mut out = [0u8; 32];
    out.copy_from_slice(&bytes);
    Ok(out)
}

#[derive(Debug, Clone, Default)]
pub struct CreateTorrentOptions {
    /// 0 means automatic piece size selection based on total size.
    pub piece_length: u64,
    pub trackers: Vec<String>,
    pub comment: Option<String>,
    pub is_private: bool,
    pub name_override: Option<String>,
    pub version: TorrentVersion,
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

/// Compute BEP 52 binary SHA-256 Merkle root from leaf hashes, padding to a power of two with zeros.
pub fn compute_merkle_root(leaves: &[[u8; 32]]) -> [u8; 32] {
    compute_merkle_root_at_layer(leaves, 0)
}

/// Compute BEP 52 binary SHA-256 Merkle root starting at `initial_height`
/// (0 for 16 KiB block leaves, `log2(piece_length / 16384)` for piece-layer roots),
/// using BEP 52 zero-subtree hashes `pad_k = SHA256(pad_{k-1} || pad_{k-1})`.
pub fn compute_merkle_root_at_layer(leaves: &[[u8; 32]], initial_height: usize) -> [u8; 32] {
    if leaves.is_empty() {
        return [0u8; 32];
    }
    if leaves.len() == 1 {
        return leaves[0];
    }
    let mut pad = [0u8; 32];
    for _ in 0..initial_height {
        let mut h = Sha256::new();
        h.update(pad);
        h.update(pad);
        let d = h.finalize();
        pad.copy_from_slice(&d);
    }
    let mut level: Vec<[u8; 32]> = leaves.to_vec();
    let target_len = level.len().next_power_of_two();
    level.resize(target_len, pad);
    while level.len() > 1 {
        let mut next = Vec::with_capacity(level.len() / 2);
        for pair in level.as_chunks::<2>().0 {
            let mut h = Sha256::new();
            h.update(pair[0]);
            h.update(pair[1]);
            let d = h.finalize();
            let mut node = [0u8; 32];
            node.copy_from_slice(&d);
            next.push(node);
        }
        level = next;
    }
    level[0]
}

/// Compute the BEP 52 SHA-256 Merkle root for a single piece inside a file.
pub fn v2_piece_hash(piece_data: &[u8], piece_length: u64, file_length: u64) -> [u8; 32] {
    if piece_data.is_empty() {
        return [0u8; 32];
    }
    let mut leaves: Vec<[u8; 32]> = piece_data
        .chunks(V2_BLOCK_SIZE)
        .map(sha256_bytes)
        .collect();
    let target_len = if file_length > piece_length {
        (piece_length / V2_BLOCK_SIZE as u64).max(1) as usize
    } else {
        leaves.len().next_power_of_two()
    };
    leaves.resize(target_len, [0u8; 32]);
    compute_merkle_root_at_layer(&leaves, 0)
}

fn compute_v2_file_hashes(path: &Path, piece_length: u64) -> Result<([u8; 32], Vec<[u8; 32]>)> {
    let file_length = std::fs::metadata(path)?.len();
    if file_length == 0 {
        return Ok(([0u8; 32], Vec::new()));
    }
    let mut f = open_readonly_nofollow(path)?;
    let mut buf = vec![0u8; piece_length as usize];
    let mut piece_layer: Vec<[u8; 32]> = Vec::new();
    loop {
        let mut filled = 0usize;
        while filled < buf.len() {
            let n = f.read(&mut buf[filled..])?;
            if n == 0 {
                break;
            }
            filled += n;
        }
        if filled == 0 {
            break;
        }
        piece_layer.push(v2_piece_hash(&buf[..filled], piece_length, file_length));
    }
    if piece_layer.is_empty() {
        return Ok(([0u8; 32], Vec::new()));
    }
    let blocks_per_piece = (piece_length / V2_BLOCK_SIZE as u64).max(1);
    let layer_height = blocks_per_piece.trailing_zeros() as usize;
    let root = compute_merkle_root_at_layer(&piece_layer, layer_height);
    Ok((root, piece_layer))
}

/// Create a v1, v2, or Hybrid `.torrent` file from a local file or directory, rejecting symlinks.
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

    let mut info = BTreeMap::new();
    info.insert(b"name".to_vec(), BValue::Bytes(name.as_bytes().to_vec()));
    info.insert(b"piece length".to_vec(), BValue::Int(piece_length as i64));
    if options.is_private {
        info.insert(b"private".to_vec(), BValue::Int(1));
    }

    let mut root = BTreeMap::new();
    let mut piece_layers_dict = BTreeMap::new();

    if matches!(options.version, TorrentVersion::V2 | TorrentVersion::Hybrid) {
        info.insert(b"meta version".to_vec(), BValue::Int(2));
        let mut tree_root: BTreeMap<Vec<u8>, BValue> = BTreeMap::new();
        let mut done_bytes: u64 = 0;

        for (full_path, rel_parts, len) in &entries {
            let (file_root, file_layers) = if *len > 0 {
                let (r, l) = compute_v2_file_hashes(full_path, piece_length)?;
                if l.len() > 1 || *len > piece_length {
                    let mut concat = Vec::with_capacity(l.len() * 32);
                    for h in &l {
                        concat.extend_from_slice(h);
                    }
                    piece_layers_dict.insert(r.to_vec(), BValue::Bytes(concat));
                }
                (Some(r), l)
            } else {
                (None, Vec::new())
            };
            let _ = file_layers;
            let mut leaf = BTreeMap::new();
            leaf.insert(b"length".to_vec(), BValue::Int(*len as i64));
            if let Some(r) = file_root {
                leaf.insert(b"pieces root".to_vec(), BValue::Bytes(r.to_vec()));
            }
            let path_key: Vec<String> = if rel_parts.is_empty() {
                vec![name.clone()]
            } else {
                rel_parts.clone()
            };
            insert_v2_tree(&mut tree_root, &path_key, BValue::Dict(leaf));
            done_bytes += len;
            on_progress((done_bytes as f32 / total_bytes as f32).clamp(0.0, 1.0) * if options.version == TorrentVersion::Hybrid { 0.5 } else { 1.0 });
        }
        info.insert(b"file tree".to_vec(), BValue::Dict(tree_root));
        if !piece_layers_dict.is_empty() {
            root.insert(b"piece layers".to_vec(), BValue::Dict(piece_layers_dict));
        }
    }

    if matches!(options.version, TorrentVersion::V1 | TorrentVersion::Hybrid) {
        let mut pieces_concat = Vec::new();
        let mut hasher = Sha1::new();
        let mut piece_filled: u64 = 0;
        let mut bytes_hashed: u64 = 0;
        let mut buf = vec![0u8; 64 * 1024];
        let mut v1_file_vals: Vec<BValue> = Vec::new();
        let zero_pad = vec![0u8; 64 * 1024];

        for (idx, (full_path, rel_parts, len)) in entries.iter().enumerate() {
            let mut f = open_readonly_nofollow(full_path)?;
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
                    let base = if options.version == TorrentVersion::Hybrid { 0.5 } else { 0.0 };
                    let scale = if options.version == TorrentVersion::Hybrid { 0.5 } else { 1.0 };
                    on_progress((base + (bytes_hashed as f32 / total_bytes as f32) * scale).clamp(0.0, 1.0));
                }
            }

            if is_multi_file {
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
                v1_file_vals.push(BValue::Dict(fdict));

                // BEP 47 padding between multi-file entries for Hybrid torrents so v1/v2 pieces align.
                if options.version == TorrentVersion::Hybrid && idx + 1 < entries.len() && piece_filled > 0 {
                    let mut pad_rem = piece_length - piece_filled;
                    let pad_len = pad_rem;
                    while pad_rem > 0 {
                        let chunk = pad_rem.min(zero_pad.len() as u64) as usize;
                        hasher.update(&zero_pad[..chunk]);
                        pad_rem -= chunk as u64;
                    }
                    let digest = hasher.finalize_reset();
                    pieces_concat.extend_from_slice(&digest);
                    piece_filled = 0;

                    let mut pdict = BTreeMap::new();
                    pdict.insert(b"attr".to_vec(), BValue::Bytes(b"p".to_vec()));
                    pdict.insert(b"length".to_vec(), BValue::Int(pad_len as i64));
                    pdict.insert(
                        b"path".to_vec(),
                        BValue::List(vec![
                            BValue::Bytes(b".pad".to_vec()),
                            BValue::Bytes(pad_len.to_string().as_bytes().to_vec()),
                        ]),
                    );
                    v1_file_vals.push(BValue::Dict(pdict));
                }
            }
        }
        if piece_filled > 0 {
            let digest = hasher.finalize();
            pieces_concat.extend_from_slice(&digest);
        }
        info.insert(b"pieces".to_vec(), BValue::Bytes(pieces_concat));
        if is_multi_file {
            info.insert(b"files".to_vec(), BValue::List(v1_file_vals));
        } else {
            info.insert(b"length".to_vec(), BValue::Int(total_bytes as i64));
        }
    }

    on_progress(1.0);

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
    root.insert(b"created by".to_vec(), BValue::Bytes(b"Drift/0.2.0".to_vec()));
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

fn insert_v2_tree(root: &mut BTreeMap<Vec<u8>, BValue>, path: &[String], leaf: BValue) {
    if path.is_empty() {
        return;
    }
    let key = path[0].as_bytes().to_vec();
    if path.len() == 1 {
        let mut wrapper = BTreeMap::new();
        wrapper.insert(Vec::new(), leaf);
        root.insert(key, BValue::Dict(wrapper));
    } else {
        let next = root
            .entry(key)
            .or_insert_with(|| BValue::Dict(BTreeMap::new()));
        if let BValue::Dict(ref mut sub) = next {
            insert_v2_tree(sub, &path[1..], leaf);
        }
    }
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

pub fn sha256_bytes(data: &[u8]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(data);
    let d = h.finalize();
    let mut out = [0u8; 32];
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
    fn sanitizes_path_traversal_and_exfat_chars() {
        assert!(sanitize_relative_path(&["dir", "..", "evil"]).is_err());
        assert!(sanitize_relative_path(&["/etc", "passwd"]).is_err());
        assert!(sanitize_relative_path(&["C:", "windows"]).is_err());
        assert!(sanitize_relative_path(&["foo\\bar"]).is_err());
        assert!(sanitize_relative_path(&["a\0b"]).is_err());
        assert!(sanitize_relative_path(&["."]).is_err());
        assert_eq!(sanitize_segment("bad*name?.mp4 ").unwrap(), "bad_name_.mp4");
        assert_eq!(
            sanitize_relative_path(&["Ubuntu", "24.04", "ubuntu.iso"]).unwrap(),
            PathBuf::from("Ubuntu/24.04/ubuntu.iso")
        );
        let mut seen = HashSet::new();
        let mut counters = HashMap::new();
        let mut p1 = PathBuf::from("Dir/ReadMe.txt");
        let mut p2 = PathBuf::from("Dir/readme.txt");
        assert_eq!(dedup_case_path(&mut p1, &mut seen, &mut counters), "Dir/ReadMe.txt");
        assert_eq!(dedup_case_path(&mut p2, &mut seen, &mut counters), "Dir/readme (2).txt");
    }

    #[test]
    fn parses_hex_base32_and_v2_magnets() {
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

        let v2_hex = "ab".repeat(32);
        let mv2 = MagnetLink::parse(&format!("magnet:?xt=urn:btmh:1220{v2_hex}&dn=V2")).unwrap();
        assert_eq!(mv2.info_hash_v2_hex().as_deref(), Some(v2_hex.as_str()));
    }

    #[test]
    fn creates_and_roundtrips_v1_v2_and_hybrid_torrents() {
        use crate::storage::StorageBackend;
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("bundle");
        std::fs::create_dir_all(dir.join("sub")).unwrap();
        std::fs::write(dir.join("a.bin"), vec![0xAA; 40_000]).unwrap();
        std::fs::write(dir.join("sub/b.bin"), vec![0xBB; 50_000]).unwrap();

        let single_file = tmp.path().join("solo.bin");
        std::fs::write(&single_file, vec![0xCC; 45_000]).unwrap();

        for ver in [TorrentVersion::V1, TorrentVersion::V2, TorrentVersion::Hybrid] {
            let (bytes, meta, magnet) = create_torrent(
                &dir,
                CreateTorrentOptions {
                    piece_length: 32_768,
                    trackers: vec!["udp://127.0.0.1:8000".into()],
                    comment: Some("Drift test".into()),
                    is_private: true,
                    name_override: None,
                    version: ver,
                },
                |_| {},
            )
            .unwrap();
            assert!(meta.is_private);
            assert_eq!(meta.version, ver);
            let reparsed = TorrentMeta::from_bencode(&bytes).unwrap();
            assert_eq!(reparsed.info_hash, meta.info_hash);
            assert_eq!(reparsed.info_hash_v2, meta.info_hash_v2);
            let st = crate::storage::PosixStorage::new(
                tmp.path().to_path_buf(),
                &reparsed,
                vec![FilePriority::Normal; reparsed.files.len()],
            )
            .unwrap();
            let results = st.verify_all();
            assert!(!results.is_empty());
            assert!(
                results.iter().all(|&ok| ok),
                "multi-file verify_all failed for {:?}: {:?}",
                ver,
                results
            );
            if ver == TorrentVersion::V2 {
                assert!(magnet.contains("urn:btmh:1220"));
                let parsed_mag = MagnetLink::parse(&magnet).unwrap();
                assert!(!parsed_mag.has_v1);
                assert!(parsed_mag.info_hash_v2.is_some());
                assert!(!reparsed.piece_hashes_v2.is_empty());
            } else if ver == TorrentVersion::Hybrid {
                assert!(magnet.contains("urn:btih:"));
                assert!(magnet.contains("urn:btmh:1220"));
                let parsed_mag = MagnetLink::parse(&magnet).unwrap();
                assert!(parsed_mag.has_v1);
                assert!(parsed_mag.info_hash_v2.is_some());
                assert!(reparsed.files.iter().any(|f| f.is_padding));
            }

            // Single-file check (especially catches double-nested v2 path bugs)
            let (sbytes, smeta, _) = create_torrent(
                &single_file,
                CreateTorrentOptions {
                    piece_length: 32_768,
                    version: ver,
                    ..Default::default()
                },
                |_| {},
            )
            .unwrap();
            let sreparsed = TorrentMeta::from_bencode(&sbytes).unwrap();
            assert!(!sreparsed.is_multi_file, "single-file {:?} marked multi", ver);
            assert_eq!(sreparsed.files[0].relative_path, "solo.bin");
            assert_eq!(sreparsed.info_hash, smeta.info_hash);
            let sst = crate::storage::PosixStorage::new(
                tmp.path().to_path_buf(),
                &sreparsed,
                vec![FilePriority::Normal],
            )
            .unwrap();
            assert!(sst.verify_all().iter().all(|&ok| ok));
        }
    }

    #[test]
    fn v2_rejects_huge_length_truncation() {
        let huge_len: i64 = ((1u64 << 32) + 1) as i64 * 16_384;
        let mut leaf = BTreeMap::new();
        leaf.insert(b"length".to_vec(), BValue::Int(huge_len));
        leaf.insert(b"pieces root".to_vec(), BValue::Bytes(vec![0xAAu8; 32]));
        let mut file_entry = BTreeMap::new();
        file_entry.insert(Vec::new(), BValue::Dict(leaf));
        let mut tree = BTreeMap::new();
        tree.insert(b"bomb.bin".to_vec(), BValue::Dict(file_entry));
        let mut info = BTreeMap::new();
        info.insert(b"meta version".to_vec(), BValue::Int(2));
        info.insert(b"name".to_vec(), BValue::Bytes(b"bomb.bin".to_vec()));
        info.insert(b"piece length".to_vec(), BValue::Int(16_384));
        info.insert(b"file tree".to_vec(), BValue::Dict(tree));
        let mut root = BTreeMap::new();
        root.insert(b"info".to_vec(), BValue::Dict(info));
        let bytes = BValue::Dict(root).encode();
        assert!(TorrentMeta::from_bencode(&bytes).is_err());
    }
}
