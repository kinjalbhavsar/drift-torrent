package dev.drift.torrent.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.NotificationCompat
import dev.drift.torrent.MainActivity
import dev.drift.torrent.R
import java.util.concurrent.atomic.AtomicInteger

object NotificationChannels {
    const val TRANSFERS_ID = "drift_transfers"
    const val ALERTS_ID = "drift_alerts"
    const val TRANSFER_NOTIFICATION_ID = 1001
    const val UIDT_NOTIFICATION_ID = 1002
    private val alertIdGen = AtomicInteger(2000)

    fun ensureCreated(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val transfers = NotificationChannel(
            TRANSFERS_ID,
            context.getString(R.string.notification_channel_transfers),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notification_channel_transfers_desc)
            setShowBadge(false)
        }
        val alerts = NotificationChannel(
            ALERTS_ID,
            context.getString(R.string.notification_channel_alerts),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notification_channel_alerts_desc)
        }
        nm.createNotificationChannel(transfers)
        nm.createNotificationChannel(alerts)
    }

    fun postAlert(
        context: Context,
        title: String,
        message: String,
        publicMessage: String = "Open Drift to view details"
    ) {
        ensureCreated(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val publicNotif = NotificationCompat.Builder(context, ALERTS_ID)
            .setSmallIcon(R.drawable.ic_stat_drift)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(publicMessage)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val notif = NotificationCompat.Builder(context, ALERTS_ID)
            .setSmallIcon(R.drawable.ic_stat_drift)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(openIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(alertIdGen.incrementAndGet(), notif) }
    }

    fun buildTransferNotification(
        context: Context,
        title: String,
        subtitle: String,
        progressPercent: Int?,
        pauseAction: Boolean = true
    ): Notification {
        ensureCreated(context)
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val publicNotif = NotificationCompat.Builder(context, TRANSFERS_ID)
            .setSmallIcon(R.drawable.ic_stat_drift)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText("Background service active")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .build()
        val builder = NotificationCompat.Builder(context, TRANSFERS_ID)
            .setSmallIcon(R.drawable.ic_stat_drift)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        }

        val toggleIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = if (pauseAction) NotificationActionReceiver.ACTION_PAUSE_ALL else NotificationActionReceiver.ACTION_RESUME_ALL
        }
        val togglePi = PendingIntent.getBroadcast(
            context,
            1,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleAction = NotificationCompat.Action.Builder(
            0,
            context.getString(if (pauseAction) R.string.action_pause_all else R.string.action_resume_all),
            togglePi
        )
            .setAuthenticationRequired(true)
            .build()
        builder.addAction(toggleAction)

        val stopIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_STOP
        }
        val stopPi = PendingIntent.getBroadcast(
            context,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = NotificationCompat.Action.Builder(
            0,
            context.getString(R.string.action_stop),
            stopPi
        )
            .setAuthenticationRequired(true)
            .build()
        builder.addAction(stopAction)
        return builder.build()
    }
}

/**
 * Coordinates background execution cleanly without 1s JobScheduler thrashing:
 * - API 34+: keeps idempotent UIDT job active for user-active transfers (including over VPNs and
 *   alongside WebUI). Checks `existing.requiredNetwork` so process restarts never thrash.
 * - API 31–33 (or active LAN WebUI): `DriftForegroundService` (`dataSync`).
 */
object TransferCoordinator {
    const val UIDT_JOB_ID = 4201
    private val fgsLock = Any()
    @Volatile
    private var fgsStarted = false
    @Volatile
    private var fgsForegrounded = false
    @Volatile
    private var fgsStopRequested = false

    fun hasUserWantedTransfers(snap: dev.drift.torrent.engine.SessionSnapshotUi): Boolean =
        snap.torrents.any {
            !it.userPaused &&
                it.state != dev.drift.torrent.engine.TorrentStatus.PAUSED &&
                it.state != dev.drift.torrent.engine.TorrentStatus.ERROR
        }

    fun needsBackground(
        snap: dev.drift.torrent.engine.SessionSnapshotUi,
        webUiRunning: Boolean,
        hasActiveExports: Boolean
    ): Boolean = hasUserWantedTransfers(snap) || webUiRunning || hasActiveExports

    fun ensureBackgroundActive(
        context: Context,
        estimatedRemainingBytes: Long,
        wifiOnly: Boolean,
        webUiRunning: Boolean,
        hasUserActiveTransfers: Boolean = true,
        allowUidtStart: Boolean = true
    ): Boolean {
        NotificationChannels.ensureCreated(context)
        var uidtOk = true
        var fgsOk = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (hasUserActiveTransfers) {
                uidtOk = if (allowUidtStart) {
                    scheduleUidtIfNeeded(context, estimatedRemainingBytes, wifiOnly)
                } else {
                    hasValidPendingUidt(context, wifiOnly)
                }
            } else {
                val js = context.getSystemService(JobScheduler::class.java)
                js?.cancel(UIDT_JOB_ID)
            }
            if (webUiRunning) {
                fgsOk = startFgsIfNeeded(context)
            } else {
                stopFgsSafely(context)
            }
        } else {
            fgsOk = startFgsIfNeeded(context)
        }
        return uidtOk && fgsOk
    }

    private fun startFgsIfNeeded(context: Context): Boolean {
        synchronized(fgsLock) {
            if (fgsStarted) {
                fgsStopRequested = false
                return true
            }
            return runCatching {
                val intent = Intent(context, DriftForegroundService::class.java)
                context.startForegroundService(intent)
                fgsStarted = true
                fgsForegrounded = false
                fgsStopRequested = false
            }.isSuccess
        }
    }

    /**
     * Marks that [DriftForegroundService] has completed `ServiceCompat.startForeground()`.
     * Returns `true` if a stop was requested while foreground startup was still pending (and
     * [allowImmediateStop] is true), atomically resetting flags so the service can safely stop itself.
     */
    fun markFgsForegrounded(allowImmediateStop: Boolean = true): Boolean = synchronized(fgsLock) {
        if (allowImmediateStop && fgsStopRequested) {
            fgsStarted = false
            fgsForegrounded = false
            fgsStopRequested = false
            true
        } else {
            fgsStarted = true
            fgsForegrounded = true
            fgsStopRequested = false
            false
        }
    }

    private fun stopFgsSafely(context: Context) {
        synchronized(fgsLock) {
            if (!fgsStarted) return
            if (fgsForegrounded) {
                fgsStarted = false
                fgsForegrounded = false
                fgsStopRequested = false
                runCatching { context.stopService(Intent(context, DriftForegroundService::class.java)) }
            } else {
                // Defer stop until onStartCommand() calls startForeground() + markFgsForegrounded().
                fgsStopRequested = true
            }
        }
    }

    fun markFgsStopped() {
        synchronized(fgsLock) {
            fgsStarted = false
            fgsForegrounded = false
            fgsStopRequested = false
        }
    }

    fun stopBackgroundIfIdle(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val js = context.getSystemService(JobScheduler::class.java)
            js?.cancel(UIDT_JOB_ID)
        }
        stopFgsSafely(context)
    }

    private fun hasValidPendingUidt(context: Context, wifiOnly: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val js = context.getSystemService(JobScheduler::class.java) ?: return false
        val existing = js.getPendingJob(UIDT_JOB_ID) ?: return false
        val existingReq = existing.requiredNetwork ?: return false
        val existingWifiOnly = existingReq.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val allowsVpn = !existingReq.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        return existingWifiOnly == wifiOnly && allowsVpn
    }

    private fun scheduleUidtIfNeeded(context: Context, remainingBytes: Long, wifiOnly: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val js = context.getSystemService(JobScheduler::class.java) ?: return false
        if (hasValidPendingUidt(context, wifiOnly)) {
            return true // avoid 1s JobScheduler thrashing and post-restart reschedule failures
        }
        val netReq = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .apply {
                if (wifiOnly) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
            .build()
        val estDown = remainingBytes.coerceAtLeast(1024L * 1024L)
        val jobInfo = JobInfo.Builder(
            UIDT_JOB_ID,
            ComponentName(context, DriftUidtJobService::class.java)
        )
            .setUserInitiated(true)
            .setRequiredNetwork(netReq)
            .setEstimatedNetworkBytes(estDown, estDown / 4)
            .build()
        val scheduled = runCatching { js.schedule(jobInfo) }.getOrNull()
        return scheduled == JobScheduler.RESULT_SUCCESS
    }
}
