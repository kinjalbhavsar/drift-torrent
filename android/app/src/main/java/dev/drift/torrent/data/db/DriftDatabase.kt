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
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface RssFeedDao {
    @Query("SELECT * FROM rss_feeds ORDER BY title ASC")
    fun observeAll(): Flow<List<RssFeedEntity>>

    @Query("SELECT * FROM rss_feeds WHERE enabled = 1")
    suspend fun getEnabled(): List<RssFeedEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(feed: RssFeedEntity): Long

    @Update
    suspend fun update(feed: RssFeedEntity)

    @Delete
    suspend fun delete(feed: RssFeedEntity)
}

@Dao
interface RssItemDao {
    @Query("SELECT * FROM rss_items ORDER BY publishedEpochMs DESC, id DESC LIMIT 100")
    fun observeRecent(): Flow<List<RssItemEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM rss_items WHERE guid = :guid)")
    suspend fun exists(guid: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(item: RssItemEntity): Long

    @Query("UPDATE rss_items SET downloaded = 1 WHERE id = :id")
    suspend fun markDownloaded(id: Long)

    @Query("DELETE FROM rss_items WHERE feedId = :feedId")
    suspend fun deleteForFeed(feedId: Long)
}

@Dao
interface WatchedFolderDao {
    @Query("SELECT * FROM watched_folders ORDER BY label ASC")
    fun observeAll(): Flow<List<WatchedFolderEntity>>

    @Query("SELECT * FROM watched_folders WHERE enabled = 1")
    suspend fun getEnabled(): List<WatchedFolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(folder: WatchedFolderEntity): Long

    @Update
    suspend fun update(folder: WatchedFolderEntity)

    @Delete
    suspend fun delete(folder: WatchedFolderEntity)
}

@Dao
interface TorrentTagDao {
    @Query("SELECT * FROM torrent_tags")
    fun observeAll(): Flow<List<TorrentTagEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: TorrentTagEntity)

    @Delete
    suspend fun delete(entity: TorrentTagEntity)
}

@Dao
interface TransferLogDao {
    @Query("SELECT * FROM transfer_logs ORDER BY timestampEpochMs DESC LIMIT 200")
    fun observeRecent(): Flow<List<TransferLogEntity>>

    @Insert
    suspend fun insert(log: TransferLogEntity)

    @Query("DELETE FROM transfer_logs WHERE id NOT IN (SELECT id FROM transfer_logs ORDER BY id DESC LIMIT 200)")
    suspend fun trim()
}

@Database(
    entities = [
        RssFeedEntity::class,
        RssItemEntity::class,
        WatchedFolderEntity::class,
        TorrentTagEntity::class,
        TransferLogEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class DriftDatabase : RoomDatabase() {
    abstract fun rssFeedDao(): RssFeedDao
    abstract fun rssItemDao(): RssItemDao
    abstract fun watchedFolderDao(): WatchedFolderDao
    abstract fun torrentTagDao(): TorrentTagDao
    abstract fun transferLogDao(): TransferLogDao

    companion object {
        @Volatile
        private var INSTANCE: DriftDatabase? = null

        fun getInstance(context: Context): DriftDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DriftDatabase::class.java,
                    "drift.db"
                ).fallbackToDestructiveMigration(dropAllTables = true).build().also { INSTANCE = it }
            }
    }
}
