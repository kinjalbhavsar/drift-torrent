// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Kinjal Bhavsar

use drift_core::{
    create_torrent, filter_rss_titles as filter_rss_titles_core, hash_password,
    matches_rss_filter as matches_rss_filter_core,
    validate_rss_regex as validate_rss_regex_core, CreateTorrentOptions, DriftError,
    EncryptionMode, EventLogEntry, FilePriority, MagnetLink, PeerInfo, ProxyConfig, ProxyKind,
    Session, SessionConfig, SessionSnapshot, ShareLimits, TorrentDetail, TorrentFileInfo,
    TorrentMeta, TorrentState, TorrentSummary, TorrentVersion, TrackerInfo, WebUiServer,
    WebUiSettings,
};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, Once};
use tokio::runtime::Runtime;

uniffi::setup_scaffolding!();

static LOG_INIT: Once = Once::new();

fn init_logging() {
    LOG_INIT.call_once(|| {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("DriftCore"),
            );
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = tracing_subscriber::fmt().with_target(false).try_init();
        }
    });
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum DriftFfiError {
    #[error("{message}")]
    Engine { message: String },
}

impl From<DriftError> for DriftFfiError {
    fn from(e: DriftError) -> Self {
        DriftFfiError::Engine {
            message: e.to_string(),
        }
    }
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum TorrentVersionFfi {
    V1,
    V2,
    Hybrid,
}

impl From<TorrentVersionFfi> for TorrentVersion {
    fn from(v: TorrentVersionFfi) -> Self {
        match v {
            TorrentVersionFfi::V1 => TorrentVersion::V1,
            TorrentVersionFfi::V2 => TorrentVersion::V2,
            TorrentVersionFfi::Hybrid => TorrentVersion::Hybrid,
        }
    }
}

impl From<TorrentVersion> for TorrentVersionFfi {
    fn from(v: TorrentVersion) -> Self {
        match v {
            TorrentVersion::V1 => TorrentVersionFfi::V1,
            TorrentVersion::V2 => TorrentVersionFfi::V2,
            TorrentVersion::Hybrid => TorrentVersionFfi::Hybrid,
        }
    }
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum EncryptionPolicy {
    Off,
    Prefer,
    Require,
}

impl From<EncryptionPolicy> for EncryptionMode {
    fn from(p: EncryptionPolicy) -> Self {
        match p {
            EncryptionPolicy::Off => EncryptionMode::Off,
            EncryptionPolicy::Prefer => EncryptionMode::Prefer,
            EncryptionPolicy::Require => EncryptionMode::Require,
        }
    }
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum ProxyKindFfi {
    None,
    Socks5,
    HttpConnect,
}

impl From<ProxyKindFfi> for ProxyKind {
    fn from(k: ProxyKindFfi) -> Self {
        match k {
            ProxyKindFfi::None => ProxyKind::None,
            ProxyKindFfi::Socks5 => ProxyKind::Socks5,
            ProxyKindFfi::HttpConnect => ProxyKind::HttpConnect,
        }
    }
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum TorrentStateFfi {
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

impl From<TorrentState> for TorrentStateFfi {
    fn from(s: TorrentState) -> Self {
        match s {
            TorrentState::Queued => TorrentStateFfi::Queued,
            TorrentState::FetchingMetadata => TorrentStateFfi::FetchingMetadata,
            TorrentState::Checking => TorrentStateFfi::Checking,
            TorrentState::Downloading => TorrentStateFfi::Downloading,
            TorrentState::Seeding => TorrentStateFfi::Seeding,
            TorrentState::Completed => TorrentStateFfi::Completed,
            TorrentState::Paused => TorrentStateFfi::Paused,
            TorrentState::ConstraintPaused => TorrentStateFfi::ConstraintPaused,
            TorrentState::BlockedByVpn => TorrentStateFfi::BlockedByVpn,
            TorrentState::Error => TorrentStateFfi::Error,
        }
    }
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum FilePriorityFfi {
    Skip,
    Low,
    Normal,
    High,
}

impl From<FilePriorityFfi> for FilePriority {
    fn from(p: FilePriorityFfi) -> Self {
        match p {
            FilePriorityFfi::Skip => FilePriority::Skip,
            FilePriorityFfi::Low => FilePriority::Low,
            FilePriorityFfi::Normal => FilePriority::Normal,
            FilePriorityFfi::High => FilePriority::High,
        }
    }
}

impl From<FilePriority> for FilePriorityFfi {
    fn from(p: FilePriority) -> Self {
        match p {
            FilePriority::Skip => FilePriorityFfi::Skip,
            FilePriority::Low => FilePriorityFfi::Low,
            FilePriority::Normal => FilePriorityFfi::Normal,
            FilePriority::High => FilePriorityFfi::High,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ShareLimitsFfi {
    pub max_ratio: f64,
    pub max_seed_time_secs: u64,
}

impl From<ShareLimitsFfi> for ShareLimits {
    fn from(s: ShareLimitsFfi) -> Self {
        Self {
            max_ratio: s.max_ratio,
            max_seed_time_secs: s.max_seed_time_secs,
        }
    }
}

impl From<ShareLimits> for ShareLimitsFfi {
    fn from(s: ShareLimits) -> Self {
        Self {
            max_ratio: s.max_ratio,
            max_seed_time_secs: s.max_seed_time_secs,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ProxySettingsFfi {
    pub kind: ProxyKindFfi,
    pub host: String,
    pub port: u16,
    pub username: Option<String>,
    pub password: Option<String>,
    pub proxy_peers: bool,
    pub proxy_trackers: bool,
    pub proxy_hostnames: bool,
    pub proxy_kill_switch: bool,
}

impl From<ProxySettingsFfi> for ProxyConfig {
    fn from(p: ProxySettingsFfi) -> Self {
        Self {
            kind: p.kind.into(),
            host: p.host,
            port: p.port,
            username: p.username,
            password: p.password,
            proxy_peers: p.proxy_peers,
            proxy_trackers: p.proxy_trackers,
            proxy_hostnames: p.proxy_hostnames,
            proxy_kill_switch: p.proxy_kill_switch,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EngineSettingsFfi {
    pub default_save_dir: String,
    pub state_dir: String,
    pub listen_port: u16,
    pub encryption: EncryptionPolicy,
    pub enable_dht: bool,
    pub enable_pex: bool,
    pub anonymous_mode: bool,
    pub https_only_trackers: bool,
    pub download_limit_bps: u64,
    pub upload_limit_bps: u64,
    pub max_active_downloads: u32,
    pub max_active_seeds: u32,
    pub default_share_limits: ShareLimitsFfi,
    pub initial_vpn_blocked: bool,
    pub initial_lan_discovery_blocked: bool,
    pub initial_proxy: ProxySettingsFfi,
    pub initial_ip_filter_path: Option<String>,
    pub enable_utp: bool,
    pub enable_upnp: bool,
    pub enable_lsd: bool,
    pub enable_web_seeds: bool,
    pub direct_play_ram_mb: u32,
}

impl From<EngineSettingsFfi> for SessionConfig {
    fn from(c: EngineSettingsFfi) -> Self {
        Self {
            default_save_dir: PathBuf::from(c.default_save_dir),
            state_dir: PathBuf::from(c.state_dir),
            listen_port: c.listen_port,
            encryption: c.encryption.into(),
            enable_dht: c.enable_dht,
            enable_pex: c.enable_pex,
            anonymous_mode: c.anonymous_mode,
            https_only_trackers: c.https_only_trackers,
            download_limit_bps: c.download_limit_bps,
            upload_limit_bps: c.upload_limit_bps,
            max_active_downloads: c.max_active_downloads as usize,
            max_active_seeds: c.max_active_seeds as usize,
            default_share_limits: c.default_share_limits.into(),
            initial_vpn_blocked: c.initial_vpn_blocked,
            initial_lan_discovery_blocked: c.initial_lan_discovery_blocked,
            initial_proxy: c.initial_proxy.into(),
            initial_ip_filter_path: c.initial_ip_filter_path.map(PathBuf::from),
            enable_utp: c.enable_utp,
            enable_upnp: c.enable_upnp,
            enable_lsd: c.enable_lsd,
            enable_web_seeds: c.enable_web_seeds,
            direct_play_ram_mb: c.direct_play_ram_mb as usize,
            allow_private_web_seeds: false,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EventLogEntryFfi {
    pub id: u64,
    pub timestamp_epoch_secs: u64,
    pub level: String,
    pub category: String,
    pub message: String,
}

impl From<EventLogEntry> for EventLogEntryFfi {
    fn from(e: EventLogEntry) -> Self {
        Self {
            id: e.id,
            timestamp_epoch_secs: e.timestamp_epoch_secs,
            level: e.level,
            category: e.category,
            message: e.message,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct HttpHeaderFfi {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RemoteHttpResponseFfi {
    pub status: u16,
    pub set_cookies: Vec<String>,
    pub body: Vec<u8>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TorrentSummaryFfi {
    pub info_hash: String,
    pub name: String,
    pub state: TorrentStateFfi,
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
    pub version: TorrentVersionFfi,
    pub save_dir: String,
    pub error_message: Option<String>,
    pub added_at_epoch_secs: u64,
    pub priorities_version: u64,
}

impl From<TorrentSummary> for TorrentSummaryFfi {
    fn from(t: TorrentSummary) -> Self {
        Self {
            info_hash: t.info_hash,
            name: t.name,
            state: t.state.into(),
            user_paused: t.user_paused,
            progress: t.progress,
            total_bytes: t.total_bytes,
            completed_bytes: t.completed_bytes,
            downloaded_bytes: t.downloaded_bytes,
            uploaded_bytes: t.uploaded_bytes,
            download_speed_bps: t.download_speed_bps,
            upload_speed_bps: t.upload_speed_bps,
            eta_secs: t.eta_secs,
            connected_peers: t.connected_peers,
            known_peers: t.known_peers,
            ratio: t.ratio,
            is_private: t.is_private,
            sequential: t.sequential,
            super_seeding: t.super_seeding,
            version: t.version.into(),
            save_dir: t.save_dir,
            error_message: t.error_message,
            added_at_epoch_secs: t.added_at_epoch_secs,
            priorities_version: t.priorities_version,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TorrentFileInfoFfi {
    pub index: u32,
    pub path: String,
    pub length: u64,
    pub completed_bytes: u64,
    pub progress: f32,
    pub priority: FilePriorityFfi,
}

impl From<TorrentFileInfo> for TorrentFileInfoFfi {
    fn from(f: TorrentFileInfo) -> Self {
        Self {
            index: f.index as u32,
            path: f.path,
            length: f.length,
            completed_bytes: f.completed_bytes,
            progress: f.progress,
            priority: f.priority.into(),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PeerInfoFfi {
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

impl From<PeerInfo> for PeerInfoFfi {
    fn from(p: PeerInfo) -> Self {
        Self {
            addr: p.addr,
            client: p.client,
            encrypted: p.encrypted,
            incoming: p.incoming,
            peer_choking: p.peer_choking,
            peer_interested: p.peer_interested,
            am_interested: p.am_interested,
            progress: p.progress,
            download_speed_bps: p.download_speed_bps,
            upload_speed_bps: p.upload_speed_bps,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrackerInfoFfi {
    pub url: String,
    pub tier: u32,
    pub status: String,
    pub seeders: u32,
    pub leechers: u32,
    pub last_announce_epoch_secs: Option<u64>,
}

impl From<TrackerInfo> for TrackerInfoFfi {
    fn from(t: TrackerInfo) -> Self {
        Self {
            url: t.url,
            tier: t.tier as u32,
            status: t.status,
            seeders: t.seeders,
            leechers: t.leechers,
            last_announce_epoch_secs: t.last_announce_epoch_secs,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TorrentDetailFfi {
    pub summary: TorrentSummaryFfi,
    pub magnet_uri: String,
    pub info_hash_v2: Option<String>,
    pub version: TorrentVersionFfi,
    pub super_seeding: bool,
    pub piece_length: u64,
    pub piece_count: u32,
    pub piece_states: Vec<u8>,
    pub download_history: Vec<u64>,
    pub upload_history: Vec<u64>,
    pub files: Vec<TorrentFileInfoFfi>,
    pub peers: Vec<PeerInfoFfi>,
    pub trackers: Vec<TrackerInfoFfi>,
    pub share_limits: ShareLimitsFfi,
    pub download_limit_bps: u64,
    pub upload_limit_bps: u64,
    pub comment: Option<String>,
}

impl From<TorrentDetail> for TorrentDetailFfi {
    fn from(d: TorrentDetail) -> Self {
        Self {
            summary: d.summary.into(),
            magnet_uri: d.magnet_uri,
            info_hash_v2: d.info_hash_v2,
            version: d.version.into(),
            super_seeding: d.super_seeding,
            piece_length: d.piece_length,
            piece_count: d.piece_count as u32,
            piece_states: d.piece_states,
            download_history: d.download_history,
            upload_history: d.upload_history,
            files: d.files.into_iter().map(Into::into).collect(),
            peers: d.peers.into_iter().map(Into::into).collect(),
            trackers: d.trackers.into_iter().map(Into::into).collect(),
            share_limits: d.share_limits.into(),
            download_limit_bps: d.download_limit_bps,
            upload_limit_bps: d.upload_limit_bps,
            comment: d.comment,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SessionSnapshotFfi {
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
    pub torrents: Vec<TorrentSummaryFfi>,
}

impl From<SessionSnapshot> for SessionSnapshotFfi {
    fn from(s: SessionSnapshot) -> Self {
        Self {
            download_speed_bps: s.download_speed_bps,
            upload_speed_bps: s.upload_speed_bps,
            total_downloaded_bytes: s.total_downloaded_bytes,
            total_uploaded_bytes: s.total_uploaded_bytes,
            download_history: s.download_history,
            upload_history: s.upload_history,
            listen_port: s.listen_port,
            dht_nodes: s.dht_nodes,
            vpn_blocked: s.vpn_blocked,
            ip_filter_rules: s.ip_filter_rules,
            blocklist_failed: s.blocklist_failed,
            blocklist_error: s.blocklist_error,
            streaming_port: s.streaming_port,
            torrents: s.torrents.into_iter().map(Into::into).collect(),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct InspectedTorrentFfi {
    pub info_hash: String,
    pub name: String,
    pub total_bytes: u64,
    pub piece_length: u64,
    pub piece_count: u32,
    pub is_private: bool,
    pub version: TorrentVersionFfi,
    pub files: Vec<TorrentFileInfoFfi>,
    pub trackers: Vec<String>,
    pub magnet_uri: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CreateTorrentRequestFfi {
    pub source_path: String,
    pub output_path: String,
    pub piece_length: u64,
    pub trackers: Vec<String>,
    pub comment: Option<String>,
    pub is_private: bool,
    pub name_override: Option<String>,
    pub version: TorrentVersionFfi,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CreateTorrentResultFfi {
    pub info_hash: String,
    pub output_path: String,
    pub magnet_uri: String,
    pub total_bytes: u64,
    pub piece_count: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct WebUiConfigFfi {
    pub enabled: bool,
    pub bind_addr: String,
    pub port: u16,
    pub username: String,
    pub password_hash: String,
    pub use_tls: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct WebUiStatusFfi {
    pub running: bool,
    pub port: u16,
    pub use_tls: bool,
    pub cert_fingerprint: Option<String>,
}

#[derive(uniffi::Object)]
pub struct DriftEngine {
    runtime: Arc<Runtime>,
    session: Arc<Session>,
    webui: Mutex<Option<WebUiServer>>,
    webui_op_lock: tokio::sync::Mutex<()>,
    webui_gen: AtomicU64,
    is_shutdown: AtomicBool,
}

#[uniffi::export]
impl DriftEngine {
    #[uniffi::constructor]
    pub fn new(settings: EngineSettingsFfi) -> Result<Arc<Self>, DriftFfiError> {
        init_logging();
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(4)
                .enable_all()
                .thread_name("drift-rt")
                .build()
                .map_err(|e| DriftFfiError::Engine {
                    message: format!("failed to build tokio runtime: {e}"),
                })?,
        );
        let cfg: SessionConfig = settings.into();
        let session = runtime
            .block_on(Session::start(cfg))
            .map_err(DriftFfiError::from)?;
        Ok(Arc::new(Self {
            runtime,
            session,
            webui: Mutex::new(None),
            webui_op_lock: tokio::sync::Mutex::new(()),
            webui_gen: AtomicU64::new(0),
            is_shutdown: AtomicBool::new(false),
        }))
    }

    pub fn snapshot(&self) -> SessionSnapshotFfi {
        self.session.snapshot().into()
    }

    pub fn recent_logs(&self) -> Vec<EventLogEntryFfi> {
        self.session.recent_logs().into_iter().map(Into::into).collect()
    }

    pub fn torrent_detail(&self, info_hash: String) -> Option<TorrentDetailFfi> {
        self.session.torrent_detail(&info_hash).map(Into::into)
    }

    pub fn add_magnet(
        &self,
        magnet_uri: String,
        save_dir: Option<String>,
        sequential: bool,
        start_immediately: bool,
    ) -> Result<String, DriftFfiError> {
        self.runtime
            .block_on(self.session.add_magnet(
                &magnet_uri,
                save_dir,
                sequential,
                start_immediately,
            ))
            .map_err(DriftFfiError::from)
    }

    pub fn add_direct_play_magnet(
        &self,
        magnet_uri: String,
        ram_mb: u32,
    ) -> Result<String, DriftFfiError> {
        self.runtime
            .block_on(self.session.add_direct_play_magnet(&magnet_uri, ram_mb as usize))
            .map_err(DriftFfiError::from)
    }

    pub fn add_torrent_bytes(
        &self,
        torrent_bytes: Vec<u8>,
        save_dir: Option<String>,
        priorities: Option<Vec<FilePriorityFfi>>,
        sequential: bool,
        start_immediately: bool,
    ) -> Result<String, DriftFfiError> {
        let p = priorities.map(|v| v.into_iter().map(Into::into).collect());
        self.runtime
            .block_on(self.session.add_torrent_bytes(
                &torrent_bytes,
                save_dir,
                p,
                sequential,
                start_immediately,
            ))
            .map_err(DriftFfiError::from)
    }

    pub fn export_torrent_bytes(&self, info_hash: String) -> Result<Vec<u8>, DriftFfiError> {
        self.session
            .export_torrent_bytes(&info_hash)
            .map_err(DriftFfiError::from)
    }

    pub fn pause(&self, info_hash: String) -> Result<(), DriftFfiError> {
        self.runtime
            .block_on(self.session.pause(&info_hash))
            .map_err(DriftFfiError::from)
    }

    pub fn resume(&self, info_hash: String) -> Result<(), DriftFfiError> {
        self.runtime
            .block_on(self.session.resume(&info_hash))
            .map_err(DriftFfiError::from)
    }

    pub fn pause_all(&self) {
        self.runtime.block_on(self.session.pause_all());
    }

    pub fn resume_all(&self) {
        self.runtime.block_on(self.session.resume_all());
    }

    pub fn remove(&self, info_hash: String, delete_files: bool) -> Result<(), DriftFfiError> {
        self.runtime
            .block_on(self.session.remove(&info_hash, delete_files))
            .map_err(DriftFfiError::from)
    }

    pub fn move_torrent_storage(
        &self,
        info_hash: String,
        new_save_dir: String,
    ) -> Result<(), DriftFfiError> {
        self.runtime
            .block_on(self.session.move_torrent_storage(&info_hash, new_save_dir))
            .map_err(DriftFfiError::from)
    }

    pub fn set_sequential(&self, info_hash: String, sequential: bool) -> Result<(), DriftFfiError> {
        self.runtime
            .block_on(self.session.set_sequential(&info_hash, sequential))
            .map_err(DriftFfiError::from)
    }

    pub fn set_super_seeding(&self, info_hash: String, enabled: bool) -> Result<(), DriftFfiError> {
        self.session
            .set_super_seeding(&info_hash, enabled)
            .map_err(DriftFfiError::from)
    }

    pub fn set_file_priorities(
        &self,
        info_hash: String,
        priorities: Vec<FilePriorityFfi>,
    ) -> Result<(), DriftFfiError> {
        let p = priorities.into_iter().map(Into::into).collect();
        self.runtime
            .block_on(self.session.set_file_priorities(&info_hash, p))
            .map_err(DriftFfiError::from)
    }

    pub fn set_torrent_limits(
        &self,
        info_hash: String,
        download_limit_bps: u64,
        upload_limit_bps: u64,
    ) -> Result<(), DriftFfiError> {
        self.session
            .set_torrent_limits(&info_hash, download_limit_bps, upload_limit_bps)
            .map_err(DriftFfiError::from)
    }

    pub fn set_share_limits(
        &self,
        info_hash: String,
        limits: ShareLimitsFfi,
    ) -> Result<(), DriftFfiError> {
        self.session
            .set_share_limits(&info_hash, limits.into())
            .map_err(DriftFfiError::from)
    }

    pub fn add_tracker(&self, info_hash: String, url: String) -> Result<(), DriftFfiError> {
        self.session
            .add_tracker(&info_hash, &url)
            .map_err(DriftFfiError::from)
    }

    pub fn remove_tracker(&self, info_hash: String, url: String) -> Result<(), DriftFfiError> {
        self.session
            .remove_tracker(&info_hash, &url)
            .map_err(DriftFfiError::from)
    }

    pub fn force_reannounce(&self, info_hash: String) -> Result<(), DriftFfiError> {
        self.session
            .force_reannounce(&info_hash)
            .map_err(DriftFfiError::from)
    }

    pub fn recheck(&self, info_hash: String) -> Result<(), DriftFfiError> {
        let _guard = self.runtime.enter();
        self.session.recheck(&info_hash).map_err(DriftFfiError::from)
    }

    pub fn stream_url(&self, info_hash: String, file_index: u32) -> Result<String, DriftFfiError> {
        self.session
            .stream_url(&info_hash, file_index as usize)
            .map_err(DriftFfiError::from)
    }

    pub fn create_lan_cast_url(
        &self,
        bind_ip: String,
        info_hash: String,
        file_index: u32,
        ttl_secs: u64,
    ) -> Result<String, DriftFfiError> {
        self.runtime
            .block_on(self.session.create_lan_cast_url(
                &bind_ip,
                &info_hash,
                file_index as usize,
                ttl_secs,
            ))
            .map_err(DriftFfiError::from)
    }

    pub fn fetch_url_gated(
        &self,
        url: String,
        max_bytes: u64,
        block_private_ips: bool,
    ) -> Result<Vec<u8>, DriftFfiError> {
        const MAX_FFI_HTTP_BYTES: u64 = 64 * 1024 * 1024;
        let cap = max_bytes.clamp(1, MAX_FFI_HTTP_BYTES) as usize;
        self.runtime
            .block_on(
                self.session
                    .fetch_url_gated(&url, cap, block_private_ips),
            )
            .map_err(DriftFfiError::from)
    }

    pub fn update_settings(&self, settings: EngineSettingsFfi) {
        let _guard = self.runtime.enter();
        self.session.update_config(settings.into());
    }

    pub fn set_proxy(&self, proxy: ProxySettingsFfi) {
        let _guard = self.runtime.enter();
        self.session.set_proxy(proxy.into());
    }

    pub fn set_vpn_blocked(&self, blocked: bool) {
        let _guard = self.runtime.enter();
        self.session.set_vpn_blocked(blocked);
    }

    pub fn set_lan_discovery_blocked(&self, blocked: bool) {
        let _guard = self.runtime.enter();
        self.session.set_lan_discovery_blocked(blocked);
    }

    pub fn remote_http_request(
        &self,
        url: String,
        method: String,
        headers: Vec<HttpHeaderFfi>,
        body: Option<Vec<u8>>,
        pinned_cert_sha256: Option<String>,
        max_bytes: u64,
    ) -> Result<RemoteHttpResponseFfi, DriftFfiError> {
        const MAX_FFI_HTTP_BYTES: u64 = 64 * 1024 * 1024;
        let hdrs: Vec<(String, String)> = headers.into_iter().map(|h| (h.name, h.value)).collect();
        let cap = max_bytes.clamp(1, MAX_FFI_HTTP_BYTES) as usize;
        let resp = self
            .runtime
            .block_on(self.session.remote_http_request(
                &url,
                &method,
                &hdrs,
                body.as_deref(),
                pinned_cert_sha256.as_deref(),
                cap,
            ))
            .map_err(DriftFfiError::from)?;
        let set_cookies = resp
            .headers
            .into_iter()
            .filter(|(k, _)| k.eq_ignore_ascii_case("set-cookie"))
            .map(|(_, v)| v)
            .collect();
        Ok(RemoteHttpResponseFfi {
            status: resp.status,
            set_cookies,
            body: resp.body,
        })
    }

    pub fn set_constraint_paused(&self, paused: bool) {
        self.session.set_constraint_paused(paused);
    }

    pub fn load_ip_blocklist(&self, rules_text: String) -> u32 {
        self.session.load_ip_blocklist_text(&rules_text) as u32
    }

    pub fn load_ip_blocklist_file(&self, path: String) -> Result<u32, DriftFfiError> {
        self.session
            .load_ip_blocklist_file(&path)
            .map(|c| c as u32)
            .map_err(DriftFfiError::from)
    }

    pub fn configure_webui(&self, cfg: WebUiConfigFfi) -> Result<WebUiStatusFfi, DriftFfiError> {
        let generation = self.webui_gen.fetch_add(1, Ordering::SeqCst) + 1;
        self.runtime.block_on(async {
            let _op = self.webui_op_lock.lock().await;
            let existing = {
                let mut guard = self.webui.lock().unwrap_or_else(|e| e.into_inner());
                if self.webui_gen.load(Ordering::Acquire) != generation {
                    return Ok(WebUiStatusFfi {
                        running: false,
                        port: 0,
                        use_tls: false,
                        cert_fingerprint: None,
                    });
                }
                guard.take()
            };
            if let Some(mut existing) = existing {
                existing.stop_and_wait().await;
            }
            if !cfg.enabled
                || self.is_shutdown.load(Ordering::Acquire)
                || self.webui_gen.load(Ordering::Acquire) != generation
            {
                return Ok(WebUiStatusFfi {
                    running: false,
                    port: 0,
                    use_tls: false,
                    cert_fingerprint: None,
                });
            }
            let bind_addr = if cfg.bind_addr.trim().is_empty() {
                "127.0.0.1".into()
            } else {
                cfg.bind_addr
            };
            let mut server = WebUiServer::start(
                self.session.clone(),
                WebUiSettings {
                    enabled: true,
                    bind_addr,
                    port: cfg.port,
                    username: cfg.username,
                    password_hash: cfg.password_hash,
                    use_tls: cfg.use_tls,
                },
            )
            .await
            .map_err(DriftFfiError::from)?;
            let status = WebUiStatusFfi {
                running: true,
                port: server.bound_port,
                use_tls: server.use_tls,
                cert_fingerprint: server.cert_fingerprint.clone(),
            };
            let stale = {
                let mut guard = self.webui.lock().unwrap_or_else(|e| e.into_inner());
                if self.is_shutdown.load(Ordering::Acquire)
                    || self.webui_gen.load(Ordering::Acquire) != generation
                {
                    true
                } else {
                    *guard = Some(server);
                    return Ok(status);
                }
            };
            if stale {
                server.stop_and_wait().await;
            }
            Ok(WebUiStatusFfi {
                running: false,
                port: 0,
                use_tls: false,
                cert_fingerprint: None,
            })
        })
    }

    pub fn webui_status(&self) -> WebUiStatusFfi {
        match self.webui.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            Some(s) => WebUiStatusFfi {
                running: true,
                port: s.bound_port,
                use_tls: s.use_tls,
                cert_fingerprint: s.cert_fingerprint.clone(),
            },
            None => WebUiStatusFfi {
                running: false,
                port: 0,
                use_tls: false,
                cert_fingerprint: None,
            },
        }
    }

    pub fn shutdown(&self) {
        self.is_shutdown.store(true, Ordering::Release);
        self.webui_gen.fetch_add(1, Ordering::SeqCst);
        self.runtime.block_on(async {
            let _op = self.webui_op_lock.lock().await;
            let existing = self.webui.lock().unwrap_or_else(|e| e.into_inner()).take();
            if let Some(mut w) = existing {
                w.stop_and_wait().await;
            }
        });
        let _guard = self.runtime.enter();
        self.session.shutdown();
    }
}

impl Drop for DriftEngine {
    fn drop(&mut self) {
        if let Some(mut w) = self.webui.lock().unwrap_or_else(|e| e.into_inner()).take() {
            w.stop();
        }
        let _guard = self.runtime.enter();
        self.session.shutdown();
    }
}

/// Inspect a `.torrent` file buffer safely without adding it to the session.
#[uniffi::export]
pub fn inspect_torrent_bytes(bytes: Vec<u8>) -> Result<InspectedTorrentFfi, DriftFfiError> {
    let meta = TorrentMeta::from_bencode(&bytes).map_err(DriftFfiError::from)?;
    Ok(InspectedTorrentFfi {
        info_hash: meta.info_hash_hex(),
        name: meta.name.clone(),
        total_bytes: meta.total_length,
        piece_length: meta.piece_length,
        piece_count: meta.piece_count() as u32,
        is_private: meta.is_private,
        version: meta.version.into(),
        files: meta
            .files
            .iter()
            .map(|f| TorrentFileInfoFfi {
                index: f.index as u32,
                path: f.relative_path.clone(),
                length: f.length,
                completed_bytes: 0,
                progress: 0.0,
                priority: FilePriorityFfi::Normal,
            })
            .collect(),
        trackers: meta.flat_trackers(),
        magnet_uri: meta.to_magnet_uri(),
    })
}

/// Parse & validate a magnet URI safely.
#[uniffi::export]
pub fn parse_magnet_uri(uri: String) -> Result<InspectedTorrentFfi, DriftFfiError> {
    let m = MagnetLink::parse(&uri).map_err(DriftFfiError::from)?;
    let ih = m.info_hash_hex();
    let version = match (m.has_v1, m.info_hash_v2.is_some()) {
        (true, true) => TorrentVersionFfi::Hybrid,
        (false, true) => TorrentVersionFfi::V2,
        _ => TorrentVersionFfi::V1,
    };
    Ok(InspectedTorrentFfi {
        name: m
            .display_name
            .clone()
            .unwrap_or_else(|| format!("Magnet {}", &ih[..8])),
        info_hash: ih,
        total_bytes: m.exact_length.unwrap_or(0),
        piece_length: 0,
        piece_count: 0,
        is_private: false,
        version,
        files: Vec::new(),
        trackers: m.trackers,
        magnet_uri: uri,
    })
}

/// Create a new `.torrent` file (v1, v2, or Hybrid) from a local file or directory.
#[uniffi::export]
pub fn create_torrent_file(
    request: CreateTorrentRequestFfi,
) -> Result<CreateTorrentResultFfi, DriftFfiError> {
    use std::io::Write;
    let (bytes, meta, magnet_uri) = create_torrent(
        std::path::Path::new(&request.source_path),
        CreateTorrentOptions {
            piece_length: request.piece_length,
            trackers: request.trackers,
            comment: request.comment,
            is_private: request.is_private,
            name_override: request.name_override,
            version: request.version.into(),
        },
        |_| {},
    )
    .map_err(DriftFfiError::from)?;
    let mut f = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&request.output_path)
        .map_err(|e| DriftFfiError::Engine {
            message: format!("failed to create .torrent file: {e}"),
        })?;
    f.write_all(&bytes).map_err(|e| DriftFfiError::Engine {
        message: format!("failed to write .torrent file: {e}"),
    })?;
    Ok(CreateTorrentResultFfi {
        info_hash: meta.info_hash_hex(),
        output_path: request.output_path,
        magnet_uri,
        total_bytes: meta.total_length,
        piece_count: meta.piece_count() as u32,
    })
}

/// Hash a WebUI password with salted PBKDF2-HMAC-SHA256 inside Rust.
#[uniffi::export]
pub fn hash_webui_password(password: String) -> String {
    hash_password(&password)
}

/// Validate a user-supplied RSS filter regex with linear-time Rust `regex` bounds.
/// Returns `None` if valid (or empty), or an error message if invalid or too complex.
#[uniffi::export]
pub fn validate_rss_regex(pattern: String) -> Option<String> {
    validate_rss_regex_core(&pattern)
}

/// Match an RSS item title against include/exclude regexes using linear-time Rust `regex`.
/// Fails closed (returns `false`) on invalid or overly complex regex patterns.
#[uniffi::export]
pub fn matches_rss_filter(title: String, include_regex: String, exclude_regex: String) -> bool {
    matches_rss_filter_core(&title, &include_regex, &exclude_regex)
}

/// Match a batch of RSS item titles against include/exclude regexes, compiling each regex once.
/// Fails closed (all `false`) on invalid or overly complex regex patterns.
#[uniffi::export]
pub fn filter_rss_titles(
    titles: Vec<String>,
    include_regex: String,
    exclude_regex: String,
) -> Vec<bool> {
    filter_rss_titles_core(&titles, &include_regex, &exclude_regex)
}
