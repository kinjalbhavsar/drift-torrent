use crate::error::{DriftError, Result};
use crate::metainfo::{sha1_bytes, v2_piece_hash, FileEntry, FilePriority, TorrentMeta};
use parking_lot::Mutex;
use std::collections::{HashMap, VecDeque};
use std::fs::{self, File, OpenOptions};
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;

const FD_CACHE_CAP: usize = 32;
const PARTS_MAGIC: &[u8; 4] = b"DRPT";

/// Pluggable storage backend trait (POSIX direct I/O or RAM-bounded Direct Play; zero mmap).
pub trait StorageBackend: Send + Sync {
    fn write_piece(&self, piece_index: usize, data: &[u8]) -> Result<()>;
    fn write_piece_returning_evicted(&self, piece_index: usize, data: &[u8]) -> Result<Vec<usize>> {
        self.write_piece(piece_index, data)?;
        Ok(Vec::new())
    }
    fn has_piece_present(&self, _piece_index: usize) -> bool {
        true
    }
    fn read_piece(&self, piece_index: usize) -> Result<Vec<u8>>;
    fn read_block(&self, piece_index: usize, begin: u32, length: u32) -> Result<Vec<u8>>;
    fn read_file_range(&self, file_index: usize, offset: u64, len: u64) -> Result<Vec<u8>>;
    fn verify_piece(&self, piece_index: usize) -> Result<bool>;
    fn verify_all(&self) -> Vec<bool>;
    fn update_priorities(&self, priorities: &[FilePriority]);
    fn delete_files(&self) -> Result<()>;
    fn move_storage(&self, new_base_dir: PathBuf) -> Result<()> {
        let _ = new_base_dir;
        Err(DriftError::InvalidArgument("move not supported for RAM storage".into()))
    }
    fn set_protected_window(&self, _window: Option<(usize, usize)>) {}
    fn save_dir(&self) -> PathBuf;
}

struct FdCache {
    entries: HashMap<PathBuf, Arc<File>>,
    order: VecDeque<PathBuf>,
}

impl FdCache {
    fn new() -> Self {
        Self {
            entries: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn get_or_open(&mut self, path: &Path, writable: bool) -> Result<Arc<File>> {
        if let Some(f) = self.entries.get(path).cloned() {
            self.touch(path);
            return Ok(f);
        }
        if writable {
            if let Some(parent) = path.parent() {
                fs::create_dir_all(parent)?;
            }
        }
        let file = if writable {
            OpenOptions::new()
                .create(true)
                .truncate(false)
                .read(true)
                .write(true)
                .open(path)?
        } else {
            File::open(path)?
        };
        let arc = Arc::new(file);
        if self.entries.len() >= FD_CACHE_CAP {
            if let Some(evict) = self.order.pop_front() {
                self.entries.remove(&evict);
            }
        }
        self.entries.insert(path.to_path_buf(), arc.clone());
        self.order.push_back(path.to_path_buf());
        Ok(arc)
    }

    fn touch(&mut self, path: &Path) {
        if let Some(pos) = self.order.iter().position(|p| p == path) {
            self.order.remove(pos);
            self.order.push_back(path.to_path_buf());
        }
    }

    fn clear(&mut self) {
        self.entries.clear();
        self.order.clear();
    }
}

/// Safe POSIX random-access storage using `pread`/`pwrite` with bounded LRU FD cache.
/// Skipped files are NEVER created on disk; boundary slices live in a compact binary `.drift.*.parts` sidecar.
pub struct PosixStorage {
    io_lock: parking_lot::RwLock<()>,
    base_dir: Mutex<PathBuf>,
    files: Vec<FileEntry>,
    piece_length: u64,
    total_length: u64,
    pieces: Vec<[u8; 20]>,
    piece_hashes_v2: Vec<[u8; 32]>,
    priorities: Mutex<Vec<FilePriority>>,
    parts_path: Mutex<PathBuf>,
    parts_data: Mutex<HashMap<(usize, usize), Vec<u8>>>,
    fd_cache: Mutex<FdCache>,
    info_hash_hex: String,
    is_multi_file: bool,
}

impl PosixStorage {
    pub fn new(
        base_dir: PathBuf,
        meta: &TorrentMeta,
        priorities: Vec<FilePriority>,
    ) -> Result<Arc<Self>> {
        fs::create_dir_all(&base_dir)?;
        let canonical_base = base_dir.canonicalize().unwrap_or_else(|_| base_dir.clone());
        let info_hash_hex = meta.info_hash_hex();
        let parts_path = canonical_base.join(format!(".drift.{}.parts", &info_hash_hex[..12]));
        let loaded_parts = load_parts_file(&parts_path);

        let mut prios = priorities;
        if prios.len() != meta.files.len() {
            prios = vec![FilePriority::Normal; meta.files.len()];
        }

        Ok(Arc::new(Self {
            io_lock: parking_lot::RwLock::new(()),
            base_dir: Mutex::new(canonical_base),
            files: meta.files.clone(),
            piece_length: meta.piece_length,
            total_length: meta.total_length,
            pieces: meta.pieces.clone(),
            piece_hashes_v2: meta.piece_hashes_v2.clone(),
            priorities: Mutex::new(prios),
            parts_path: Mutex::new(parts_path),
            parts_data: Mutex::new(loaded_parts),
            fd_cache: Mutex::new(FdCache::new()),
            info_hash_hex,
            is_multi_file: meta.is_multi_file,
        }))
    }

    fn current_base(&self) -> PathBuf {
        self.base_dir.lock().clone()
    }

    fn resolve_file_path(&self, entry: &FileEntry) -> Result<PathBuf> {
        let base = self.current_base();
        verify_no_symlinks_under(&base, &entry.path)
            .map_err(|_| DriftError::PathTraversal(format!("resolved path escaped save directory: {}", entry.relative_path)))
    }

    fn piece_size(&self, index: usize) -> u64 {
        let count = self.piece_count();
        if count == 0 || index >= count {
            return 0;
        }
        if self.pieces.is_empty() {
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

    fn owning_file_len(&self, index: usize) -> u64 {
        let p_start = index as u64 * self.piece_length;
        self.files
            .iter()
            .find(|f| f.length > 0 && f.offset <= p_start && p_start < f.offset + f.length)
            .map(|f| f.length)
            .unwrap_or(0)
    }

    fn piece_count(&self) -> usize {
        if !self.pieces.is_empty() {
            self.pieces.len()
        } else {
            self.piece_hashes_v2.len()
        }
    }

    fn spans_for_range(&self, start: u64, len: u64) -> Vec<(usize, u64, usize, usize)> {
        let mut spans = Vec::new();
        let end = start.saturating_add(len);
        for f in &self.files {
            if f.length == 0 {
                continue;
            }
            let f_end = f.offset + f.length;
            if f_end <= start {
                continue;
            }
            if f.offset >= end {
                break;
            }
            let ov_start = start.max(f.offset);
            let ov_end = end.min(f_end);
            let file_offset = ov_start - f.offset;
            let buf_offset = (ov_start - start) as usize;
            let span_len = (ov_end - ov_start) as usize;
            spans.push((f.index, file_offset, buf_offset, span_len));
        }
        spans
    }

    fn persist_parts(&self) {
        let path = self.parts_path.lock().clone();
        let guard = self.parts_data.lock();
        if guard.is_empty() {
            let _ = fs::remove_file(&path);
            return;
        }
        let mut buf = Vec::with_capacity(8 + guard.len() * 16);
        buf.extend_from_slice(PARTS_MAGIC);
        buf.extend_from_slice(&(guard.len() as u32).to_le_bytes());
        for (&(p, f), data) in guard.iter() {
            buf.extend_from_slice(&(p as u32).to_le_bytes());
            buf.extend_from_slice(&(f as u32).to_le_bytes());
            buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
            buf.extend_from_slice(data);
        }
        let tmp = path.with_extension("parts.tmp");
        if fs::write(&tmp, &buf).is_ok() {
            let _ = fs::rename(&tmp, &path);
        }
    }

    pub fn flush_materialized_from_parts(&self, file_index: usize) {
        let _io = self.io_lock.read();
        let Some(entry) = self.files.get(file_index) else {
            return;
        };
        let Ok(path) = self.resolve_file_path(entry) else {
            return;
        };
        let mut moved = Vec::new();
        {
            let parts = self.parts_data.lock();
            for ((p_idx, f_idx), data) in parts.iter() {
                if *f_idx != file_index {
                    continue;
                }
                let p_start = *p_idx as u64 * self.piece_length;
                let ov_start = p_start.max(entry.offset);
                let file_offset = ov_start - entry.offset;
                if let Ok(file) = self.fd_cache.lock().get_or_open(&path, true) {
                    let _ = file.write_all_at(data, file_offset);
                }
                moved.push((*p_idx, *f_idx));
            }
        }
        if !moved.is_empty() {
            let mut parts = self.parts_data.lock();
            for k in moved {
                parts.remove(&k);
            }
            drop(parts);
            self.persist_parts();
        }
    }
}

fn verify_no_symlinks_under(base: &Path, rel: &Path) -> Result<PathBuf> {
    let base_canon = base
        .canonicalize()
        .map_err(|_| DriftError::PathTraversal("invalid storage base directory".into()))?;
    let mut cur = base_canon.clone();
    let mut existing_prefix = base_canon.clone();
    let mut still_exists = true;
    for comp in rel.components() {
        match comp {
            std::path::Component::Normal(seg) => {
                cur.push(seg);
                match fs::symlink_metadata(&cur) {
                    Ok(meta) => {
                        if meta.file_type().is_symlink() {
                            return Err(DriftError::PathTraversal(
                                "symlink component rejected inside storage directory".into(),
                            ));
                        }
                        if still_exists {
                            existing_prefix = cur.clone();
                        }
                    }
                    Err(_) => {
                        still_exists = false;
                    }
                }
            }
            std::path::Component::CurDir => {}
            _ => {
                return Err(DriftError::PathTraversal(
                    "invalid path component in storage path".into(),
                ));
            }
        }
    }
    let canon_prefix = existing_prefix
        .canonicalize()
        .map_err(|_| DriftError::PathTraversal("failed to canonicalize storage path".into()))?;
    if !canon_prefix.starts_with(&base_canon) {
        return Err(DriftError::PathTraversal(
            "resolved path escaped storage directory".into(),
        ));
    }
    if !cur.starts_with(&base_canon) {
        return Err(DriftError::PathTraversal(
            "resolved path escaped storage directory".into(),
        ));
    }
    Ok(cur)
}

fn load_parts_file(path: &Path) -> HashMap<(usize, usize), Vec<u8>> {
    let mut out = HashMap::new();
    let Ok(bytes) = fs::read(path) else {
        return out;
    };
    if bytes.len() >= 8 && &bytes[0..4] == PARTS_MAGIC {
        let count = u32::from_le_bytes(bytes[4..8].try_into().unwrap()) as usize;
        let mut pos = 8usize;
        for _ in 0..count {
            let Some(hdr_end) = pos.checked_add(12) else {
                break;
            };
            if hdr_end > bytes.len() {
                break;
            }
            let p = u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
            let f = u32::from_le_bytes(bytes[pos + 4..pos + 8].try_into().unwrap()) as usize;
            let len = u32::from_le_bytes(bytes[pos + 8..pos + 12].try_into().unwrap()) as usize;
            pos = hdr_end;
            let Some(end) = pos.checked_add(len) else {
                break;
            };
            if end > bytes.len() {
                break;
            }
            out.insert((p, f), bytes[pos..end].to_vec());
            pos = end;
        }
        return out;
    }
    // Backward compatibility with legacy v0.1 JSON sidecar.
    if let Ok(map) = serde_json::from_slice::<HashMap<String, Vec<u8>>>(&bytes) {
        for (k, v) in map {
            if let Some((ps, fs_)) = k.split_once(':') {
                if let (Ok(pi), Ok(fi)) = (ps.parse::<usize>(), fs_.parse::<usize>()) {
                    out.insert((pi, fi), v);
                }
            }
        }
    }
    out
}

impl StorageBackend for PosixStorage {
    fn write_piece(&self, piece_index: usize, data: &[u8]) -> Result<()> {
        let _io = self.io_lock.read();
        let expected_len = self.piece_size(piece_index) as usize;
        if data.len() != expected_len {
            return Err(DriftError::InvalidArgument(format!(
                "piece {piece_index} size mismatch: got {}, expected {expected_len}",
                data.len()
            )));
        }
        let start = piece_index as u64 * self.piece_length;
        let spans = self.spans_for_range(start, expected_len as u64);
        let prios = self.priorities.lock().clone();
        let mut touched_parts = false;

        for (f_idx, file_offset, buf_offset, span_len) in spans {
            let slice = &data[buf_offset..buf_offset + span_len];
            let prio = prios.get(f_idx).copied().unwrap_or(FilePriority::Normal);
            if prio == FilePriority::Skip {
                self.parts_data
                    .lock()
                    .insert((piece_index, f_idx), slice.to_vec());
                touched_parts = true;
            } else {
                let path = self.resolve_file_path(&self.files[f_idx])?;
                let file = self.fd_cache.lock().get_or_open(&path, true)?;
                file.write_all_at(slice, file_offset)?;
            }
        }
        if touched_parts {
            self.persist_parts();
        }
        Ok(())
    }

    fn read_piece(&self, piece_index: usize) -> Result<Vec<u8>> {
        let expected_len = self.piece_size(piece_index) as usize;
        self.read_block(piece_index, 0, expected_len as u32)
    }

    fn read_block(&self, piece_index: usize, begin: u32, length: u32) -> Result<Vec<u8>> {
        let _io = self.io_lock.read();
        let piece_len = self.piece_size(piece_index);
        if begin as u64 + length as u64 > piece_len {
            return Err(DriftError::InvalidArgument("block out of piece bounds".into()));
        }
        let start = piece_index as u64 * self.piece_length + begin as u64;
        let mut out = vec![0u8; length as usize];
        let spans = self.spans_for_range(start, length as u64);
        let parts = self.parts_data.lock();

        for (f_idx, file_offset, buf_offset, span_len) in spans {
            let path = self.resolve_file_path(&self.files[f_idx])?;
            if path.exists() {
                let file = self.fd_cache.lock().get_or_open(&path, false)?;
                let mut tmp = vec![0u8; span_len];
                let mut filled = 0;
                while filled < span_len {
                    let n = file.read_at(&mut tmp[filled..], file_offset + filled as u64)?;
                    if n == 0 {
                        break;
                    }
                    filled += n;
                }
                if filled < span_len {
                    return Err(DriftError::Network(
                        "truncated file encountered during block read".into(),
                    ));
                }
                out[buf_offset..buf_offset + filled].copy_from_slice(&tmp[..filled]);
            } else if let Some(part) = parts.get(&(piece_index, f_idx)) {
                let p_start = piece_index as u64 * self.piece_length;
                let entry_start = p_start.max(self.files[f_idx].offset);
                let rel_in_part =
                    (self.files[f_idx].offset + file_offset).saturating_sub(entry_start) as usize;
                if rel_in_part < part.len() {
                    let avail = (part.len() - rel_in_part).min(span_len);
                    out[buf_offset..buf_offset + avail]
                        .copy_from_slice(&part[rel_in_part..rel_in_part + avail]);
                }
            }
        }
        Ok(out)
    }

    fn read_file_range(&self, file_index: usize, offset: u64, len: u64) -> Result<Vec<u8>> {
        let _io = self.io_lock.read();
        let entry = self
            .files
            .get(file_index)
            .ok_or_else(|| DriftError::InvalidArgument("invalid file index".into()))?;
        if offset >= entry.length || len == 0 {
            return Ok(Vec::new());
        }
        let to_read = len.min(entry.length - offset) as usize;
        let path = self.resolve_file_path(entry)?;
        let file = self.fd_cache.lock().get_or_open(&path, false)?;
        let mut out = vec![0u8; to_read];
        let mut filled = 0;
        while filled < to_read {
            let n = file.read_at(&mut out[filled..], offset + filled as u64)?;
            if n == 0 {
                break;
            }
            filled += n;
        }
        out.truncate(filled);
        Ok(out)
    }

    fn verify_piece(&self, piece_index: usize) -> Result<bool> {
        let Ok(data) = self.read_piece(piece_index) else {
            return Ok(false);
        };
        if let Some(expected) = self.pieces.get(piece_index) {
            return Ok(&sha1_bytes(&data) == expected);
        }
        if let Some(expected_v2) = self.piece_hashes_v2.get(piece_index) {
            let flen = self.owning_file_len(piece_index);
            return Ok(&v2_piece_hash(&data, self.piece_length, flen) == expected_v2);
        }
        Ok(false)
    }

    fn verify_all(&self) -> Vec<bool> {
        (0..self.piece_count())
            .map(|i| self.verify_piece(i).unwrap_or(false))
            .collect()
    }

    fn update_priorities(&self, priorities: &[FilePriority]) {
        let _io = self.io_lock.read();
        let mut guard = self.priorities.lock();
        let old = guard.clone();
        if priorities.len() == guard.len() {
            *guard = priorities.to_vec();
        }
        drop(guard);
        drop(_io);
        for (idx, new_p) in priorities.iter().enumerate() {
            if *new_p != FilePriority::Skip
                && old.get(idx).copied().unwrap_or(FilePriority::Normal) == FilePriority::Skip
            {
                self.flush_materialized_from_parts(idx);
            }
        }
    }

    fn delete_files(&self) -> Result<()> {
        let _io = self.io_lock.write();
        self.fd_cache.lock().clear();
        let base = self.current_base();
        let mut parent_dirs: Vec<PathBuf> = Vec::new();
        for f in &self.files {
            if let Ok(path) = self.resolve_file_path(f) {
                let _ = fs::remove_file(&path);
                if self.is_multi_file {
                    let mut p = path.parent();
                    while let Some(dir) = p {
                        if dir == base || !dir.starts_with(&base) {
                            break;
                        }
                        parent_dirs.push(dir.to_path_buf());
                        p = dir.parent();
                    }
                }
            }
        }
        // Remove ONLY empty directories bottom-up so unrelated sibling files are never wiped.
        parent_dirs.sort_by_key(|d| std::cmp::Reverse(d.components().count()));
        parent_dirs.dedup();
        for dir in parent_dirs {
            let _ = fs::remove_dir(dir);
        }
        let _ = fs::remove_file(self.parts_path.lock().clone());
        Ok(())
    }

    fn move_storage(&self, new_base_dir: PathBuf) -> Result<()> {
        let _io = self.io_lock.write();
        fs::create_dir_all(&new_base_dir)?;
        let new_canon = new_base_dir.canonicalize().unwrap_or(new_base_dir);
        let old_base = self.current_base();
        if new_canon == old_base {
            return Ok(());
        }
        self.fd_cache.lock().clear();

        // Phase 1: Copy (or hardlink) every file into destination before touching originals.
        let mut to_remove: Vec<PathBuf> = Vec::new();
        let mut copied: Vec<PathBuf> = Vec::new();
        for f in &self.files {
            let src = verify_no_symlinks_under(&old_base, &f.path)?;
            if !src.exists() {
                continue;
            }
            let dst = match verify_no_symlinks_under(&new_canon, &f.path) {
                Ok(p) => p,
                Err(_) => {
                    for c in copied {
                        let _ = fs::remove_file(c);
                    }
                    return Err(DriftError::PathTraversal("move destination escaped base dir".into()));
                }
            };
            if let Some(parent) = dst.parent() {
                fs::create_dir_all(parent)?;
            }
            if let Err(e) = fs::hard_link(&src, &dst).or_else(|_| fs::copy(&src, &dst).map(|_| ())) {
                for c in copied {
                    let _ = fs::remove_file(c);
                }
                return Err(e.into());
            }
            copied.push(dst);
            to_remove.push(src);
        }
        let old_parts = self.parts_path.lock().clone();
        let new_parts = new_canon.join(format!(".drift.{}.parts", &self.info_hash_hex[..12]));
        if old_parts.exists() {
            if let Err(e) = fs::hard_link(&old_parts, &new_parts)
                .or_else(|_| fs::copy(&old_parts, &new_parts).map(|_| ()))
            {
                for c in copied {
                    let _ = fs::remove_file(c);
                }
                return Err(e.into());
            }
            copied.push(new_parts.clone());
            to_remove.push(old_parts);
        }
        // Phase 2: Commit new base dir atomically, then delete originals.
        *self.base_dir.lock() = new_canon;
        *self.parts_path.lock() = new_parts;
        for src in to_remove {
            let _ = fs::remove_file(src);
        }
        Ok(())
    }

    fn save_dir(&self) -> PathBuf {
        self.current_base()
    }
}

/// RAM-bounded LRU piece storage for zero-disk-footprint Direct Play streaming.
pub struct MemoryStorage {
    base_dir: PathBuf,
    files: Vec<FileEntry>,
    piece_length: u64,
    total_length: u64,
    pieces: Vec<[u8; 20]>,
    piece_hashes_v2: Vec<[u8; 32]>,
    max_bytes: usize,
    used_bytes: Mutex<usize>,
    cache: Mutex<HashMap<usize, Vec<u8>>>,
    lru: Mutex<VecDeque<usize>>,
    protected_window: Mutex<Option<(usize, usize)>>,
}

impl MemoryStorage {
    pub fn new(meta: &TorrentMeta, max_mb: usize) -> Arc<Self> {
        Arc::new(Self {
            base_dir: PathBuf::from(":memory:"),
            files: meta.files.clone(),
            piece_length: meta.piece_length,
            total_length: meta.total_length,
            pieces: meta.pieces.clone(),
            piece_hashes_v2: meta.piece_hashes_v2.clone(),
            max_bytes: max_mb.max(4) * 1024 * 1024,
            used_bytes: Mutex::new(0),
            cache: Mutex::new(HashMap::new()),
            lru: Mutex::new(VecDeque::new()),
            protected_window: Mutex::new(None),
        })
    }

    pub fn has_cached_piece(&self, piece_index: usize) -> bool {
        self.cache.lock().contains_key(&piece_index)
    }

    fn piece_count(&self) -> usize {
        if !self.pieces.is_empty() {
            self.pieces.len()
        } else {
            self.piece_hashes_v2.len()
        }
    }

    fn owning_file_len(&self, index: usize) -> u64 {
        let p_start = index as u64 * self.piece_length;
        self.files
            .iter()
            .find(|f| f.length > 0 && f.offset <= p_start && p_start < f.offset + f.length)
            .map(|f| f.length)
            .unwrap_or(0)
    }
}

impl StorageBackend for MemoryStorage {
    fn set_protected_window(&self, window: Option<(usize, usize)>) {
        *self.protected_window.lock() = window;
    }

    fn write_piece(&self, piece_index: usize, data: &[u8]) -> Result<()> {
        let _ = self.write_piece_returning_evicted(piece_index, data)?;
        Ok(())
    }

    fn write_piece_returning_evicted(&self, piece_index: usize, data: &[u8]) -> Result<Vec<usize>> {
        let mut cache = self.cache.lock();
        let mut lru = self.lru.lock();
        let mut used = self.used_bytes.lock();
        let protected = *self.protected_window.lock();
        let mut evicted = Vec::new();
        if let Some(old) = cache.remove(&piece_index) {
            *used = used.saturating_sub(old.len());
            lru.retain(|&i| i != piece_index);
        }
        while *used + data.len() > self.max_bytes && !lru.is_empty() {
            let victim_pos = if let Some((ps, pe)) = protected {
                lru.iter().position(|&i| i < ps || i >= pe).unwrap_or(0)
            } else {
                0
            };
            if let Some(evict) = lru.remove(victim_pos) {
                if let Some(removed) = cache.remove(&evict) {
                    *used = used.saturating_sub(removed.len());
                    evicted.push(evict);
                }
            }
        }
        *used += data.len();
        cache.insert(piece_index, data.to_vec());
        lru.push_back(piece_index);
        Ok(evicted)
    }

    fn has_piece_present(&self, piece_index: usize) -> bool {
        self.has_cached_piece(piece_index)
    }

    fn read_piece(&self, piece_index: usize) -> Result<Vec<u8>> {
        let out = self
            .cache
            .lock()
            .get(&piece_index)
            .cloned()
            .ok_or_else(|| DriftError::NotFound(format!("piece {piece_index} evicted from RAM")))?;
        let mut lru = self.lru.lock();
        if let Some(pos) = lru.iter().position(|&i| i == piece_index) {
            lru.remove(pos);
            lru.push_back(piece_index);
        }
        Ok(out)
    }

    fn read_block(&self, piece_index: usize, begin: u32, length: u32) -> Result<Vec<u8>> {
        let data = self.read_piece(piece_index)?;
        let s = begin as usize;
        let e = s.saturating_add(length as usize);
        if e > data.len() {
            return Err(DriftError::InvalidArgument("block out of bounds".into()));
        }
        Ok(data[s..e].to_vec())
    }

    fn read_file_range(&self, file_index: usize, offset: u64, len: u64) -> Result<Vec<u8>> {
        let entry = self
            .files
            .get(file_index)
            .ok_or_else(|| DriftError::InvalidArgument("invalid file index".into()))?;
        if offset >= entry.length || len == 0 {
            return Ok(Vec::new());
        }
        let abs_start = entry.offset + offset;
        let to_read = len.min(entry.length - offset) as usize;
        let mut out = Vec::with_capacity(to_read);
        let mut cur = abs_start;
        let end = abs_start + to_read as u64;
        let mut touched = Vec::new();
        {
            let cache = self.cache.lock();
            while cur < end {
                let p_idx = (cur / self.piece_length) as usize;
                let p_off = (cur % self.piece_length) as usize;
                let piece = cache
                    .get(&p_idx)
                    .ok_or_else(|| DriftError::NotFound("piece not buffered in RAM".into()))?;
                let avail = piece.len().saturating_sub(p_off).min((end - cur) as usize);
                if avail == 0 {
                    break;
                }
                out.extend_from_slice(&piece[p_off..p_off + avail]);
                if touched.last().copied() != Some(p_idx) {
                    touched.push(p_idx);
                }
                cur += avail as u64;
            }
        }
        if !touched.is_empty() {
            let mut lru = self.lru.lock();
            for p_idx in touched {
                if let Some(pos) = lru.iter().position(|&i| i == p_idx) {
                    lru.remove(pos);
                    lru.push_back(p_idx);
                }
            }
        }
        Ok(out)
    }

    fn verify_piece(&self, piece_index: usize) -> Result<bool> {
        let Ok(data) = self.read_piece(piece_index) else {
            return Ok(false);
        };
        if let Some(exp) = self.pieces.get(piece_index) {
            return Ok(&sha1_bytes(&data) == exp);
        }
        if let Some(exp2) = self.piece_hashes_v2.get(piece_index) {
            let flen = self.owning_file_len(piece_index);
            return Ok(&v2_piece_hash(&data, self.piece_length, flen) == exp2);
        }
        Ok(false)
    }

    fn verify_all(&self) -> Vec<bool> {
        (0..self.piece_count())
            .map(|i| self.verify_piece(i).unwrap_or(false))
            .collect()
    }

    fn update_priorities(&self, _priorities: &[FilePriority]) {}

    fn delete_files(&self) -> Result<()> {
        self.cache.lock().clear();
        self.lru.lock().clear();
        *self.used_bytes.lock() = 0;
        Ok(())
    }

    fn save_dir(&self) -> PathBuf {
        let _ = self.total_length;
        self.base_dir.clone()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metainfo::{create_torrent, CreateTorrentOptions};

    #[test]
    fn skips_unselected_file_uses_binary_parts_and_moves_safely() {
        let src_tmp = tempfile::tempdir().unwrap();
        let dst_tmp = tempfile::tempdir().unwrap();
        let move_tmp = tempfile::tempdir().unwrap();
        let bundle = src_tmp.path().join("demo");
        fs::create_dir_all(&bundle).unwrap();
        let data_a = vec![0x11u8; 10_000];
        let data_b = vec![0x22u8; 12_000];
        fs::write(bundle.join("a.bin"), &data_a).unwrap();
        fs::write(bundle.join("b.bin"), &data_b).unwrap();
        // Unrelated file in destination root must survive delete_files().
        fs::write(dst_tmp.path().join("keep_me.txt"), b"safe").unwrap();

        let (_tbytes, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 16_384,
                trackers: vec![],
                comment: None,
                is_private: false,
                name_override: None,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();

        let storage = PosixStorage::new(
            dst_tmp.path().to_path_buf(),
            &meta,
            vec![FilePriority::Normal, FilePriority::Skip],
        )
        .unwrap();

        let mut full = data_a.clone();
        full.extend_from_slice(&data_b);
        storage.write_piece(0, &full[..16_384]).unwrap();
        storage.write_piece(1, &full[16_384..]).unwrap();

        assert!(storage.verify_piece(0).unwrap());
        assert!(storage.verify_piece(1).unwrap());
        assert!(dst_tmp.path().join("demo/a.bin").exists());
        assert!(!dst_tmp.path().join("demo/b.bin").exists());
        assert_eq!(storage.read_file_range(0, 0, 10_000).unwrap(), data_a);

        // Move storage and verify read + safe delete.
        storage.move_storage(move_tmp.path().to_path_buf()).unwrap();
        assert!(move_tmp.path().join("demo/a.bin").exists());
        assert_eq!(storage.read_file_range(0, 0, 10_000).unwrap(), data_a);
        storage.delete_files().unwrap();
        assert!(!move_tmp.path().join("demo/a.bin").exists());
        assert!(dst_tmp.path().join("keep_me.txt").exists());
    }
}
