package dev.drift.torrent

import dev.drift.torrent.platform.StorageHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
