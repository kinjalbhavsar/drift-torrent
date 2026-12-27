package dev.drift.torrent

import android.app.Application
import androidx.work.Configuration
import dev.drift.torrent.data.db.DriftDatabase
import dev.drift.torrent.data.prefs.SettingsRepository
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.engine.NativeEngineClient
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.NotificationChannels
import dev.drift.torrent.platform.RssSyncWorker
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.platform.WatchFolderWorker
import dev.drift.torrent.ui.viewmodel.DriftViewModel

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

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensureCreated(this)
        database = DriftDatabase.getInstance(this)
        settingsRepo = SettingsRepository(this)
        networkGuard = NetworkGuard(this)

        val saveDir = StorageHelper.defaultDownloadDir(this).absolutePath
        val stateDir = StorageHelper.engineStateDir(this).absolutePath
        val nativeClient = NativeEngineClient(saveDir, stateDir)

        engineRepo = DriftEngineRepository(
            context = this,
            engine = nativeClient,
            settingsFlow = settingsRepo.settings,
            networkGuard = networkGuard
        )

        RssSyncWorker.schedulePeriodic(this)
        WatchFolderWorker.schedulePeriodic(this)
    }

    fun createViewModel(): DriftViewModel = DriftViewModel(
        engine = engineRepo.engine,
        snapshotFlow = engineRepo.snapshot,
        settingsFlow = settingsRepo.settings,
        networkFlow = engineRepo.networkState,
        webUiFlow = engineRepo.webUiStatus,
        updateSettingsFn = { transform -> settingsRepo.update(transform) },
        onRequestRefresh = { engineRepo.requestImmediateRefresh() },
        onConfigureWebUiFn = { enabled, port, user, passHash ->
            engineRepo.configureWebUi(enabled, port, user, passHash)
        },
        database = database
    )
}
