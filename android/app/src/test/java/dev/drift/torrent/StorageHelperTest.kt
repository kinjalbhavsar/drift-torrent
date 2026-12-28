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
}
