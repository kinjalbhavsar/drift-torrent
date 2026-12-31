package dev.drift.torrent

import android.content.Context
import dev.drift.torrent.platform.StorageHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class StorageHelperTest {
    @Test
    fun detectsHighRiskExecutableExtensions() {
        assertTrue(StorageHelper.isHighRiskFile("installer.apk"))
        assertTrue(StorageHelper.isHighRiskFile("BUNDLE.XAPK"))
        assertTrue(StorageHelper.isHighRiskFile("script.sh"))
        assertTrue(StorageHelper.isHighRiskFile("payload.jar"))
        assertTrue(StorageHelper.isHighRiskFile("app.exe"))
        assertFalse(StorageHelper.isHighRiskFile("movie.mp4"))
        assertFalse(StorageHelper.isHighRiskFile("ubuntu-26.04.iso"))
        assertFalse(StorageHelper.isHighRiskFile("album.flac"))
    }

    @Test
    fun formatsBytesSpeedAndEta() {
        assertEquals("512 B", StorageHelper.formatBytes(512))
        assertEquals("1.5 KB", StorageHelper.formatBytes(1536))
        assertEquals("10.0 MB", StorageHelper.formatBytes(10 * 1024 * 1024))
        assertEquals("10.0 MB/s", StorageHelper.formatSpeed(10 * 1024 * 1024))
        assertEquals("—", StorageHelper.formatEta(null))
        assertEquals("45s", StorageHelper.formatEta(45))
        assertEquals("2m 5s", StorageHelper.formatEta(125))
    }

    @Test
    fun enforcesReadBoundedLimit() {
        val ok = StorageHelper.readBounded(ByteArrayInputStream(ByteArray(100) { 7 }), 100)
        assertEquals(100, ok.size)

        var threw = false
        try {
            StorageHelper.readBounded(ByteArrayInputStream(ByteArray(101) { 7 }), 100)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun checksCanonicalPathContainment() {
        val root = Files.createTempDirectory("drift-root").toFile()
        val child = File(root, "sub/file.bin")
        val sibling = File(root.parentFile, root.name + "_evil/file.bin")
        assertTrue(StorageHelper.isWithinDir(root, child))
        assertFalse(StorageHelper.isWithinDir(root, sibling))
        assertFalse(StorageHelper.isWithinDir(root, File(root, "../escape.bin")))
        root.deleteRecursively()
    }

    @Test
    fun guessMimeTypeFallsBackToOctetStream() {
        assertEquals("application/octet-stream", StorageHelper.guessMimeType("archive.unknownext123"))
    }

    @Test
    fun enforcesBidirectionalInternalAppPrivatePathJail() {
        val context: Context = RuntimeEnvironment.getApplication()
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, context.dataDir.absolutePath))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, context.filesDir.absolutePath))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, File(context.dataDir, "databases").absolutePath))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, context.cacheDir.absolutePath))
        context.dataDir.parentFile?.let { parent ->
            assertTrue(StorageHelper.isInternalAppPrivatePath(context, parent.absolutePath))
        }
        assertFalse(StorageHelper.isInternalAppPrivatePath(context, File(context.filesDir, "downloads/Drift").absolutePath))
        val externalTemp = Files.createTempDirectory("drift-external").toFile()
        try {
            assertFalse(StorageHelper.isInternalAppPrivatePath(context, externalTemp.absolutePath))
        } finally {
            externalTemp.deleteRecursively()
        }
    }

    @Test
    fun allowsCreateTorrentStagingOnlyWhenOptedIn() {
        val context: Context = RuntimeEnvironment.getApplication()
        val stagingRoot = File(context.cacheDir, "create_src")
        val stagedFile = File(stagingRoot, "sample.iso")
        assertTrue(StorageHelper.isCreateTorrentStagingPath(context, stagedFile.absolutePath))
        assertFalse(StorageHelper.isCreateTorrentStagingPath(context, stagingRoot.absolutePath))
        assertFalse(StorageHelper.isCreateTorrentStagingPath(context, File(context.cacheDir, "other/file.iso").absolutePath))

        // Default check (saveDir / moveDir / outputPath / settings) must still block create_src.
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, stagedFile.absolutePath))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, stagingRoot.absolutePath, allowCreateStaging = true))
        // Only createTorrent sourcePath opt-in allows files strictly inside cacheDir/create_src (including per-attempt UUID subdirs).
        val uuidStagedFile = File(File(stagingRoot, "123e4567-e89b-12d3-a456-426614174000"), "sample.iso")
        assertTrue(StorageHelper.isCreateTorrentStagingPath(context, uuidStagedFile.absolutePath))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, uuidStagedFile.absolutePath))
        assertFalse(StorageHelper.isInternalAppPrivatePath(context, uuidStagedFile.absolutePath, allowCreateStaging = true))
        assertFalse(StorageHelper.isInternalAppPrivatePath(context, stagedFile.absolutePath, allowCreateStaging = true))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, File(context.cacheDir, "other/file.iso").absolutePath, allowCreateStaging = true))
        assertTrue(StorageHelper.isInternalAppPrivatePath(context, context.cacheDir.absolutePath, allowCreateStaging = true))
    }

    @Test
    fun sweepOrphanedSafTempFilesNeverDeletesUnjournaledFiles() {
        val context: Context = RuntimeEnvironment.getApplication()
        val tempDir = Files.createTempDirectory("drift-saf-journal").toFile()
        val authority = "test.drift.missing.saf"
        val missingUri = "content://$authority/doc/123"
        val provider = object : android.content.ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: android.net.Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): android.database.Cursor = android.database.MatrixCursor(
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            )
            override fun getType(uri: android.net.Uri): String? = null
            override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
            override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { this.authority = authority })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)
        try {
            // File matching the legacy name regex must NEVER be deleted without a journal entry.
            val userLikeFile = File(tempDir, ".drift-part-deadbeef-notes.txt").apply {
                writeText("keep me")
            }
            // Stale missing journal entry returning empty cursor should be pruned safely without crashing.
            val prefs = context.getSharedPreferences("drift_saf_part_journal", Context.MODE_PRIVATE)
            prefs.edit().putStringSet("pending_uris", setOf(missingUri)).commit()

            StorageHelper.sweepOrphanedSafTempFiles(context)

            assertTrue("Unjournaled user file must not be deleted", userLikeFile.exists())
            val remaining = prefs.getStringSet("pending_uris", emptySet()).orEmpty()
            assertTrue("Non-existent journal URI should be pruned", remaining.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sweepOrphanedCreateStagingDirsSkipsActiveDirs() {
        val context: Context = RuntimeEnvironment.getApplication()
        val stagingRoot = File(context.cacheDir, "create_src").apply { mkdirs() }
        val activeDir = File(stagingRoot, "active-uuid").apply {
            mkdirs()
            File(this, "payload.bin").writeText("active")
        }
        val staleDir = File(stagingRoot, "stale-uuid").apply {
            mkdirs()
            File(this, "old.bin").writeText("stale")
        }
        try {
            StorageHelper.registerCreateStagingDir(activeDir.absolutePath)
            StorageHelper.sweepOrphanedCreateStagingDirs(context)
            assertTrue("Active staging dir must survive sweep", activeDir.exists())
            assertFalse("Stale staging dir must be deleted", staleDir.exists())

            StorageHelper.unregisterCreateStagingDir(activeDir.absolutePath)
            StorageHelper.sweepOrphanedCreateStagingDirs(context)
            assertFalse("Unregistered staging dir should be deleted", activeDir.exists())
        } finally {
            StorageHelper.unregisterCreateStagingDir(activeDir.absolutePath)
            stagingRoot.deleteRecursively()
        }
    }

    @Test
    fun sweepOrphanedSafTempFilesProtectsFinalizedAndDeletesRealOrphans() {
        val context: Context = RuntimeEnvironment.getApplication()
        val authority = "test.drift.stable.saf"
        val orphanUri = "content://$authority/doc/orphan-1"
        val finalizedUri = "content://$authority/doc/stable-1"
        val finalizedDriftPrefixUri = "content://$authority/doc/stable-drift-prefix"
        val errorUri = "content://$authority/doc/error-1"
        val nullCursorUri = "content://$authority/doc/null-1"
        val notFoundUri = "content://$authority/doc/fnfe-1"
        val deletedUris = mutableSetOf<String>()

        val provider = object : android.content.ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: android.net.Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): android.database.Cursor? {
                return when (uri.toString()) {
                    errorUri -> throw SecurityException("Simulated transient provider error")
                    nullCursorUri -> null
                    notFoundUri -> throw java.io.FileNotFoundException("Gone")
                    orphanUri -> android.database.MatrixCursor(
                        arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    ).apply { addRow(arrayOf(".drift-part-1111aaaa-temp.mkv")) }
                    finalizedDriftPrefixUri -> android.database.MatrixCursor(
                        arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    ).apply { addRow(arrayOf(".drift-part-user.mkv")) }
                    else -> android.database.MatrixCursor(
                        arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    ).apply { addRow(arrayOf("movie.mkv")) }
                }
            }

            override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
                if (method == "android:deleteDocument" || method == "deleteDocument") {
                    val target = extras?.let {
                        androidx.core.os.BundleCompat.getParcelable(it, "uri", android.net.Uri::class.java)
                    }?.toString()
                    if (target != null) deletedUris.add(target)
                    return android.os.Bundle()
                }
                return super.call(method, arg, extras)
            }

            override fun getType(uri: android.net.Uri): String? = null
            override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
            override fun delete(
                uri: android.net.Uri,
                selection: String?,
                selectionArgs: Array<out String>?
            ): Int {
                deletedUris.add(uri.toString())
                return 1
            }

            override fun update(
                uri: android.net.Uri,
                values: android.content.ContentValues?,
                selection: String?,
                selectionArgs: Array<out String>?
            ): Int = 0
        }
        val info = android.content.pm.ProviderInfo().apply { this.authority = authority }
        provider.attachInfo(context, info)
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)

        val prefs = context.getSharedPreferences("drift_saf_part_journal", Context.MODE_PRIVATE)
        prefs.edit().putStringSet(
            "pending_uris",
            setOf(
                "$orphanUri\n.drift-part-1111aaaa-temp.mkv",
                "$finalizedUri\n.drift-part-deadbeef-movie.mkv",
                "$finalizedDriftPrefixUri\n.drift-part-deadbeef-.drift-part-user.mkv",
                "$errorUri\n.drift-part-cafebabe-other.mkv",
                "$nullCursorUri\n.drift-part-2222bbbb-null.mkv",
                "$notFoundUri\n.drift-part-3333cccc-gone.mkv"
            )
        ).commit()

        StorageHelper.sweepOrphanedSafTempFiles(context)

        assertTrue("Real orphan matching expectedTempName must be deleted", deletedUris.contains(orphanUri))
        assertFalse("Finalized stable-ID export must never be deleted", deletedUris.contains(finalizedUri))
        assertFalse(
            "Finalized user file starting with .drift-part- must never be deleted",
            deletedUris.contains(finalizedDriftPrefixUri)
        )
        assertFalse("Transient error URI must never be deleted", deletedUris.contains(errorUri))
        assertFalse("Null cursor URI must never be deleted", deletedUris.contains(nullCursorUri))

        val remaining = prefs.getStringSet("pending_uris", emptySet()).orEmpty()
        assertFalse("Deleted orphan should be pruned", remaining.any { it.startsWith(orphanUri) })
        assertFalse("Finalized entry should be pruned", remaining.any { it.startsWith(finalizedUri) })
        assertFalse(
            "Finalized .drift-part- entry should be pruned",
            remaining.any { it.startsWith(finalizedDriftPrefixUri) }
        )
        assertFalse("FileNotFoundException entry should be pruned", remaining.any { it.startsWith(notFoundUri) })
        assertTrue("Transient error entry must remain in journal", remaining.any { it.startsWith(errorUri) })
        assertTrue("Null cursor entry must remain in journal", remaining.any { it.startsWith(nullCursorUri) })
    }

    @Test
    fun transferCoordinatorDefersStopUntilStartForegroundCompletes() {
        val ctx = RuntimeEnvironment.getApplication()
        val shadowApp = org.robolectric.Shadows.shadowOf(ctx)
        dev.drift.torrent.platform.TransferCoordinator.markFgsStopped()

        val ok = dev.drift.torrent.platform.TransferCoordinator.ensureBackgroundActive(
            context = ctx,
            estimatedRemainingBytes = 0L,
            wifiOnly = false,
            webUiRunning = true,
            hasUserActiveTransfers = false,
            allowUidtStart = false
        )
        assertTrue(ok)
        assertTrue(shadowApp.nextStartedService != null)
        shadowApp.nextStoppedService

        // Stop requested BEFORE markFgsForegrounded() must NOT call stopService (prevents API 31-33 crash).
        dev.drift.torrent.platform.TransferCoordinator.stopBackgroundIfIdle(ctx)
        assertEquals(null, shadowApp.nextStoppedService)

        // When DriftForegroundService completes startForeground(), markFgsForegrounded() returns true once
        // and atomically resets flags so a subsequent stopBackgroundIfIdle() is a no-op.
        assertTrue(dev.drift.torrent.platform.TransferCoordinator.markFgsForegrounded())
        dev.drift.torrent.platform.TransferCoordinator.stopBackgroundIfIdle(ctx)
        assertEquals(null, shadowApp.nextStoppedService)

        // Restart and mark foregrounded normally: now stopBackgroundIfIdle() stops service directly.
        assertTrue(
            dev.drift.torrent.platform.TransferCoordinator.ensureBackgroundActive(
                context = ctx,
                estimatedRemainingBytes = 0L,
                wifiOnly = false,
                webUiRunning = true,
                hasUserActiveTransfers = false,
                allowUidtStart = false
            )
        )
        assertFalse(dev.drift.torrent.platform.TransferCoordinator.markFgsForegrounded())
        dev.drift.torrent.platform.TransferCoordinator.stopBackgroundIfIdle(ctx)
        assertTrue(shadowApp.nextStoppedService != null)
        dev.drift.torrent.platform.TransferCoordinator.markFgsStopped()
    }
}
