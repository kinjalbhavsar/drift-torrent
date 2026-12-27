package dev.drift.torrent.platform

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

private const val MAX_TORRENT_BYTES = 16L * 1024L * 1024L
private const val MAX_FEED_BYTES = 4L * 1024L * 1024L

/**
 * Fetches enabled RSS/Atom feeds via Rust `fetchUrlGated` (enforces VPN kill switch, proxy,
 * IP blocklist, HTTPS-only, SSRF guard, and body cap), honors `refreshMinutes`, and updates
 * `downloaded` status accurately.
 */
class RssSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as DriftApplication
        val feedDao = app.database.rssFeedDao()
        val itemDao = app.database.rssItemDao()
        val feeds = feedDao.getEnabled()
        if (feeds.isEmpty()) {
            return@withContext Result.success()
        }
        val settings = app.settingsRepo.current()
        val net = app.networkGuard.refreshAndGet()
        if (NetworkGuard.evaluateVpnBlocked(settings.vpnOnlyMode, net)) {
            return@withContext Result.retry()
        }
        val force = inputData.getBoolean(KEY_FORCE, false)
        val now = System.currentTimeMillis()
        val dueFeeds = feeds.filter { feed ->
            val minIntervalMs = feed.refreshMinutes.coerceAtLeast(15) * 60_000L
            force || feed.lastCheckedEpochMs <= 0 || now - feed.lastCheckedEpochMs >= minIntervalMs
        }
        if (dueFeeds.isEmpty()) {
            return@withContext Result.success()
        }
        app.engineRepo.ensureStarted()
        val engine = app.engineRepo.awaitReady() ?: return@withContext Result.retry()

        for (feed in dueFeeds) {
            val res = runCatching {
                val raw = engine.fetchUrlGated(
                    url = feed.url,
                    maxBytes = MAX_FEED_BYTES,
                    blockPrivateIps = true
                )
                val xml = String(raw, Charsets.UTF_8)
                val items = RssParser.parse(xml)
                val filter = RssParser.CompiledFilter(feed.includeRegex, feed.excludeRegex)
                for (entry in items) {
                    val existing = itemDao.findByFeedAndGuid(feed.id, entry.guid)
                    val matched = existing?.matched ?: filter.matches(entry.title)
                    val rowId = existing?.id ?: itemDao.insert(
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
            feedDao.updateSyncStatus(feed.id, now, res.exceptionOrNull()?.message)
        }
        app.engineRepo.refreshNowOnce()
        Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "drift_rss_sync"
        private const val KEY_FORCE = "force"

        private fun networkConstraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<RssSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(networkConstraints())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun runNow(context: Context, force: Boolean = true) {
            val req = OneTimeWorkRequestBuilder<RssSyncWorker>()
                .setConstraints(networkConstraints())
                .setInputData(workDataOf(KEY_FORCE to force))
                .build()
            WorkManager.getInstance(context).enqueue(req)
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
        val app = applicationContext as DriftApplication
        val folderDao = app.database.watchedFolderDao()
        val importedDao = app.database.watchedImportedDao()
        val folders = folderDao.getEnabled()
        if (folders.isEmpty()) {
            return@withContext Result.success()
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
                                    // Record corrupt fingerprint so it isn't retried forever, keeping source file intact.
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
            app.engineRepo.refreshNowOnce()
        }
        Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "drift_watch_folder"

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<WatchFolderWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun runNow(context: Context) {
            val req = androidx.work.OneTimeWorkRequestBuilder<WatchFolderWorker>().build()
            WorkManager.getInstance(context).enqueue(req)
        }
    }
}

/**
 * Safely restores engine state after device reboot when `startOnBoot` is enabled.
 * Never starts a foreground service directly from `BOOT_COMPLETED` when restricted on Android 12+;
 * instead posts an alert notification letting the user tap to resume.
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
        app.engineRepo.refreshNowOnce()
        val snap = app.engineRepo.snapshot.value
        val active = snap.torrents.filter { it.state.isActive }
        val vpnBlocked = snap.torrents.any { it.state == dev.drift.torrent.engine.TorrentStatus.BLOCKED_BY_VPN }
        if (active.isNotEmpty() || vpnBlocked) {
            val remaining = active.sumOf { (it.totalBytes - it.completedBytes).coerceAtLeast(0L) }
            val started = TransferCoordinator.ensureBackgroundActive(
                context = applicationContext,
                estimatedRemainingBytes = remaining,
                wifiOnly = settings.wifiOnly,
                webUiRunning = app.engineRepo.webUiStatus.value.running
            )
            if (!started) {
                NotificationChannels.postAlert(
                    applicationContext,
                    applicationContext.getString(R.string.app_name),
                    "${active.size.coerceAtLeast(1)} transfer(s) ready to resume — tap to open Drift"
                )
            }
        }
        Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "drift_boot_resume"
    }
}
