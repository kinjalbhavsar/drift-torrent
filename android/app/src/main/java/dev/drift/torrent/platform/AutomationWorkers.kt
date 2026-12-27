package dev.drift.torrent.platform

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.drift.torrent.DriftApplication
import dev.drift.torrent.data.db.RssItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

class RssSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? DriftApplication ?: return@withContext Result.failure()
        val db = app.database
        val feeds = db.rssFeedDao().getEnabled()
        for (feed in feeds) {
            runCatching {
                val conn = (URL(feed.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    requestMethod = "GET"
                }
                val xml = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val items = RssParser.parse(xml)
                val now = System.currentTimeMillis()
                for (item in items) {
                    if (db.rssItemDao().exists(item.guid)) continue
                    val matched = RssParser.matchesFilter(item.title, feed.includeRegex, feed.excludeRegex)
                    var downloaded = false
                    if (matched && feed.autoDownload) {
                        downloaded = enqueueLink(app, item.link)
                    }
                    db.rssItemDao().insert(
                        RssItemEntity(
                            feedId = feed.id,
                            guid = item.guid,
                            title = item.title,
                            link = item.link,
                            publishedEpochMs = now,
                            matched = matched,
                            downloaded = downloaded
                        )
                    )
                }
                db.rssFeedDao().update(feed.copy(lastCheckedEpochMs = now, lastError = null))
            }.onFailure { err ->
                db.rssFeedDao().update(
                    feed.copy(lastCheckedEpochMs = System.currentTimeMillis(), lastError = err.message)
                )
            }
        }
        Result.success()
    }

    private suspend fun enqueueLink(app: DriftApplication, link: String): Boolean {
        return runCatching {
            if (link.startsWith("magnet:")) {
                app.engineRepo.engine.addMagnet(link, null, sequential = false, startImmediately = true)
                app.engineRepo.requestImmediateRefresh()
                true
            } else if (link.startsWith("http://") || link.startsWith("https://")) {
                val conn = (URL(link).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 15_000
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                app.engineRepo.engine.addTorrentBytes(bytes, null, null, sequential = false, startImmediately = true)
                app.engineRepo.requestImmediateRefresh()
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    companion object {
        private const val WORK_NAME = "drift_rss_sync"

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<RssSyncWorker>(30, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun runNow(context: Context) {
            WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<RssSyncWorker>().build())
        }
    }
}

class WatchFolderWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? DriftApplication ?: return@withContext Result.failure()
        val db = app.database
        val folders = db.watchedFolderDao().getEnabled()
        val now = System.currentTimeMillis()
        for (folder in folders) {
            runCatching {
                if (folder.isSafUri) {
                    val tree = DocumentFile.fromTreeUri(applicationContext, Uri.parse(folder.uriOrPath))
                    tree?.listFiles()?.forEach { doc ->
                        val name = doc.name ?: return@forEach
                        if (name.endsWith(".torrent", ignoreCase = true) && doc.isFile) {
                            val bytes = applicationContext.contentResolver.openInputStream(doc.uri)
                                ?.use { it.readBytes() } ?: return@forEach
                            app.engineRepo.engine.addTorrentBytes(
                                bytes,
                                null,
                                null,
                                sequential = false,
                                startImmediately = folder.autoStart
                            )
                            app.engineRepo.requestImmediateRefresh()
                            if (folder.deleteSourceAfterAdd) {
                                doc.delete()
                            }
                        }
                    }
                } else {
                    File(folder.uriOrPath).listFiles { f ->
                        f.isFile && f.name.endsWith(".torrent", ignoreCase = true)
                    }?.forEach { file ->
                        val bytes = file.readBytes()
                        app.engineRepo.engine.addTorrentBytes(
                            bytes,
                            null,
                            null,
                            sequential = false,
                            startImmediately = folder.autoStart
                        )
                        app.engineRepo.requestImmediateRefresh()
                        if (folder.deleteSourceAfterAdd) {
                            file.delete()
                        }
                    }
                }
                db.watchedFolderDao().update(folder.copy(lastScannedEpochMs = now))
            }
        }
        Result.success()
    }

    companion object {
        private const val WORK_NAME = "drift_watch_folder"

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<WatchFolderWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun runNow(context: Context) {
            WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<WatchFolderWorker>().build())
        }
    }
}
