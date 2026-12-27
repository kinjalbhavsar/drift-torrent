package dev.drift.torrent.platform

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import dev.drift.torrent.BuildConfig
import java.io.File
import java.util.Locale

/**
 * Dual-flavor storage helper:
 * - `play`: Scoped Storage (`getExternalFilesDir/Downloads/Drift`) + MediaStore & SAF tree export.
 * - `foss`: Adds optional `MANAGE_EXTERNAL_STORAGE` direct POSIX folders.
 */
object StorageHelper {
    private val HIGH_RISK_EXTENSIONS = setOf(
        "apk", "apks", "apkm", "xapk", "sh", "dex", "jar", "exe", "bat", "msi", "so"
    )

    fun defaultDownloadDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        return File(base, "Drift").apply { mkdirs() }
    }

    fun engineStateDir(context: Context): File =
        File(context.filesDir, "engine_state").apply { mkdirs() }

    fun hasAllFilesAccess(): Boolean =
        BuildConfig.IS_FOSS && Environment.isExternalStorageManager()

    fun isHighRiskFile(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in HIGH_RISK_EXTENSIONS
    }

    fun guessMimeType(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    /**
     * Copy a completed local file to public `Downloads/Drift/` via MediaStore (Play-safe, zero extra permissions).
     */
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
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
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
     * Copy a completed local file to a user-selected SAF directory tree URI.
     */
    fun exportToSafTree(context: Context, treeUri: Uri, sourceFile: File): Boolean {
        if (!sourceFile.exists() || !sourceFile.isFile) return false
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return false
        val target = root.createFile(guessMimeType(sourceFile.name), sourceFile.name) ?: return false
        return runCatching {
            context.contentResolver.openOutputStream(target.uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            true
        }.getOrDefault(false)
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
