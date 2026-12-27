package dev.drift.torrent.platform

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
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

/**
 * Fallback foreground service for API 31–33 and active LAN WebUI sessions.
 * Stays alive on `BLOCKED_BY_VPN`, stops WebUI on API 35 `onTimeout()`, pauses cleanly before cancel,
 * and manages WifiLock/WakeLock safely.
 */
class DriftForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            stopSelfSafely()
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
                scope.launch {
                    try {
                        withTimeoutOrNull(3_000L) {
                            app.engineRepo.pauseAllFast()
                            app.engineRepo.stopWebUiIfRunning()
                        }
                    } finally {
                        stopSelfSafely()
                    }
                }
                return START_NOT_STICKY
            }
        }

        app.engineRepo.ensureStarted()

        if (monitorJob?.isActive != true) {
            monitorJob = scope.launch {
                app.engineRepo.awaitReady()
                app.engineRepo.refreshNowOnce()
                val nm = getSystemService(NotificationManager::class.java)
                var lastWakeRenewMs = 0L
                while (isActive) {
                    val snap = app.engineRepo.snapshot.value
                    val webUi = app.engineRepo.webUiStatus.value
                    val vpnBlocked = snap.torrents.any { it.state == TorrentStatus.BLOCKED_BY_VPN }
                    val active = snap.torrents.filter { it.state.isActive }
                    if (active.isNotEmpty()) {
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        if (wakeLock?.isHeld != true || wifiLock?.isHeld != true ||
                            nowMs - lastWakeRenewMs >= WAKE_LOCK_RENEW_INTERVAL_MS
                        ) {
                            acquireLocks()
                            lastWakeRenewMs = nowMs
                        }
                    } else {
                        releaseLocks()
                        lastWakeRenewMs = 0L
                    }
                    if (active.isEmpty() && !webUi.running && !vpnBlocked) {
                        stopSelfSafely()
                        break
                    }
                    val notif = when {
                        vpnBlocked -> NotificationChannels.buildTransferNotification(
                            this@DriftForegroundService,
                            getString(R.string.alert_vpn_disconnected),
                            "Kill switch active — waiting for VPN",
                            null,
                            pauseAction = false
                        )
                        active.isNotEmpty() -> {
                            val pct = (active.map { it.progress }.average() * 100).toInt()
                            NotificationChannels.buildTransferNotification(
                                this@DriftForegroundService,
                                "${active.size} active transfer${if (active.size == 1) "" else "s"}",
                                "↓ ${StorageHelper.formatSpeed(snap.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(snap.uploadSpeedBps)}",
                                pct,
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
                    nm?.notify(NotificationChannels.TRANSFER_NOTIFICATION_ID, notif)
                    delay(2_000L)
                }
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val app = application as DriftApplication
        scope.launch {
            try {
                withTimeoutOrNull(3_000L) {
                    app.engineRepo.pauseAllFast()
                    app.engineRepo.stopWebUiIfRunning()
                }
            } finally {
                stopSelfSafely()
            }
        }
    }

    private fun acquireLocks() {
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

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun stopSelfSafely() {
        releaseLocks()
        TransferCoordinator.markFgsStopped()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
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
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 5 * 60 * 1000L
    }
}
