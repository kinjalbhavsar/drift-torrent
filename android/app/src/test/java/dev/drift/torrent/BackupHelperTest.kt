package dev.drift.torrent

import dev.drift.torrent.data.prefs.BackupHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupHelperTest {
    @Test
    fun encryptsAndDecryptsRoundTripAndRejectsWrongPassphrase() {
        val payload = """{"schema":1,"settings":{"vpnOnlyMode":true},"magnets":["magnet:?xt=urn:btih:1234"]}"""
        val blob = BackupHelper.encryptBackup(payload, "correct-horse-battery")

        val ok = BackupHelper.decryptBackup(blob, "correct-horse-battery")
        assertTrue(ok.isSuccess)
        assertEquals(payload, ok.getOrThrow())

        val badPass = BackupHelper.decryptBackup(blob, "wrong-passphrase")
        assertTrue(badPass.isFailure)

        val tampered = blob.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertTrue(BackupHelper.decryptBackup(tampered, "correct-horse-battery").isFailure)

        // Header bytes (salt/version/iv) are bound as GCM AAD in v2.
        val tamperedHeader = blob.copyOf().also { it[5] = (it[5].toInt() xor 0x01).toByte() }
        assertTrue(BackupHelper.decryptBackup(tamperedHeader, "correct-horse-battery").isFailure)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsShortPassphrase() {
        BackupHelper.encryptBackup("{}", "1234567")
    }
}
