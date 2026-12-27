// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (c) 2026 Kinjal Bhavsar

package dev.drift.torrent

import android.app.Application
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
import dev.drift.torrent.platform.StorageHelper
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

    private val _needsRelock = MutableStateFlow(false)
    val needsRelock: StateFlow<Boolean> = _needsRelock.asStateFlow()

    private val _isUnlocked = MutableStateFlow(false)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    @Volatile
    private var suppressRelockUntilElapsedMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensureCreated(this)
        database = DriftDatabase.getInstance(this)
        settingsRepo = SettingsRepository(this)
        networkGuard = NetworkGuard(this)

        val engineDeferred = CompletableDeferred<EngineClient>()
        engineRepo = DriftEngineRepository(
            context = this,
            settingsFlow = settingsRepo.settings,
            networkGuard = networkGuard,
            database = database,
            engineDeferred = engineDeferred,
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
                clearRelockSuppression()
            }

            override fun onStop(owner: LifecycleOwner) {
                // Skip relock while an intentional in-app SAF picker or permission prompt is active.
                if (android.os.SystemClock.elapsedRealtime() < suppressRelockUntilElapsedMs) {
                    return
                }
                // Trigger re-lock only when the entire app goes to background (never on rotation/locale!).
                _isUnlocked.value = false
                _needsRelock.value = true
            }
        })

        RssSyncWorker.schedulePeriodic(this)
        WatchFolderWorker.schedulePeriodic(this)
    }

    fun suppressRelockForExternalPicker(durationMs: Long = 120_000L) {
        suppressRelockUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + durationMs
    }

    fun clearRelockSuppression() {
        suppressRelockUntilElapsedMs = 0L
    }

    fun markUnlocked() {
        clearRelockSuppression()
        _isUnlocked.value = true
        _needsRelock.value = false
    }

    fun clearRelockFlag() {
        _needsRelock.value = false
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
                engineInitErrorFlow = engineRepo.engineInitError
            ) as T
        }
    }
}
