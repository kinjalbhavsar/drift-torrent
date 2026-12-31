package dev.drift.torrent.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates zero-leak async native engine startup (with retryable init latch), reactive
 * VPN/power/schedule constraints with synchronous VPN-drop kill switch, serialized WebUI
 * lifecycle, ConnectivityManager LAN IPv4 discovery, ProcessLifecycleOwner polling,
 * redacted completion/VPN/error notifications, auto-shutdown on download completion,
 * persisted SAF subtree export with exponential backoff, and monotonic session event log sync.
 */
class DriftEngineRepository(
    private val context: Context,
    private val settingsFlow: Flow<AppSettings>,
    private val networkGuard: NetworkGuard,
    private val database: DriftDatabase,
    initialEngineDeferred: CompletableDeferred<EngineClient>,
    private val onSyncSecureScreenCache: (Boolean, Boolean) -> Unit = { _, _ -> },
    private val engineFactory: (AppSettings, Boolean, Boolean, String, String) -> EngineClient
) {
    private val engineDeferredRef = AtomicReference(initialEngineDeferred)

    val engine: EngineClient = DeferredEngineClient(
        deferredProvider = { engineDeferredRef.get() },
        onEnsureStarted = { ensureStarted() }
    )

    private val coroutineExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("DriftEngineRepository", "Uncaught coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)
    private val startLock = Any()
    private val refreshMutex = Mutex()
    private val stateSyncMutex = Mutex()
    private val webUiMutex = Mutex()
    private val exportJobs = ConcurrentHashMap<String, Job>()
    private val activeExportWork = ConcurrentHashMap.newKeySet<String>()
    private val safExportSemaphore = kotlinx.coroutines.sync.Semaphore(2)
    private val exportStateMutexes = ConcurrentHashMap<String, Mutex>()
    private val exportedFilesInMem = ConcurrentHashMap.newKeySet<String>()
    private val exportEpochGen = java.util.concurrent.atomic.AtomicLong(1L)
    private val exportEpochs = ConcurrentHashMap<String, Long>()
    private val exportFailures = ConcurrentHashMap<String, ExportFailureState>()
    private val exportedDoneCache = ConcurrentHashMap.newKeySet<String>()
    private val startInitiated = AtomicBoolean(false)

    private fun exportStateMutex(infoHash: String): Mutex =
        exportStateMutexes.computeIfAbsent(infoHash) { Mutex() }

    private fun currentExportEpoch(infoHash: String): Long =
        exportEpochs.computeIfAbsent(infoHash) { exportEpochGen.incrementAndGet() }

    private fun bumpExportEpoch(infoHash: String): Long =
        exportEpochs.compute(infoHash) { _, _ -> exportEpochGen.incrementAndGet() }!!

    fun hasActiveExports(): Boolean = activeExportWork.isNotEmpty()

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

    private val _activeTvPairingPin = MutableStateFlow<String?>(null)
    val activeTvPairingPin: StateFlow<String?> = _activeTvPairingPin.asStateFlow()

    private val _safExportFailures = MutableStateFlow<Map<String, String>>(emptyMap())
    val safExportFailures: StateFlow<Map<String, String>> = _safExportFailures.asStateFlow()

    private val inForeground = AtomicBoolean(false)
    private val notifiedCompleted = mutableSetOf<String>()
    private val notifiedErrors = mutableSetOf<String>()
    private val trackedDownloadingHashes: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val previouslyCompleteHashes: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val previouslyCompleteTotalBytes = ConcurrentHashMap<String, Long>()
    private val previouslyCompletePriorityVersion = ConcurrentHashMap<String, Long>()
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
    @Volatile
    private var latestSettings = AppSettings()

    // Owned strictly under webUiMutex.
    private var tvPinExpiryJob: Job? = null
    private var tvPinGeneration: Long = 0L
    private var activeTvPinHash: String? = null
    private var activeTvPinPort: Int = 0
    private var activeTvPinUser: String = ""
    private var activeTvPinUseTls: Boolean = true
    private var activeTvPinBindLanOnly: Boolean = true
    private var priorWebUiSnapshot: PriorWebUiConfig? = null

    private data class PriorWebUiConfig(
        val enabled: Boolean,
        val port: Int,
        val username: String,
        val passwordHash: String,
        val useTls: Boolean,
        val bindLanOnly: Boolean
    )

    val defaultSaveDir: String = StorageHelper.defaultDownloadDirPath(context)
    val engineStateDir: String = StorageHelper.engineStateDirPath(context)

    private data class ExportFailureState(
        val attempts: Int,
        val nextRetryElapsedMs: Long,
        val alerted: Boolean
    )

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

    private fun isInAppLocked(): Boolean =
        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.isLockedNow() == true

    fun isStarted(): Boolean = startInitiated.get()

    fun backgroundScopeLaunch(block: suspend () -> Unit): Job = scope.launch { block() }

    /**
     * Lazy, retryable zero-leak engine startup: registers NetworkGuard and resolves DataStore
     * off the main thread BEFORE invoking `engineFactory` so VPN drops during startup are never missed.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun ensureStarted() {
        val currentDeferred = synchronized(startLock) {
            if (startInitiated.get()) return
            val next = engineDeferredRef.get().let { existing ->
                if (existing.isCancelled || (existing.isCompleted && existing.getCompletionExceptionOrNull() != null)) {
                    CompletableDeferred<EngineClient>().also { engineDeferredRef.set(it) }
                } else {
                    existing
                }
            }
            startInitiated.set(true)
            next
        }
        scope.launch {
            File(defaultSaveDir).mkdirs()
            File(engineStateDir).mkdirs()

            val initialSettings = runCatching { settingsFlow.first() }.getOrElse { err ->
                _engineInitError.value = err.message ?: "Settings initialization failed"
                currentDeferred.completeExceptionally(err)
                startInitiated.set(false)
                return@launch
            }
            latestSettings = initialSettings
            onSyncSecureScreenCache(initialSettings.secureScreen, initialSettings.biometricLock)
            syncBootReceiver(initialSettings.startOnBoot)

            // Register NetworkGuard BEFORE engineFactory so transitions during native init are captured.
            networkGuard.start(
                onImmediateVpnDrop = {
                    val d = engineDeferredRef.get()
                    if (latestSettings.vpnOnlyMode && d.isCompleted && d.getCompletionExceptionOrNull() == null) {
                        val ready = runCatching { d.getCompleted() }.getOrNull()
                        runCatching { ready?.setVpnBlocked(true) }
                    }
                }
            ) { _ ->
                val d = engineDeferredRef.get()
                if (d.isCompleted && d.getCompletionExceptionOrNull() == null) {
                    val ready = runCatching { d.getCompleted() }.getOrNull() ?: return@start
                    scope.launch {
                        stateSyncMutex.withLock {
                            val latestNet = networkGuard.state.value
                            _networkState.value = latestNet
                            enforceConstraintsLocked(ready, latestSettings, latestNet)
                        }
                        rebindWebUiIfRunning()
                    }
                }
            }

            val initialNet = networkGuard.refreshAndGet()
            _networkState.value = initialNet
            val initialVpnBlocked = NetworkGuard.evaluateVpnBlocked(initialSettings.vpnOnlyMode, initialNet)
            val initialLanBlocked = initialSettings.vpnOnlyMode || initialNet.isVpnPresent
            lastVpnBlocked = initialVpnBlocked
            lastLanDiscoveryBlocked = initialLanBlocked

            val realEngine = runCatching {
                engineFactory(initialSettings, initialVpnBlocked, initialLanBlocked, defaultSaveDir, engineStateDir)
            }.getOrElse { err ->
                networkGuard.stop()
                _engineInitError.value = err.message ?: "Engine initialization failed"
                currentDeferred.completeExceptionally(err)
                startInitiated.set(false)
                return@launch
            }
            _engineInitError.value = null
            currentDeferred.complete(realEngine)

            // Re-enforce constraints immediately to catch any network transition during native init.
            stateSyncMutex.withLock {
                val latestNet = networkGuard.state.value
                _networkState.value = latestNet
                enforceConstraintsLocked(realEngine, latestSettings, latestNet)
            }

            // Seed known completed hashes so restarts don't spam completion alerts.
            realEngine.snapshot().torrents.forEach { t ->
                if (t.totalBytes > 0L && t.completedBytes >= t.totalBytes) {
                    synchronized(notifiedCompleted) { notifiedCompleted.add(t.infoHash) }
                    previouslyCompleteHashes.add(t.infoHash)
                    previouslyCompleteTotalBytes[t.infoHash] = t.totalBytes
                    previouslyCompletePriorityVersion[t.infoHash] = t.prioritiesVersion
                }
            }

            // Seed persisted SAF failure messages and in-memory backoff so exhausted rows avoid 1s Room queries.
            runCatching {
                val map = mutableMapOf<String, String>()
                val nowEpoch = System.currentTimeMillis()
                val nowElapsed = SystemClock.elapsedRealtime()
                database.safExportAttemptDao().observeAll().first().forEach { row ->
                    val deltaMs = (row.nextRetryEpochMs - nowEpoch).coerceIn(0L, 600_000L)
                    exportFailures["${row.infoHash}|${row.treeUri}"] = ExportFailureState(
                        attempts = row.attempts,
                        nextRetryElapsedMs = nowElapsed + deltaMs,
                        alerted = true
                    )
                    if (!row.lastError.isNullOrBlank()) {
                        map[row.infoHash] = row.lastError
                    }
                }
                _safExportFailures.update { map }
            }

            if (initialSettings.webUiEnabled && initialSettings.webUiPasswordHash.isNotBlank()) {
                runCatching {
                    configureWebUi(
                        enabled = true,
                        port = initialSettings.webUiPort,
                        username = initialSettings.webUiUsername,
                        passwordHash = initialSettings.webUiPasswordHash,
                        useTls = initialSettings.webUiUseTls,
                        bindLanOnly = initialSettings.webUiBindLanOnly
                    )
                }
            }

            launch {
                settingsFlow.collect { s ->
                    latestSettings = s
                    syncBootReceiver(s.startOnBoot)
                    stateSyncMutex.withLock {
                        val latestNet = networkGuard.state.value
                        _networkState.value = latestNet
                        applyEffectiveSettingsLocked(realEngine, s, defaultSaveDir, engineStateDir)
                        enforceConstraintsLocked(realEngine, s, latestNet)
                    }
                }
            }

            while (isActive) {
                try {
                    refreshNow(realEngine, defaultSaveDir, engineStateDir, allowUidtStart = inForeground.get())
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    android.util.Log.e("DriftEngineRepository", "Poll refresh error", t)
                }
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

    private fun resolveBindAddr(bindLanOnly: Boolean): String =
        if (bindLanOnly) {
            localIpv4Address(context) ?: "127.0.0.1"
        } else {
            "0.0.0.0"
        }

    private fun applyLanDiscoveryGateLocked(eng: EngineClient, s: AppSettings, net: NetworkState) {
        val blockLan = s.vpnOnlyMode || net.isVpnPresent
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
        return runCatching { engineDeferredRef.get().await() }.getOrNull()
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
        scope.launch { refreshNowOnce(allowUidtStart = inForeground.get()) }
    }

    suspend fun refreshNowOnce(allowUidtStart: Boolean = inForeground.get()) {
        if (!isStarted()) return
        val eng = awaitReady() ?: return
        refreshNow(eng, defaultSaveDir, engineStateDir, allowUidtStart = allowUidtStart)
    }

    fun retrySafExport(infoHash: String) {
        val prefix = "$infoHash|"
        exportFailures.keys.removeAll { it.startsWith(prefix) }
        exportedDoneCache.removeAll { it.startsWith(prefix) }
        _safExportFailures.update { it - infoHash }
        scope.launch {
            runCatching { database.safExportAttemptDao().deleteForHash(infoHash) }
            refreshNowOnce(allowUidtStart = inForeground.get())
        }
    }

    suspend fun cleanupTorrentArtifacts(infoHash: String) {
        bumpExportEpoch(infoHash)
        val prefix = "$infoHash|"
        exportJobs.entries.forEach { (key, job) ->
            if (key.startsWith(prefix)) {
                job.cancel()
            }
        }
        activeExportWork.removeAll { it.startsWith(prefix) }
        exportStateMutex(infoHash).withLock {
            exportFailures.keys.removeAll { it.startsWith(prefix) }
            exportedDoneCache.removeAll { it.startsWith(prefix) }
            exportedFilesInMem.removeAll { it.startsWith(prefix) }
            previouslyCompleteHashes.remove(infoHash)
            previouslyCompleteTotalBytes.remove(infoHash)
            previouslyCompletePriorityVersion.remove(infoHash)
            synchronized(notifiedCompleted) { notifiedCompleted.remove(infoHash) }
            synchronized(notifiedErrors) { notifiedErrors.remove(infoHash) }
            trackedDownloadingHashes.remove(infoHash)
            _safExportFailures.update { it - infoHash }
        }
    }

    suspend fun clearSafExportStateForTorrent(infoHash: String) {
        bumpExportEpoch(infoHash)
        val prefix = "$infoHash|"
        exportJobs.entries.forEach { (key, job) ->
            if (key.startsWith(prefix)) {
                job.cancel()
            }
        }
        activeExportWork.removeAll { it.startsWith(prefix) }
        exportStateMutex(infoHash).withLock {
            exportFailures.keys.removeAll { it.startsWith(prefix) }
            exportedDoneCache.removeAll { it.startsWith(prefix) }
            exportedFilesInMem.removeAll { it.startsWith(prefix) }
            _safExportFailures.update { it - infoHash }
            runCatching { database.exportedTorrentDao().deleteForHash(infoHash) }
            runCatching { database.safExportAttemptDao().deleteForHash(infoHash) }
        }
    }

    private fun enforceConstraintsLocked(eng: EngineClient, s: AppSettings, net: NetworkState) {
        applyLanDiscoveryGateLocked(eng, s, net)
        var effectiveNet = net
        var shouldVpnBlock = NetworkGuard.evaluateVpnBlocked(s.vpnOnlyMode, effectiveNet)
        if (!shouldVpnBlock) {
            // Re-read live network state right before unblocking VPN to avoid racing a drop during FFI calls.
            effectiveNet = networkGuard.state.value
            _networkState.value = effectiveNet
            shouldVpnBlock = NetworkGuard.evaluateVpnBlocked(s.vpnOnlyMode, effectiveNet)
        }
        runCatching { eng.setVpnBlocked(shouldVpnBlock) }
        if (!shouldVpnBlock) {
            // Post-unblock re-read catches a VPN drop that occurred during the native setVpnBlocked(false) call.
            val postNet = networkGuard.state.value
            if (NetworkGuard.evaluateVpnBlocked(s.vpnOnlyMode, postNet)) {
                runCatching { eng.setVpnBlocked(true) }
                _networkState.value = postNet
                effectiveNet = postNet
                shouldVpnBlock = true
            }
        }
        if (shouldVpnBlock && !lastVpnBlocked) {
            NotificationChannels.postAlert(
                context,
                context.getString(R.string.alert_vpn_disconnected),
                "Kill switch active — all peers disconnected",
                publicMessage = "Kill switch active"
            )
        }
        lastVpnBlocked = shouldVpnBlock

        val powerBlocked = NetworkGuard.evaluatePowerBlocked(
            wifiOnly = s.wifiOnly,
            chargingOnly = s.chargingOnly,
            pauseOnLowBattery = s.pauseOnLowBattery,
            net = effectiveNet
        )
        runCatching { eng.setConstraintPaused(powerBlocked) }
    }

    private suspend fun refreshNow(
        eng: EngineClient,
        defaultSave: String,
        stateDir: String,
        allowUidtStart: Boolean = inForeground.get()
    ) = refreshMutex.withLock {
        stateSyncMutex.withLock {
            val latestNet = networkGuard.state.value
            _networkState.value = latestNet
            applyEffectiveSettingsLocked(eng, latestSettings, defaultSave, stateDir)
            enforceConstraintsLocked(eng, latestSettings, latestNet)
        }
        val snap = runCatching { eng.snapshot() }.getOrNull() ?: return@withLock
        _snapshot.value = snap
        val wStatus = if (webUiMutex.tryLock()) {
            try {
                runCatching { eng.webUiStatus() }.getOrDefault(WebUiStatusUi()).also {
                    _webUiStatus.value = it
                }
            } finally {
                webUiMutex.unlock()
            }
        } else {
            _webUiStatus.value
        }

        val activeTorrents = snap.torrents.filter { it.state.isActive }
        val userWanted = TransferCoordinator.hasUserWantedTransfers(snap)
        val vpnBlocked = snap.torrents.any { it.state == TorrentStatus.BLOCKED_BY_VPN }

        // Only fire autoShutdownWhenDone on actual tracked completion transitions (never on pauses/constraints/errors).
        if (!latestSettings.autoShutdownWhenDone) {
            trackedDownloadingHashes.clear()
        } else {
            val currentIncompleteActive = snap.torrents.filter {
                !it.userPaused &&
                    it.state != TorrentStatus.PAUSED &&
                    it.state != TorrentStatus.ERROR &&
                    (it.totalBytes == 0L || it.completedBytes < it.totalBytes)
            }.map { it.infoHash }.toSet()
            val newlyCompleted = trackedDownloadingHashes.filter { ih ->
                snap.torrents.any { it.infoHash == ih && it.totalBytes > 0L && it.completedBytes >= it.totalBytes }
            }.toSet()
            trackedDownloadingHashes.removeAll(newlyCompleted)
            trackedDownloadingHashes.addAll(currentIncompleteActive)
            trackedDownloadingHashes.retainAll { ih -> snap.torrents.any { it.infoHash == ih } }
            if (newlyCompleted.isNotEmpty() && currentIncompleteActive.isEmpty() && !vpnBlocked) {
                trackedDownloadingHashes.clear()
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

        // Redacted alerts for newly completed or errored torrents + SAF export with persisted per-file receipts & backoff.
        val safUriStr = latestSettings.safExportTreeUri
        val exportDao = database.exportedTorrentDao()
        val exportFileDao = database.exportedFileDao()
        val attemptDao = database.safExportAttemptDao()
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        val inAppLocked = isInAppLocked()
        val liveHashes = snap.torrents.mapTo(HashSet()) { it.infoHash }
        previouslyCompleteHashes.retainAll(liveHashes)
        previouslyCompleteTotalBytes.keys.retainAll(liveHashes)
        previouslyCompletePriorityVersion.keys.retainAll(liveHashes)
        snap.torrents.forEach { t ->
            if (t.state == TorrentStatus.ERROR && synchronized(notifiedErrors) { notifiedErrors.add(t.infoHash) }) {
                val body = if (inAppLocked) "A transfer encountered an error" else "${t.name}: ${t.errorMessage ?: "Unknown error"}"
                NotificationChannels.postAlert(
                    context,
                    context.getString(R.string.alert_transfer_error),
                    body,
                    publicMessage = "A transfer encountered an error"
                )
            }
            val isComplete = t.totalBytes > 0L && t.completedBytes >= t.totalBytes
            if (!isComplete && previouslyCompleteHashes.remove(t.infoHash)) {
                previouslyCompleteTotalBytes.remove(t.infoHash)
                previouslyCompletePriorityVersion.remove(t.infoHash)
                // Torrent transitioned from complete back to incomplete (e.g., WebUI unskipped a file).
                clearSafExportStateForTorrent(t.infoHash)
            } else if (isComplete) {
                val prevTotal = previouslyCompleteTotalBytes[t.infoHash]
                val prevPrioVer = previouslyCompletePriorityVersion[t.infoHash]
                if ((prevTotal != null && prevTotal != t.totalBytes) ||
                    (prevPrioVer != null && prevPrioVer != t.prioritiesVersion)
                ) {
                    // Wanted totalBytes or prioritiesVersion changed while remaining complete (e.g., WebUI unskipped a file).
                    clearSafExportStateForTorrent(t.infoHash)
                }
            }
            if (isComplete) {
                previouslyCompleteHashes.add(t.infoHash)
                previouslyCompleteTotalBytes[t.infoHash] = t.totalBytes
                previouslyCompletePriorityVersion[t.infoHash] = t.prioritiesVersion
                if (synchronized(notifiedCompleted) { notifiedCompleted.add(t.infoHash) }) {
                    val body = if (inAppLocked) "A download has completed" else t.name
                    NotificationChannels.postAlert(
                        context,
                        context.getString(R.string.alert_download_complete),
                        body,
                        publicMessage = "A download has completed"
                    )
                }
                val failKey = "${t.infoHash}|$safUriStr"
                val failState = exportFailures[failKey]
                val retryAllowed = failState == null ||
                    (failState.attempts < MAX_EXPORT_RETRIES && nowElapsed >= failState.nextRetryElapsedMs)
                if (safUriStr.isNotBlank() && !BuildConfig.IS_FOSS && retryAllowed &&
                    !exportedDoneCache.contains(failKey) &&
                    !exportJobs.containsKey(failKey)
                ) {
                    val myEpoch = currentExportEpoch(t.infoHash)
                    lateinit var job: Job
                    job = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val persisted = attemptDao.get(t.infoHash)
                            if (persisted != null && persisted.treeUri == safUriStr &&
                                (persisted.attempts >= MAX_EXPORT_RETRIES ||
                                    (persisted.nextRetryEpochMs - nowEpoch) in 1L..600_000L)
                            ) {
                                return@launch
                            }
                            val detail = runCatching { eng.torrentDetail(t.infoHash) }.getOrNull()
                            if (detail == null) {
                                if (isActive && currentExportEpoch(t.infoHash) == myEpoch) {
                                    recordExportFailure(t.infoHash, safUriStr, failKey, t.name, "Could not inspect torrent files", myEpoch)
                                }
                                return@launch
                            }
                            val filesToExport = detail.files.filter {
                                it.priority != FilePriorityModel.SKIP && it.length > 0L && it.completedBytes >= it.length
                            }
                            if (exportDao.exists(t.infoHash, safUriStr)) {
                                // Restart reconciliation: if per-file receipts exist and a wanted completed file
                                // is missing (e.g., killed after WebUI unskip before receipt clear), re-export only it.
                                val recordedCount = exportFileDao.countForTorrent(t.infoHash, safUriStr)
                                val hasMissingFile = recordedCount > 0 && filesToExport.any { f ->
                                    val fileMemKey = "${t.infoHash}|$safUriStr|${f.path}"
                                    !exportedFilesInMem.contains(fileMemKey) &&
                                        !exportFileDao.exists(t.infoHash, safUriStr, f.path)
                                }
                                if (!hasMissingFile) {
                                    exportStateMutex(t.infoHash).withLock {
                                        if (!isActive || currentExportEpoch(t.infoHash) != myEpoch) return@withLock
                                        exportedDoneCache.add(failKey)
                                        exportFailures.remove(failKey)
                                        try {
                                            attemptDao.deleteForHash(t.infoHash)
                                        } catch (ce: kotlinx.coroutines.CancellationException) {
                                            throw ce
                                        } catch (_: Throwable) {
                                        }
                                        _safExportFailures.update { it - t.infoHash }
                                    }
                                    return@launch
                                } else {
                                    exportStateMutex(t.infoHash).withLock {
                                        if (isActive && currentExportEpoch(t.infoHash) == myEpoch) {
                                            exportDao.deleteForHash(t.infoHash)
                                        }
                                    }
                                }
                            }
                            if (filesToExport.isEmpty()) {
                                return@launch
                            }
                            // Only claim background service once we actually have pending SAF export I/O.
                            activeExportWork.add(failKey)
                            TransferCoordinator.ensureBackgroundActive(
                                context = context,
                                estimatedRemainingBytes = 0L,
                                wifiOnly = latestSettings.wifiOnly,
                                webUiRunning = _webUiStatus.value.running,
                                hasUserActiveTransfers = true,
                                allowUidtStart = inForeground.get()
                            )
                            val safUri = Uri.parse(safUriStr)
                            val baseDir = File(t.saveDir)
                            var allOk = true
                            var exportedAny = false
                            var aborted = false
                            safExportSemaphore.withPermit {
                                for (f in filesToExport) {
                                    if (!isActive || currentExportEpoch(t.infoHash) != myEpoch) {
                                        aborted = true
                                        break
                                    }
                                    val fileMemKey = "${t.infoHash}|$safUriStr|${f.path}"
                                    if (exportFileDao.exists(t.infoHash, safUriStr, f.path)) {
                                        exportedAny = true
                                        continue
                                    }
                                    if (exportedFilesInMem.contains(fileMemKey)) {
                                        // File already copied to SAF in this process; retry only the Room receipt write.
                                        val persistedReceipt = runCatching {
                                            withContext(kotlinx.coroutines.NonCancellable) {
                                                exportStateMutex(t.infoHash).withLock {
                                                    if (currentExportEpoch(t.infoHash) == myEpoch) {
                                                        exportFileDao.insert(
                                                            dev.drift.torrent.data.db.ExportedFileEntity(
                                                                infoHash = t.infoHash,
                                                                treeUri = safUriStr,
                                                                relativePath = f.path,
                                                                exportedAtEpochMs = System.currentTimeMillis()
                                                            )
                                                        )
                                                    }
                                                }
                                            }
                                        }.isSuccess
                                        if (persistedReceipt) {
                                            exportedAny = true
                                        } else {
                                            allOk = false
                                        }
                                        continue
                                    }
                                    val local = File(baseDir, f.path)
                                    if (!StorageHelper.isWithinDir(baseDir, local)) {
                                        allOk = false
                                    } else {
                                        val ok = StorageHelper.exportToSafTree(
                                            context = context,
                                            treeUri = safUri,
                                            sourceFile = local,
                                            relativePath = f.path,
                                            shouldContinue = { isActive && currentExportEpoch(t.infoHash) == myEpoch }
                                        )
                                        if (!ok) {
                                            if (!isActive || currentExportEpoch(t.infoHash) != myEpoch) {
                                                aborted = true
                                                break
                                            }
                                            allOk = false
                                        } else {
                                            val receiptOk = runCatching {
                                                withContext(kotlinx.coroutines.NonCancellable) {
                                                    exportStateMutex(t.infoHash).withLock {
                                                        if (currentExportEpoch(t.infoHash) == myEpoch) {
                                                            exportedFilesInMem.add(fileMemKey)
                                                            exportFileDao.insert(
                                                                dev.drift.torrent.data.db.ExportedFileEntity(
                                                                    infoHash = t.infoHash,
                                                                    treeUri = safUriStr,
                                                                    relativePath = f.path,
                                                                    exportedAtEpochMs = System.currentTimeMillis()
                                                                )
                                                            )
                                                        }
                                                    }
                                                }
                                            }.isSuccess
                                            if (receiptOk) {
                                                exportedAny = true
                                            } else {
                                                allOk = false
                                            }
                                        }
                                    }
                                }
                            }
                            if (aborted || !isActive || currentExportEpoch(t.infoHash) != myEpoch) {
                                return@launch
                            }
                            if (exportedAny && allOk) {
                                exportStateMutex(t.infoHash).withLock {
                                    if (!isActive || currentExportEpoch(t.infoHash) != myEpoch) return@withLock
                                    exportDao.insert(
                                        ExportedTorrentEntity(
                                            infoHash = t.infoHash,
                                            exportedAtEpochMs = System.currentTimeMillis(),
                                            treeUri = safUriStr
                                        )
                                    )
                                    exportedDoneCache.add(failKey)
                                    exportFailures.remove(failKey)
                                    try {
                                        attemptDao.deleteForHash(t.infoHash)
                                    } catch (ce: kotlinx.coroutines.CancellationException) {
                                        throw ce
                                    } catch (_: Throwable) {
                                    }
                                    _safExportFailures.update { it - t.infoHash }
                                }
                            } else {
                                recordExportFailure(t.infoHash, safUriStr, failKey, t.name, "One or more files could not be exported", myEpoch)
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            android.util.Log.e("DriftEngineRepository", "SAF export failed for ${t.infoHash}", err)
                            if (isActive && currentExportEpoch(t.infoHash) == myEpoch) {
                                try {
                                    recordExportFailure(
                                        t.infoHash,
                                        safUriStr,
                                        failKey,
                                        t.name,
                                        err.message ?: "SAF export failed",
                                        myEpoch
                                    )
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                }
                            }
                        } finally {
                            activeExportWork.remove(failKey)
                            exportJobs.remove(failKey, job)
                        }
                    }
                    if (exportJobs.putIfAbsent(failKey, job) == null) {
                        job.invokeOnCompletion {
                            activeExportWork.remove(failKey)
                            exportJobs.remove(failKey, job)
                        }
                        job.start()
                    } else {
                        job.cancel()
                    }
                }
            }
        }

        val hasActiveExports = activeExportWork.isNotEmpty()
        val backgroundNeeded = TransferCoordinator.needsBackground(snap, wStatus.running, hasActiveExports = hasActiveExports)
        if (backgroundNeeded) {
            val remaining = activeTorrents.sumOf { (it.totalBytes - it.completedBytes).coerceAtLeast(0L) }
            val started = TransferCoordinator.ensureBackgroundActive(
                context = context,
                estimatedRemainingBytes = remaining,
                wifiOnly = latestSettings.wifiOnly,
                webUiRunning = wStatus.running,
                hasUserActiveTransfers = userWanted || hasActiveExports,
                allowUidtStart = allowUidtStart
            )
            if (started) {
                backgroundStartAlerted = false
            } else if (!backgroundStartAlerted) {
                backgroundStartAlerted = true
                NotificationChannels.postAlert(
                    context,
                    context.getString(R.string.app_name),
                    "Background transfer service could not start — keep Drift open to continue",
                    publicMessage = "Background service attention needed"
                )
            }
        } else {
            backgroundStartAlerted = false
            if (exportJobs.isEmpty()) {
                TransferCoordinator.stopBackgroundIfIdle(context)
            }
        }
    }

    private suspend fun recordExportFailure(
        infoHash: String,
        treeUri: String,
        failKey: String,
        torrentName: String,
        reason: String,
        expectedEpoch: Long
    ) {
        var shouldAlert = false
        exportStateMutex(infoHash).withLock {
            if (currentExportEpoch(infoHash) != expectedEpoch) return@withLock
            val prev = exportFailures[failKey]
            val persistedAttempts = try {
                database.safExportAttemptDao().get(infoHash)?.takeIf { it.treeUri == treeUri }?.attempts ?: 0
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                0
            }
            val nextAttempts = maxOf(prev?.attempts ?: 0, persistedAttempts) + 1
            val backoffMs = when (nextAttempts) {
                1 -> 30_000L
                2 -> 120_000L
                else -> 600_000L
            }
            shouldAlert = prev?.alerted != true
            exportFailures[failKey] = ExportFailureState(
                attempts = nextAttempts,
                nextRetryElapsedMs = SystemClock.elapsedRealtime() + backoffMs,
                alerted = true
            )
            try {
                database.safExportAttemptDao().upsert(
                    dev.drift.torrent.data.db.SafExportAttemptEntity(
                        infoHash = infoHash,
                        treeUri = treeUri,
                        attempts = nextAttempts,
                        nextRetryEpochMs = System.currentTimeMillis() + backoffMs,
                        lastError = reason
                    )
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
            _safExportFailures.update { it + (infoHash to reason) }
        }
        if (shouldAlert) {
            val body = if (isInAppLocked()) "A background export failed" else "$torrentName: $reason (use Retry in app)"
            NotificationChannels.postAlert(
                context,
                "SAF export failed",
                body,
                publicMessage = "A background export failed"
            )
        }
    }

    private suspend fun rebindWebUiIfRunning() = withContext(Dispatchers.IO) {
        webUiMutex.withLock {
            val pinHash = activeTvPinHash
            val shouldRun = _webUiStatus.value.running && (latestSettings.webUiEnabled || pinHash != null)
            if (!shouldRun) return@withLock
            val bindLanOnly = if (pinHash != null) activeTvPinBindLanOnly else latestSettings.webUiBindLanOnly
            if (!bindLanOnly) return@withLock
            val nextIp = localIpv4Address(context) ?: "127.0.0.1"
            if (nextIp == lastWebUiBindIp) return@withLock
            val port = if (pinHash != null) activeTvPinPort else latestSettings.webUiPort
            val user = if (pinHash != null) activeTvPinUser else latestSettings.webUiUsername
            val hash = pinHash ?: latestSettings.webUiPasswordHash
            val useTls = if (pinHash != null) activeTvPinUseTls else latestSettings.webUiUseTls
            if (hash.isBlank()) return@withLock
            runCatching {
                ensureStarted()
                val eng = engineDeferredRef.get().await()
                val st = eng.configureWebUi(true, nextIp, port, user, hash, useTls)
                lastWebUiBindIp = if (st.running) nextIp else null
                _webUiStatus.value = st
            }
        }
    }

    suspend fun startTvPairingPin(
        pin: String,
        port: Int,
        username: String,
        useTls: Boolean,
        bindLanOnly: Boolean,
        ttlMs: Long = 10 * 60 * 1000L
    ): WebUiStatusUi = withContext(Dispatchers.IO) {
        webUiMutex.withLock {
            ensureStarted()
            val eng = engineDeferredRef.get().await()
            if (activeTvPinHash == null) {
                priorWebUiSnapshot = PriorWebUiConfig(
                    enabled = latestSettings.webUiEnabled,
                    port = latestSettings.webUiPort,
                    username = latestSettings.webUiUsername,
                    passwordHash = latestSettings.webUiPasswordHash,
                    useTls = latestSettings.webUiUseTls,
                    bindLanOnly = latestSettings.webUiBindLanOnly
                )
            }
            val tempHash = eng.hashWebUiPassword(pin)
            val bindAddr = resolveBindAddr(bindLanOnly)
            val status = eng.configureWebUi(true, bindAddr, port, username, tempHash, useTls)
            if (!status.running) error("WebUI failed to start")
            val pinGen = ++tvPinGeneration
            activeTvPinHash = tempHash
            activeTvPinPort = port
            activeTvPinUser = username
            activeTvPinUseTls = useTls
            activeTvPinBindLanOnly = bindLanOnly
            lastWebUiBindIp = bindAddr
            _webUiStatus.value = status
            _activeTvPairingPin.value = pin
            tvPinExpiryJob?.cancel()
            tvPinExpiryJob = scope.launch {
                delay(ttlMs)
                stopTvPairingPin(expectedGen = pinGen)
            }
            status
        }
    }

    suspend fun stopTvPairingPin(expectedGen: Long? = null) = withContext(Dispatchers.IO) {
        webUiMutex.withLock {
            if (expectedGen != null && expectedGen != tvPinGeneration) {
                return@withLock
            }
            tvPinGeneration++
            if (expectedGen == null) {
                tvPinExpiryJob?.cancel()
            }
            tvPinExpiryJob = null
            activeTvPinHash = null
            _activeTvPairingPin.value = null
            val prior = priorWebUiSnapshot
            priorWebUiSnapshot = null
            if (!isStarted()) return@withLock
            val eng = runCatching { engineDeferredRef.get().await() }.getOrNull() ?: return@withLock
            if (prior != null && prior.enabled && prior.passwordHash.isNotBlank()) {
                val bindAddr = resolveBindAddr(prior.bindLanOnly)
                val st = runCatching {
                    eng.configureWebUi(true, bindAddr, prior.port, prior.username, prior.passwordHash, prior.useTls)
                }.getOrDefault(WebUiStatusUi())
                lastWebUiBindIp = if (st.running) bindAddr else null
                _webUiStatus.value = st
            } else {
                val st = runCatching {
                    eng.configureWebUi(false, "127.0.0.1", 0, "", "", false)
                }.getOrDefault(WebUiStatusUi())
                lastWebUiBindIp = null
                _webUiStatus.value = st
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
        webUiMutex.withLock {
            // Explicit WebUI configure cancels any active TV pairing PIN session.
            tvPinGeneration++
            tvPinExpiryJob?.cancel()
            tvPinExpiryJob = null
            activeTvPinHash = null
            priorWebUiSnapshot = null
            _activeTvPairingPin.value = null
            ensureStarted()
            val eng = engineDeferredRef.get().await()
            val bindAddr = resolveBindAddr(bindLanOnly)
            val st = eng.configureWebUi(enabled, bindAddr, port, username, passwordHash, useTls)
            lastWebUiBindIp = if (st.running) bindAddr else null
            _webUiStatus.value = st
            st
        }
    }

    suspend fun stopWebUiIfRunning() = withContext(Dispatchers.IO) {
        webUiMutex.withLock {
            tvPinGeneration++
            tvPinExpiryJob?.cancel()
            tvPinExpiryJob = null
            activeTvPinHash = null
            priorWebUiSnapshot = null
            _activeTvPairingPin.value = null
            if (!isStarted()) return@withLock
            val eng = runCatching { engineDeferredRef.get().await() }.getOrNull() ?: return@withLock
            if (_webUiStatus.value.running) {
                val st = eng.configureWebUi(false, "127.0.0.1", 0, "", "", false)
                lastWebUiBindIp = null
                _webUiStatus.value = st
            }
        }
    }

    /** Fast pause without `refreshNow()` / SAF I/O (used by API 35 FGS `onTimeout()`). */
    suspend fun pauseAllFast() = withContext(Dispatchers.IO) {
        if (!isStarted()) return@withContext
        val eng = runCatching { engineDeferredRef.get().await() }.getOrNull() ?: return@withContext
        runCatching { eng.pauseAll() }
    }

    suspend fun pauseAll() = withContext(Dispatchers.IO) {
        if (!isStarted()) return@withContext
        val eng = runCatching { engineDeferredRef.get().await() }.getOrNull() ?: return@withContext
        runCatching { eng.pauseAll() }
        refreshNowOnce()
    }

    suspend fun resumeAll() = withContext(Dispatchers.IO) {
        ensureStarted()
        val eng = runCatching { engineDeferredRef.get().await() }.getOrNull() ?: return@withContext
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
        tvPinExpiryJob?.cancel()
        tvPinExpiryJob = null
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
            }
        }
        if (isStarted()) {
            runCatching { engine.shutdown() }
        }
        scope.cancel()
    }

    companion object {
        private const val MAX_EXPORT_RETRIES = 3

        /**
         * Live LAN-only IPv4 lookup via ConnectivityManager `LinkProperties.linkAddresses`,
         * strictly restricted to Wi-Fi/Ethernet networks that are neither VPN nor cellular.
         */
        @Suppress("DEPRECATION")
        fun localIpv4Address(context: Context): String? {
            return runCatching {
                val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?: return null
                val candidates = buildList {
                    cm.activeNetwork?.let { add(it) }
                    cm.allNetworks.forEach { if (it !in this) add(it) }
                }
                for (network in candidates) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    val isLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    val isExcluded = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    if (!isLanTransport || isExcluded) continue
                    val props = cm.getLinkProperties(network) ?: continue
                    for (linkAddr in props.linkAddresses) {
                        val addr = linkAddr.address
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
