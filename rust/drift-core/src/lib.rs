// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Kinjal Bhavsar

pub mod bencode;
pub mod crypto;
pub mod dht;
pub mod error;
pub mod http_client;
pub mod ip_filter;
pub mod lsd;
pub mod metainfo;
pub mod picker;
pub mod portmap;
pub mod proxy;
pub mod rss_regex;
pub mod session;
pub mod storage;
pub mod streaming;
pub mod tracker;
pub mod utp;
pub mod webseed;
pub mod webui;
pub mod wire;

pub use crypto::EncryptionMode;
pub use error::{DriftError, Result};
pub use metainfo::{
    create_torrent, CreateTorrentOptions, FilePriority, MagnetLink, TorrentMeta, TorrentVersion,
};
pub use proxy::{ProxyConfig, ProxyKind};
pub use rss_regex::{filter_rss_titles, matches_rss_filter, validate_rss_regex};
pub use session::{
    EventLogEntry, PeerInfo, Session, SessionConfig, SessionSnapshot, ShareLimits, TorrentDetail,
    TorrentFileInfo, TorrentState, TorrentSummary, TrackerInfo,
};
pub use webui::{hash_password, verify_password, WebUiServer, WebUiSettings};
