// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (c) 2026 Kinjal Bhavsar

package dev.drift.torrent

import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.work.Configuration
import dev.drift.torrent.data.db.DriftDatabase
import dev.drift.torrent.data.prefs.SettingsRepository
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.engine.EngineClient
import dev.drift.torrent.engine.NativeEngineClient
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.NotificationChannels
import dev.drift.torrent.platform.RssSyncWorker
import dev.drift.torrent.platform.WatchFolderWorker
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DriftApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setJobSchedulerJobIdRange(10_000, 20_000)
            .build()

    lateinit var database: DriftDatabase
        private set
    lateinit var settingsRepo: SettingsRepository
        private set
    lateinit var networkGuard: NetworkGuard
        private set
    lateinit var engineRepo: DriftEngineRepository
        private set

    private val _isUnlocked = MutableStateFlow(false)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    private val _biometricLockEnabled = MutableStateFlow(false)
    val biometricLockEnabled: StateFlow<Boolean> = _biometricLockEnabled.asStateFlow()

    @Volatile
    private var suppressRelockUntilElapsedMs: Long = 0L
    @Volatile
    private var backgroundedWhileSuppressedAtMs: Long = 0L
    @Volatile
    private var startedActivityCount: Int = 0
    private val activityCountLock = Any()

    private val lockCachePrefs by lazy {
        getSharedPreferences(LOCK_CACHE_PREFS, Context.MODE_PRIVATE)
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                forceRelock()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensureCreated(this)
        database = DriftDatabase.getInstance(this)
        settingsRepo = SettingsRepository(this)
        networkGuard = NetworkGuard(this)
        _biometricLockEnabled.value = isBiometricLockEnabledSync()

        runCatching {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }

        val engineDeferred = CompletableDeferred<EngineClient>()
        engineRepo = DriftEngineRepository(
            context = this,
            settingsFlow = settingsRepo.settings,
            networkGuard = networkGuard,
            database = database,
            initialEngineDeferred = engineDeferred,
            onSyncSecureScreenCache = { secureScreen, biometricLock ->
                updateSecureScreenCache(secureScreen, biometricLock)
            },
            engineFactory = { initialSettings, initialVpnBlocked, initialLanDiscoveryBlocked, saveDir, stateDir ->
                NativeEngineClient(
                    initialSettings = initialSettings,
                    initialVpnBlocked = initialVpnBlocked,
                    initialLanDiscoveryBlocked = initialLanDiscoveryBlocked,
                    defaultSaveDir = saveDir,
                    stateDir = stateDir
                )
            }
        )

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                checkAndEnforceRelockSync()
            }

            override fun onStop(owner: LifecycleOwner) {
                val now = SystemClock.elapsedRealtime()
                if (now < suppressRelockUntilElapsedMs) {
                    if (backgroundedWhileSuppressedAtMs == 0L) {
                        backgroundedWhileSuppressedAtMs = now
                    }
                    return
                }
                forceRelock()
            }
        })

        RssSyncWorker.schedulePeriodic(this)
        WatchFolderWorker.schedulePeriodic(this)

        engineRepo.backgroundScopeLaunch {
            runCatching { dev.drift.torrent.platform.StorageHelper.sweepOrphanedSafTempFiles(this@DriftApplication) }
            runCatching {
                val stagingRoot = java.io.File(cacheDir, "create_src")
                if (stagingRoot.exists() && stagingRoot.isDirectory) {
                    stagingRoot.listFiles()?.forEach { child ->
                        runCatching { child.deleteRecursively() }
                    }
                }
            }
        }
    }

    fun shouldApplySecureScreenSync(): Boolean =
        lockCachePrefs.getBoolean(KEY_SECURE_OR_BIOMETRIC, false)

    fun isBiometricLockEnabledSync(): Boolean =
        lockCachePrefs.getBoolean(KEY_BIOMETRIC_LOCK, false)

    fun isLockedNow(): Boolean = _biometricLockEnabled.value && !_isUnlocked.value

    fun updateSecureScreenCache(secureScreen: Boolean, biometricLock: Boolean) {
        _biometricLockEnabled.value = biometricLock
        lockCachePrefs.edit()
            .putBoolean(KEY_SECURE_OR_BIOMETRIC, secureScreen || biometricLock)
            .putBoolean(KEY_BIOMETRIC_LOCK, biometricLock)
            .apply()
    }

    fun checkAndEnforceRelockSync() {
        val now = SystemClock.elapsedRealtime()
        val bgAt = backgroundedWhileSuppressedAtMs
        val km = getSystemService(KeyguardManager::class.java)
        val deviceLocked = km?.isDeviceLocked == true
        if (deviceLocked || (bgAt > 0L && now - bgAt > EXTERNAL_PICKER_GRACE_MS)) {
            forceRelock()
        } else if (bgAt > 0L) {
            clearRelockSuppression()
        }
    }

    fun onActivityStarted() {
        synchronized(activityCountLock) {
            startedActivityCount++
        }
        checkAndEnforceRelockSync()
    }

    fun onActivityStoppedNonConfig() {
        val becameZero = synchronized(activityCountLock) {
            if (startedActivityCount > 0) startedActivityCount--
            startedActivityCount == 0
        }
        val now = SystemClock.elapsedRealtime()
        if (now < suppressRelockUntilElapsedMs) {
            if (backgroundedWhileSuppressedAtMs == 0L) {
                backgroundedWhileSuppressedAtMs = now
            }
            return
        }
        val km = getSystemService(KeyguardManager::class.java)
        if (becameZero || km?.isDeviceLocked == true) {
            forceRelock()
        }
    }

    fun onActivityStoppedConfigChange() {
        synchronized(activityCountLock) {
            if (startedActivityCount > 0) startedActivityCount--
        }
    }

    fun suppressRelockForExternalPicker(durationMs: Long = EXTERNAL_PICKER_GRACE_MS) {
        val clamped = durationMs.coerceIn(1_000L, EXTERNAL_PICKER_GRACE_MS)
        suppressRelockUntilElapsedMs = SystemClock.elapsedRealtime() + clamped
    }

    fun clearRelockSuppression() {
        suppressRelockUntilElapsedMs = 0L
        backgroundedWhileSuppressedAtMs = 0L
    }

    fun forceRelock() {
        clearRelockSuppression()
        _isUnlocked.value = false
    }

    fun markUnlocked() {
        clearRelockSuppression()
        _isUnlocked.value = true
    }

    fun viewModelFactory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DriftViewModel(
                appContext = applicationContext,
                engine = engineRepo.engine,
                snapshotFlow = engineRepo.snapshot,
                settingsFlow = settingsRepo.settings,
                networkFlow = engineRepo.networkState,
                webUiFlow = engineRepo.webUiStatus,
                usingAltLimitsFlow = engineRepo.usingAltLimits,
                updateSettingsFn = { transform -> settingsRepo.update(transform) },
                onRequestRefresh = { engineRepo.requestImmediateRefresh() },
                onConfigureWebUiFn = { enabled, port, user, passHash, useTls, bindLanOnly ->
                    engineRepo.configureWebUi(enabled, port, user, passHash, useTls, bindLanOnly)
                },
                database = database,
                defaultSaveDir = engineRepo.defaultSaveDir,
                stateDir = engineRepo.engineStateDir,
                engineInitErrorFlow = engineRepo.engineInitError,
                activeTvPairingPinFlow = engineRepo.activeTvPairingPin,
                safExportFailuresFlow = engineRepo.safExportFailures,
                onStartTvPairingPinFn = { pin, port, user, useTls, bindLanOnly, ttlMs ->
                    engineRepo.startTvPairingPin(pin, port, user, useTls, bindLanOnly, ttlMs)
                },
                onStopTvPairingPinFn = { engineRepo.stopTvPairingPin() },
                onRetrySafExportFn = { ih -> engineRepo.retrySafExport(ih) },
                onCleanupTorrentFn = { ih -> engineRepo.cleanupTorrentArtifacts(ih) },
                onFilePrioritiesChangedFn = { ih -> engineRepo.clearSafExportStateForTorrent(ih) }
            ) as T
        }
    }

    companion object {
        private const val LOCK_CACHE_PREFS = "drift_lock_cache"
        private const val KEY_SECURE_OR_BIOMETRIC = "secure_or_biometric"
        private const val KEY_BIOMETRIC_LOCK = "biometric_lock"
        const val EXTERNAL_PICKER_GRACE_MS = 15_000L
    }
}
