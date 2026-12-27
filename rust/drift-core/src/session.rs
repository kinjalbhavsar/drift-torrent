use crate::crypto::{accept_incoming, initiate_mse, EncryptionMode, PeerStream};
use crate::dht::{DhtHandle, DEFAULT_BOOTSTRAP_NODES};
use crate::error::{DriftError, Result};
use crate::ip_filter::IpFilter;
use crate::metainfo::{
    parse_info_hash, sha1_bytes, FilePriority, InfoHash, MagnetLink, TorrentMeta,
};
use crate::picker::{BlockReq, PiecePicker, RateLimiter};
use crate::proxy::{connect_peer_tcp, NetworkGate, ProxyConfig};
use crate::storage::StorageBackend;
use crate::streaming::{StreamTarget, StreamingServer};
use crate::tracker::{self, AnnounceEvent, AnnounceParams};
use crate::wire::{
    self, bitfield_from_bytes, bitfield_to_bytes, decode_ext_handshake, decode_metadata_msg,
    decode_pex_added, encode_ext_handshake, encode_metadata_msg, encode_pex, generate_peer_id,
    parse_client_name, read_handshake, read_message, write_handshake, write_message, Handshake,
    MetadataMessage, PeerMessage, LOCAL_EXT_METADATA_ID, LOCAL_EXT_PEX_ID, METADATA_PIECE_SIZE,
};
use parking_lot::{Mutex, RwLock};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::io::AsyncWriteExt;
use tokio::net::TcpListener;
use tokio::sync::{watch, Notify};

const SPEED_HISTORY_LEN: usize = 60;
const MAX_PEERS_PER_TORRENT: usize = 40;
const PIPELINE_DEPTH: usize = 16;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TorrentState {
    Queued,
    FetchingMetadata,
    Checking,
    Downloading,
    Seeding,
    Completed,
    Paused,
    BlockedByVpn,
    Error,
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
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct TorrentSummary {
    pub info_hash: String,
    pub name: String,
    pub state: TorrentState,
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
    pub save_dir: String,
    pub error_message: Option<String>,
    pub added_at_epoch_secs: u64,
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
    pub streaming_port: u16,
    pub torrents: Vec<TorrentSummary>,
}

/// Persisted fast-resume record saved atomically per torrent.
#[derive(Debug, Clone, Serialize, Deserialize)]
struct ResumeRecord {
    info_hash_hex: String,
    name: String,
    save_dir: String,
    raw_info: Option<Vec<u8>>,
    trackers: Vec<Vec<String>>,
    web_seeds: Vec<String>,
    magnet_uri: Option<String>,
    priorities: Vec<FilePriority>,
    have_bits: Vec<u8>,
    paused: bool,
    sequential: bool,
    downloaded_bytes: u64,
    uploaded_bytes: u64,
    seed_time_secs: u64,
    share_limits: ShareLimits,
    download_limit_bps: u64,
    upload_limit_bps: u64,
    added_at_epoch_secs: u64,
}

struct LivePeerState {
    addr: SocketAddr,
    client: String,
    encrypted: bool,
    incoming: bool,
    peer_choking: bool,
    peer_interested: bool,
    am_interested: bool,
    bits: Vec<bool>,
    dl_bytes_tick: u64,
    ul_bytes_tick: u64,
    dl_speed_bps: u64,
    ul_speed_bps: u64,
    have_tx: tokio::sync::mpsc::UnboundedSender<u32>,
}

struct MetadataAssembly {
    total_size: usize,
    piece_count: usize,
    received: Vec<Option<Vec<u8>>>,
}

impl MetadataAssembly {
    fn new(total_size: usize) -> Self {
        let piece_count = (total_size + METADATA_PIECE_SIZE - 1) / METADATA_PIECE_SIZE;
        Self {
            total_size,
            piece_count,
            received: vec![None; piece_count],
        }
    }

    fn next_missing(&self) -> Option<u32> {
        self.received
            .iter()
            .position(|s| s.is_none())
            .map(|i| i as u32)
    }

    fn insert(&mut self, piece: usize, data: Vec<u8>) -> Option<Vec<u8>> {
        if piece >= self.piece_count {
            return None;
        }
        self.received[piece] = Some(data);
        if self.received.iter().all(|s| s.is_some()) {
            let mut full = Vec::with_capacity(self.total_size);
            for chunk in self.received.iter().flatten() {
                full.extend_from_slice(chunk);
            }
            if full.len() == self.total_size {
                return Some(full);
            }
        }
        None
    }
}

struct TorrentEntry {
    info_hash: InfoHash,
    info_hash_hex: String,
    save_dir: PathBuf,
    added_at_epoch_secs: u64,
    paused: AtomicBool,
    removed: AtomicBool,
    sequential: AtomicBool,
    error_message: Mutex<Option<String>>,
    meta: RwLock<Option<TorrentMeta>>,
    display_name: RwLock<String>,
    magnet_uri: RwLock<String>,
    priorities: RwLock<Vec<FilePriority>>,
    storage: RwLock<Option<Arc<crate::storage::PosixStorage>>>,
    picker: Mutex<Option<PiecePicker>>,
    trackers: Mutex<Vec<TrackerInfo>>,
    known_peers: Mutex<HashSet<SocketAddr>>,
    dialing_peers: Mutex<HashSet<SocketAddr>>,
    active_peers: Mutex<HashMap<SocketAddr, LivePeerState>>,
    meta_assembly: Mutex<Option<MetadataAssembly>>,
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
    last_tracker_announce: Mutex<Option<Instant>>,
    last_dht_query: Mutex<Option<Instant>>,
    stop_tx: watch::Sender<bool>,
    stop_rx: watch::Receiver<bool>,
}

impl TorrentEntry {
    fn is_private(&self) -> bool {
        self.meta.read().as_ref().map(|m| m.is_private).unwrap_or(false)
    }

    fn current_state(&self, vpn_blocked: bool) -> TorrentState {
        if self.error_message.lock().is_some() {
            return TorrentState::Error;
        }
        if self.paused.load(Ordering::Relaxed) {
            return TorrentState::Paused;
        }
        if vpn_blocked {
            return TorrentState::BlockedByVpn;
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

    fn summary(&self, vpn_blocked: bool) -> TorrentSummary {
        let meta_guard = self.meta.read();
        let (total_bytes, completed_bytes, progress, is_private) = if let Some(ref m) = *meta_guard {
            let picker = self.picker.lock();
            if let Some(ref p) = *picker {
                let sel_total = p.selected_total_bytes();
                let sel_done = p.completed_selected_bytes();
                let prog = if sel_total == 0 {
                    1.0
                } else {
                    (sel_done as f32 / sel_total as f32).clamp(0.0, 1.0)
                };
                (sel_total, sel_done, prog, m.is_private)
            } else {
                (m.total_length, 0, 0.0, m.is_private)
            }
        } else {
            (0, 0, 0.0, false)
        };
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
        TorrentSummary {
            info_hash: self.info_hash_hex.clone(),
            name: self.display_name.read().clone(),
            state: self.current_state(vpn_blocked),
            progress,
            total_bytes,
            completed_bytes,
            downloaded_bytes: dl_total,
            uploaded_bytes: ul_total,
            download_speed_bps: dl_spd,
            upload_speed_bps: ul_spd,
            eta_secs,
            connected_peers: self.active_peers.lock().len() as u32,
            known_peers: self.known_peers.lock().len() as u32,
            ratio,
            is_private,
            sequential: self.sequential.load(Ordering::Relaxed),
            save_dir: self.save_dir.to_string_lossy().to_string(),
            error_message: self.error_message.lock().clone(),
            added_at_epoch_secs: self.added_at_epoch_secs,
        }
    }

    fn to_resume_record(&self) -> ResumeRecord {
        let meta = self.meta.read().clone();
        let (raw_info, trackers, web_seeds, have_bits) = if let Some(ref m) = meta {
            let bits = self
                .picker
                .lock()
                .as_ref()
                .map(|p| bitfield_to_bytes(p.have_slice()))
                .unwrap_or_default();
            (
                Some(m.raw_info.clone()),
                m.trackers.clone(),
                m.web_seeds.clone(),
                bits,
            )
        } else {
            let tr: Vec<Vec<String>> = self
                .trackers
                .lock()
                .iter()
                .map(|t| vec![t.url.clone()])
                .collect();
            (None, tr, Vec::new(), Vec::new())
        };
        ResumeRecord {
            info_hash_hex: self.info_hash_hex.clone(),
            name: self.display_name.read().clone(),
            save_dir: self.save_dir.to_string_lossy().to_string(),
            raw_info,
            trackers,
            web_seeds,
            magnet_uri: Some(self.magnet_uri.read().clone()),
            priorities: self.priorities.read().clone(),
            have_bits,
            paused: self.paused.load(Ordering::Relaxed),
            sequential: self.sequential.load(Ordering::Relaxed),
            downloaded_bytes: self.dl_bytes_total.load(Ordering::Relaxed),
            uploaded_bytes: self.ul_bytes_total.load(Ordering::Relaxed),
            seed_time_secs: self.seed_time_secs.load(Ordering::Relaxed),
            share_limits: self.share_limits.lock().clone(),
            download_limit_bps: self.dl_limiter.lock().limit(),
            upload_limit_bps: self.ul_limiter.lock().limit(),
            added_at_epoch_secs: self.added_at_epoch_secs,
        }
    }
}

pub struct Session {
    config: RwLock<SessionConfig>,
    peer_id: [u8; 20],
    pub listen_port: u16,
    pub gate: Arc<NetworkGate>,
    pub streaming: Arc<StreamingServer>,
    dht: RwLock<Option<DhtHandle>>,
    torrents: RwLock<HashMap<InfoHash, Arc<TorrentEntry>>>,
    global_dl_limiter: Mutex<RateLimiter>,
    global_ul_limiter: Mutex<RateLimiter>,
    global_dl_history: Mutex<VecDeque<u64>>,
    global_ul_history: Mutex<VecDeque<u64>>,
    global_dl_speed: AtomicU64,
    global_ul_speed: AtomicU64,
    global_dl_total: AtomicU64,
    global_ul_total: AtomicU64,
    shutdown: AtomicBool,
}

impl Session {
    pub async fn start(config: SessionConfig) -> Result<Arc<Self>> {
        fs::create_dir_all(&config.default_save_dir)?;
        fs::create_dir_all(config.state_dir.join("resume"))?;

        let gate = NetworkGate::new();
        let streaming = StreamingServer::start().await?;
        let listener = TcpListener::bind(("0.0.0.0", config.listen_port))
            .await
            .or(TcpListener::bind(("0.0.0.0", 0)).await)?;
        let listen_port = listener.local_addr()?.port();
        let peer_id = generate_peer_id(config.anonymous_mode);

        let dl_lim = config.download_limit_bps;
        let ul_lim = config.upload_limit_bps;

        let session = Arc::new(Self {
            config: RwLock::new(config.clone()),
            peer_id,
            listen_port,
            gate: gate.clone(),
            streaming,
            dht: RwLock::new(None),
            torrents: RwLock::new(HashMap::new()),
            global_dl_limiter: Mutex::new(RateLimiter::new(dl_lim)),
            global_ul_limiter: Mutex::new(RateLimiter::new(ul_lim)),
            global_dl_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            global_ul_history: Mutex::new(VecDeque::from(vec![0u64; SPEED_HISTORY_LEN])),
            global_dl_speed: AtomicU64::new(0),
            global_ul_speed: AtomicU64::new(0),
            global_dl_total: AtomicU64::new(0),
            global_ul_total: AtomicU64::new(0),
            shutdown: AtomicBool::new(false),
        });

        if config.enable_dht {
            if let Ok((dht, mut rx)) =
                DhtHandle::start("0.0.0.0:0".parse().unwrap(), gate.clone()).await
            {
                let d_boot = dht.clone();
                tokio::spawn(async move {
                    let nodes: Vec<String> = DEFAULT_BOOTSTRAP_NODES
                        .iter()
                        .map(|s| s.to_string())
                        .collect();
                    d_boot.bootstrap(&nodes).await;
                });
                let s_dht = session.clone();
                tokio::spawn(async move {
                    while let Some(found) = rx.recv().await {
                        if let Some(entry) = s_dht.torrents.read().get(&found.info_hash).cloned() {
                            if !entry.is_private() {
                                let mut kp = entry.known_peers.lock();
                                for p in found.peers {
                                    kp.insert(p);
                                }
                            }
                        }
                    }
                });
                *session.dht.write() = Some(dht);
            }
        }

        // Reload persisted fast-resume records.
        session.load_resume_state();

        // Incoming TCP peer listener.
        let s_acc = session.clone();
        tokio::spawn(async move {
            loop {
                if s_acc.shutdown.load(Ordering::Relaxed) {
                    break;
                }
                let Ok((stream, peer_addr)) = listener.accept().await else {
                    continue;
                };
                if s_acc.gate.check_ip(peer_addr.ip()).is_err() {
                    continue;
                }
                let s_conn = s_acc.clone();
                tokio::spawn(async move {
                    let _ = s_conn.handle_incoming_peer(stream, peer_addr).await;
                });
            }
        });

        // 1-second session supervisor ticker (speeds, history, dialing, trackers, DHT, seeding rules).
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
                s_tick.on_tick(ticks).await;
            }
        });

        Ok(session)
    }

    pub fn update_config(&self, new_cfg: SessionConfig) {
        self.global_dl_limiter
            .lock()
            .set_limit(new_cfg.download_limit_bps);
        self.global_ul_limiter
            .lock()
            .set_limit(new_cfg.upload_limit_bps);
        *self.config.write() = new_cfg;
    }

    pub fn config(&self) -> SessionConfig {
        self.config.read().clone()
    }

    pub fn set_global_limits(&self, dl_bps: u64, ul_bps: u64) {
        self.config.write().download_limit_bps = dl_bps;
        self.config.write().upload_limit_bps = ul_bps;
        self.global_dl_limiter.lock().set_limit(dl_bps);
        self.global_ul_limiter.lock().set_limit(ul_bps);
    }

    pub fn set_proxy(&self, cfg: ProxyConfig) {
        self.gate.set_proxy(cfg);
    }

    pub fn load_ip_blocklist_text(&self, text: &str) -> usize {
        let filter = IpFilter::from_rules_text(text);
        let count = filter.rule_count();
        self.gate.set_ip_filter(filter);
        // Drop any currently connected peer whose IP is now blocked.
        let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for t in list {
            let blocked_addrs: Vec<SocketAddr> = t
                .active_peers
                .lock()
                .keys()
                .filter(|a| self.gate.is_ip_blocked(a.ip()))
                .copied()
                .collect();
            if !blocked_addrs.is_empty() {
                t.known_peers.lock().retain(|a| !self.gate.is_ip_blocked(a.ip()));
                let _ = t.stop_tx.send(false); // keep alive; peer loops check filter too
            }
        }
        count
    }

    /// VPN kill switch control: when `blocked` is true, immediately cancels all active peer connections!
    pub fn set_vpn_blocked(&self, blocked: bool) {
        self.gate.set_vpn_blocked(blocked);
        if blocked {
            let list: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
            for t in list {
                let _ = t.stop_tx.send(true);
                t.active_peers.lock().clear();
                t.dl_speed_bps.store(0, Ordering::Relaxed);
                t.ul_speed_bps.store(0, Ordering::Relaxed);
            }
        }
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
        if self.torrents.read().contains_key(&ih) {
            return Ok(ih_hex);
        }

        let dir = save_dir
            .map(PathBuf::from)
            .unwrap_or_else(|| self.config.read().default_save_dir.clone());
        let prios = priorities
            .filter(|p| p.len() == meta.files.len())
            .unwrap_or_else(|| vec![FilePriority::Normal; meta.files.len()]);
        let storage = crate::storage::PosixStorage::new(dir.clone(), &meta, prios.clone())?;
        let have = vec![false; meta.piece_count()];
        let mut picker = PiecePicker::new(&meta, have, &prios);
        picker.sequential = sequential;

        let tracker_infos = build_tracker_infos(&meta.trackers);
        let (stop_tx, stop_rx) = watch::channel(!start_immediately);
        let cfg = self.config.read().clone();

        let entry = Arc::new(TorrentEntry {
            info_hash: ih,
            info_hash_hex: ih_hex.clone(),
            save_dir: dir,
            added_at_epoch_secs: now_secs(),
            paused: AtomicBool::new(!start_immediately),
            removed: AtomicBool::new(false),
            sequential: AtomicBool::new(sequential),
            error_message: Mutex::new(None),
            display_name: RwLock::new(meta.name.clone()),
            magnet_uri: RwLock::new(meta.to_magnet_uri()),
            meta: RwLock::new(Some(meta.clone())),
            priorities: RwLock::new(prios),
            storage: RwLock::new(Some(storage.clone())),
            picker: Mutex::new(Some(picker)),
            trackers: Mutex::new(tracker_infos),
            known_peers: Mutex::new(HashSet::new()),
            dialing_peers: Mutex::new(HashSet::new()),
            active_peers: Mutex::new(HashMap::new()),
            meta_assembly: Mutex::new(None),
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
            last_tracker_announce: Mutex::new(None),
            last_dht_query: Mutex::new(None),
            stop_tx,
            stop_rx,
        });

        self.register_streaming(&entry, &meta, storage);
        self.torrents.write().insert(ih, entry.clone());
        self.save_resume(&entry);
        Ok(ih_hex)
    }

    pub async fn add_magnet(
        self: &Arc<Self>,
        magnet_uri: &str,
        save_dir: Option<String>,
        sequential: bool,
        start_immediately: bool,
    ) -> Result<String> {
        let magnet = MagnetLink::parse(magnet_uri)?;
        let ih = magnet.info_hash;
        let ih_hex = magnet.info_hash_hex();
        if self.torrents.read().contains_key(&ih) {
            return Ok(ih_hex);
        }

        let dir = save_dir
            .map(PathBuf::from)
            .unwrap_or_else(|| self.config.read().default_save_dir.clone());
        let tracker_tiers: Vec<Vec<String>> = magnet.trackers.iter().map(|t| vec![t.clone()]).collect();
        let (stop_tx, stop_rx) = watch::channel(!start_immediately);
        let cfg = self.config.read().clone();

        let entry = Arc::new(TorrentEntry {
            info_hash: ih,
            info_hash_hex: ih_hex.clone(),
            save_dir: dir,
            added_at_epoch_secs: now_secs(),
            paused: AtomicBool::new(!start_immediately),
            removed: AtomicBool::new(false),
            sequential: AtomicBool::new(sequential),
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
            trackers: Mutex::new(build_tracker_infos(&tracker_tiers)),
            known_peers: Mutex::new(magnet.peers.into_iter().collect()),
            dialing_peers: Mutex::new(HashSet::new()),
            active_peers: Mutex::new(HashMap::new()),
            meta_assembly: Mutex::new(None),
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
            last_tracker_announce: Mutex::new(None),
            last_dht_query: Mutex::new(None),
            stop_tx,
            stop_rx,
        });

        self.torrents.write().insert(ih, entry.clone());
        self.save_resume(&entry);
        Ok(ih_hex)
    }

    /// Directly inject a peer address (useful for `x.pe`, manual peer add, and loopback E2E tests).
    pub fn add_peer(&self, info_hash_hex: &str, addr: SocketAddr) -> Result<()> {
        let ih = parse_info_hash(info_hash_hex)?;
        let entry = self
            .torrents
            .read()
            .get(&ih)
            .cloned()
            .ok_or_else(|| DriftError::NotFound(info_hash_hex.into()))?;
        entry.known_peers.lock().insert(addr);
        Ok(())
    }

    pub async fn pause(&self, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        entry.paused.store(true, Ordering::SeqCst);
        let _ = entry.stop_tx.send(true);
        entry.active_peers.lock().clear();
        entry.dl_speed_bps.store(0, Ordering::Relaxed);
        entry.ul_speed_bps.store(0, Ordering::Relaxed);
        self.save_resume(&entry);
        Ok(())
    }

    pub async fn resume(&self, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        *entry.error_message.lock() = None;
        entry.paused.store(false, Ordering::SeqCst);
        let _ = entry.stop_tx.send(false);
        self.save_resume(&entry);
        Ok(())
    }

    pub async fn pause_all(&self) {
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for e in entries {
            e.paused.store(true, Ordering::SeqCst);
            let _ = e.stop_tx.send(true);
            e.active_peers.lock().clear();
            self.save_resume(&e);
        }
    }

    pub async fn resume_all(&self) {
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for e in entries {
            e.paused.store(false, Ordering::SeqCst);
            let _ = e.stop_tx.send(false);
            self.save_resume(&e);
        }
    }

    pub async fn remove(&self, info_hash_hex: &str, delete_files: bool) -> Result<()> {
        let ih = parse_info_hash(info_hash_hex)?;
        let entry = self
            .torrents
            .write()
            .remove(&ih)
            .ok_or_else(|| DriftError::NotFound(info_hash_hex.into()))?;
        entry.removed.store(true, Ordering::SeqCst);
        let _ = entry.stop_tx.send(true);
        self.streaming.unregister(&ih);
        if delete_files {
            if let Some(storage) = entry.storage.read().clone() {
                let _ = storage.delete_files();
            }
        }
        let resume_file = self
            .config
            .read()
            .state_dir
            .join("resume")
            .join(format!("{}.json", entry.info_hash_hex));
        let _ = fs::remove_file(resume_file);
        Ok(())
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
        let expected_len = entry
            .meta
            .read()
            .as_ref()
            .map(|m| m.files.len())
            .unwrap_or(0);
        if priorities.len() != expected_len {
            return Err(DriftError::InvalidArgument(format!(
                "expected {expected_len} priorities, got {}",
                priorities.len()
            )));
        }
        *entry.priorities.write() = priorities.clone();
        if let Some(storage) = entry.storage.read().clone() {
            storage.update_priorities(&priorities);
        }
        if let Some(ref mut p) = *entry.picker.lock() {
            p.recompute_priorities(&priorities);
        }
        self.save_resume(&entry);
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
        let mut trackers = entry.trackers.lock();
        if !trackers.iter().any(|t| t.url == trimmed) {
            let tier = trackers.len();
            trackers.push(TrackerInfo {
                url: trimmed.to_string(),
                tier,
                status: "Pending".into(),
                seeders: 0,
                leechers: 0,
                last_announce_epoch_secs: None,
            });
        }
        *entry.last_tracker_announce.lock() = None;
        Ok(())
    }

    pub fn recheck(&self, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        let storage = entry
            .storage
            .read()
            .clone()
            .ok_or_else(|| DriftError::InvalidArgument("metadata not ready".into()))?;
        let have = storage.verify_all();
        if let Some(ref mut p) = *entry.picker.lock() {
            for (i, ok) in have.into_iter().enumerate() {
                if ok {
                    p.mark_verified(i);
                }
            }
        }
        self.save_resume(&entry);
        Ok(())
    }

    pub fn force_reannounce(&self, info_hash_hex: &str) -> Result<()> {
        let entry = self.find_entry(info_hash_hex)?;
        *entry.last_tracker_announce.lock() = None;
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

    pub fn snapshot(&self) -> SessionSnapshot {
        let vpn_blocked = self.gate.is_vpn_blocked();
        let mut torrents: Vec<TorrentSummary> = self
            .torrents
            .read()
            .values()
            .map(|e| e.summary(vpn_blocked))
            .collect();
        torrents.sort_by(|a, b| b.added_at_epoch_secs.cmp(&a.added_at_epoch_secs));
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
            streaming_port: self.streaming.port,
            torrents,
        }
    }

    pub fn torrent_detail(&self, info_hash_hex: &str) -> Option<TorrentDetail> {
        let ih = parse_info_hash(info_hash_hex).ok()?;
        let entry = self.torrents.read().get(&ih).cloned()?;
        let vpn_blocked = self.gate.is_vpn_blocked();
        let summary = entry.summary(vpn_blocked);
        let meta = entry.meta.read().clone();
        let prios = entry.priorities.read().clone();

        let (piece_length, piece_count, piece_states, files, comment) = if let Some(ref m) = meta {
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
                    for p in start..=end {
                        if prio == FilePriority::Skip {
                            if states[p] == 0 {
                                states[p] = 3;
                            }
                        } else if have.get(p).copied().unwrap_or(false) {
                            states[p] = 2;
                            let p_start = p as u64 * m.piece_length;
                            let p_end = p_start + m.piece_size(p);
                            let ov_s = p_start.max(f.offset);
                            let ov_e = p_end.min(f.offset + f.length);
                            if ov_e > ov_s {
                                completed += ov_e - ov_s;
                            }
                        } else if downloading.contains(&p) {
                            states[p] = 1;
                        } else if states[p] == 3 {
                            states[p] = 0;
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
            (m.piece_length, m.piece_count(), states, file_infos, m.comment.clone())
        } else {
            (0, 0, Vec::new(), Vec::new(), None)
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
        let trackers = entry.trackers.lock().clone();
        let share_limits = entry.share_limits.lock().clone();
        let download_limit_bps = entry.dl_limiter.lock().limit();
        let upload_limit_bps = entry.ul_limiter.lock().limit();

        Some(TorrentDetail {
            summary,
            magnet_uri,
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
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();
        for e in entries {
            let _ = e.stop_tx.send(true);
            self.save_resume(&e);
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
        meta: &TorrentMeta,
        storage: Arc<crate::storage::PosixStorage>,
    ) {
        let e_have = entry.clone();
        let e_cursor = entry.clone();
        self.streaming.register(Arc::new(StreamTarget {
            meta: meta.clone(),
            storage,
            have_fn: Arc::new(move || {
                e_have
                    .picker
                    .lock()
                    .as_ref()
                    .map(|p| p.have_slice().to_vec())
                    .unwrap_or_default()
            }),
            set_cursor_fn: Arc::new(move |start, window| {
                if let Some(ref mut p) = *e_cursor.picker.lock() {
                    p.set_stream_window(start, window);
                }
            }),
            piece_notify: entry.piece_notify.clone(),
        }));
    }

    fn save_resume(&self, entry: &TorrentEntry) {
        let dir = self.config.read().state_dir.join("resume");
        let _ = fs::create_dir_all(&dir);
        let path = dir.join(format!("{}.json", entry.info_hash_hex));
        let tmp = dir.join(format!("{}.json.tmp", entry.info_hash_hex));
        if let Ok(json) = serde_json::to_vec(&entry.to_resume_record()) {
            if fs::write(&tmp, &json).is_ok() {
                let _ = fs::rename(&tmp, &path);
            }
        }
    }

    fn load_resume_state(self: &Arc<Self>) {
        let dir = self.config.read().state_dir.join("resume");
        let Ok(rd) = fs::read_dir(&dir) else {
            return;
        };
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
            let (meta_opt, storage_opt, picker_opt, prios) = if let Some(raw) = rec.raw_info {
                match TorrentMeta::from_raw_info(raw, Some(ih), rec.trackers.clone(), rec.web_seeds.clone()) {
                    Ok(m) => {
                        let p = if rec.priorities.len() == m.files.len() {
                            rec.priorities.clone()
                        } else {
                            vec![FilePriority::Normal; m.files.len()]
                        };
                        let st = crate::storage::PosixStorage::new(save_dir.clone(), &m, p.clone()).ok();
                        let have = bitfield_from_bytes(&rec.have_bits, m.piece_count());
                        let mut pk = PiecePicker::new(&m, have, &p);
                        pk.sequential = rec.sequential;
                        (Some(m), st, Some(pk), p)
                    }
                    Err(_) => (None, None, None, Vec::new()),
                }
            } else {
                (None, None, None, Vec::new())
            };

            let (stop_tx, stop_rx) = watch::channel(rec.paused);
            let entry = Arc::new(TorrentEntry {
                info_hash: ih,
                info_hash_hex: rec.info_hash_hex,
                save_dir,
                added_at_epoch_secs: rec.added_at_epoch_secs,
                paused: AtomicBool::new(rec.paused),
                removed: AtomicBool::new(false),
                sequential: AtomicBool::new(rec.sequential),
                error_message: Mutex::new(None),
                display_name: RwLock::new(rec.name),
                magnet_uri: RwLock::new(rec.magnet_uri.unwrap_or_default()),
                meta: RwLock::new(meta_opt.clone()),
                priorities: RwLock::new(prios),
                storage: RwLock::new(storage_opt.clone()),
                picker: Mutex::new(picker_opt),
                trackers: Mutex::new(build_tracker_infos(&rec.trackers)),
                known_peers: Mutex::new(HashSet::new()),
                dialing_peers: Mutex::new(HashSet::new()),
                active_peers: Mutex::new(HashMap::new()),
                meta_assembly: Mutex::new(None),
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
                last_tracker_announce: Mutex::new(None),
                last_dht_query: Mutex::new(None),
                stop_tx,
                stop_rx,
            });
            if let (Some(m), Some(st)) = (meta_opt, storage_opt) {
                self.register_streaming(&entry, &m, st);
            }
            self.torrents.write().insert(ih, entry);
        }
    }

    async fn on_tick(self: &Arc<Self>, ticks: u64) {
        let cfg = self.config.read().clone();
        let vpn_blocked = self.gate.is_vpn_blocked();
        let entries: Vec<Arc<TorrentEntry>> = self.torrents.read().values().cloned().collect();

        let mut total_dl = 0u64;
        let mut total_ul = 0u64;
        let mut active_dl_count = 0usize;
        let mut active_seed_count = 0usize;

        for entry in &entries {
            let dl_tick = entry.dl_bytes_tick.swap(0, Ordering::Relaxed);
            let ul_tick = entry.ul_bytes_tick.swap(0, Ordering::Relaxed);
            entry.dl_speed_bps.store(dl_tick, Ordering::Relaxed);
            entry.ul_speed_bps.store(ul_tick, Ordering::Relaxed);
            push_history(&mut entry.dl_history.lock(), dl_tick);
            push_history(&mut entry.ul_history.lock(), ul_tick);
            total_dl += dl_tick;
            total_ul += ul_tick;

            // Update per-peer rates.
            for peer in entry.active_peers.lock().values_mut() {
                peer.dl_speed_bps = peer.dl_bytes_tick;
                peer.ul_speed_bps = peer.ul_bytes_tick;
                peer.dl_bytes_tick = 0;
                peer.ul_bytes_tick = 0;
            }

            // Expire stale requests so dead peers never stall a piece.
            if let Some(ref mut p) = *entry.picker.lock() {
                p.expire_stale_requests(15);
            }

            if entry.paused.load(Ordering::Relaxed) || vpn_blocked {
                continue;
            }

            let is_complete = entry
                .picker
                .lock()
                .as_ref()
                .map(|p| p.is_selected_complete())
                .unwrap_or(false);

            if is_complete {
                let seed_secs = entry.seed_time_secs.fetch_add(1, Ordering::Relaxed) + 1;
                let limits = entry.share_limits.lock().clone();
                let dl_total = entry.dl_bytes_total.load(Ordering::Relaxed);
                let ul_total = entry.ul_bytes_total.load(Ordering::Relaxed);
                let ratio = if dl_total > 0 {
                    ul_total as f64 / dl_total as f64
                } else {
                    0.0
                };
                let ratio_hit = limits.max_ratio > 0.0 && dl_total > 0 && ratio >= limits.max_ratio;
                let time_hit = limits.max_seed_time_secs > 0 && seed_secs >= limits.max_seed_time_secs;
                if ratio_hit || time_hit {
                    entry.paused.store(true, Ordering::SeqCst);
                    let _ = entry.stop_tx.send(true);
                    entry.active_peers.lock().clear();
                    self.save_resume(entry);
                    continue;
                }
                if active_seed_count >= cfg.max_active_seeds {
                    continue;
                }
                active_seed_count += 1;
            } else {
                if active_dl_count >= cfg.max_active_downloads {
                    continue;
                }
                active_dl_count += 1;
            }

            // Periodic tracker announce.
            let should_announce = entry
                .last_tracker_announce
                .lock()
                .map(|t| t.elapsed() >= Duration::from_secs(120))
                .unwrap_or(true);
            if should_announce {
                *entry.last_tracker_announce.lock() = Some(Instant::now());
                let s = self.clone();
                let e = entry.clone();
                tokio::spawn(async move {
                    s.announce_all_trackers(&e).await;
                });
            }

            // Periodic DHT lookup (strictly skipped for BEP 27 private torrents!).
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

            // Dial known peers up to MAX_PEERS_PER_TORRENT.
            let current_active = entry.active_peers.lock().len();
            if current_active < MAX_PEERS_PER_TORRENT {
                let budget = (MAX_PEERS_PER_TORRENT - current_active).min(6);
                let candidates: Vec<SocketAddr> = {
                    let known = entry.known_peers.lock();
                    let active = entry.active_peers.lock();
                    let mut dialing = entry.dialing_peers.lock();
                    let mut list = Vec::new();
                    for &addr in known.iter() {
                        if list.len() >= budget {
                            break;
                        }
                        if !active.contains_key(&addr)
                            && !dialing.contains(&addr)
                            && !self.gate.is_ip_blocked(addr.ip())
                        {
                            dialing.insert(addr);
                            list.push(addr);
                        }
                    }
                    list
                };
                for addr in candidates {
                    let s = self.clone();
                    let e = entry.clone();
                    tokio::spawn(async move {
                        let _ = s.dial_peer(e.clone(), addr).await;
                        e.dialing_peers.lock().remove(&addr);
                    });
                }
            }

            if ticks % 30 == 0 {
                self.save_resume(entry);
            }
        }

        self.global_dl_speed.store(total_dl, Ordering::Relaxed);
        self.global_ul_speed.store(total_ul, Ordering::Relaxed);
        push_history(&mut self.global_dl_history.lock(), total_dl);
        push_history(&mut self.global_ul_history.lock(), total_ul);
    }

    async fn announce_all_trackers(self: &Arc<Self>, entry: &Arc<TorrentEntry>) {
        let cfg = self.config.read().clone();
        let urls: Vec<String> = entry.trackers.lock().iter().map(|t| t.url.clone()).collect();
        let left = entry
            .picker
            .lock()
            .as_ref()
            .map(|p| p.remaining_selected_bytes())
            .unwrap_or(1);
        let params = AnnounceParams {
            info_hash: entry.info_hash,
            peer_id: self.peer_id,
            port: self.listen_port,
            uploaded: entry.ul_bytes_total.load(Ordering::Relaxed),
            downloaded: entry.dl_bytes_total.load(Ordering::Relaxed),
            left,
            event: AnnounceEvent::Started,
            num_want: 50,
            anonymous: cfg.anonymous_mode,
            https_only: cfg.https_only_trackers,
        };

        for url in urls {
            if entry.paused.load(Ordering::Relaxed) || self.gate.is_vpn_blocked() {
                break;
            }
            match tracker::announce(&url, &params, &self.gate).await {
                Ok(resp) => {
                    {
                        let mut kp = entry.known_peers.lock();
                        for p in resp.peers {
                            if !self.gate.is_ip_blocked(p.ip()) {
                                kp.insert(p);
                            }
                        }
                    }
                    let mut trs = entry.trackers.lock();
                    if let Some(t) = trs.iter_mut().find(|t| t.url == url) {
                        t.status = "Working".into();
                        t.seeders = resp.seeders;
                        t.leechers = resp.leechers;
                        t.last_announce_epoch_secs = Some(now_secs());
                    }
                }
                Err(e) => {
                    let mut trs = entry.trackers.lock();
                    if let Some(t) = trs.iter_mut().find(|t| t.url == url) {
                        t.status = format!("Error: {e}");
                        t.last_announce_epoch_secs = Some(now_secs());
                    }
                }
            }
        }
    }

    async fn dial_peer(self: &Arc<Self>, entry: Arc<TorrentEntry>, addr: SocketAddr) -> Result<()> {
        if entry.paused.load(Ordering::Relaxed) || entry.removed.load(Ordering::Relaxed) {
            return Ok(());
        }
        let cfg = self.config.read().clone();
        let stream = match cfg.encryption {
            EncryptionMode::Off => {
                let tcp = connect_peer_tcp(&self.gate, addr, Duration::from_secs(6)).await?;
                PeerStream::plain(tcp)
            }
            EncryptionMode::Require => {
                let tcp = connect_peer_tcp(&self.gate, addr, Duration::from_secs(6)).await?;
                initiate_mse(tcp, &entry.info_hash, false).await?
            }
            EncryptionMode::Prefer => {
                let tcp = connect_peer_tcp(&self.gate, addr, Duration::from_secs(6)).await?;
                match tokio::time::timeout(
                    Duration::from_secs(5),
                    initiate_mse(tcp, &entry.info_hash, true),
                )
                .await
                {
                    Ok(Ok(ps)) => ps,
                    _ => {
                        let tcp2 = connect_peer_tcp(&self.gate, addr, Duration::from_secs(6)).await?;
                        PeerStream::plain(tcp2)
                    }
                }
            }
        };

        self.run_peer_session(entry, addr, stream, false, None)
            .await
    }

    async fn handle_incoming_peer(
        self: &Arc<Self>,
        stream: tokio::net::TcpStream,
        addr: SocketAddr,
    ) -> Result<()> {
        let cfg = self.config.read().clone();
        let active_hashes: Vec<InfoHash> = self.torrents.read().keys().copied().collect();
        if active_hashes.is_empty() {
            return Ok(());
        }
        let (mut ps, matched_hash) = tokio::time::timeout(
            Duration::from_secs(6),
            accept_incoming(stream, &active_hashes, cfg.encryption),
        )
        .await
        .map_err(|_| DriftError::Crypto("incoming handshake timed out".into()))??;

        let remote_hs =
            tokio::time::timeout(Duration::from_secs(5), read_handshake(&mut ps))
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
        if entry.paused.load(Ordering::Relaxed) || self.gate.is_vpn_blocked() {
            return Ok(());
        }
        self.run_peer_session(entry, addr, ps, true, Some(remote_hs))
            .await
    }

    async fn run_peer_session(
        self: &Arc<Self>,
        entry: Arc<TorrentEntry>,
        addr: SocketAddr,
        mut stream: PeerStream,
        incoming: bool,
        incoming_hs: Option<Handshake>,
    ) -> Result<()> {
        let cfg = self.config.read().clone();
        let is_private = entry.is_private();
        let our_hs = Handshake::new(entry.info_hash, self.peer_id, cfg.enable_dht && !is_private);

        write_handshake(&mut stream, &our_hs).await?;
        let remote_hs = match incoming_hs {
            Some(hs) => hs,
            None => tokio::time::timeout(Duration::from_secs(6), read_handshake(&mut stream))
                .await
                .map_err(|_| DriftError::Network("handshake timed out".into()))??,
        };

        if remote_hs.info_hash != entry.info_hash || remote_hs.peer_id == self.peer_id {
            return Ok(());
        }

        // Send BEP 10 extended handshake when supported.
        let pex_allowed = cfg.enable_pex && !is_private;
        if remote_hs.supports_extended() {
            let meta_size = entry.meta.read().as_ref().map(|m| m.raw_info.len());
            let ext_hs = encode_ext_handshake(
                meta_size,
                pex_allowed,
                Some(self.listen_port),
                cfg.anonymous_mode,
            );
            write_message(&mut stream, &ext_hs).await?;
        }

        // Send our Bitfield / HaveAll / HaveNone (drop lock before awaiting I/O).
        let init_msg = {
            if let Some(ref picker) = *entry.picker.lock() {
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
            write_message(&mut stream, &msg).await?;
        }
        stream.flush().await?;

        let (have_tx, mut have_rx) = tokio::sync::mpsc::unbounded_channel::<u32>();
        let initial_client = parse_client_name(&remote_hs.peer_id, None);
        let encrypted = stream.encrypted;
        entry.active_peers.lock().insert(
            addr,
            LivePeerState {
                addr,
                client: initial_client,
                encrypted,
                incoming,
                peer_choking: true,
                peer_interested: false,
                am_interested: false,
                bits: Vec::new(),
                dl_bytes_tick: 0,
                ul_bytes_tick: 0,
                dl_speed_bps: 0,
                ul_speed_bps: 0,
                have_tx,
            },
        );

        let mut peer_bits: Vec<bool> = Vec::new();
        let mut peer_had_all = false;
        let mut pending_bitfield: Option<Vec<u8>> = None;
        let mut peer_choking = true;
        let mut am_interested = false;
        let mut peer_ext_meta: Option<u8> = None;
        let mut peer_ext_pex: Option<u8> = None;
        let mut inflight: HashSet<BlockReq> = HashSet::new();
        let mut stop_rx = entry.stop_rx.clone();
        let mut pex_interval = tokio::time::interval(Duration::from_secs(60));
        pex_interval.tick().await;
        let mut ka_interval = tokio::time::interval(Duration::from_secs(90));
        ka_interval.tick().await;

        let res: Result<()> = loop {
            if entry.paused.load(Ordering::Relaxed)
                || entry.removed.load(Ordering::Relaxed)
                || self.gate.is_vpn_blocked()
                || self.gate.is_ip_blocked(addr.ip())
            {
                break Ok(());
            }

            // Once magnet metadata arrives, materialize any deferred HaveAll/Bitfield and send Interested.
            let meta_piece_count = entry.meta.read().as_ref().map(|m| m.piece_count());
            if let Some(count) = meta_piece_count {
                if peer_bits.len() != count && (peer_had_all || pending_bitfield.is_some()) {
                    peer_bits = if peer_had_all {
                        vec![true; count]
                    } else if let Some(bf) = pending_bitfield.take() {
                        bitfield_from_bytes(&bf, count)
                    } else {
                        vec![false; count]
                    };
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
                        write_message(&mut stream, &PeerMessage::Interested).await?;
                        stream.flush().await?;
                        if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                            p.am_interested = true;
                        }
                    }
                }
            }

            // Pump block requests if unchoked and interested.
            if !peer_choking && am_interested && inflight.len() < PIPELINE_DEPTH {
                let to_req = {
                    let mut picker_guard = entry.picker.lock();
                    if let Some(ref mut picker) = *picker_guard {
                        picker.next_requests(&peer_bits, PIPELINE_DEPTH - inflight.len(), &inflight)
                    } else {
                        Vec::new()
                    }
                };
                for r in to_req {
                    inflight.insert(r);
                    write_message(
                        &mut stream,
                        &PeerMessage::Request {
                            index: r.piece,
                            begin: r.begin,
                            length: r.length,
                        },
                    )
                    .await?;
                }
                let _ = stream.flush().await;
            }

            tokio::select! {
                _ = stop_rx.changed() => {
                    if *stop_rx.borrow() {
                        break Ok(());
                    }
                }
                Some(piece_idx) = have_rx.recv() => {
                    let _ = write_message(&mut stream, &PeerMessage::Have(piece_idx)).await;
                    let _ = stream.flush().await;
                }
                _ = pex_interval.tick() => {
                    if pex_allowed {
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
                                let _ = write_message(&mut stream, &msg).await;
                            }
                        }
                    }
                }
                _ = ka_interval.tick() => {
                    let _ = write_message(&mut stream, &PeerMessage::KeepAlive).await;
                }
                msg_res = read_message(&mut stream) => {
                    let msg = match msg_res {
                        Ok(m) => m,
                        Err(e) => break Err(e),
                    };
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
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.peer_interested = true;
                            }
                            // Unchoke interested peers promptly (respecting upload rate limiters).
                            write_message(&mut stream, &PeerMessage::Unchoke).await?;
                            stream.flush().await?;
                        }
                        PeerMessage::NotInterested => {
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.peer_interested = false;
                            }
                        }
                        PeerMessage::Have(idx) => {
                            let idx = idx as usize;
                            if peer_bits.len() <= idx {
                                let count = entry.meta.read().as_ref().map(|m| m.piece_count()).unwrap_or(idx + 1);
                                peer_bits.resize(count.max(idx + 1), false);
                            }
                            if !peer_bits[idx] {
                                peer_bits[idx] = true;
                                if let Some(ref mut picker) = *entry.picker.lock() {
                                    picker.add_peer_have(idx);
                                }
                                if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                    p.bits = peer_bits.clone();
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
                                    write_message(&mut stream, &PeerMessage::Interested).await?;
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = true;
                                    }
                                }
                            }
                        }
                        PeerMessage::Bitfield(bf) => {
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
                                    write_message(&mut stream, &PeerMessage::Interested).await?;
                                    stream.flush().await?;
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = true;
                                    }
                                }
                            } else {
                                pending_bitfield = Some(bf);
                            }
                        }
                        PeerMessage::HaveAll => {
                            peer_had_all = true;
                            let count_opt = entry.meta.read().as_ref().map(|m| m.piece_count());
                            if let Some(count) = count_opt {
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
                                    write_message(&mut stream, &PeerMessage::Interested).await?;
                                    stream.flush().await?;
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.am_interested = true;
                                    }
                                }
                            }
                        }
                        PeerMessage::HaveNone => {
                            let count = entry.meta.read().as_ref().map(|m| m.piece_count()).unwrap_or(0);
                            peer_bits = vec![false; count];
                        }
                        PeerMessage::Request { index, begin, length } => {
                            if length > 64 * 1024 {
                                break Err(DriftError::Network("oversized block request".into()));
                            }
                            let storage_opt = entry.storage.read().clone();
                            if let Some(storage) = storage_opt {
                                let has = entry
                                    .picker
                                    .lock()
                                    .as_ref()
                                    .map(|p| p.has_piece(index as usize))
                                    .unwrap_or(false);
                                if has {
                                    if let Ok(block) = storage.read_block(index as usize, begin, length) {
                                        let len = block.len() as u64;
                                        let wait = self
                                            .global_ul_limiter
                                            .lock()
                                            .consume(len)
                                            .max(entry.ul_limiter.lock().consume(len));
                                        if !wait.is_zero() {
                                            tokio::time::sleep(wait).await;
                                        }
                                        write_message(&mut stream, &PeerMessage::Piece { index, begin, block }).await?;
                                        entry.ul_bytes_total.fetch_add(len, Ordering::Relaxed);
                                        entry.ul_bytes_tick.fetch_add(len, Ordering::Relaxed);
                                        self.global_ul_total.fetch_add(len, Ordering::Relaxed);
                                        if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                            p.ul_bytes_tick += len;
                                        }
                                    }
                                }
                            }
                        }
                        PeerMessage::Piece { index, begin, block } => {
                            let len = block.len() as u64;
                            let req = BlockReq { piece: index, begin, length: block.len() as u32 };
                            inflight.remove(&req);

                            let wait = self
                                .global_dl_limiter
                                .lock()
                                .consume(len)
                                .max(entry.dl_limiter.lock().consume(len));
                            if !wait.is_zero() {
                                tokio::time::sleep(wait).await;
                            }

                            entry.dl_bytes_total.fetch_add(len, Ordering::Relaxed);
                            entry.dl_bytes_tick.fetch_add(len, Ordering::Relaxed);
                            self.global_dl_total.fetch_add(len, Ordering::Relaxed);
                            if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                p.dl_bytes_tick += len;
                            }

                            let completed = entry
                                .picker
                                .lock()
                                .as_ref()
                                .and_then(|_| None::<Vec<u8>>);
                            let _ = completed;
                            let piece_data = entry
                                .picker
                                .lock()
                                .as_mut()
                                .and_then(|p| p.record_block(index, begin, &block));

                            if let Some(data) = piece_data {
                                let expected = entry
                                    .meta
                                    .read()
                                    .as_ref()
                                    .and_then(|m| m.pieces.get(index as usize).copied());
                                if let Some(exp_hash) = expected {
                                    if sha1_bytes(&data) == exp_hash {
                                        let storage_opt = entry.storage.read().clone();
                                        if let Some(storage) = storage_opt {
                                            if let Err(e) = storage.write_piece(index as usize, &data) {
                                                *entry.error_message.lock() = Some(format!("Disk write error: {e}"));
                                                break Err(e);
                                            }
                                        }
                                        let all_done = {
                                            let mut pg = entry.picker.lock();
                                            if let Some(ref mut p) = *pg {
                                                p.mark_verified(index as usize);
                                                p.is_selected_complete()
                                            } else {
                                                false
                                            }
                                        };
                                        entry.piece_notify.notify_waiters();
                                        // Broadcast Have to all connected peers.
                                        for p in entry.active_peers.lock().values() {
                                            let _ = p.have_tx.send(index);
                                        }
                                        if all_done {
                                            self.save_resume(&entry);
                                            am_interested = false;
                                            let _ = write_message(&mut stream, &PeerMessage::NotInterested).await;
                                        }
                                    } else if let Some(ref mut p) = *entry.picker.lock() {
                                        p.mark_corrupt(index as usize);
                                    }
                                }
                            }
                        }
                        PeerMessage::RejectRequest { index, begin, length } => {
                            let req = BlockReq { piece: index, begin, length };
                            inflight.remove(&req);
                            if let Some(ref mut p) = *entry.picker.lock() {
                                p.release_request(&req);
                            }
                        }
                        PeerMessage::Extended { ext_id: 0, payload } => {
                            if let Ok(ext) = decode_ext_handshake(&payload) {
                                peer_ext_meta = ext.ut_metadata;
                                peer_ext_pex = ext.ut_pex;
                                if let Some(c) = ext.client.as_deref() {
                                    if let Some(p) = entry.active_peers.lock().get_mut(&addr) {
                                        p.client = parse_client_name(&remote_hs.peer_id, Some(c));
                                    }
                                }
                                // If we are a magnet waiting on metadata, start requesting BEP 9 pieces!
                                if entry.meta.read().is_none() {
                                    if let (Some(mid), Some(sz)) = (peer_ext_meta, ext.metadata_size) {
                                        let next_piece = {
                                            let mut ma = entry.meta_assembly.lock();
                                            if ma.is_none() {
                                                *ma = Some(MetadataAssembly::new(sz));
                                            }
                                            ma.as_ref().and_then(|a| a.next_missing())
                                        };
                                        if let Some(p) = next_piece {
                                            write_message(&mut stream, &encode_metadata_msg(mid, MetadataMessage::Request(p))).await?;
                                            stream.flush().await?;
                                        }
                                    }
                                }
                            }
                        }
                        PeerMessage::Extended { ext_id: LOCAL_EXT_METADATA_ID, payload } => {
                            if let Ok(mmsg) = decode_metadata_msg(&payload) {
                                match mmsg {
                                    MetadataMessage::Request(piece) => {
                                        if let Some(mid) = peer_ext_meta {
                                            let raw_opt = entry.meta.read().as_ref().map(|m| m.raw_info.clone());
                                            if let Some(raw) = raw_opt {
                                                let start = piece as usize * METADATA_PIECE_SIZE;
                                                if start < raw.len() {
                                                    let end = (start + METADATA_PIECE_SIZE).min(raw.len());
                                                    let msg = encode_metadata_msg(
                                                        mid,
                                                        MetadataMessage::Data {
                                                            piece,
                                                            total_size: raw.len(),
                                                            data: raw[start..end].to_vec(),
                                                        },
                                                    );
                                                    write_message(&mut stream, &msg).await?;
                                                } else {
                                                    let msg = encode_metadata_msg(mid, MetadataMessage::Reject(piece));
                                                    write_message(&mut stream, &msg).await?;
                                                }
                                            }
                                        }
                                    }
                                    MetadataMessage::Data { piece, total_size: _, data } => {
                                        if entry.meta.read().is_none() {
                                            let (assembled, next_req) = {
                                                let mut ma = entry.meta_assembly.lock();
                                                if let Some(ref mut asm) = *ma {
                                                    let full = asm.insert(piece as usize, data);
                                                    let nxt = if full.is_none() { asm.next_missing() } else { None };
                                                    (full, nxt)
                                                } else {
                                                    (None, None)
                                                }
                                            };
                                            if let Some(raw_info) = assembled {
                                                let tr_tiers: Vec<Vec<String>> = entry
                                                    .trackers
                                                    .lock()
                                                    .iter()
                                                    .map(|t| vec![t.url.clone()])
                                                    .collect();
                                                if let Ok(meta) = TorrentMeta::from_raw_info(
                                                    raw_info,
                                                    Some(entry.info_hash),
                                                    tr_tiers,
                                                    Vec::new(),
                                                ) {
                                                    let prios = vec![FilePriority::Normal; meta.files.len()];
                                                    if let Ok(st) = crate::storage::PosixStorage::new(
                                                        entry.save_dir.clone(),
                                                        &meta,
                                                        prios.clone(),
                                                    ) {
                                                        let mut pk = PiecePicker::new(
                                                            &meta,
                                                            vec![false; meta.piece_count()],
                                                            &prios,
                                                        );
                                                        pk.sequential = entry.sequential.load(Ordering::Relaxed);
                                                        *entry.display_name.write() = meta.name.clone();
                                                        *entry.priorities.write() = prios;
                                                        *entry.storage.write() = Some(st.clone());
                                                        *entry.picker.lock() = Some(pk);
                                                        *entry.meta.write() = Some(meta.clone());
                                                        self.register_streaming(&entry, &meta, st);
                                                        self.save_resume(&entry);
                                                    }
                                                } else {
                                                    // Corrupt metadata; reset assembly and retry.
                                                    *entry.meta_assembly.lock() = None;
                                                }
                                            } else if let (Some(mid), Some(np)) = (peer_ext_meta, next_req) {
                                                write_message(&mut stream, &encode_metadata_msg(mid, MetadataMessage::Request(np))).await?;
                                                stream.flush().await?;
                                            }
                                        }
                                    }
                                    MetadataMessage::Reject(_) => {}
                                }
                            }
                        }
                        PeerMessage::Extended { ext_id: LOCAL_EXT_PEX_ID, payload } if pex_allowed => {
                            if let Ok(new_peers) = decode_pex_added(&payload) {
                                let mut kp = entry.known_peers.lock();
                                for np in new_peers {
                                    if !self.gate.is_ip_blocked(np.ip()) && kp.len() < 500 {
                                        kp.insert(np);
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
        };

        // Cleanup peer state and release any in-flight requests.
        if !peer_bits.is_empty() {
            if let Some(ref mut picker) = *entry.picker.lock() {
                picker.remove_peer_bitfield(&peer_bits);
            }
        }
        if let Some(ref mut picker) = *entry.picker.lock() {
            for r in inflight.drain() {
                picker.release_request(&r);
            }
        }
        entry.active_peers.lock().remove(&addr);
        res
    }
}

fn build_tracker_infos(tiers: &[Vec<String>]) -> Vec<TrackerInfo> {
    let mut out = Vec::new();
    for (tier_idx, tier) in tiers.iter().enumerate() {
        for url in tier {
            out.push(TrackerInfo {
                url: url.clone(),
                tier: tier_idx,
                status: "Pending".into(),
                seeders: 0,
                leechers: 0,
                last_announce_epoch_secs: None,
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

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

pub fn unused_ip_check(_ip: IpAddr) -> bool {
    let _ = wire::MAX_MESSAGE_LEN;
    true
}
