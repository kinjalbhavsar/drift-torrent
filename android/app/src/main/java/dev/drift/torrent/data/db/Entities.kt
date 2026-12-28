package dev.drift.torrent.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "rss_feeds")
data class RssFeedEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val url: String,
    val includeRegex: String = "",
    val excludeRegex: String = "",
    val autoDownload: Boolean = true,
    val refreshMinutes: Int = 30,
    val lastCheckedEpochMs: Long = 0L,
    val lastError: String? = null,
    val enabled: Boolean = true
)

@Entity(
    tableName = "rss_items",
    foreignKeys = [
        ForeignKey(
            entity = RssFeedEntity::class,
            parentColumns = ["id"],
            childColumns = ["feedId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["feedId", "guid"], unique = true),
        Index(value = ["feedId"])
    ]
)
data class RssItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feedId: Long,
    val guid: String,
    val title: String,
    val link: String,
    val publishedEpochMs: Long,
    val matched: Boolean,
    val downloaded: Boolean
)

@Entity(
    tableName = "watched_folders",
    indices = [Index(value = ["uriOrPath"], unique = true)]
)
data class WatchedFolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val uriOrPath: String,
    val isSafUri: Boolean,
    val autoStart: Boolean = true,
    val deleteSourceAfterAdd: Boolean = false,
    val lastScannedEpochMs: Long = 0L,
    val enabled: Boolean = true
)

@Entity(
    tableName = "watched_imported",
    primaryKeys = ["folderId", "fingerprint"]
)
data class WatchedImportedEntity(
    val folderId: Long,
    val fingerprint: String,
    val importedAtEpochMs: Long
)

@Entity(
    tableName = "exported_torrents",
    primaryKeys = ["infoHash", "treeUri"]
)
data class ExportedTorrentEntity(
    val infoHash: String,
    val exportedAtEpochMs: Long,
    val treeUri: String
)

@Entity(
    tableName = "exported_files",
    primaryKeys = ["infoHash", "treeUri", "relativePath"]
)
data class ExportedFileEntity(
    val infoHash: String,
    val treeUri: String,
    val relativePath: String,
    val exportedAtEpochMs: Long
)

@Entity(tableName = "saf_export_attempts")
data class SafExportAttemptEntity(
    @PrimaryKey val infoHash: String,
    val treeUri: String,
    val attempts: Int,
    val nextRetryEpochMs: Long,
    val lastError: String? = null
)

@Entity(
    tableName = "torrent_tags",
    primaryKeys = ["infoHash", "tag"]
)
data class TorrentTagEntity(
    val infoHash: String,
    val tag: String
)

@Entity(tableName = "transfer_logs")
data class TransferLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampEpochMs: Long,
    val level: String,
    val message: String,
    val infoHash: String? = null
)

@Entity(
    tableName = "search_indexers",
    indices = [Index(value = ["baseUrl"], unique = true)]
)
data class SearchIndexerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val baseUrl: String,
    val kind: String = "TORZNAB", // TORZNAB or OPENSEARCH
    val apiKeyEnc: String = "",
    val enabled: Boolean = true
)

@Entity(tableName = "remote_profiles")
data class RemoteProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val baseUrl: String,
    val username: String,
    val passwordEnc: String = "",
    val apiFlavor: String = "DRIFT", // DRIFT or QBT_V2
    val pinnedCertSha256: String = ""
)
