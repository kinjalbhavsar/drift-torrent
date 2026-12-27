use thiserror::Error;

/// Unified error type for the Drift BitTorrent engine.
#[derive(Debug, Error)]
pub enum DriftError {
    #[error("Bencode parse error: {0}")]
    Bencode(String),

    #[error("Invalid torrent metainfo: {0}")]
    Metainfo(String),

    #[error("Unsafe path rejected (path traversal protection): {0}")]
    PathTraversal(String),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("Network error: {0}")]
    Network(String),

    #[error("Tracker error: {0}")]
    Tracker(String),

    #[error("Encryption/handshake error: {0}")]
    Crypto(String),

    #[error("Proxy error: {0}")]
    Proxy(String),

    #[error("Blocked by VPN kill switch")]
    BlockedByVpn,

    #[error("Blocked by IP filter")]
    BlockedByFilter,

    #[error("Torrent not found: {0}")]
    NotFound(String),

    #[error("Invalid argument: {0}")]
    InvalidArgument(String),

    #[error("Internal error: {0}")]
    Internal(String),
}

pub type Result<T> = std::result::Result<T, DriftError>;
