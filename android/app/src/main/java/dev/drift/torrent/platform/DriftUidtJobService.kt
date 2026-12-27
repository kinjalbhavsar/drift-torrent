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

/**
 * Android 14+ User-Initiated Data Transfer (UIDT) JobService.
 * Uses `JOB_END_NOTIFICATION_POLICY_REMOVE`, stays alive on `BLOCKED_BY_VPN` so the kill-switch
 * status notification renders cleanly, and holds WifiLock/WakeLock only while actively transferring.
 */
class DriftUidtJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as DriftApplication
        app.engineRepo.ensureStarted()
        updateNotif(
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
                while (isActive) {
                    val snap = app.engineRepo.snapshot.value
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
                    if (active.isEmpty() && !vpnBlocked && !app.engineRepo.webUiStatus.value.running) {
                        completedNaturally = true
                        break
                    }
                    if (vpnBlocked) {
                        updateNotif(
                            params,
                            getString(R.string.alert_vpn_disconnected),
                            "Kill switch active — waiting for VPN",
                            null,
                            pauseAction = false
                        )
                    } else {
                        val dl = StorageHelper.formatSpeed(snap.downloadSpeedBps)
                        val ul = StorageHelper.formatSpeed(snap.uploadSpeedBps)
                        val avgPct = if (active.isNotEmpty()) {
                            (active.map { it.progress }.average() * 100).toInt()
                        } else null
                        updateNotif(
                            params,
                            "${active.size} active transfer${if (active.size == 1) "" else "s"}",
                            "↓ $dl · ↑ $ul",
                            avgPct,
                            pauseAction = true
                        )
                    }
                    delay(2_000L)
                }
            } finally {
                releaseLocks()
                if (completedNaturally || isActive) {
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    private fun updateNotif(
        params: JobParameters,
        title: String,
        subtitle: String,
        progress: Int?,
        pauseAction: Boolean
    ) {
        val notif = NotificationChannels.buildTransferNotification(
            this, title, subtitle, progress, pauseAction
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            setNotification(
                params,
                NotificationChannels.UIDT_NOTIFICATION_ID,
                notif,
                JOB_END_NOTIFICATION_POLICY_REMOVE
            )
        }
    }

    private fun acquireLocks() {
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

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    override fun onStopJob(params: JobParameters): Boolean {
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
