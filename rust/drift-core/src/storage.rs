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

pub type MoveCommitFn = Box<dyn FnOnce(&Path) -> Result<()> + Send>;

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
    fn update_priorities(&self, priorities: &[FilePriority]) -> Result<()>;
    fn update_priorities_until(
        &self,
        priorities: &[FilePriority],
        _deadline: Option<std::time::Instant>,
    ) -> Result<()> {
        self.update_priorities(priorities)
    }
    fn delete_files(&self) -> Result<()>;
    fn move_storage_with_commit(
        &self,
        new_base_dir: PathBuf,
        on_committed: MoveCommitFn,
    ) -> Result<()> {
        let _ = (new_base_dir, on_committed);
        Err(DriftError::InvalidArgument(
            "move not supported for RAM storage".into(),
        ))
    }
    fn move_storage(&self, new_base_dir: PathBuf) -> Result<()> {
        self.move_storage_with_commit(new_base_dir, Box::new(|_| Ok(())))
    }
    fn set_protected_window(&self, _window: Option<(usize, usize)>) {}
    fn materialize_zero_length_files(&self) -> Result<()> {
        Ok(())
    }
    fn prune_missing_have_bits(&self, _have: &mut [bool]) {}
    fn mark_removed(&self) {}
    fn save_dir(&self) -> PathBuf;
}

const MAX_PARTS_FILE_BYTES: u64 = 256 * 1024 * 1024;
const MAX_SINGLE_PART_BYTES: u32 = 64 * 1024 * 1024;

struct RawFdGuard(libc::c_int);

impl Drop for RawFdGuard {
    fn drop(&mut self) {
        if self.0 >= 0 {
            unsafe {
                libc::close(self.0);
            }
        }
    }
}

fn cstring_from_os(s: &std::ffi::OsStr) -> Result<std::ffi::CString> {
    use std::os::unix::ffi::OsStrExt;
    std::ffi::CString::new(s.as_bytes())
        .map_err(|_| DriftError::PathTraversal("path component contains NUL byte".into()))
}

fn retry_eintr<F: FnMut() -> libc::c_int>(mut f: F) -> libc::c_int {
    loop {
        let rc = f();
        if rc < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
            continue;
        }
        return rc;
    }
}

fn split_rel_components(rel: &Path) -> Result<(Vec<&std::ffi::OsStr>, &std::ffi::OsStr)> {
    use std::path::Component;
    let mut normals: Vec<&std::ffi::OsStr> = Vec::new();
    for comp in rel.components() {
        match comp {
            Component::Normal(seg) => normals.push(seg),
            Component::CurDir => {}
            _ => {
                return Err(DriftError::PathTraversal(
                    "invalid path component in storage path".into(),
                ));
            }
        }
    }
    let Some((file_name, parent_segs)) = normals.split_last() else {
        return Err(DriftError::PathTraversal(
            "empty storage relative path".into(),
        ));
    };
    Ok((parent_segs.to_vec(), *file_name))
}

fn open_dir_chain_no_follow(
    base: &Path,
    parent_segs: &[&std::ffi::OsStr],
    create: bool,
) -> Result<RawFdGuard> {
    let base_c = cstring_from_os(base.as_os_str())?;
    let mut dir_fd = retry_eintr(|| unsafe {
        libc::open(
            base_c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    });
    if dir_fd < 0 {
        let err = std::io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::ELOOP) {
            return Err(DriftError::PathTraversal(
                "symlink base directory rejected".into(),
            ));
        }
        return Err(err.into());
    }
    let mut dir_guard = RawFdGuard(dir_fd);

    for seg in parent_segs {
        let seg_c = cstring_from_os(seg)?;
        if create {
            let mk = retry_eintr(|| unsafe { libc::mkdirat(dir_guard.0, seg_c.as_ptr(), 0o755) });
            if mk < 0 {
                let err = std::io::Error::last_os_error();
                if err.raw_os_error() != Some(libc::EEXIST) {
                    return Err(err.into());
                }
            }
        }
        dir_fd = retry_eintr(|| unsafe {
            libc::openat(
                dir_guard.0,
                seg_c.as_ptr(),
                libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            )
        });
        if dir_fd < 0 {
            let err = std::io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::ELOOP) || err.raw_os_error() == Some(libc::ENOTDIR)
            {
                return Err(DriftError::PathTraversal(
                    "symlink or non-directory component rejected inside storage directory".into(),
                ));
            }
            return Err(err.into());
        }
        dir_guard = RawFdGuard(dir_fd);
    }
    Ok(dir_guard)
}

fn fsync_dir_best_effort(base: &Path, rel_dir: &Path) {
    let segs: Vec<&std::ffi::OsStr> = rel_dir
        .components()
        .filter_map(|c| match c {
            std::path::Component::Normal(s) => Some(s),
            std::path::Component::CurDir => None,
            _ => None,
        })
        .collect();
    let Ok(dir_fd) = open_dir_chain_no_follow(base, &segs, false) else {
        return;
    };
    let rc = retry_eintr(|| unsafe { libc::fsync(dir_fd.0) });
    if rc < 0 {
        let err = std::io::Error::last_os_error();
        if !matches!(
            err.raw_os_error(),
            Some(libc::EINVAL) | Some(libc::EROFS) | Some(libc::EPERM) | Some(libc::EACCES)
        ) {
            log::warn!("parent dir fsync failed for {}: {err}", rel_dir.display());
        }
    }
}

fn unlink_file_under_base(base: &Path, rel: &Path) -> Result<()> {
    let (parent_segs, file_name) = split_rel_components(rel)?;
    let dir_guard = open_dir_chain_no_follow(base, &parent_segs, false)?;
    let file_c = cstring_from_os(file_name)?;
    let rc = retry_eintr(|| unsafe { libc::unlinkat(dir_guard.0, file_c.as_ptr(), 0) });
    if rc < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    Ok(())
}

fn rmdir_under_base(base: &Path, rel_dir: &Path) -> Result<()> {
    let (parent_segs, dir_name) = split_rel_components(rel_dir)?;
    let dir_guard = open_dir_chain_no_follow(base, &parent_segs, false)?;
    let dir_c = cstring_from_os(dir_name)?;
    let rc = retry_eintr(|| unsafe {
        libc::unlinkat(dir_guard.0, dir_c.as_ptr(), libc::AT_REMOVEDIR)
    });
    if rc < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    Ok(())
}

fn copy_or_link_file_at(
    src_dir_fd: libc::c_int,
    src_name: &std::ffi::CString,
    dst_dir_fd: libc::c_int,
    dst_name: &std::ffi::CString,
    direct_only: &mut bool,
) -> Result<()> {
    use std::os::unix::io::FromRawFd;

    let mut st_dst: libc::stat = unsafe { std::mem::zeroed() };
    if retry_eintr(|| unsafe {
        libc::fstatat(
            dst_dir_fd,
            dst_name.as_ptr(),
            &mut st_dst,
            libc::AT_SYMLINK_NOFOLLOW,
        )
    }) == 0
    {
        return Err(DriftError::InvalidArgument(format!(
            "destination file already exists: {}",
            dst_name.to_string_lossy()
        )));
    }

    let src_fd = retry_eintr(|| unsafe {
        libc::openat(
            src_dir_fd,
            src_name.as_ptr(),
            libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK,
        )
    });
    if src_fd < 0 {
        let err = std::io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::ELOOP) {
            return Err(DriftError::PathTraversal(
                "symlink source rejected inside storage directory".into(),
            ));
        }
        return Err(err.into());
    }
    let src_guard = RawFdGuard(src_fd);
    let mut st_src: libc::stat = unsafe { std::mem::zeroed() };
    if retry_eintr(|| unsafe { libc::fstat(src_guard.0, &mut st_src) }) < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    #[allow(clippy::unnecessary_cast)]
    if (st_src.st_mode as u32 & libc::S_IFMT as u32) != libc::S_IFREG as u32 {
        return Err(DriftError::PathTraversal(
            "non-regular source file rejected inside storage directory".into(),
        ));
    }
    let cur_fl = unsafe { libc::fcntl(src_guard.0, libc::F_GETFL) };
    if cur_fl >= 0 && (cur_fl & libc::O_NONBLOCK) != 0 {
        unsafe {
            libc::fcntl(src_guard.0, libc::F_SETFL, cur_fl & !libc::O_NONBLOCK);
        }
    }

    if !*direct_only {
        let lk = retry_eintr(|| unsafe {
            libc::linkat(src_dir_fd, src_name.as_ptr(), dst_dir_fd, dst_name.as_ptr(), 0)
        });
        if lk == 0 {
            return Ok(());
        }
        let err = std::io::Error::last_os_error();
        if !is_link_unsupported_err(&err) {
            return Err(err.into());
        }
    }

    let raw_src = src_guard.0;
    std::mem::forget(src_guard);
    let mut src_file = unsafe { File::from_raw_fd(raw_src) };

    let copy_direct_at = |src_f: &mut File| -> Result<()> {
        let dst_fd = retry_eintr(|| unsafe {
            libc::openat(
                dst_dir_fd,
                dst_name.as_ptr(),
                libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                0o644,
            )
        });
        if dst_fd < 0 {
            return Err(std::io::Error::last_os_error().into());
        }
        let mut dst_file = unsafe { File::from_raw_fd(dst_fd) };
        let res = (|| -> std::io::Result<()> {
            std::io::copy(src_f, &mut dst_file)?;
            dst_file.sync_all()?;
            Ok(())
        })();
        drop(dst_file);
        if let Err(e) = res {
            retry_eintr(|| unsafe { libc::unlinkat(dst_dir_fd, dst_name.as_ptr(), 0) });
            return Err(e.into());
        }
        Ok(())
    };

    if *direct_only {
        return copy_direct_at(&mut src_file);
    }

    let tmp_name = std::ffi::CString::new(format!(
        ".drift_mv_{}_{}.tmp",
        std::process::id(),
        rand::random::<u64>()
    ))
    .map_err(|_| DriftError::PathTraversal("invalid temp filename".into()))?;
    let tmp_fd = retry_eintr(|| unsafe {
        libc::openat(
            dst_dir_fd,
            tmp_name.as_ptr(),
            libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            0o644,
        )
    });
    if tmp_fd < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    let mut tmp_file = unsafe { File::from_raw_fd(tmp_fd) };
    let res = (|| -> std::io::Result<()> {
        std::io::copy(&mut src_file, &mut tmp_file)?;
        tmp_file.sync_all()?;
        Ok(())
    })();
    drop(tmp_file);
    if let Err(e) = res {
        retry_eintr(|| unsafe { libc::unlinkat(dst_dir_fd, tmp_name.as_ptr(), 0) });
        return Err(e.into());
    }

    let lk = retry_eintr(|| unsafe {
        libc::linkat(dst_dir_fd, tmp_name.as_ptr(), dst_dir_fd, dst_name.as_ptr(), 0)
    });
    if lk == 0 {
        retry_eintr(|| unsafe { libc::unlinkat(dst_dir_fd, tmp_name.as_ptr(), 0) });
        return Ok(());
    }
    let err = std::io::Error::last_os_error();
    retry_eintr(|| unsafe { libc::unlinkat(dst_dir_fd, tmp_name.as_ptr(), 0) });
    if is_link_unsupported_err(&err) {
        use std::io::Seek;
        *direct_only = true;
        src_file.seek(std::io::SeekFrom::Start(0))?;
        return copy_direct_at(&mut src_file);
    }
    Err(err.into())
}

/// Open a relative path beneath `base` using `openat`/`mkdirat` with `O_NOFOLLOW | O_CLOEXEC`
/// on every path component plus `O_NONBLOCK` + `S_ISREG` to eliminate symlink-swap TOCTOU and FIFO hangs.
fn open_file_no_follow(base: &Path, rel: &Path, writable: bool) -> Result<File> {
    use std::os::unix::io::FromRawFd;

    let (parent_segs, file_name) = split_rel_components(rel)?;
    let dir_guard = open_dir_chain_no_follow(base, &parent_segs, writable)?;
    let file_c = cstring_from_os(file_name)?;
    let flags = if writable {
        libc::O_RDWR | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK
    } else {
        libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK
    };
    let fd = retry_eintr(|| unsafe { libc::openat(dir_guard.0, file_c.as_ptr(), flags, 0o644) });
    if fd < 0 {
        let err = std::io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::ELOOP) {
            return Err(DriftError::PathTraversal(
                "symlink target rejected inside storage directory".into(),
            ));
        }
        return Err(err.into());
    }
    let fd_guard = RawFdGuard(fd);
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if retry_eintr(|| unsafe { libc::fstat(fd_guard.0, &mut st) }) < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    #[allow(clippy::unnecessary_cast)]
    if (st.st_mode as u32 & libc::S_IFMT as u32) != libc::S_IFREG as u32 {
        return Err(DriftError::PathTraversal(
            "non-regular file (FIFO/device/dir) rejected inside storage directory".into(),
        ));
    }
    // Clear O_NONBLOCK after verifying S_ISREG.
    let cur_fl = unsafe { libc::fcntl(fd_guard.0, libc::F_GETFL) };
    if cur_fl >= 0 && (cur_fl & libc::O_NONBLOCK) != 0 {
        unsafe {
            libc::fcntl(fd_guard.0, libc::F_SETFL, cur_fl & !libc::O_NONBLOCK);
        }
    }
    let raw = fd_guard.0;
    std::mem::forget(fd_guard);
    Ok(unsafe { File::from_raw_fd(raw) })
}

struct FdCache {
    entries: HashMap<PathBuf, (Arc<File>, bool)>,
    order: VecDeque<PathBuf>,
}

impl FdCache {
    fn new() -> Self {
        Self {
            entries: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn get_or_open(&mut self, base: &Path, rel: &Path, writable: bool) -> Result<Arc<File>> {
        let key = base.join(rel);
        if let Some((f, cached_writable)) = self.entries.get(&key).cloned() {
            if !writable || cached_writable {
                self.touch(&key);
                return Ok(f);
            }
            // Upgrade cached O_RDONLY descriptor to O_RDWR to prevent EBADF on writes.
            self.entries.remove(&key);
            self.order.retain(|p| p != &key);
        }
        let file = open_file_no_follow(base, rel, writable)?;
        let arc = Arc::new(file);
        if self.entries.len() >= FD_CACHE_CAP {
            if let Some(evict) = self.order.pop_front() {
                self.entries.remove(&evict);
            }
        }
        self.entries.insert(key.clone(), (arc.clone(), writable));
        self.order.push_back(key);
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
/// Skipped files are NEVER created on disk; boundary slices live in a compact binary `.parts` sidecar.
pub struct PosixStorage {
    io_lock: parking_lot::RwLock<()>,
    base_dir: Mutex<PathBuf>,
    files: Vec<FileEntry>,
    piece_length: u64,
    total_length: u64,
    pieces: Arc<Vec<[u8; 20]>>,
    piece_hashes_v2: Arc<Vec<[u8; 32]>>,
    priorities: Mutex<Vec<FilePriority>>,
    parts_path: Mutex<PathBuf>,
    parts_in_state_dir: bool,
    parts_write_lock: Mutex<()>,
    parts_data: Mutex<HashMap<(usize, usize), Vec<u8>>>,
    fd_cache: Mutex<FdCache>,
    info_hash_hex: String,
    is_multi_file: bool,
    removed: std::sync::atomic::AtomicBool,
}

impl PosixStorage {
    pub fn new(
        base_dir: PathBuf,
        meta: &TorrentMeta,
        priorities: Vec<FilePriority>,
    ) -> Result<Arc<Self>> {
        Self::new_with_parts_dir(base_dir, meta, priorities, None)
    }

    pub fn new_with_parts_dir(
        base_dir: PathBuf,
        meta: &TorrentMeta,
        priorities: Vec<FilePriority>,
        parts_dir: Option<PathBuf>,
    ) -> Result<Arc<Self>> {
        fs::create_dir_all(&base_dir)?;
        let canonical_base = base_dir.canonicalize().unwrap_or_else(|_| base_dir.clone());
        let info_hash_hex = meta.info_hash_hex();
        let legacy_parts_path = canonical_base.join(format!(".drift.{}.parts", &info_hash_hex[..12]));
        let (mut parts_path, mut parts_in_state_dir) = if let Some(dir) = parts_dir {
            fs::create_dir_all(&dir)?;
            let canon_parts_dir = dir.canonicalize().unwrap_or(dir);
            (canon_parts_dir.join(format!("{info_hash_hex}.parts")), true)
        } else {
            (legacy_parts_path.clone(), false)
        };
        let loaded_parts = if parts_path.exists() {
            load_parts_file(&parts_path)
        } else if parts_in_state_dir && legacy_parts_path.exists() {
            let migrated = load_parts_file(&legacy_parts_path);
            if !migrated.is_empty() {
                let mut direct_only = false;
                let copy_res = (|| -> Result<()> {
                    let src_parent = legacy_parts_path
                        .parent()
                        .ok_or_else(|| DriftError::InvalidArgument("legacy parts has no parent".into()))?;
                    let src_name = legacy_parts_path
                        .file_name()
                        .ok_or_else(|| DriftError::InvalidArgument("legacy parts has no name".into()))?;
                    let dst_parent = parts_path
                        .parent()
                        .ok_or_else(|| DriftError::InvalidArgument("parts path has no parent".into()))?;
                    let dst_name = parts_path
                        .file_name()
                        .ok_or_else(|| DriftError::InvalidArgument("parts path has no name".into()))?;
                    let src_dir = open_dir_chain_no_follow(src_parent, &[], false)?;
                    let dst_dir = open_dir_chain_no_follow(dst_parent, &[], false)?;
                    let src_c = cstring_from_os(src_name)?;
                    let dst_c = cstring_from_os(dst_name)?;
                    copy_or_link_file_at(src_dir.0, &src_c, dst_dir.0, &dst_c, &mut direct_only)?;
                    let _ = unlink_file_under_base(src_parent, Path::new(src_name));
                    Ok(())
                })();
                if copy_res.is_err() {
                    // Keep the existing legacy file authoritative if migration copy failed.
                    parts_path = legacy_parts_path.clone();
                    parts_in_state_dir = false;
                }
            }
            migrated
        } else {
            HashMap::new()
        };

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
            pieces: Arc::clone(&meta.pieces),
            piece_hashes_v2: Arc::clone(&meta.piece_hashes_v2),
            priorities: Mutex::new(prios),
            parts_path: Mutex::new(parts_path),
            parts_in_state_dir,
            parts_write_lock: Mutex::new(()),
            parts_data: Mutex::new(loaded_parts),
            fd_cache: Mutex::new(FdCache::new()),
            info_hash_hex,
            is_multi_file: meta.is_multi_file,
            removed: std::sync::atomic::AtomicBool::new(false),
        }))
    }

    fn current_base(&self) -> PathBuf {
        self.base_dir.lock().clone()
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

    fn estimated_parts_file_bytes(parts: &HashMap<(usize, usize), Vec<u8>>) -> u64 {
        let mut total = 8u64;
        for data in parts.values() {
            total = total.saturating_add(12).saturating_add(data.len() as u64);
        }
        total
    }

    fn persist_parts(&self) -> Result<()> {
        let _pw = self.parts_write_lock.lock();
        if self.removed.load(std::sync::atomic::Ordering::Acquire) {
            return Err(DriftError::InvalidArgument("storage removed".into()));
        }
        let path = self.parts_path.lock().clone();
        let guard = self.parts_data.lock();
        if guard.is_empty() {
            match fs::remove_file(&path) {
                Ok(()) => return Ok(()),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
                Err(e) => return Err(e.into()),
            }
        }
        let est_bytes = Self::estimated_parts_file_bytes(&guard);
        if est_bytes > MAX_PARTS_FILE_BYTES {
            return Err(DriftError::InvalidArgument(
                "parts sidecar exceeds 256 MiB limit".into(),
            ));
        }
        let mut buf = Vec::with_capacity(est_bytes as usize);
        buf.extend_from_slice(PARTS_MAGIC);
        buf.extend_from_slice(&(guard.len() as u32).to_le_bytes());
        for (&(p, f), data) in guard.iter() {
            if data.len() > MAX_SINGLE_PART_BYTES as usize {
                return Err(DriftError::InvalidArgument(format!(
                    "part slice ({} bytes) exceeds max allowed size ({MAX_SINGLE_PART_BYTES})",
                    data.len()
                )));
            }
            buf.extend_from_slice(&(p as u32).to_le_bytes());
            buf.extend_from_slice(&(f as u32).to_le_bytes());
            buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
            buf.extend_from_slice(data);
        }
        drop(guard);
        let tmp = path.with_extension(format!("parts.{}.tmp", rand::random::<u32>()));
        let write_res = (|| -> std::io::Result<()> {
            use std::io::Write;
            let mut f = OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&tmp)?;
            f.write_all(&buf)?;
            f.sync_all()?;
            drop(f);
            fs::rename(&tmp, &path)?;
            Ok(())
        })();
        if let Err(e) = write_res {
            let _ = fs::remove_file(&tmp);
            return Err(e.into());
        }
        Ok(())
    }

}

fn is_link_unsupported_err(e: &std::io::Error) -> bool {
    matches!(
        e.raw_os_error(),
        Some(libc::EXDEV)
            | Some(libc::EPERM)
            | Some(libc::EACCES)
            | Some(libc::EOPNOTSUPP)
            | Some(libc::ENOSYS)
            | Some(libc::EMLINK)
    )
}

fn load_parts_file(path: &Path) -> HashMap<(usize, usize), Vec<u8>> {
    use std::io::{BufReader, Read};
    let mut out = HashMap::new();
    let Ok(meta) = fs::metadata(path) else {
        return out;
    };
    if meta.len() > MAX_PARTS_FILE_BYTES {
        return out;
    }
    let Ok(file) = File::open(path) else {
        return out;
    };
    let mut reader = BufReader::new(file);
    let mut hdr = [0u8; 8];
    if reader.read_exact(&mut hdr).is_err() {
        return out;
    }
    if &hdr[0..4] == PARTS_MAGIC {
        let count = u32::from_le_bytes(hdr[4..8].try_into().unwrap()) as usize;
        let max_possible = (meta.len().saturating_sub(8) / 12) as usize;
        if count > max_possible {
            return out;
        }
        let mut entry_hdr = [0u8; 12];
        for _ in 0..count {
            if reader.read_exact(&mut entry_hdr).is_err() {
                break;
            }
            let p = u32::from_le_bytes(entry_hdr[0..4].try_into().unwrap()) as usize;
            let f = u32::from_le_bytes(entry_hdr[4..8].try_into().unwrap()) as usize;
            let len = u32::from_le_bytes(entry_hdr[8..12].try_into().unwrap());
            if len > MAX_SINGLE_PART_BYTES || (len as u64) > MAX_PARTS_FILE_BYTES {
                break;
            }
            let mut data = vec![0u8; len as usize];
            if reader.read_exact(&mut data).is_err() {
                break;
            }
            out.insert((p, f), data);
        }
        return out;
    }
    // Backward compatibility with legacy v0.1 JSON sidecar (capped at 64 MiB).
    if meta.len() <= 64 * 1024 * 1024 {
        let mut bytes = hdr.to_vec();
        if reader.read_to_end(&mut bytes).is_ok() {
            if let Ok(map) = serde_json::from_slice::<HashMap<String, Vec<u8>>>(&bytes) {
                for (k, v) in map {
                    if let Some((ps, fs_)) = k.split_once(':') {
                        if let (Ok(pi), Ok(fi)) = (ps.parse::<usize>(), fs_.parse::<usize>()) {
                            out.insert((pi, fi), v);
                        }
                    }
                }
            }
        }
    }
    out
}

fn probe_hard_link_supported(dir: &Path) -> bool {
    let Ok(dir_guard) = open_dir_chain_no_follow(dir, &[], false) else {
        return true;
    };
    let id: u64 = rand::random();
    let Ok(a_c) = std::ffi::CString::new(format!(".drift_lk_a_{}_{}.tmp", std::process::id(), id))
    else {
        return true;
    };
    let Ok(b_c) = std::ffi::CString::new(format!(".drift_lk_b_{}_{}.tmp", std::process::id(), id))
    else {
        return true;
    };
    let fd = retry_eintr(|| unsafe {
        libc::openat(
            dir_guard.0,
            a_c.as_ptr(),
            libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            0o644,
        )
    });
    if fd < 0 {
        return true;
    }
    let _fg = RawFdGuard(fd);
    let lk = retry_eintr(|| unsafe {
        libc::linkat(dir_guard.0, a_c.as_ptr(), dir_guard.0, b_c.as_ptr(), 0)
    });
    let supported = if lk == 0 {
        true
    } else {
        !is_link_unsupported_err(&std::io::Error::last_os_error())
    };
    retry_eintr(|| unsafe { libc::unlinkat(dir_guard.0, a_c.as_ptr(), 0) });
    retry_eintr(|| unsafe { libc::unlinkat(dir_guard.0, b_c.as_ptr(), 0) });
    supported
}

impl StorageBackend for PosixStorage {
    fn write_piece(&self, piece_index: usize, data: &[u8]) -> Result<()> {
        let _io = self.io_lock.read();
        if self.removed.load(std::sync::atomic::Ordering::Acquire) {
            return Err(DriftError::InvalidArgument("storage removed".into()));
        }
        let expected_len = self.piece_size(piece_index) as usize;
        if data.len() != expected_len {
            return Err(DriftError::InvalidArgument(format!(
                "piece {piece_index} size mismatch: got {}, expected {expected_len}",
                data.len()
            )));
        }
        let start = piece_index as u64 * self.piece_length;
        let spans = self.spans_for_range(start, expected_len as u64);
        let base = self.current_base();
        let prios = self.priorities.lock();
        let mut parts = self.parts_data.lock();
        let mut touched_parts = false;
        type PartBackup = ((usize, usize), Option<Vec<u8>>);
        let mut rollback: Vec<PartBackup> = Vec::new();
        let mut est_bytes = Self::estimated_parts_file_bytes(&parts);

        let span_res: Result<()> = (|| {
            for (f_idx, file_offset, buf_offset, span_len) in spans {
                let entry = &self.files[f_idx];
                if entry.is_padding {
                    continue;
                }
                let slice = &data[buf_offset..buf_offset + span_len];
                let prio = prios.get(f_idx).copied().unwrap_or(FilePriority::Normal);
                if prio == FilePriority::Skip {
                    if slice.len() > MAX_SINGLE_PART_BYTES as usize {
                        return Err(DriftError::InvalidArgument(format!(
                            "part slice ({} bytes) exceeds max allowed size ({MAX_SINGLE_PART_BYTES})",
                            slice.len()
                        )));
                    }
                    let key = (piece_index, f_idx);
                    let prev_len = parts.get(&key).map(|v| 12u64 + v.len() as u64).unwrap_or(0);
                    let next_est = est_bytes
                        .saturating_sub(prev_len)
                        .saturating_add(12)
                        .saturating_add(slice.len() as u64);
                    if next_est > MAX_PARTS_FILE_BYTES {
                        return Err(DriftError::InvalidArgument(
                            "parts sidecar exceeds 256 MiB limit".into(),
                        ));
                    }
                    est_bytes = next_est;
                    let prev = parts.insert(key, slice.to_vec());
                    rollback.push((key, prev));
                    touched_parts = true;
                } else {
                    let file = self.fd_cache.lock().get_or_open(&base, &entry.path, true)?;
                    file.write_all_at(slice, file_offset)?;
                }
            }
            Ok(())
        })();
        if let Err(e) = span_res {
            for (k, prev) in rollback.into_iter().rev() {
                match prev {
                    Some(v) => {
                        parts.insert(k, v);
                    }
                    None => {
                        parts.remove(&k);
                    }
                }
            }
            return Err(e);
        }
        drop(parts);
        drop(prios);
        if touched_parts {
            if let Err(e) = self.persist_parts() {
                let mut parts = self.parts_data.lock();
                for (k, prev) in rollback.into_iter().rev() {
                    match prev {
                        Some(v) => { parts.insert(k, v); }
                        None => { parts.remove(&k); }
                    }
                }
                return Err(e);
            }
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
        let base = self.current_base();
        let parts = self.parts_data.lock();

        for (f_idx, file_offset, buf_offset, span_len) in spans {
            let entry = &self.files[f_idx];
            if entry.is_padding {
                // BEP 47 padding bytes are defined as zeros.
                continue;
            }
            // Check .parts sidecar BEFORE on-disk files so newly skipped files with stale
            // partial on-disk data never shadow valid boundary slices in sidecar storage.
            if let Some(part) = parts.get(&(piece_index, f_idx)) {
                let p_start = piece_index as u64 * self.piece_length;
                let entry_start = p_start.max(entry.offset);
                let rel_in_part =
                    (entry.offset + file_offset).saturating_sub(entry_start) as usize;
                if rel_in_part + span_len <= part.len() {
                    out[buf_offset..buf_offset + span_len]
                        .copy_from_slice(&part[rel_in_part..rel_in_part + span_len]);
                    continue;
                }
            }
            let file = match self.fd_cache.lock().get_or_open(&base, &entry.path, false) {
                Ok(f) => f,
                Err(DriftError::Io(e)) if e.kind() == std::io::ErrorKind::NotFound => {
                    return Err(DriftError::NotFound(format!(
                        "missing file on disk: {}",
                        entry.relative_path
                    )));
                }
                Err(e) => return Err(e),
            };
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
        let mut out = vec![0u8; to_read];
        if entry.is_padding {
            return Ok(out);
        }
        // Snapshot ONLY overlapping .parts sub-slices BEFORE reading disk so a concurrent
        // update_priorities cannot remove a slice after we read zeros without
        // cloning an entire 64 MiB piece per 64 KiB stream read.
        let abs_start = entry.offset + offset;
        let abs_end = abs_start + to_read as u64;
        let mut parts_snap: Vec<(usize, Vec<u8>)> = Vec::new();
        if let (Some(fp), Some(lp)) = (
            abs_start.checked_div(self.piece_length),
            abs_end.saturating_sub(1).checked_div(self.piece_length),
        ) {
            let parts = self.parts_data.lock();
            if !parts.is_empty() {
                for pi in (fp as usize)..=(lp as usize) {
                    if let Some(part) = parts.get(&(pi, file_index)) {
                        let p_start = pi as u64 * self.piece_length;
                        let part_abs_start = p_start.max(entry.offset);
                        let part_abs_end = part_abs_start + part.len() as u64;
                        let ov_start = abs_start.max(part_abs_start);
                        let ov_end = abs_end.min(part_abs_end);
                        if ov_end > ov_start {
                            let dst_off = (ov_start - abs_start) as usize;
                            let src_off = (ov_start - part_abs_start) as usize;
                            let n = (ov_end - ov_start) as usize;
                            parts_snap.push((dst_off, part[src_off..src_off + n].to_vec()));
                        }
                    }
                }
            }
        }
        let base = self.current_base();
        let mut filled = 0usize;
        match self.fd_cache.lock().get_or_open(&base, &entry.path, false) {
            Ok(file) => {
                while filled < to_read {
                    let n = file.read_at(&mut out[filled..], offset + filled as u64)?;
                    if n == 0 {
                        break;
                    }
                    filled += n;
                }
            }
            Err(DriftError::Io(e)) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(DriftError::NotFound(_)) => {}
            Err(e) => return Err(e),
        }
        for (dst_off, sub) in parts_snap {
            let n = sub.len();
            out[dst_off..dst_off + n].copy_from_slice(&sub);
            let end_off = dst_off + n;
            if end_off > filled {
                filled = end_off;
            }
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
        // Clear cached FDs so unlinked files cannot keep verifying via stale inodes (R2-P2-7).
        self.fd_cache.lock().clear();
        let _ = self.materialize_zero_length_files();
        (0..self.piece_count())
            .map(|i| self.verify_piece(i).unwrap_or(false))
            .collect()
    }

    fn update_priorities(&self, priorities: &[FilePriority]) -> Result<()> {
        self.update_priorities_until(priorities, None)
    }

    fn update_priorities_until(
        &self,
        priorities: &[FilePriority],
        deadline: Option<std::time::Instant>,
    ) -> Result<()> {
        let _io = match deadline {
            Some(dl) => self
                .io_lock
                .try_read_until(dl)
                .ok_or_else(|| DriftError::InvalidArgument("storage busy".into()))?,
            None => self.io_lock.read(),
        };
        if self.removed.load(std::sync::atomic::Ordering::Acquire) {
            return Err(DriftError::InvalidArgument("storage removed".into()));
        }
        let base = self.current_base();
        let mut prios = self.priorities.lock();
        if priorities.len() != prios.len() {
            return Ok(());
        }
        let mut parts = self.parts_data.lock();
        let mut moved: Vec<(usize, usize)> = Vec::new();
        let mut dirty_parent_dirs: std::collections::HashSet<PathBuf> =
            std::collections::HashSet::new();
        let mut first_err: Option<DriftError> = None;

        for (idx, &new_p) in priorities.iter().enumerate() {
            if first_err.is_some() {
                break;
            }
            let prev_p = prios[idx];
            if new_p == FilePriority::Skip {
                continue;
            }
            let Some(entry) = self.files.get(idx) else {
                continue;
            };
            if entry.is_padding {
                continue;
            }
            let has_pending_parts = parts.keys().any(|&(_, f_idx)| f_idx == idx);
            if prev_p == FilePriority::Skip || has_pending_parts {
                let mut file_for_idx: Option<Arc<File>> = None;
                let mut materialized_any = false;
                if has_pending_parts {
                    for (&(p_idx, f_idx), data) in parts.iter() {
                        if f_idx != idx {
                            continue;
                        }
                        let p_start = p_idx as u64 * self.piece_length;
                        let ov_start = p_start.max(entry.offset);
                        let file_offset = ov_start - entry.offset;
                        let file_res = if let Some(ref f) = file_for_idx {
                            Ok(Arc::clone(f))
                        } else {
                            self.fd_cache.lock().get_or_open(&base, &entry.path, true)
                        };
                        match file_res {
                            Ok(file) => {
                                if file_for_idx.is_none() {
                                    file_for_idx = Some(Arc::clone(&file));
                                }
                                match file.write_all_at(data, file_offset) {
                                    Ok(()) => {
                                        moved.push((p_idx, f_idx));
                                        materialized_any = true;
                                    }
                                    Err(e) => {
                                        first_err.get_or_insert_with(|| e.into());
                                        break;
                                    }
                                }
                            }
                            Err(e) => {
                                first_err.get_or_insert(e);
                                break;
                            }
                        }
                    }
                }
                if first_err.is_none() && entry.length == 0 {
                    match self.fd_cache.lock().get_or_open(&base, &entry.path, true) {
                        Ok(file) => {
                            materialized_any = true;
                            if file_for_idx.is_none() {
                                file_for_idx = Some(file);
                            }
                        }
                        Err(e) => {
                            first_err.get_or_insert(e);
                        }
                    }
                }
                // Sync and drop this file's handle immediately so bulk unskips respect FD_CACHE_CAP.
                if let Some(file) = file_for_idx.take() {
                    if first_err.is_none() {
                        if let Err(e) = file.sync_data() {
                            first_err.get_or_insert_with(|| e.into());
                        }
                    }
                    drop(file);
                }
                if materialized_any && first_err.is_none() {
                    let parent_rel = entry.path.parent().unwrap_or_else(|| Path::new(""));
                    dirty_parent_dirs.insert(parent_rel.to_path_buf());
                }
            }
        }

        if let Some(e) = first_err {
            return Err(e);
        }

        for rel_dir in dirty_parent_dirs {
            fsync_dir_best_effort(&base, &rel_dir);
        }

        let had_moved = !moved.is_empty();
        for key in moved {
            parts.remove(&key);
        }
        *prios = priorities.to_vec();
        drop(parts);
        drop(prios);
        if had_moved {
            if let Err(pe) = self.persist_parts() {
                log::warn!("persist_parts after update_priorities failed: {pe}");
            }
        }
        Ok(())
    }

    fn materialize_zero_length_files(&self) -> Result<()> {
        let _io = self.io_lock.read();
        if self.removed.load(std::sync::atomic::Ordering::Acquire) {
            return Err(DriftError::InvalidArgument("storage removed".into()));
        }
        let base = self.current_base();
        let prios = self.priorities.lock().clone();
        for (idx, entry) in self.files.iter().enumerate() {
            if entry.is_padding || entry.length != 0 {
                continue;
            }
            if prios.get(idx).copied().unwrap_or(FilePriority::Normal) == FilePriority::Skip {
                continue;
            }
            let _ = self.fd_cache.lock().get_or_open(&base, &entry.path, true)?;
        }
        Ok(())
    }

    fn prune_missing_have_bits(&self, have: &mut [bool]) {
        if self.piece_length == 0 || have.is_empty() {
            return;
        }
        let base = self.current_base();
        let parts = self.parts_data.lock();
        for (idx, entry) in self.files.iter().enumerate() {
            if entry.is_padding || entry.length == 0 {
                continue;
            }
            let full_path = base.join(&entry.path);
            let exists = fs::symlink_metadata(&full_path)
                .map(|m| m.is_file() && !m.file_type().is_symlink())
                .unwrap_or(false);
            if !exists {
                let start = (entry.offset / self.piece_length) as usize;
                let end = ((entry.offset + entry.length - 1) / self.piece_length) as usize;
                let end = end.min(have.len().saturating_sub(1));
                for (p, bit) in have.iter_mut().enumerate().take(end + 1).skip(start) {
                    if *bit && !parts.contains_key(&(p, idx)) {
                        *bit = false;
                    }
                }
            }
        }
    }

    fn delete_files(&self) -> Result<()> {
        let _io = self.io_lock.write();
        self.fd_cache.lock().clear();
        let base = self.current_base();
        let mut parent_dirs: Vec<PathBuf> = Vec::new();
        for f in &self.files {
            if f.is_padding {
                continue;
            }
            let _ = unlink_file_under_base(&base, &f.path);
            if self.is_multi_file {
                let mut p = f.path.parent();
                while let Some(dir) = p {
                    if dir.as_os_str().is_empty() {
                        break;
                    }
                    parent_dirs.push(dir.to_path_buf());
                    p = dir.parent();
                }
            }
        }
        // Remove ONLY empty directories bottom-up via dir-FD unlinkat(AT_REMOVEDIR).
        parent_dirs.sort_by_key(|d| std::cmp::Reverse(d.components().count()));
        parent_dirs.dedup();
        for dir in parent_dirs {
            let _ = rmdir_under_base(&base, &dir);
        }
        let parts_path = self.parts_path.lock().clone();
        if let (Some(parent), Some(name)) = (parts_path.parent(), parts_path.file_name()) {
            let _ = unlink_file_under_base(parent, Path::new(name));
        }
        Ok(())
    }

    fn move_storage_with_commit(
        &self,
        new_base_dir: PathBuf,
        on_committed: MoveCommitFn,
    ) -> Result<()> {
        struct RollbackGuard {
            created: Vec<(PathBuf, PathBuf)>,
            committed: bool,
        }
        impl Drop for RollbackGuard {
            fn drop(&mut self) {
                if !self.committed {
                    for (base, rel) in self.created.drain(..) {
                        let _ = unlink_file_under_base(&base, &rel);
                    }
                }
            }
        }

        let _io = self.io_lock.write();
        if self.removed.load(std::sync::atomic::Ordering::Acquire) {
            return Err(DriftError::InvalidArgument("storage removed".into()));
        }
        fs::create_dir_all(&new_base_dir)?;
        let new_canon = new_base_dir.canonicalize().unwrap_or(new_base_dir);
        let old_base = self.current_base();
        if new_canon == old_base {
            return Ok(());
        }
        self.fd_cache.lock().clear();

        // Phase 1: Probe hardlink support once via dir-FD and copy/link all files without TOCTOU.
        let mut direct_only = !probe_hard_link_supported(&new_canon);
        let mut to_remove: Vec<(PathBuf, PathBuf)> = Vec::new();
        let mut moved_dirs: std::collections::HashSet<PathBuf> = std::collections::HashSet::new();
        let mut rollback = RollbackGuard {
            created: Vec::new(),
            committed: false,
        };
        for f in &self.files {
            if f.is_padding {
                continue;
            }
            let (parent_segs, file_name) = split_rel_components(&f.path)?;
            let src_dir = match open_dir_chain_no_follow(&old_base, &parent_segs, false) {
                Ok(fd) => fd,
                Err(DriftError::Io(e)) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e),
            };
            let file_c = cstring_from_os(file_name)?;
            let mut st_src: libc::stat = unsafe { std::mem::zeroed() };
            if retry_eintr(|| unsafe {
                libc::fstatat(
                    src_dir.0,
                    file_c.as_ptr(),
                    &mut st_src,
                    libc::AT_SYMLINK_NOFOLLOW,
                )
            }) < 0
            {
                let err = std::io::Error::last_os_error();
                if err.kind() == std::io::ErrorKind::NotFound {
                    continue;
                }
                return Err(err.into());
            }
            let dst_dir = open_dir_chain_no_follow(&new_canon, &parent_segs, true)?;
            copy_or_link_file_at(src_dir.0, &file_c, dst_dir.0, &file_c, &mut direct_only)?;
            rollback.created.push((new_canon.clone(), f.path.clone()));
            to_remove.push((old_base.clone(), f.path.clone()));
            moved_dirs.insert(PathBuf::new());
            let mut prefix = PathBuf::new();
            for seg in &parent_segs {
                prefix.push(seg);
                moved_dirs.insert(prefix.clone());
            }
        }

        let mut new_parts_opt: Option<PathBuf> = None;
        if !self.parts_in_state_dir {
            let old_parts = self.parts_path.lock().clone();
            let new_parts_name = format!(".drift.{}.parts", &self.info_hash_hex[..12]);
            let new_parts = new_canon.join(&new_parts_name);
            if let (Some(old_parent), Some(old_name)) = (old_parts.parent(), old_parts.file_name())
            {
                if let Ok(src_dir) = open_dir_chain_no_follow(old_parent, &[], false) {
                    let old_c = cstring_from_os(old_name)?;
                    let mut st_p: libc::stat = unsafe { std::mem::zeroed() };
                    if retry_eintr(|| unsafe {
                        libc::fstatat(
                            src_dir.0,
                            old_c.as_ptr(),
                            &mut st_p,
                            libc::AT_SYMLINK_NOFOLLOW,
                        )
                    }) == 0
                    {
                        let dst_dir = open_dir_chain_no_follow(&new_canon, &[], true)?;
                        let new_c = cstring_from_os(std::ffi::OsStr::new(&new_parts_name))?;
                        copy_or_link_file_at(
                            src_dir.0,
                            &old_c,
                            dst_dir.0,
                            &new_c,
                            &mut direct_only,
                        )?;
                        rollback
                            .created
                            .push((new_canon.clone(), PathBuf::from(&new_parts_name)));
                        to_remove.push((old_parent.to_path_buf(), PathBuf::from(old_name)));
                        moved_dirs.insert(PathBuf::new());
                    }
                }
            }
            new_parts_opt = Some(new_parts);
        }

        // Flush destination directory entries deepest-first before durable resume commit & source unlink.
        let mut sorted_dirs: Vec<PathBuf> = moved_dirs.into_iter().collect();
        sorted_dirs.sort_by_key(|d| std::cmp::Reverse(d.components().count()));
        for rel_dir in sorted_dirs {
            fsync_dir_best_effort(&new_canon, &rel_dir);
        }

        // Phase 2: Durably persist resume record pointing to new_canon BEFORE unlinking originals.
        on_committed(&new_canon)?;

        // Phase 3: Commit in-memory paths, then unlink originals via dir-FD unlinkat.
        rollback.committed = true;
        *self.base_dir.lock() = new_canon;
        if let Some(np) = new_parts_opt {
            *self.parts_path.lock() = np;
        }
        for (base, rel) in to_remove {
            let _ = unlink_file_under_base(&base, &rel);
        }
        Ok(())
    }

    fn save_dir(&self) -> PathBuf {
        self.current_base()
    }

    fn mark_removed(&self) {
        let _io = self.io_lock.write();
        let _pw = self.parts_write_lock.lock();
        self.removed
            .store(true, std::sync::atomic::Ordering::SeqCst);
        self.fd_cache.lock().clear();
    }
}

/// RAM-bounded LRU piece storage for zero-disk-footprint Direct Play streaming.
pub struct MemoryStorage {
    base_dir: PathBuf,
    files: Vec<FileEntry>,
    piece_length: u64,
    total_length: u64,
    pieces: Arc<Vec<[u8; 20]>>,
    piece_hashes_v2: Arc<Vec<[u8; 32]>>,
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
            pieces: Arc::clone(&meta.pieces),
            piece_hashes_v2: Arc::clone(&meta.piece_hashes_v2),
            max_bytes: max_mb.clamp(4, 512).saturating_mul(1024 * 1024),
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

    fn update_priorities(&self, _priorities: &[FilePriority]) -> Result<()> {
        Ok(())
    }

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

    #[test]
    fn fd_cache_upgrades_readonly_to_readwrite_and_prevents_ebadf() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let f = src.path().join("data.bin");
        let payload = vec![0xABu8; 32_768];
        fs::write(&f, &payload).unwrap();
        let (_, meta, _) = create_torrent(
            &f,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new(dst.path().to_path_buf(), &meta, vec![FilePriority::Normal]).unwrap();
        // Write piece 0 first, reopen fresh storage so FdCache is empty, read first (O_RDONLY), then write piece 1!
        st.write_piece(0, &payload[..16_384]).unwrap();
        let st2 = PosixStorage::new(dst.path().to_path_buf(), &meta, vec![FilePriority::Normal]).unwrap();
        assert_eq!(st2.read_block(0, 0, 16_384).unwrap(), &payload[..16_384]);
        // Must upgrade cached O_RDONLY descriptor to O_RDWR instead of returning EBADF.
        st2.write_piece(1, &payload[16_384..]).unwrap();
        assert!(st2.verify_piece(0).unwrap());
        assert!(st2.verify_piece(1).unwrap());
    }

    #[test]
    fn move_storage_refuses_existing_destination_without_clobbering() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let move_dir = tempfile::tempdir().unwrap();
        let f = src.path().join("movie.bin");
        fs::write(&f, vec![0x33u8; 16_384]).unwrap();
        let (_, meta, _) = create_torrent(
            &f,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new(dst.path().to_path_buf(), &meta, vec![FilePriority::Normal]).unwrap();
        st.write_piece(0, &vec![0x33u8; 16_384]).unwrap();
        let preexisting = move_dir.path().join("movie.bin");
        fs::write(&preexisting, b"do-not-clobber").unwrap();
        assert!(st.move_storage(move_dir.path().to_path_buf()).is_err());
        assert_eq!(fs::read(&preexisting).unwrap(), b"do-not-clobber");
        assert!(dst.path().join("movie.bin").exists());
    }

    #[test]
    fn read_block_errors_on_missing_file_and_prefers_parts_over_stale() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let state = tempfile::tempdir().unwrap();
        let bundle = src.path().join("pkg");
        fs::create_dir_all(&bundle).unwrap();
        let a = vec![0x11u8; 10_000];
        let b = vec![0x22u8; 6_384];
        fs::write(bundle.join("a.bin"), &a).unwrap();
        fs::write(bundle.join("b.bin"), &b).unwrap();
        let (_, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new_with_parts_dir(
            dst.path().to_path_buf(),
            &meta,
            vec![FilePriority::Normal, FilePriority::Skip],
            Some(state.path().to_path_buf()),
        )
        .unwrap();
        let mut full = a.clone();
        full.extend_from_slice(&b);
        st.write_piece(0, &full).unwrap();
        // Plant stale file for skipped b.bin: .parts must take precedence over stale zeros.
        fs::write(dst.path().join("pkg/b.bin"), vec![0x00u8; 6_384]).unwrap();
        assert!(st.verify_piece(0).unwrap());
        // Deleting normal file a.bin (and clearing cached FD) must return an error rather than silent zeros.
        fs::remove_file(dst.path().join("pkg/a.bin")).unwrap();
        st.fd_cache.lock().clear();
        assert!(st.read_block(0, 0, 16_384).is_err());
    }

    #[test]
    fn read_file_range_returns_subslice_and_persist_failure_rolls_back() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let state = tempfile::tempdir().unwrap();
        let bundle = src.path().join("pkg2");
        fs::create_dir_all(&bundle).unwrap();
        let a = vec![0x11u8; 10_000];
        let b: Vec<u8> = (0..6_384u32).map(|i| (i % 251) as u8).collect();
        fs::write(bundle.join("a.bin"), &a).unwrap();
        fs::write(bundle.join("b.bin"), &b).unwrap();
        let (_, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new_with_parts_dir(
            dst.path().to_path_buf(),
            &meta,
            vec![FilePriority::Normal, FilePriority::Skip],
            Some(state.path().to_path_buf()),
        )
        .unwrap();
        let mut full = a.clone();
        full.extend_from_slice(&b);
        st.write_piece(0, &full).unwrap();

        // Reading a sub-range from skipped b.bin must return the exact sub-slice from .parts.
        assert_eq!(st.read_file_range(1, 100, 256).unwrap(), b[100..356].to_vec());

        // Pointing parts_path at an unwritable directory path forces persist_parts failure;
        // rollback must prevent stale in-memory .parts entries from remaining.
        let bad_path = state.path().join("not_a_file_dir");
        fs::create_dir_all(&bad_path).unwrap();
        let orig_path = st.parts_path.lock().clone();
        *st.parts_path.lock() = bad_path;
        let orig_len = st.parts_data.lock().len();
        assert!(st.write_piece(0, &vec![0x55u8; 16_384]).is_err());
        assert_eq!(st.parts_data.lock().len(), orig_len);
        assert_eq!(st.parts_data.lock().get(&(0, 1)).unwrap(), &b);
        *st.parts_path.lock() = orig_path;
    }

    #[test]
    fn update_priorities_is_atomic_on_flush_failure() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let state = tempfile::tempdir().unwrap();
        let bundle = src.path().join("pkg_atomic");
        fs::create_dir_all(&bundle).unwrap();
        let a = vec![0xAAu8; 8_000];
        let b = vec![0xBBu8; 8_384];
        fs::write(bundle.join("a.bin"), &a).unwrap();
        fs::write(bundle.join("b.bin"), &b).unwrap();
        let (_, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new_with_parts_dir(
            dst.path().to_path_buf(),
            &meta,
            vec![FilePriority::Skip, FilePriority::Skip],
            Some(state.path().to_path_buf()),
        )
        .unwrap();
        let mut full = a.clone();
        full.extend_from_slice(&b);
        st.write_piece(0, &full).unwrap();

        // Block materializing b.bin by placing a directory at its destination path.
        fs::create_dir_all(dst.path().join("pkg_atomic/b.bin")).unwrap();

        assert!(st
            .update_priorities(&[FilePriority::Normal, FilePriority::Normal])
            .is_err());
        // Priorities must remain unchanged atomically until ALL files flush cleanly.
        assert_eq!(
            *st.priorities.lock(),
            vec![FilePriority::Skip, FilePriority::Skip]
        );
        // b.bin's slice must remain in parts_data for retry.
        assert_eq!(st.parts_data.lock().get(&(0, 1)).unwrap(), &b);
    }

    #[test]
    fn write_piece_rolls_back_parts_on_non_skip_span_error_and_mark_removed() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let state = tempfile::tempdir().unwrap();
        let bundle = src.path().join("pkg_rollback");
        fs::create_dir_all(&bundle).unwrap();
        let a = vec![0x12u8; 8_000];
        let b = vec![0x34u8; 8_384];
        fs::write(bundle.join("a.bin"), &a).unwrap();
        fs::write(bundle.join("b.bin"), &b).unwrap();
        let (_, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new_with_parts_dir(
            dst.path().to_path_buf(),
            &meta,
            vec![FilePriority::Skip, FilePriority::Normal],
            Some(state.path().to_path_buf()),
        )
        .unwrap();
        // Force non-skip b.bin open to fail AFTER skipped a.bin was inserted into parts.
        fs::create_dir_all(dst.path().join("pkg_rollback/b.bin")).unwrap();
        let mut full = a.clone();
        full.extend_from_slice(&b);
        assert!(st.write_piece(0, &full).is_err());
        assert!(st.parts_data.lock().is_empty());

        // After mark_removed, write_piece, materialize_zero_length_files, and move_storage must reject immediately.
        st.mark_removed();
        assert!(st.write_piece(0, &full).is_err());
        assert!(st.materialize_zero_length_files().is_err());
        let moved_dst = tempfile::tempdir().unwrap();
        assert!(st.move_storage(moved_dst.path().to_path_buf()).is_err());
    }

    #[test]
    fn move_storage_with_commit_rollback_preserves_originals() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let moved = tempfile::tempdir().unwrap();
        let file_path = src.path().join("rollback.bin");
        let payload = vec![0xABu8; 16_384];
        fs::write(&file_path, &payload).unwrap();
        let (_, meta, _) = create_torrent(
            &file_path,
            CreateTorrentOptions {
                piece_length: 16_384,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new(dst.path().to_path_buf(), &meta, vec![FilePriority::Normal]).unwrap();
        st.write_piece(0, &payload).unwrap();

        let err = st.move_storage_with_commit(
            moved.path().to_path_buf(),
            Box::new(|_| Err(DriftError::InvalidArgument("simulated resume failure".into()))),
        );
        assert!(err.is_err());
        assert_eq!(st.save_dir(), dst.path().canonicalize().unwrap());
        assert!(dst.path().join("rollback.bin").exists(), "original must remain intact on commit failure");
        assert!(!moved.path().join("rollback.bin").exists(), "destination copy must be rolled back");
    }

    #[test]
    fn bulk_unskip_over_fd_cache_cap_succeeds() {
        let src = tempfile::tempdir().unwrap();
        let dst = tempfile::tempdir().unwrap();
        let state = tempfile::tempdir().unwrap();
        let bundle = src.path().join("many_files");
        fs::create_dir_all(&bundle).unwrap();
        let count = 40usize;
        let mut full = Vec::new();
        for i in 0..count {
            let data = vec![(i as u8).wrapping_add(1); 1024];
            fs::write(bundle.join(format!("f_{i:02}.bin")), &data).unwrap();
            full.extend_from_slice(&data);
        }
        let (_, meta, _) = create_torrent(
            &bundle,
            CreateTorrentOptions {
                piece_length: 65_536,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let st = PosixStorage::new_with_parts_dir(
            dst.path().to_path_buf(),
            &meta,
            vec![FilePriority::Skip; meta.files.len()],
            Some(state.path().to_path_buf()),
        )
        .unwrap();
        st.write_piece(0, &full).unwrap();
        st.update_priorities(&vec![FilePriority::Normal; meta.files.len()])
            .unwrap();
        assert!(st.parts_data.lock().is_empty());
        assert!(st.fd_cache.lock().entries.len() <= FD_CACHE_CAP);
        for i in 0..count {
            let p = dst.path().join(format!("many_files/f_{i:02}.bin"));
            assert_eq!(fs::read(p).unwrap().len(), 1024);
        }
    }
}
