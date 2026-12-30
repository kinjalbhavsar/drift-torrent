package dev.drift.torrent.platform

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PersistableBundle
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import dev.drift.torrent.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Dual-flavor storage helper with StatFs free-space queries, canonicalPath containment,
 * DISPLAY_NAME resolution, sensitive clipboard flags, recursive SAF export, and risky-file checks.
 */
object StorageHelper {
    private const val SAF_JOURNAL_PREFS = "drift_saf_part_journal"
    private const val KEY_PENDING_URIS = "pending_uris"
    private val safJournalLock = Any()
    private val activeSafTempUris = ConcurrentHashMap.newKeySet<String>()

    private fun recordSafTempUri(context: Context, uriStr: String) {
        activeSafTempUris.add(uriStr)
        synchronized(safJournalLock) {
            val prefs = context.applicationContext.getSharedPreferences(SAF_JOURNAL_PREFS, Context.MODE_PRIVATE)
            val next = prefs.getStringSet(KEY_PENDING_URIS, emptySet())?.toMutableSet() ?: mutableSetOf()
            next.add(uriStr)
            prefs.edit().putStringSet(KEY_PENDING_URIS, next).commit()
        }
    }

    private fun removeSafTempUri(context: Context, uriStr: String) {
        synchronized(safJournalLock) {
            val prefs = context.applicationContext.getSharedPreferences(SAF_JOURNAL_PREFS, Context.MODE_PRIVATE)
            val next = prefs.getStringSet(KEY_PENDING_URIS, emptySet())?.toMutableSet() ?: return
            if (next.remove(uriStr)) {
                prefs.edit().putStringSet(KEY_PENDING_URIS, next).commit()
            }
        }
    }

    /**
     * Deletes only Drift-created incomplete SAF temp documents recorded in our durable URI journal
     * that are not currently active in-memory. Never deletes user files by filename pattern.
     */
    fun sweepOrphanedSafTempFiles(context: Context) {
        val snapshot = synchronized(safJournalLock) {
            val prefs = context.applicationContext.getSharedPreferences(SAF_JOURNAL_PREFS, Context.MODE_PRIVATE)
            prefs.getStringSet(KEY_PENDING_URIS, emptySet())?.toSet().orEmpty()
        }
        for (uriStr in snapshot) {
            if (activeSafTempUris.contains(uriStr)) continue
            val uri = runCatching { Uri.parse(uriStr) }.getOrNull()
            if (uri == null) {
                removeSafTempUri(context, uriStr)
                continue
            }
            val doc = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (doc == null || !doc.exists()) {
                removeSafTempUri(context, uriStr)
                continue
            }
            val deleted = runCatching { doc.delete() }.getOrDefault(false)
            if (deleted || !doc.exists()) {
                removeSafTempUri(context, uriStr)
            }
        }
    }

    private val HIGH_RISK_EXTENSIONS = setOf(
        "apk", "apks", "apkm", "xapk", "aab", "apex",
        "sh", "dex", "jar", "exe", "bat", "msi", "so",
        "crt", "cer", "p12", "pfx", "ovpn",
        "ps1", "vbs", "js", "html", "htm", "svg"
    )

    fun defaultDownloadDirPath(context: Context): String =
        (context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, "Drift") }
            ?: File(context.filesDir, "downloads/Drift")).absolutePath

    fun defaultDownloadDir(context: Context): File =
        File(defaultDownloadDirPath(context)).apply { mkdirs() }

    fun engineStateDirPath(context: Context): String =
        File(context.filesDir, "engine_state").absolutePath

    fun engineStateDir(context: Context): File =
        File(engineStateDirPath(context)).apply { mkdirs() }

    fun shareCacheDir(context: Context): File =
        File(context.cacheDir, "share").apply { mkdirs() }

    fun availableBytes(path: String): Long = runCatching {
        val f = File(path).let { if (it.exists()) it else it.parentFile ?: it }
        StatFs(f.absolutePath).availableBytes
    }.getOrDefault(-1L)

    fun isWithinDir(base: File, child: File): Boolean = runCatching {
        val b = base.canonicalFile.toPath()
        val c = child.canonicalFile.toPath()
        c.startsWith(b)
    }.getOrDefault(false)

    fun isCreateTorrentStagingPath(context: Context, path: String): Boolean = runCatching {
        val target = File(path).canonicalFile.toPath()
        val stagingRoot = File(context.cacheDir, "create_src").canonicalFile.toPath()
        target.startsWith(stagingRoot) && target != stagingRoot
    }.getOrDefault(false)

    fun isInternalAppPrivatePath(
        context: Context,
        path: String,
        allowCreateStaging: Boolean = false
    ): Boolean = runCatching {
        val target = File(path).canonicalFile.toPath()
        val allowedDownloads = File(context.filesDir, "downloads").canonicalFile.toPath()
        if (target.startsWith(allowedDownloads)) {
            return@runCatching false
        }
        if (allowCreateStaging && isCreateTorrentStagingPath(context, path)) {
            return@runCatching false
        }
        val forbidden = buildList {
            add(context.dataDir.canonicalFile.toPath())
            runCatching {
                context.createDeviceProtectedStorageContext().dataDir.canonicalFile.toPath()
            }.getOrNull()?.let { add(it) }
            context.noBackupFilesDir?.let { add(it.canonicalFile.toPath()) }
            add(context.cacheDir.canonicalFile.toPath())
            add(context.codeCacheDir.canonicalFile.toPath())
        }
        forbidden.any { f -> target.startsWith(f) || f.startsWith(target) }
    }.getOrDefault(true)

    fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()

    fun readBounded(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("Input exceeds maximum allowed size ($maxBytes bytes)")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun copySensitiveToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
    }

    fun hasAllFilesAccess(): Boolean =
        BuildConfig.IS_FOSS && Environment.isExternalStorageManager()

    fun isHighRiskFile(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in HIGH_RISK_EXTENSIONS
    }

    fun guessMimeType(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun exportToPublicDownloads(context: Context, sourceFile: File, relativeSubdir: String = "Drift"): Uri? {
        if (!sourceFile.exists() || !sourceFile.isFile) return null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
            put(MediaStore.Downloads.MIME_TYPE, guessMimeType(sourceFile.name))
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relativeSubdir")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return runCatching {
            val out = resolver.openOutputStream(uri) ?: error("Output stream unavailable")
            out.use { stream ->
                sourceFile.inputStream().use { input -> input.copyTo(stream) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        }.getOrElse {
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * Copy a completed file to a SAF directory tree, preserving subdirectory hierarchy.
     * Writes to a sibling `.drift-part` document first, performs a best-effort `Os.fstatvfs`
     * space check on the destination FD, then renames to the final unique sibling name so
     * interrupted copies never leave truncated final files or create duplicate `(1)` retries.
     */
    fun exportToSafTree(
        context: Context,
        treeUri: Uri,
        sourceFile: File,
        relativePath: String = sourceFile.name,
        shouldContinue: () -> Boolean = { true }
    ): Boolean {
        if (!shouldContinue()) return false
        if (!sourceFile.exists() || !sourceFile.isFile) return false
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return false
        val segments = relativePath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) return false
        var dir = root
        for (i in 0 until segments.lastIndex) {
            if (!shouldContinue()) return false
            val seg = segments[i]
            val existingDir = dir.findFile(seg)
            dir = when {
                existingDir == null -> dir.createDirectory(seg) ?: return false
                existingDir.isDirectory -> existingDir
                else -> return false // Do not collide with or delete an existing regular file
            }
        }
        val requestedName = segments.last()
        val dot = requestedName.lastIndexOf('.')
        val stem = if (dot > 0) requestedName.substring(0, dot) else requestedName
        val ext = if (dot > 0) requestedName.substring(dot) else ""
        var finalName = requestedName
        var suffix = 1
        while (dir.findFile(finalName) != null) {
            if (!shouldContinue() || suffix > 999) return false
            finalName = "$stem ($suffix)$ext"
            suffix++
        }
        val tempName = ".drift-part-${java.util.UUID.randomUUID().toString().take(8)}-$finalName"
        var tempDoc: DocumentFile? = null
        var tempUriStr: String? = null
        var finalized = false
        try {
            if (!shouldContinue()) return false
            tempDoc = dir.createFile("application/octet-stream", tempName) ?: return false
            val uriStr = tempDoc.uri.toString()
            tempUriStr = uriStr
            recordSafTempUri(context, uriStr)
            if (!tempDoc.isFile) {
                return false
            }
            val expectedLen = sourceFile.length()
            val docRef = tempDoc
            return runCatching {
                val pfd = context.contentResolver.openFileDescriptor(docRef.uri, "w")
                    ?: error("Output descriptor unavailable")
                pfd.use { fd ->
                    val st = runCatching { android.system.Os.fstatvfs(fd.fileDescriptor) }.getOrNull()
                    if (st != null && expectedLen > 0L && st.f_blocks > 0L) {
                        val blockSize = if (st.f_frsize > 0L) st.f_frsize else st.f_bsize
                        if (blockSize > 0L && st.f_bavail >= 0L && st.f_bavail <= Long.MAX_VALUE / blockSize) {
                            val availBytes = st.f_bavail * blockSize
                            if (availBytes < expectedLen) {
                                error("Insufficient space on SAF destination")
                            }
                        }
                    }
                    java.io.FileOutputStream(fd.fileDescriptor).use { out ->
                        sourceFile.inputStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (!shouldContinue()) error("Export cancelled")
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        if (!shouldContinue()) error("Export cancelled")
                        out.flush()
                        runCatching { fd.fileDescriptor.sync() }
                    }
                }
                if (!shouldContinue()) return@runCatching false
                val renamed = runCatching {
                    android.provider.DocumentsContract.renameDocument(
                        context.contentResolver,
                        docRef.uri,
                        finalName
                    )
                }.getOrNull()
                if (renamed != null) {
                    finalized = true
                    true
                } else {
                    false
                }
            }.getOrElse {
                false
            }
        } finally {
            var deleted = false
            if (!finalized && tempDoc != null) {
                deleted = runCatching { tempDoc.delete() }.getOrDefault(false)
            }
            if (tempUriStr != null) {
                if (finalized || deleted || tempDoc?.exists() != true) {
                    removeSafTempUri(context, tempUriStr)
                }
                activeSafTempUris.remove(tempUriStr)
            }
        }
    }

    enum class OpenFileResult {
        OPENED,
        NOT_FOUND,
        OUTSIDE_FILE_PROVIDER_ROOT,
        FAILED
    }

    fun openLocalFileResult(context: Context, file: File): OpenFileResult {
        if (!file.exists()) return OpenFileResult.NOT_FOUND
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: IllegalArgumentException) {
            return OpenFileResult.OUTSIDE_FILE_PROVIDER_ROOT
        } catch (_: Throwable) {
            return OpenFileResult.FAILED
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, guessMimeType(file.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Open with").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            OpenFileResult.OPENED
        }.getOrDefault(OpenFileResult.FAILED)
    }

    fun openLocalFile(context: Context, file: File): Boolean =
        openLocalFileResult(context, file) == OpenFileResult.OPENED

    fun openStreamUrl(context: Context, streamUrl: String, filename: String): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(streamUrl), guessMimeType(filename))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Stream with player").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        }.getOrDefault(false)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var idx = -1
        while (value >= 1024.0 && idx < units.lastIndex) {
            value /= 1024.0
            idx++
        }
        return if (value >= 100) String.format(Locale.US, "%.0f %s", value, units[idx])
        else String.format(Locale.US, "%.1f %s", value, units[idx])
    }

    fun formatSpeed(bps: Long): String = "${formatBytes(bps)}/s"

    fun formatEta(seconds: Long?): String {
        if (seconds == null || seconds < 0) return "—"
        if (seconds < 60) return "${seconds}s"
        val mins = seconds / 60
        if (mins < 60) return "${mins}m ${seconds % 60}s"
        val hrs = mins / 60
        if (hrs < 48) return "${hrs}h ${mins % 60}m"
        return "${hrs / 24}d ${hrs % 24}h"
    }
}
