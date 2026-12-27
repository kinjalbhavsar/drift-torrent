package dev.drift.torrent.platform

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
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
 * Fallback `dataSync` foreground service for API 31–33 and active LAN WebUI hosting.
 * Implements Android 15+ `onTimeout(startId, fgsType)` to pause and stop cleanly before system termination.
 */
class DriftForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? DriftApplication ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                scope.launch { app.engineRepo.pauseAll() }
            }
            ACTION_RESUME_ALL -> {
                scope.launch { app.engineRepo.resumeAll() }
            }
            ACTION_STOP -> {
                scope.launch { app.engineRepo.pauseAll() }
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val notif = NotificationChannels.buildTransferNotification(
            this,
            "Drift is running",
            "Monitoring active transfers…",
            null
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NotificationChannels.TRANSFER_NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NotificationChannels.TRANSFER_NOTIFICATION_ID, notif)
        }

        if (monitorJob?.isActive != true) {
            monitorJob = scope.launch {
                val nm = getSystemService(android.app.NotificationManager::class.java)
                while (isActive) {
                    val snap = app.engineRepo.snapshot.value
                    val webUi = app.engineRepo.webUiStatus.value.running
                    val active = snap.torrents.filter { it.state.isActive }
                    if (active.isEmpty() && !webUi) {
                        stopSelf()
                        break
                    }
                    val title = when {
                        snap.vpnBlocked -> "Paused — VPN disconnected"
                        active.isEmpty() && webUi -> "Drift Remote WebUI active"
                        active.size == 1 -> active.first().name
                        else -> "${active.size} active transfers"
                    }
                    val sub = if (active.isNotEmpty()) {
                        "↓ ${StorageHelper.formatSpeed(snap.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(snap.uploadSpeedBps)}"
                    } else {
                        "Listening on port ${app.engineRepo.webUiStatus.value.port}"
                    }
                    val pct = if (active.isNotEmpty()) (active.map { it.progress }.average() * 100).toInt() else null
                    nm?.notify(
                        NotificationChannels.TRANSFER_NOTIFICATION_ID,
                        NotificationChannels.buildTransferNotification(
                            this@DriftForegroundService,
                            title,
                            sub,
                            pct,
                            pauseAction = active.isNotEmpty()
                        )
                    )
                    delay(2_000L)
                }
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ 6-hour dataSync ceiling reached: checkpoint state and stop gracefully.
        (application as? DriftApplication)?.engineRepo?.pauseAllAsync()
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_PAUSE_ALL = "dev.drift.torrent.ACTION_PAUSE_ALL"
        const val ACTION_RESUME_ALL = "dev.drift.torrent.ACTION_RESUME_ALL"
        const val ACTION_STOP = "dev.drift.torrent.ACTION_STOP"
    }
}
