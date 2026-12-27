package dev.drift.torrent.data.db

import androidx.room.Entity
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
    indices = [Index(value = ["guid"], unique = true)]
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
