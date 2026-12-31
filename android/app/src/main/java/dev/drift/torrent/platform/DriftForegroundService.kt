package dev.drift.torrent.platform

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import dev.drift.torrent.DriftApplication
import dev.drift.torrent.R
import dev.drift.torrent.engine.TorrentStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Fallback foreground service for API 31–33 and active LAN WebUI sessions.
 * Stays alive on `BLOCKED_BY_VPN` / `CONSTRAINT_PAUSED`, stops immediately on API 35 `onTimeout()`
 * via an independent main-thread timer guarded by a monotonic [runGeneration] + `stopSelf(startId)`
 * so stale handlers can never kill a restarted instance, and synchronizes WifiLock/WakeLock access.
 */
class DriftForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val runGeneration = AtomicLong(0L)
    private val lockGuard = Any()
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val gen = runGeneration.incrementAndGet()
        val app = application as DriftApplication
        val initialNotif = NotificationChannels.buildTransferNotification(
            this, "Drift is active", "Starting transfer monitor...", null
        )
        val fgOk = runCatching {
            ServiceCompat.startForeground(
                this,
                NotificationChannels.TRANSFER_NOTIFICATION_ID,
                initialNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        }.isSuccess
        if (!fgOk) {
            stopSelfSafely(gen, startId)
            return START_NOT_STICKY
        }
        val stopAlreadyRequested = TransferCoordinator.markFgsForegrounded(
            allowImmediateStop = intent?.action == null
        )
        if (stopAlreadyRequested) {
            stopSelfSafely(gen, startId)
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                app.engineRepo.pauseAllAsync()
                return START_STICKY
            }
            ACTION_RESUME_ALL -> {
                app.engineRepo.ensureStarted()
                scope.launch { app.engineRepo.resumeAll() }
                return START_STICKY
            }
            ACTION_STOP -> {
                val forceStop = Runnable { stopSelfSafely(gen, startId) }
                mainHandler.postDelayed(forceStop, TIMEOUT_STOP_DELAY_MS)
                app.engineRepo.backgroundScopeLaunch {
                    try {
                        withTimeoutOrNull(2_000L) {
                            app.engineRepo.pauseAllFast()
                            app.engineRepo.stopWebUiIfRunning()
                        }
                    } finally {
                        mainHandler.removeCallbacks(forceStop)
                        mainHandler.post { stopSelfSafely(gen, startId) }
                    }
                }
                return START_NOT_STICKY
            }
        }

        app.engineRepo.ensureStarted()

        monitorJob?.cancel()
        monitorJob = scope.launch {
            app.engineRepo.awaitReady()
            app.engineRepo.refreshNowOnce()
            val nm = getSystemService(NotificationManager::class.java)
            var lastWakeRenewMs = 0L
            while (isActive && runGeneration.get() == gen) {
                val snap = app.engineRepo.snapshot.value
                val webUi = app.engineRepo.webUiStatus.value
                val vpnBlocked = snap.torrents.any { it.state == TorrentStatus.BLOCKED_BY_VPN }
                val active = snap.torrents.filter { it.state.isActive }
                val hasActiveExports = app.engineRepo.hasActiveExports()
                val webUiOnlyMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                if (active.isNotEmpty() || hasActiveExports) {
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (!locksHeld() || nowMs - lastWakeRenewMs >= WAKE_LOCK_RENEW_INTERVAL_MS) {
                        acquireLocks()
                        lastWakeRenewMs = nowMs
                    }
                } else {
                    releaseLocks()
                    lastWakeRenewMs = 0L
                }
                val shouldStayAlive = if (webUiOnlyMode) {
                    webUi.running
                } else {
                    TransferCoordinator.needsBackground(snap, webUi.running, hasActiveExports)
                }
                if (!shouldStayAlive) {
                    mainHandler.post { stopSelfSafely(gen, startId) }
                    break
                }
                val notif = when {
                    vpnBlocked && !webUiOnlyMode -> NotificationChannels.buildTransferNotification(
                        this@DriftForegroundService,
                        getString(R.string.alert_vpn_disconnected),
                        "Kill switch active — waiting for VPN",
                        null,
                        pauseAction = false
                    )
                    active.isEmpty() && hasActiveExports && !webUiOnlyMode -> NotificationChannels.buildTransferNotification(
                        this@DriftForegroundService,
                        "Exporting completed files…",
                        "Finishing SAF export",
                        null,
                        pauseAction = false
                    )
                    active.isNotEmpty() && !webUiOnlyMode -> {
                        val pct = (active.map { it.progress }.average() * 100).toInt()
                        NotificationChannels.buildTransferNotification(
                            this@DriftForegroundService,
                            "${active.size} active transfer${if (active.size == 1) "" else "s"}",
                            "↓ ${StorageHelper.formatSpeed(snap.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(snap.uploadSpeedBps)}",
                            pct,
                            pauseAction = true
                        )
                    }
                    !webUiOnlyMode && TransferCoordinator.hasUserWantedTransfers(snap) -> {
                        NotificationChannels.buildTransferNotification(
                            this@DriftForegroundService,
                            "Drift is active",
                            "Waiting to resume transfers",
                            null,
                            pauseAction = true
                        )
                    }
                    else -> {
                        val scheme = if (webUi.useTls) "https" else "http"
                        NotificationChannels.buildTransferNotification(
                            this@DriftForegroundService,
                            "Drift WebUI running",
                            "$scheme://LAN:${webUi.port}",
                            null,
                            pauseAction = true
                        )
                    }
                }
                if (runGeneration.get() == gen) {
                    nm?.notify(NotificationChannels.TRANSFER_NOTIFICATION_ID, notif)
                }
                delay(2_000L)
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val gen = runGeneration.get()
        val app = application as DriftApplication
        // Guarantee stopSelfSafely() runs before Android 15+'s ~3s deadline even if FFI blocks.
        val forceStop = Runnable { stopSelfSafely(gen, startId) }
        mainHandler.postDelayed(forceStop, TIMEOUT_STOP_DELAY_MS)
        app.engineRepo.backgroundScopeLaunch {
            try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    app.engineRepo.pauseAllFast()
                }
                app.engineRepo.stopWebUiIfRunning()
            } finally {
                mainHandler.removeCallbacks(forceStop)
                mainHandler.post { stopSelfSafely(gen, startId) }
            }
        }
    }

    private fun locksHeld(): Boolean = synchronized(lockGuard) {
        wakeLock?.isHeld == true && wifiLock?.isHeld == true
    }

    private fun acquireLocks() = synchronized(lockGuard) {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            if (wakeLock == null) {
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift:FgsTransfer")
                    ?.apply { setReferenceCounted(false) }
            }
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "Drift:FgsWifi")?.apply {
                    setReferenceCounted(false)
                }
            }
            wifiLock?.acquire()
        }
    }

    private fun releaseLocks() = synchronized(lockGuard) {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun stopSelfSafely(expectedGen: Long, startId: Int) {
        if (!runGeneration.compareAndSet(expectedGen, expectedGen + 1L)) return
        monitorJob?.cancel()
        releaseLocks()
        TransferCoordinator.markFgsStopped()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf(startId) }
    }

    override fun onDestroy() {
        runGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        monitorJob?.cancel()
        releaseLocks()
        TransferCoordinator.markFgsStopped()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_PAUSE_ALL = "dev.drift.torrent.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "dev.drift.torrent.RESUME_ALL"
        const val ACTION_STOP = "dev.drift.torrent.STOP"
        private const val TIMEOUT_STOP_DELAY_MS = 2_500L
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 5 * 60 * 1000L
    }
}
