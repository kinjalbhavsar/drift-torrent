use crate::error::{DriftError, Result};
use crate::metainfo::{sha1_bytes, FileEntry, FilePriority, TorrentMeta};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;

/// Pluggable storage backend trait (POSIX direct I/O on Android, zero mmap for exFAT safety).
pub trait StorageBackend: Send + Sync {
    fn write_piece(&self, piece_index: usize, data: &[u8]) -> Result<()>;
    fn read_piece(&self, piece_index: usize) -> Result<Vec<u8>>;
    fn read_block(&self, piece_index: usize, begin: u32, length: u32) -> Result<Vec<u8>>;
    fn read_file_range(&self, file_index: usize, offset: u64, len: u64) -> Result<Vec<u8>>;
    fn verify_piece(&self, piece_index: usize) -> Result<bool>;
    fn verify_all(&self) -> Vec<bool>;
    fn update_priorities(&self, priorities: &[FilePriority]);
    fn delete_files(&self) -> Result<()>;
    fn save_dir(&self) -> &Path;
}

/// Safe POSIX random-access storage using `pread`/`pwrite` (`FileExt::read_at`/`write_at`).
/// Skipped files are NEVER created on disk; shared boundary bytes live in a hidden `.drift.parts` file.
pub struct PosixStorage {
    base_dir: PathBuf,
    files: Vec<FileEntry>,
    piece_length: u64,
    total_length: u64,
    pieces: Vec<[u8; 20]>,
    priorities: Mutex<Vec<FilePriority>>,
    /// Sidecar buffer for boundary slices belonging to `Skip`-priority files.
    parts_path: PathBuf,
    parts_data: Mutex<HashMap<(usize, usize), Vec<u8>>>, // (piece_idx, file_idx) -> bytes
    info_hash_hex: String,
    is_multi_file: bool,
    root_name: String,
}

impl PosixStorage {
    pub fn new(base_dir: PathBuf, meta: &TorrentMeta, priorities: Vec<FilePriority>) -> Result<Arc<Self>> {
        fs::create_dir_all(&base_dir)?;
        let canonical_base = base_dir.canonicalize().unwrap_or_else(|_| base_dir.clone());
        let info_hash_hex = meta.info_hash_hex();
        let parts_path = canonical_base.join(format!(".drift.{}.parts", &info_hash_hex[..12]));
        let mut loaded_parts = HashMap::new();
        if parts_path.exists() {
            if let Ok(bytes) = fs::read(&parts_path) {
                if let Ok(map) = serde_json::from_slice::<HashMap<String, Vec<u8>>>(&bytes) {
                    for (k, v) in map {
                        if let Some((ps, fs_)) = k.split_once(':') {
                            if let (Ok(pi), Ok(fi)) = (ps.parse::<usize>(), fs_.parse::<usize>()) {
                                loaded_parts.insert((pi, fi), v);
                            }
                        }
                    }
                }
            }
        }

        let mut prios = priorities;
        if prios.len() != meta.files.len() {
            prios = vec![FilePriority::Normal; meta.files.len()];
        }

        Ok(Arc::new(Self {
            base_dir: canonical_base,
            files: meta.files.clone(),
            piece_length: meta.piece_length,
            total_length: meta.total_length,
            pieces: meta.pieces.clone(),
            priorities: Mutex::new(prios),
            parts_path,
            parts_data: Mutex::new(loaded_parts),
            info_hash_hex,
            is_multi_file: meta.is_multi_file,
            root_name: meta.name.clone(),
        }))
    }

    fn resolve_file_path(&self, entry: &FileEntry) -> Result<PathBuf> {
        let joined = self.base_dir.join(&entry.path);
        // Defense in depth: reject any component that could escape base_dir.
        if !joined.starts_with(&self.base_dir) {
            return Err(DriftError::PathTraversal(format!(
                "resolved path escaped save directory: {}",
                entry.relative_path
            )));
        }
        Ok(joined)
    }

    fn piece_size(&self, index: usize) -> u64 {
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

    fn open_for_write(&self, path: &Path) -> Result<File> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        Ok(OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .open(path)?)
    }

    fn persist_parts(&self) {
        let guard = self.parts_data.lock();
        if guard.is_empty() {
            let _ = fs::remove_file(&self.parts_path);
            return;
        }
        let map: HashMap<String, Vec<u8>> = guard
            .iter()
            .map(|((p, f), data)| (format!("{p}:{f}"), data.clone()))
            .collect();
        if let Ok(bytes) = serde_json::to_vec(&map) {
            let tmp = self.parts_path.with_extension("parts.tmp");
            if fs::write(&tmp, &bytes).is_ok() {
                let _ = fs::rename(&tmp, &self.parts_path);
            }
        }
    }

    pub fn flush_materialized_from_parts(&self, file_index: usize) {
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
                if let Ok(file) = self.open_for_write(&path) {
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

impl StorageBackend for PosixStorage {
    fn write_piece(&self, piece_index: usize, data: &[u8]) -> Result<()> {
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
                let file = self.open_for_write(&path)?;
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
                let file = File::open(&path)?;
                let mut tmp = vec![0u8; span_len];
                let mut filled = 0;
                while filled < span_len {
                    let n = file.read_at(&mut tmp[filled..], file_offset + filled as u64)?;
                    if n == 0 {
                        break;
                    }
                    filled += n;
                }
                out[buf_offset..buf_offset + filled].copy_from_slice(&tmp[..filled]);
            } else if let Some(part) = parts.get(&(piece_index, f_idx)) {
                let p_start = piece_index as u64 * self.piece_length;
                let entry_start = p_start.max(self.files[f_idx].offset);
                let rel_in_part = (self.files[f_idx].offset + file_offset).saturating_sub(entry_start) as usize;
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
        let entry = self
            .files
            .get(file_index)
            .ok_or_else(|| DriftError::InvalidArgument("invalid file index".into()))?;
        if offset >= entry.length || len == 0 {
            return Ok(Vec::new());
        }
        let to_read = len.min(entry.length - offset) as usize;
        let path = self.resolve_file_path(entry)?;
        let file = File::open(&path)?;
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
        let Some(expected) = self.pieces.get(piece_index) else {
            return Ok(false);
        };
        let Ok(data) = self.read_piece(piece_index) else {
            return Ok(false);
        };
        Ok(&sha1_bytes(&data) == expected)
    }

    fn verify_all(&self) -> Vec<bool> {
        (0..self.pieces.len())
            .map(|i| self.verify_piece(i).unwrap_or(false))
            .collect()
    }

    fn update_priorities(&self, priorities: &[FilePriority]) {
        let mut guard = self.priorities.lock();
        let old = guard.clone();
        if priorities.len() == guard.len() {
            *guard = priorities.to_vec();
        }
        drop(guard);
        // Materialize any previously skipped boundary bytes if a file was unskipped.
        for (idx, new_p) in priorities.iter().enumerate() {
            if *new_p != FilePriority::Skip
                && old.get(idx).copied().unwrap_or(FilePriority::Normal) == FilePriority::Skip
            {
                self.flush_materialized_from_parts(idx);
            }
        }
    }

    fn delete_files(&self) -> Result<()> {
        for f in &self.files {
            if let Ok(path) = self.resolve_file_path(f) {
                let _ = fs::remove_file(path);
            }
        }
        if self.is_multi_file {
            let root = self.base_dir.join(&self.root_name);
            if root.starts_with(&self.base_dir) {
                let _ = fs::remove_dir_all(root);
            }
        }
        let _ = fs::remove_file(&self.parts_path);
        let _ = self.info_hash_hex;
        Ok(())
    }

    fn save_dir(&self) -> &Path {
        &self.base_dir
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metainfo::{create_torrent, CreateTorrentOptions};

    #[test]
    fn skips_unselected_file_while_verifying_boundary_piece() {
        let src_tmp = tempfile::tempdir().unwrap();
        let dst_tmp = tempfile::tempdir().unwrap();
        let bundle = src_tmp.path().join("demo");
        fs::create_dir_all(&bundle).unwrap();
        let data_a = vec![0x11u8; 10_000];
        let data_b = vec![0x22u8; 12_000];
        fs::write(bundle.join("a.bin"), &data_a).unwrap();
        fs::write(bundle.join("b.bin"), &data_b).unwrap();

        let (_tbytes, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 16_384,
                trackers: vec![],
                comment: None,
                is_private: false,
                name_override: None,
            },
            |_| {},
        )
        .unwrap();

        // Skip b.bin (index 1); download only a.bin (index 0).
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
    }
}
