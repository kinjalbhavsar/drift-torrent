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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "drift_settings")

enum class ThemeMode { SYSTEM, DARK, LIGHT }
enum class EncryptionOption { OFF, PREFER, REQUIRE }
enum class ProxyOption { NONE, SOCKS5, HTTP_CONNECT }

data class AppSettings(
    // Appearance
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val amoledBlack: Boolean = false,
    // Privacy & Security
    val vpnOnlyMode: Boolean = false,
    val encryption: EncryptionOption = EncryptionOption.PREFER,
    val anonymousMode: Boolean = false,
    val httpsOnlyTrackers: Boolean = false,
    val biometricLock: Boolean = false,
    val secureScreen: Boolean = false,
    val ipBlocklistName: String = "",
    // Proxy
    val proxyKind: ProxyOption = ProxyOption.NONE,
    val proxyHost: String = "",
    val proxyPort: Int = 1080,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val proxyPeers: Boolean = true,
    val proxyTrackers: Boolean = true,
    val proxyHostnames: Boolean = true,
    // Network & Queue
    val listenPort: Int = 0,
    val enableDht: Boolean = true,
    val enablePex: Boolean = true,
    val downloadLimitBps: Long = 0L,
    val uploadLimitBps: Long = 0L,
    val maxActiveDownloads: Int = 4,
    val maxActiveSeeds: Int = 4,
    // Seeding & Power
    val defaultMaxRatio: Double = 0.0,
    val defaultMaxSeedMinutes: Long = 0L,
    val wifiOnly: Boolean = false,
    val chargingOnly: Boolean = false,
    val pauseOnLowBattery: Boolean = true,
    // Storage
    val customSaveDir: String = "",
    val safExportTreeUri: String = "",
    // LAN WebUI (disabled by default)
    val webUiEnabled: Boolean = false,
    val webUiPort: Int = 8080,
    val webUiUsername: String = "admin",
    val webUiPasswordHash: String = ""
)

class SettingsRepository(private val context: Context) {
    private object Keys {
        val themeMode = stringPreferencesKey("theme_mode")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val amoledBlack = booleanPreferencesKey("amoled_black")
        val vpnOnlyMode = booleanPreferencesKey("vpn_only_mode")
        val encryption = stringPreferencesKey("encryption")
        val anonymousMode = booleanPreferencesKey("anonymous_mode")
        val httpsOnlyTrackers = booleanPreferencesKey("https_only_trackers")
        val biometricLock = booleanPreferencesKey("biometric_lock")
        val secureScreen = booleanPreferencesKey("secure_screen")
        val ipBlocklistName = stringPreferencesKey("ip_blocklist_name")
        val proxyKind = stringPreferencesKey("proxy_kind")
        val proxyHost = stringPreferencesKey("proxy_host")
        val proxyPort = intPreferencesKey("proxy_port")
        val proxyUsername = stringPreferencesKey("proxy_username")
        val proxyPasswordEnc = stringPreferencesKey("proxy_password_enc")
        val proxyPeers = booleanPreferencesKey("proxy_peers")
        val proxyTrackers = booleanPreferencesKey("proxy_trackers")
        val proxyHostnames = booleanPreferencesKey("proxy_hostnames")
        val listenPort = intPreferencesKey("listen_port")
        val enableDht = booleanPreferencesKey("enable_dht")
        val enablePex = booleanPreferencesKey("enable_pex")
        val dlLimitBps = longPreferencesKey("dl_limit_bps")
        val ulLimitBps = longPreferencesKey("ul_limit_bps")
        val maxActiveDl = intPreferencesKey("max_active_dl")
        val maxActiveSeed = intPreferencesKey("max_active_seed")
        val maxRatio = doublePreferencesKey("default_max_ratio")
        val maxSeedMin = longPreferencesKey("default_max_seed_min")
        val wifiOnly = booleanPreferencesKey("wifi_only")
        val chargingOnly = booleanPreferencesKey("charging_only")
        val pauseLowBat = booleanPreferencesKey("pause_low_battery")
        val customSaveDir = stringPreferencesKey("custom_save_dir")
        val safExportTreeUri = stringPreferencesKey("saf_export_tree_uri")
        val webUiEnabled = booleanPreferencesKey("webui_enabled")
        val webUiPort = intPreferencesKey("webui_port")
        val webUiUsername = stringPreferencesKey("webui_username")
        val webUiPasswordHash = stringPreferencesKey("webui_password_hash")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            themeMode = runCatching { ThemeMode.valueOf(p[Keys.themeMode] ?: "SYSTEM") }.getOrDefault(ThemeMode.SYSTEM),
            dynamicColor = p[Keys.dynamicColor] ?: true,
            amoledBlack = p[Keys.amoledBlack] ?: false,
            vpnOnlyMode = p[Keys.vpnOnlyMode] ?: false,
            encryption = runCatching { EncryptionOption.valueOf(p[Keys.encryption] ?: "PREFER") }.getOrDefault(EncryptionOption.PREFER),
            anonymousMode = p[Keys.anonymousMode] ?: false,
            httpsOnlyTrackers = p[Keys.httpsOnlyTrackers] ?: false,
            biometricLock = p[Keys.biometricLock] ?: false,
            secureScreen = p[Keys.secureScreen] ?: false,
            ipBlocklistName = p[Keys.ipBlocklistName] ?: "",
            proxyKind = runCatching { ProxyOption.valueOf(p[Keys.proxyKind] ?: "NONE") }.getOrDefault(ProxyOption.NONE),
            proxyHost = p[Keys.proxyHost] ?: "",
            proxyPort = p[Keys.proxyPort] ?: 1080,
            proxyUsername = p[Keys.proxyUsername] ?: "",
            proxyPassword = p[Keys.proxyPasswordEnc]?.let { KeystoreCrypto.decrypt(it) } ?: "",
            proxyPeers = p[Keys.proxyPeers] ?: true,
            proxyTrackers = p[Keys.proxyTrackers] ?: true,
            proxyHostnames = p[Keys.proxyHostnames] ?: true,
            listenPort = p[Keys.listenPort] ?: 0,
            enableDht = p[Keys.enableDht] ?: true,
            enablePex = p[Keys.enablePex] ?: true,
            downloadLimitBps = p[Keys.dlLimitBps] ?: 0L,
            uploadLimitBps = p[Keys.ulLimitBps] ?: 0L,
            maxActiveDownloads = p[Keys.maxActiveDl] ?: 4,
            maxActiveSeeds = p[Keys.maxActiveSeed] ?: 4,
            defaultMaxRatio = p[Keys.maxRatio] ?: 0.0,
            defaultMaxSeedMinutes = p[Keys.maxSeedMin] ?: 0L,
            wifiOnly = p[Keys.wifiOnly] ?: false,
            chargingOnly = p[Keys.chargingOnly] ?: false,
            pauseOnLowBattery = p[Keys.pauseLowBat] ?: true,
            customSaveDir = p[Keys.customSaveDir] ?: "",
            safExportTreeUri = p[Keys.safExportTreeUri] ?: "",
            webUiEnabled = p[Keys.webUiEnabled] ?: false,
            webUiPort = p[Keys.webUiPort] ?: 8080,
            webUiUsername = p[Keys.webUiUsername] ?: "admin",
            webUiPasswordHash = p[Keys.webUiPasswordHash] ?: ""
        )
    }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val current = AppSettings(
                themeMode = runCatching { ThemeMode.valueOf(p[Keys.themeMode] ?: "SYSTEM") }.getOrDefault(ThemeMode.SYSTEM),
                dynamicColor = p[Keys.dynamicColor] ?: true,
                amoledBlack = p[Keys.amoledBlack] ?: false,
                vpnOnlyMode = p[Keys.vpnOnlyMode] ?: false,
                encryption = runCatching { EncryptionOption.valueOf(p[Keys.encryption] ?: "PREFER") }.getOrDefault(EncryptionOption.PREFER),
                anonymousMode = p[Keys.anonymousMode] ?: false,
                httpsOnlyTrackers = p[Keys.httpsOnlyTrackers] ?: false,
                biometricLock = p[Keys.biometricLock] ?: false,
                secureScreen = p[Keys.secureScreen] ?: false,
                ipBlocklistName = p[Keys.ipBlocklistName] ?: "",
                proxyKind = runCatching { ProxyOption.valueOf(p[Keys.proxyKind] ?: "NONE") }.getOrDefault(ProxyOption.NONE),
                proxyHost = p[Keys.proxyHost] ?: "",
                proxyPort = p[Keys.proxyPort] ?: 1080,
                proxyUsername = p[Keys.proxyUsername] ?: "",
                proxyPassword = p[Keys.proxyPasswordEnc]?.let { KeystoreCrypto.decrypt(it) } ?: "",
                proxyPeers = p[Keys.proxyPeers] ?: true,
                proxyTrackers = p[Keys.proxyTrackers] ?: true,
                proxyHostnames = p[Keys.proxyHostnames] ?: true,
                listenPort = p[Keys.listenPort] ?: 0,
                enableDht = p[Keys.enableDht] ?: true,
                enablePex = p[Keys.enablePex] ?: true,
                downloadLimitBps = p[Keys.dlLimitBps] ?: 0L,
                uploadLimitBps = p[Keys.ulLimitBps] ?: 0L,
                maxActiveDownloads = p[Keys.maxActiveDl] ?: 4,
                maxActiveSeeds = p[Keys.maxActiveSeed] ?: 4,
                defaultMaxRatio = p[Keys.maxRatio] ?: 0.0,
                defaultMaxSeedMinutes = p[Keys.maxSeedMin] ?: 0L,
                wifiOnly = p[Keys.wifiOnly] ?: false,
                chargingOnly = p[Keys.chargingOnly] ?: false,
                pauseOnLowBattery = p[Keys.pauseLowBat] ?: true,
                customSaveDir = p[Keys.customSaveDir] ?: "",
                safExportTreeUri = p[Keys.safExportTreeUri] ?: "",
                webUiEnabled = p[Keys.webUiEnabled] ?: false,
                webUiPort = p[Keys.webUiPort] ?: 8080,
                webUiUsername = p[Keys.webUiUsername] ?: "admin",
                webUiPasswordHash = p[Keys.webUiPasswordHash] ?: ""
            )
            val next = transform(current)
            p[Keys.themeMode] = next.themeMode.name
            p[Keys.dynamicColor] = next.dynamicColor
            p[Keys.amoledBlack] = next.amoledBlack
            p[Keys.vpnOnlyMode] = next.vpnOnlyMode
            p[Keys.encryption] = next.encryption.name
            p[Keys.anonymousMode] = next.anonymousMode
            p[Keys.httpsOnlyTrackers] = next.httpsOnlyTrackers
            p[Keys.biometricLock] = next.biometricLock
            p[Keys.secureScreen] = next.secureScreen
            p[Keys.ipBlocklistName] = next.ipBlocklistName
            p[Keys.proxyKind] = next.proxyKind.name
            p[Keys.proxyHost] = next.proxyHost
            p[Keys.proxyPort] = next.proxyPort
            p[Keys.proxyUsername] = next.proxyUsername
            p[Keys.proxyPasswordEnc] = KeystoreCrypto.encrypt(next.proxyPassword)
            p[Keys.proxyPeers] = next.proxyPeers
            p[Keys.proxyTrackers] = next.proxyTrackers
            p[Keys.proxyHostnames] = next.proxyHostnames
            p[Keys.listenPort] = next.listenPort
            p[Keys.enableDht] = next.enableDht
            p[Keys.enablePex] = next.enablePex
            p[Keys.dlLimitBps] = next.downloadLimitBps
            p[Keys.ulLimitBps] = next.uploadLimitBps
            p[Keys.maxActiveDl] = next.maxActiveDownloads
            p[Keys.maxActiveSeed] = next.maxActiveSeeds
            p[Keys.maxRatio] = next.defaultMaxRatio
            p[Keys.maxSeedMin] = next.defaultMaxSeedMinutes
            p[Keys.wifiOnly] = next.wifiOnly
            p[Keys.chargingOnly] = next.chargingOnly
            p[Keys.pauseLowBat] = next.pauseOnLowBattery
            p[Keys.customSaveDir] = next.customSaveDir
            p[Keys.safExportTreeUri] = next.safExportTreeUri
            p[Keys.webUiEnabled] = next.webUiEnabled
            p[Keys.webUiPort] = next.webUiPort
            p[Keys.webUiUsername] = next.webUiUsername
            p[Keys.webUiPasswordHash] = next.webUiPasswordHash
        }
    }
}
