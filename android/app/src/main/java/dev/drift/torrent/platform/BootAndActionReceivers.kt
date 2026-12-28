package dev.drift.torrent.platform

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import android.os.Handler
import android.os.Looper
import dev.drift.torrent.DriftApplication
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restarts Drift transfers cleanly after reboot when `startOnBoot` is enabled.
 * Disabled in the manifest by default and toggled dynamically via [setEnabled].
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val req = OneTimeWorkRequestBuilder<BootResumeWorker>().build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            BootResumeWorker.UNIQUE_NAME,
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    companion object {
        fun setEnabled(context: Context, enabled: Boolean) {
            val component = ComponentName(context, BootReceiver::class.java)
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    component,
                    state,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }
}

/**
 * Handles ongoing transfer notification button actions safely for both UIDT and FGS modes.
 * Uses an independent main-thread timeout so blocking FFI calls can never cause a broadcast ANR.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? DriftApplication ?: return
        val action = intent?.action ?: return
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        val finishOnce = Runnable {
            if (finished.compareAndSet(false, true)) {
                runCatching { pending.finish() }
            }
        }
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed(finishOnce, 8_000L)
        app.engineRepo.backgroundScopeLaunch {
            try {
                when (action) {
                    ACTION_PAUSE_ALL -> if (app.engineRepo.isStarted()) {
                        app.engineRepo.pauseAllFast()
                    }
                    ACTION_RESUME_ALL -> {
                        app.engineRepo.ensureStarted()
                        app.engineRepo.resumeAll()
                    }
                    ACTION_STOP -> {
                        if (app.engineRepo.isStarted()) {
                            app.engineRepo.pauseAllFast()
                            app.engineRepo.stopWebUiIfRunning()
                        }
                        TransferCoordinator.stopBackgroundIfIdle(context)
                    }
                }
            } finally {
                handler.removeCallbacks(finishOnce)
                finishOnce.run()
            }
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "dev.drift.torrent.action.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "dev.drift.torrent.action.RESUME_ALL"
        const val ACTION_STOP = "dev.drift.torrent.action.STOP"
    }
}
