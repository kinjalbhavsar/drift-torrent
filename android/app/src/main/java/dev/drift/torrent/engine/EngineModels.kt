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
    CONSTRAINT_PAUSED,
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
            CONSTRAINT_PAUSED -> "Paused (Constraint)"
            BLOCKED_BY_VPN -> "VPN Blocked"
            ERROR -> "Error"
        }
}

enum class TorrentVersionModel(val label: String) {
    V1("v1"),
    V2("v2"),
    HYBRID("Hybrid")
}

enum class FilePriorityModel(val code: Int, val label: String) {
    SKIP(0, "Skip"),
    LOW(1, "Low"),
    NORMAL(2, "Normal"),
    HIGH(3, "High")
}

@Immutable
data class EventLogEntryUi(
    val id: Long = 0L,
    val timestampEpochSecs: Long,
    val level: String,
    val category: String,
    val message: String
)

data class RemoteHttpResponseUi(
    val status: Int,
    val setCookies: List<String>,
    val body: ByteArray
)

@Immutable
data class TorrentSummaryUi(
    val infoHash: String,
    val name: String,
    val state: TorrentStatus,
    val userPaused: Boolean = false,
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
    val superSeeding: Boolean = false,
    val version: TorrentVersionModel = TorrentVersionModel.V1,
    val saveDir: String,
    val errorMessage: String?,
    val addedAtEpochSecs: Long,
    val prioritiesVersion: Long = 0L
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
class PieceStates(val bytes: ByteArray = ByteArray(0)) {
    val size: Int get() = bytes.size
    fun isEmpty(): Boolean = bytes.isEmpty()
    operator fun get(index: Int): Byte = bytes[index]

    override fun equals(other: Any?): Boolean =
        this === other || (other is PieceStates && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()
}

@Immutable
data class TorrentDetailUi(
    val summary: TorrentSummaryUi,
    val magnetUri: String,
    val infoHashV2: String? = null,
    val version: TorrentVersionModel = TorrentVersionModel.V1,
    val superSeeding: Boolean = false,
    val pieceLength: Long,
    val pieceCount: Int,
    val pieceStates: PieceStates,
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
    val blocklistFailed: Boolean = false,
    val blocklistError: String? = null,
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
    val version: TorrentVersionModel = TorrentVersionModel.V1,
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
    val port: Int = 0,
    val useTls: Boolean = false,
    val certFingerprint: String? = null
)

/**
 * Clean abstraction over the Rust UniFFI engine enabling pure JVM unit tests with fakes.
 */
interface EngineClient {
    fun snapshot(): SessionSnapshotUi
    fun recentLogs(): List<EventLogEntryUi> = emptyList()
    fun torrentDetail(infoHash: String): TorrentDetailUi?
    fun addMagnet(magnetUri: String, saveDir: String?, sequential: Boolean, startImmediately: Boolean): String
    fun addDirectPlayMagnet(magnetUri: String, ramMb: Int): String = addMagnet(magnetUri, null, true, true)
    fun addTorrentBytes(
        bytes: ByteArray,
        saveDir: String?,
        priorities: List<FilePriorityModel>?,
        sequential: Boolean,
        startImmediately: Boolean
    ): String
    fun exportTorrentBytes(infoHash: String): ByteArray = ByteArray(0)
    fun inspectTorrentBytes(bytes: ByteArray): InspectedTorrentUi
    fun parseMagnet(uri: String): InspectedTorrentUi
    fun pause(infoHash: String)
    fun resume(infoHash: String)
    fun pauseAll()
    fun resumeAll()
    fun remove(infoHash: String, deleteFiles: Boolean)
    fun moveTorrentStorage(infoHash: String, newSaveDir: String) {}
    fun setSequential(infoHash: String, sequential: Boolean)
    fun setSuperSeeding(infoHash: String, enabled: Boolean) {}
    fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>)
    fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long)
    fun setShareLimits(infoHash: String, limits: ShareLimitsUi)
    fun addTracker(infoHash: String, url: String)
    fun removeTracker(infoHash: String, url: String) {}
    fun forceReannounce(infoHash: String)
    fun recheck(infoHash: String)
    fun streamUrl(infoHash: String, fileIndex: Int): String
    fun createLanCastUrl(bindIp: String, infoHash: String, fileIndex: Int, ttlSecs: Long = 3600L): String =
        streamUrl(infoHash, fileIndex)
    fun fetchUrlGated(url: String, maxBytes: Long = 16L * 1024L * 1024L, blockPrivateIps: Boolean = true): ByteArray =
        throw UnsupportedOperationException("fetchUrlGated not implemented")
    fun applySettings(settings: AppSettings, defaultSaveDir: String, stateDir: String, overrideDlBps: Long? = null, overrideUlBps: Long? = null)
    fun setVpnBlocked(blocked: Boolean)
    fun setLanDiscoveryBlocked(blocked: Boolean) {}
    fun setConstraintPaused(paused: Boolean) {}
    fun remoteHttpRequest(
        url: String,
        method: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null,
        pinnedCertSha256: String? = null,
        maxBytes: Long = 4L * 1024L * 1024L
    ): RemoteHttpResponseUi = throw UnsupportedOperationException("remoteHttpRequest not implemented")
    fun loadIpBlocklist(rulesText: String): Int
    fun loadIpBlocklistFile(path: String): Int = 0
    fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?,
        version: TorrentVersionModel = TorrentVersionModel.V1
    ): CreateTorrentResultUi
    fun hashWebUiPassword(password: String): String
    fun configureWebUi(
        enabled: Boolean,
        bindAddr: String = "127.0.0.1",
        port: Int,
        username: String,
        passwordHash: String,
        useTls: Boolean = true
    ): WebUiStatusUi
    fun webUiStatus(): WebUiStatusUi
    fun shutdown()
}
