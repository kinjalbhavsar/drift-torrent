package dev.drift.torrent.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "drift_settings")

enum class ThemeMode { SYSTEM, DARK, LIGHT }
enum class EncryptionOption { OFF, PREFER, REQUIRE }
enum class ProxyOption { NONE, SOCKS5, HTTP_CONNECT }

data class AppSettings(
    // Appearance & Language
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val amoledBlack: Boolean = false,
    val appLanguageTag: String = "",
    // Privacy & Security
    val vpnOnlyMode: Boolean = false,
    val encryption: EncryptionOption = EncryptionOption.PREFER,
    val anonymousMode: Boolean = false,
    val httpsOnlyTrackers: Boolean = false,
    val biometricLock: Boolean = false,
    val secureScreen: Boolean = false,
    val ipBlocklistName: String = "",
    val ipBlocklistPath: String = "",
    // Proxy
    val proxyKind: ProxyOption = ProxyOption.NONE,
    val proxyHost: String = "",
    val proxyPort: Int = 1080,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val proxyPeers: Boolean = true,
    val proxyTrackers: Boolean = true,
    val proxyHostnames: Boolean = true,
    val proxyKillSwitch: Boolean = true,
    val hasSavedProxyPassword: Boolean = false,
    val proxyPasswordDecryptFailed: Boolean = false,
    // Network & Protocol Parity
    val listenPort: Int = 0,
    val enableDht: Boolean = true,
    val enablePex: Boolean = true,
    val enableUtp: Boolean = true,
    val enableUpnp: Boolean = true,
    val enableLsd: Boolean = true,
    val enableWebSeeds: Boolean = true,
    val downloadLimitBps: Long = 0L,
    val uploadLimitBps: Long = 0L,
    val maxActiveDownloads: Int = 4,
    val maxActiveSeeds: Int = 4,
    val directPlayRamMb: Int = 64,
    // Seeding, Power & Automation
    val defaultMaxRatio: Double = 0.0,
    val defaultMaxSeedMinutes: Long = 0L,
    val wifiOnly: Boolean = false,
    val chargingOnly: Boolean = false,
    val pauseOnLowBattery: Boolean = true,
    val startOnBoot: Boolean = false,
    val autoShutdownWhenDone: Boolean = false,
    // Bandwidth Scheduler
    val schedulerEnabled: Boolean = false,
    val schedulerStartHour: Int = 23,
    val schedulerEndHour: Int = 7,
    val schedulerDaysMask: Int = 0b1111111, // Mon=bit0 .. Sun=bit6
    val schedulerAltDlKbps: Long = 512L,
    val schedulerAltUlKbps: Long = 128L,
    // Storage
    val customSaveDir: String = "",
    val safExportTreeUri: String = "",
    // LAN WebUI (disabled by default)
    val webUiEnabled: Boolean = false,
    val webUiPort: Int = 8080,
    val webUiUsername: String = "admin",
    val webUiPasswordHash: String = "",
    val webUiUseTls: Boolean = true,
    val webUiBindLanOnly: Boolean = true
) {
    override fun toString(): String =
        "AppSettings(theme=$themeMode, vpnOnly=$vpnOnlyMode, proxy=$proxyKind/$proxyHost:$proxyPort, " +
            "proxyPass=[REDACTED], webUi=$webUiEnabled:$webUiPort tls=$webUiUseTls, hash=[REDACTED])"
}

class SettingsRepository(private val context: Context) {
    private val isLeanbackDevice: Boolean by lazy {
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    }

    private data class ProxyPasswordCache(
        val enc: String,
        val plain: String,
        val decryptFailed: Boolean,
        val usedLegacyFallback: Boolean
    )

    @Volatile
    private var proxyCache: ProxyPasswordCache? = null
    private val migrationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reencryptAttempted = ConcurrentHashMap.newKeySet<String>()

    private object Keys {
        val themeMode = stringPreferencesKey("theme_mode")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val amoledBlack = booleanPreferencesKey("amoled_black")
        val appLanguageTag = stringPreferencesKey("app_language_tag")
        val vpnOnlyMode = booleanPreferencesKey("vpn_only_mode")
        val encryption = stringPreferencesKey("encryption")
        val anonymousMode = booleanPreferencesKey("anonymous_mode")
        val httpsOnlyTrackers = booleanPreferencesKey("https_only_trackers")
        val biometricLock = booleanPreferencesKey("biometric_lock")
        val secureScreen = booleanPreferencesKey("secure_screen")
        val ipBlocklistName = stringPreferencesKey("ip_blocklist_name")
        val ipBlocklistPath = stringPreferencesKey("ip_blocklist_path")
        val proxyKind = stringPreferencesKey("proxy_kind")
        val proxyHost = stringPreferencesKey("proxy_host")
        val proxyPort = intPreferencesKey("proxy_port")
        val proxyUsername = stringPreferencesKey("proxy_username")
        val proxyPasswordEnc = stringPreferencesKey("proxy_password_enc")
        val proxyPeers = booleanPreferencesKey("proxy_peers")
        val proxyTrackers = booleanPreferencesKey("proxy_trackers")
        val proxyHostnames = booleanPreferencesKey("proxy_hostnames")
        val proxyKillSwitch = booleanPreferencesKey("proxy_kill_switch")
        val listenPort = intPreferencesKey("listen_port")
        val enableDht = booleanPreferencesKey("enable_dht")
        val enablePex = booleanPreferencesKey("enable_pex")
        val enableUtp = booleanPreferencesKey("enable_utp")
        val enableUpnp = booleanPreferencesKey("enable_upnp")
        val enableLsd = booleanPreferencesKey("enable_lsd")
        val enableWebSeeds = booleanPreferencesKey("enable_web_seeds")
        val dlLimitBps = longPreferencesKey("dl_limit_bps")
        val ulLimitBps = longPreferencesKey("ul_limit_bps")
        val maxActiveDl = intPreferencesKey("max_active_dl")
        val maxActiveSeed = intPreferencesKey("max_active_seed")
        val directPlayRamMb = intPreferencesKey("direct_play_ram_mb")
        val maxRatio = doublePreferencesKey("default_max_ratio")
        val maxSeedMin = longPreferencesKey("default_max_seed_min")
        val wifiOnly = booleanPreferencesKey("wifi_only")
        val chargingOnly = booleanPreferencesKey("charging_only")
        val pauseLowBat = booleanPreferencesKey("pause_low_battery")
        val startOnBoot = booleanPreferencesKey("start_on_boot")
        val autoShutdownWhenDone = booleanPreferencesKey("auto_shutdown_when_done")
        val schedulerEnabled = booleanPreferencesKey("scheduler_enabled")
        val schedulerStartHour = intPreferencesKey("scheduler_start_hour")
        val schedulerEndHour = intPreferencesKey("scheduler_end_hour")
        val schedulerDaysMask = intPreferencesKey("scheduler_days_mask")
        val schedulerAltDlKbps = longPreferencesKey("scheduler_alt_dl_kbps")
        val schedulerAltUlKbps = longPreferencesKey("scheduler_alt_ul_kbps")
        val customSaveDir = stringPreferencesKey("custom_save_dir")
        val safExportTreeUri = stringPreferencesKey("saf_export_tree_uri")
        val webUiEnabled = booleanPreferencesKey("webui_enabled")
        val webUiPort = intPreferencesKey("webui_port")
        val webUiUsername = stringPreferencesKey("webui_username")
        val webUiPasswordHash = stringPreferencesKey("webui_password_hash")
        val webUiUseTls = booleanPreferencesKey("webui_use_tls")
        val webUiBindLanOnly = booleanPreferencesKey("webui_bind_lan_only")
    }

    private fun scheduleProxyPasswordReencrypt(legacyEnc: String, plaintext: String) {
        if (plaintext.isEmpty() || !reencryptAttempted.add(legacyEnc)) return
        migrationScope.launch {
            runCatching {
                val upgradedEnc = KeystoreCrypto.encryptResult(plaintext, aad = PROXY_PASSWORD_AAD).getOrThrow()
                context.dataStore.edit { p ->
                    if (p[Keys.proxyPasswordEnc] == legacyEnc) {
                        p[Keys.proxyPasswordEnc] = upgradedEnc
                        proxyCache = ProxyPasswordCache(
                            enc = upgradedEnc,
                            plain = plaintext,
                            decryptFailed = false,
                            usedLegacyFallback = false
                        )
                    }
                }
            }
        }
    }

    private fun readProxyPasswordCached(enc: String?): Pair<String, Boolean> {
        if (enc.isNullOrEmpty()) return "" to false
        val cached = proxyCache
        if (cached != null && cached.enc == enc && !cached.decryptFailed) {
            if (cached.usedLegacyFallback) {
                scheduleProxyPasswordReencrypt(enc, cached.plain)
            }
            return cached.plain to false
        }
        val res = KeystoreCrypto.decryptWithLegacyFlag(enc, aad = PROXY_PASSWORD_AAD)
        return if (res.isSuccess) {
            val outcome = res.getOrThrow()
            proxyCache = ProxyPasswordCache(
                enc = enc,
                plain = outcome.plaintext,
                decryptFailed = false,
                usedLegacyFallback = outcome.usedLegacyFallback
            )
            if (outcome.usedLegacyFallback) {
                scheduleProxyPasswordReencrypt(enc, outcome.plaintext)
            }
            outcome.plaintext to false
        } else {
            proxyCache = ProxyPasswordCache(
                enc = enc,
                plain = "",
                decryptFailed = true,
                usedLegacyFallback = false
            )
            "" to true
        }
    }

    private fun readFrom(p: Preferences): AppSettings {
        val proxyEnc = p[Keys.proxyPasswordEnc]
        val (proxyPass, decryptFailed) = readProxyPasswordCached(proxyEnc)
        return AppSettings(
            themeMode = runCatching { ThemeMode.valueOf(p[Keys.themeMode] ?: "SYSTEM") }.getOrDefault(ThemeMode.SYSTEM),
            dynamicColor = p[Keys.dynamicColor] ?: true,
            amoledBlack = p[Keys.amoledBlack] ?: false,
            appLanguageTag = p[Keys.appLanguageTag] ?: "",
            vpnOnlyMode = p[Keys.vpnOnlyMode] ?: false,
            encryption = runCatching { EncryptionOption.valueOf(p[Keys.encryption] ?: "PREFER") }.getOrDefault(EncryptionOption.PREFER),
            anonymousMode = p[Keys.anonymousMode] ?: false,
            httpsOnlyTrackers = p[Keys.httpsOnlyTrackers] ?: false,
            biometricLock = p[Keys.biometricLock] ?: false,
            secureScreen = p[Keys.secureScreen] ?: false,
            ipBlocklistName = p[Keys.ipBlocklistName] ?: "",
            ipBlocklistPath = p[Keys.ipBlocklistPath] ?: "",
            proxyKind = runCatching { ProxyOption.valueOf(p[Keys.proxyKind] ?: "NONE") }.getOrDefault(ProxyOption.NONE),
            proxyHost = p[Keys.proxyHost] ?: "",
            proxyPort = p[Keys.proxyPort] ?: 1080,
            proxyUsername = p[Keys.proxyUsername] ?: "",
            proxyPassword = proxyPass,
            hasSavedProxyPassword = !proxyEnc.isNullOrEmpty(),
            proxyPasswordDecryptFailed = decryptFailed,
            proxyPeers = p[Keys.proxyPeers] ?: true,
            proxyTrackers = p[Keys.proxyTrackers] ?: true,
            proxyHostnames = p[Keys.proxyHostnames] ?: true,
            proxyKillSwitch = p[Keys.proxyKillSwitch] ?: true,
            listenPort = p[Keys.listenPort] ?: 0,
            enableDht = p[Keys.enableDht] ?: true,
            enablePex = p[Keys.enablePex] ?: true,
            enableUtp = p[Keys.enableUtp] ?: true,
            enableUpnp = p[Keys.enableUpnp] ?: true,
            enableLsd = p[Keys.enableLsd] ?: true,
            enableWebSeeds = p[Keys.enableWebSeeds] ?: true,
            downloadLimitBps = p[Keys.dlLimitBps] ?: 0L,
            uploadLimitBps = p[Keys.ulLimitBps] ?: 0L,
            maxActiveDownloads = p[Keys.maxActiveDl] ?: 4,
            maxActiveSeeds = p[Keys.maxActiveSeed] ?: 4,
            directPlayRamMb = (p[Keys.directPlayRamMb] ?: 64).coerceIn(16, 512),
            defaultMaxRatio = p[Keys.maxRatio] ?: 0.0,
            defaultMaxSeedMinutes = p[Keys.maxSeedMin] ?: 0L,
            wifiOnly = p[Keys.wifiOnly] ?: false,
            chargingOnly = p[Keys.chargingOnly] ?: false,
            pauseOnLowBattery = p[Keys.pauseLowBat] ?: !isLeanbackDevice,
            startOnBoot = p[Keys.startOnBoot] ?: false,
            autoShutdownWhenDone = p[Keys.autoShutdownWhenDone] ?: false,
            schedulerEnabled = p[Keys.schedulerEnabled] ?: false,
            schedulerStartHour = p[Keys.schedulerStartHour] ?: 23,
            schedulerEndHour = p[Keys.schedulerEndHour] ?: 7,
            schedulerDaysMask = p[Keys.schedulerDaysMask] ?: 0b1111111,
            schedulerAltDlKbps = p[Keys.schedulerAltDlKbps] ?: 512L,
            schedulerAltUlKbps = p[Keys.schedulerAltUlKbps] ?: 128L,
            customSaveDir = p[Keys.customSaveDir] ?: "",
            safExportTreeUri = p[Keys.safExportTreeUri] ?: "",
            webUiEnabled = p[Keys.webUiEnabled] ?: false,
            webUiPort = p[Keys.webUiPort] ?: 8080,
            webUiUsername = p[Keys.webUiUsername] ?: "admin",
            webUiPasswordHash = p[Keys.webUiPasswordHash] ?: "",
            webUiUseTls = p[Keys.webUiUseTls] ?: true,
            webUiBindLanOnly = p[Keys.webUiBindLanOnly] ?: true
        )
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map(::readFrom)

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val current = readFrom(p)
            val next = transform(current)
            p[Keys.themeMode] = next.themeMode.name
            p[Keys.dynamicColor] = next.dynamicColor
            p[Keys.amoledBlack] = next.amoledBlack
            p[Keys.appLanguageTag] = next.appLanguageTag
            p[Keys.vpnOnlyMode] = next.vpnOnlyMode
            p[Keys.encryption] = next.encryption.name
            p[Keys.anonymousMode] = next.anonymousMode
            p[Keys.httpsOnlyTrackers] = next.httpsOnlyTrackers
            p[Keys.biometricLock] = next.biometricLock
            p[Keys.secureScreen] = next.secureScreen
            p[Keys.ipBlocklistName] = next.ipBlocklistName
            p[Keys.ipBlocklistPath] = next.ipBlocklistPath
            p[Keys.proxyKind] = next.proxyKind.name
            p[Keys.proxyHost] = next.proxyHost
            p[Keys.proxyPort] = next.proxyPort
            p[Keys.proxyUsername] = next.proxyUsername
            // Only re-encrypt/remove proxy password when intentionally changed (never wipe on transient decrypt error).
            if (next.proxyPassword != current.proxyPassword) {
                if (next.proxyPassword.isEmpty()) {
                    if (!next.hasSavedProxyPassword) {
                        p.remove(Keys.proxyPasswordEnc)
                        proxyCache = null
                    }
                } else {
                    val enc = KeystoreCrypto.encryptResult(next.proxyPassword, aad = PROXY_PASSWORD_AAD).getOrThrow()
                    p[Keys.proxyPasswordEnc] = enc
                    proxyCache = ProxyPasswordCache(enc, next.proxyPassword, decryptFailed = false, usedLegacyFallback = false)
                }
            } else if (!next.hasSavedProxyPassword && current.hasSavedProxyPassword) {
                p.remove(Keys.proxyPasswordEnc)
                proxyCache = null
            } else {
                val cached = proxyCache
                val existingEnc = p[Keys.proxyPasswordEnc]
                if (cached != null && cached.usedLegacyFallback && cached.enc == existingEnc && cached.plain.isNotEmpty()) {
                    runCatching {
                        val enc = KeystoreCrypto.encryptResult(cached.plain, aad = PROXY_PASSWORD_AAD).getOrThrow()
                        p[Keys.proxyPasswordEnc] = enc
                        proxyCache = ProxyPasswordCache(enc, cached.plain, decryptFailed = false, usedLegacyFallback = false)
                    }
                }
            }
            p[Keys.proxyPeers] = next.proxyPeers
            p[Keys.proxyTrackers] = next.proxyTrackers
            p[Keys.proxyHostnames] = next.proxyHostnames
            p[Keys.proxyKillSwitch] = next.proxyKillSwitch
            p[Keys.listenPort] = next.listenPort
            p[Keys.enableDht] = next.enableDht
            p[Keys.enablePex] = next.enablePex
            p[Keys.enableUtp] = next.enableUtp
            p[Keys.enableUpnp] = next.enableUpnp
            p[Keys.enableLsd] = next.enableLsd
            p[Keys.enableWebSeeds] = next.enableWebSeeds
            p[Keys.dlLimitBps] = next.downloadLimitBps
            p[Keys.ulLimitBps] = next.uploadLimitBps
            p[Keys.maxActiveDl] = next.maxActiveDownloads
            p[Keys.maxActiveSeed] = next.maxActiveSeeds
            p[Keys.directPlayRamMb] = next.directPlayRamMb
            p[Keys.maxRatio] = next.defaultMaxRatio
            p[Keys.maxSeedMin] = next.defaultMaxSeedMinutes
            p[Keys.wifiOnly] = next.wifiOnly
            p[Keys.chargingOnly] = next.chargingOnly
            p[Keys.pauseLowBat] = next.pauseOnLowBattery
            p[Keys.startOnBoot] = next.startOnBoot
            p[Keys.autoShutdownWhenDone] = next.autoShutdownWhenDone
            p[Keys.schedulerEnabled] = next.schedulerEnabled
            p[Keys.schedulerStartHour] = next.schedulerStartHour
            p[Keys.schedulerEndHour] = next.schedulerEndHour
            p[Keys.schedulerDaysMask] = next.schedulerDaysMask
            p[Keys.schedulerAltDlKbps] = next.schedulerAltDlKbps
            p[Keys.schedulerAltUlKbps] = next.schedulerAltUlKbps
            val safeCustomDir = next.customSaveDir.trim().let { dir ->
                if (dir.isNotEmpty() && dev.drift.torrent.platform.StorageHelper.isInternalAppPrivatePath(context, dir)) {
                    current.customSaveDir
                } else {
                    dir
                }
            }
            p[Keys.customSaveDir] = safeCustomDir
            p[Keys.safExportTreeUri] = next.safExportTreeUri
            p[Keys.webUiEnabled] = next.webUiEnabled
            p[Keys.webUiPort] = next.webUiPort
            p[Keys.webUiUsername] = next.webUiUsername
            p[Keys.webUiPasswordHash] = next.webUiPasswordHash
            p[Keys.webUiUseTls] = next.webUiUseTls
            p[Keys.webUiBindLanOnly] = next.webUiBindLanOnly
        }
    }

    companion object {
        private const val PROXY_PASSWORD_AAD = "proxy_password"
    }
}
