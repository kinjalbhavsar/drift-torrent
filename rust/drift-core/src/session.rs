use crate::crypto::{accept_incoming, initiate_mse, initiate_mse_io, EncryptionMode, PeerStream};
use crate::dht::{DhtHandle, DEFAULT_BOOTSTRAP_NODES};
use crate::error::{DriftError, Result};
use crate::http_client::{http_get, HttpGetOptions};
use crate::ip_filter::IpFilter;
use crate::lsd::LsdHandle;
use crate::metainfo::{
    parse_info_hash, FilePriority, InfoHash, MagnetLink, TorrentMeta, TorrentVersion,
};
use crate::picker::{BlockReq, PiecePicker, RateLimiter};
use crate::portmap::{self, PortMapping};
use crate::proxy::{connect_peer_tcp, NetworkGate, ProxyConfig};
use crate::storage::{MemoryStorage, PosixStorage, StorageBackend};
use crate::streaming::{StreamTarget, StreamingServer};
use crate::tracker::{self, AnnounceEvent, AnnounceParams};
use crate::utp::UtpEndpoint;
use crate::webseed;
use crate::wire::{
    bitfield_from_bytes, bitfield_to_bytes, decode_ext_handshake, decode_metadata_msg,
    decode_pex_added, encode_ext_handshake, encode_metadata_msg, encode_pex, generate_peer_id,
    parse_client_name, read_handshake, write_handshake, write_message, FramedPeerReader, Handshake,
    MetadataMessage, PeerMessage, LOCAL_EXT_METADATA_ID, LOCAL_EXT_PEX_ID, METADATA_PIECE_SIZE,
};
use parking_lot::{Mutex, RwLock};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::fs;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, watch, Notify, Semaphore};

const SPEED_HISTORY_LEN: usize = 60;
const MAX_PEERS_PER_TORRENT: usize = 40;
const INCOMING_OUTBOUND_RESERVE: usize = 8;
const MAX_INCOMING_PEERS: usize = 200;
const MAX_INCOMING_PER_IP: usize = 4;
const MAX_PEERS_PER_IP_TORRENT: usize = 2;
const MAX_KNOWN_PEERS: usize = 500;
const MAX_TRACKER_PEERS: usize = 512;
const MAX_PEX_PEERS: usize = 200;
const MAX_KNOWN_PEERS_PER_IP: usize = 4;
const MAX_META_ASSEMBLY_TORRENT_BYTES: usize = 32 * 1024 * 1024;
const MAX_META_ASSEMBLY_GLOBAL_BYTES: usize = 64 * 1024 * 1024;
static GLOBAL_META_ASSEMBLY_BYTES: AtomicUsize = AtomicUsize::new(0);
const PEER_IDLE_TIMEOUT_SECS: u64 = 120;
const MAX_PENDING_BITFIELD_BYTES: usize = 256 * 1024;
const PIPELINE_DEPTH: usize = 16;
const EVENT_LOG_CAP: usize = 200;
const UNCHOKED_SLOTS: usize = 4;
const BAD_STRIKE_LIMIT: u8 = 3;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TorrentState {
    Queued,
    FetchingMetadata,
    Checking,
    Downloading,
    Seeding,
    Completed,
    Paused,
    ConstraintPaused,
    BlockedByVpn,
    Error,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EventLogEntry {
    #[serde(default)]
    pub id: u64,
    pub timestamp_epoch_secs: u64,
    pub level: String,
    pub category: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ShareLimits {
    /// Stop seeding once uploaded/downloaded >= max_ratio (`0.0` = unlimited).
    pub max_ratio: f64,
    /// Stop seeding once total seed seconds >= max_seed_time_secs (`0` = unlimited).
    pub max_seed_time_secs: u64,
}

impl Default for ShareLimits {
    fn default() -> Self {
        Self {
            max_ratio: 0.0,
            max_seed_time_secs: 0,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SessionConfig {
    pub default_save_dir: PathBuf,
    pub state_dir: PathBuf,
    pub listen_port: u16,
    pub encryption: EncryptionMode,
    pub enable_dht: bool,
    pub enable_pex: bool,
    pub anonymous_mode: bool,
    pub https_only_trackers: bool,
    pub download_limit_bps: u64,
    pub upload_limit_bps: u64,
    pub max_active_downloads: usize,
    pub max_active_seeds: usize,
    pub default_share_limits: ShareLimits,
    /// Zero-leak startup guards applied BEFORE any sockets/DHT/resume load.
    #[serde(default)]
    pub initial_vpn_blocked: bool,
    #[serde(default)]
    pub initial_lan_discovery_blocked: bool,
    #[serde(default)]
    pub initial_proxy: ProxyConfig,
    #[serde(default)]
    pub initial_ip_filter_path: Option<PathBuf>,
    #[serde(default = "default_true")]
    pub enable_utp: bool,
    #[serde(default = "default_true")]
    pub enable_upnp: bool,
    #[serde(default = "default_true")]
    pub enable_lsd: bool,
    #[serde(default = "default_true")]
    pub enable_web_seeds: bool,
    #[serde(default = "default_ram_mb")]
    pub direct_play_ram_mb: usize,
    /// Test-only escape hatch for loopback WebSeed integration tests; always `false` in FFI/production.
    #[doc(hidden)]
    #[serde(default)]
    pub allow_private_web_seeds: bool,
}

fn default_true() -> bool {
    true
}

fn default_ram_mb() -> usize {
    64
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            default_save_dir: PathBuf::from("./downloads"),
            state_dir: PathBuf::from("./state"),
            listen_port: 0,
            encryption: EncryptionMode::Prefer,
            enable_dht: true,
            enable_pex: true,
            anonymous_mode: false,
            https_only_trackers: false,
            download_limit_bps: 0,
            upload_limit_bps: 0,
            max_active_downloads: 4,
            max_active_seeds: 4,
            default_share_limits: ShareLimits::default(),
            initial_vpn_blocked: false,
            initial_lan_discovery_blocked: false,
            initial_proxy: ProxyConfig::default(),
            initial_ip_filter_path: None,
            enable_utp: true,
            enable_upnp: true,
            enable_lsd: true,
            enable_web_seeds: true,
            direct_play_ram_mb: 64,
            allow_private_web_seeds: false,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct TorrentSummary {
    pub info_hash: String,
    pub name: String,
    pub state: TorrentState,
    pub user_paused: bool,
    pub progress: f32,
    pub total_bytes: u64,
    pub completed_bytes: u64,
    pub downloaded_bytes: u64,
    pub uploaded_bytes: u64,
    pub download_speed_bps: u64,
    pub upload_speed_bps: u64,
    pub eta_secs: Option<u64>,
    pub connected_peers: u32,
    pub known_peers: u32,
    pub ratio: f64,
    pub is_private: bool,
    pub sequential: bool,
    pub super_seeding: bool,
    pub version: TorrentVersion,
    pub save_dir: String,
    pub error_message: Option<String>,
    pub added_at_epoch_secs: u64,
    pub priorities_version: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct TorrentFileInfo {
    pub index: usize,
    pub path: String,
    pub length: u64,
    pub completed_bytes: u64,
    pub progress: f32,
    pub priority: FilePriority,
}

#[derive(Debug, Clone, Serialize)]
pub struct PeerInfo {
    pub addr: String,
    pub client: String,
    pub encrypted: bool,
    pub incoming: bool,
    pub peer_choking: bool,
    pub peer_interested: bool,
    pub am_interested: bool,
    pub progress: f32,
    pub download_speed_bps: u64,
    pub upload_speed_bps: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct TrackerInfo {
    pub url: String,
    pub tier: usize,
    pub status: String,
    pub seeders: u32,
    pub leechers: u32,
    pub last_announce_epoch_secs: Option<u64>,
}

#[derive(Debug, Clone, Serialize)]
pub struct TorrentDetail {
    pub summary: TorrentSummary,
    pub magnet_uri: String,
    pub info_hash_v2: Option<String>,
    pub version: TorrentVersion,
    pub super_seeding: bool,
    pub piece_length: u64,
    pub piece_count: usize,
    /// Piece states: `0` = missing, `1` = downloading, `2` = verified, `3` = skipped.
    pub piece_states: Vec<u8>,
    pub download_history: Vec<u64>,
    pub upload_history: Vec<u64>,
    pub files: Vec<TorrentFileInfo>,
    pub peers: Vec<PeerInfo>,
    pub trackers: Vec<TrackerInfo>,
    pub share_limits: ShareLimits,
    pub download_limit_bps: u64,
    pub upload_limit_bps: u64,
    pub comment: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct SessionSnapshot {
    pub download_speed_bps: u64,
    pub upload_speed_bps: u64,
    pub total_downloaded_bytes: u64,
    pub total_uploaded_bytes: u64,
    pub download_history: Vec<u64>,
    pub upload_history: Vec<u64>,
    pub listen_port: u16,
    pub dht_nodes: u32,
    pub vpn_blocked: bool,
    pub ip_filter_rules: u32,
    pub blocklist_failed: bool,
    pub blocklist_error: Option<String>,
    pub streaming_port: u16,
    pub torrents: Vec<TorrentSummary>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct MetaSidecar {
    raw_info: Vec<u8>,
    #[serde(default)]
    piece_layers: Vec<(String, Vec<String>)>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct ResumeRecord {
    info_hash_hex: String,
    name: String,
    save_dir: String,
    #[serde(default)]
    raw_info: Option<Vec<u8>>,
    #[serde(default)]
    piece_layers: Vec<(String, Vec<String>)>,
    trackers: Vec<Vec<String>>,
    web_seeds: Vec<String>,
    magnet_uri: Option<String>,
    priorities: Vec<FilePriority>,
    have_bits: Vec<u8>,
    paused: bool,
    sequential: bool,
    #[serde(default)]
    super_seeding: bool,
    downloaded_bytes: u64,
    uploaded_bytes: u64,
    seed_time_secs: u64,
    share_limits: ShareLimits,
    #[serde(default)]
    expected_info_hash_v2: Option<String>,
    download_limit_bps: u64,
    upload_limit_bps: u64,
    added_at_epoch_secs: u64,
    #[serde(default)]
    priorities_version: u64,
}

#[derive(Debug, Clone)]
enum PeerCmd {
    Have(u32),
    SuperSeedHave(u32),
    Cancel(BlockReq),
    Choke,
    Unchoke,
    ReevaluateInterest,
    Disconnect,
}

struct LivePeerState {
    conn_id: u64,
    addr: SocketAddr,
    client: String,
    encrypted: bool,
    incoming: bool,
    peer_choking: bool,
    am_choking: bool,
    peer_interested: bool,
    am_interested: bool,
    bits: Vec<bool>,
    dl_bytes_tick: u64,
    ul_bytes_tick: u64,
    dl_speed_bps: u64,
    ul_speed_bps: u64,
    cmd_tx: mpsc::UnboundedSender<PeerCmd>,
}

struct TrackerRuntime {
    info: TrackerInfo,
    next_announce: Option<Instant>,
    next_completed_attempt: Option<Instant>,
    announced_started: bool,
    announced_completed: bool,
}

struct MetadataAssembly {
    total_size: usize,
    piece_count: usize,
    received: Vec<Option<Vec<u8>>>,
    requested_pieces: HashSet<u32>,
    torrent_bytes: Arc<AtomicUsize>,
    reserved_bytes: usize,
    last_activity: Instant,
    peer_ip: IpAddr,
    ip_counts: Arc<Mutex<HashMap<IpAddr, usize>>>,
}

impl MetadataAssembly {
    fn try_new(
        total_size: usize,
        torrent_bytes: Arc<AtomicUsize>,
        peer_ip: IpAddr,
        ip_counts: Arc<Mutex<HashMap<IpAddr, usize>>>,
    ) -> Option<Self> {
        if total_size == 0 || total_size > MAX_META_ASSEMBLY_TORRENT_BYTES {
            return None;
        }
        {
            let mut counts = ip_counts.lock();
            if *counts.get(&peer_ip).unwrap_or(&0) >= 1 {
                return None;
            }
            counts.insert(peer_ip, 1);
        }
        let piece_count = total_size.div_ceil(METADATA_PIECE_SIZE);
        Some(Self {
            total_size,
            piece_count,
            received: vec![None; piece_count],
            requested_pieces: HashSet::new(),
            torrent_bytes,
            reserved_bytes: 0,
            last_activity: Instant::now(),
            peer_ip,
            ip_counts,
        })
    }

    fn expected_piece_len(&self, piece: usize) -> Option<usize> {
        if piece >= self.piece_count {
            return None;
        }
        if piece + 1 < self.piece_count {
            Some(METADATA_PIECE_SIZE)
        } else {
            let rem = self.total_size % METADATA_PIECE_SIZE;
            Some(if rem == 0 { METADATA_PIECE_SIZE } else { rem })
        }
    }

    fn is_expected_piece(&self, piece: usize, total_size: usize, data_len: usize) -> bool {
        if total_size != self.total_size || data_len > METADATA_PIECE_SIZE {
            return false;
        }
        let Some(expected_len) = self.expected_piece_len(piece) else {
            return false;
        };
        data_len == expected_len
            && self.requested_pieces.contains(&(piece as u32))
            && self.received[piece].is_none()
    }

    fn mark_requested(&mut self, piece: u32) {
        if (piece as usize) < self.piece_count {
            self.requested_pieces.insert(piece);
            self.last_activity = Instant::now();
        }
    }

    fn next_missing(&self) -> Option<u32> {
        self.received
            .iter()
            .position(|s| s.is_none())
            .map(|i| i as u32)
    }

    fn reserve_bytes(counter: &AtomicUsize, add: usize, cap: usize) -> bool {
        let mut cur = counter.load(Ordering::Acquire);
        loop {
            let Some(next) = cur.checked_add(add).filter(|&n| n <= cap) else {
                return false;
            };
            match counter.compare_exchange_weak(cur, next, Ordering::AcqRel, Ordering::Acquire) {
                Ok(_) => return true,
                Err(actual) => cur = actual,
            }
        }
    }

    /// Insert a validated piece, reserving memory incrementally against torrent and global caps.
    /// Returns `Err(())` if either memory cap is exhausted.
    fn insert(&mut self, piece: usize, data: Vec<u8>) -> std::result::Result<Option<Vec<u8>>, ()> {
        let Some(expected_len) = self.expected_piece_len(piece) else {
            return Ok(None);
        };
        if !self.requested_pieces.remove(&(piece as u32)) {
            return Ok(None);
        }
        if data.len() != expected_len || self.received[piece].is_some() {
            return Ok(None);
        }
        let add = data.len();
        if !Self::reserve_bytes(&self.torrent_bytes, add, MAX_META_ASSEMBLY_TORRENT_BYTES) {
            return Err(());
        }
        if !Self::reserve_bytes(&GLOBAL_META_ASSEMBLY_BYTES, add, MAX_META_ASSEMBLY_GLOBAL_BYTES) {
            self.torrent_bytes.fetch_sub(add, Ordering::Release);
            return Err(());
        }
        self.reserved_bytes += add;
        self.last_activity = Instant::now();
        self.received[piece] = Some(data);
        if self.received.iter().all(|s| s.is_some()) {
            let mut full = Vec::with_capacity(self.total_size);
            for chunk in self.received.iter().flatten() {
                full.extend_from_slice(chunk);
            }
            if full.len() == self.total_size {
                return Ok(Some(full));
            }
        }
        Ok(None)
    }
}

impl Drop for MetadataAssembly {
    fn drop(&mut self) {
        if self.reserved_bytes > 0 {
            self.torrent_bytes
                .fetch_sub(self.reserved_bytes, Ordering::Release);
            GLOBAL_META_ASSEMBLY_BYTES.fetch_sub(self.reserved_bytes, Ordering::Release);
            self.reserved_bytes = 0;
        }
        let mut counts = self.ip_counts.lock();
        if let Some(c) = counts.get_mut(&self.peer_ip) {
            if *c <= 1 {
                counts.remove(&self.peer_ip);
            } else {
                *c -= 1;
            }
        }
    }
}

struct TorrentEntry {
    info_hash: InfoHash,
    info_hash_hex: String,
    expected_info_hash_v2: Option<[u8; 32]>,
    peer_id: RwLock<[u8; 20]>,
    save_dir: RwLock<PathBuf>,
    added_at_epoch_secs: u64,
    paused: AtomicBool,
    removed: Arc<AtomicBool>,
    sequential: AtomicBool,
    super_seed: AtomicBool,
    checking: AtomicBool,
    moving: AtomicBool,
    queued: AtomicBool,
    resume_dirty: AtomicBool,
    was_all_complete: AtomicBool,
    ephemeral_ram: bool,
    direct_play_ram_mb: usize,
    error_message: Mutex<Option<String>>,
    meta: RwLock<Option<Arc<TorrentMeta>>>,
    display_name: RwLock<String>,
    magnet_uri: RwLock<String>,
    priorities: RwLock<Vec<FilePriority>>,
    storage: RwLock<Option<Arc<dyn StorageBackend>>>,
    picker: Mutex<Option<PiecePicker>>,
    trackers: Mutex<Vec<TrackerRuntime>>,
    web_seeds: RwLock<Vec<String>>,
    web_seed_inflight: AtomicBool,
    web_seed_cursor: AtomicUsize,
    web_seed_backoff: Mutex<HashMap<String, (u32, Instant)>>,
    known_peers: Mutex<HashSet<SocketAddr>>,
    tracker_peers: Mutex<HashSet<SocketAddr>>,
    pex_peers: Mutex<VecDeque<SocketAddr>>,
    dialing_peers: Mutex<HashMap<SocketAddr, u64>>,
    next_dial_id: AtomicU64,
    peer_backoff: Mutex<HashMap<SocketAddr, (u32, Instant)>>,
    bad_strikes: Mutex<HashMap<IpAddr, u8>>,
    banned_ips: Mutex<HashSet<IpAddr>>,
    active_peers: Mutex<HashMap<SocketAddr, LivePeerState>>,
    optimistic_peer: Mutex<Option<SocketAddr>>,
    dl_bytes_total: AtomicU64,
    ul_bytes_total: AtomicU64,
    dl_bytes_tick: AtomicU64,
    ul_bytes_tick: AtomicU64,
    dl_speed_bps: AtomicU64,
    ul_speed_bps: AtomicU64,
    seed_time_secs: AtomicU64,
    dl_history: Mutex<VecDeque<u64>>,
    ul_history: Mutex<VecDeque<u64>>,
    share_limits: Mutex<ShareLimits>,
    dl_limiter: Mutex<RateLimiter>,
    ul_limiter: Mutex<RateLimiter>,
    piece_notify: Arc<Notify>,
    last_dht_query: Mutex<Option<Instant>>,
    last_lsd_announce: Mutex<Option<Instant>>,
    resume_write_lock: Arc<Mutex<()>>,
    resume_seq: Arc<AtomicU64>,
    resume_written_seq: Arc<AtomicU64>,
    meta_sidecar_saved: AtomicBool,
    meta_assembly_bytes: Arc<AtomicUsize>,
    meta_assembly_per_ip: Arc<Mutex<HashMap<IpAddr, usize>>>,
    ram_commit_lock: Mutex<()>,
    priority_update_lock: Arc<Mutex<()>>,
    priorities_version: Arc<AtomicU64>,
    stop_tx: watch::Sender<bool>,
}

impl TorrentEntry {
    fn set_stopped(&self, stopped: bool) {
        self.stop_tx.send_replace(stopped);
    }

    fn is_private(&self) -> bool {
        self.meta.read().as_ref().map(|m| m.is_private).unwrap_or(false)
    }

    fn current_state(&self, vpn_blocked: bool, constraint_paused: bool) -> TorrentState {
        if self.error_message.lock().is_some() {
            return TorrentState::Error;
        }
        if self.checking.load(Ordering::Relaxed) {
            return TorrentState::Checking;
        }
        if self.paused.load(Ordering::Relaxed) {
            return TorrentState::Paused;
        }
        if vpn_blocked {
            return TorrentState::BlockedByVpn;
        }
        if constraint_paused {
            return TorrentState::ConstraintPaused;
        }
        if self.queued.load(Ordering::Relaxed) {
            return TorrentState::Queued;
        }
        let has_meta = self.meta.read().is_some();
        if !has_meta {
            return TorrentState::FetchingMetadata;
        }
        let complete = self
            .picker
            .lock()
            .as_ref()
            .map(|p| p.is_selected_complete())
            .unwrap_or(false);
        if complete {
            if self.ul_speed_bps.load(Ordering::Relaxed) > 0
                || !self.active_peers.lock().is_empty()
            {
                TorrentState::Seeding
            } else {
                TorrentState::Completed
            }
        } else {
            TorrentState::Downloading
        }
    }

    fn summary(&self, vpn_blocked: bool, constraint_paused: bool) -> TorrentSummary {
        let meta_guard = self.meta.read();
        let (total_bytes, completed_bytes, progress, is_private, version) =
            if let Some(ref m) = *meta_guard {
                let picker = self.picker.lock();
                if let Some(ref p) = *picker {
                    let sel_total = p.selected_total_bytes();
                    let sel_done = p.completed_selected_bytes();
                    let prog = if sel_total == 0 {
                        1.0
                    } else {
                        (sel_done as f32 / sel_total as f32).clamp(0.0, 1.0)
                    };
                    (sel_total, sel_done, prog, m.is_private, m.version)
                } else {
                    (m.total_length, 0, 0.0, m.is_private, m.version)
                }
            } else {
                (0, 0, 0.0, false, TorrentVersion::V1)
            };
        // Drop read guard before current_state() calls self.meta.read() (parking_lot RwLock is non-reentrant).
        drop(meta_guard);
        let dl_total = self.dl_bytes_total.load(Ordering::Relaxed);
        let ul_total = self.ul_bytes_total.load(Ordering::Relaxed);
        let dl_spd = self.dl_speed_bps.load(Ordering::Relaxed);
        let ul_spd = self.ul_speed_bps.load(Ordering::Relaxed);
        let left = total_bytes.saturating_sub(completed_bytes);
        let eta_secs = if dl_spd > 0 && left > 0 {
            Some(left / dl_spd)
        } else {
            None
        };
        let denom = dl_total.max(completed_bytes).max(1);
        let ratio = if dl_total == 0 && completed_bytes == 0 {
            0.0
        } else {
            ul_total as f64 / denom as f64
        };
        // Bind every lock-derived value BEFORE constructing the struct literal so no two
        // mutex/rwlock guards ever overlap (prevents ABBA deadlock with on_tick).
        let name = self.display_name.read().clone();
        let state = self.current_state(vpn_blocked, constraint_paused);
        let user_paused = self.paused.load(Ordering::Relaxed);
        let connected_peers = self.active_peers.lock().len() as u32;
        let known_peers = self.known_peers.lock().len() as u32;
        let save_dir = self.save_dir.read().to_string_lossy().to_string();
        let error_message = self.error_message.lock().clone();
        TorrentSummary {
            info_hash: self.info_hash_hex.clone(),
            name,
            state,
            user_paused,
            progress,
            total_bytes,
            completed_bytes,
            downloaded_bytes: dl_total,
            uploaded_bytes: ul_total,
            download_speed_bps: dl_spd,
            upload_speed_bps: ul_spd,
            eta_secs,
            connected_peers,
            known_peers,
            ratio,
            is_private,
            sequential: self.sequential.load(Ordering::Relaxed),
            super_seeding: self.super_seed.load(Ordering::Relaxed),
            version,
            save_dir,
            error_message,
            added_at_epoch_secs: self.added_at_epoch_secs,
            priorities_version: self.priorities_version.load(Ordering::Acquire),
        }
    }

    fn add_tracker_peer(&self, addr: SocketAddr) {
        if self.is_banned(addr.ip()) {
            return;
        }
        {
            let mut tp = self.tracker_peers.lock();
            if tp.contains(&addr) {
                return;
            }
            if tp.len() < MAX_TRACKER_PEERS {
                tp.insert(addr);
                return;
            }
        }
        let active: HashSet<SocketAddr> = self.active_peers.lock().keys().copied().collect();
        let mut tp = self.tracker_peers.lock();
        if tp.contains(&addr) {
            return;
        }
        if tp.len() >= MAX_TRACKER_PEERS {
            let evict = tp.iter().copied().find(|a| !active.contains(a));
            if let Some(old) = evict {
                tp.remove(&old);
            } else {
                return;
            }
        }
        tp.insert(addr);
    }

    fn mark_resume_dirty(&self) {
        self.resume_dirty.store(true, Ordering::Release);
    }

    /// Add a peer with per-IP limits, PEX caps, and eviction of stale/backed-off/PEX peers
    /// so a single `ut_pex` frame or dead peers can never fill `known_peers`.
    fn add_known_peer(&self, addr: SocketAddr, from_pex: bool) {
        if self.is_banned(addr.ip()) {
            return;
        }
        let now = Instant::now();
        let backed_off_snapshot: HashSet<SocketAddr> = self
            .peer_backoff
            .lock()
            .iter()
            .filter(|&(_, &(_, until))| now < until)
            .map(|(&a, _)| a)
            .collect();
        let mut kp = self.known_peers.lock();
        if kp.contains(&addr) {
            return;
        }
        let ip = addr.ip();
        let ip_cap = if ip.is_loopback() { 16 } else { MAX_KNOWN_PEERS_PER_IP };
        let same_ip_count = kp.iter().filter(|a| a.ip() == ip).count();
        if same_ip_count >= ip_cap {
            return;
        }
        if from_pex {
            let mut pex = self.pex_peers.lock();
            pex.retain(|a| kp.contains(a));
            if pex.len() >= MAX_PEX_PEERS {
                if let Some(old) = pex.pop_front() {
                    kp.remove(&old);
                }
            }
            if kp.len() >= MAX_KNOWN_PEERS {
                if let Some(stale) = kp.iter().find(|a| backed_off_snapshot.contains(*a)).copied() {
                    kp.remove(&stale);
                } else if let Some(old) = pex.pop_front() {
                    kp.remove(&old);
                } else {
                    return;
                }
            }
            if kp.insert(addr) {
                pex.push_back(addr);
            }
        } else {
            if kp.len() >= MAX_KNOWN_PEERS {
                // Non-PEX sources (tracker/DHT/LSD/manual) evict backed-off peers first, then oldest PEX.
                if let Some(stale) = kp.iter().find(|a| backed_off_snapshot.contains(*a)).copied() {
                    kp.remove(&stale);
                } else {
                    let mut pex = self.pex_peers.lock();
                    pex.retain(|a| kp.contains(a));
                    if let Some(old) = pex.pop_front() {
                        kp.remove(&old);
                    } else if let Some(any) = kp.iter().next().copied() {
                        kp.remove(&any);
                    }
                }
            }
            kp.insert(addr);
        }
    }

    fn to_resume_record(&self) -> ResumeRecord {
        let meta_opt = self.meta.read().clone();
        let has_meta = meta_opt.is_some();
        let sidecar_saved = self.meta_sidecar_saved.load(Ordering::Acquire);
        let (raw_info, piece_layers) = if !sidecar_saved {
            if let Some(m) = meta_opt.as_ref() {
                let layers = m
                    .piece_layers
                    .iter()
                    .map(|(root, hashes)| {
                        (
                            hex::encode(root),
                            hashes.iter().map(hex::encode).collect::<Vec<_>>(),
                        )
                    })
                    .collect();
                (Some(m.raw_info.clone()), layers)
            } else {
                (None, Vec::new())
            }
        } else {
            (None, Vec::new())
        };
        // Persist live tracker list so user-added/removed trackers survive restarts.
        let trackers: Vec<Vec<String>> = {
            let guard = self.trackers.lock();
            let mut by_tier: std::collections::BTreeMap<usize, Vec<String>> =
                std::collections::BTreeMap::new();
            for tr in guard.iter() {
                by_tier.entry(tr.info.tier).or_default().push(tr.info.url.clone());
            }
            by_tier.into_values().collect()
        };
        let have_bits = if has_meta {
            self.picker
                .lock()
                .as_ref()
                .map(|p| bitfield_to_bytes(p.have_slice()))
                .unwrap_or_default()
        } else {
            Vec::new()
        };
        let name = self.display_name.read().clone();
        let save_dir = self.save_dir.read().to_string_lossy().to_string();
        let web_seeds = self.web_seeds.read().clone();
        let magnet_uri = Some(self.magnet_uri.read().clone());
        let priorities = self.priorities.read().clone();
        let share_limits = self.share_limits.lock().clone();
        let download_limit_bps = self.dl_limiter.lock().limit();
        let upload_limit_bps = self.ul_limiter.lock().limit();
        let expected_info_hash_v2 = self.expected_info_hash_v2.map(hex::encode);
        ResumeRecord {
            info_hash_hex: self.info_hash_hex.clone(),
            name,
            save_dir,
            raw_info,
            piece_layers,
            trackers,
            web_seeds,
            magnet_uri,
            priorities,
            have_bits,
            paused: self.paused.load(Ordering::Relaxed),
            sequential: self.sequential.load(Ordering::Relaxed),
            super_seeding: self.super_seed.load(Ordering::Relaxed),
            downloaded_bytes: self.dl_bytes_total.load(Ordering::Relaxed),
            uploaded_bytes: self.ul_bytes_total.load(Ordering::Relaxed),
            seed_time_secs: self.seed_time_secs.load(Ordering::Relaxed),
            share_limits,
            expected_info_hash_v2,
            download_limit_bps,
            upload_limit_bps,
            added_at_epoch_secs: self.added_at_epoch_secs,
            priorities_version: self.priorities_version.load(Ordering::SeqCst),
        }
    }

    fn record_bad_strike(&self, ip: IpAddr) -> bool {
        let mut strikes = self.bad_strikes.lock();
        if strikes.len() >= 2048 && !strikes.contains_key(&ip) {
            if let Some(k) = strikes.keys().next().copied() {
                strikes.remove(&k);
            }
        }
        let count = strikes.entry(ip).or_insert(0);
        *count = count.saturating_add(1);
        if *count >= BAD_STRIKE_LIMIT {
            let mut banned = self.banned_ips.lock();
            if banned.len() >= 2048 && !banned.contains(&ip) {
                if let Some(k) = banned.iter().next().copied() {
                    banned.remove(&k);
                }
            }
            banned.insert(ip);
            true
        } else {
            false
        }
    }

    fn is_banned(&self, ip: IpAddr) -> bool {
        self.banned_ips.lock().contains(&ip)
    }

    fn record_dial_failure(&self, addr: SocketAddr) {
        let mut bo = self.peer_backoff.lock();
        let now = Instant::now();
        if bo.len() >= 2048 && !bo.contains_key(&addr) {
            bo.retain(|_, &mut (_, until)| until > now);
            if bo.len() >= 2048 {
                if let Some(oldest) = bo.iter().min_by_key(|(_, (_, u))| *u).map(|(k, _)| *k) {
                    bo.remove(&oldest);
                }
            }
        }
        let fails = bo.get(&addr).map(|(f, _)| *f + 1).unwrap_or(1);
        let delay_secs = (5u64 * (1u64 << fails.min(6))).min(300);
        bo.insert(addr, (fails, now + Duration::from_secs(delay_secs)));
    }

    fn is_backed_off(&self, addr: &SocketAddr) -> bool {
        if let Some(&(_, until)) = self.peer_backoff.lock().get(addr) {
            Instant::now() < until
        } else {
            false
        }
    }
}

pub struct Session {
    config: RwLock<SessionConfig>,
    peer_id: RwLock<[u8; 20]>,
    pub listen_port: u16,
    pub gate: Arc<NetworkGate>,
    pub streaming: Arc<StreamingServer>,
    dht: RwLock<Option<DhtHandle>>,
    lsd: RwLock<Option<Arc<LsdHandle>>>,
    utp: RwLock<Option<Arc<UtpEndpoint>>>,
    port_mapping: Mutex<Option<PortMapping>>,
    incoming_sem: Arc<Semaphore>,
    incoming_utp_sem: Arc<Semaphore>,
    incoming_per_ip: Arc<Mutex<HashMap<IpAddr, usize>>>,
    torrents: RwLock<HashMap<InfoHash, Arc<TorrentEntry>>>,
    logs: Mutex<VecDeque<EventLogEntry>>,
    next_log_id: AtomicU64,
    next_conn_id: AtomicU64,
    global_dl_limiter: Mutex<RateLimiter>,
    global_ul_limiter: Mutex<RateLimiter>,
    global_dl_history: Mutex<VecDeque<u64>>,
    global_ul_history: Mutex<VecDeque<u64>>,
    global_dl_speed: AtomicU64,
    global_ul_speed: AtomicU64,
    global_dl_total: AtomicU64,
    global_ul_total: AtomicU64,
    constraint_paused: AtomicBool,
    blocklist_failed: AtomicBool,
    blocklist_error: Mutex<Option<String>>,
    shutdown: AtomicBool,
    shutdown_tx: watch::Sender<bool>,
    torrent_lifecycle_locks: Mutex<HashMap<InfoHash, Arc<tokio::sync::Mutex<()>>>>,
}

fn read_ip_filter_file(path: &std::path::Path) -> Result<IpFilter> {
    use std::io::Read;
    const MAX_IP_FILTER_FILE_BYTES: usize = 64 * 1024 * 1024;
    let file = fs::File::open(path).map_err(|e| {
        DriftError::InvalidArgument(format!("failed to open IP blocklist '{}': {e}", path.display()))
    })?;
    let mut bytes = Vec::new();
    file.take(MAX_IP_FILTER_FILE_BYTES as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| {
            DriftError::InvalidArgument(format!("failed to read IP blocklist '{}': {e}", path.display()))
        })?;
    if bytes.len() > MAX_IP_FILTER_FILE_BYTES {
        return Err(DriftError::InvalidArgument(
            "IP blocklist exceeds 64 MiB limit".into(),
        ));
    }
    IpFilter::from_rules_bytes_checked(&bytes)
}

impl Session {
    pub async fn start(config: SessionConfig) -> Result<Arc<Self>> {
        fs::create_dir_all(&config.default_save_dir)?;
        fs::create_dir_all(config.state_dir.join("resume"))?;

        // Zero-leak startup: enforce VPN kill switch, LAN discovery gate, proxy, and persisted IP filter
        // BEFORE binding listeners or starting DHT/LSD/UPnP/uTP/resume loading.
        let gate = NetworkGate::new();
        gate.set_vpn_blocked(config.initial_vpn_blocked);
        gate.set_lan_discovery_blocked(config.initial_lan_discovery_blocked);
        gate.set_proxy(config.initial_proxy.clone());
        let mut init_blocklist_err: Option<String> = None;
        if let Some(ref p) = config.initial_ip_filter_path {
            match read_ip_filter_file(p) {
                Ok(filter) => gate.set_ip_filter(filter),
                Err(e) => {
                    // Fail closed so the engine still boots and lets the user clear or re-import the blocklist.
                    gate.set_ip_filter(IpFilter::block_all());
                    init_blocklist_err = Some(e.to_string());
                }
            }
        }

        let streaming = StreamingServer::start().await?;
        let listener = match TcpListener::bind(("0.0.0.0", config.listen_port)).await {
            Ok(l) => l,
            Err(_) => TcpListener::bind(("0.0.0.0", 0)).await?,
        };
        let listen_port = listener.local_addr()?.port();
        let peer_id = generate_peer_id(config.anonymous_mode);
        let dl_lim = config.download_limit_bps;
        let ul_lim = config.upload_limit_bps;
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);

        let session = Arc::new(Self {
            config: RwLock::new(config.clone()),
            peer_id: RwLock::new(peer_id),
            listen_port,
            gate: gate.clone(),
            streaming,
            dht: RwLock::new(None),
            lsd: RwLock::new(None),
            utp: RwLock::new(None),
            port_mapping: Mutex::new(None),
            incoming_sem: Arc::new(Semaphore::new(MAX_INCOMING_PEERS)),
            incoming_utp_sem: Arc::new(Semaphore::new(64)),
            incoming_per_ip: Arc::new(Mutex::new(HashMap::new())),
            torrents: RwLock::new(HashMap::new()),
            logs: Mutex::new(VecDeque::with_capacity(EVENT_LOG_CAP)),
            next_log_id: AtomicU64::new(1),
            next_conn_id: AtomicU64::new(1),
            global_dl_limiter: Mutex::new(RateLimiter::new(dl_lim)),
            global_ul_limiter: Mutex::new(RateLimiter::new(ul_lim)),
            global_dl_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            global_ul_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            global_dl_speed: AtomicU64::new(0),
            global_ul_speed: AtomicU64::new(0),
            global_dl_total: AtomicU64::new(0),
            global_ul_total: AtomicU64::new(0),
            constraint_paused: AtomicBool::new(false),
            blocklist_failed: AtomicBool::new(init_blocklist_err.is_some()),
            blocklist_error: Mutex::new(init_blocklist_err.clone()),
            shutdown: AtomicBool::new(false),
            shutdown_tx,
            torrent_lifecycle_locks: Mutex::new(HashMap::new()),
        });

        let _ = fs::create_dir_all(config.state_dir.join("parts"));

        if let Some(ref err) = init_blocklist_err {
            session.log(
                "ERROR",
                "filter",
                &format!("Startup IP blocklist failed (blocking all peers until cleared/re-imported): {err}"),
            );
        }
        session.log("INFO", "session", &format!("Started Drift engine on port {listen_port}"));

        if config.enable_dht && !gate.is_vpn_blocked() && !gate.proxy_config().blocks_direct_peers() {
            session.start_dht().await;
        }
        if config.enable_lsd && !gate.is_lan_discovery_blocked() {
            session.start_lsd().await;
        }
        if config.enable_utp && !gate.is_vpn_blocked() && !gate.proxy_config().blocks_direct_peers() {
            session.start_utp().await;
        }
        session.try_map_port_async();

        // Reload persisted fast-resume records.
        session.load_resume_state();

        // Incoming TCP peer listener (capped globally and per-IP).
        let s_acc = session.clone();
        tokio::spawn(async move {
            struct IncomingIpGuard {
                map: Arc<Mutex<HashMap<IpAddr, usize>>>,
                ip: IpAddr,
            }
            impl Drop for IncomingIpGuard {
                fn drop(&mut self) {
                    let mut m = self.map.lock();
                    if let Some(cnt) = m.get_mut(&self.ip) {
                        if *cnt <= 1 {
                            m.remove(&self.ip);
                        } else {
                            *cnt -= 1;
                        }
                    }
                }
            }
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    res = listener.accept() => {
                        if s_acc.shutdown.load(Ordering::Relaxed) {
                            break;
                        }
                        let Ok((stream, peer_addr)) = res else {
                            tokio::time::sleep(Duration::from_millis(50)).await;
                            continue;
                        };
                        let ip = peer_addr.ip();
                        if s_acc.gate.check_ip(ip).is_err()
                            || s_acc.gate.proxy_config().blocks_direct_peers()
                            || s_acc.constraint_paused.load(Ordering::Relaxed)
                        {
                            continue;
                        }
                        let ip_cap = if ip.is_loopback() { 16 } else { MAX_INCOMING_PER_IP };
                        {
                            let mut counts = s_acc.incoming_per_ip.lock();
                            let c = counts.entry(ip).or_insert(0);
                            if *c >= ip_cap {
                                continue;
                            }
                            *c += 1;
                        }
                        let ip_guard = IncomingIpGuard {
                            map: s_acc.incoming_per_ip.clone(),
                            ip,
                        };
                        let Ok(permit) = s_acc.incoming_sem.clone().try_acquire_owned() else {
                            continue;
                        };
                        let s_conn = s_acc.clone();
                        tokio::spawn(async move {
                            let _permit = permit;
                            let _ip_guard = ip_guard;
                            let _ = s_conn.handle_incoming_peer(stream, peer_addr).await;
                        });
                    }
                }
            }
        });

        // 1-second session supervisor ticker.
        let s_tick = session.clone();
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(1));
            let mut ticks: u64 = 0;
            loop {
                interval.tick().await;
                if s_tick.shutdown.load(Ordering::Relaxed) {
                    break;
                }
                ticks += 1;
                if ticks.is_multiple_of(2700) {
                    s_tick.renew_port_mapping_async();
                }
                s_tick.on_tick(ticks).await;
            }
        });

        Ok(session)
    }

    async fn start_dht(self: &Arc<Self>) {
        if self.dht.read().is_some()
            || self.shutdown.load(Ordering::Relaxed)
            || !self.config.read().enable_dht
            || self.gate.is_vpn_blocked()
            || self.gate.proxy_config().blocks_direct_peers()
        {
            return;
        }
        let announce_port = if self.config.read().anonymous_mode {
            0
        } else {
            self.listen_port
        };
        if let Ok((dht, mut rx)) = DhtHandle::start_with_announce_port(
            "0.0.0.0:0".parse().unwrap(),
            self.gate.clone(),
            announce_port,
        )
        .await
        {
            if self.shutdown.load(Ordering::Relaxed)
                || !self.config.read().enable_dht
                || self.gate.is_vpn_blocked()
                || self.gate.proxy_config().blocks_direct_peers()
            {
                dht.stop();
                return;
            }
            let d_boot = dht.clone();
            tokio::spawn(async move {
                let nodes: Vec<String> = DEFAULT_BOOTSTRAP_NODES
                    .iter()
                    .map(|s| s.to_string())
                    .collect();
                d_boot.bootstrap(&nodes).await;
            });
            let s_dht = self.clone();
            tokio::spawn(async move {
                while let Some(found) = rx.recv().await {
                    if let Some(entry) = s_dht.torrents.read().get(&found.info_hash).cloned() {
                        if !entry.is_private() {
                            for p in found.peers {
                                if !s_dht.gate.is_ip_blocked(p.ip()) {
                                    entry.add_known_peer(p, false);
                                }
                            }
                        }
                    }
                }
            });
            if let Some(old) = self.dht.write().replace(dht) {
                old.stop();
            }
            self.log("INFO", "dht", "DHT started");
        }
    }

    fn stop_dht(&self) {
        if let Some(d) = self.dht.write().take() {
            d.stop();
            self.log("INFO", "dht", "DHT stopped");
        }
    }

    async fn start_lsd(self: &Arc<Self>) {
        if self.lsd.read().is_some()
            || self.shutdown.load(Ordering::Relaxed)
            || !self.config.read().enable_lsd
            || self.gate.is_lan_discovery_blocked()
        {
            return;
        }
        if let Ok((lsd, mut rx)) = LsdHandle::start(self.listen_port, self.gate.clone()).await {
            if self.shutdown.load(Ordering::Relaxed)
                || !self.config.read().enable_lsd
                || self.gate.is_lan_discovery_blocked()
            {
                lsd.stop();
                return;
            }
            let s_lsd = self.clone();
            tokio::spawn(async move {
                while let Some(found) = rx.recv().await {
                    if s_lsd.gate.is_lan_discovery_blocked()
                        || s_lsd.gate.is_ip_blocked(found.peer.ip())
                    {
                        continue;
                    }
                    if let Some(entry) = s_lsd.torrents.read().get(&found.info_hash).cloned() {
                        if !entry.is_private() {
                            entry.add_known_peer(found.peer, false);
                        }
                    }
                }
            });
            if let Some(old) = self.lsd.write().replace(lsd) {
                old.stop();
            }
            self.log("INFO", "lsd", "LSD multicast discovery started");
        }
    }

    fn stop_lsd(&self) {
        if let Some(l) = self.lsd.write().take() {
            l.stop();
        }
    }

    fn try_map_port_async(self: &Arc<Self>) {
        let cfg = self.config.read().clone();
        if !cfg.enable_upnp || self.gate.is_lan_discovery_blocked() {
            return;
        }
        if self.port_mapping.lock().is_some() {
            return;
        }
        if let Ok(h) = tokio::runtime::Handle::try_current() {
            let s_pm = self.clone();
            h.spawn(async move {
                if s_pm.gate.is_lan_discovery_blocked() || !s_pm.config.read().enable_upnp {
                    return;
                }
                if let Ok(m) = portmap::map_tcp_port(s_pm.listen_port, None, &s_pm.gate).await {
                    if s_pm.gate.is_lan_discovery_blocked() || !s_pm.config.read().enable_upnp {
                        portmap::unmap_tcp_port(&m, None, &s_pm.gate).await;
                        return;
                    }
                    s_pm.log(
                        "INFO",
                        "portmap",
                        &format!("Mapped external TCP port {}", m.external_port),
                    );
                    *s_pm.port_mapping.lock() = Some(m);
                }
            });
        }
    }

    fn unmap_port_async(&self) {
        if let Some(mapping) = self.port_mapping.lock().take() {
            if let Ok(h) = tokio::runtime::Handle::try_current() {
                let gate = self.gate.clone();
                h.spawn(async move {
                    portmap::unmap_tcp_port(&mapping, None, &gate).await;
                });
            }
        }
    }

    fn unmap_port_before_block(&self) {
        // Clear mapping state locally without spawning unblocked raw UPnP TCP connections.
        let _ = self.port_mapping.lock().take();
    }

    fn renew_port_mapping_async(self: &Arc<Self>) {
        if self.gate.is_lan_discovery_blocked() || !self.config.read().enable_upnp {
            return;
        }
        let Some(existing) = self.port_mapping.lock().clone() else {
            return;
        };
        if let Ok(h) = tokio::runtime::Handle::try_current() {
            let s = self.clone();
            h.spawn(async move {
                if let Ok(renewed) = portmap::renew_tcp_port(&existing, None, &s.gate).await {
                    *s.port_mapping.lock() = Some(renewed);
                }
            });
        }
    }

    pub fn set_lan_discovery_blocked(self: &Arc<Self>, blocked: bool) {
        let prev = self.gate.is_lan_discovery_blocked();
        if blocked {
            self.unmap_port_before_block();
        }
        self.gate.set_lan_discovery_blocked(blocked);
        if self.gate.is_lan_discovery_blocked() {
            self.streaming.stop_all_casts();
            self.stop_lsd();
            self.unmap_port_async();
        } else if prev {
            let cfg = self.config.read().clone();
            if cfg.enable_lsd {
                let s = self.clone();
                tokio::spawn(async move {
                    s.start_lsd().await;
                });
            }
            self.try_map_port_async();
        }
    }

    async fn start_utp(self: &Arc<Self>) {
        if self.utp.read().is_some()
            || self.shutdown.load(Ordering::Relaxed)
            || !self.config.read().enable_utp
            || self.gate.is_vpn_blocked()
            || self.gate.proxy_config().blocks_direct_peers()
        {
            return;
        }
        if let Ok(ep) = UtpEndpoint::bind(
            SocketAddr::from(([0, 0, 0, 0], self.listen_port)),
            self.gate.clone(),
        )
        .await
        {
            if self.shutdown.load(Ordering::Relaxed)
                || !self.config.read().enable_utp
                || self.gate.is_vpn_blocked()
                || self.gate.proxy_config().blocks_direct_peers()
            {
                ep.stop();
                return;
            }
            if let Some(mut rx) = ep.take_accept_rx() {
                let s_utp = self.clone();
                tokio::spawn(async move {
                    while let Some(conn) = rx.recv().await {
                        if s_utp.shutdown.load(Ordering::Relaxed)
                            || s_utp.constraint_paused.load(Ordering::Relaxed)
                            || s_utp.gate.proxy_config().blocks_direct_peers()
                            || s_utp.gate.check_ip(conn.remote_addr.ip()).is_err()
                        {
                            continue;
                        }
                        let addr = conn.remote_addr;
                        let ip = addr.ip();
                        let ip_cap = if ip.is_loopback() { 16 } else { MAX_INCOMING_PER_IP };
                        {
                            let mut counts = s_utp.incoming_per_ip.lock();
                            let c = counts.entry(ip).or_insert(0);
                            if *c >= ip_cap {
                                continue;
                            }
                            *c += 1;
                        }
                        struct UtpIpGuard {
                            map: Arc<Mutex<HashMap<IpAddr, usize>>>,
                            ip: IpAddr,
                        }
                        impl Drop for UtpIpGuard {
                            fn drop(&mut self) {
                                let mut m = self.map.lock();
                                if let Some(cnt) = m.get_mut(&self.ip) {
                                    if *cnt <= 1 {
                                        m.remove(&self.ip);
                                    } else {
                                        *cnt -= 1;
                                    }
                                }
                            }
                        }
                        let ip_guard = UtpIpGuard {
                            map: s_utp.incoming_per_ip.clone(),
                            ip,
                        };
                        // Separate uTP semaphore prevents UDP floods from starving TCP peers (P0-R5).
                        let Ok(permit) = s_utp.incoming_utp_sem.clone().try_acquire_owned() else {
                            continue;
                        };
                        let s_conn = s_utp.clone();
                        tokio::spawn(async move {
                            let _permit = permit;
                            let _ip_guard = ip_guard;
                            let io = conn.into_stream();
                            let _ = s_conn.handle_incoming_io(Box::new(io), addr).await;
                        });
                    }
                });
            }
            if let Some(old) = self.utp.write().replace(ep) {
                old.stop();
            }
            self.log("INFO", "utp", "uTP (BEP 29) listener started");
        }
    }

    fn stop_utp(&self) {
        if let Some(u) = self.utp.write().take() {
            u.stop();
        }
    }

    pub fn log(&self, level: &str, category: &str, message: &str) {
        let id = self.next_log_id.fetch_add(1, Ordering::Relaxed);
        let mut logs = self.logs.lock();
        if logs.len() >= EVENT_LOG_CAP {
            logs.pop_front();
        }
        logs.push_back(EventLogEntry {
            id,
            timestamp_epoch_secs: now_secs(),
            level: level.to_string(),
            category: category.to_string(),
            message: message.to_string(),
        });
    }

    pub fn recent_logs(&self) -> Vec<EventLogEntry> {
        self.logs.lock().iter().cloned().collect()
    }

    pub fn update_config(self: &Arc<Self>, new_cfg: SessionConfig) {
        let prev_anon = self.config.read().anonymous_mode;
        if prev_anon != new_cfg.anonymous_mode {
            *self.peer_id.write() = generate_peer_id(new_cfg.anonymous_mode);
            let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
            for t in list {
                *t.peer_id.write() = generate_peer_id(new_cfg.anonymous_mode);
                disconnect_all_peers(&t);
            }
            self.log("INFO", "privacy", "Rotated peer_id due to anonymous mode change");
        }
        self.global_dl_limiter
            .lock()
            .set_limit(new_cfg.download_limit_bps);
        self.global_ul_limiter
            .lock()
            .set_limit(new_cfg.upload_limit_bps);
        let enable_dht = new_cfg.enable_dht;
        let enable_lsd = new_cfg.enable_lsd;
        let enable_utp = new_cfg.enable_utp;
        let enable_upnp = new_cfg.enable_upnp;
        let dht_port = if new_cfg.anonymous_mode {
            0
        } else {
            self.listen_port
        };
        if let Some(ref d) = *self.dht.read() {
            d.set_announce_port(dht_port);
        }
        *self.config.write() = new_cfg;

        let blocked = self.gate.is_vpn_blocked() || self.gate.proxy_config().blocks_direct_peers();
        let lan_blocked = self.gate.is_lan_discovery_blocked();
        if !enable_dht || blocked {
            self.stop_dht();
        } else if self.dht.read().is_none() {
            let s = self.clone();
            tokio::spawn(async move {
                s.start_dht().await;
            });
        }
        if !enable_lsd || lan_blocked {
            self.stop_lsd();
        } else if self.lsd.read().is_none() {
            let s = self.clone();
            tokio::spawn(async move {
                s.start_lsd().await;
            });
        }
        if lan_blocked {
            self.unmap_port_before_block();
        } else if !enable_upnp {
            self.unmap_port_async();
        } else {
            self.try_map_port_async();
        }
        if !enable_utp || blocked {
            self.stop_utp();
        } else if self.utp.read().is_none() {
            let s = self.clone();
            tokio::spawn(async move {
                s.start_utp().await;
            });
        }
    }

    pub fn config(&self) -> SessionConfig {
        self.config.read().clone()
    }

    pub fn set_global_limits(&self, dl_bps: u64, ul_bps: u64) {
        {
            let mut c = self.config.write();
            c.download_limit_bps = dl_bps;
            c.upload_limit_bps = ul_bps;
        }
        self.global_dl_limiter.lock().set_limit(dl_bps);
        self.global_ul_limiter.lock().set_limit(ul_bps);
    }

    pub fn set_proxy(self: &Arc<Self>, cfg: ProxyConfig) {
        let old = self.gate.proxy_config();
        let was_blocked = old.blocks_direct_peers();
        let blocks = cfg.blocks_direct_peers();
        let changed = old.kind != cfg.kind
            || old.host != cfg.host
            || old.port != cfg.port
            || old.proxy_peers != cfg.proxy_peers
            || old.proxy_kill_switch != cfg.proxy_kill_switch;
        if blocks {
            self.unmap_port_before_block();
        }
        self.gate.set_proxy(cfg);
        if blocks {
            let had_any = self.dht.read().is_some()
                || self.lsd.read().is_some()
                || self.utp.read().is_some()
                || self.port_mapping.lock().is_some();
            self.streaming.stop_all_casts();
            self.stop_dht();
            self.stop_lsd();
            self.stop_utp();
            self.unmap_port_async();
            if had_any {
                self.log("INFO", "proxy", "Stopped DHT/LSD/uTP/UPnP/casts for proxy leak protection");
            }
        } else if was_blocked && !self.gate.is_vpn_blocked() {
            // Restart direct services when proxy is disabled or no longer blocks direct peers (P3-R7).
            let scfg = self.config.read().clone();
            let lan_blocked = self.gate.is_lan_discovery_blocked();
            let s = self.clone();
            tokio::spawn(async move {
                if scfg.enable_dht {
                    s.start_dht().await;
                }
                if scfg.enable_lsd && !lan_blocked {
                    s.start_lsd().await;
                }
                if scfg.enable_utp {
                    s.start_utp().await;
                }
                if scfg.enable_upnp && !lan_blocked {
                    s.try_map_port_async();
                }
            });
        }
        if blocks || changed {
            let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
            for t in list {
                disconnect_all_peers(&t);
            }
        }
    }

    pub fn load_ip_blocklist_text(&self, text: &str) -> usize {
        self.apply_ip_filter(IpFilter::from_rules_text(text))
    }

    pub fn load_ip_blocklist_file(&self, path: &str) -> Result<usize> {
        let filter = read_ip_filter_file(std::path::Path::new(path))?;
        Ok(self.apply_ip_filter(filter))
    }

    fn apply_ip_filter(&self, filter: IpFilter) -> usize {
        let count = filter.rule_count();
        self.gate.set_ip_filter(filter);
        self.blocklist_failed.store(false, Ordering::Release);
        *self.blocklist_error.lock() = None;
        let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for t in list {
            t.known_peers.lock().retain(|a| !self.gate.is_ip_blocked(a.ip()));
            t.tracker_peers.lock().retain(|a| !self.gate.is_ip_blocked(a.ip()));
            for p in t.active_peers.lock().values() {
                if self.gate.is_ip_blocked(p.addr.ip()) {
                    let _ = p.cmd_tx.send(PeerCmd::Disconnect);
                }
            }
        }
        self.log("INFO", "filter", &format!("Loaded {count} IP blocklist rules"));
        count
    }

    /// VPN kill switch control: immediately disconnects all active peers when blocked,
    /// and cleanly resumes non-paused torrents when restored.
    pub fn set_vpn_blocked(self: &Arc<Self>, blocked: bool) {
        let was = self.gate.is_vpn_blocked();
        self.gate.set_vpn_blocked(blocked);
        if blocked {
            self.streaming.stop_all_casts();
            self.stop_dht();
            self.stop_lsd();
            self.stop_utp();
            // Clear mapped port record locally without emitting raw UPnP TCP traffic after kill-switch engages.
            *self.port_mapping.lock() = None;
            let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
            for t in list {
                t.set_stopped(true);
                disconnect_all_peers(&t);
                t.dl_speed_bps.store(0, Ordering::Relaxed);
                t.ul_speed_bps.store(0, Ordering::Relaxed);
            }
            if !was {
                self.log("WARN", "vpn", "VPN kill switch triggered — all traffic halted");
            }
        } else {
            let cp = self.constraint_paused.load(Ordering::Relaxed);
            if !cp {
                let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
                for t in list {
                    if !t.paused.load(Ordering::Relaxed)
                        && !t.removed.load(Ordering::Relaxed)
                        && !t.moving.load(Ordering::Acquire)
                    {
                        t.set_stopped(false);
                    }
                }
            }
            if was {
                self.log("INFO", "vpn", "VPN restored — resuming eligible transfers");
                let cfg = self.config.read().clone();
                if !self.gate.proxy_config().blocks_direct_peers() {
                    let lan_blocked = self.gate.is_lan_discovery_blocked();
                    let s = self.clone();
                    tokio::spawn(async move {
                        if cfg.enable_dht {
                            s.start_dht().await;
                        }
                        if cfg.enable_lsd && !lan_blocked {
                            s.start_lsd().await;
                        }
                        if cfg.enable_utp {
                            s.start_utp().await;
                        }
                        if cfg.enable_upnp && !lan_blocked {
                            s.try_map_port_async();
                        }
                    });
                }
            }
        }
    }

    /// Suspend or resume transfers for network/battery constraints without touching user pause state.
    pub fn set_constraint_paused(&self, paused: bool) {
        let prev = self.constraint_paused.swap(paused, Ordering::SeqCst);
        if prev == paused {
            return;
        }
        let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        if paused {
            for t in list {
                t.set_stopped(true);
                disconnect_all_peers(&t);
                t.dl_speed_bps.store(0, Ordering::Relaxed);
                t.ul_speed_bps.store(0, Ordering::Relaxed);
            }
            self.log("INFO", "power", "Transfers suspended by network/battery constraint");
        } else if !self.gate.is_vpn_blocked() {
            for t in list {
                if !t.paused.load(Ordering::Relaxed)
                    && !t.removed.load(Ordering::Relaxed)
                    && !t.moving.load(Ordering::Acquire)
                {
                    t.set_stopped(false);
                }
            }
            self.log("INFO", "power", "Constraints cleared — transfers resumed");
        }
    }

    /// Gated HTTP/HTTPS GET honoring VPN kill switch, proxy, IP filter, SSRF guard, and max body cap.
    /// Does not apply `https_only_trackers` so user-configured HTTP feeds/LAN indexers keep working.
    pub async fn fetch_url_gated(
        &self,
        url: &str,
        max_bytes: usize,
        block_private_ips: bool,
    ) -> Result<Vec<u8>> {
        let cfg = self.config.read().clone();
        let resp = http_get(
            url,
            &self.gate,
            HttpGetOptions {
                max_bytes,
                timeout: Duration::from_secs(15),
                anonymous: cfg.anonymous_mode,
                https_only: false,
                block_private_ips,
                range_header: None,
                accept_gzip: true,
                follow_redirects: true,
            },
        )
        .await?;
        if !(200..300).contains(&resp.status) {
            return Err(DriftError::Network(format!("HTTP status {}", resp.status)));
        }
        Ok(resp.body)
    }

    /// Gated HTTP/HTTPS request for remote client profiles with optional SHA-256 leaf cert pinning.
    pub async fn remote_http_request(
        &self,
        url: &str,
        method: &str,
        headers: &[(String, String)],
        body: Option<&[u8]>,
        pinned_cert_sha256: Option<&str>,
        max_bytes: usize,
    ) -> Result<crate::http_client::HttpResponse> {
        let cfg = self.config.read().clone();
        crate::http_client::http_request(
            url,
            method,
            headers,
            body,
            &self.gate,
            HttpGetOptions {
                max_bytes,
                timeout: Duration::from_secs(12),
                anonymous: cfg.anonymous_mode,
                https_only: false,
                block_private_ips: false, // user explicitly targets LAN/VPN remote client
                range_header: None,
                accept_gzip: false,
                follow_redirects: false,
            },
            pinned_cert_sha256,
        )
        .await
    }

    async fn lock_torrent_lifecycle(&self, ih: InfoHash) -> tokio::sync::OwnedMutexGuard<()> {
        let lock = {
            let mut map = self.torrent_lifecycle_locks.lock();
            Arc::clone(
                map.entry(ih)
                    .or_insert_with(|| Arc::new(tokio::sync::Mutex::new(()))),
            )
        };
        lock.lock_owned().await
    }

    pub async fn add_torrent_bytes(
        self: &Arc<Self>,
        bytes: &[u8],
        save_dir: Option<String>,
        priorities: Option<Vec<FilePriority>>,
        sequential: bool,
        start_immediately: bool,
    ) -> Result<String> {
        let meta = TorrentMeta::from_bencode(bytes)?;
        let ih = meta.info_hash;
        let ih_hex = meta.info_hash_hex();
        let _lifecycle = self.lock_torrent_lifecycle(ih).await;
        if self.torrents.read().contains_key(&ih) {
            return Ok(ih_hex);
        }

        let dir = save_dir
            .map(PathBuf::from)
            .unwrap_or_else(|| self.config.read().default_save_dir.clone());
        let prios = priorities
            .filter(|p| p.len() == meta.files.len())
            .unwrap_or_else(|| vec![FilePriority::Normal; meta.files.len()]);
        let parts_dir = self.config.read().state_dir.join("parts");
        let storage: Arc<dyn StorageBackend> =
            PosixStorage::new_with_parts_dir(dir.clone(), &meta, prios.clone(), Some(parts_dir))?;
        let have = vec![false; meta.piece_count()];
        let mut picker = PiecePicker::new(&meta, have, &prios);
        picker.sequential = sequential;

        let tracker_runtimes = build_tracker_runtimes(&meta.trackers);
        let (stop_tx, _stop_rx) = watch::channel(!start_immediately);
        let cfg = self.config.read().clone();
        let meta_arc = Arc::new(meta);

        let entry = Arc::new(TorrentEntry {
            info_hash: ih,
            info_hash_hex: ih_hex.clone(),
            expected_info_hash_v2: meta_arc.info_hash_v2,
            peer_id: RwLock::new(generate_peer_id(cfg.anonymous_mode)),
            save_dir: RwLock::new(dir),
            added_at_epoch_secs: now_secs(),
            paused: AtomicBool::new(!start_immediately),
            removed: Arc::new(AtomicBool::new(false)),
            sequential: AtomicBool::new(sequential),
            super_seed: AtomicBool::new(false),
            checking: AtomicBool::new(false),
            moving: AtomicBool::new(false),
            queued: AtomicBool::new(false),
            resume_dirty: AtomicBool::new(false),
            was_all_complete: AtomicBool::new(false),
            ephemeral_ram: false,
            direct_play_ram_mb: cfg.direct_play_ram_mb,
            error_message: Mutex::new(None),
            display_name: RwLock::new(meta_arc.name.clone()),
            magnet_uri: RwLock::new(meta_arc.to_magnet_uri()),
            meta: RwLock::new(Some(meta_arc.clone())),
            priorities: RwLock::new(prios),
            storage: RwLock::new(Some(storage.clone())),
            picker: Mutex::new(Some(picker)),
            trackers: Mutex::new(tracker_runtimes),
            web_seeds: RwLock::new(meta_arc.web_seeds.clone()),
            web_seed_inflight: AtomicBool::new(false),
            web_seed_cursor: AtomicUsize::new(0),
            web_seed_backoff: Mutex::new(HashMap::new()),
            known_peers: Mutex::new(HashSet::new()),
            tracker_peers: Mutex::new(HashSet::new()),
            pex_peers: Mutex::new(VecDeque::new()),
            dialing_peers: Mutex::new(HashMap::new()),
            next_dial_id: AtomicU64::new(0),
            peer_backoff: Mutex::new(HashMap::new()),
            bad_strikes: Mutex::new(HashMap::new()),
            banned_ips: Mutex::new(HashSet::new()),
            active_peers: Mutex::new(HashMap::new()),
            optimistic_peer: Mutex::new(None),
            dl_bytes_total: AtomicU64::new(0),
            ul_bytes_total: AtomicU64::new(0),
            dl_bytes_tick: AtomicU64::new(0),
            ul_bytes_tick: AtomicU64::new(0),
            dl_speed_bps: AtomicU64::new(0),
            ul_speed_bps: AtomicU64::new(0),
            seed_time_secs: AtomicU64::new(0),
            dl_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            ul_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            share_limits: Mutex::new(cfg.default_share_limits.clone()),
            dl_limiter: Mutex::new(RateLimiter::new(0)),
            ul_limiter: Mutex::new(RateLimiter::new(0)),
            piece_notify: Arc::new(Notify::new()),
            last_dht_query: Mutex::new(None),
            last_lsd_announce: Mutex::new(None),
            resume_write_lock: Arc::new(Mutex::new(())),
            resume_seq: Arc::new(AtomicU64::new(0)),
            resume_written_seq: Arc::new(AtomicU64::new(0)),
            meta_sidecar_saved: AtomicBool::new(false),
            meta_assembly_bytes: Arc::new(AtomicUsize::new(0)),
            meta_assembly_per_ip: Arc::new(Mutex::new(HashMap::new())),
            ram_commit_lock: Mutex::new(()),
            priority_update_lock: Arc::new(Mutex::new(())),
            priorities_version: Arc::new(AtomicU64::new(0)),
            stop_tx,
        });

        self.save_meta_sidecar_for_entry(&entry, &meta_arc);
        self.torrents.write().insert(ih, entry.clone());
        self.register_streaming(&entry, meta_arc.clone(), storage);
        self.save_resume(&entry);
        self.log("INFO", "torrent", &format!("Added '{}'", meta_arc.name));
        Ok(ih_hex)
    }

    pub async fn add_magnet(
        self: &Arc<Self>,
        magnet_uri: &str,
        save_dir: Option<String>,
        sequential: bool,
        start_immediately: bool,
    ) -> Result<String> {
        self.add_magnet_inner(magnet_uri, save_dir, sequential, start_immediately, false, 0)
            .await
    }

    /// Add a magnet strictly in RAM (zero disk writes) for Direct Play streaming.
    pub async fn add_direct_play_magnet(
        self: &Arc<Self>,
        magnet_uri: &str,
        ram_mb: usize,
    ) -> Result<String> {
        let mb = if ram_mb == 0 {
            self.config.read().direct_play_ram_mb
        } else {
            ram_mb
        };
        self.add_magnet_inner(magnet_uri, Some(":memory:".into()), true, true, true, mb)
            .await
    }

    async fn add_magnet_inner(
        self: &Arc<Self>,
        magnet_uri: &str,
        save_dir: Option<String>,
        sequential: bool,
        start_immediately: bool,
        ephemeral_ram: bool,
        ram_mb: usize,
    ) -> Result<String> {
        let magnet = MagnetLink::parse(magnet_uri)?;
        let ih = magnet.info_hash;
        let ih_hex = magnet.info_hash_hex();
        let _lifecycle = self.lock_torrent_lifecycle(ih).await;
        if self.torrents.read().contains_key(&ih) {
            return Ok(ih_hex);
        }

        let dir = save_dir
            .map(PathBuf::from)
            .unwrap_or_else(|| self.config.read().default_save_dir.clone());
        let tracker_tiers: Vec<Vec<String>> =
            magnet.trackers.iter().map(|t| vec![t.clone()]).collect();
        let (stop_tx, _stop_rx) = watch::channel(!start_immediately);
        let cfg = self.config.read().clone();
        let init_peers: HashSet<SocketAddr> = magnet.peers.into_iter().take(MAX_TRACKER_PEERS).collect();

        let entry = Arc::new(TorrentEntry {
            info_hash: ih,
            info_hash_hex: ih_hex.clone(),
            expected_info_hash_v2: magnet.info_hash_v2,
            peer_id: RwLock::new(generate_peer_id(cfg.anonymous_mode)),
            save_dir: RwLock::new(dir),
            added_at_epoch_secs: now_secs(),
            paused: AtomicBool::new(!start_immediately),
            removed: Arc::new(AtomicBool::new(false)),
            sequential: AtomicBool::new(sequential),
            super_seed: AtomicBool::new(false),
            checking: AtomicBool::new(false),
            moving: AtomicBool::new(false),
            queued: AtomicBool::new(false),
            resume_dirty: AtomicBool::new(false),
            was_all_complete: AtomicBool::new(false),
            ephemeral_ram,
            direct_play_ram_mb: ram_mb.max(4),
            error_message: Mutex::new(None),
            display_name: RwLock::new(
                magnet
                    .display_name
                    .unwrap_or_else(|| format!("Magnet {}", &ih_hex[..8])),
            ),
            magnet_uri: RwLock::new(magnet_uri.trim().to_string()),
            meta: RwLock::new(None),
            priorities: RwLock::new(Vec::new()),
            storage: RwLock::new(None),
            picker: Mutex::new(None),
            trackers: Mutex::new(build_tracker_runtimes(&tracker_tiers)),
            web_seeds: RwLock::new(magnet.web_seeds),
            web_seed_inflight: AtomicBool::new(false),
            web_seed_cursor: AtomicUsize::new(0),
            web_seed_backoff: Mutex::new(HashMap::new()),
            known_peers: Mutex::new(init_peers.clone()),
            tracker_peers: Mutex::new(init_peers),
            pex_peers: Mutex::new(VecDeque::new()),
            dialing_peers: Mutex::new(HashMap::new()),
            next_dial_id: AtomicU64::new(0),
            peer_backoff: Mutex::new(HashMap::new()),
            bad_strikes: Mutex::new(HashMap::new()),
            banned_ips: Mutex::new(HashSet::new()),
            active_peers: Mutex::new(HashMap::new()),
            optimistic_peer: Mutex::new(None),
            dl_bytes_total: AtomicU64::new(0),
            ul_bytes_total: AtomicU64::new(0),
            dl_bytes_tick: AtomicU64::new(0),
            ul_bytes_tick: AtomicU64::new(0),
            dl_speed_bps: AtomicU64::new(0),
            ul_speed_bps: AtomicU64::new(0),
            seed_time_secs: AtomicU64::new(0),
            dl_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            ul_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            share_limits: Mutex::new(cfg.default_share_limits.clone()),
            dl_limiter: Mutex::new(RateLimiter::new(0)),
            ul_limiter: Mutex::new(RateLimiter::new(0)),
            piece_notify: Arc::new(Notify::new()),
            last_dht_query: Mutex::new(None),
            last_lsd_announce: Mutex::new(None),
            resume_write_lock: Arc::new(Mutex::new(())),
            resume_seq: Arc::new(AtomicU64::new(0)),
            resume_written_seq: Arc::new(AtomicU64::new(0)),
            meta_sidecar_saved: AtomicBool::new(false),
            meta_assembly_bytes: Arc::new(AtomicUsize::new(0)),
            meta_assembly_per_ip: Arc::new(Mutex::new(HashMap::new())),
            ram_commit_lock: Mutex::new(()),
            priority_update_lock: Arc::new(Mutex::new(())),
            priorities_version: Arc::new(AtomicU64::new(0)),
            stop_tx,
        });

        self.torrents.write().insert(ih, entry.clone());
        if !ephemeral_ram {
            self.save_resume(&entry);
        }
        Ok(ih_hex)
    }

    pub fn add_peer(&self, info_hash_hex: &str, addr: SocketAddr) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        entry.add_tracker_peer(addr);
        entry.add_known_peer(addr, false);
        Ok(())
    }

    pub async fn pause(self: &Arc<Self>, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        entry.paused.store(true, Ordering::SeqCst);
        entry.set_stopped(true);
        disconnect_all_peers(&entry);
        entry.dl_speed_bps.store(0, Ordering::Relaxed);
        entry.ul_speed_bps.store(0, Ordering::Relaxed);
        self.save_resume(&entry);
        let s = self.clone();
        let e = entry.clone();
        tokio::spawn(async move {
            s.announce_event_all(&e, AnnounceEvent::Stopped).await;
        });
        Ok(())
    }

    pub async fn resume(&self, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        if entry.moving.load(Ordering::Acquire) {
            return Err(DriftError::InvalidArgument(
                "cannot resume while storage move is in progress".into(),
            ));
        }
        *entry.error_message.lock() = None;
        entry.paused.store(false, Ordering::SeqCst);
        if !self.gate.is_vpn_blocked() && !self.constraint_paused.load(Ordering::Relaxed) {
            entry.set_stopped(false);
        }
        for tr in entry.trackers.lock().iter_mut() {
            tr.next_announce = None;
        }
        self.save_resume(&entry);
        Ok(())
    }

    pub async fn pause_all(self: &Arc<Self>) {
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for e in entries {
            e.paused.store(true, Ordering::SeqCst);
            e.set_stopped(true);
            disconnect_all_peers(&e);
            self.save_resume(&e);
            let s = self.clone();
            let ec = e.clone();
            tokio::spawn(async move {
                s.announce_event_all(&ec, AnnounceEvent::Stopped).await;
            });
        }
    }

    pub async fn resume_all(&self) {
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        let allow = !self.gate.is_vpn_blocked() && !self.constraint_paused.load(Ordering::Relaxed);
        for e in entries {
            if e.moving.load(Ordering::Acquire) {
                continue;
            }
            *e.error_message.lock() = None;
            e.paused.store(false, Ordering::SeqCst);
            if allow {
                e.set_stopped(false);
            }
            for tr in e.trackers.lock().iter_mut() {
                tr.next_announce = None;
            }
            self.save_resume(&e);
        }
    }

    pub async fn remove(self: &Arc<Self>, info_hash_hex: &str, delete_files: bool) -> Result<()> {
        let ih = parse_info_hash(info_hash_hex)?;
        let lifecycle = self.lock_torrent_lifecycle(ih).await;
        let entry_opt = self.torrents.write().remove(&ih);
        let Some(entry) = entry_opt else {
            drop(lifecycle);
            self.torrent_lifecycle_locks
                .lock()
                .retain(|_, v| Arc::strong_count(v) > 1);
            return Err(DriftError::NotFound(info_hash_hex.into()));
        };
        entry.removed.store(true, Ordering::SeqCst);
        // Barrier: wait for any in-flight BEP 9 metadata install holding meta.write() to finish.
        drop(entry.meta.write());
        entry.set_stopped(true);
        disconnect_all_peers(&entry);
        self.streaming.unregister(&ih);
        let storage_opt = entry.storage.read().clone();
        if let Some(storage) = storage_opt {
            let _ = tokio::task::spawn_blocking(move || {
                storage.mark_removed();
                if delete_files {
                    let _ = storage.delete_files();
                }
            })
            .await;
        }
        let resume_dir = self.config.read().state_dir.join("resume");
        let resume_file = resume_dir.join(format!("{}.json", entry.info_hash_hex));
        let meta_file = resume_dir.join(format!("{}.meta.bin", entry.info_hash_hex));
        let parts_file = self
            .config
            .read()
            .state_dir
            .join("parts")
            .join(format!("{}.parts", entry.info_hash_hex));
        let wl = entry.resume_write_lock.clone();
        let ws = entry.resume_written_seq.clone();
        let _ = tokio::task::spawn_blocking(move || {
            let _guard = wl.lock();
            ws.store(u64::MAX, Ordering::SeqCst);
            let _ = fs::remove_file(resume_file);
            let _ = fs::remove_file(meta_file);
            let _ = fs::remove_file(parts_file);
        })
        .await;
        drop(lifecycle);
        self.torrent_lifecycle_locks
            .lock()
            .retain(|_, v| Arc::strong_count(v) > 1);
        let s = self.clone();
        tokio::spawn(async move {
            s.announce_event_all(&entry, AnnounceEvent::Stopped).await;
        });
        Ok(())
    }

    pub async fn move_torrent_storage(
        &self,
        info_hash_hex: &str,
        new_save_dir: String,
    ) -> Result<()> {
        let ih = parse_info_hash(info_hash_hex)?;
        let lifecycle = self.lock_torrent_lifecycle(ih).await;
        let entry = match self.find_entry(info_hash_hex) {
            Ok(e) => e,
            Err(e) => {
                drop(lifecycle);
                self.torrent_lifecycle_locks
                    .lock()
                    .retain(|_, v| Arc::strong_count(v) > 1);
                return Err(e);
            }
        };
        if entry.ephemeral_ram {
            return Err(DriftError::InvalidArgument(
                "cannot move RAM Direct Play torrent".into(),
            ));
        }
        let storage = entry
            .storage
            .read()
            .clone()
            .ok_or_else(|| DriftError::InvalidArgument("metadata not ready".into()))?;
        if entry.moving.swap(true, Ordering::SeqCst) {
            return Err(DriftError::InvalidArgument("storage move already in progress".into()));
        }
        struct MovingGuard(Arc<TorrentEntry>);
        impl Drop for MovingGuard {
            fn drop(&mut self) {
                self.0.moving.store(false, Ordering::SeqCst);
            }
        }
        let _moving_guard = MovingGuard(entry.clone());
        entry.set_stopped(true);
        disconnect_all_peers(&entry);

        let target = PathBuf::from(&new_save_dir);
        let resume_dir = self.config.read().state_dir.join("resume");
        let entry_c = entry.clone();
        let res = tokio::task::spawn_blocking(move || {
            storage.move_storage_with_commit(
                target,
                Box::new(move |new_canon| {
                    let seq = entry_c.resume_seq.fetch_add(1, Ordering::SeqCst) + 1;
                    let mut rec = entry_c.to_resume_record();
                    rec.save_dir = new_canon.to_string_lossy().to_string();
                    let json = serde_json::to_vec(&rec).map_err(|e| {
                        DriftError::InvalidArgument(format!(
                            "failed to serialize resume record before move commit: {e}"
                        ))
                    })?;
                    write_resume_bytes_checked(
                        resume_dir,
                        entry_c.info_hash_hex.clone(),
                        json,
                        seq,
                        entry_c.resume_write_lock.clone(),
                        entry_c.resume_written_seq.clone(),
                        entry_c.removed.clone(),
                    )?;
                    // Only mutate live save_dir AFTER durable resume write+dir fsync succeed.
                    *entry_c.save_dir.write() = new_canon.to_path_buf();
                    Ok(())
                }),
            )
        })
        .await
        .map_err(|e| DriftError::Network(e.to_string()))?;
        if res.is_ok() {
            entry.mark_resume_dirty();
            self.log("INFO", "storage", &format!("Moved '{}' to {new_save_dir}", entry.display_name.read()));
        }
        drop(_moving_guard);
        if !entry.removed.load(Ordering::SeqCst)
            && !entry.checking.load(Ordering::SeqCst)
            && !entry.paused.load(Ordering::SeqCst)
            && !self.gate.is_vpn_blocked()
            && !self.constraint_paused.load(Ordering::Relaxed)
            && entry.error_message.lock().is_none()
        {
            entry.set_stopped(false);
        }
        res
    }

    pub fn set_super_seeding(&self, info_hash_hex: &str, enabled: bool) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        entry.super_seed.store(enabled, Ordering::Relaxed);
        if let Some(ref mut p) = *entry.picker.lock() {
            p.set_super_seed(enabled);
        }
        self.save_resume(&entry);
        Ok(())
    }

    pub fn export_torrent_bytes(&self, info_hash_hex: &str) -> Result<Vec<u8>> {
        let entry = self.find_entry(info_hash_hex)?;
        let meta = entry
            .meta
            .read()
            .clone()
            .ok_or_else(|| DriftError::InvalidArgument("metadata not loaded yet".into()))?;
        Ok(meta.to_bencode())
    }

    pub async fn set_sequential(&self, info_hash_hex: &str, sequential: bool) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        entry.sequential.store(sequential, Ordering::Relaxed);
        if let Some(ref mut p) = *entry.picker.lock() {
            p.sequential = sequential;
        }
        self.save_resume(&entry);
        Ok(())
    }

    pub async fn set_file_priorities(
        &self,
        info_hash_hex: &str,
        priorities: Vec<FilePriority>,
    ) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        if entry.meta.read().is_none() {
            return Err(DriftError::InvalidArgument("metadata not loaded yet".into()));
        }
        let entry_c = entry.clone();
        let p_c = priorities.clone();
        let changed = tokio::task::spawn_blocking(move || -> Result<bool> {
            let _prio_guard = entry_c.priority_update_lock.lock();
            if entry_c.removed.load(Ordering::Acquire) {
                return Err(DriftError::InvalidArgument("torrent removed".into()));
            }
            let expected_len = entry_c
                .meta
                .read()
                .as_ref()
                .map(|m| m.files.len())
                .ok_or_else(|| DriftError::InvalidArgument("metadata not loaded yet".into()))?;
            if p_c.len() != expected_len {
                return Err(DriftError::InvalidArgument(format!(
                    "expected {expected_len} priorities, got {}",
                    p_c.len()
                )));
            }
            let prev_prios = entry_c.priorities.read().clone();
            if prev_prios == p_c {
                return Ok(false);
            }
            let unskipped_any = prev_prios.len() != p_c.len()
                || prev_prios
                    .iter()
                    .zip(p_c.iter())
                    .any(|(&old, &new)| old == FilePriority::Skip && new != FilePriority::Skip);
            let storage_opt = entry_c.storage.read().clone();
            if let Some(storage) = storage_opt {
                storage.update_priorities(&p_c)?;
            }
            *entry_c.priorities.write() = p_c.clone();
            if let Some(ref mut p) = *entry_c.picker.lock() {
                p.recompute_priorities(&p_c);
            }
            if unskipped_any {
                entry_c.priorities_version.fetch_add(1, Ordering::SeqCst);
            }
            Ok(true)
        })
        .await
        .map_err(|e| DriftError::Network(format!("update_priorities join error: {e}")))??;
        if changed {
            for peer in entry.active_peers.lock().values() {
                let _ = peer.cmd_tx.send(PeerCmd::ReevaluateInterest);
            }
            self.save_resume(&entry);
        }
        Ok(())
    }

    pub fn set_torrent_limits(&self, info_hash_hex: &str, dl_bps: u64, ul_bps: u64) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        entry.dl_limiter.lock().set_limit(dl_bps);
        entry.ul_limiter.lock().set_limit(ul_bps);
        self.save_resume(&entry);
        Ok(())
    }

    pub fn set_share_limits(&self, info_hash_hex: &str, limits: ShareLimits) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        *entry.share_limits.lock() = limits;
        self.save_resume(&entry);
        Ok(())
    }

    pub fn add_tracker(&self, info_hash_hex: &str, url: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        let trimmed = url.trim();
        if trimmed.is_empty() {
            return Err(DriftError::InvalidArgument("empty tracker URL".into()));
        }
        let already_complete = entry
            .picker
            .lock()
            .as_ref()
            .map(|p| p.is_all_complete())
            .unwrap_or(false);
        {
            let mut trackers = entry.trackers.lock();
            if !trackers.iter().any(|t| t.info.url == trimmed) {
                let tier = trackers.len();
                trackers.push(TrackerRuntime {
                    info: TrackerInfo {
                        url: trimmed.to_string(),
                        tier,
                        status: "Pending".into(),
                        seeders: 0,
                        leechers: 0,
                        last_announce_epoch_secs: None,
                    },
                    next_announce: None,
                    next_completed_attempt: None,
                    announced_started: false,
                    announced_completed: already_complete,
                });
            }
        }
        self.save_resume(&entry);
        Ok(())
    }

    pub fn remove_tracker(&self, info_hash_hex: &str, url: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        let trimmed = url.trim();
        entry.trackers.lock().retain(|t| t.info.url != trimmed);
        self.save_resume(&entry);
        Ok(())
    }

    /// Async hash recheck on a blocking thread; updates BOTH verified and failed pieces.
    pub fn recheck(self: &Arc<Self>, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        let storage = entry
            .storage
            .read()
            .clone()
            .ok_or_else(|| DriftError::InvalidArgument("metadata not ready".into()))?;
        if entry.checking.swap(true, Ordering::SeqCst) {
            return Ok(());
        }
        entry.set_stopped(true);
        disconnect_all_peers(&entry);
        let s = self.clone();
        let e = entry.clone();
        tokio::spawn(async move {
            let have = tokio::task::spawn_blocking(move || storage.verify_all())
                .await
                .unwrap_or_default();
            if let Some(ref mut p) = *e.picker.lock() {
                for (i, ok) in have.into_iter().enumerate() {
                    if ok {
                        p.mark_verified(i);
                    } else {
                        p.clear_piece(i);
                    }
                }
            }
            e.checking.store(false, Ordering::SeqCst);
            if !e.paused.load(Ordering::Relaxed)
                && !e.removed.load(Ordering::Relaxed)
                && !e.moving.load(Ordering::Acquire)
                && e.error_message.lock().is_none()
                && !s.gate.is_vpn_blocked()
                && !s.constraint_paused.load(Ordering::Relaxed)
            {
                e.set_stopped(false);
            }
            s.save_resume(&e);
            s.log("INFO", "recheck", &format!("Finished hash check for '{}'", e.display_name.read()));
        });
        Ok(())
    }

    pub fn force_reannounce(&self, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        for tr in entry.trackers.lock().iter_mut() {
            tr.next_announce = None;
        }
        *entry.last_dht_query.lock() = None;
        Ok(())
    }

    pub fn stream_url(&self, info_hash_hex: &str, file_index: usize) -> Result<String> {
        let entry = self.find_entry(info_hash_hex)?;
        let meta = entry
            .meta
            .read()
            .clone()
            .ok_or_else(|| DriftError::InvalidArgument("metadata not loaded yet".into()))?;
        let file = meta
            .files
            .get(file_index)
            .ok_or_else(|| DriftError::InvalidArgument("invalid file index".into()))?;
        let fname = file.relative_path.rsplit('/').next().unwrap_or("stream.bin");
        Ok(self.streaming.stream_url(&entry.info_hash_hex, file_index, fname))
    }

    pub async fn create_lan_cast_url(
        &self,
        bind_ip: &str,
        info_hash_hex: &str,
        file_index: usize,
        ttl_secs: u64,
    ) -> Result<String> {
        let entry = self.find_entry(info_hash_hex)?;
        let meta = entry
            .meta
            .read()
            .clone()
            .ok_or_else(|| DriftError::InvalidArgument("metadata not loaded yet".into()))?;
        let file = meta
            .files
            .get(file_index)
            .ok_or_else(|| DriftError::InvalidArgument("invalid file index".into()))?;
        let fname = file.relative_path.rsplit('/').next().unwrap_or("stream.bin");
        self.streaming
            .create_lan_cast_url(
                bind_ip,
                entry.info_hash,
                &entry.info_hash_hex,
                file_index,
                fname,
                ttl_secs,
                self.gate.clone(),
            )
            .await
            .map_err(|e| DriftError::Network(format!("LAN cast bind failed: {e}")))
    }

    pub fn snapshot(&self) -> SessionSnapshot {
        let vpn_blocked = self.gate.is_vpn_blocked();
        let cp = self.constraint_paused.load(Ordering::Relaxed);
        let mut torrents: Vec<TorrentSummary> = self
            .torrents
            .read()
            .values()
            .map(|e| e.summary(vpn_blocked, cp))
            .collect();
        torrents.sort_by_key(|t| std::cmp::Reverse(t.added_at_epoch_secs));
        SessionSnapshot {
            download_speed_bps: self.global_dl_speed.load(Ordering::Relaxed),
            upload_speed_bps: self.global_ul_speed.load(Ordering::Relaxed),
            total_downloaded_bytes: self.global_dl_total.load(Ordering::Relaxed),
            total_uploaded_bytes: self.global_ul_total.load(Ordering::Relaxed),
            download_history: self.global_dl_history.lock().iter().copied().collect(),
            upload_history: self.global_ul_history.lock().iter().copied().collect(),
            listen_port: self.listen_port,
            dht_nodes: self
                .dht
                .read()
                .as_ref()
                .map(|d| d.node_count() as u32)
                .unwrap_or(0),
            vpn_blocked,
            ip_filter_rules: self.gate.ip_filter_rule_count() as u32,
            blocklist_failed: self.blocklist_failed.load(Ordering::Acquire),
            blocklist_error: self.blocklist_error.lock().clone(),
            streaming_port: self.streaming.port,
            torrents,
        }
    }

    pub fn torrent_detail(&self, info_hash_hex: &str) -> Option<TorrentDetail> {
        let ih = parse_info_hash(info_hash_hex).ok()?;
        let entry = self.torrents.read().get(&ih).cloned()?;
        let vpn_blocked = self.gate.is_vpn_blocked();
        let cp = self.constraint_paused.load(Ordering::Relaxed);
        let summary = entry.summary(vpn_blocked, cp);
        let meta = entry.meta.read().clone();
        let prios = entry.priorities.read().clone();

        let (piece_length, piece_count, piece_states, files, comment, info_hash_v2, version) =
            if let Some(ref m) = meta {
                let picker = entry.picker.lock();
                let have = picker
                    .as_ref()
                    .map(|p| p.have_slice().to_vec())
                    .unwrap_or_default();
                let downloading: HashSet<usize> = picker
                    .as_ref()
                    .map(|p| p.downloading_piece_indices().into_iter().collect())
                    .unwrap_or_default();
                drop(picker);

                let mut states = vec![0u8; m.piece_count()];
                let mut file_infos = Vec::with_capacity(m.files.len());
                for f in &m.files {
                    let prio = prios.get(f.index).copied().unwrap_or(FilePriority::Normal);
                    let mut completed = 0u64;
                    if let Some((start, end)) = m.file_piece_range(f.index) {
                        for (offset, state) in states[start..=end].iter_mut().enumerate() {
                            let p = start + offset;
                            if prio == FilePriority::Skip || f.is_padding {
                                if *state == 0 {
                                    *state = 3;
                                }
                            } else if have.get(p).copied().unwrap_or(false) {
                                *state = 2;
                                let p_start = p as u64 * m.piece_length;
                                let p_end = p_start + m.piece_size(p);
                                let ov_s = p_start.max(f.offset);
                                let ov_e = p_end.min(f.offset + f.length);
                                if ov_e > ov_s {
                                    completed += ov_e - ov_s;
                                }
                            } else if downloading.contains(&p) {
                                *state = 1;
                            } else if *state == 3 {
                                *state = 0;
                            }
                        }
                    }
                    let prog = if f.length == 0 {
                        1.0
                    } else {
                        (completed as f32 / f.length as f32).clamp(0.0, 1.0)
                    };
                    file_infos.push(TorrentFileInfo {
                        index: f.index,
                        path: f.relative_path.clone(),
                        length: f.length,
                        completed_bytes: completed,
                        progress: prog,
                        priority: prio,
                    });
                }
                for (p, &h) in have.iter().enumerate() {
                    if h {
                        states[p] = 2;
                    }
                }
                (
                    m.piece_length,
                    m.piece_count(),
                    states,
                    file_infos,
                    m.comment.clone(),
                    m.info_hash_v2_hex(),
                    m.version,
                )
            } else {
                (0, 0, Vec::new(), Vec::new(), None, None, TorrentVersion::V1)
            };

        let peers: Vec<PeerInfo> = entry
            .active_peers
            .lock()
            .values()
            .map(|p| {
                let prog = if p.bits.is_empty() {
                    0.0
                } else {
                    p.bits.iter().filter(|&&b| b).count() as f32 / p.bits.len() as f32
                };
                PeerInfo {
                    addr: p.addr.to_string(),
                    client: p.client.clone(),
                    encrypted: p.encrypted,
                    incoming: p.incoming,
                    peer_choking: p.peer_choking,
                    peer_interested: p.peer_interested,
                    am_interested: p.am_interested,
                    progress: prog,
                    download_speed_bps: p.dl_speed_bps,
                    upload_speed_bps: p.ul_speed_bps,
                }
            })
            .collect();

        let magnet_uri = entry.magnet_uri.read().clone();
        let download_history = entry.dl_history.lock().iter().copied().collect();
        let upload_history = entry.ul_history.lock().iter().copied().collect();
        let trackers = entry.trackers.lock().iter().map(|t| t.info.clone()).collect();
        let share_limits = entry.share_limits.lock().clone();
        let download_limit_bps = entry.dl_limiter.lock().limit();
        let upload_limit_bps = entry.ul_limiter.lock().limit();

        Some(TorrentDetail {
            summary,
            magnet_uri,
            info_hash_v2,
            version,
            super_seeding: entry.super_seed.load(Ordering::Relaxed),
            piece_length,
            piece_count,
            piece_states,
            download_history,
            upload_history,
            files,
            peers,
            trackers,
            share_limits,
            download_limit_bps,
            upload_limit_bps,
            comment,
        })
    }

    pub fn shutdown(&self) {
        self.shutdown.store(true, Ordering::SeqCst);
        let _ = self.shutdown_tx.send(true);
        self.stop_dht();
        self.stop_lsd();
        self.stop_utp();
        self.streaming.shutdown();
        if let Some(mapping) = self.port_mapping.lock().take() {
            if let Ok(h) = tokio::runtime::Handle::try_current() {
                let gate = self.gate.clone();
                h.spawn(async move {
                    portmap::unmap_tcp_port(&mapping, None, &gate).await;
                });
            }
        }
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for e in entries {
            e.set_stopped(true);
            disconnect_all_peers(&e);
            self.save_resume_sync(&e);
        }
    }

    fn find_entry(&self, info_hash_hex: &str) -> Result<Arc<TorrentEntry>> {
        let ih = parse_info_hash(info_hash_hex)?;
        self.torrents
            .read()
            .get(&ih)
            .cloned()
            .ok_or_else(|| DriftError::NotFound(info_hash_hex.into()))
    }

    fn register_streaming(
        &self,
        entry: &Arc<TorrentEntry>,
        meta: Arc<TorrentMeta>,
        storage: Arc<dyn StorageBackend>,
    ) {
        if entry.removed.load(Ordering::SeqCst) {
            return;
        }
        let e_have = entry.clone();
        let st_have = storage.clone();
        let e_cursor = entry.clone();
        let st_cursor = storage.clone();
        let e_clear = entry.clone();
        let st_clear = storage.clone();
        let e_unskip = entry.clone();
        let st_unskip = storage.clone();
        let state_dir = self.config.read().state_dir.clone();
        let torrents_guard = self.torrents.read();
        if entry.removed.load(Ordering::SeqCst)
            || !torrents_guard
                .get(&entry.info_hash)
                .is_some_and(|cur| Arc::ptr_eq(cur, entry))
        {
            return;
        }
        self.streaming.register(Arc::new(StreamTarget {
            meta,
            storage,
            has_piece_fn: Arc::new(move |idx| {
                st_have.has_piece_present(idx)
                    && e_have
                        .picker
                        .lock()
                        .as_ref()
                        .map(|p| p.has_piece(idx))
                        .unwrap_or(false)
            }),
            set_cursor_fn: Arc::new(move |start, window| {
                st_cursor.set_protected_window(Some((start, start.saturating_add(window))));
                if let Some(ref mut p) = *e_cursor.picker.lock() {
                    p.set_stream_window(start, window);
                }
            }),
            clear_cursor_fn: Arc::new(move || {
                st_clear.set_protected_window(None);
                if let Some(ref mut p) = *e_clear.picker.lock() {
                    p.clear_stream_window();
                }
            }),
            ensure_unskipped_fn: Arc::new(move |file_idx, deadline| {
                // Fast-path: never block streaming or return 503 for files that are already wanted.
                if e_unskip
                    .priorities
                    .read()
                    .get(file_idx)
                    .is_some_and(|&p| p != FilePriority::Skip)
                {
                    return Ok(());
                }
                if Instant::now() >= deadline {
                    return Err("unskip timed out before acquiring lock".into());
                }
                let updated_opt = {
                    let Some(_prio_guard) = e_unskip.priority_update_lock.try_lock_until(deadline)
                    else {
                        return Err("unskip timed out waiting for lock".into());
                    };
                    if e_unskip.removed.load(Ordering::Acquire) {
                        return Err("torrent removed".into());
                    }
                    let candidate = {
                        let pg = e_unskip.priorities.read();
                        if pg.get(file_idx) == Some(&FilePriority::Skip) {
                            let mut next = pg.clone();
                            next[file_idx] = FilePriority::Normal;
                            Some(next)
                        } else {
                            None
                        }
                    };
                    if let Some(updated) = candidate {
                        if let Err(e) = st_unskip.update_priorities_until(&updated, Some(deadline)) {
                            log::warn!("ensure_unskipped_fn update_priorities failed: {e}");
                            return Err(e.to_string());
                        }
                        *e_unskip.priorities.write() = updated.clone();
                        if let Some(ref mut p) = *e_unskip.picker.lock() {
                            p.recompute_priorities(&updated);
                        }
                        e_unskip.priorities_version.fetch_add(1, Ordering::SeqCst);
                        Some(updated)
                    } else {
                        None
                    }
                };
                if updated_opt.is_some() {
                    for peer in e_unskip.active_peers.lock().values() {
                        let _ = peer.cmd_tx.send(PeerCmd::ReevaluateInterest);
                    }
                    if !e_unskip.ephemeral_ram {
                        let dir_bg = state_dir.join("resume");
                        let seq = e_unskip.resume_seq.fetch_add(1, Ordering::SeqCst) + 1;
                        if let Ok(json) = serde_json::to_vec(&e_unskip.to_resume_record()) {
                            write_resume_bytes(
                                dir_bg,
                                e_unskip.info_hash_hex.clone(),
                                json,
                                seq,
                                e_unskip.resume_write_lock.clone(),
                                e_unskip.resume_written_seq.clone(),
                                e_unskip.removed.clone(),
                            );
                        }
                    }
                }
                Ok(())
            }),
            piece_notify: entry.piece_notify.clone(),
            active_streams: AtomicUsize::new(0),
        }));
    }

    fn save_meta_sidecar_for_entry(&self, entry: &Arc<TorrentEntry>, meta: &Arc<TorrentMeta>) {
        if entry.ephemeral_ram || entry.removed.load(Ordering::SeqCst) {
            return;
        }
        let dir = self.config.read().state_dir.join("resume");
        let ih_hex = entry.info_hash_hex.clone();
        let meta_clone = meta.clone();
        let e = entry.clone();
        let write_sidecar = move || {
            if e.removed.load(Ordering::SeqCst) {
                return;
            }
            if fs::create_dir_all(&dir).is_err() {
                return;
            }
            let layers = meta_clone
                .piece_layers
                .iter()
                .map(|(root, hashes)| {
                    (
                        hex::encode(root),
                        hashes.iter().map(hex::encode).collect::<Vec<_>>(),
                    )
                })
                .collect::<Vec<_>>();
            let sidecar = MetaSidecar {
                raw_info: meta_clone.raw_info.clone(),
                piece_layers: layers,
            };
            let Ok(bytes) = serde_json::to_vec(&sidecar) else {
                return;
            };
            let path = dir.join(format!("{ih_hex}.meta.bin"));
            let tmp = dir.join(format!("{ih_hex}.meta.bin.{}.tmp", rand::random::<u32>()));
            let ok = (|| -> std::io::Result<()> {
                use std::io::Write;
                let mut f = fs::OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(&tmp)?;
                f.write_all(&bytes)?;
                f.sync_all()?;
                drop(f);
                let _rw = e.resume_write_lock.lock();
                if e.removed.load(Ordering::SeqCst) {
                    let _ = fs::remove_file(&tmp);
                    return Err(std::io::Error::new(std::io::ErrorKind::Interrupted, "removed"));
                }
                fs::rename(&tmp, &path)?;
                Ok(())
            })();
            if ok.is_ok() {
                e.meta_sidecar_saved.store(true, Ordering::Release);
                e.mark_resume_dirty();
            } else {
                let _ = fs::remove_file(&tmp);
            }
        };
        if let Ok(h) = tokio::runtime::Handle::try_current() {
            h.spawn_blocking(write_sidecar);
        } else {
            write_sidecar();
        }
    }

    fn save_resume_sync(&self, entry: &TorrentEntry) {
        if entry.ephemeral_ram || entry.removed.load(Ordering::SeqCst) {
            return;
        }
        if entry.moving.load(Ordering::Acquire) {
            entry.mark_resume_dirty();
            return;
        }
        let seq = entry.resume_seq.fetch_add(1, Ordering::SeqCst) + 1;
        let Ok(json) = serde_json::to_vec(&entry.to_resume_record()) else {
            return;
        };
        let dir = self.config.read().state_dir.join("resume");
        write_resume_bytes(
            dir,
            entry.info_hash_hex.clone(),
            json,
            seq,
            entry.resume_write_lock.clone(),
            entry.resume_written_seq.clone(),
            entry.removed.clone(),
        );
    }

    fn save_resume(&self, entry: &TorrentEntry) {
        if entry.ephemeral_ram || entry.removed.load(Ordering::SeqCst) {
            return;
        }
        if entry.moving.load(Ordering::Acquire) {
            entry.mark_resume_dirty();
            return;
        }
        // Reserve sequence number BEFORE snapshotting so a preempted snapshot never overwrites a newer one.
        let seq = entry.resume_seq.fetch_add(1, Ordering::SeqCst) + 1;
        let Ok(json) = serde_json::to_vec(&entry.to_resume_record()) else {
            return;
        };
        let dir = self.config.read().state_dir.join("resume");
        let ih_hex = entry.info_hash_hex.clone();
        let write_lock = entry.resume_write_lock.clone();
        let written_seq = entry.resume_written_seq.clone();
        let removed = entry.removed.clone();
        let write_fn = move || {
            write_resume_bytes(dir, ih_hex, json, seq, write_lock, written_seq, removed);
        };
        if let Ok(h) = tokio::runtime::Handle::try_current() {
            h.spawn_blocking(write_fn);
        } else {
            write_fn();
        }
    }

    fn load_resume_state(self: &Arc<Self>) {
        let state_dir = self.config.read().state_dir.clone();
        let dir = state_dir.join("resume");
        let parts_dir = state_dir.join("parts");
        let Ok(rd) = fs::read_dir(&dir) else {
            return;
        };
        let ram_mb = self.config.read().direct_play_ram_mb;
        for item in rd.flatten() {
            let path = item.path();
            if path.extension().and_then(|e| e.to_str()) != Some("json") {
                continue;
            }
            let Ok(bytes) = fs::read(&path) else {
                continue;
            };
            let Ok(rec) = serde_json::from_slice::<ResumeRecord>(&bytes) else {
                continue;
            };
            let Ok(ih) = parse_info_hash(&rec.info_hash_hex) else {
                continue;
            };
            let save_dir = PathBuf::from(&rec.save_dir);
            let mut init_err: Option<String> = None;
            let meta_sidecar_path = dir.join(format!("{}.meta.bin", rec.info_hash_hex));
            let mut migrated_from_inline = false;
            let mut sidecar_loaded = false;
            type RawInfoAndLayers = (Vec<u8>, Vec<(String, Vec<String>)>);
            let raw_and_layers: Option<RawInfoAndLayers> = fs::read(&meta_sidecar_path)
                .ok()
                .and_then(|mb| serde_json::from_slice::<MetaSidecar>(&mb).ok())
                .map(|s| {
                    sidecar_loaded = true;
                    (s.raw_info, s.piece_layers)
                })
                .or_else(|| {
                    migrated_from_inline = rec.raw_info.is_some();
                    rec.raw_info.clone().map(|r| (r, rec.piece_layers.clone()))
                });

            let (meta_opt, storage_opt, picker_opt, prios) = if let Some((raw, layers_vec)) = raw_and_layers {
                let mut piece_layers: BTreeMap<[u8; 32], Vec<[u8; 32]>> = BTreeMap::new();
                for (root_hex, layer_hexes) in &layers_vec {
                    if let Ok(root_b) = hex::decode(root_hex) {
                        if root_b.len() == 32 {
                            let mut root = [0u8; 32];
                            root.copy_from_slice(&root_b);
                            let mut hashes = Vec::with_capacity(layer_hexes.len());
                            for h_hex in layer_hexes {
                                if let Ok(hb) = hex::decode(h_hex) {
                                    if hb.len() == 32 {
                                        let mut h = [0u8; 32];
                                        h.copy_from_slice(&hb);
                                        hashes.push(h);
                                    }
                                }
                            }
                            piece_layers.insert(root, hashes);
                        }
                    }
                }
                match TorrentMeta::from_raw_info_with_layers(
                    raw,
                    Some(ih),
                    rec.trackers.clone(),
                    rec.web_seeds.clone(),
                    piece_layers,
                ) {
                    Ok(m) => {
                        let p = if rec.priorities.len() == m.files.len() {
                            rec.priorities.clone()
                        } else {
                            vec![FilePriority::Normal; m.files.len()]
                        };
                        let mut have = bitfield_from_bytes(&rec.have_bits, m.piece_count());
                        let st: Option<Arc<dyn StorageBackend>> =
                            match PosixStorage::new_with_parts_dir(
                                save_dir.clone(),
                                &m,
                                p.clone(),
                                Some(parts_dir.clone()),
                            ) {
                                Ok(s) => {
                                    // Clear have bits for deleted regular files so Drift never seeds zeros.
                                    s.prune_missing_have_bits(&mut have);
                                    Some(s as Arc<dyn StorageBackend>)
                                }
                                Err(e) => {
                                    init_err = Some(format!("Storage init error: {e}"));
                                    None
                                }
                            };
                        let mut pk = PiecePicker::new(&m, have, &p);
                        pk.sequential = rec.sequential;
                        pk.set_super_seed(rec.super_seeding);
                        (Some(Arc::new(m)), st, Some(pk), p)
                    }
                    Err(e) => {
                        init_err = Some(format!("Resume metadata error: {e}"));
                        (None, None, None, Vec::new())
                    }
                }
            } else {
                (None, None, None, Vec::new())
            };

            let start_paused = rec.paused || init_err.is_some();
            let (stop_tx, _stop_rx) = watch::channel(start_paused || self.gate.is_vpn_blocked());
            let anon = self.config.read().anonymous_mode;
            let was_all_complete = picker_opt.as_ref().is_some_and(|p| p.is_all_complete());
            let restored_v2_hash: Option<[u8; 32]> = meta_opt
                .as_ref()
                .and_then(|m| m.info_hash_v2)
                .or_else(|| {
                    rec.expected_info_hash_v2.as_deref().and_then(|h| {
                        let bytes = hex::decode(h).ok()?;
                        if bytes.len() == 32 {
                            let mut arr = [0u8; 32];
                            arr.copy_from_slice(&bytes);
                            Some(arr)
                        } else {
                            None
                        }
                    })
                })
                .or_else(|| {
                    rec.magnet_uri
                        .as_deref()
                        .and_then(|u| MagnetLink::parse(u).ok())
                        .and_then(|m| m.info_hash_v2)
                });
            let mut loaded_trackers = build_tracker_runtimes(&rec.trackers);
            if was_all_complete {
                for tr in &mut loaded_trackers {
                    tr.announced_completed = true;
                }
            }
            let entry = Arc::new(TorrentEntry {
                info_hash: ih,
                info_hash_hex: rec.info_hash_hex,
                expected_info_hash_v2: restored_v2_hash,
                peer_id: RwLock::new(generate_peer_id(anon)),
                save_dir: RwLock::new(save_dir),
                added_at_epoch_secs: rec.added_at_epoch_secs,
                paused: AtomicBool::new(start_paused),
                removed: Arc::new(AtomicBool::new(false)),
                sequential: AtomicBool::new(rec.sequential),
                super_seed: AtomicBool::new(rec.super_seeding),
                checking: AtomicBool::new(false),
                moving: AtomicBool::new(false),
                queued: AtomicBool::new(false),
                resume_dirty: AtomicBool::new(migrated_from_inline),
                was_all_complete: AtomicBool::new(was_all_complete),
                ephemeral_ram: false,
                direct_play_ram_mb: ram_mb,
                error_message: Mutex::new(init_err),
                display_name: RwLock::new(rec.name),
                magnet_uri: RwLock::new(rec.magnet_uri.unwrap_or_default()),
                meta: RwLock::new(meta_opt.clone()),
                priorities: RwLock::new(prios),
                storage: RwLock::new(storage_opt.clone()),
                picker: Mutex::new(picker_opt),
                trackers: Mutex::new(loaded_trackers),
                web_seeds: RwLock::new(rec.web_seeds),
                web_seed_inflight: AtomicBool::new(false),
                web_seed_cursor: AtomicUsize::new(0),
                web_seed_backoff: Mutex::new(HashMap::new()),
                known_peers: Mutex::new(HashSet::new()),
                tracker_peers: Mutex::new(HashSet::new()),
                pex_peers: Mutex::new(VecDeque::new()),
                dialing_peers: Mutex::new(HashMap::new()),
            next_dial_id: AtomicU64::new(0),
                peer_backoff: Mutex::new(HashMap::new()),
                bad_strikes: Mutex::new(HashMap::new()),
                banned_ips: Mutex::new(HashSet::new()),
                active_peers: Mutex::new(HashMap::new()),
                optimistic_peer: Mutex::new(None),
                dl_bytes_total: AtomicU64::new(rec.downloaded_bytes),
                ul_bytes_total: AtomicU64::new(rec.uploaded_bytes),
                dl_bytes_tick: AtomicU64::new(0),
                ul_bytes_tick: AtomicU64::new(0),
                dl_speed_bps: AtomicU64::new(0),
                ul_speed_bps: AtomicU64::new(0),
                seed_time_secs: AtomicU64::new(rec.seed_time_secs),
                dl_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
                ul_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
                share_limits: Mutex::new(rec.share_limits),
                dl_limiter: Mutex::new(RateLimiter::new(rec.download_limit_bps)),
                ul_limiter: Mutex::new(RateLimiter::new(rec.upload_limit_bps)),
                piece_notify: Arc::new(Notify::new()),
                last_dht_query: Mutex::new(None),
                last_lsd_announce: Mutex::new(None),
                resume_write_lock: Arc::new(Mutex::new(())),
                resume_seq: Arc::new(AtomicU64::new(0)),
                resume_written_seq: Arc::new(AtomicU64::new(0)),
                meta_sidecar_saved: AtomicBool::new(sidecar_loaded),
                meta_assembly_bytes: Arc::new(AtomicUsize::new(0)),
                meta_assembly_per_ip: Arc::new(Mutex::new(HashMap::new())),
                ram_commit_lock: Mutex::new(()),
                priority_update_lock: Arc::new(Mutex::new(())),
                priorities_version: Arc::new(AtomicU64::new(rec.priorities_version)),
                stop_tx,
            });
            if migrated_from_inline {
                if let Some(ref m) = meta_opt {
                    self.save_meta_sidecar_for_entry(&entry, m);
                }
            }
            self.torrents.write().insert(ih, entry.clone());
            if let (Some(m), Some(st)) = (meta_opt, storage_opt) {
                self.register_streaming(&entry, m, st);
            }
        }
    }

    async fn on_tick(self: &Arc<Self>, ticks: u64) {
        let cfg = self.config.read().clone();
        let vpn_blocked = self.gate.is_vpn_blocked();
        let cp = self.constraint_paused.load(Ordering::Relaxed);
        let mut entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        entries.sort_by_key(|e| e.added_at_epoch_secs);

        let mut total_dl = 0u64;
        let mut total_ul = 0u64;
        let mut active_dl_count = 0usize;
        let mut active_seed_count = 0usize;

        for entry in &entries {
            let dl_tick = entry.dl_bytes_tick.swap(0, Ordering::Relaxed);
            let ul_tick = entry.ul_bytes_tick.swap(0, Ordering::Relaxed);
            if ul_tick > 0 {
                entry.mark_resume_dirty();
            }
            entry.dl_speed_bps.store(dl_tick, Ordering::Relaxed);
            entry.ul_speed_bps.store(ul_tick, Ordering::Relaxed);
            push_history(&mut entry.dl_history.lock(), dl_tick);
            push_history(&mut entry.ul_history.lock(), ul_tick);
            total_dl += dl_tick;
            total_ul += ul_tick;

            {
                let mut peers = entry.active_peers.lock();
                peers.retain(|_, p| !p.cmd_tx.is_closed());
                for peer in peers.values_mut() {
                    peer.dl_speed_bps = peer.dl_bytes_tick;
                    peer.ul_speed_bps = peer.ul_bytes_tick;
                    peer.dl_bytes_tick = 0;
                    peer.ul_bytes_tick = 0;
                }
            }

            if let Some(ref mut p) = *entry.picker.lock() {
                p.expire_stale_requests(30);
            }

            if ticks.is_multiple_of(30) && entry.resume_dirty.swap(false, Ordering::AcqRel) {
                self.save_resume(entry);
            }

            if entry.paused.load(Ordering::Relaxed)
                || entry.checking.load(Ordering::Relaxed)
                || entry.moving.load(Ordering::Relaxed)
                || entry.error_message.lock().is_some()
                || vpn_blocked
                || cp
            {
                entry.queued.store(false, Ordering::Relaxed);
                continue;
            }

            let is_complete = entry
                .picker
                .lock()
                .as_ref()
                .map(|p| p.is_selected_complete())
                .unwrap_or(false);

            let (now_queued, seed_active) = if is_complete {
                if active_seed_count >= cfg.max_active_seeds {
                    (true, false)
                } else {
                    (false, true)
                }
            } else if active_dl_count >= cfg.max_active_downloads {
                (true, false)
            } else {
                (false, false)
            };

            let was_queued = entry.queued.swap(now_queued, Ordering::Relaxed);
            if now_queued {
                if !was_queued {
                    entry.set_stopped(true);
                    disconnect_all_peers(entry);
                    entry.dl_speed_bps.store(0, Ordering::Relaxed);
                    entry.ul_speed_bps.store(0, Ordering::Relaxed);
                }
                continue;
            } else if was_queued
                && !entry.paused.load(Ordering::Relaxed)
                && !entry.checking.load(Ordering::Relaxed)
                && !vpn_blocked
                && !cp
            {
                entry.set_stopped(false);
            }

            if seed_active {
                let seed_secs = entry.seed_time_secs.fetch_add(1, Ordering::Relaxed) + 1;
                if seed_secs == 1 || seed_secs.is_multiple_of(30) {
                    entry.mark_resume_dirty();
                }
                let limits = entry.share_limits.lock().clone();
                let dl_total = entry.dl_bytes_total.load(Ordering::Relaxed);
                let completed_bytes = entry
                    .picker
                    .lock()
                    .as_ref()
                    .map(|p| p.completed_selected_bytes())
                    .unwrap_or(0);
                let denom = dl_total.max(completed_bytes);
                let ul_total = entry.ul_bytes_total.load(Ordering::Relaxed);
                let ratio = if denom > 0 {
                    ul_total as f64 / denom as f64
                } else {
                    0.0
                };
                let ratio_hit = limits.max_ratio > 0.0 && denom > 0 && ratio >= limits.max_ratio;
                let time_hit =
                    limits.max_seed_time_secs > 0 && seed_secs >= limits.max_seed_time_secs;
                if ratio_hit || time_hit {
                    entry.paused.store(true, Ordering::SeqCst);
                    entry.queued.store(false, Ordering::Relaxed);
                    entry.set_stopped(true);
                    disconnect_all_peers(entry);
                    self.save_resume(entry);
                    self.log(
                        "INFO",
                        "ratio",
                        &format!("Paused '{}' after reaching share limit", entry.display_name.read()),
                    );
                    continue;
                }
                active_seed_count += 1;
            } else {
                active_dl_count += 1;
            }

            // Tit-for-tat unchoking every 10s (optimistic rotation every 30s).
            if ticks.is_multiple_of(10) {
                run_tit_for_tat(entry, is_complete, ticks.is_multiple_of(30));
            }

            // Per-tracker announce lifecycle respecting tracker interval & min_interval.
            {
                let s = self.clone();
                let e = entry.clone();
                tokio::spawn(async move {
                    s.announce_due_trackers(&e, is_complete).await;
                });
            }

            // DHT lookup (strictly skipped for BEP 27 private torrents).
            if cfg.enable_dht && !entry.is_private() {
                let should_dht = entry
                    .last_dht_query
                    .lock()
                    .map(|t| t.elapsed() >= Duration::from_secs(60))
                    .unwrap_or(true);
                if should_dht {
                    *entry.last_dht_query.lock() = Some(Instant::now());
                    if let Some(dht) = self.dht.read().clone() {
                        let ih = entry.info_hash;
                        tokio::spawn(async move {
                            dht.get_peers(ih, true).await;
                        });
                    }
                }
            }

            // BEP 14 LSD multicast announce (strictly skipped on private/VPN/proxy).
            if cfg.enable_lsd && !entry.is_private() {
                let should_lsd = entry
                    .last_lsd_announce
                    .lock()
                    .map(|t| t.elapsed() >= Duration::from_secs(300))
                    .unwrap_or(true);
                if should_lsd {
                    *entry.last_lsd_announce.lock() = Some(Instant::now());
                    if let Some(lsd) = self.lsd.read().clone() {
                        let ih = entry.info_hash;
                        let priv_flag = entry.is_private();
                        tokio::spawn(async move {
                            lsd.announce(ih, priv_flag).await;
                        });
                    }
                }
            }

            // BEP 19 WebSeed helper (fetches next wanted piece with URL rotation, backoff & rate limit).
            if !is_complete && cfg.enable_web_seeds && !entry.web_seed_inflight.load(Ordering::Relaxed) {
                let ws_url = {
                    let seeds = entry.web_seeds.read();
                    if seeds.is_empty() {
                        None
                    } else {
                        let now = Instant::now();
                        let bo = entry.web_seed_backoff.lock();
                        let start = entry.web_seed_cursor.fetch_add(1, Ordering::Relaxed);
                        (0..seeds.len())
                            .map(|offset| &seeds[(start + offset) % seeds.len()])
                            .find(|u| bo.get(*u).map(|&(_, until)| now >= until).unwrap_or(true))
                            .cloned()
                    }
                };
                let meta_opt = entry.meta.read().clone();
                if let (Some(url), Some(meta)) = (ws_url, meta_opt) {
                    if let Some(piece_idx) = entry
                        .picker
                        .lock()
                        .as_ref()
                        .and_then(|pk| pk.next_wanted_piece())
                    {
                        if let Some(storage) = entry.storage.read().clone() {
                            entry.web_seed_inflight.store(true, Ordering::SeqCst);
                            let s = self.clone();
                            let e = entry.clone();
                            tokio::spawn(async move {
                                struct WebSeedGuard(Arc<TorrentEntry>);
                                impl Drop for WebSeedGuard {
                                    fn drop(&mut self) {
                                        self.0.web_seed_inflight.store(false, Ordering::SeqCst);
                                    }
                                }
                                let _ws_guard = WebSeedGuard(e.clone());
                                let mut ws_stop_rx = e.stop_tx.subscribe();
                                let res = tokio::select! {
                                    biased;
                                    _ = ws_stop_rx.wait_for(|v| *v) => return,
                                    r = webseed::fetch_piece(
                                        &url,
                                        &meta,
                                        piece_idx,
                                        &s.gate,
                                        cfg.anonymous_mode,
                                        cfg.https_only_trackers,
                                        !cfg.allow_private_web_seeds,
                                    ) => r,
                                };
                                match res {
                                    Ok(data) => {
                                        e.web_seed_backoff.lock().remove(&url);
                                        let len = data.len() as u64;
                                        let mut remaining = len;
                                        while remaining > 0 {
                                            let chunk = remaining.min(64 * 1024);
                                            if !throttle_cancellable(
                                                &s.global_dl_limiter,
                                                &e.dl_limiter,
                                                chunk,
                                                &mut ws_stop_rx,
                                            )
                                            .await
                                            {
                                                return;
                                            }
                                            remaining -= chunk;
                                        }
                                        if e.removed.load(Ordering::Relaxed)
                                            || e.paused.load(Ordering::Relaxed)
                                            || e.checking.load(Ordering::Relaxed)
                                            || s.gate.is_vpn_blocked()
                                            || s.constraint_paused.load(Ordering::Relaxed)
                                            || s.shutdown.load(Ordering::Relaxed)
                                        {
                                            return;
                                        }
                                        let st_w = storage.clone();
                                        let e_ram = e.clone();
                                        let wres = tokio::task::spawn_blocking(move || {
                                            if e_ram.ephemeral_ram {
                                                let _rc = e_ram.ram_commit_lock.lock();
                                                let ev = st_w.write_piece_returning_evicted(piece_idx, &data)?;
                                                let mut pg = e_ram.picker.lock();
                                                if let Some(ref mut p) = *pg {
                                                    for ev_id in &ev {
                                                        p.clear_piece(*ev_id);
                                                    }
                                                    if st_w.has_piece_present(piece_idx) {
                                                        p.mark_verified(piece_idx);
                                                    } else {
                                                        p.mark_corrupt(piece_idx);
                                                    }
                                                }
                                                Ok::<(Vec<usize>, bool), DriftError>((ev, true))
                                            } else {
                                                let ev = st_w.write_piece_returning_evicted(piece_idx, &data)?;
                                                Ok((ev, false))
                                            }
                                        })
                                        .await;
                                        match wres {
                                            Ok(Ok((evicted, ram_committed))) => {
                                                e.dl_bytes_total.fetch_add(len, Ordering::Relaxed);
                                                e.dl_bytes_tick.fetch_add(len, Ordering::Relaxed);
                                                s.global_dl_total.fetch_add(len, Ordering::Relaxed);
                                                let all_done = {
                                                    let mut pg = e.picker.lock();
                                                    if let Some(ref mut p) = *pg {
                                                        if !ram_committed {
                                                            for ev in evicted {
                                                                p.clear_piece(ev);
                                                            }
                                                            p.mark_verified(piece_idx);
                                                        }
                                                        p.is_selected_complete()
                                                    } else {
                                                        false
                                                    }
                                                };
                                                e.piece_notify.notify_waiters();
                                                if !e.ephemeral_ram {
                                                    for p in e.active_peers.lock().values() {
                                                        let _ = p.cmd_tx.send(PeerCmd::Have(piece_idx as u32));
                                                    }
                                                }
                                                if all_done {
                                                    let st_z = storage.clone();
                                                    let _ = tokio::task::spawn_blocking(move || {
                                                        st_z.materialize_zero_length_files()
                                                    })
                                                    .await;
                                                    e.mark_resume_dirty();
                                                    s.save_resume(&e);
                                                } else {
                                                    e.mark_resume_dirty();
                                                }
                                            }
                                            Ok(Err(err)) => {
                                                pause_on_disk_error(&e, err);
                                                s.save_resume(&e);
                                            }
                                            Err(_) => {}
                                        }
                                    }
                                    Err(_) => {
                                        let mut bo = e.web_seed_backoff.lock();
                                        let fails = bo.get(&url).map(|&(f, _)| f + 1).unwrap_or(1);
                                        let delay_secs = (5u64 * (1u64 << fails.min(6))).min(300);
                                        bo.insert(url, (fails, Instant::now() + Duration::from_secs(delay_secs)));
                                    }
                                }
                            });
                        }
                    }
                }
            }

            // Dial known peers up to MAX_PEERS_PER_TORRENT counting in-flight dials (sequential locks).
            let current_active = entry.active_peers.lock().len();
            let current_dialing = entry.dialing_peers.lock().len();
            let total_slots = current_active.saturating_add(current_dialing);
            if total_slots < MAX_PEERS_PER_TORRENT {
                let budget = (MAX_PEERS_PER_TORRENT - total_slots).min(6);
                let known_snapshot: Vec<SocketAddr> =
                    entry.known_peers.lock().iter().copied().collect();
                let private_tracker_snapshot: Option<HashSet<SocketAddr>> = if entry.is_private() {
                    Some(entry.tracker_peers.lock().clone())
                } else {
                    None
                };
                let (active_addrs, mut ip_counts): (HashSet<SocketAddr>, HashMap<IpAddr, usize>) = {
                    let guard = entry.active_peers.lock();
                    let mut counts: HashMap<IpAddr, usize> = HashMap::new();
                    for a in guard.keys() {
                        *counts.entry(a.ip()).or_insert(0) += 1;
                    }
                    (guard.keys().copied().collect(), counts)
                };
                let candidates: Vec<(SocketAddr, u64)> = {
                    let mut dialing = entry.dialing_peers.lock();
                    for a in dialing.keys() {
                        *ip_counts.entry(a.ip()).or_insert(0) += 1;
                    }
                    let mut list = Vec::new();
                    for addr in known_snapshot {
                        if list.len() >= budget {
                            break;
                        }
                        if private_tracker_snapshot
                            .as_ref()
                            .is_some_and(|tp| !tp.contains(&addr))
                        {
                            continue;
                        }
                        let ip = addr.ip();
                        let ip_cap = if ip.is_loopback() { 16 } else { MAX_PEERS_PER_IP_TORRENT };
                        if ip_counts.get(&ip).copied().unwrap_or(0) >= ip_cap {
                            continue;
                        }
                        if !active_addrs.contains(&addr)
                            && !dialing.contains_key(&addr)
                            && !self.gate.is_ip_blocked(ip)
                            && !entry.is_banned(ip)
                            && !entry.is_backed_off(&addr)
                        {
                            let dial_id = entry.next_dial_id.fetch_add(1, Ordering::Relaxed) + 1;
                            dialing.insert(addr, dial_id);
                            *ip_counts.entry(ip).or_insert(0) += 1;
                            list.push((addr, dial_id));
                        }
                    }
                    list
                };
                for (addr, dial_id) in candidates {
                    let s = self.clone();
                    let e = entry.clone();
                    tokio::spawn(async move {
                        if s.dial_peer(e.clone(), addr).await.is_err() {
                            e.record_dial_failure(addr);
                        }
                        let mut d = e.dialing_peers.lock();
                        if d.get(&addr).copied() == Some(dial_id) {
                            d.remove(&addr);
                        }
                    });
                }
            }
        }

        self.global_dl_speed.store(total_dl, Ordering::Relaxed);
        self.global_ul_speed.store(total_ul, Ordering::Relaxed);
        push_history(&mut self.global_dl_history.lock(), total_dl);
        push_history(&mut self.global_ul_history.lock(), total_ul);
    }

    async fn announce_event_all(self: &Arc<Self>, entry: &Arc<TorrentEntry>, event: AnnounceEvent) {
        let cfg = self.config.read().clone();
        let urls: Vec<String> = entry.trackers.lock().iter().map(|t| t.info.url.clone()).collect();
        let left = entry
            .picker
            .lock()
            .as_ref()
            .map(|p| p.remaining_all_bytes())
            .unwrap_or(1);
        let peer_id = *entry.peer_id.read();
        let hide_port = cfg.anonymous_mode || self.gate.proxy_config().blocks_direct_peers();
        let params = AnnounceParams {
            info_hash: entry.info_hash,
            peer_id,
            port: if hide_port { 0 } else { self.listen_port },
            uploaded: entry.ul_bytes_total.load(Ordering::Relaxed),
            downloaded: entry.dl_bytes_total.load(Ordering::Relaxed),
            left,
            event,
            num_want: if event == AnnounceEvent::Stopped { 0 } else { 50 },
            anonymous: cfg.anonymous_mode,
            https_only: cfg.https_only_trackers,
            allow_private_ips: false,
        };
        for url in urls {
            if self.gate.is_vpn_blocked() {
                break;
            }
            let _ = tracker::announce(&url, &params, &self.gate).await;
        }
    }

    async fn announce_due_trackers(self: &Arc<Self>, entry: &Arc<TorrentEntry>, _sel_complete: bool) {
        let cfg = self.config.read().clone();
        let now = Instant::now();
        // Full-swarm completion determines BEP 3 Completed events (not selective Skip completion).
        let is_all_complete = entry
            .picker
            .lock()
            .as_ref()
            .is_some_and(|p| p.is_all_complete());
        let transitioned_complete = if is_all_complete {
            !entry.was_all_complete.swap(true, Ordering::SeqCst)
        } else {
            false
        };
        // BEP 12 multi-tracker tier ordering: group due trackers by tier.
        let due_by_tier: std::collections::BTreeMap<usize, Vec<(String, AnnounceEvent)>> = {
            let mut trs = entry.trackers.lock();
            let mut out: std::collections::BTreeMap<usize, Vec<(String, AnnounceEvent)>> =
                std::collections::BTreeMap::new();
            for tr in trs.iter_mut() {
                let need_completed = (transitioned_complete || (is_all_complete && !tr.announced_completed))
                    && tr.announced_started
                    && !tr.announced_completed
                    && tr.next_completed_attempt.map(|t| now >= t).unwrap_or(true);
                let time_due = tr.next_announce.map(|t| now >= t).unwrap_or(true);
                if need_completed {
                    tr.next_completed_attempt = Some(now + Duration::from_secs(60));
                    tr.next_announce = Some(now + Duration::from_secs(60));
                    out.entry(tr.info.tier)
                        .or_default()
                        .push((tr.info.url.clone(), AnnounceEvent::Completed));
                } else if time_due {
                    let ev = if !tr.announced_started {
                        AnnounceEvent::Started
                    } else {
                        AnnounceEvent::None
                    };
                    tr.next_announce = Some(now + Duration::from_secs(120));
                    out.entry(tr.info.tier)
                        .or_default()
                        .push((tr.info.url.clone(), ev));
                }
            }
            out
        };
        if due_by_tier.is_empty() {
            return;
        }
        let left = entry
            .picker
            .lock()
            .as_ref()
            .map(|p| p.remaining_all_bytes())
            .unwrap_or(1);
        let peer_id = *entry.peer_id.read();
        let hide_port = cfg.anonymous_mode || self.gate.proxy_config().blocks_direct_peers();
        let announce_port = if hide_port { 0 } else { self.listen_port };
        for (tier, tier_trackers) in due_by_tier {
            let mut tier_succeeded = false;
            for (url, event) in tier_trackers {
                if tier_succeeded {
                    // BEP 12: once one tracker in this tier succeeds, skip fallback trackers in the same tier.
                    break;
                }
                if entry.paused.load(Ordering::Relaxed)
                    || entry.queued.load(Ordering::Relaxed)
                    || entry.removed.load(Ordering::Relaxed)
                    || self.constraint_paused.load(Ordering::Relaxed)
                    || self.gate.is_vpn_blocked()
                {
                    return;
                }
                let params = AnnounceParams {
                    info_hash: entry.info_hash,
                    peer_id,
                    port: announce_port,
                    uploaded: entry.ul_bytes_total.load(Ordering::Relaxed),
                    downloaded: entry.dl_bytes_total.load(Ordering::Relaxed),
                    left,
                    event,
                    num_want: 50,
                    anonymous: cfg.anonymous_mode,
                    https_only: cfg.https_only_trackers,
                    allow_private_ips: false,
                };
                match tracker::announce(&url, &params, &self.gate).await {
                    Ok(resp) => {
                        tier_succeeded = true;
                        for p in resp.peers {
                            if !self.gate.is_ip_blocked(p.ip()) {
                                entry.add_tracker_peer(p);
                                entry.add_known_peer(p, false);
                            }
                        }
                        let wait = resp.interval.max(resp.min_interval).max(Duration::from_secs(30));
                        let next_due = Instant::now() + wait;
                        let mut trs = entry.trackers.lock();
                        for t in trs.iter_mut() {
                            if t.info.url == url {
                                t.info.status = "Working".into();
                                t.info.seeders = resp.seeders;
                                t.info.leechers = resp.leechers;
                                t.info.last_announce_epoch_secs = Some(now_secs());
                                t.announced_started = true;
                                if event == AnnounceEvent::Completed {
                                    t.announced_completed = true;
                                }
                                t.next_announce = Some(next_due);
                            } else if t.info.tier >= tier {
                                // Advance skipped same-tier siblings and lower-priority tiers so they
                                // do not wake up after 120s while a higher-priority tier is healthy.
                                t.next_announce = Some(next_due);
                            }
                        }
                    }
                    Err(e) => {
                        let mut trs = entry.trackers.lock();
                        if let Some(t) = trs.iter_mut().find(|t| t.info.url == url) {
                            t.info.status = format!("Error: {e}");
                            t.info.last_announce_epoch_secs = Some(now_secs());
                            t.next_announce = Some(Instant::now() + Duration::from_secs(120));
                            if event == AnnounceEvent::Completed {
                                t.next_completed_attempt = Some(Instant::now() + Duration::from_secs(120));
                            }
                        }
                    }
                }
            }
            if tier_succeeded {
                // BEP 12: stop processing lower-priority tiers once a tier succeeds.
                break;
            }
        }
    }

    async fn dial_peer(self: &Arc<Self>, entry: Arc<TorrentEntry>, addr: SocketAddr) -> Result<()> {
        if entry.paused.load(Ordering::Relaxed)
            || entry.removed.load(Ordering::Relaxed)
            || entry.queued.load(Ordering::Relaxed)
            || entry.checking.load(Ordering::Relaxed)
            || self.constraint_paused.load(Ordering::Relaxed)
        {
            return Ok(());
        }
        let cfg = self.config.read().clone();
        let via_proxy = self.gate.proxy_config().is_active_for_peers();
        let mut stop_rx = entry.stop_tx.subscribe();
        let stream = match tokio::select! {
            biased;
            _ = stop_rx.wait_for(|v| *v) => {
                return Err(DriftError::Network("dial cancelled".into()));
            }
            r = connect_peer_tcp(&self.gate, addr, Duration::from_secs(5)) => r,
        } {
            Ok(tcp) => match cfg.encryption {
                EncryptionMode::Off => PeerStream::plain(tcp),
                EncryptionMode::Require => {
                    tokio::select! {
                        biased;
                        _ = stop_rx.wait_for(|v| *v) => {
                            return Err(DriftError::Network("dial cancelled".into()));
                        }
                        res = tokio::time::timeout(
                            Duration::from_secs(5),
                            initiate_mse(tcp, &entry.info_hash, false),
                        ) => {
                            res.map_err(|_| DriftError::Network("MSE handshake timed out".into()))??
                        }
                    }
                }
                EncryptionMode::Prefer => {
                    let mse_res = tokio::select! {
                        biased;
                        _ = stop_rx.wait_for(|v| *v) => {
                            return Err(DriftError::Network("dial cancelled".into()));
                        }
                        r = tokio::time::timeout(
                            Duration::from_secs(4),
                            initiate_mse(tcp, &entry.info_hash, true),
                        ) => r,
                    };
                    match mse_res {
                        Ok(Ok(ps)) => ps,
                        _ => {
                            let tcp2 = tokio::select! {
                                biased;
                                _ = stop_rx.wait_for(|v| *v) => {
                                    return Err(DriftError::Network("dial cancelled".into()));
                                }
                                r = connect_peer_tcp(&self.gate, addr, Duration::from_secs(5)) => r?,
                            };
                            PeerStream::plain(tcp2)
                        }
                    }
                }
            },
            Err(tcp_err) => {
                // Optional µTP fallback when enabled and no proxy blocks direct UDP.
                if cfg.enable_utp && !self.gate.proxy_config().blocks_direct_peers() {
                    let ep_opt = self.utp.read().clone();
                    if let Some(ep) = ep_opt {
                        let conn = tokio::select! {
                            biased;
                            _ = stop_rx.wait_for(|v| *v) => {
                                return Err(DriftError::Network("uTP dial cancelled".into()));
                            }
                            r = ep.connect(addr, Duration::from_secs(4)) => r?,
                        };
                        match cfg.encryption {
                            EncryptionMode::Off => PeerStream::plain_io(Box::new(conn.into_stream())),
                            EncryptionMode::Require => {
                                tokio::select! {
                                    biased;
                                    _ = stop_rx.wait_for(|v| *v) => {
                                        return Err(DriftError::Network("uTP dial cancelled".into()));
                                    }
                                    res = tokio::time::timeout(
                                        Duration::from_secs(5),
                                        initiate_mse_io(Box::new(conn.into_stream()), &entry.info_hash, false),
                                    ) => {
                                        res.map_err(|_| DriftError::Network("uTP MSE handshake timed out".into()))??
                                    }
                                }
                            }
                            EncryptionMode::Prefer => {
                                let mse_res = tokio::select! {
                                    biased;
                                    _ = stop_rx.wait_for(|v| *v) => {
                                        return Err(DriftError::Network("uTP dial cancelled".into()));
                                    }
                                    r = tokio::time::timeout(
                                        Duration::from_secs(4),
                                        initiate_mse_io(Box::new(conn.into_stream()), &entry.info_hash, true),
                                    ) => r,
                                };
                                match mse_res {
                                    Ok(Ok(ps)) => ps,
                                    _ => {
                                        let conn2 = tokio::select! {
                                            biased;
                                            _ = stop_rx.wait_for(|v| *v) => {
                                                return Err(DriftError::Network("uTP dial cancelled".into()));
                                            }
                                            r = ep.connect(addr, Duration::from_secs(4)) => r?,
                                        };
                                        PeerStream::plain_io(Box::new(conn2.into_stream()))
                                    }
                                }
                            }
                        }
                    } else {
                        return Err(tcp_err);
                    }
                } else {
                    return Err(tcp_err);
                }
            }
        };

        self.run_peer_session(entry, addr, stream, false, None, via_proxy)
            .await
    }

    fn should_stop_peer(&self, entry: &TorrentEntry, addr: SocketAddr, via_proxy: bool) -> bool {
        entry.paused.load(Ordering::Relaxed)
            || entry.removed.load(Ordering::Relaxed)
            || entry.queued.load(Ordering::Relaxed)
            || entry.checking.load(Ordering::Relaxed)
            || entry.moving.load(Ordering::Acquire)
            || self.shutdown.load(Ordering::Relaxed)
            || self.gate.is_vpn_blocked()
            || self.constraint_paused.load(Ordering::Relaxed)
            || self.gate.is_ip_blocked(addr.ip())
            || entry.is_banned(addr.ip())
            || (!via_proxy && self.gate.proxy_config().blocks_direct_peers())
    }

    async fn handle_incoming_peer(
        self: &Arc<Self>,
        stream: tokio::net::TcpStream,
        addr: SocketAddr,
    ) -> Result<()> {
        self.handle_incoming_io(Box::new(stream), addr).await
    }

    async fn handle_incoming_io(
        self: &Arc<Self>,
        stream: Box<dyn crate::crypto::AsyncPeerIo>,
        addr: SocketAddr,
    ) -> Result<()> {
        if self.gate.proxy_config().blocks_direct_peers() {
            return Ok(());
        }
        let cfg = self.config.read().clone();
        let active_hashes: Vec<InfoHash> = self.torrents.read().keys().copied().collect();
        if active_hashes.is_empty() {
            return Ok(());
        }
        let (mut ps, matched_hash) = match tokio::time::timeout(
            Duration::from_secs(6),
            accept_incoming_io(stream, &active_hashes, cfg.encryption),
        )
        .await
        {
            Ok(Ok(v)) => v,
            _ => return Err(DriftError::Crypto("incoming handshake failed".into())),
        };

        let remote_hs =
            tokio::time::timeout(Duration::from_secs(6), read_handshake(&mut ps))
                .await
                .map_err(|_| DriftError::Network("read BT handshake timed out".into()))??;

        if let Some(mh) = matched_hash {
            if mh != remote_hs.info_hash {
                return Err(DriftError::Crypto("MSE/BT info_hash mismatch".into()));
            }
        }
        let entry = self
            .torrents
            .read()
            .get(&remote_hs.info_hash)
            .cloned()
            .ok_or_else(|| DriftError::NotFound(hex::encode(remote_hs.info_hash)))?;
        if self.should_stop_peer(&entry, addr, false) {
            return Ok(());
        }
        self.run_peer_session(entry, addr, ps, true, Some(remote_hs), false)
            .await
    }

    async fn run_peer_session(
        self: &Arc<Self>,
        entry: Arc<TorrentEntry>,
        addr: SocketAddr,
        mut stream: PeerStream,
        incoming: bool,
        incoming_hs: Option<Handshake>,
        via_proxy: bool,
    ) -> Result<()> {
        if self.should_stop_peer(&entry, addr, via_proxy) {
            return Ok(());
        }
        let mut stop_rx = entry.stop_tx.subscribe();
        let cfg = self.config.read().clone();
        let is_private = entry.is_private();
        if is_private && !incoming && !entry.tracker_peers.lock().contains(&addr) {
            return Ok(());
        }
        let our_peer_id = *entry.peer_id.read();
        let enable_bep52 = entry.expected_info_hash_v2.is_some();
        let our_hs = Handshake::new_with_bep52(
            entry.info_hash,
            our_peer_id,
            cfg.enable_dht && !is_private,
            enable_bep52,
        );

        if !write_handshake_cancellable(&mut stream, &our_hs, &mut stop_rx).await? {
            return Ok(());
        }
        let remote_hs = match incoming_hs {
            Some(hs) => hs,
            None => match read_handshake_cancellable(&mut stream, &mut stop_rx).await? {
                Some(hs) => hs,
                None => return Ok(()),
            },
        };

        if remote_hs.info_hash != entry.info_hash {
            return Err(DriftError::Network("peer info_hash mismatch".into()));
        }
        if remote_hs.peer_id == our_peer_id {
            return Err(DriftError::Network("self-connection rejected".into()));
        }

        let hide_port = cfg.anonymous_mode || self.gate.proxy_config().blocks_direct_peers();
        if remote_hs.supports_extended() {
            let meta_size = entry.meta.read().as_ref().map(|m| m.raw_info.len());
            let ext_hs = encode_ext_handshake(
                meta_size,
                cfg.enable_pex && !entry.is_private(),
                if hide_port { None } else { Some(self.listen_port) },
                cfg.anonymous_mode,
            );
            if !write_msg_cancellable(&mut stream, &ext_hs, &mut stop_rx).await? {
                return Ok(());
            }
        }

        let super_seed_on = entry.super_seed.load(Ordering::Relaxed);
        let init_msg = {
            if super_seed_on || entry.ephemeral_ram {
                if remote_hs.supports_fast() {
                    Some(PeerMessage::HaveNone)
                } else {
                    None
                }
            } else if let Some(ref picker) = *entry.picker.lock() {
                let have = picker.have_slice();
                if !have.is_empty() && have.iter().all(|&b| b) && remote_hs.supports_fast() {
                    Some(PeerMessage::HaveAll)
                } else if have.iter().any(|&b| b) {
                    Some(PeerMessage::Bitfield(bitfield_to_bytes(have)))
                } else if remote_hs.supports_fast() {
                    Some(PeerMessage::HaveNone)
                } else {
                    None
                }
            } else {
                None
            }
        };
        if let Some(msg) = init_msg {
            if !write_msg_cancellable(&mut stream, &msg, &mut stop_rx).await? {
                return Ok(());
            }
        }

        if self.should_stop_peer(&entry, addr, via_proxy) {
            return Ok(());
        }

        let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<PeerCmd>();
        let initial_client = parse_client_name(&remote_hs.peer_id, None);
        let encrypted = stream.encrypted;
        let conn_id = self.next_conn_id.fetch_add(1, Ordering::Relaxed);
        {
            // Snapshot tracker_peers BEFORE locking active_peers to prevent ABBA deadlock with add_tracker_peer.
            let in_tracker = incoming || entry.tracker_peers.lock().contains(&addr);
            let mut peers = entry.active_peers.lock();
            peers.retain(|_, p| !p.cmd_tx.is_closed());
            if entry.is_private() && !in_tracker {
                return Ok(());
            }
            if peers.contains_key(&addr) {
                return Ok(());
            }
            let ip = addr.ip();
            let ip_cap = if ip.is_loopback() { 16 } else { MAX_PEERS_PER_IP_TORRENT };
            if peers.keys().filter(|a| a.ip() == ip).count() >= ip_cap {
                return Err(DriftError::Network("per-IP peer cap reached".into()));
            }
            if incoming && !ip.is_loopback() && peers.len() >= MAX_PEERS_PER_TORRENT - INCOMING_OUTBOUND_RESERVE {
                return Ok(());
            }
            if peers.len() >= MAX_PEERS_PER_TORRENT {
                return Ok(());
            }
            peers.insert(
                addr,
                LivePeerState {
                    conn_id,
                    addr,
                    client: initial_client,
                    encrypted,
                    incoming,
                    peer_choking: true,
                    am_choking: true,
                    peer_interested: false,
                    am_interested: false,
                    bits: Vec::new(),
                    dl_bytes_tick: 0,
                    ul_bytes_tick: 0,
                    dl_speed_bps: 0,
                    ul_speed_bps: 0,
                    cmd_tx,
                },
            );
        }
        // Active outbound peer no longer consumes a dialing slot (avoids double-counting cap).
        if !incoming {
            entry.dialing_peers.lock().remove(&addr);
        }

        let mut reader = FramedPeerReader::new();
        let mut peer_bits: Vec<bool> = Vec::new();
        let mut peer_had_all = false;
        let mut pending_bitfield: Option<Vec<u8>> = None;
        let mut pending_haves: Vec<u32> = Vec::new();
        let mut peer_choking = true;
        let mut am_choking = true;
        let mut am_interested = false;
        let mut peer_ext_meta: Option<u8> = None;
        let mut peer_meta_size: Option<usize> = None;
        let mut meta_retry_after: Option<tokio::time::Instant> = None;
        let mut meta_backoff_secs: u64 = 2;
        let mut peer_ext_pex: Option<u8> = None;
        let mut saw_ext_handshake = false;
        let mut local_meta_assembly: Option<MetadataAssembly> = None;
        let mut inflight: HashSet<BlockReq> = HashSet::new();
        let mut pex_interval = tokio::time::interval(Duration::from_secs(60));
        pex_interval.tick().await;
        let mut ka_interval = tokio::time::interval(Duration::from_secs(90));
        ka_interval.tick().await;
        let mut peer_sent_have_state = false;
        let mut super_seed_fallback_done = false;
        let super_seed_timer = tokio::time::sleep(Duration::from_secs(5));
        tokio::pin!(super_seed_timer);
        let idle_deadline = tokio::time::sleep(Duration::from_secs(PEER_IDLE_TIMEOUT_SECS));
        tokio::pin!(idle_deadline);

        // Wrap loop inside an async block so EVERY early `?` return still executes cleanup below.
        let mut meta_known = false;
        let res: Result<()> = async { loop {
            if self.should_stop_peer(&entry, addr, via_proxy) {
                break Ok(());
            }

            // Pin and register piece_notify BEFORE reading entry.meta to avoid lost wakeups.
            let meta_notify = entry.piece_notify.notified();
            tokio::pin!(meta_notify);
            if !meta_known {
                meta_notify.as_mut().enable();
            }
            let meta_piece_count = entry.meta.read().as_ref().map(|m| m.piece_count());
            if meta_piece_count.is_some() {
                meta_known = true;
                if local_meta_assembly.is_some() {
                    local_meta_assembly = None;
                }
            } else {
                if local_meta_assembly
                    .as_ref()
                    .is_some_and(|a| a.last_activity.elapsed() >= Duration::from_secs(15))
                {
                    local_meta_assembly = None;
                    meta_retry_after = Some(
                        tokio::time::Instant::now() + Duration::from_secs(meta_backoff_secs),
                    );
                    meta_backoff_secs = (meta_backoff_secs * 2).min(30);
                }
                let retry_ready = meta_retry_after
                    .map(|t| tokio::time::Instant::now() >= t)
                    .unwrap_or(true);
                if local_meta_assembly.is_none() && retry_ready {
                    if let (Some(mid), Some(sz)) = (peer_ext_meta, peer_meta_size) {
                        meta_retry_after = None;
                        local_meta_assembly = MetadataAssembly::try_new(
                            sz,
                            entry.meta_assembly_bytes.clone(),
                            addr.ip(),
                            entry.meta_assembly_per_ip.clone(),
                        );
                        if local_meta_assembly.is_none() {
                            meta_retry_after = Some(
                                tokio::time::Instant::now()
                                    + Duration::from_secs(meta_backoff_secs),
                            );
                            meta_backoff_secs = (meta_backoff_secs * 2).min(30);
                        }
                        let req_piece = local_meta_assembly.as_mut().and_then(|a| {
                            let p = a.next_missing()?;
                            a.mark_requested(p);
                            Some(p)
                        });
                        if let Some(p) = req_piece {
                            if !write_msg_cancellable(
                                &mut stream,
                                &encode_metadata_msg(mid, MetadataMessage::Request(p)),
                                &mut stop_rx,
                            )
                            .await?
                            {
                                break Ok(());
                            }
                        }
                    }
                }
            }
            if let Some(count) = meta_piece_count {
                if (peer_bits.len() != count && (peer_had_all || pending_bitfield.is_some()))
                    || !pending_haves.is_empty()
                {
                    if !peer_bits.is_empty() {
                        if let Some(ref mut picker) = *entry.picker.lock() {
                            picker.remove_peer_bitfield(&peer_bits);
                        }
                    }
                    if peer_had_all {
                        peer_bits = vec![true; count];
                        pending_bitfield = None;
                        pending_haves.clear();
                    } else if let Some(bf) = pending_bitfield.take() {
                        peer_bits = bitfield_from_bytes(&bf, count);
                    } else if peer_bits.len() != count {
                        peer_bits.resize(count, false);
                    }
                    for h in pending_haves.drain(..) {
                        let hi = h as usize;
                        if hi < count {
                            peer_bits[hi] = true;
                        }
                    }
                    let need = {
                        let mut pg = entry.picker.lock();
                        if let Some(ref mut picker) = *pg {
                            picker.add_peer_bitfield(&peer_bits);
                            picker.has_needed_from_peer(&peer_bits)
                        } else {
                            false
                        }
                    };
                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                        p.bits = peer_bits.clone();
                    }
                    if need && !am_interested {
                        am_interested = true;
                        if !write_msg_cancellable(&mut stream, &PeerMessage::Interested, &mut stop_rx).await? {
                            break Ok(());
                        }
                        if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                            p.am_interested = true;
                        }
                    }
                }
            }

            if !peer_choking && am_interested && inflight.len() < PIPELINE_DEPTH {
                let to_req = {
                    let mut picker_guard = entry.picker.lock();
                    if let Some(ref mut picker) = *picker_guard {
                        picker.next_requests_for_peer(
                            &peer_bits,
                            PIPELINE_DEPTH - inflight.len(),
                            &inflight,
                            Some(addr.ip()),
                        )
                    } else {
                        Vec::new()
                    }
                };
                let mut req_iter = to_req.into_iter();
                while let Some(r) = req_iter.next() {
                    let req_msg = PeerMessage::Request {
                        index: r.piece,
                        begin: r.begin,
                        length: r.length,
                    };
                    match write_msg_cancellable(&mut stream, &req_msg, &mut stop_rx).await {
                        Ok(true) => {
                            inflight.insert(r);
                        }
                        Ok(false) => {
                            if let Some(ref mut p) = *entry.picker.lock() {
                                p.release_request(&r);
                                for rem in req_iter {
                                    p.release_request(&rem);
                                }
                            }
                            return Ok(());
                        }
                        Err(e) => {
                            if let Some(ref mut p) = *entry.picker.lock() {
                                p.release_request(&r);
                                for rem in req_iter {
                                    p.release_request(&rem);
                                }
                            }
                            return Err(e);
                        }
                    }
                }
            }

            let awaiting_meta = meta_piece_count.is_none();
            let meta_timer_deadline = if awaiting_meta {
                if let Some(ref asm) = local_meta_assembly {
                    Some(tokio::time::Instant::from_std(asm.last_activity) + Duration::from_secs(15))
                } else {
                    meta_retry_after
                }
            } else {
                None
            };

            tokio::select! {
                biased;
                _ = async { let _ = stop_rx.wait_for(|v| *v).await; } => {
                    break Ok(());
                }
                Some(cmd) = cmd_rx.recv() => {
                    match cmd {
                        PeerCmd::Have(piece_idx) => {
                            if !entry.super_seed.load(Ordering::Relaxed)
                                && !entry.ephemeral_ram
                                && !write_msg_cancellable(&mut stream, &PeerMessage::Have(piece_idx), &mut stop_rx).await?
                            {
                                break Ok(());
                            }
                        }
                        PeerCmd::SuperSeedHave(piece_idx) => {
                            if entry.super_seed.load(Ordering::Relaxed)
                                && !entry.ephemeral_ram
                                && !write_msg_cancellable(&mut stream, &PeerMessage::Have(piece_idx), &mut stop_rx).await?
                            {
                                break Ok(());
                            }
                        }
                        PeerCmd::Cancel(req) => {
                            inflight.remove(&req);
                            if !write_msg_cancellable(
                                &mut stream,
                                &PeerMessage::Cancel {
                                    index: req.piece,
                                    begin: req.begin,
                                    length: req.length,
                                },
                                &mut stop_rx,
                            ).await? {
                                break Ok(());
                            }
                        }
                        PeerCmd::Choke => {
                            if !am_choking {
                                am_choking = true;
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    p.am_choking = true;
                                }
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Choke, &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                        }
                        PeerCmd::Unchoke => {
                            if am_choking {
                                am_choking = false;
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    p.am_choking = false;
                                }
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Unchoke, &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                        }
                        PeerCmd::ReevaluateInterest => {
                            if !peer_bits.is_empty() {
                                let need = entry
                                    .picker
                                    .lock()
                                    .as_ref()
                                    .map(|p| p.has_needed_from_peer(&peer_bits))
                                    .unwrap_or(false);
                                if need != am_interested {
                                    am_interested = need;
                                    let msg = if need {
                                        PeerMessage::Interested
                                    } else {
                                        PeerMessage::NotInterested
                                    };
                                    if !write_msg_cancellable(&mut stream, &msg, &mut stop_rx).await? {
                                        break Ok(());
                                    }
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = am_interested;
                                    }
                                }
                            }
                        }
                        PeerCmd::Disconnect => {
                            break Ok(());
                        }
                    }
                }
                _ = async {
                    if let Some(dl) = meta_timer_deadline {
                        tokio::time::sleep_until(dl).await;
                    } else {
                        std::future::pending::<()>().await;
                    }
                }, if meta_timer_deadline.is_some() => {
                    // Loop top handles stall eviction or retry timer expiry immediately.
                }
                _ = &mut meta_notify, if awaiting_meta => {
                    // Loop top handles newly installed metadata immediately for all sibling peers.
                }
                _ = pex_interval.tick() => {
                    if cfg.enable_pex && !entry.is_private() {
                        if let Some(pex_id) = peer_ext_pex {
                            let sample: Vec<SocketAddr> = entry
                                .active_peers
                                .lock()
                                .keys()
                                .filter(|&&a| a != addr)
                                .take(25)
                                .copied()
                                .collect();
                            if !sample.is_empty() {
                                let msg = encode_pex(pex_id, &sample, &[]);
                                if !write_msg_cancellable(&mut stream, &msg, &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                        }
                    }
                }
                _ = ka_interval.tick() => {
                    if !write_msg_cancellable(&mut stream, &PeerMessage::KeepAlive, &mut stop_rx).await? {
                        break Ok(());
                    }
                }
                _ = &mut super_seed_timer, if !super_seed_fallback_done => {
                    super_seed_fallback_done = true;
                    if !peer_sent_have_state && entry.super_seed.load(Ordering::Relaxed) && !entry.ephemeral_ram {
                        let count_opt = entry.meta.read().as_ref().map(|m| m.piece_count());
                        if let Some(count) = count_opt {
                            if peer_bits.len() != count {
                                peer_bits = vec![false; count];
                            }
                            if let Some(pid) = try_super_seed_offer(&entry, addr, &peer_bits) {
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Have(pid), &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                        }
                    }
                }
                _ = &mut idle_deadline => {
                    break Err(DriftError::Network("peer idle timeout".into()));
                }
                msg_res = reader.read_next(&mut stream) => {
                    let msg = match msg_res {
                        Ok(m) => m,
                        Err(e) => break Err(e),
                    };
                    idle_deadline
                        .as_mut()
                        .reset(tokio::time::Instant::now() + Duration::from_secs(PEER_IDLE_TIMEOUT_SECS));
                    match msg {
                        PeerMessage::KeepAlive => {}
                        PeerMessage::Choke => {
                            peer_choking = true;
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.peer_choking = true;
                            }
                            if let Some(ref mut picker) = *entry.picker.lock() {
                                for r in inflight.drain() {
                                    picker.release_request(&r);
                                }
                                picker.release_parole_owner(addr.ip());
                            } else {
                                inflight.clear();
                            }
                        }
                        PeerMessage::Unchoke => {
                            peer_choking = false;
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.peer_choking = false;
                            }
                        }
                        PeerMessage::Interested => {
                            let open_slots = entry
                                .active_peers
                                .lock()
                                .values()
                                .filter(|p| !p.am_choking)
                                .count();
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.peer_interested = true;
                            }
                            if open_slots < UNCHOKED_SLOTS && am_choking {
                                am_choking = false;
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    p.am_choking = false;
                                }
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Unchoke, &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                            if let Some(pid) = try_super_seed_offer(&entry, addr, &peer_bits) {
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Have(pid), &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                        }
                        PeerMessage::NotInterested => {
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.peer_interested = false;
                            }
                        }
                        PeerMessage::Have(idx) => {
                            peer_sent_have_state = true;
                            let count_opt = entry.meta.read().as_ref().map(|m| m.piece_count());
                            let Some(count) = count_opt else {
                                if idx < 1_000_000 && pending_haves.len() < 4096 {
                                    pending_haves.push(idx);
                                }
                                continue;
                            };
                            let idx = idx as usize;
                            if idx >= count {
                                continue;
                            }
                            if peer_bits.len() < count {
                                peer_bits.resize(count, false);
                            }
                            if !peer_bits[idx] {
                                peer_bits[idx] = true;
                                if let Some(ref mut picker) = *entry.picker.lock() {
                                    picker.add_peer_have(idx);
                                }
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    if p.bits.len() != peer_bits.len() {
                                        p.bits.resize(peer_bits.len(), false);
                                    }
                                    p.bits[idx] = true;
                                }
                                notify_super_seed_peers_after_have(&entry, addr, idx as u32);
                            }
                            if let Some(pid) = try_super_seed_offer(&entry, addr, &peer_bits) {
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Have(pid), &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                            if !am_interested {
                                let need = entry
                                    .picker
                                    .lock()
                                    .as_ref()
                                    .map(|p| p.has_needed_from_peer(&peer_bits))
                                    .unwrap_or(false);
                                if need {
                                    am_interested = true;
                                    if !write_msg_cancellable(&mut stream, &PeerMessage::Interested, &mut stop_rx).await? {
                                        break Ok(());
                                    }
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = true;
                                    }
                                }
                            }
                        }
                        PeerMessage::Bitfield(bf) => {
                            peer_sent_have_state = true;
                            peer_had_all = false;
                            let count_opt = entry.meta.read().as_ref().map(|m| m.piece_count());
                            if let Some(count) = count_opt {
                                if !peer_bits.is_empty() {
                                    if let Some(ref mut picker) = *entry.picker.lock() {
                                        picker.remove_peer_bitfield(&peer_bits);
                                    }
                                }
                                peer_bits = bitfield_from_bytes(&bf, count);
                                let need = {
                                    let mut pg = entry.picker.lock();
                                    if let Some(ref mut picker) = *pg {
                                        picker.add_peer_bitfield(&peer_bits);
                                        picker.has_needed_from_peer(&peer_bits)
                                    } else {
                                        false
                                    }
                                };
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    p.bits = peer_bits.clone();
                                }
                                if need && !am_interested {
                                    am_interested = true;
                                    if !write_msg_cancellable(&mut stream, &PeerMessage::Interested, &mut stop_rx).await? {
                                        break Ok(());
                                    }
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = true;
                                    }
                                }
                                if let Some(pid) = try_super_seed_offer(&entry, addr, &peer_bits) {
                                    if !write_msg_cancellable(&mut stream, &PeerMessage::Have(pid), &mut stop_rx).await? {
                                        break Ok(());
                                    }
                                }
                            } else if bf.len() <= MAX_PENDING_BITFIELD_BYTES {
                                pending_bitfield = Some(bf);
                            }
                        }
                        PeerMessage::HaveAll => {
                            peer_sent_have_state = true;
                            peer_had_all = true;
                            pending_bitfield = None;
                            pending_haves.clear();
                            let count_opt = entry.meta.read().as_ref().map(|m| m.piece_count());
                            if let Some(count) = count_opt {
                                if !peer_bits.is_empty() {
                                    if let Some(ref mut picker) = *entry.picker.lock() {
                                        picker.remove_peer_bitfield(&peer_bits);
                                    }
                                }
                                peer_bits = vec![true; count];
                                let need = {
                                    let mut pg = entry.picker.lock();
                                    if let Some(ref mut picker) = *pg {
                                        picker.add_peer_bitfield(&peer_bits);
                                        picker.has_needed_from_peer(&peer_bits)
                                    } else {
                                        false
                                    }
                                };
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    p.bits = peer_bits.clone();
                                }
                                if need && !am_interested {
                                    am_interested = true;
                                    if !write_msg_cancellable(&mut stream, &PeerMessage::Interested, &mut stop_rx).await? {
                                        break Ok(());
                                    }
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = true;
                                    }
                                }
                            }
                        }
                        PeerMessage::HaveNone => {
                            peer_sent_have_state = true;
                            peer_had_all = false;
                            pending_bitfield = None;
                            pending_haves.clear();
                            if !peer_bits.is_empty() {
                                if let Some(ref mut picker) = *entry.picker.lock() {
                                    picker.remove_peer_bitfield(&peer_bits);
                                }
                            }
                            let count = entry.meta.read().as_ref().map(|m| m.piece_count()).unwrap_or(0);
                            peer_bits = vec![false; count];
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.bits = peer_bits.clone();
                            }
                            if let Some(pid) = try_super_seed_offer(&entry, addr, &peer_bits) {
                                if !write_msg_cancellable(&mut stream, &PeerMessage::Have(pid), &mut stop_rx).await? {
                                    break Ok(());
                                }
                            }
                        }
                        PeerMessage::Request { index, begin, length } => {
                            if am_choking {
                                if remote_hs.supports_fast()
                                    && !write_msg_cancellable(
                                        &mut stream,
                                        &PeerMessage::RejectRequest { index, begin, length },
                                        &mut stop_rx,
                                    )
                                    .await?
                                {
                                    break Ok(());
                                }
                                continue;
                            }
                            if length > 64 * 1024 {
                                break Err(DriftError::Network("oversized block request".into()));
                            }
                            let mut served = false;
                            let storage_opt = entry.storage.read().clone();
                            if let Some(storage) = storage_opt {
                                let has = entry
                                    .picker
                                    .lock()
                                    .as_ref()
                                    .map(|p| p.has_piece(index as usize))
                                    .unwrap_or(false);
                                if has {
                                    let read_res = tokio::task::spawn_blocking(move || {
                                        storage.read_block(index as usize, begin, length)
                                    })
                                    .await;
                                    if let Ok(Ok(block)) = read_res {
                                        let len = block.len() as u64;
                                        if !throttle_cancellable(
                                            &self.global_ul_limiter,
                                            &entry.ul_limiter,
                                            len,
                                            &mut stop_rx,
                                        )
                                        .await
                                        {
                                            break Ok(());
                                        }
                                        if self.should_stop_peer(&entry, addr, via_proxy) {
                                            break Ok(());
                                        }
                                        if !write_msg_cancellable(
                                            &mut stream,
                                            &PeerMessage::Piece { index, begin, block },
                                            &mut stop_rx,
                                        )
                                        .await?
                                        {
                                            break Ok(());
                                        }
                                        entry.ul_bytes_total.fetch_add(len, Ordering::Relaxed);
                                        entry.ul_bytes_tick.fetch_add(len, Ordering::Relaxed);
                                        self.global_ul_total.fetch_add(len, Ordering::Relaxed);
                                        if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                            p.ul_bytes_tick += len;
                                        }
                                        served = true;
                                    }
                                }
                            }
                            if !served
                                && remote_hs.supports_fast()
                                && !write_msg_cancellable(
                                    &mut stream,
                                    &PeerMessage::RejectRequest { index, begin, length },
                                    &mut stop_rx,
                                )
                                .await?
                            {
                                break Ok(());
                            }
                        }
                        PeerMessage::Piece { index, begin, block } => {
                            let len = block.len() as u64;
                            let req = BlockReq {
                                piece: index,
                                begin,
                                length: block.len() as u32,
                            };
                            if !inflight.remove(&req) {
                                continue;
                            }

                            let (accepted, piece_done, cancels) = entry
                                .picker
                                .lock()
                                .as_mut()
                                .map(|p| p.record_block_from_peer(index, begin, &block, Some(addr.ip())))
                                .unwrap_or((false, None, Vec::new()));

                            if !accepted {
                                continue;
                            }

                            if !throttle_cancellable(
                                &self.global_dl_limiter,
                                &entry.dl_limiter,
                                len,
                                &mut stop_rx,
                            )
                            .await
                            {
                                if piece_done.is_some() {
                                    if let Some(ref mut p) = *entry.picker.lock() {
                                        p.mark_corrupt(index as usize);
                                    }
                                }
                                break Ok(());
                            }
                            if self.should_stop_peer(&entry, addr, via_proxy) {
                                if piece_done.is_some() {
                                    if let Some(ref mut p) = *entry.picker.lock() {
                                        p.mark_corrupt(index as usize);
                                    }
                                }
                                break Ok(());
                            }

                            entry.dl_bytes_total.fetch_add(len, Ordering::Relaxed);
                            entry.dl_bytes_tick.fetch_add(len, Ordering::Relaxed);
                            self.global_dl_total.fetch_add(len, Ordering::Relaxed);
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.dl_bytes_tick += len;
                            }

                            if !cancels.is_empty() {
                                for p in entry.active_peers.lock().values() {
                                    if p.addr != addr {
                                        for c in &cancels {
                                            let _ = p.cmd_tx.send(PeerCmd::Cancel(*c));
                                        }
                                    }
                                }
                            }

                            if let Some((data, contributors)) = piece_done {
                                let meta_opt = entry.meta.read().clone();
                                if let Some(meta) = meta_opt {
                                    let valid_data = tokio::task::spawn_blocking(move || {
                                        if meta.verify_piece_bytes(index as usize, &data) {
                                            Some(data)
                                        } else {
                                            None
                                        }
                                    })
                                    .await
                                    .unwrap_or(None);

                                    if let Some(data) = valid_data {
                                        if entry.removed.load(Ordering::Relaxed) {
                                            if let Some(ref mut p) = *entry.picker.lock() {
                                                p.mark_corrupt(index as usize);
                                            }
                                            break Ok(());
                                        }
                                        let storage_for_zero = entry.storage.read().clone();
                                        let (evicted, ram_committed) = {
                                            let storage_opt = storage_for_zero.clone();
                                            if let Some(storage) = storage_opt {
                                                let e_ram = entry.clone();
                                                let wres = match tokio::task::spawn_blocking(move || {
                                                    if e_ram.ephemeral_ram {
                                                        let _rc = e_ram.ram_commit_lock.lock();
                                                        let ev = storage.write_piece_returning_evicted(index as usize, &data)?;
                                                        let mut pg = e_ram.picker.lock();
                                                        if let Some(ref mut p) = *pg {
                                                            for ev_id in &ev {
                                                                p.clear_piece(*ev_id);
                                                            }
                                                            if storage.has_piece_present(index as usize) {
                                                                p.mark_verified(index as usize);
                                                            } else {
                                                                p.mark_corrupt(index as usize);
                                                            }
                                                        }
                                                        Ok::<(Vec<usize>, bool), DriftError>((ev, true))
                                                    } else {
                                                        let ev = storage.write_piece_returning_evicted(index as usize, &data)?;
                                                        Ok((ev, false))
                                                    }
                                                })
                                                .await
                                                {
                                                    Ok(r) => r,
                                                    Err(e) => {
                                                        if let Some(ref mut p) = *entry.picker.lock() {
                                                            p.mark_corrupt(index as usize);
                                                        }
                                                        break Err(DriftError::Network(e.to_string()));
                                                    }
                                                };
                                                match wres {
                                                    Ok(pair) => pair,
                                                    Err(e) => {
                                                        if let Some(ref mut p) = *entry.picker.lock() {
                                                            p.mark_corrupt(index as usize);
                                                        }
                                                        pause_on_disk_error(&entry, &e);
                                                        self.save_resume(&entry);
                                                        break Err(e);
                                                    }
                                                }
                                            } else {
                                                if let Some(ref mut p) = *entry.picker.lock() {
                                                    p.mark_corrupt(index as usize);
                                                }
                                                pause_on_disk_error(&entry, "Storage unavailable");
                                                self.save_resume(&entry);
                                                break Err(DriftError::Network("storage unavailable".into()));
                                            }
                                        };
                                        let all_done = {
                                            let mut pg = entry.picker.lock();
                                            if let Some(ref mut p) = *pg {
                                                if !ram_committed {
                                                    for ev in evicted {
                                                        p.clear_piece(ev);
                                                    }
                                                    p.mark_verified(index as usize);
                                                }
                                                if contributors.len() == 1 && contributors.contains(&addr.ip()) {
                                                    p.clear_parole(addr.ip());
                                                }
                                                p.is_selected_complete()
                                            } else {
                                                false
                                            }
                                        };
                                        entry.mark_resume_dirty();
                                        entry.piece_notify.notify_waiters();
                                        if !entry.ephemeral_ram {
                                            for p in entry.active_peers.lock().values() {
                                                let _ = p.cmd_tx.send(PeerCmd::Have(index));
                                            }
                                        }
                                        if all_done {
                                            if let Some(st_z) = storage_for_zero {
                                                let _ = tokio::task::spawn_blocking(move || {
                                                    st_z.materialize_zero_length_files()
                                                })
                                                .await;
                                            }
                                            self.save_resume(&entry);
                                            am_interested = false;
                                            let write_ok = write_msg_cancellable(
                                                &mut stream,
                                                &PeerMessage::NotInterested,
                                                &mut stop_rx,
                                            )
                                            .await?;
                                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                                p.am_interested = false;
                                            }
                                            self.log(
                                                "INFO",
                                                "complete",
                                                &format!("Completed '{}'", entry.display_name.read()),
                                            );
                                            if !write_ok {
                                                break Ok(());
                                            }
                                        }
                                    } else {
                                        {
                                            let mut pg = entry.picker.lock();
                                            if let Some(ref mut p) = *pg {
                                                p.mark_corrupt(index as usize);
                                                if contributors.len() > 1 {
                                                    p.parole_contributors(&contributors);
                                                }
                                            }
                                        }
                                        if contributors.len() == 1
                                            && contributors.contains(&addr.ip())
                                            && entry.record_bad_strike(addr.ip())
                                        {
                                            self.log(
                                                "WARN",
                                                "ban",
                                                &format!("Banned peer {} after {BAD_STRIKE_LIMIT} corrupt pieces", addr.ip()),
                                            );
                                            break Err(DriftError::Network(
                                                "peer banned for corrupt data".into(),
                                            ));
                                        }
                                    }
                                } else if let Some(ref mut p) = *entry.picker.lock() {
                                    p.mark_corrupt(index as usize);
                                }
                            }
                        }
                        PeerMessage::RejectRequest { index, begin, length } => {
                            let req = BlockReq { piece: index, begin, length };
                            if inflight.remove(&req) {
                                if let Some(ref mut p) = *entry.picker.lock() {
                                    p.release_request(&req);
                                    p.release_parole_piece_if_idle(index, addr.ip());
                                }
                            }
                        }
                        PeerMessage::Extended { ext_id: 0, payload } => {
                            if saw_ext_handshake {
                                continue;
                            }
                            if let Ok(ext) = decode_ext_handshake(&payload) {
                                saw_ext_handshake = true;
                                peer_ext_meta = ext.ut_metadata;
                                peer_ext_pex = ext.ut_pex;
                                if let Some(c) = ext.client.as_deref() {
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.client = parse_client_name(&remote_hs.peer_id, Some(c));
                                    }
                                }
                                if entry.meta.read().is_none() {
                                    if let (Some(mid), Some(sz)) = (peer_ext_meta, ext.metadata_size) {
                                        if sz == 0 || sz > crate::wire::MAX_METADATA_SIZE {
                                            continue;
                                        }
                                        peer_meta_size = Some(sz);
                                        meta_retry_after = None;
                                        if local_meta_assembly.is_none() {
                                            local_meta_assembly = MetadataAssembly::try_new(
                                                sz,
                                                entry.meta_assembly_bytes.clone(),
                                                addr.ip(),
                                                entry.meta_assembly_per_ip.clone(),
                                            );
                                            if local_meta_assembly.is_none() {
                                                meta_retry_after = Some(
                                                    tokio::time::Instant::now()
                                                        + Duration::from_secs(meta_backoff_secs),
                                                );
                                                meta_backoff_secs = (meta_backoff_secs * 2).min(30);
                                            }
                                        }
                                        let req_piece = local_meta_assembly.as_mut().and_then(|a| {
                                            let p = a.next_missing()?;
                                            a.mark_requested(p);
                                            Some(p)
                                        });
                                        if let Some(p) = req_piece {
                                            if !write_msg_cancellable(
                                                &mut stream,
                                                &encode_metadata_msg(mid, MetadataMessage::Request(p)),
                                                &mut stop_rx,
                                            )
                                            .await?
                                            {
                                                break Ok(());
                                            }
                                        }
                                    }
                                } else {
                                    local_meta_assembly = None;
                                }
                            }
                        }
                        PeerMessage::Extended { ext_id: LOCAL_EXT_METADATA_ID, payload } => {
                            if let Ok(mmsg) = decode_metadata_msg(&payload) {
                                match mmsg {
                                    MetadataMessage::Request(piece) => {
                                        if let Some(mid) = peer_ext_meta {
                                            let slice_opt: Option<(Vec<u8>, usize)> = {
                                                let mg = entry.meta.read();
                                                mg.as_ref().and_then(|m| {
                                                    let start = (piece as usize).checked_mul(METADATA_PIECE_SIZE)?;
                                                    if start < m.raw_info.len() {
                                                        let end = start.saturating_add(METADATA_PIECE_SIZE).min(m.raw_info.len());
                                                        Some((m.raw_info[start..end].to_vec(), m.raw_info.len()))
                                                    } else {
                                                        None
                                                    }
                                                })
                                            };
                                            if let Some((data, total_size)) = slice_opt {
                                                let len = data.len() as u64;
                                                if !throttle_cancellable(
                                                    &self.global_ul_limiter,
                                                    &entry.ul_limiter,
                                                    len,
                                                    &mut stop_rx,
                                                )
                                                .await
                                                {
                                                    break Ok(());
                                                }
                                                if self.should_stop_peer(&entry, addr, via_proxy) {
                                                    break Ok(());
                                                }
                                                let msg = encode_metadata_msg(
                                                    mid,
                                                    MetadataMessage::Data {
                                                        piece,
                                                        total_size,
                                                        data,
                                                    },
                                                );
                                                if !write_msg_cancellable(&mut stream, &msg, &mut stop_rx).await? {
                                                    break Ok(());
                                                }
                                            } else if entry.meta.read().is_some() {
                                                let msg = encode_metadata_msg(mid, MetadataMessage::Reject(piece));
                                                if !write_msg_cancellable(&mut stream, &msg, &mut stop_rx).await? {
                                                    break Ok(());
                                                }
                                            }
                                        }
                                    }
                                    MetadataMessage::Data { piece, total_size, data } => {
                                        if entry.meta.read().is_none() {
                                            // Validate assembly state, requested piece, and chunk size BEFORE charging global_dl_limiter.
                                            let (valid_chunk, size_mismatch) = match local_meta_assembly.as_ref() {
                                                Some(asm) => {
                                                    if total_size != asm.total_size {
                                                        (false, true)
                                                    } else {
                                                        (asm.is_expected_piece(piece as usize, total_size, data.len()), false)
                                                    }
                                                }
                                                None => (false, false),
                                            };
                                            if size_mismatch {
                                                local_meta_assembly = None;
                                                meta_retry_after = Some(
                                                    tokio::time::Instant::now() + Duration::from_secs(300),
                                                );
                                                entry.record_bad_strike(addr.ip());
                                                continue;
                                            }
                                            if !valid_chunk {
                                                continue;
                                            }
                                            let data_len = data.len() as u64;
                                            if data_len > 0 {
                                                if !throttle_cancellable(
                                                    &self.global_dl_limiter,
                                                    &entry.dl_limiter,
                                                    data_len,
                                                    &mut stop_rx,
                                                )
                                                .await
                                                {
                                                    break Ok(());
                                                }
                                                if self.should_stop_peer(&entry, addr, via_proxy) {
                                                    break Ok(());
                                                }
                                            }
                                            let (assembled, next_req, budget_exceeded) = {
                                                if let Some(ref mut asm) = local_meta_assembly {
                                                    match asm.insert(piece as usize, data) {
                                                        Ok(full) => {
                                                            let nxt = if full.is_none() {
                                                                asm.next_missing().inspect(|&p| asm.mark_requested(p))
                                                            } else {
                                                                None
                                                            };
                                                            (full, nxt, false)
                                                        }
                                                        Err(()) => (None, None, true),
                                                    }
                                                } else {
                                                    (None, None, false)
                                                }
                                            };
                                            if budget_exceeded {
                                                local_meta_assembly = None;
                                                meta_retry_after = Some(
                                                    tokio::time::Instant::now()
                                                        + Duration::from_secs(meta_backoff_secs),
                                                );
                                                meta_backoff_secs = (meta_backoff_secs * 2).min(30);
                                                continue;
                                            }
                                            if let Some(raw_info) = assembled {
                                                local_meta_assembly = None;
                                                // Verify full 32-byte BEP 52 v2 info hash when magnet carried btmh (P1-R11).
                                                if let Some(expected_v2) = entry.expected_info_hash_v2 {
                                                    let actual_v2 = crate::metainfo::sha256_bytes(&raw_info);
                                                    if actual_v2 != expected_v2 {
                                                        if entry.record_bad_strike(addr.ip()) {
                                                            break Err(DriftError::Network(
                                                                "peer banned for corrupt v2 metadata".into(),
                                                            ));
                                                        }
                                                        continue;
                                                    }
                                                }
                                                let tr_tiers: Vec<Vec<String>> = {
                                                    let guard = entry.trackers.lock();
                                                    let mut by_tier: std::collections::BTreeMap<usize, Vec<String>> =
                                                        std::collections::BTreeMap::new();
                                                    for t in guard.iter() {
                                                        by_tier.entry(t.info.tier).or_default().push(t.info.url.clone());
                                                    }
                                                    by_tier.into_values().collect()
                                                };
                                                let ws = entry.web_seeds.read().clone();
                                                match TorrentMeta::from_raw_info(
                                                    raw_info,
                                                    Some(entry.info_hash),
                                                    tr_tiers,
                                                    ws,
                                                ) {
                                                    Ok(meta) => {
                                                        let is_priv = meta.is_private;
                                                        let prios = vec![FilePriority::Normal; meta.files.len()];
                                                        let st_res: Result<Arc<dyn StorageBackend>> =
                                                            if entry.ephemeral_ram {
                                                                Ok(MemoryStorage::new(&meta, entry.direct_play_ram_mb))
                                                            } else {
                                                                let parts_dir = self.config.read().state_dir.join("parts");
                                                                PosixStorage::new_with_parts_dir(
                                                                    entry.save_dir.read().clone(),
                                                                    &meta,
                                                                    prios.clone(),
                                                                    Some(parts_dir),
                                                                )
                                                                .map(|s| s as Arc<dyn StorageBackend>)
                                                            };
                                                        match st_res {
                                                            Ok(st) => {
                                                                let mut pk = PiecePicker::new(
                                                                    &meta,
                                                                    vec![false; meta.piece_count()],
                                                                    &prios,
                                                                );
                                                                pk.sequential = entry.sequential.load(Ordering::Relaxed);
                                                                if entry.ephemeral_ram {
                                                                    let max_ram_bytes = (entry.direct_play_ram_mb.max(4) as u64) * 1024 * 1024;
                                                                    pk.ram_window_pieces = Some((max_ram_bytes / meta.piece_length.max(1)).max(4) as usize);
                                                                }
                                                                let meta_arc = Arc::new(meta);
                                                                // Atomic None-only install while holding meta write lock prevents sibling peers
                                                                // from observing meta=Some with picker=None and dropping bitfields/haves.
                                                                let installed = {
                                                                    let _prio_guard = entry.priority_update_lock.lock();
                                                                    let mut mw = entry.meta.write();
                                                                    if mw.is_none() && !entry.removed.load(Ordering::Acquire) {
                                                                        *entry.display_name.write() = meta_arc.name.clone();
                                                                        *entry.priorities.write() = prios;
                                                                        *entry.storage.write() = Some(st.clone());
                                                                        *entry.picker.lock() = Some(pk);
                                                                        *mw = Some(meta_arc.clone());
                                                                        true
                                                                    } else {
                                                                        false
                                                                    }
                                                                };
                                                                if installed {
                                                                    if !entry.ephemeral_ram {
                                                                        self.save_meta_sidecar_for_entry(&entry, &meta_arc);
                                                                    }
                                                                    self.register_streaming(&entry, meta_arc.clone(), st);
                                                                    entry.piece_notify.notify_waiters();
                                                                    if is_priv {
                                                                        // BEP 27: purge non-tracker outbound peers and PEX/DHT/LSD lists.
                                                                        let tr_set = entry.tracker_peers.lock().clone();
                                                                        entry.pex_peers.lock().clear();
                                                                        entry.known_peers.lock().retain(|a| tr_set.contains(a));
                                                                        for p in entry.active_peers.lock().values() {
                                                                            if !p.incoming && !tr_set.contains(&p.addr) {
                                                                                let _ = p.cmd_tx.send(PeerCmd::Disconnect);
                                                                            }
                                                                        }
                                                                        self.log("INFO", "privacy", "Purged non-tracker outbound peers after private=1 metadata arrived");
                                                                    }
                                                                    entry.mark_resume_dirty();
                                                                    self.save_resume(&entry);
                                                                }
                                                            }
                                                            Err(e) => {
                                                                pause_on_disk_error(&entry, format!("Storage init error: {e}"));
                                                                self.save_resume(&entry);
                                                                break Err(e);
                                                            }
                                                        }
                                                    }
                                                    Err(e) => {
                                                        if e.to_string().contains("piece layer") {
                                                            *entry.error_message.lock() = Some(
                                                                "Pure BitTorrent v2 magnets require piece layers; add via .torrent file or hybrid magnet".into(),
                                                            );
                                                            entry.paused.store(true, Ordering::SeqCst);
                                                            entry.set_stopped(true);
                                                            self.save_resume(&entry);
                                                            break Ok(());
                                                        }
                                                        if entry.record_bad_strike(addr.ip()) {
                                                            break Err(DriftError::Network(
                                                                "peer banned for invalid metadata".into(),
                                                            ));
                                                        }
                                                    }
                                                }
                                            } else if let (Some(mid), Some(np)) = (peer_ext_meta, next_req) {
                                                if !write_msg_cancellable(
                                                    &mut stream,
                                                    &encode_metadata_msg(mid, MetadataMessage::Request(np)),
                                                    &mut stop_rx,
                                                )
                                                .await?
                                                {
                                                    break Ok(());
                                                }
                                            }
                                        } else {
                                            local_meta_assembly = None;
                                        }
                                    }
                                    MetadataMessage::Reject(piece) => {
                                        if let Some(ref mut asm) = local_meta_assembly {
                                            if asm.requested_pieces.remove(&piece) {
                                                local_meta_assembly = None;
                                                meta_retry_after = Some(
                                                    tokio::time::Instant::now()
                                                        + Duration::from_secs(meta_backoff_secs),
                                                );
                                                meta_backoff_secs = (meta_backoff_secs * 2).min(30);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        PeerMessage::Extended { ext_id: LOCAL_EXT_PEX_ID, payload } if cfg.enable_pex && !entry.is_private() => {
                            if let Ok(new_peers) = decode_pex_added(&payload) {
                                for np in new_peers {
                                    if !self.gate.is_ip_blocked(np.ip()) {
                                        entry.add_known_peer(np, true);
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
        } }.await;

        let ip_still_active = {
            let mut peers = entry.active_peers.lock();
            if peers.get(&addr).map(|p| p.conn_id) == Some(conn_id) {
                peers.remove(&addr);
            }
            peers.keys().any(|a| a.ip() == addr.ip())
        };
        if let Some(ref mut picker) = *entry.picker.lock() {
            if !peer_bits.is_empty() {
                picker.remove_peer_bitfield(&peer_bits);
            }
            picker.on_super_seed_peer_left(&addr);
            for r in inflight.drain() {
                picker.release_request(&r);
            }
            if !ip_still_active {
                picker.release_parole_owner(addr.ip());
            } else {
                picker.release_idle_parole_pieces_for_ip(addr.ip());
            }
        }
        res
    }
}

async fn write_handshake_cancellable<S: tokio::io::AsyncWrite + Unpin>(
    stream: &mut S,
    hs: &Handshake,
    stop_rx: &mut watch::Receiver<bool>,
) -> Result<bool> {
    let wres = tokio::select! {
        biased;
        _ = stop_rx.wait_for(|v| *v) => return Ok(false),
        r = tokio::time::timeout(Duration::from_secs(10), write_handshake(stream, hs)) => r,
    };
    match wres {
        Ok(Ok(())) => Ok(true),
        Ok(Err(e)) => Err(e),
        Err(_) => Err(DriftError::Network("peer handshake write timed out".into())),
    }
}

async fn read_handshake_cancellable<S: tokio::io::AsyncRead + Unpin>(
    stream: &mut S,
    stop_rx: &mut watch::Receiver<bool>,
) -> Result<Option<Handshake>> {
    let rres = tokio::select! {
        biased;
        _ = stop_rx.wait_for(|v| *v) => return Ok(None),
        r = tokio::time::timeout(Duration::from_secs(6), read_handshake(stream)) => r,
    };
    match rres {
        Ok(Ok(hs)) => Ok(Some(hs)),
        Ok(Err(e)) => Err(e),
        Err(_) => Err(DriftError::Network("handshake timed out".into())),
    }
}

async fn write_msg_cancellable<S: tokio::io::AsyncWrite + Unpin>(
    stream: &mut S,
    msg: &PeerMessage,
    stop_rx: &mut watch::Receiver<bool>,
) -> Result<bool> {
    // wire::write_message already flushes internally.
    let wres = tokio::select! {
        biased;
        _ = stop_rx.wait_for(|v| *v) => return Ok(false),
        r = tokio::time::timeout(Duration::from_secs(20), write_message(stream, msg)) => r,
    };
    match wres {
        Ok(Ok(())) => Ok(true),
        Ok(Err(e)) => Err(e),
        Err(_) => Err(DriftError::Network("peer write timed out".into())),
    }
}

async fn sleep_cancellable(dur: Duration, stop_rx: &mut watch::Receiver<bool>) -> bool {
    if dur.is_zero() {
        return !*stop_rx.borrow();
    }
    tokio::select! {
        biased;
        _ = stop_rx.wait_for(|v| *v) => false,
        _ = tokio::time::sleep(dur) => true,
    }
}

async fn throttle_cancellable(
    global: &Mutex<RateLimiter>,
    local: &Mutex<RateLimiter>,
    bytes: u64,
    stop_rx: &mut watch::Receiver<bool>,
) -> bool {
    if bytes == 0 {
        return !*stop_rx.borrow();
    }
    let mut global_ok = false;
    let mut local_ok = false;
    while !global_ok || !local_ok {
        let mut wait = Duration::ZERO;
        if !global_ok {
            let (w, ok) = global.lock().reserve_step(bytes);
            wait = wait.max(w);
            global_ok = ok;
        }
        if !local_ok {
            let (w, ok) = local.lock().reserve_step(bytes);
            wait = wait.max(w);
            local_ok = ok;
        }
        if !wait.is_zero() && !sleep_cancellable(wait, stop_rx).await {
            return false;
        }
    }
    true
}

/// Deadlock-free BEP 16 super-seed piece selection (acquires `picker` and `active_peers` sequentially).
fn try_super_seed_offer(entry: &TorrentEntry, addr: SocketAddr, peer_bits: &[bool]) -> Option<u32> {
    if !entry.super_seed.load(Ordering::Relaxed) || entry.ephemeral_ram {
        return None;
    }
    let prev = entry
        .picker
        .lock()
        .as_ref()
        .and_then(|pk| pk.super_seed_offered_piece(&addr));
    let other_has = prev
        .map(|pid| {
            entry
                .active_peers
                .lock()
                .iter()
                .any(|(&a, p)| a != addr && p.bits.get(pid as usize).copied().unwrap_or(false))
        })
        .unwrap_or(false);
    entry
        .picker
        .lock()
        .as_mut()
        .and_then(|pk| pk.pick_super_seed_piece(addr, peer_bits, |_| other_has))
}

/// After `sender_addr` advertises `Have(piece_idx)`, offer a fresh piece to any other peer
/// that was waiting for `piece_idx` to propagate.
fn notify_super_seed_peers_after_have(entry: &TorrentEntry, sender_addr: SocketAddr, piece_idx: u32) {
    if !entry.super_seed.load(Ordering::Relaxed) || entry.ephemeral_ram {
        return;
    }
    let peers_snapshot: Vec<(SocketAddr, Vec<bool>, mpsc::UnboundedSender<PeerCmd>)> = entry
        .active_peers
        .lock()
        .values()
        .filter(|p| p.addr != sender_addr)
        .map(|p| (p.addr, p.bits.clone(), p.cmd_tx.clone()))
        .collect();
    if peers_snapshot.is_empty() {
        return;
    }
    let mut pg = entry.picker.lock();
    if let Some(ref mut pk) = *pg {
        for (other_addr, other_bits, cmd_tx) in peers_snapshot {
            if pk.super_seed_offered_piece(&other_addr) == Some(piece_idx) {
                if let Some(next_pid) = pk.pick_super_seed_piece(other_addr, &other_bits, |p| p == piece_idx as usize) {
                    let _ = cmd_tx.send(PeerCmd::SuperSeedHave(next_pid));
                }
            }
        }
    }
}

async fn accept_incoming_io(
    stream: Box<dyn crate::crypto::AsyncPeerIo>,
    active_hashes: &[InfoHash],
    policy: EncryptionMode,
) -> Result<(PeerStream, Option<InfoHash>)> {
    accept_incoming(stream, active_hashes, policy).await
}

fn run_tit_for_tat(entry: &TorrentEntry, is_seed: bool, rotate_optimistic: bool) {
    let mut peers = entry.active_peers.lock();
    let mut interested: Vec<(SocketAddr, u64)> = peers
        .values()
        .filter(|p| p.peer_interested)
        .map(|p| {
            let score = if is_seed { p.ul_speed_bps } else { p.dl_speed_bps };
            (p.addr, score)
        })
        .collect();
    interested.sort_by_key(|&(_, score)| std::cmp::Reverse(score));

    let mut unchoke_set: HashSet<SocketAddr> = interested
        .iter()
        .take(UNCHOKED_SLOTS)
        .map(|(a, _)| *a)
        .collect();

    if rotate_optimistic {
        let candidates: Vec<SocketAddr> = interested
            .iter()
            .skip(UNCHOKED_SLOTS)
            .map(|(a, _)| *a)
            .collect();
        let next_opt = if candidates.is_empty() {
            None
        } else {
            let idx = (rand::random::<usize>()) % candidates.len();
            Some(candidates[idx])
        };
        *entry.optimistic_peer.lock() = next_opt;
    }
    if let Some(opt) = *entry.optimistic_peer.lock() {
        if peers.contains_key(&opt) {
            unchoke_set.insert(opt);
        }
    }

    let mut dead_addrs = Vec::new();
    for p in peers.values() {
        let send_res = if unchoke_set.contains(&p.addr) {
            if p.am_choking {
                p.cmd_tx.send(PeerCmd::Unchoke)
            } else {
                Ok(())
            }
        } else if !p.am_choking {
            p.cmd_tx.send(PeerCmd::Choke)
        } else {
            Ok(())
        };
        if send_res.is_err() || p.cmd_tx.is_closed() {
            dead_addrs.push(p.addr);
        }
    }
    for a in dead_addrs {
        peers.remove(&a);
    }
}

fn disconnect_all_peers(entry: &TorrentEntry) {
    let drained: Vec<LivePeerState> = entry.active_peers.lock().drain().map(|(_, p)| p).collect();
    for p in drained {
        let _ = p.cmd_tx.send(PeerCmd::Disconnect);
    }
}

fn pause_on_disk_error(entry: &TorrentEntry, err: impl std::fmt::Display) {
    *entry.error_message.lock() = Some(format!("Disk write error: {err}"));
    entry.paused.store(true, Ordering::SeqCst);
    entry.queued.store(false, Ordering::Relaxed);
    entry.mark_resume_dirty();
    entry.set_stopped(true);
    disconnect_all_peers(entry);
}

fn build_tracker_runtimes(tiers: &[Vec<String>]) -> Vec<TrackerRuntime> {
    let mut out = Vec::new();
    for (tier_idx, tier) in tiers.iter().enumerate() {
        for url in tier {
            out.push(TrackerRuntime {
                info: TrackerInfo {
                    url: url.clone(),
                    tier: tier_idx,
                    status: "Pending".into(),
                    seeders: 0,
                    leechers: 0,
                    last_announce_epoch_secs: None,
                },
                next_announce: None,
                next_completed_attempt: None,
                announced_started: false,
                announced_completed: false,
            });
        }
    }
    out
}

fn push_history(buf: &mut VecDeque<u64>, val: u64) {
    if buf.len() >= SPEED_HISTORY_LEN {
        buf.pop_front();
    }
    buf.push_back(val);
}

fn write_resume_bytes_checked(
    dir: PathBuf,
    ih_hex: String,
    json: Vec<u8>,
    seq: u64,
    write_lock: Arc<Mutex<()>>,
    written_seq: Arc<AtomicU64>,
    removed: Arc<AtomicBool>,
) -> Result<()> {
    let _guard = write_lock.lock();
    if removed.load(Ordering::SeqCst) {
        return Err(DriftError::InvalidArgument("torrent removed".into()));
    }
    if seq <= written_seq.load(Ordering::SeqCst) {
        return Ok(());
    }
    fs::create_dir_all(&dir)?;
    let path = dir.join(format!("{ih_hex}.json"));
    let tmp = dir.join(format!("{ih_hex}.{seq}.{}.tmp", rand::random::<u32>()));
    let write_res = (|| -> std::io::Result<()> {
        use std::io::Write;
        let mut f = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)?;
        f.write_all(&json)?;
        f.sync_all()?;
        drop(f);
        fs::rename(&tmp, &path)?;
        if let Ok(d) = fs::File::open(&dir) {
            let _ = d.sync_all();
        }
        Ok(())
    })();
    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(e.into());
    }
    written_seq.store(seq, Ordering::SeqCst);
    Ok(())
}

fn write_resume_bytes(
    dir: PathBuf,
    ih_hex: String,
    json: Vec<u8>,
    seq: u64,
    write_lock: Arc<Mutex<()>>,
    written_seq: Arc<AtomicU64>,
    removed: Arc<AtomicBool>,
) {
    let _ = write_resume_bytes_checked(dir, ih_hex, json, seq, write_lock, written_seq, removed);
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn startup_blocklist_error_fails_closed_and_constraint_paused_state() {
        let dir = tempfile::tempdir().unwrap();
        let cfg = SessionConfig {
            default_save_dir: dir.path().join("downloads"),
            state_dir: dir.path().join("state"),
            initial_ip_filter_path: Some(dir.path().join("missing-blocklist.p2p")),
            enable_dht: false,
            enable_lsd: false,
            enable_upnp: false,
            enable_utp: false,
            ..Default::default()
        };
        let session = Session::start(cfg).await.unwrap();
        assert!(session.blocklist_failed.load(Ordering::Acquire));
        assert!(session.gate.is_ip_blocked("1.1.1.1".parse().unwrap()));
        assert!(session.gate.is_ip_blocked("2606:4700:4700::1111".parse().unwrap()));

        // Clearing/re-importing restores normal operation.
        session.load_ip_blocklist_text("");
        assert!(!session.blocklist_failed.load(Ordering::Acquire));
        assert!(!session.gate.is_ip_blocked("1.1.1.1".parse().unwrap()));

        // Verify ConstraintPaused is distinct from user Paused.
        let ih = session
            .add_magnet(
                "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=test",
                None,
                false,
                true,
            )
            .await
            .unwrap();
        session.set_constraint_paused(true);
        let snap = session.snapshot();
        let t = snap.torrents.iter().find(|t| t.info_hash == ih).unwrap();
        assert_eq!(t.state, TorrentState::ConstraintPaused);
        assert!(!t.user_paused);

        session.set_vpn_blocked(true);
        let snap_vpn = session.snapshot();
        let t_vpn = snap_vpn.torrents.iter().find(|t| t.info_hash == ih).unwrap();
        assert_eq!(t_vpn.state, TorrentState::BlockedByVpn);
        assert!(!t_vpn.user_paused);

        session.pause(&ih).await.unwrap();
        let snap_p = session.snapshot();
        let t_p = snap_p.torrents.iter().find(|t| t.info_hash == ih).unwrap();
        assert_eq!(t_p.state, TorrentState::Paused);
        assert!(t_p.user_paused);

        session.shutdown();
    }

    #[test]
    fn stop_tx_send_replace_persists_with_zero_receivers_and_meta_reserves_incrementally() {
        let (tx, rx) = watch::channel(false);
        drop(rx);
        tx.send_replace(true);
        tx.send_replace(false);
        let sub = tx.subscribe();
        assert!(!*sub.borrow(), "send_replace(false) must persist with zero live receivers");

        // Two 16 MiB MetadataAssembly instances with zero chunks reserve 0 global bytes.
        let base_global = GLOBAL_META_ASSEMBLY_BYTES.load(Ordering::Acquire);
        let ip_counts = Arc::new(Mutex::new(HashMap::new()));
        let t1 = Arc::new(AtomicUsize::new(0));
        let t2 = Arc::new(AtomicUsize::new(0));
        let ip1: IpAddr = "198.51.100.1".parse().unwrap();
        let ip2: IpAddr = "198.51.100.2".parse().unwrap();
        let ip3: IpAddr = "198.51.100.3".parse().unwrap();
        let a1 = MetadataAssembly::try_new(MAX_META_ASSEMBLY_TORRENT_BYTES, t1.clone(), ip1, ip_counts.clone()).unwrap();
        // Per-IP cap: second concurrent assembly for ip1 is rejected until a1 drops.
        assert!(MetadataAssembly::try_new(100, t1.clone(), ip1, ip_counts.clone()).is_none());
        let a2 = MetadataAssembly::try_new(MAX_META_ASSEMBLY_TORRENT_BYTES, t2.clone(), ip2, ip_counts.clone()).unwrap();
        assert_eq!(GLOBAL_META_ASSEMBLY_BYTES.load(Ordering::Acquire), base_global);

        let t3 = Arc::new(AtomicUsize::new(0));
        let mut a3 = MetadataAssembly::try_new(100, t3.clone(), ip3, ip_counts.clone()).unwrap();
        a3.mark_requested(0);
        assert!(a3.is_expected_piece(0, 100, 100));
        assert!(!a3.is_expected_piece(1, 100, 100));
        let res = a3.insert(0, vec![7u8; 100]).unwrap();
        assert_eq!(res.unwrap().len(), 100);
        assert_eq!(GLOBAL_META_ASSEMBLY_BYTES.load(Ordering::Acquire), base_global + 100);
        drop(a3);
        drop(a2);
        drop(a1);
        assert_eq!(GLOBAL_META_ASSEMBLY_BYTES.load(Ordering::Acquire), base_global);
        assert!(ip_counts.lock().is_empty(), "Drop must clean up per-IP metadata assembly counter");
    }

    #[test]
    fn private_peer_gate_allows_inbound_and_blocks_non_tracker_outbound() {
        let mut tr_peers = HashSet::new();
        let tracker_addr: SocketAddr = "203.0.113.10:51413".parse().unwrap();
        let outsider_addr: SocketAddr = "203.0.113.99:51413".parse().unwrap();
        tr_peers.insert(tracker_addr);

        let is_allowed = |is_private: bool, incoming: bool, addr: SocketAddr| -> bool {
            if is_private && !incoming {
                tr_peers.contains(&addr)
            } else {
                true
            }
        };

        assert!(is_allowed(true, true, outsider_addr), "BEP 27 must allow inbound peer not in tracker_peers");
        assert!(is_allowed(true, false, tracker_addr), "BEP 27 must allow outbound peer from tracker_peers");
        assert!(!is_allowed(true, false, outsider_addr), "BEP 27 must block outbound peer absent from tracker_peers");
        assert!(is_allowed(false, false, outsider_addr), "Public torrent allows outbound peer");
    }

    #[tokio::test]
    async fn set_file_priorities_broadcasts_reevaluate_interest() {
        let tmp = tempfile::tempdir().unwrap();
        let save_dir = tmp.path().join("dl");
        let state_dir = tmp.path().join("state");
        fs::create_dir_all(&save_dir).unwrap();
        let cfg = SessionConfig {
            default_save_dir: save_dir,
            state_dir,
            enable_dht: false,
            enable_lsd: false,
            enable_upnp: false,
            enable_utp: false,
            ..Default::default()
        };
        let session = Session::start(cfg).await.unwrap();

        let info_dict = crate::bencode::BValue::Dict(std::collections::BTreeMap::from([
            (b"length".to_vec(), crate::bencode::BValue::Int(16384)),
            (b"name".to_vec(), crate::bencode::BValue::Bytes(b"file.bin".to_vec())),
            (b"piece length".to_vec(), crate::bencode::BValue::Int(16384)),
            (b"pieces".to_vec(), crate::bencode::BValue::Bytes(vec![0u8; 20])),
        ]));
        let torrent_bytes = crate::bencode::BValue::Dict(std::collections::BTreeMap::from([
            (b"info".to_vec(), info_dict),
        ]))
        .encode();
        let ih = session
            .add_torrent_bytes(&torrent_bytes, None, Some(vec![FilePriority::Skip]), false, false)
            .await
            .unwrap();
        let entry = session.find_entry(&ih).unwrap();
        let (tx, mut rx) = mpsc::unbounded_channel();
        let fake_addr: SocketAddr = "198.51.100.77:6881".parse().unwrap();
        entry.active_peers.lock().insert(
            fake_addr,
            LivePeerState {
                conn_id: 1,
                addr: fake_addr,
                client: "test".into(),
                encrypted: false,
                incoming: false,
                peer_choking: false,
                am_choking: true,
                peer_interested: false,
                am_interested: false,
                bits: vec![true],
                dl_bytes_tick: 0,
                ul_bytes_tick: 0,
                dl_speed_bps: 0,
                ul_speed_bps: 0,
                cmd_tx: tx,
            },
        );
        session.set_file_priorities(&ih, vec![FilePriority::Normal]).await.unwrap();
        match rx.try_recv() {
            Ok(PeerCmd::ReevaluateInterest) => {}
            other => panic!("expected PeerCmd::ReevaluateInterest, got {other:?}"),
        }
        session.shutdown();
    }

    #[tokio::test]
    async fn add_tracker_peer_at_cap_preserves_active_and_per_hash_lifecycle_lock() {
        let dir = tempfile::tempdir().unwrap();
        let state_dir = dir.path().join("state");
        let save_dir = dir.path().join("save");
        fs::create_dir_all(&state_dir).unwrap();
        fs::create_dir_all(&save_dir).unwrap();
        let cfg = SessionConfig {
            default_save_dir: save_dir,
            state_dir,
            enable_dht: false,
            enable_lsd: false,
            enable_upnp: false,
            enable_utp: false,
            ..Default::default()
        };
        let session = Session::start(cfg).await.unwrap();

        // Two distinct info hashes can hold lifecycle guards concurrently.
        let ih_a: InfoHash = [0x11; 20];
        let ih_b: InfoHash = [0x22; 20];
        let g_a = session.lock_torrent_lifecycle(ih_a).await;
        let g_b = tokio::time::timeout(
            Duration::from_millis(200),
            session.lock_torrent_lifecycle(ih_b),
        )
        .await
        .expect("distinct info hashes must not block each other");
        drop(g_a);
        drop(g_b);

        // Fill tracker_peers to MAX_TRACKER_PEERS (512), mark one active, add one more.
        let info_dict = crate::bencode::BValue::Dict(std::collections::BTreeMap::from([
            (b"length".to_vec(), crate::bencode::BValue::Int(16384)),
            (b"name".to_vec(), crate::bencode::BValue::Bytes(b"cap.bin".to_vec())),
            (b"piece length".to_vec(), crate::bencode::BValue::Int(16384)),
            (b"pieces".to_vec(), crate::bencode::BValue::Bytes(vec![0u8; 20])),
        ]));
        let torrent_bytes = crate::bencode::BValue::Dict(std::collections::BTreeMap::from([
            (b"info".to_vec(), info_dict),
        ]))
        .encode();
        let ih = session
            .add_torrent_bytes(&torrent_bytes, None, None, false, false)
            .await
            .unwrap();
        let entry = session.find_entry(&ih).unwrap();
        let active_addr: SocketAddr = "198.51.100.1:6881".parse().unwrap();
        entry.add_tracker_peer(active_addr);
        for i in 2..=512u16 {
            let addr: SocketAddr = format!("198.51.{}.{}:6881", i / 256, i % 256).parse().unwrap();
            entry.add_tracker_peer(addr);
        }
        let (tx, _rx) = mpsc::unbounded_channel();
        entry.active_peers.lock().insert(
            active_addr,
            LivePeerState {
                conn_id: 42,
                addr: active_addr,
                client: "test".into(),
                encrypted: false,
                incoming: false,
                peer_choking: false,
                am_choking: true,
                peer_interested: false,
                am_interested: false,
                bits: vec![true],
                dl_bytes_tick: 0,
                ul_bytes_tick: 0,
                dl_speed_bps: 0,
                ul_speed_bps: 0,
                cmd_tx: tx,
            },
        );
        let extra: SocketAddr = "203.0.113.99:6881".parse().unwrap();
        entry.add_tracker_peer(extra);
        {
            let tp = entry.tracker_peers.lock();
            assert!(tp.contains(&active_addr), "active peer must not be evicted");
            assert!(tp.contains(&extra), "new tracker peer should be inserted");
            assert!(tp.len() <= 512);
        }

        session.remove(&ih, false).await.unwrap();
        assert!(session.torrent_lifecycle_locks.lock().is_empty());
        session.shutdown();
    }

    #[tokio::test]
    async fn priorities_version_increments_and_move_rejects_removed() {
        let dir = tempfile::tempdir().unwrap();
        let state_dir = dir.path().join("state");
        let save_dir = dir.path().join("save");
        let move_dir = dir.path().join("moved");
        fs::create_dir_all(&state_dir).unwrap();
        fs::create_dir_all(&save_dir).unwrap();
        fs::create_dir_all(&move_dir).unwrap();
        let cfg = SessionConfig {
            default_save_dir: save_dir,
            state_dir,
            enable_dht: false,
            enable_lsd: false,
            enable_upnp: false,
            enable_utp: false,
            ..Default::default()
        };
        let session = Session::start(cfg).await.unwrap();
        let info_dict = crate::bencode::BValue::Dict(std::collections::BTreeMap::from([
            (b"length".to_vec(), crate::bencode::BValue::Int(16384)),
            (b"name".to_vec(), crate::bencode::BValue::Bytes(b"ver.bin".to_vec())),
            (b"piece length".to_vec(), crate::bencode::BValue::Int(16384)),
            (b"pieces".to_vec(), crate::bencode::BValue::Bytes(vec![0u8; 20])),
        ]));
        let torrent_bytes = crate::bencode::BValue::Dict(std::collections::BTreeMap::from([
            (b"info".to_vec(), info_dict),
        ]))
        .encode();
        let ih = session
            .add_torrent_bytes(&torrent_bytes, None, Some(vec![FilePriority::Skip]), false, false)
            .await
            .unwrap();
        let v0 = session
            .find_entry(&ih)
            .unwrap()
            .summary(false, false)
            .priorities_version;
        assert_eq!(v0, 0);
        session
            .set_file_priorities(&ih, vec![FilePriority::Normal])
            .await
            .unwrap();
        let v1 = session
            .find_entry(&ih)
            .unwrap()
            .summary(false, false)
            .priorities_version;
        assert_eq!(v1, 1);

        // No-op and Normal -> High must NOT bump priorities_version.
        session
            .set_file_priorities(&ih, vec![FilePriority::Normal])
            .await
            .unwrap();
        assert_eq!(
            session.find_entry(&ih).unwrap().summary(false, false).priorities_version,
            1
        );
        session
            .set_file_priorities(&ih, vec![FilePriority::High])
            .await
            .unwrap();
        assert_eq!(
            session.find_entry(&ih).unwrap().summary(false, false).priorities_version,
            1
        );

        // Pre-metadata magnet must reject empty priority list.
        let mag_ih = session
            .add_magnet(
                "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
                None,
                false,
                false,
            )
            .await
            .unwrap();
        assert!(session.set_file_priorities(&mag_ih, vec![]).await.is_err());

        // Persist and restart session to verify priorities_version survives restart.
        let entry = session.find_entry(&ih).unwrap();
        session.save_resume_sync(&entry);
        let state_dir_reopen = session.config.read().state_dir.clone();
        let save_dir_reopen = session.config.read().default_save_dir.clone();
        session.shutdown();

        let session2 = Session::start(SessionConfig {
            default_save_dir: save_dir_reopen,
            state_dir: state_dir_reopen,
            enable_dht: false,
            enable_lsd: false,
            enable_upnp: false,
            enable_utp: false,
            ..Default::default()
        })
        .await
        .unwrap();
        assert_eq!(
            session2.find_entry(&ih).unwrap().summary(false, false).priorities_version,
            1,
            "priorities_version must survive session restart"
        );
        session2.remove(&ih, false).await.unwrap();
        assert!(session2
            .move_torrent_storage(&ih, move_dir.to_string_lossy().into_owned())
            .await
            .is_err());
        session2.shutdown();
    }
}
