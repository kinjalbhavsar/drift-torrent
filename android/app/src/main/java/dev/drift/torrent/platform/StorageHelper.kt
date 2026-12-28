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

/**
 * Dual-flavor storage helper with StatFs free-space queries, canonicalPath containment,
 * DISPLAY_NAME resolution, sensitive clipboard flags, recursive SAF export, and risky-file checks.
 */
object StorageHelper {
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

    fun isInternalAppPrivatePath(context: Context, path: String): Boolean = runCatching {
        val target = File(path).canonicalFile.toPath()
        val dataRoot = context.dataDir.canonicalFile
        val forbidden = listOf(
            File(dataRoot, "databases"),
            File(dataRoot, "shared_prefs"),
            File(dataRoot, "code_cache"),
            File(dataRoot, "files/datastore"),
            File(dataRoot, "files/engine_state")
        )
        forbidden.any { target.startsWith(it.canonicalFile.toPath()) }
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
     * Never deletes or overwrites pre-existing user files or directories — collisions are
     * resolved to unique sibling names (`name (1).ext`, `name (2).ext`, ...).
     */
    fun exportToSafTree(
        context: Context,
        treeUri: Uri,
        sourceFile: File,
        relativePath: String = sourceFile.name
    ): Boolean {
        if (!sourceFile.exists() || !sourceFile.isFile) return false
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return false
        val segments = relativePath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) return false
        var dir = root
        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            val existingDir = dir.findFile(seg)
            dir = when {
                existingDir == null -> dir.createDirectory(seg) ?: return false
                existingDir.isDirectory -> existingDir
                else -> return false // Do not collide with or delete an existing regular file
            }
        }
        val requestedName = segments.last()
        val mime = guessMimeType(requestedName)
        val dot = requestedName.lastIndexOf('.')
        val stem = if (dot > 0) requestedName.substring(0, dot) else requestedName
        val ext = if (dot > 0) requestedName.substring(dot) else ""
        var finalName = requestedName
        var suffix = 1
        while (dir.findFile(finalName) != null) {
            if (suffix > 999) return false
            finalName = "$stem ($suffix)$ext"
            suffix++
        }
        val target = dir.createFile(mime, finalName) ?: return false
        if (!target.isFile) {
            runCatching { target.delete() }
            return false
        }
        var copyCompleted = false
        return runCatching {
            val out = context.contentResolver.openOutputStream(target.uri) ?: error("Output stream unavailable")
            out.use { stream ->
                sourceFile.inputStream().use { input -> input.copyTo(stream) }
            }
            copyCompleted = true
            true
        }.getOrElse {
            if (!copyCompleted) {
                runCatching { target.delete() }
            }
            false
        }
    }

    fun openLocalFile(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, guessMimeType(file.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Open with").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        }.getOrDefault(false)
    }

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
