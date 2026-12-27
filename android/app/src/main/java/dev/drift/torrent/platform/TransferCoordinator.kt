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

    fun postAlert(context: Context, title: String, message: String) {
        ensureCreated(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, ALERTS_ID)
            .setSmallIcon(R.drawable.ic_stat_drift)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(openIntent)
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

        val toggleIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = if (pauseAction) NotificationActionReceiver.ACTION_PAUSE_ALL else NotificationActionReceiver.ACTION_RESUME_ALL
        }
        val togglePi = PendingIntent.getBroadcast(
            context,
            1,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(
            0,
            context.getString(if (pauseAction) R.string.action_pause_all else R.string.action_resume_all),
            togglePi
        )

        val stopIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_STOP
        }
        val stopPi = PendingIntent.getBroadcast(
            context,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, context.getString(R.string.action_stop), stopPi)
        return builder.build()
    }
}

/**
 * Coordinates background execution cleanly without 1s JobScheduler thrashing:
 * - API 34+: idempotent UIDT job (checks `getPendingJob(UIDT_JOB_ID)` first).
 * - API 31–33 (or active LAN WebUI): `DriftForegroundService` (`dataSync`).
 */
object TransferCoordinator {
    const val UIDT_JOB_ID = 4201
    @Volatile
    private var lastWifiOnly: Boolean? = null
    @Volatile
    private var fgsStarted = false

    fun ensureBackgroundActive(
        context: Context,
        estimatedRemainingBytes: Long,
        wifiOnly: Boolean,
        webUiRunning: Boolean
    ): Boolean {
        NotificationChannels.ensureCreated(context)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !webUiRunning) {
            if (fgsStarted) {
                runCatching { context.stopService(Intent(context, DriftForegroundService::class.java)) }
                fgsStarted = false
            }
            scheduleUidtIfNeeded(context, estimatedRemainingBytes, wifiOnly)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val js = context.getSystemService(JobScheduler::class.java)
                js?.cancel(UIDT_JOB_ID)
                lastWifiOnly = null
            }
            if (!fgsStarted) {
                val ok = runCatching {
                    val intent = Intent(context, DriftForegroundService::class.java)
                    context.startForegroundService(intent)
                    fgsStarted = true
                }.isSuccess
                ok
            } else {
                true
            }
        }
    }

    fun markFgsStopped() {
        fgsStarted = false
    }

    fun stopBackgroundIfIdle(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val js = context.getSystemService(JobScheduler::class.java)
            js?.cancel(UIDT_JOB_ID)
            lastWifiOnly = null
        }
        if (fgsStarted) {
            runCatching { context.stopService(Intent(context, DriftForegroundService::class.java)) }
            fgsStarted = false
        }
    }

    private fun scheduleUidtIfNeeded(context: Context, remainingBytes: Long, wifiOnly: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val js = context.getSystemService(JobScheduler::class.java) ?: return false
        val existing = js.getPendingJob(UIDT_JOB_ID)
        if (existing != null && lastWifiOnly == wifiOnly) {
            return true // avoid 1s JobScheduler thrashing
        }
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
        val scheduled = runCatching { js.schedule(jobInfo) }.getOrNull()
        val ok = scheduled == JobScheduler.RESULT_SUCCESS
        lastWifiOnly = if (ok) wifiOnly else null
        return ok
    }
}
