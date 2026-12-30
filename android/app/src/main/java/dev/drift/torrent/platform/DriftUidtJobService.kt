package dev.drift.torrent.platform

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import android.os.PowerManager
import android.net.wifi.WifiManager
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 14+ User-Initiated Data Transfer (UIDT) JobService.
 * Uses `JOB_END_NOTIFICATION_POLICY_REMOVE`, stays alive on `BLOCKED_BY_VPN`, transient constraint
 * pauses, and 0-peer seeding (user-intent keep-alive), guards JobService callbacks with a
 * monotonic [runGeneration] so stale runs never call `jobFinished` on a newer restart,
 * and synchronizes WifiLock/WakeLock access.
 */
class DriftUidtJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runGeneration = AtomicLong(0L)
    private val lockGuard = Any()
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val gen = runGeneration.incrementAndGet()
        val app = application as DriftApplication
        app.engineRepo.ensureStarted()
        updateNotif(
            gen,
            params,
            "Drift is active",
            "Monitoring transfers...",
            null,
            pauseAction = true
        )

        monitorJob?.cancel()
        monitorJob = scope.launch {
            var completedNaturally = false
            try {
                app.engineRepo.awaitReady()
                app.engineRepo.refreshNowOnce()
                var lastWakeRenewMs = 0L
                while (isActive && runGeneration.get() == gen) {
                    val snap = app.engineRepo.snapshot.value
                    val vpnBlocked = snap.torrents.any { it.state == TorrentStatus.BLOCKED_BY_VPN }
                    val active = snap.torrents.filter { it.state.isActive }
                    val webUiRunning = app.engineRepo.webUiStatus.value.running
                    val hasActiveExports = app.engineRepo.hasActiveExports()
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
                    if (!TransferCoordinator.needsBackground(snap, webUiRunning, hasActiveExports)) {
                        completedNaturally = true
                        break
                    }
                    if (vpnBlocked) {
                        updateNotif(
                            gen,
                            params,
                            getString(R.string.alert_vpn_disconnected),
                            "Kill switch active — waiting for VPN",
                            null,
                            pauseAction = false
                        )
                    } else if (active.isEmpty() && hasActiveExports) {
                        updateNotif(
                            gen,
                            params,
                            "Exporting completed files…",
                            "Finishing SAF export",
                            null,
                            pauseAction = false
                        )
                    } else {
                        val dl = StorageHelper.formatSpeed(snap.downloadSpeedBps)
                        val ul = StorageHelper.formatSpeed(snap.uploadSpeedBps)
                        val avgPct = if (active.isNotEmpty()) {
                            (active.map { it.progress }.average() * 100).toInt()
                        } else null
                        val title = if (active.isNotEmpty()) {
                            "${active.size} active transfer${if (active.size == 1) "" else "s"}"
                        } else {
                            "Waiting to resume transfers"
                        }
                        updateNotif(
                            gen,
                            params,
                            title,
                            "↓ $dl · ↑ $ul",
                            avgPct,
                            pauseAction = true
                        )
                    }
                    delay(2_000L)
                }
            } finally {
                releaseLocks()
                if (completedNaturally && runGeneration.compareAndSet(gen, gen + 1L)) {
                    runCatching { jobFinished(params, false) }
                }
            }
        }
        return true
    }

    private fun updateNotif(
        gen: Long,
        params: JobParameters,
        title: String,
        subtitle: String,
        progress: Int?,
        pauseAction: Boolean
    ) {
        if (runGeneration.get() != gen) return
        val notif = NotificationChannels.buildTransferNotification(
            this, title, subtitle, progress, pauseAction
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && runGeneration.get() == gen) {
            runCatching {
                setNotification(
                    params,
                    NotificationChannels.UIDT_NOTIFICATION_ID,
                    notif,
                    JOB_END_NOTIFICATION_POLICY_REMOVE
                )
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
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift:UidtTransfer")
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
                wifiLock = wm?.createWifiLock(mode, "Drift:UidtWifi")?.apply {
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

    override fun onStopJob(params: JobParameters): Boolean {
        runGeneration.incrementAndGet()
        monitorJob?.cancel()
        releaseLocks()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return when (params.stopReason) {
                JobParameters.STOP_REASON_USER,
                JobParameters.STOP_REASON_CANCELLED_BY_APP,
                JobParameters.STOP_REASON_APP_STANDBY -> false
                else -> true
            }
        }
        return true
    }

    override fun onDestroy() {
        runGeneration.incrementAndGet()
        monitorJob?.cancel()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 5 * 60 * 1000L
    }
}
