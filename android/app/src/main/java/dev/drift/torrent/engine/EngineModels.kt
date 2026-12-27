package dev.drift.torrent.engine

import androidx.compose.runtime.Immutable
import dev.drift.torrent.data.prefs.AppSettings

enum class TorrentStatus {
    QUEUED,
    FETCHING_METADATA,
    CHECKING,
    DOWNLOADING,
    SEEDING,
    COMPLETED,
    PAUSED,
    BLOCKED_BY_VPN,
    ERROR;

    val isActive: Boolean
        get() = this == DOWNLOADING || this == SEEDING || this == FETCHING_METADATA || this == CHECKING

    val label: String
        get() = when (this) {
            QUEUED -> "Queued"
            FETCHING_METADATA -> "Metadata"
            CHECKING -> "Checking"
            DOWNLOADING -> "Downloading"
            SEEDING -> "Seeding"
            COMPLETED -> "Completed"
            PAUSED -> "Paused"
            BLOCKED_BY_VPN -> "VPN Blocked"
            ERROR -> "Error"
        }
}

enum class FilePriorityModel(val code: Int, val label: String) {
    SKIP(0, "Skip"),
    LOW(1, "Low"),
    NORMAL(2, "Normal"),
    HIGH(3, "High")
}

@Immutable
data class TorrentSummaryUi(
    val infoHash: String,
    val name: String,
    val state: TorrentStatus,
    val progress: Float,
    val totalBytes: Long,
    val completedBytes: Long,
    val downloadedBytes: Long,
    val uploadedBytes: Long,
    val downloadSpeedBps: Long,
    val uploadSpeedBps: Long,
    val etaSecs: Long?,
    val connectedPeers: Int,
    val knownPeers: Int,
    val ratio: Double,
    val isPrivate: Boolean,
    val sequential: Boolean,
    val saveDir: String,
    val errorMessage: String?,
    val addedAtEpochSecs: Long
)

@Immutable
data class TorrentFileUi(
    val index: Int,
    val path: String,
    val length: Long,
    val completedBytes: Long,
    val progress: Float,
    val priority: FilePriorityModel
)

@Immutable
data class PeerUi(
    val addr: String,
    val client: String,
    val encrypted: Boolean,
    val incoming: Boolean,
    val peerChoking: Boolean,
    val peerInterested: Boolean,
    val amInterested: Boolean,
    val progress: Float,
    val downloadSpeedBps: Long,
    val uploadSpeedBps: Long
)

@Immutable
data class TrackerUi(
    val url: String,
    val tier: Int,
    val status: String,
    val seeders: Int,
    val leechers: Int,
    val lastAnnounceEpochSecs: Long?
)

@Immutable
data class ShareLimitsUi(
    val maxRatio: Double = 0.0,
    val maxSeedTimeSecs: Long = 0L
)

@Immutable
data class TorrentDetailUi(
    val summary: TorrentSummaryUi,
    val magnetUri: String,
    val pieceLength: Long,
    val pieceCount: Int,
    val pieceStates: List<Byte>,
    val downloadHistory: List<Long>,
    val uploadHistory: List<Long>,
    val files: List<TorrentFileUi>,
    val peers: List<PeerUi>,
    val trackers: List<TrackerUi>,
    val shareLimits: ShareLimitsUi,
    val downloadLimitBps: Long,
    val uploadLimitBps: Long,
    val comment: String?
)

@Immutable
data class SessionSnapshotUi(
    val downloadSpeedBps: Long = 0L,
    val uploadSpeedBps: Long = 0L,
    val totalDownloadedBytes: Long = 0L,
    val totalUploadedBytes: Long = 0L,
    val downloadHistory: List<Long> = List(60) { 0L },
    val uploadHistory: List<Long> = List(60) { 0L },
    val listenPort: Int = 0,
    val dhtNodes: Int = 0,
    val vpnBlocked: Boolean = false,
    val ipFilterRules: Int = 0,
    val streamingPort: Int = 0,
    val torrents: List<TorrentSummaryUi> = emptyList()
)

@Immutable
data class InspectedTorrentUi(
    val infoHash: String,
    val name: String,
    val totalBytes: Long,
    val pieceLength: Long,
    val pieceCount: Int,
    val isPrivate: Boolean,
    val files: List<TorrentFileUi>,
    val trackers: List<String>,
    val magnetUri: String
)

@Immutable
data class CreateTorrentResultUi(
    val infoHash: String,
    val outputPath: String,
    val magnetUri: String,
    val totalBytes: Long,
    val pieceCount: Int
)

@Immutable
data class WebUiStatusUi(
    val running: Boolean = false,
    val port: Int = 0
)

/**
 * Clean abstraction over the Rust UniFFI engine enabling pure JVM unit tests with fakes.
 */
interface EngineClient {
    fun snapshot(): SessionSnapshotUi
    fun torrentDetail(infoHash: String): TorrentDetailUi?
    fun addMagnet(magnetUri: String, saveDir: String?, sequential: Boolean, startImmediately: Boolean): String
    fun addTorrentBytes(
        bytes: ByteArray,
        saveDir: String?,
        priorities: List<FilePriorityModel>?,
        sequential: Boolean,
        startImmediately: Boolean
    ): String
    fun inspectTorrentBytes(bytes: ByteArray): InspectedTorrentUi
    fun parseMagnet(uri: String): InspectedTorrentUi
    fun pause(infoHash: String)
    fun resume(infoHash: String)
    fun pauseAll()
    fun resumeAll()
    fun remove(infoHash: String, deleteFiles: Boolean)
    fun setSequential(infoHash: String, sequential: Boolean)
    fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>)
    fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long)
    fun setShareLimits(infoHash: String, limits: ShareLimitsUi)
    fun addTracker(infoHash: String, url: String)
    fun forceReannounce(infoHash: String)
    fun recheck(infoHash: String)
    fun streamUrl(infoHash: String, fileIndex: Int): String
    fun applySettings(settings: AppSettings, defaultSaveDir: String, stateDir: String)
    fun setVpnBlocked(blocked: Boolean)
    fun loadIpBlocklist(rulesText: String): Int
    fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?
    ): CreateTorrentResultUi
    fun hashWebUiPassword(password: String): String
    fun configureWebUi(enabled: Boolean, port: Int, username: String, passwordHash: String): WebUiStatusUi
    fun webUiStatus(): WebUiStatusUi
    fun shutdown()
}
