package dev.drift.torrent

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import dev.drift.torrent.data.db.DriftDatabase
import dev.drift.torrent.data.db.ExportedTorrentEntity
import dev.drift.torrent.data.db.RemoteProfileEntity
import dev.drift.torrent.data.db.SearchIndexerEntity
import dev.drift.torrent.data.db.WatchedImportedEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriftDatabaseMigrationTest {

    @Test
    fun migration1To2PreservesValidDataDropsOrphansAndValidatesSchema() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "drift-migration-test.db"
        context.deleteDatabase(dbName)

        // Create schema v1 manually matching entities at base commit 8c04a1f.
        val factory = FrameworkSQLiteOpenHelperFactory()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `rss_feeds` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `url` TEXT NOT NULL,
                            `includeRegex` TEXT NOT NULL,
                            `excludeRegex` TEXT NOT NULL,
                            `autoDownload` INTEGER NOT NULL,
                            `refreshMinutes` INTEGER NOT NULL,
                            `lastCheckedEpochMs` INTEGER NOT NULL,
                            `lastError` TEXT,
                            `enabled` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `rss_items` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `feedId` INTEGER NOT NULL,
                            `guid` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `link` TEXT NOT NULL,
                            `publishedEpochMs` INTEGER NOT NULL,
                            `matched` INTEGER NOT NULL,
                            `downloaded` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_rss_items_guid` ON `rss_items` (`guid`)")
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `watched_folders` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `label` TEXT NOT NULL,
                            `uriOrPath` TEXT NOT NULL,
                            `isSafUri` INTEGER NOT NULL,
                            `autoStart` INTEGER NOT NULL,
                            `deleteSourceAfterAdd` INTEGER NOT NULL,
                            `lastScannedEpochMs` INTEGER NOT NULL,
                            `enabled` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_watched_folders_uriOrPath` ON `watched_folders` (`uriOrPath`)")
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `torrent_tags` (
                            `infoHash` TEXT NOT NULL,
                            `tag` TEXT NOT NULL,
                            PRIMARY KEY(`infoHash`, `tag`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `transfer_logs` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `timestampEpochMs` INTEGER NOT NULL,
                            `level` TEXT NOT NULL,
                            `message` TEXT NOT NULL,
                            `infoHash` TEXT
                        )
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val v1Helper = factory.create(config)
        val v1Db = v1Helper.writableDatabase
        v1Db.execSQL(
            "INSERT INTO rss_feeds (id, title, url, includeRegex, excludeRegex, autoDownload, refreshMinutes, lastCheckedEpochMs, lastError, enabled) " +
                "VALUES (1, 'Linux ISO', 'https://example.org/rss', '', '', 1, 30, 0, NULL, 1)"
        )
        v1Db.execSQL(
            "INSERT INTO rss_items (id, feedId, guid, title, link, publishedEpochMs, matched, downloaded) " +
                "VALUES (10, 1, 'g1', 'Ubuntu ISO', 'magnet:?xt=urn:btih:111', 1000, 1, 0)"
        )
        v1Db.execSQL(
            "INSERT INTO rss_items (id, feedId, guid, title, link, publishedEpochMs, matched, downloaded) " +
                "VALUES (11, 999, 'g_orphan', 'Orphan Item', 'magnet:?xt=urn:btih:222', 1001, 0, 0)"
        )
        v1Db.execSQL(
            "INSERT INTO watched_folders (id, label, uriOrPath, isSafUri, autoStart, deleteSourceAfterAdd, lastScannedEpochMs, enabled) " +
                "VALUES (1, 'Watch', 'content://tree/watch', 1, 1, 0, 0, 1)"
        )
        v1Db.execSQL("INSERT INTO torrent_tags (infoHash, tag) VALUES ('abc', 'linux')")
        v1Db.execSQL("INSERT INTO transfer_logs (timestampEpochMs, level, message, infoHash) VALUES (1000, 'INFO', 'started', 'abc')")
        v1Db.close()
        v1Helper.close()

        val db = Room.databaseBuilder(context, DriftDatabase::class.java, dbName)
            .addMigrations(DriftDatabase.MIGRATION_1_2, DriftDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

        try {
            // Triggers open + MIGRATION_1_2 + MIGRATION_2_3 + Room table schema validation.
            assertEquals(1, db.rssFeedDao().getAll().size)
            assertTrue(db.rssItemDao().exists(1L, "g1"))
            assertFalse(db.rssItemDao().exists(999L, "g_orphan"))
            assertEquals(1, db.watchedFolderDao().getAll().size)
            assertEquals(1, db.torrentTagDao().getAll().size)
            assertEquals(1, db.transferLogDao().observeRecent().first().size)

            // Verify newly added v2 tables and WatchedImportedDao.deleteForFolder.
            db.watchedImportedDao().insert(WatchedImportedEntity(folderId = 1L, fingerprint = "a.torrent|100|1", importedAtEpochMs = 5000L))
            db.watchedImportedDao().insert(WatchedImportedEntity(folderId = 2L, fingerprint = "b.torrent|200|2", importedAtEpochMs = 5001L))
            assertTrue(db.watchedImportedDao().exists(1L, "a.torrent|100|1"))
            db.watchedImportedDao().deleteForFolder(1L)
            assertFalse(db.watchedImportedDao().exists(1L, "a.torrent|100|1"))
            assertTrue(db.watchedImportedDao().exists(2L, "b.torrent|200|2"))

            // Verify v3 composite primary key (infoHash, treeUri) allows exporting to multiple trees.
            db.exportedTorrentDao().insert(ExportedTorrentEntity("abc", 5000L, "content://tree/out1"))
            db.exportedTorrentDao().insert(ExportedTorrentEntity("abc", 5001L, "content://tree/out2"))
            assertTrue(db.exportedTorrentDao().exists("abc", "content://tree/out1"))
            assertTrue(db.exportedTorrentDao().exists("abc", "content://tree/out2"))
            db.exportedTorrentDao().deleteForHash("abc")
            assertFalse(db.exportedTorrentDao().exists("abc", "content://tree/out1"))
            assertFalse(db.exportedTorrentDao().exists("abc", "content://tree/out2"))

            db.searchIndexerDao().insert(SearchIndexerEntity(name = "NAS", baseUrl = "http://nas:9696/1/api"))
            assertEquals(1, db.searchIndexerDao().getAll().size)

            db.remoteProfileDao().insert(RemoteProfileEntity(name = "Box", baseUrl = "https://box:8080", username = "admin"))
            assertEquals(1, db.remoteProfileDao().getAll().size)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migration1To2DeduplicatesDuplicateFeedIdGuidRows() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "drift-migration-dedup-test.db"
        context.deleteDatabase(dbName)

        val factory = FrameworkSQLiteOpenHelperFactory()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `rss_feeds` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `url` TEXT NOT NULL,
                            `includeRegex` TEXT NOT NULL,
                            `excludeRegex` TEXT NOT NULL,
                            `autoDownload` INTEGER NOT NULL,
                            `refreshMinutes` INTEGER NOT NULL,
                            `lastCheckedEpochMs` INTEGER NOT NULL,
                            `lastError` TEXT,
                            `enabled` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `rss_items` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `feedId` INTEGER NOT NULL,
                            `guid` TEXT NOT NULL,
                            `title` TEXT NOT NULL,
                            `link` TEXT NOT NULL,
                            `publishedEpochMs` INTEGER NOT NULL,
                            `matched` INTEGER NOT NULL,
                            `downloaded` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `watched_folders` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `label` TEXT NOT NULL,
                            `uriOrPath` TEXT NOT NULL,
                            `isSafUri` INTEGER NOT NULL,
                            `autoStart` INTEGER NOT NULL,
                            `deleteSourceAfterAdd` INTEGER NOT NULL,
                            `lastScannedEpochMs` INTEGER NOT NULL,
                            `enabled` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_watched_folders_uriOrPath` ON `watched_folders` (`uriOrPath`)")
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `torrent_tags` (
                            `infoHash` TEXT NOT NULL,
                            `tag` TEXT NOT NULL,
                            PRIMARY KEY(`infoHash`, `tag`)
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `transfer_logs` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `timestampEpochMs` INTEGER NOT NULL,
                            `level` TEXT NOT NULL,
                            `message` TEXT NOT NULL,
                            `infoHash` TEXT
                        )
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val v1Helper = factory.create(config)
        val v1Db = v1Helper.writableDatabase
        v1Db.execSQL(
            "INSERT INTO rss_feeds (id, title, url, includeRegex, excludeRegex, autoDownload, refreshMinutes, lastCheckedEpochMs, lastError, enabled) " +
                "VALUES (1, 'Feed', 'https://example.org/rss', '', '', 1, 30, 0, NULL, 1)"
        )
        v1Db.execSQL(
            "INSERT INTO rss_items (id, feedId, guid, title, link, publishedEpochMs, matched, downloaded) " +
                "VALUES (10, 1, 'dup-guid', 'First Copy', 'magnet:?xt=urn:btih:111', 1000, 1, 0)"
        )
        v1Db.execSQL(
            "INSERT INTO rss_items (id, feedId, guid, title, link, publishedEpochMs, matched, downloaded) " +
                "VALUES (11, 1, 'dup-guid', 'Duplicate Copy', 'magnet:?xt=urn:btih:111', 1001, 1, 0)"
        )
        v1Db.close()
        v1Helper.close()

        val db = Room.databaseBuilder(context, DriftDatabase::class.java, dbName)
            .addMigrations(DriftDatabase.MIGRATION_1_2, DriftDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        try {
            val items = db.rssItemDao().observeRecent().first()
            assertEquals(1, items.size)
            assertEquals("First Copy", items[0].title)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
