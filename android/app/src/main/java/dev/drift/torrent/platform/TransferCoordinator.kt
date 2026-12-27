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

object NotificationChannels {
    const val TRANSFERS_ID = "drift_transfers"
    const val ALERTS_ID = "drift_alerts"
    const val TRANSFER_NOTIFICATION_ID = 1001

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
        val builder = NotificationCompat.Builder(context, TRANSFERS_ID)
            .setSmallIcon(R.drawable.ic_stat_drift)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        }

        val toggleAction = Intent(context, DriftForegroundService::class.java).apply {
            action = if (pauseAction) DriftForegroundService.ACTION_PAUSE_ALL else DriftForegroundService.ACTION_RESUME_ALL
        }
        val togglePi = PendingIntent.getService(
            context,
            1,
            toggleAction,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, if (pauseAction) "Pause all" else "Resume all", togglePi)

        val stopIntent = Intent(context, DriftForegroundService::class.java).apply {
            action = DriftForegroundService.ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            context,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, "Stop", stopPi)
        return builder.build()
    }
}

/**
 * Coordinates background execution across Android versions:
 * - API 34+ (Android 14–16): schedules User-Initiated Data Transfer (UIDT) JobScheduler jobs
 *   (exempt from App Standby Buckets and the 6-hour `dataSync` FGS timeout).
 * - API 31–33 (or active LAN WebUI): uses `DriftForegroundService` (`dataSync`).
 */
object TransferCoordinator {
    const val UIDT_JOB_ID = 4201

    fun ensureBackgroundActive(
        context: Context,
        estimatedRemainingBytes: Long,
        wifiOnly: Boolean,
        webUiRunning: Boolean
    ) {
        NotificationChannels.ensureCreated(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !webUiRunning) {
            scheduleUidtJob(context, estimatedRemainingBytes, wifiOnly)
        } else {
            runCatching {
                val intent = Intent(context, DriftForegroundService::class.java)
                context.startForegroundService(intent)
            }
        }
    }

    fun stopBackgroundIfIdle(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val js = context.getSystemService(JobScheduler::class.java)
            js?.cancel(UIDT_JOB_ID)
        }
        context.stopService(Intent(context, DriftForegroundService::class.java))
    }

    private fun scheduleUidtJob(context: Context, remainingBytes: Long, wifiOnly: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        val netReq = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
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
        runCatching { js.schedule(jobInfo) }
    }
}
