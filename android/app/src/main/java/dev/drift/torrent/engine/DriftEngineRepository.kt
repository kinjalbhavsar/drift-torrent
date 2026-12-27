package dev.drift.torrent.engine

import android.content.Context
import android.net.Uri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.drift.torrent.BuildConfig
import dev.drift.torrent.R
import dev.drift.torrent.data.db.DriftDatabase
import dev.drift.torrent.data.db.ExportedTorrentEntity
import dev.drift.torrent.data.db.TransferLogEntity
import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.platform.BootReceiver
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.NetworkState
import dev.drift.torrent.platform.NotificationChannels
import dev.drift.torrent.platform.SchedulerManager
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.platform.TransferCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates zero-leak async native engine startup, reactive VPN/power/schedule constraints,
 * ProcessLifecycleOwner polling, completion/VPN/error alert notifications, auto-shutdown,
 * persisted SAF subtree export (async per hash), and monotonic session event log sync.
 */
class DriftEngineRepository(
    private val context: Context,
    private val settingsFlow: Flow<AppSettings>,
    private val networkGuard: NetworkGuard,
    private val database: DriftDatabase,
    private val engineDeferred: CompletableDeferred<EngineClient>,
    private val engineFactory: (AppSettings, Boolean, Boolean, String, String) -> EngineClient
) {
    val engine: EngineClient = DeferredEngineClient(
        deferred = engineDeferred,
        onEnsureStarted = { ensureStarted() }
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private val stateSyncMutex = Mutex()
    private val exportJobs = ConcurrentHashMap<String, Job>()
    private val startInitiated = AtomicBoolean(false)

    private val _snapshot = MutableStateFlow(SessionSnapshotUi())
    val snapshot: StateFlow<SessionSnapshotUi> = _snapshot.asStateFlow()

    private val _webUiStatus = MutableStateFlow(WebUiStatusUi())
    val webUiStatus: StateFlow<WebUiStatusUi> = _webUiStatus.asStateFlow()

    private val _networkState = MutableStateFlow(networkGuard.state.value)
    val networkState: StateFlow<NetworkState> = _networkState.asStateFlow()

    private val _usingAltLimits = MutableStateFlow(false)
    val usingAltLimits: StateFlow<Boolean> = _usingAltLimits.asStateFlow()

    private val _engineInitError = MutableStateFlow<String?>(null)
    val engineInitError: StateFlow<String?> = _engineInitError.asStateFlow()

    private val inForeground = AtomicBoolean(false)
    private val notifiedCompleted = mutableSetOf<String>()
    private val notifiedErrors = mutableSetOf<String>()
    @Volatile
    private var lastVpnBlocked = false
    @Volatile
    private var lastLanDiscoveryBlocked: Boolean? = null
    @Volatile
    private var lastAppliedEffectiveKey: EffectiveSettingsKey? = null
    @Volatile
    private var lastBootEnabled: Boolean? = null
    @Volatile
    private var lastWebUiBindIp: String? = null
    @Volatile
    private var backgroundStartAlerted = false
    private var lastLogId = 0L
    private var sawActiveDownload = false
    @Volatile
    private var latestSettings = AppSettings()

    val defaultSaveDir: String = StorageHelper.defaultDownloadDirPath(context)
    val engineStateDir: String = StorageHelper.engineStateDirPath(context)

    private data class EffectiveSettingsKey(
        val settings: AppSettings,
        val defaultSave: String,
        val stateDir: String,
        val dlBps: Long,
        val ulBps: Long,
        val usingAlt: Boolean
    )

    private val processObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = setForeground(true)
        override fun onStop(owner: LifecycleOwner) = setForeground(false)
    }

    init {
        scope.launch(Dispatchers.Main) {
            runCatching { ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver) }
        }
    }

    fun isStarted(): Boolean = startInitiated.get()

    /**
     * Lazy, idempotent zero-leak engine startup: registers NetworkGuard and resolves DataStore
     * off the main thread BEFORE invoking `engineFactory` so VPN drops during startup are never missed.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun ensureStarted() {
        if (!startInitiated.compareAndSet(false, true)) return
        scope.launch {
            File(defaultSaveDir).mkdirs()
            File(engineStateDir).mkdirs()

            val initialSettings = settingsFlow.first()
            latestSettings = initialSettings
            syncBootReceiver(initialSettings.startOnBoot)

            // Register NetworkGuard BEFORE engineFactory so transitions during native init are captured.
            networkGuard.start { net ->
                _networkState.value = net
                if (engineDeferred.isCompleted) {
                    val ready = runCatching { engineDeferred.getCompleted() }.getOrNull() ?: return@start
                    scope.launch {
                        stateSyncMutex.withLock {
                            enforceConstraintsLocked(ready, latestSettings, _networkState.value)
                        }
                        if (_webUiStatus.value.running && latestSettings.webUiBindLanOnly &&
                            latestSettings.webUiPasswordHash.isNotBlank()
                        ) {
                            val nextIp = localIpv4Address()
                            if (nextIp != null && nextIp != lastWebUiBindIp) {
                                runCatching {
                                    configureWebUi(
                                        enabled = true,
                                        port = latestSettings.webUiPort,
                                        username = latestSettings.webUiUsername,
                                        passwordHash = latestSettings.webUiPasswordHash,
                                        useTls = latestSettings.webUiUseTls,
                                        bindLanOnly = true
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val initialNet = networkGuard.refreshAndGet()
            _networkState.value = initialNet
            val initialVpnBlocked = NetworkGuard.evaluateVpnBlocked(initialSettings.vpnOnlyMode, initialNet)
            val initialLanBlocked = initialSettings.vpnOnlyMode || initialNet.isVpnActive
            lastVpnBlocked = initialVpnBlocked
            lastLanDiscoveryBlocked = initialLanBlocked

            val realEngine = runCatching {
                engineFactory(initialSettings, initialVpnBlocked, initialLanBlocked, defaultSaveDir, engineStateDir)
            }.getOrElse { err ->
                _engineInitError.value = err.message ?: "Engine initialization failed"
                engineDeferred.completeExceptionally(err)
                return@launch
            }
            _engineInitError.value = null
            engineDeferred.complete(realEngine)

            // Re-enforce constraints immediately to catch any network transition that occurred during native init.
            stateSyncMutex.withLock {
                enforceConstraintsLocked(realEngine, latestSettings, _networkState.value)
            }

            // Seed known completed hashes so restarts don't spam completion alerts.
            realEngine.snapshot().torrents.forEach { t ->
                if (t.progress >= 0.9999f) notifiedCompleted.add(t.infoHash)
            }

            if (initialSettings.webUiEnabled && initialSettings.webUiPasswordHash.isNotBlank()) {
                val bindAddr = resolveBindAddr(initialSettings)
                runCatching {
                    val st = realEngine.configureWebUi(
                        enabled = true,
                        bindAddr = bindAddr,
                        port = initialSettings.webUiPort,
                        username = initialSettings.webUiUsername,
                        passwordHash = initialSettings.webUiPasswordHash,
                        useTls = initialSettings.webUiUseTls
                    )
                    if (st.running) lastWebUiBindIp = bindAddr
                    _webUiStatus.value = st
                }
            }

            launch {
                settingsFlow.collect { s ->
                    latestSettings = s
                    syncBootReceiver(s.startOnBoot)
                    stateSyncMutex.withLock {
                        applyEffectiveSettingsLocked(realEngine, s, defaultSaveDir, engineStateDir)
                        enforceConstraintsLocked(realEngine, s, _networkState.value)
                    }
                }
            }

            while (isActive) {
                refreshNow(realEngine, defaultSaveDir, engineStateDir)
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

    private fun syncBootReceiver(enabled: Boolean) {
        if (lastBootEnabled == enabled) return
        lastBootEnabled = enabled
        BootReceiver.setEnabled(context, enabled)
    }

    private fun resolveBindAddr(s: AppSettings): String =
        if (s.webUiBindLanOnly) {
            localIpv4Address() ?: "127.0.0.1"
        } else {
            "0.0.0.0"
        }

    private fun applyLanDiscoveryGateLocked(eng: EngineClient, s: AppSettings, net: NetworkState) {
        val blockLan = s.vpnOnlyMode || net.isVpnActive
        if (lastLanDiscoveryBlocked == blockLan) return
        lastLanDiscoveryBlocked = blockLan
        runCatching { eng.setLanDiscoveryBlocked(blockLan) }
    }

    private fun applyEffectiveSettingsLocked(
        eng: EngineClient,
        s: AppSettings,
        defaultSave: String,
        stateDir: String
    ) {
        val eff = SchedulerManager.computeLimits(
            enabled = s.schedulerEnabled,
            normalDlBps = s.downloadLimitBps,
            normalUlBps = s.uploadLimitBps,
            altDlKbps = s.schedulerAltDlKbps,
            altUlKbps = s.schedulerAltUlKbps,
            startHour = s.schedulerStartHour,
            endHour = s.schedulerEndHour,
            daysMask = s.schedulerDaysMask
        )
        _usingAltLimits.value = eff.usingAltLimits
        val key = EffectiveSettingsKey(s, defaultSave, stateDir, eff.downloadBps, eff.uploadBps, eff.usingAltLimits)
        if (lastAppliedEffectiveKey == key) return
        lastAppliedEffectiveKey = key
        runCatching {
            eng.applySettings(s, defaultSave, stateDir, eff.downloadBps, eff.uploadBps)
        }
    }

    suspend fun awaitReady(): EngineClient? {
        if (!isStarted()) return null
        return runCatching { engineDeferred.await() }.getOrNull()
    }

    fun setForeground(foreground: Boolean) {
        inForeground.set(foreground)
        if (foreground) {
            ensureStarted()
            requestImmediateRefresh()
        }
    }

    fun requestImmediateRefresh() {
        if (!isStarted()) return
        scope.launch { refreshNowOnce() }
    }

    suspend fun refreshNowOnce() {
        if (!isStarted()) return
        val eng = awaitReady() ?: return
        refreshNow(eng, defaultSaveDir, engineStateDir)
    }

    private fun enforceConstraintsLocked(eng: EngineClient, s: AppSettings, net: NetworkState) {
        applyLanDiscoveryGateLocked(eng, s, net)
        val shouldVpnBlock = NetworkGuard.evaluateVpnBlocked(s.vpnOnlyMode, net)
        runCatching { eng.setVpnBlocked(shouldVpnBlock) }
        if (shouldVpnBlock && !lastVpnBlocked) {
            NotificationChannels.postAlert(
                context,
                context.getString(R.string.alert_vpn_disconnected),
                "Kill switch active — all peers disconnected"
            )
        }
        lastVpnBlocked = shouldVpnBlock

        val powerBlocked = NetworkGuard.evaluatePowerBlocked(
            wifiOnly = s.wifiOnly,
            chargingOnly = s.chargingOnly,
            pauseOnLowBattery = s.pauseOnLowBattery,
            net = net
        )
        runCatching { eng.setConstraintPaused(powerBlocked) }
    }

    private suspend fun refreshNow(eng: EngineClient, defaultSave: String, stateDir: String) =
        refreshMutex.withLock {
            stateSyncMutex.withLock {
                applyEffectiveSettingsLocked(eng, latestSettings, defaultSave, stateDir)
                enforceConstraintsLocked(eng, latestSettings, _networkState.value)
            }
            val snap = runCatching { eng.snapshot() }.getOrNull() ?: return@withLock
            _snapshot.value = snap
            val wStatus = runCatching { eng.webUiStatus() }.getOrDefault(WebUiStatusUi())
            _webUiStatus.value = wStatus

            val activeTorrents = snap.torrents.filter { it.state.isActive }
            val vpnBlocked = snap.torrents.any { it.state == TorrentStatus.BLOCKED_BY_VPN }
            if (activeTorrents.any { it.state == TorrentStatus.DOWNLOADING }) {
                sawActiveDownload = true
            }

            if (activeTorrents.isNotEmpty() || wStatus.running || vpnBlocked) {
                val remaining = activeTorrents.sumOf { (it.totalBytes - it.completedBytes).coerceAtLeast(0L) }
                val started = TransferCoordinator.ensureBackgroundActive(
                    context = context,
                    estimatedRemainingBytes = remaining,
                    wifiOnly = latestSettings.wifiOnly,
                    webUiRunning = wStatus.running
                )
                if (started) {
                    backgroundStartAlerted = false
                } else if (!backgroundStartAlerted) {
                    backgroundStartAlerted = true
                    NotificationChannels.postAlert(
                        context,
                        context.getString(R.string.app_name),
                        "Background transfer service could not start — keep Drift open to continue"
                    )
                }
            } else {
                backgroundStartAlerted = false
                TransferCoordinator.stopBackgroundIfIdle(context)
                if (sawActiveDownload && latestSettings.autoShutdownWhenDone && snap.torrents.none { it.state == TorrentStatus.QUEUED }) {
                    sawActiveDownload = false
                    runCatching { eng.pauseAll() }
                }
            }

            // Sync Rust event logs into Room transfer_logs using monotonic id (never drops same-second entries).
            runCatching {
                val rustLogs = eng.recentLogs()
                val newLogs = rustLogs.filter { it.id > lastLogId }.sortedBy { it.id }
                if (newLogs.isNotEmpty()) {
                    val dao = database.transferLogDao()
                    newLogs.forEach { l ->
                        dao.insert(
                            TransferLogEntity(
                                timestampEpochMs = l.timestampEpochSecs * 1000L,
                                level = l.level,
                                message = "[${l.category}] ${l.message}"
                            )
                        )
                        if (l.id > lastLogId) {
                            lastLogId = l.id
                        }
                    }
                    dao.trim()
                }
            }

            // Alerts for newly completed or errored torrents + non-blocking async SAF subtree export.
            val safUriStr = latestSettings.safExportTreeUri
            val exportDao = database.exportedTorrentDao()
            snap.torrents.forEach { t ->
                if (t.state == TorrentStatus.ERROR && t.infoHash !in notifiedErrors) {
                    notifiedErrors.add(t.infoHash)
                    NotificationChannels.postAlert(
                        context,
                        context.getString(R.string.alert_transfer_error),
                        "${t.name}: ${t.errorMessage ?: "Unknown error"}"
                    )
                }
                if (t.progress >= 0.9999f && t.totalBytes > 0L) {
                    if (t.infoHash !in notifiedCompleted) {
                        notifiedCompleted.add(t.infoHash)
                        NotificationChannels.postAlert(
                            context,
                            context.getString(R.string.alert_download_complete),
                            t.name
                        )
                    }
                    if (safUriStr.isNotBlank() && !BuildConfig.IS_FOSS && !exportJobs.containsKey(t.infoHash)) {
                        lateinit var job: Job
                        job = scope.launch(start = CoroutineStart.LAZY) {
                            try {
                                if (exportDao.exists(t.infoHash, safUriStr)) return@launch
                                val safUri = Uri.parse(safUriStr)
                                val baseDir = File(t.saveDir)
                                val detail = runCatching { eng.torrentDetail(t.infoHash) }.getOrNull()
                                var allOk = detail != null
                                var exportedAny = false
                                detail?.files
                                    ?.filter { it.priority != FilePriorityModel.SKIP && it.progress >= 0.9999f && it.length > 0L }
                                    ?.forEach { f ->
                                        val local = File(baseDir, f.path)
                                        if (!StorageHelper.isWithinDir(baseDir, local)) {
                                            allOk = false
                                        } else if (!StorageHelper.exportToSafTree(context, safUri, local, f.path)) {
                                            allOk = false
                                        } else {
                                            exportedAny = true
                                        }
                                    }
                                if (exportedAny && allOk) {
                                    exportDao.insert(
                                        ExportedTorrentEntity(
                                            infoHash = t.infoHash,
                                            exportedAtEpochMs = System.currentTimeMillis(),
                                            treeUri = safUriStr
                                        )
                                    )
                                }
                            } finally {
                                exportJobs.remove(t.infoHash, job)
                            }
                        }
                        if (exportJobs.putIfAbsent(t.infoHash, job) == null) {
                            job.start()
                        } else {
                            job.cancel()
                        }
                    }
                }
            }
        }

    suspend fun configureWebUi(
        enabled: Boolean,
        port: Int,
        username: String,
        passwordHash: String,
        useTls: Boolean,
        bindLanOnly: Boolean
    ): WebUiStatusUi = withContext(Dispatchers.IO) {
        ensureStarted()
        val eng = engineDeferred.await()
        val bindAddr = if (bindLanOnly) (localIpv4Address() ?: "127.0.0.1") else "0.0.0.0"
        val st = eng.configureWebUi(enabled, bindAddr, port, username, passwordHash, useTls)
        lastWebUiBindIp = if (st.running) bindAddr else null
        _webUiStatus.value = st
        st
    }

    suspend fun stopWebUiIfRunning() = withContext(Dispatchers.IO) {
        if (!isStarted()) return@withContext
        val eng = runCatching { engineDeferred.await() }.getOrNull() ?: return@withContext
        if (_webUiStatus.value.running) {
            val st = eng.configureWebUi(false, "127.0.0.1", 0, "", "", false)
            lastWebUiBindIp = null
            _webUiStatus.value = st
        }
    }

    /** Fast pause without `refreshNow()` / SAF I/O (used by API 35 FGS `onTimeout()`). */
    suspend fun pauseAllFast() = withContext(Dispatchers.IO) {
        if (!isStarted()) return@withContext
        val eng = runCatching { engineDeferred.await() }.getOrNull() ?: return@withContext
        runCatching { eng.pauseAll() }
    }

    suspend fun pauseAll() = withContext(Dispatchers.IO) {
        if (!isStarted()) return@withContext
        val eng = runCatching { engineDeferred.await() }.getOrNull() ?: return@withContext
        runCatching { eng.pauseAll() }
        refreshNowOnce()
    }

    suspend fun resumeAll() = withContext(Dispatchers.IO) {
        ensureStarted()
        val eng = runCatching { engineDeferred.await() }.getOrNull() ?: return@withContext
        runCatching { eng.resumeAll() }
        refreshNowOnce()
    }

    fun pauseAllAsync() {
        if (!isStarted()) return
        scope.launch { pauseAll() }
    }

    fun shutdown() {
        networkGuard.stop()
        exportJobs.values.forEach { it.cancel() }
        exportJobs.clear()
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
        }
        if (isStarted()) {
            runCatching { engine.shutdown() }
        }
    }

    companion object {
        private val EXCLUDED_PREFIXES = listOf("tun", "tap", "ppp", "wg", "rmnet", "ccmni", "lo", "dummy")

        /** Live LAN-preferring IPv4 lookup excluding VPN/cellular/loopback interfaces. */
        fun localIpv4Address(): String? {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val sorted = ifaces.sortedBy { iface ->
                    val name = iface.name.lowercase()
                    when {
                        name.startsWith("wlan") || name.startsWith("eth") -> 0
                        name.startsWith("ap") || name.startsWith("en") -> 1
                        else -> 2
                    }
                }
                for (iface in sorted) {
                    val name = iface.name.lowercase()
                    if (!iface.isUp || iface.isLoopback || EXCLUDED_PREFIXES.any { name.startsWith(it) }) {
                        continue
                    }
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
