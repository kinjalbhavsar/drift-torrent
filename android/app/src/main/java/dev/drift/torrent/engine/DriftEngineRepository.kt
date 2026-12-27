package dev.drift.torrent.engine

import android.content.Context
import dev.drift.torrent.BuildConfig
import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.NetworkState
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.platform.TransferCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates the native Rust engine lifecycle, reactive VPN/power constraints,
 * adaptive foreground/background polling, and completed-file SAF/MediaStore export.
 */
class DriftEngineRepository(
    private val context: Context,
    val engine: EngineClient,
    private val settingsFlow: kotlinx.coroutines.flow.Flow<AppSettings>,
    private val networkGuard: NetworkGuard
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _snapshot = MutableStateFlow(SessionSnapshotUi())
    val snapshot: StateFlow<SessionSnapshotUi> = _snapshot.asStateFlow()

    private val _webUiStatus = MutableStateFlow(WebUiStatusUi())
    val webUiStatus: StateFlow<WebUiStatusUi> = _webUiStatus.asStateFlow()

    private val _networkState = MutableStateFlow(networkGuard.state.value)
    val networkState: StateFlow<NetworkState> = _networkState.asStateFlow()

    private val inForeground = AtomicBoolean(true)
    private val seenCompleted = mutableSetOf<String>()
    @Volatile
    private var latestSettings = AppSettings()

    init {
        val defaultSave = StorageHelper.defaultDownloadDir(context).absolutePath
        val stateDir = StorageHelper.engineStateDir(context).absolutePath

        scope.launch {
            settingsFlow.collect { s ->
                latestSettings = s
                runCatching { engine.applySettings(s, defaultSave, stateDir) }
                enforceConstraints(s, _networkState.value)
            }
        }

        networkGuard.start { net ->
            _networkState.value = net
            scope.launch { enforceConstraints(latestSettings, net) }
        }

        scope.launch {
            // Restore WebUI only if explicitly enabled and password hash exists.
            val initial = settingsFlow.first()
            if (initial.webUiEnabled && initial.webUiPasswordHash.isNotBlank()) {
                runCatching {
                    val st = engine.configureWebUi(true, initial.webUiPort, initial.webUiUsername, initial.webUiPasswordHash)
                    _webUiStatus.value = st
                }
            }
        }

        scope.launch {
            while (isActive) {
                refreshNow()
                val active = _snapshot.value.torrents.any { it.state.isActive } || _webUiStatus.value.running
                val delayMs = when {
                    inForeground.get() -> 1_000L
                    active -> 5_000L
                    else -> 15_000L
                }
                delay(delayMs)
            }
        }
    }

    fun setForeground(foreground: Boolean) {
        inForeground.set(foreground)
        if (foreground) {
            scope.launch { refreshNow() }
        }
    }

    fun requestImmediateRefresh() {
        scope.launch { refreshNow() }
    }

    private suspend fun enforceConstraints(s: AppSettings, net: NetworkState) {
        val shouldVpnBlock = s.vpnOnlyMode && !net.isVpnActive
        runCatching { engine.setVpnBlocked(shouldVpnBlock) }

        val powerBlocked = (s.wifiOnly && !net.isUnmetered) ||
            (s.chargingOnly && !net.isCharging) ||
            (s.pauseOnLowBattery && net.batteryPercent < 15 && !net.isCharging)
        if (powerBlocked) {
            runCatching { engine.pauseAll() }
        }
    }

    private suspend fun refreshNow() {
        val snap = runCatching { engine.snapshot() }.getOrNull() ?: return
        _snapshot.value = snap
        val wStatus = runCatching { engine.webUiStatus() }.getOrDefault(WebUiStatusUi())
        _webUiStatus.value = wStatus

        val activeTorrents = snap.torrents.filter { it.state.isActive }
        if (activeTorrents.isNotEmpty() || wStatus.running) {
            val remaining = activeTorrents.sumOf { (it.totalBytes - it.completedBytes).coerceAtLeast(0L) }
            TransferCoordinator.ensureBackgroundActive(
                context = context,
                estimatedRemainingBytes = remaining,
                wifiOnly = latestSettings.wifiOnly,
                webUiRunning = wStatus.running
            )
        } else {
            TransferCoordinator.stopBackgroundIfIdle(context)
        }

        // Auto-export newly completed torrents if SAF export tree is configured (Play flavor friendly).
        val safUriStr = latestSettings.safExportTreeUri
        if (safUriStr.isNotBlank() && !BuildConfig.IS_FOSS) {
            val safUri = android.net.Uri.parse(safUriStr)
            snap.torrents
                .filter { it.progress >= 0.9999f && it.infoHash !in seenCompleted }
                .forEach { t ->
                    seenCompleted.add(t.infoHash)
                    val detail = runCatching { engine.torrentDetail(t.infoHash) }.getOrNull()
                    detail?.files?.filter { it.progress >= 0.9999f }?.forEach { f ->
                        val local = File(t.saveDir, f.path)
                        StorageHelper.exportToSafTree(context, safUri, local)
                    }
                }
        }
    }

    suspend fun configureWebUi(
        enabled: Boolean,
        port: Int,
        username: String,
        passwordHash: String
    ): WebUiStatusUi = withContext(Dispatchers.IO) {
        val st = engine.configureWebUi(enabled, port, username, passwordHash)
        _webUiStatus.value = st
        st
    }

    suspend fun pauseAll() = withContext(Dispatchers.IO) {
        runCatching { engine.pauseAll() }
        refreshNow()
    }

    suspend fun resumeAll() = withContext(Dispatchers.IO) {
        runCatching { engine.resumeAll() }
        refreshNow()
    }

    fun pauseAllAsync() {
        scope.launch { pauseAll() }
    }

    fun shutdown() {
        networkGuard.stop()
        runCatching { engine.shutdown() }
    }

    companion object {
        fun localIpv4Address(): String? {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            return addr.hostAddress
                        }
                    }
                }
                null
            }.getOrNull()
        }
    }
}
