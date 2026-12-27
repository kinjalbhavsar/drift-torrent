package dev.drift.torrent.data.prefs

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class BackupPayload(
    val settings: Map<String, Any?>,
    val feeds: List<Map<String, Any?>>,
    val watchFolders: List<Map<String, Any?>>,
    val indexers: List<Map<String, Any?>>,
    val tags: List<Pair<String, String>>,
    val magnets: List<String>
)

/**
 * Passphrase-encrypted backup & restore format (`DRFB` magic + version + PBKDF2-HMAC-SHA256 + AES-256-GCM).
 */
object BackupHelper {
    private val MAGIC = byteArrayOf('D'.code.toByte(), 'R'.code.toByte(), 'F'.code.toByte(), 'B'.code.toByte())
    private const val VERSION_V1: Byte = 1
    private const val VERSION_V2: Byte = 2
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val ITERS_V1 = 100_000
    private const val ITERS_V2 = 600_000
    private const val MIN_PASSPHRASE_LEN = 8
    private const val TAG_BITS = 128

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(raw, "AES")
    }

    fun encryptBackup(jsonPlaintext: String, passphrase: String): ByteArray {
        require(passphrase.length >= MIN_PASSPHRASE_LEN) {
            "Backup passphrase must be at least $MIN_PASSPHRASE_LEN characters"
        }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_LEN).also(rng::nextBytes)
        val iv = ByteArray(IV_LEN).also(rng::nextBytes)
        val header = ByteBuffer.allocate(MAGIC.size + 1 + SALT_LEN + IV_LEN)
            .put(MAGIC)
            .put(VERSION_V2)
            .put(salt)
            .put(iv)
            .array()
        val key = deriveKey(passphrase.toCharArray(), salt, ITERS_V2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        val ct = cipher.doFinal(jsonPlaintext.toByteArray(Charsets.UTF_8))
        return header + ct
    }

    fun decryptBackup(blob: ByteArray, passphrase: String): Result<String> = runCatching {
        val headerLen = MAGIC.size + 1 + SALT_LEN + IV_LEN
        require(blob.size > headerLen + 16) { "Invalid backup file" }
        val buf = ByteBuffer.wrap(blob)
        val magic = ByteArray(4).also(buf::get)
        require(magic.contentEquals(MAGIC)) { "Not a Drift encrypted backup" }
        val version = buf.get()
        require(version == VERSION_V1 || version == VERSION_V2) { "Unsupported backup version: $version" }
        val salt = ByteArray(SALT_LEN).also(buf::get)
        val iv = ByteArray(IV_LEN).also(buf::get)
        val ct = ByteArray(buf.remaining()).also(buf::get)
        val iters = if (version == VERSION_V2) ITERS_V2 else ITERS_V1
        val key = deriveKey(passphrase.toCharArray(), salt, iters)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        if (version == VERSION_V2) {
            cipher.updateAAD(blob.copyOfRange(0, headerLen))
        }
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    fun serializePayload(
        settings: AppSettings,
        magnets: List<String>,
        tags: List<Pair<String, String>>,
        feedsJson: JSONArray,
        watchFoldersJson: JSONArray,
        indexersJson: JSONArray,
        remoteProfilesJson: JSONArray = JSONArray()
    ): String {
        val root = JSONObject()
        root.put("schema", 2)
        root.put(
            "settings",
            JSONObject().apply {
                put("themeMode", settings.themeMode.name)
                put("dynamicColor", settings.dynamicColor)
                put("amoledBlack", settings.amoledBlack)
                put("appLanguageTag", settings.appLanguageTag)
                put("vpnOnlyMode", settings.vpnOnlyMode)
                put("encryption", settings.encryption.name)
                put("anonymousMode", settings.anonymousMode)
                put("httpsOnlyTrackers", settings.httpsOnlyTrackers)
                put("proxyKind", settings.proxyKind.name)
                put("proxyHost", settings.proxyHost)
                put("proxyPort", settings.proxyPort)
                put("proxyUsername", settings.proxyUsername)
                put("proxyPassword", settings.proxyPassword)
                put("proxyPeers", settings.proxyPeers)
                put("proxyTrackers", settings.proxyTrackers)
                put("proxyHostnames", settings.proxyHostnames)
                put("proxyKillSwitch", settings.proxyKillSwitch)
                put("listenPort", settings.listenPort)
                put("enableDht", settings.enableDht)
                put("enablePex", settings.enablePex)
                put("enableUtp", settings.enableUtp)
                put("enableUpnp", settings.enableUpnp)
                put("enableLsd", settings.enableLsd)
                put("enableWebSeeds", settings.enableWebSeeds)
                put("downloadLimitBps", settings.downloadLimitBps)
                put("uploadLimitBps", settings.uploadLimitBps)
                put("maxActiveDownloads", settings.maxActiveDownloads)
                put("maxActiveSeeds", settings.maxActiveSeeds)
                put("defaultMaxRatio", settings.defaultMaxRatio)
                put("defaultMaxSeedMinutes", settings.defaultMaxSeedMinutes)
                put("wifiOnly", settings.wifiOnly)
                put("chargingOnly", settings.chargingOnly)
                put("pauseOnLowBattery", settings.pauseOnLowBattery)
                put("startOnBoot", settings.startOnBoot)
                put("autoShutdownWhenDone", settings.autoShutdownWhenDone)
                put("schedulerEnabled", settings.schedulerEnabled)
                put("schedulerStartHour", settings.schedulerStartHour)
                put("schedulerEndHour", settings.schedulerEndHour)
                put("schedulerDaysMask", settings.schedulerDaysMask)
                put("schedulerAltDlKbps", settings.schedulerAltDlKbps)
                put("schedulerAltUlKbps", settings.schedulerAltUlKbps)
                put("directPlayRamMb", settings.directPlayRamMb)
            }
        )
        root.put("magnets", JSONArray(magnets))
        root.put(
            "tags",
            JSONArray().apply {
                tags.forEach { (ih, tag) ->
                    put(JSONObject().put("infoHash", ih).put("tag", tag))
                }
            }
        )
        root.put("feeds", feedsJson)
        root.put("watchFolders", watchFoldersJson)
        root.put("indexers", indexersJson)
        root.put("remoteProfiles", remoteProfilesJson)
        return root.toString()
    }
}
