package dev.drift.torrent.platform

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import dev.drift.torrent.DriftApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Android 14+ (API 34–36) User-Initiated Data Transfer JobService.
 * Avoids the Android 15 6-hour `dataSync` foreground service limit and App Standby quotas.
 */
class DriftUidtJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? DriftApplication ?: return false
        val notif = NotificationChannels.buildTransferNotification(
            this,
            "Drift transfers active",
            "Syncing swarm…",
            null
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            setNotification(
                params,
                NotificationChannels.TRANSFER_NOTIFICATION_ID,
                notif,
                JOB_END_NOTIFICATION_POLICY_DETACH
            )
        }

        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                val snap = app.engineRepo.snapshot.value
                val active = snap.torrents.filter { it.state.isActive }
                if (active.isEmpty()) {
                    jobFinished(params, false)
                    break
                }
                val title = when {
                    snap.vpnBlocked -> "Paused — VPN disconnected"
                    active.size == 1 -> active.first().name
                    else -> "${active.size} active transfers"
                }
                val sub = "↓ ${StorageHelper.formatSpeed(snap.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(snap.uploadSpeedBps)}"
                val avgProg = (active.map { it.progress }.average() * 100).toInt()
                val updated = NotificationChannels.buildTransferNotification(
                    this@DriftUidtJobService,
                    title,
                    sub,
                    avgProg,
                    pauseAction = !snap.vpnBlocked
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setNotification(
                        params,
                        NotificationChannels.TRANSFER_NOTIFICATION_ID,
                        updated,
                        JOB_END_NOTIFICATION_POLICY_DETACH
                    )
                }
                delay(2_000L)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        monitorJob?.cancel()
        // Return true so JobScheduler retries cleanly when constraints return.
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
