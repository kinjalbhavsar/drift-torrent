package dev.drift.torrent.platform

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.drift.torrent.BuildConfig
import dev.drift.torrent.DriftApplication
import dev.drift.torrent.R
import dev.drift.torrent.data.db.RssItemEntity
import dev.drift.torrent.data.db.WatchedImportedEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

private const val MAX_TORRENT_BYTES = 16L * 1024L * 1024L
private const val MAX_FEED_BYTES = 4L * 1024L * 1024L

/**
 * Fetches enabled RSS/Atom feeds via Rust `fetchUrlGated` (enforces VPN kill switch, proxy,
 * IP blocklist, HTTPS-only, SSRF guard, and body cap), honors `refreshMinutes`, re-evaluates
 * include/exclude regex filters on every sync while preserving `downloaded`, and updates
 * `downloaded` status accurately.
 */
class RssSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val app = applicationContext as DriftApplication
            val feedDao = app.database.rssFeedDao()
            val itemDao = app.database.rssItemDao()
            val feeds = feedDao.getEnabled()
            if (feeds.isEmpty()) {
                return@withLock Result.success()
            }
            val force = inputData.getBoolean(KEY_FORCE, false)
            val now = System.currentTimeMillis()
            val dueFeeds = feeds.filter { feed ->
                val minIntervalMs = feed.refreshMinutes.coerceAtLeast(15) * 60_000L
                force || feed.lastCheckedEpochMs <= 0 || now - feed.lastCheckedEpochMs >= minIntervalMs
            }
            if (dueFeeds.isEmpty()) {
                return@withLock Result.success()
            }
            val settings = app.settingsRepo.current()
            if (settings.vpnOnlyMode && !app.engineRepo.isStarted() &&
                !NetworkGuard.isVpnActiveSnapshot(applicationContext)
            ) {
                return@withLock if (force) Result.retry() else Result.success()
            }
            app.engineRepo.ensureStarted()
            val engine = app.engineRepo.awaitReady() ?: return@withLock Result.retry()
            if (NetworkGuard.evaluateVpnBlocked(settings.vpnOnlyMode, app.networkGuard.state.value)) {
                return@withLock if (force) Result.retry() else Result.success()
            }

            for (feed in dueFeeds) {
                var filterErr: String? = null
                val res = runCatching {
                    val raw = engine.fetchUrlGated(
                        url = feed.url,
                        maxBytes = MAX_FEED_BYTES,
                        blockPrivateIps = true
                    )
                    val xml = String(raw, Charsets.UTF_8)
                    val items = RssParser.parse(xml)
                    val filter = RssParser.CompiledFilter(feed.includeRegex, feed.excludeRegex)
                    filterErr = filter.validationError
                    val matchFlags = filter.matchBatch(items.map { it.title })
                    items.forEachIndexed { idx, entry ->
                        val existing = itemDao.findByFeedAndGuid(feed.id, entry.guid)
                        val matched = matchFlags.getOrElse(idx) { false }
                        val rowId = if (existing != null) {
                            if (existing.matched != matched || existing.title != entry.title || existing.link != entry.link) {
                                itemDao.updateItemMatch(existing.id, entry.title, entry.link, matched)
                            }
                            existing.id
                        } else {
                            itemDao.insert(
                                RssItemEntity(
                                    feedId = feed.id,
                                    guid = entry.guid,
                                    title = entry.title,
                                    link = entry.link,
                                    publishedEpochMs = now,
                                    matched = matched,
                                    downloaded = false
                                )
                            )
                        }
                        val alreadyDownloaded = existing?.downloaded ?: false
                        if (matched && feed.autoDownload && !alreadyDownloaded) {
                            val added = runCatching {
                                if (entry.link.startsWith("magnet:", ignoreCase = true)) {
                                    engine.addMagnet(entry.link, null, false, true)
                                    true
                                } else if (entry.link.startsWith("http://", true) || entry.link.startsWith("https://", true)) {
                                    val bytes = engine.fetchUrlGated(
                                        url = entry.link,
                                        maxBytes = MAX_TORRENT_BYTES,
                                        blockPrivateIps = true
                                    )
                                    engine.addTorrentBytes(bytes, null, null, false, true)
                                    true
                                } else false
                            }.getOrElse { err ->
                                err.message?.contains("already", ignoreCase = true) == true
                            }
                            if (added && rowId > 0) {
                                itemDao.markDownloaded(rowId)
                            }
                        }
                    }
                }
                feedDao.updateSyncStatus(feed.id, now, res.exceptionOrNull()?.message ?: filterErr)
            }
            app.engineRepo.refreshNowOnce(allowUidtStart = false)
            Result.success()
        }
    }

    companion object {
        private const val UNIQUE_NAME = "drift_rss_sync"
        private const val UNIQUE_RUN_NOW_NAME = "drift_rss_sync_now"
        private const val KEY_FORCE = "force"
        private val syncMutex = Mutex()

        private fun networkConstraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<RssSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }

        fun runNow(context: Context, force: Boolean = true) {
            val req = OneTimeWorkRequestBuilder<RssSyncWorker>()
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_FORCE to force))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_RUN_NOW_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}

/**
 * Watches user-selected SAF directories (Play + FOSS) and direct POSIX folders (FOSS)
 * with Room-persisted deduplication (`WatchedImportedEntity`) so `deleteSourceAfterAdd = false`
 * never causes an infinite re-add loop.
 */
class WatchFolderWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private fun isNonTransientTorrentError(err: Throwable): Boolean {
        val msg = err.message.orEmpty().lowercase()
        return msg.contains("invalid") ||
            msg.contains("bencode") ||
            msg.contains("parse") ||
            msg.contains("corrupt") ||
            msg.contains("metadata") ||
            msg.contains("missing") ||
            msg.contains("exceeds maximum")
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            val app = applicationContext as DriftApplication
            val folderDao = app.database.watchedFolderDao()
            val importedDao = app.database.watchedImportedDao()
            val folders = folderDao.getEnabled()
            if (folders.isEmpty()) {
                return@withLock Result.success()
            }
            val now = System.currentTimeMillis()
            var importedAny = false

            for (folder in folders) {
                if (folder.isSafUri) {
                    runCatching {
                        val tree = DocumentFile.fromTreeUri(applicationContext, Uri.parse(folder.uriOrPath))
                        tree?.listFiles()?.filter {
                            it.isFile && (it.name?.endsWith(".torrent", true) == true)
                        }?.forEach { doc ->
                            val fp = "${doc.name}|${doc.length()}|${doc.lastModified()}"
                            if (importedDao.exists(folder.id, fp)) return@forEach
                            val bytes = runCatching {
                                applicationContext.contentResolver.openInputStream(doc.uri)
                                    ?.use { StorageHelper.readBounded(it, MAX_TORRENT_BYTES) }
                            }.getOrElse { err ->
                                if (err is IllegalArgumentException) {
                                    importedDao.insert(WatchedImportedEntity(folder.id, fp, now))
                                }
                                null
                            }
                            if (bytes != null && bytes.isNotEmpty()) {
                                app.engineRepo.ensureStarted()
                                val engine = app.engineRepo.awaitReady() ?: return@forEach
                                runCatching {
                                    engine.addTorrentBytes(bytes, null, null, false, folder.autoStart)
                                    importedDao.insert(WatchedImportedEntity(folder.id, fp, now))
                                    importedAny = true
                                    if (folder.deleteSourceAfterAdd) {
                                        doc.delete()
                                    }
                                }.onFailure { err ->
                                    if (isNonTransientTorrentError(err)) {
                                        importedDao.insert(WatchedImportedEntity(folder.id, fp, now))
                                    }
                                }
                            }
                        }
                    }
                } else if (BuildConfig.IS_FOSS) {
                    runCatching {
                        val dir = File(folder.uriOrPath)
                        dir.listFiles()?.filter {
                            it.isFile && it.name.endsWith(".torrent", true)
                        }?.forEach { f ->
                            val fp = "${f.name}|${f.length()}|${f.lastModified()}"
                            if (importedDao.exists(folder.id, fp)) return@forEach
                            val bytes = runCatching {
                                f.inputStream().use { StorageHelper.readBounded(it, MAX_TORRENT_BYTES) }
                            }.getOrElse { err ->
                                if (err is IllegalArgumentException) {
                                    importedDao.insert(WatchedImportedEntity(folder.id, fp, now))
                                }
                                ByteArray(0)
                            }
                            if (bytes.isNotEmpty()) {
                                app.engineRepo.ensureStarted()
                                val engine = app.engineRepo.awaitReady() ?: return@forEach
                                runCatching {
                                    engine.addTorrentBytes(bytes, null, null, false, folder.autoStart)
                                    importedDao.insert(WatchedImportedEntity(folder.id, fp, now))
                                    importedAny = true
                                    if (folder.deleteSourceAfterAdd) {
                                        f.delete()
                                    }
                                }.onFailure { err ->
                                    if (isNonTransientTorrentError(err)) {
                                        importedDao.insert(WatchedImportedEntity(folder.id, fp, now))
                                    }
                                }
                            }
                        }
                    }
                }
                folderDao.updateLastScanned(folder.id, now)
            }
            if (importedAny) {
                app.engineRepo.refreshNowOnce(allowUidtStart = false)
            }
            Result.success()
        }
    }

    companion object {
        private const val UNIQUE_NAME = "drift_watch_folder"
        private const val UNIQUE_RUN_NOW_NAME = "drift_watch_folder_now"
        private val scanMutex = Mutex()

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<WatchFolderWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun runNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<WatchFolderWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_RUN_NOW_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}

/**
 * Safely restores engine state after device reboot when `startOnBoot` is enabled.
 * Delegates background service/UIDT activation and failure alerting to `refreshNowOnce()`
 * so duplicate notifications are never posted.
 */
class BootResumeWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as DriftApplication
        val settings = app.settingsRepo.current()
        if (!settings.startOnBoot) {
            return@withContext Result.success()
        }
        app.engineRepo.ensureStarted()
        app.engineRepo.awaitReady() ?: return@withContext Result.retry()
        app.engineRepo.refreshNowOnce(allowUidtStart = false)
        Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "drift_boot_resume"
    }
}
