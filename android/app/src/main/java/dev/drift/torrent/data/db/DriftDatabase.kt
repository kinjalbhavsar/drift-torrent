package dev.drift.torrent.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface RssFeedDao {
    @Query("SELECT * FROM rss_feeds ORDER BY title ASC")
    fun observeAll(): Flow<List<RssFeedEntity>>

    @Query("SELECT * FROM rss_feeds")
    suspend fun getAll(): List<RssFeedEntity>

    @Query("SELECT * FROM rss_feeds WHERE enabled = 1")
    suspend fun getEnabled(): List<RssFeedEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(feed: RssFeedEntity): Long

    @Update
    suspend fun update(feed: RssFeedEntity)

    @Query("UPDATE rss_feeds SET lastCheckedEpochMs = :checkedAt, lastError = :error WHERE id = :id")
    suspend fun updateSyncStatus(id: Long, checkedAt: Long, error: String?)

    @Delete
    suspend fun delete(feed: RssFeedEntity)
}

@Dao
interface RssItemDao {
    @Query("SELECT * FROM rss_items ORDER BY publishedEpochMs DESC, id DESC LIMIT 100")
    fun observeRecent(): Flow<List<RssItemEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM rss_items WHERE feedId = :feedId AND guid = :guid)")
    suspend fun exists(feedId: Long, guid: String): Boolean

    @Query("SELECT * FROM rss_items WHERE feedId = :feedId AND guid = :guid LIMIT 1")
    suspend fun findByFeedAndGuid(feedId: Long, guid: String): RssItemEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(item: RssItemEntity): Long

    @Query("UPDATE rss_items SET downloaded = 1 WHERE id = :id")
    suspend fun markDownloaded(id: Long)

    @Query("UPDATE rss_items SET title = :title, link = :link, matched = :matched WHERE id = :id")
    suspend fun updateItemMatch(id: Long, title: String, link: String, matched: Boolean)

    @Query("DELETE FROM rss_items WHERE feedId = :feedId")
    suspend fun deleteForFeed(feedId: Long)
}

@Dao
interface WatchedFolderDao {
    @Query("SELECT * FROM watched_folders ORDER BY label ASC")
    fun observeAll(): Flow<List<WatchedFolderEntity>>

    @Query("SELECT * FROM watched_folders")
    suspend fun getAll(): List<WatchedFolderEntity>

    @Query("SELECT * FROM watched_folders WHERE enabled = 1")
    suspend fun getEnabled(): List<WatchedFolderEntity>

    @Query("SELECT * FROM watched_folders WHERE uriOrPath = :uriOrPath LIMIT 1")
    suspend fun findByUri(uriOrPath: String): WatchedFolderEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(folder: WatchedFolderEntity): Long

    @Update
    suspend fun update(folder: WatchedFolderEntity)

    @Query("UPDATE watched_folders SET lastScannedEpochMs = :scannedAt WHERE id = :id")
    suspend fun updateLastScanned(id: Long, scannedAt: Long)

    @Transaction
    suspend fun upsertPreservingId(folder: WatchedFolderEntity): Long {
        val existing = findByUri(folder.uriOrPath)
        return if (existing != null) {
            update(folder.copy(id = existing.id))
            existing.id
        } else {
            insert(folder)
        }
    }

    @Delete
    suspend fun delete(folder: WatchedFolderEntity)
}

@Dao
interface WatchedImportedDao {
    @Query("SELECT EXISTS(SELECT 1 FROM watched_imported WHERE folderId = :folderId AND fingerprint = :fp)")
    suspend fun exists(folderId: Long, fp: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: WatchedImportedEntity)

    @Query("DELETE FROM watched_imported WHERE folderId = :folderId")
    suspend fun deleteForFolder(folderId: Long)
}

@Dao
interface ExportedTorrentDao {
    @Query("SELECT EXISTS(SELECT 1 FROM exported_torrents WHERE infoHash = :infoHash AND treeUri = :treeUri)")
    suspend fun exists(infoHash: String, treeUri: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ExportedTorrentEntity)

    @Query("DELETE FROM exported_torrents WHERE infoHash = :infoHash")
    suspend fun deleteForHash(infoHash: String)
}

@Dao
interface ExportedFileDao {
    @Query("SELECT EXISTS(SELECT 1 FROM exported_files WHERE infoHash = :infoHash AND treeUri = :treeUri AND relativePath = :relativePath)")
    suspend fun exists(infoHash: String, treeUri: String, relativePath: String): Boolean

    @Query("SELECT COUNT(*) FROM exported_files WHERE infoHash = :infoHash AND treeUri = :treeUri")
    suspend fun countForTorrent(infoHash: String, treeUri: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ExportedFileEntity)

    @Query("DELETE FROM exported_files WHERE infoHash = :infoHash")
    suspend fun deleteForHash(infoHash: String)
}

@Dao
interface SafExportAttemptDao {
    @Query("SELECT * FROM saf_export_attempts")
    fun observeAll(): Flow<List<SafExportAttemptEntity>>

    @Query("SELECT * FROM saf_export_attempts WHERE infoHash = :infoHash LIMIT 1")
    suspend fun get(infoHash: String): SafExportAttemptEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SafExportAttemptEntity)

    @Query("DELETE FROM saf_export_attempts WHERE infoHash = :infoHash")
    suspend fun deleteForHash(infoHash: String)
}

@Dao
interface TorrentTagDao {
    @Query("SELECT * FROM torrent_tags")
    fun observeAll(): Flow<List<TorrentTagEntity>>

    @Query("SELECT * FROM torrent_tags")
    suspend fun getAll(): List<TorrentTagEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: TorrentTagEntity)

    @Delete
    suspend fun delete(entity: TorrentTagEntity)

    @Query("DELETE FROM torrent_tags WHERE infoHash = :infoHash")
    suspend fun deleteForHash(infoHash: String)
}

@Dao
interface TransferLogDao {
    @Query("SELECT * FROM transfer_logs ORDER BY timestampEpochMs DESC, id DESC LIMIT 200")
    fun observeRecent(): Flow<List<TransferLogEntity>>

    @Insert
    suspend fun insert(log: TransferLogEntity)

    @Query("DELETE FROM transfer_logs WHERE id NOT IN (SELECT id FROM transfer_logs ORDER BY id DESC LIMIT 200)")
    suspend fun trim()

    @Query("DELETE FROM transfer_logs")
    suspend fun clear()
}

@Dao
interface SearchIndexerDao {
    @Query("SELECT * FROM search_indexers ORDER BY name ASC")
    fun observeAll(): Flow<List<SearchIndexerEntity>>

    @Query("SELECT * FROM search_indexers WHERE enabled = 1 ORDER BY name ASC")
    suspend fun getEnabled(): List<SearchIndexerEntity>

    @Query("SELECT * FROM search_indexers")
    suspend fun getAll(): List<SearchIndexerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(indexer: SearchIndexerEntity): Long

    @Update
    suspend fun update(indexer: SearchIndexerEntity)

    @Query("UPDATE search_indexers SET apiKeyEnc = :newEnc WHERE id = :id AND apiKeyEnc = :oldEnc")
    suspend fun updateApiKeyEncIfMatches(id: Long, oldEnc: String, newEnc: String): Int

    @Delete
    suspend fun delete(indexer: SearchIndexerEntity)
}

@Dao
interface RemoteProfileDao {
    @Query("SELECT * FROM remote_profiles ORDER BY name ASC")
    fun observeAll(): Flow<List<RemoteProfileEntity>>

    @Query("SELECT * FROM remote_profiles")
    suspend fun getAll(): List<RemoteProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: RemoteProfileEntity): Long

    @Query("UPDATE remote_profiles SET passwordEnc = :newEnc WHERE id = :id AND passwordEnc = :oldEnc")
    suspend fun updatePasswordEncIfMatches(id: Long, oldEnc: String, newEnc: String): Int

    @Delete
    suspend fun delete(profile: RemoteProfileEntity)
}

@Database(
    entities = [
        RssFeedEntity::class,
        RssItemEntity::class,
        WatchedFolderEntity::class,
        WatchedImportedEntity::class,
        ExportedTorrentEntity::class,
        ExportedFileEntity::class,
        SafExportAttemptEntity::class,
        TorrentTagEntity::class,
        TransferLogEntity::class,
        SearchIndexerEntity::class,
        RemoteProfileEntity::class
    ],
    version = 4,
    exportSchema = true
)
abstract class DriftDatabase : RoomDatabase() {
    abstract fun rssFeedDao(): RssFeedDao
    abstract fun rssItemDao(): RssItemDao
    abstract fun watchedFolderDao(): WatchedFolderDao
    abstract fun watchedImportedDao(): WatchedImportedDao
    abstract fun exportedTorrentDao(): ExportedTorrentDao
    abstract fun exportedFileDao(): ExportedFileDao
    abstract fun safExportAttemptDao(): SafExportAttemptDao
    abstract fun torrentTagDao(): TorrentTagDao
    abstract fun transferLogDao(): TransferLogDao
    abstract fun searchIndexerDao(): SearchIndexerDao
    abstract fun remoteProfileDao(): RemoteProfileDao

    companion object {
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `exported_files` (
                        `infoHash` TEXT NOT NULL,
                        `treeUri` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `exportedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`infoHash`, `treeUri`, `relativePath`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `saf_export_attempts` (
                        `infoHash` TEXT NOT NULL,
                        `treeUri` TEXT NOT NULL,
                        `attempts` INTEGER NOT NULL,
                        `nextRetryEpochMs` INTEGER NOT NULL,
                        `lastError` TEXT,
                        PRIMARY KEY(`infoHash`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `exported_torrents_new` (
                        `infoHash` TEXT NOT NULL,
                        `exportedAtEpochMs` INTEGER NOT NULL,
                        `treeUri` TEXT NOT NULL,
                        PRIMARY KEY(`infoHash`, `treeUri`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO `exported_torrents_new` (`infoHash`, `exportedAtEpochMs`, `treeUri`)
                    SELECT `infoHash`, `exportedAtEpochMs`, `treeUri` FROM `exported_torrents`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `exported_torrents`")
                db.execSQL("ALTER TABLE `exported_torrents_new` RENAME TO `exported_torrents`")
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rss_items_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `feedId` INTEGER NOT NULL,
                        `guid` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `link` TEXT NOT NULL,
                        `publishedEpochMs` INTEGER NOT NULL,
                        `matched` INTEGER NOT NULL,
                        `downloaded` INTEGER NOT NULL,
                        FOREIGN KEY(`feedId`) REFERENCES `rss_feeds`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO `rss_items_new` (`id`, `feedId`, `guid`, `title`, `link`, `publishedEpochMs`, `matched`, `downloaded`)
                    SELECT `id`, `feedId`, `guid`, `title`, `link`, `publishedEpochMs`, `matched`, `downloaded`
                    FROM `rss_items`
                    WHERE `feedId` IN (SELECT `id` FROM `rss_feeds`)
                      AND `id` IN (SELECT MIN(`id`) FROM `rss_items` GROUP BY `feedId`, `guid`)
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `rss_items`")
                db.execSQL("ALTER TABLE `rss_items_new` RENAME TO `rss_items`")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_rss_items_feedId_guid` ON `rss_items` (`feedId`, `guid`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_rss_items_feedId` ON `rss_items` (`feedId`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `watched_imported` (
                        `folderId` INTEGER NOT NULL,
                        `fingerprint` TEXT NOT NULL,
                        `importedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`folderId`, `fingerprint`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `exported_torrents` (
                        `infoHash` TEXT NOT NULL,
                        `exportedAtEpochMs` INTEGER NOT NULL,
                        `treeUri` TEXT NOT NULL,
                        PRIMARY KEY(`infoHash`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `search_indexers` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `apiKeyEnc` TEXT NOT NULL,
                        `enabled` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_search_indexers_baseUrl` ON `search_indexers` (`baseUrl`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `remote_profiles` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `username` TEXT NOT NULL,
                        `passwordEnc` TEXT NOT NULL,
                        `apiFlavor` TEXT NOT NULL,
                        `pinnedCertSha256` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var INSTANCE: DriftDatabase? = null

        fun getInstance(context: Context): DriftDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DriftDatabase::class.java,
                    "drift.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
