package dev.drift.torrent.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Immutable
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import dev.drift.torrent.data.db.DriftDatabase
import dev.drift.torrent.data.db.RemoteProfileEntity
import dev.drift.torrent.data.db.RssFeedEntity
import dev.drift.torrent.data.db.RssItemEntity
import dev.drift.torrent.data.db.SearchIndexerEntity
import dev.drift.torrent.data.db.TorrentTagEntity
import dev.drift.torrent.data.db.TransferLogEntity
import dev.drift.torrent.data.db.WatchedFolderEntity
import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.data.prefs.BackupHelper
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.data.prefs.KeystoreCrypto
import dev.drift.torrent.data.prefs.ProxyOption
import dev.drift.torrent.data.prefs.ThemeMode
import dev.drift.torrent.engine.CreateTorrentResultUi
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.engine.EngineClient
import dev.drift.torrent.engine.FilePriorityModel
import dev.drift.torrent.engine.InspectedTorrentUi
import dev.drift.torrent.engine.SessionSnapshotUi
import dev.drift.torrent.engine.ShareLimitsUi
import dev.drift.torrent.engine.TorrentDetailUi
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.engine.TorrentSummaryUi
import dev.drift.torrent.engine.TorrentVersionModel
import dev.drift.torrent.engine.WebUiStatusUi
import dev.drift.torrent.platform.NetworkState
import dev.drift.torrent.platform.RemoteClient
import dev.drift.torrent.platform.RemoteTorrentItem
import dev.drift.torrent.platform.RssSyncWorker
import dev.drift.torrent.platform.SearchResultItem
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.platform.TorznabClient
import dev.drift.torrent.platform.WatchFolderWorker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class TransferFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    DOWNLOADING("Downloading"),
    SEEDING("Seeding"),
    COMPLETED("Completed"),
    PAUSED("Paused"),
    ERROR("Error")
}

@Immutable
data class RemoteUiState(
    val profileId: Long? = null,
    val rows: List<RemoteTorrentItem> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null
)

enum class TransferSort(val label: String) {
    ADDED_NEWEST("Newest"),
    NAME_ASC("Name"),
    SPEED_DESC("Speed"),
    PROGRESS_DESC("Progress"),
    SIZE_DESC("Size")
}

@Immutable
data class TransfersUiState(
    val snapshot: SessionSnapshotUi = SessionSnapshotUi(),
    val filteredTorrents: List<TorrentSummaryUi> = emptyList(),
    val filter: TransferFilter = TransferFilter.ALL,
    val sort: TransferSort = TransferSort.ADDED_NEWEST,
    val selectedTag: String? = null,
    val availableTags: List<String> = emptyList(),
    val torrentTags: Map<String, List<String>> = emptyMap(),
    val searchQuery: String = "",
    val selectedHash: String? = null,
    val networkState: NetworkState = NetworkState(),
    val settings: AppSettings = AppSettings(),
    val webUiStatus: WebUiStatusUi = WebUiStatusUi(),
    val usingAltLimits: Boolean = false
)

sealed class IncomingAddRequest {
    data class Magnet(val uri: String) : IncomingAddRequest()
    data class TorrentBytes(val bytes: ByteArray) : IncomingAddRequest()
}

sealed class PendingPickerAction {
    data class OpenTorrent(val uri: Uri, val intoDraftOnly: Boolean = false) : PendingPickerAction()
    data class CreateSourceFile(val uri: Uri) : PendingPickerAction()
    data class CreateSourceFolder(val uri: Uri) : PendingPickerAction()
    data class WatchFolder(val uri: Uri) : PendingPickerAction()
    data class ImportBlocklist(val uri: Uri) : PendingPickerAction()
    data class SelectSafExportTree(val uri: Uri) : PendingPickerAction()
    data class BackupDestination(val uri: Uri) : PendingPickerAction()
    data class RestoreBackup(val uri: Uri) : PendingPickerAction()
}

data class AddTorrentDraft(
    val magnetOrUrlInput: String = "",
    val torrentBytes: ByteArray? = null,
    val inspected: InspectedTorrentUi? = null,
    val priorities: List<FilePriorityModel> = emptyList(),
    val saveDir: String = "",
    val tagInput: String = "",
    val sequential: Boolean = false,
    val directPlayRam: Boolean = false,
    val startImmediately: Boolean = true,
    val fetchingUrl: Boolean = false,
    val errorText: String? = null,
    val seedKey: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AddTorrentDraft) return false
        return magnetOrUrlInput == other.magnetOrUrlInput &&
            (if (torrentBytes == null) other.torrentBytes == null else other.torrentBytes != null && torrentBytes.contentEquals(other.torrentBytes)) &&
            inspected == other.inspected &&
            priorities == other.priorities &&
            saveDir == other.saveDir &&
            tagInput == other.tagInput &&
            sequential == other.sequential &&
            directPlayRam == other.directPlayRam &&
            startImmediately == other.startImmediately &&
            fetchingUrl == other.fetchingUrl &&
            errorText == other.errorText &&
            seedKey == other.seedKey
    }

    override fun hashCode(): Int {
        var result = magnetOrUrlInput.hashCode()
        result = 31 * result + (torrentBytes?.contentHashCode() ?: 0)
        result = 31 * result + (inspected?.hashCode() ?: 0)
        result = 31 * result + priorities.hashCode()
        result = 31 * result + saveDir.hashCode()
        result = 31 * result + tagInput.hashCode()
        result = 31 * result + sequential.hashCode()
        result = 31 * result + directPlayRam.hashCode()
        result = 31 * result + startImmediately.hashCode()
        result = 31 * result + fetchingUrl.hashCode()
        result = 31 * result + (errorText?.hashCode() ?: 0)
        result = 31 * result + (seedKey?.hashCode() ?: 0)
        return result
    }
}

data class CreateTorrentDraft(
    val nameOverride: String = "",
    val trackersText: String = "udp://tracker.opentrackr.org:1337/announce",
    val comment: String = "",
    val isPrivate: Boolean = false,
    val startSeeding: Boolean = false,
    val version: TorrentVersionModel = TorrentVersionModel.HYBRID,
    val createdVersion: TorrentVersionModel? = null,
    val pieceSize: Long = 0L,
    val busy: Boolean = false,
    val hashingInFlight: Boolean = false,
    val busyStatus: String = "Hashing pieces…",
    val errorText: String? = null,
    val result: CreateTorrentResultUi? = null
)

class DriftViewModel(
    private val appContext: Context? = null,
    private val engine: EngineClient,
    private val snapshotFlow: StateFlow<SessionSnapshotUi>,
    private val settingsFlow: Flow<AppSettings>,
    private val networkFlow: StateFlow<NetworkState>,
    private val webUiFlow: StateFlow<WebUiStatusUi>,
    private val usingAltLimitsFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val updateSettingsFn: suspend ((AppSettings) -> AppSettings) -> Unit,
    private val onRequestRefresh: () -> Unit = {},
    private val onConfigureWebUiFn: suspend (Boolean, Int, String, String, Boolean, Boolean) -> WebUiStatusUi =
        { _, _, _, _, _, _ -> WebUiStatusUi() },
    private val database: DriftDatabase? = null,
    val defaultSaveDir: String = "",
    val stateDir: String = "",
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val engineInitErrorFlow: StateFlow<String?> = MutableStateFlow(null),
    private val activeTvPairingPinFlow: StateFlow<String?> = MutableStateFlow(null),
    private val safExportFailuresFlow: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap()),
    private val onStartTvPairingPinFn: suspend (String, Int, String, Boolean, Boolean, Long) -> WebUiStatusUi =
        { _, _, _, _, _, _ -> WebUiStatusUi() },
    private val onStopTvPairingPinFn: suspend () -> Unit = {},
    private val onRetrySafExportFn: (String) -> Unit = {},
    private val onCleanupTorrentFn: suspend (String) -> Unit = {},
    private val onFilePrioritiesChangedFn: suspend (String) -> Unit = {}
) : ViewModel() {

    private val _filter = MutableStateFlow(TransferFilter.ALL)
    private val _sort = MutableStateFlow(TransferSort.ADDED_NEWEST)
    private val _selectedTag = MutableStateFlow<String?>(null)
    private val _searchQuery = MutableStateFlow("")
    private val _selectedHash = MutableStateFlow<String?>(null)
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _pendingUnlockNotice = MutableStateFlow<String?>(null)
    val pendingUnlockNotice: StateFlow<String?> = _pendingUnlockNotice.asStateFlow()

    fun showPendingUnlockNotice(msg: String) {
        _pendingUnlockNotice.value = msg
    }

    fun consumePendingUnlockNotice(): String? {
        while (true) {
            val cur = _pendingUnlockNotice.value ?: return null
            if (_pendingUnlockNotice.compareAndSet(cur, null)) return cur
        }
    }

    val engineInitError: StateFlow<String?> = engineInitErrorFlow
    val safExportFailures: StateFlow<Map<String, String>> = safExportFailuresFlow

    private val pendingIntentRef = java.util.concurrent.atomic.AtomicReference<Intent?>(null)
    fun setPendingIntent(intent: Intent) { pendingIntentRef.set(intent) }
    fun takePendingIntent(): Intent? = pendingIntentRef.getAndSet(null)

    private data class PendingPickerEnvelope(
        val action: PendingPickerAction,
        val queuedAtElapsedMs: Long
    )

    private val pendingPickerActionRef = java.util.concurrent.atomic.AtomicReference<PendingPickerEnvelope?>(null)
    fun peekPendingPickerActionForTest(): PendingPickerAction? = pendingPickerActionRef.get()?.action
    fun clearPendingPickerAction(): Boolean = pendingPickerActionRef.getAndSet(null) != null

    fun dispatchPickerAction(context: Context, action: PendingPickerAction) {
        val app = context.applicationContext as? dev.drift.torrent.DriftApplication
        app?.checkAndEnforceRelockSync()
        if (app?.isLockedNow() == true) {
            when (action) {
                is PendingPickerAction.SelectSafExportTree,
                is PendingPickerAction.ImportBlocklist,
                is PendingPickerAction.WatchFolder -> {
                    _pendingUnlockNotice.value = "Session locked — unlock Drift and pick again"
                }
                else -> {
                    pendingPickerActionRef.set(
                        PendingPickerEnvelope(action, android.os.SystemClock.elapsedRealtime())
                    )
                }
            }
            return
        }
        executePickerAction(context, action)
    }

    fun consumePendingPickerAction(context: Context) {
        val app = context.applicationContext as? dev.drift.torrent.DriftApplication
        if (app?.isLockedNow() == true) return
        val env = pendingPickerActionRef.getAndSet(null) ?: return
        if (android.os.SystemClock.elapsedRealtime() - env.queuedAtElapsedMs > 60_000L) {
            _pendingUnlockNotice.value = "Picker result expired — please pick again"
            return
        }
        executePickerAction(context, env.action)
    }

    private fun executePickerAction(context: Context, action: PendingPickerAction) {
        val appCtx = context.applicationContext
        when (action) {
            is PendingPickerAction.OpenTorrent -> openTorrentFromUri(appCtx, action.uri, intoDraftOnly = action.intoDraftOnly)
            is PendingPickerAction.CreateSourceFile -> stageCreateTorrentFile(appCtx, action.uri)
            is PendingPickerAction.CreateSourceFolder -> stageCreateTorrentFolder(appCtx, action.uri)
            is PendingPickerAction.WatchFolder -> handleWatchedFolderPick(appCtx, action.uri)
            is PendingPickerAction.ImportBlocklist -> importBlocklistFromPickedUri(appCtx, action.uri)
            is PendingPickerAction.SelectSafExportTree -> {
                val granted = runCatching {
                    appCtx.contentResolver.takePersistableUriPermission(
                        action.uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }.isSuccess
                if (!granted) {
                    notifyMessage("Could not persist SAF folder permission")
                    return
                }
                updateSettings { it.copy(safExportTreeUri = action.uri.toString()) }
                notifyMessage("SAF export folder updated")
            }
            is PendingPickerAction.BackupDestination -> {
                pendingBackupUri.value = action.uri.toString()
            }
            is PendingPickerAction.RestoreBackup -> loadRestoreBackupFromUri(appCtx, action.uri)
        }
    }

    // Hoisted transient picker/draft/nav state so unmounting DriftApp on biometric relock preserves work in progress.
    val currentTabOrdinal = MutableStateFlow(0)
    val showCreateScreen = MutableStateFlow(false)
    val showEventLogScreen = MutableStateFlow(false)
    val showAddSheet = MutableStateFlow(false)
    val detailFullScreen = MutableStateFlow(false)
    val pendingBackupUri = MutableStateFlow<String?>(null)
    val pendingRestoreBytes = MutableStateFlow<ByteArray?>(null)
    val createSourcePath = MutableStateFlow("")
    val createSourceLabel = MutableStateFlow("")
    val createTempCacheRootPath = MutableStateFlow<String?>(null)

    // Hoisted TV navigation state so biometric relock preserves active TV screen and detail selection.
    val tvSectionOrdinal = MutableStateFlow(0)
    val tvSelectedHash = MutableStateFlow<String?>(null)

    // Hoisted AddTorrentSheet draft state & picker/fetch actions running in viewModelScope.
    val addTorrentDraft = MutableStateFlow(AddTorrentDraft())
    private var addDraftJob: Job? = null
    private val addDraftGen = java.util.concurrent.atomic.AtomicLong(0L)

    fun updateAddTorrentDraft(transform: (AddTorrentDraft) -> AddTorrentDraft) {
        addTorrentDraft.value = transform(addTorrentDraft.value)
    }

    fun onAddDraftManualInput(input: String) {
        addDraftJob?.cancel()
        addDraftJob = null
        val myGen = addDraftGen.incrementAndGet()
        incomingAddRequest.value = null
        addTorrentDraft.value = addTorrentDraft.value.copy(
            magnetOrUrlInput = input,
            fetchingUrl = false,
            errorText = null,
            seedKey = "manual:$myGen"
        )
    }

    fun resetAddTorrentDraft(defaultSaveDir: String = "") {
        addDraftGen.incrementAndGet()
        addDraftJob?.cancel()
        addDraftJob = null
        addTorrentDraft.value = AddTorrentDraft(saveDir = defaultSaveDir)
    }

    fun seedIncomingAddDraft(
        seedKey: String,
        initialMagnet: String?,
        initialTorrentBytes: ByteArray?,
        @Suppress("UNUSED_PARAMETER") defaultSaveDir: String = ""
    ) {
        val currentDraft = addTorrentDraft.value
        if (currentDraft.seedKey == seedKey) return
        addDraftJob?.cancel()
        val myGen = addDraftGen.incrementAndGet()
        // Leave saveDir blank when unset so AddTorrentSheet tracks DataStore customSaveDir dynamically.
        val keepSaveDir = currentDraft.saveDir
        if (initialTorrentBytes != null) {
            addTorrentDraft.value = AddTorrentDraft(
                saveDir = keepSaveDir,
                torrentBytes = initialTorrentBytes,
                directPlayRam = false,
                seedKey = seedKey,
                errorText = null
            )
            addDraftJob = viewModelScope.launch {
                inspectTorrentBytesResult(initialTorrentBytes)
                    .onSuccess { meta ->
                        if (addDraftGen.get() != myGen) return@launch
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            inspected = meta,
                            priorities = List(meta.files.size) { FilePriorityModel.NORMAL },
                            errorText = null
                        )
                    }
                    .onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        if (addDraftGen.get() != myGen) return@launch
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            errorText = err.message ?: "Invalid .torrent file"
                        )
                    }
            }
        } else if (!initialMagnet.isNullOrBlank()) {
            addTorrentDraft.value = AddTorrentDraft(
                saveDir = keepSaveDir,
                magnetOrUrlInput = initialMagnet,
                seedKey = seedKey,
                errorText = null
            )
            addDraftJob = viewModelScope.launch {
                parseMagnetResult(initialMagnet)
                    .onSuccess { meta ->
                        if (addDraftGen.get() != myGen) return@launch
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            inspected = meta,
                            errorText = null
                        )
                    }
                    .onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        if (addDraftGen.get() != myGen) return@launch
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            errorText = err.message ?: "Invalid magnet link"
                        )
                    }
            }
        }
    }

    fun switchAddDraftToMagnetMode() {
        addDraftJob?.cancel()
        val myGen = addDraftGen.incrementAndGet()
        incomingAddRequest.value = null
        addTorrentDraft.value = addTorrentDraft.value.copy(
            torrentBytes = null,
            inspected = null,
            priorities = emptyList(),
            fetchingUrl = false,
            errorText = null,
            seedKey = "manual:$myGen"
        )
    }

    fun openTorrentFromUri(context: Context, uri: Uri, intoDraftOnly: Boolean = false) {
        val appCtx = context.applicationContext
        val myGen = if (intoDraftOnly) {
            addDraftJob?.cancel()
            val gen = addDraftGen.incrementAndGet()
            incomingAddRequest.value = null
            addTorrentDraft.value = addTorrentDraft.value.copy(
                fetchingUrl = false,
                errorText = null,
                seedKey = "file:$gen"
            )
            gen
        } else 0L
        val job = viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    appCtx.contentResolver.openInputStream(uri)?.use {
                        StorageHelper.readBounded(it, 16L * 1024L * 1024L)
                    } ?: error("Unable to read selected file")
                }
            }.onSuccess { bytes ->
                if (intoDraftOnly) {
                    if (addDraftGen.get() != myGen) return@launch
                    val inspectedRes = inspectTorrentBytesResult(bytes)
                    if (addDraftGen.get() != myGen) return@launch
                    inspectedRes.onSuccess { meta ->
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            torrentBytes = bytes,
                            directPlayRam = false,
                            inspected = meta,
                            priorities = List(meta.files.size) { FilePriorityModel.NORMAL },
                            fetchingUrl = false,
                            errorText = null,
                            seedKey = "file:$myGen"
                        )
                    }.onFailure { err ->
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            torrentBytes = bytes,
                            directPlayRam = false,
                            inspected = null,
                            priorities = emptyList(),
                            fetchingUrl = false,
                            errorText = err.message ?: "Invalid .torrent file",
                            seedKey = "file:$myGen"
                        )
                    }
                } else {
                    inspectTorrentBytes(bytes)
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                val msg = err.message ?: "Unable to read .torrent file"
                if (intoDraftOnly) {
                    if (addDraftGen.get() == myGen) {
                        addTorrentDraft.value = addTorrentDraft.value.copy(fetchingUrl = false, errorText = msg)
                    }
                } else {
                    _messages.tryEmit(msg)
                }
            }
        }
        if (intoDraftOnly) addDraftJob = job
    }

    fun fetchTorrentUrlIntoDraft(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        addDraftJob?.cancel()
        val myGen = addDraftGen.incrementAndGet()
        incomingAddRequest.value = null
        addTorrentDraft.value = addTorrentDraft.value.copy(
            fetchingUrl = true,
            errorText = null,
            seedKey = "url:$myGen"
        )
        addDraftJob = viewModelScope.launch {
            try {
                fetchTorrentFromUrl(trimmed)
                    .onSuccess { bytes ->
                        if (addDraftGen.get() != myGen) return@launch
                        inspectTorrentBytesResult(bytes)
                            .onSuccess { meta ->
                                if (addDraftGen.get() != myGen) return@launch
                                addTorrentDraft.value = addTorrentDraft.value.copy(
                                    torrentBytes = bytes,
                                    directPlayRam = false,
                                    inspected = meta,
                                    priorities = List(meta.files.size) { FilePriorityModel.NORMAL },
                                    fetchingUrl = false,
                                    errorText = null
                                )
                            }
                            .onFailure { err ->
                                if (addDraftGen.get() != myGen) return@launch
                                addTorrentDraft.value = addTorrentDraft.value.copy(
                                    fetchingUrl = false,
                                    errorText = err.message ?: "Invalid .torrent file"
                                )
                            }
                    }
                    .onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        if (addDraftGen.get() != myGen) return@launch
                        addTorrentDraft.value = addTorrentDraft.value.copy(
                            fetchingUrl = false,
                            errorText = err.message ?: "Failed to fetch .torrent URL"
                        )
                    }
            } finally {
                if (addDraftGen.get() == myGen && addTorrentDraft.value.fetchingUrl) {
                    addTorrentDraft.value = addTorrentDraft.value.copy(fetchingUrl = false)
                }
            }
        }
    }

    fun addTorrentFromUrlInDraft(
        url: String,
        saveDir: String?,
        sequential: Boolean,
        startNow: Boolean,
        tag: String,
        onAdded: () -> Unit = {}
    ) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        addDraftJob?.cancel()
        val myGen = addDraftGen.incrementAndGet()
        incomingAddRequest.value = null
        addTorrentDraft.value = addTorrentDraft.value.copy(
            fetchingUrl = true,
            errorText = null,
            seedKey = "url:$myGen"
        )
        addDraftJob = viewModelScope.launch {
            try {
                fetchTorrentFromUrl(trimmed)
                    .onSuccess { fetched ->
                        if (addDraftGen.get() != myGen) return@launch
                        addTorrentBytes(
                            bytes = fetched,
                            saveDir = saveDir,
                            priorities = null,
                            sequential = sequential,
                            startNow = startNow,
                            tag = tag
                        )
                        if (addDraftGen.get() == myGen) {
                            addTorrentDraft.value = addTorrentDraft.value.copy(fetchingUrl = false, errorText = null)
                            onAdded()
                        }
                    }
                    .onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        if (addDraftGen.get() == myGen) {
                            addTorrentDraft.value = addTorrentDraft.value.copy(
                                fetchingUrl = false,
                                errorText = err.message ?: "Failed to fetch .torrent URL"
                            )
                        }
                    }
            } finally {
                if (addDraftGen.get() == myGen && addTorrentDraft.value.fetchingUrl) {
                    addTorrentDraft.value = addTorrentDraft.value.copy(fetchingUrl = false)
                }
            }
        }
    }

    // Hoisted blocklist picker action (resolves display name on IO then imports).
    fun importBlocklistFromPickedUri(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        viewModelScope.launch {
            val label = withContext(ioDispatcher) {
                StorageHelper.queryDisplayName(appCtx, uri)
                    ?: uri.lastPathSegment?.substringAfterLast('/')
                    ?: "blocklist"
            }
            importIpBlocklistFromUri(appCtx, uri, label)
        }
    }

    // Hoisted watched folder SAF pick state & action.
    val pendingWatchFolderDialog = MutableStateFlow<Pair<String, String>?>(null)

    fun dismissWatchFolderDialog() {
        pendingWatchFolderDialog.value = null
    }

    fun handleWatchedFolderPick(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        viewModelScope.launch {
            val granted = runCatching {
                appCtx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.isSuccess
            if (!granted) {
                _messages.tryEmit("Could not persist folder permission")
                return@launch
            }
            val label = withContext(ioDispatcher) {
                androidx.documentfile.provider.DocumentFile.fromTreeUri(appCtx, uri)?.name ?: "Watched Folder"
            }
            pendingWatchFolderDialog.value = label to uri.toString()
        }
    }

    // Hoisted CreateTorrentScreen draft state & per-attempt UUID staging/hashing jobs.
    val createTorrentDraft = MutableStateFlow(CreateTorrentDraft())
    private var createStagingJob: Job? = null
    private val createStagingGen = java.util.concurrent.atomic.AtomicLong(0L)
    private var createExitedDuringHash = false
    private var createReplacedStagingDuringHash: String? = null

    fun updateCreateTorrentDraft(transform: (CreateTorrentDraft) -> CreateTorrentDraft) {
        createTorrentDraft.value = transform(createTorrentDraft.value)
    }

    private fun deleteStagingIfOwned(path: String?) {
        if (path.isNullOrBlank()) return
        val ctx = appContext ?: return
        if (!StorageHelper.isCreateTorrentStagingPath(ctx, path)) {
            StorageHelper.unregisterCreateStagingDir(path)
            return
        }
        val target = File(path)
        viewModelScope.launch(ioDispatcher) {
            try {
                runCatching { target.deleteRecursively() }
            } finally {
                StorageHelper.unregisterCreateStagingDir(path)
            }
        }
    }

    fun clearCreateStagingIfMatches(rootPath: String?) {
        if (rootPath.isNullOrBlank()) return
        val draft = createTorrentDraft.value
        if (draft.hashingInFlight) {
            createReplacedStagingDuringHash = rootPath
            return
        }
        deleteStagingIfOwned(rootPath)
        if (createTempCacheRootPath.value == rootPath) {
            createTempCacheRootPath.value = null
            createSourcePath.value = ""
            createSourceLabel.value = ""
        }
    }

    fun cancelCreateStagingAndReset() {
        createStagingGen.incrementAndGet()
        createStagingJob?.cancel()
        createStagingJob = null
        val draft = createTorrentDraft.value
        val activeRoot = createTempCacheRootPath.value
        if (draft.hashingInFlight) {
            createExitedDuringHash = true
        } else {
            deleteStagingIfOwned(activeRoot)
            createTempCacheRootPath.value = null
            createSourcePath.value = ""
            createSourceLabel.value = ""
            createTorrentDraft.value = CreateTorrentDraft()
        }
    }

    fun onFossManualCreatePathChanged(path: String) {
        createStagingGen.incrementAndGet()
        createStagingJob?.cancel()
        createStagingJob = null
        val prevRoot = createTempCacheRootPath.value
        createTempCacheRootPath.value = null
        createSourcePath.value = path
        createSourceLabel.value = ""
        if (!createTorrentDraft.value.hashingInFlight) {
            createTorrentDraft.value = createTorrentDraft.value.copy(busy = false)
            deleteStagingIfOwned(prevRoot)
        } else if (!prevRoot.isNullOrBlank()) {
            createReplacedStagingDuringHash = prevRoot
        }
    }

    override fun onCleared() {
        super.onCleared()
        addDraftGen.incrementAndGet()
        addDraftJob?.cancel()
        createStagingGen.incrementAndGet()
        createStagingJob?.cancel()
        val activeRoot = createTempCacheRootPath.value
        val ctx = appContext
        if (!activeRoot.isNullOrBlank() && ctx != null && StorageHelper.isCreateTorrentStagingPath(ctx, activeRoot)) {
            kotlinx.coroutines.CoroutineScope(ioDispatcher).launch {
                try {
                    runCatching { File(activeRoot).deleteRecursively() }
                } finally {
                    StorageHelper.unregisterCreateStagingDir(activeRoot)
                }
            }
        } else {
            StorageHelper.unregisterCreateStagingDir(activeRoot)
        }
    }

    private fun sanitizeSafSegment(raw: String, fallback: String): String {
        val cleaned = raw
            .replace(Regex("""[/\\:*?"<>|\u0000-\u001F]"""), "_")
            .replace("..", "_")
            .trim { it == '.' || it.isWhitespace() }
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned
    }

    private fun allocateUniqueFile(parent: File, requestedName: String, cacheRoot: File): File {
        val dot = requestedName.lastIndexOf('.')
        val stem = if (dot > 0) requestedName.substring(0, dot) else requestedName
        val ext = if (dot > 0) requestedName.substring(dot) else ""
        var candidate = File(parent, requestedName)
        var suffix = 1
        while (true) {
            if (!StorageHelper.isWithinDir(cacheRoot, candidate)) {
                error("Unsafe destination path outside staging directory")
            }
            if (!candidate.exists() && candidate.createNewFile()) {
                return candidate
            }
            if (suffix > 999) error("Too many filename collisions for '$requestedName'")
            candidate = File(parent, "$stem ($suffix)$ext")
            suffix++
        }
    }

    private fun allocateUniqueDir(parent: File, requestedName: String, cacheRoot: File): File {
        var candidate = File(parent, requestedName)
        var suffix = 1
        while (true) {
            if (!StorageHelper.isWithinDir(cacheRoot, candidate)) {
                error("Unsafe destination directory outside staging directory")
            }
            if (!candidate.exists() && candidate.mkdirs()) {
                return candidate
            }
            if (suffix > 999) error("Too many folder collisions for '$requestedName'")
            candidate = File(parent, "$requestedName ($suffix)")
            suffix++
        }
    }

    private fun copyStreamCheckingSpace(
        input: java.io.InputStream,
        dst: File,
        cacheRoot: File,
        checkActive: () -> Unit = {}
    ) {
        if (!StorageHelper.isWithinDir(cacheRoot, dst)) {
            error("Unsafe destination path outside staging directory")
        }
        dst.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            var bytesSinceCheck = 0L
            while (true) {
                checkActive()
                val n = input.read(buf)
                if (n <= 0) break
                bytesSinceCheck += n
                if (bytesSinceCheck >= 1024L * 1024L) {
                    val free = StorageHelper.availableBytes(cacheRoot.absolutePath)
                    if (free in 0L until (16L * 1024L * 1024L)) {
                        error("Not enough free space to stage source files")
                    }
                    bytesSinceCheck = 0L
                }
                out.write(buf, 0, n)
            }
        }
    }

    fun stageCreateTorrentFile(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        createStagingJob?.cancel()
        val myGen = createStagingGen.incrementAndGet()
        val prevRoot = createTempCacheRootPath.value
        val attemptDir = File(File(appCtx.cacheDir, "create_src"), java.util.UUID.randomUUID().toString())
        StorageHelper.registerCreateStagingDir(attemptDir.absolutePath)
        createStagingJob = viewModelScope.launch {
            createTorrentDraft.value = createTorrentDraft.value.copy(busy = true, busyStatus = "Copying source file…", errorText = null)
            var succeeded = false
            try {
                val res = withContext(ioDispatcher) {
                    attemptDir.mkdirs()
                    val rawName = StorageHelper.queryDisplayName(appCtx, uri)
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                        ?: "payload.bin"
                    val safeName = sanitizeSafSegment(rawName, "payload.bin")
                    val free = StorageHelper.availableBytes(attemptDir.absolutePath)
                    if (free in 0L until (16L * 1024L * 1024L)) {
                        error("Not enough free space to stage source file")
                    }
                    val dst = allocateUniqueFile(attemptDir, safeName, attemptDir)
                    appCtx.contentResolver.openInputStream(uri)?.use { input ->
                        copyStreamCheckingSpace(input, dst, attemptDir) {
                            coroutineContext.ensureActive()
                        }
                    } ?: error("Cannot read selected file")
                    Triple(attemptDir.absolutePath, dst.absolutePath, rawName)
                }
                if (createStagingGen.get() != myGen) return@launch
                createTempCacheRootPath.value = res.first
                createSourcePath.value = res.second
                createSourceLabel.value = res.third
                createTorrentDraft.value = createTorrentDraft.value.copy(errorText = null)
                if (!prevRoot.isNullOrBlank() && prevRoot != res.first && StorageHelper.isCreateTorrentStagingPath(appCtx, prevRoot)) {
                    withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
                        try {
                            runCatching { File(prevRoot).deleteRecursively() }
                        } finally {
                            StorageHelper.unregisterCreateStagingDir(prevRoot)
                        }
                    }
                }
                succeeded = true
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (createStagingGen.get() == myGen) {
                    createTorrentDraft.value = createTorrentDraft.value.copy(errorText = t.message)
                }
            } finally {
                if (!succeeded) {
                    withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
                        try {
                            runCatching { attemptDir.deleteRecursively() }
                        } finally {
                            StorageHelper.unregisterCreateStagingDir(attemptDir.absolutePath)
                        }
                    }
                }
                if (createStagingGen.get() == myGen) {
                    createTorrentDraft.value = createTorrentDraft.value.copy(busy = false)
                }
            }
        }
    }

    fun stageCreateTorrentFolder(context: Context, treeUri: Uri) {
        val appCtx = context.applicationContext
        createStagingJob?.cancel()
        val myGen = createStagingGen.incrementAndGet()
        val prevRoot = createTempCacheRootPath.value
        val attemptDir = File(File(appCtx.cacheDir, "create_src"), java.util.UUID.randomUUID().toString())
        StorageHelper.registerCreateStagingDir(attemptDir.absolutePath)
        createStagingJob = viewModelScope.launch {
            createTorrentDraft.value = createTorrentDraft.value.copy(busy = true, busyStatus = "Copying folder contents…", errorText = null)
            var succeeded = false
            try {
                val res = withContext(ioDispatcher) {
                    val rootDoc = androidx.documentfile.provider.DocumentFile.fromTreeUri(appCtx, treeUri)
                        ?: error("Cannot open folder")
                    attemptDir.mkdirs()
                    val rawFolder = rootDoc.name ?: "folder"
                    val folderName = sanitizeSafSegment(rawFolder, "folder")
                    val targetDir = allocateUniqueDir(attemptDir, folderName, attemptDir)
                    val checkActive = { coroutineContext.ensureActive() }
                    fun copyDoc(doc: androidx.documentfile.provider.DocumentFile, dstDir: File) {
                        checkActive()
                        doc.listFiles().forEach { child ->
                            checkActive()
                            val rawChild = child.name ?: error("Folder contains an unnamed unreadable entry")
                            val nm = sanitizeSafSegment(rawChild, "item")
                            if (child.isDirectory) {
                                val childDst = allocateUniqueDir(dstDir, nm, attemptDir)
                                copyDoc(child, childDst)
                            } else if (child.isFile) {
                                val uniqueDst = allocateUniqueFile(dstDir, nm, attemptDir)
                                val input = appCtx.contentResolver.openInputStream(child.uri)
                                    ?: error("Cannot read '$rawChild' in selected folder")
                                input.use { copyStreamCheckingSpace(it, uniqueDst, attemptDir, checkActive) }
                            }
                        }
                    }
                    copyDoc(rootDoc, targetDir)
                    Triple(attemptDir.absolutePath, targetDir.absolutePath, rawFolder)
                }
                if (createStagingGen.get() != myGen) return@launch
                createTempCacheRootPath.value = res.first
                createSourcePath.value = res.second
                createSourceLabel.value = "Folder: ${res.third}"
                createTorrentDraft.value = createTorrentDraft.value.copy(errorText = null)
                if (!prevRoot.isNullOrBlank() && prevRoot != res.first && StorageHelper.isCreateTorrentStagingPath(appCtx, prevRoot)) {
                    withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
                        try {
                            runCatching { File(prevRoot).deleteRecursively() }
                        } finally {
                            StorageHelper.unregisterCreateStagingDir(prevRoot)
                        }
                    }
                }
                succeeded = true
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (createStagingGen.get() == myGen) {
                    createTorrentDraft.value = createTorrentDraft.value.copy(errorText = t.message)
                }
            } finally {
                if (!succeeded) {
                    withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
                        try {
                            runCatching { attemptDir.deleteRecursively() }
                        } finally {
                            StorageHelper.unregisterCreateStagingDir(attemptDir.absolutePath)
                        }
                    }
                }
                if (createStagingGen.get() == myGen) {
                    createTorrentDraft.value = createTorrentDraft.value.copy(busy = false)
                }
            }
        }
    }

    fun runCreateTorrent(context: Context) {
        val appCtx = context.applicationContext
        val srcTrimmed = createSourcePath.value.trim()
        if (srcTrimmed.isEmpty()) return
        if (StorageHelper.isInternalAppPrivatePath(appCtx, srcTrimmed, allowCreateStaging = true)) {
            createTorrentDraft.value = createTorrentDraft.value.copy(
                errorText = "Cannot create a torrent from internal app-private files"
            )
            return
        }
        val snapDraft = createTorrentDraft.value
        val activeRootPath = createTempCacheRootPath.value
        val activeCacheRoot = activeRootPath?.let { File(it) }
        createExitedDuringHash = false
        createReplacedStagingDuringHash = null
        createTorrentDraft.value = snapDraft.copy(
            busy = true,
            hashingInFlight = true,
            busyStatus = "Hashing pieces…",
            errorText = null
        )
        viewModelScope.launch {
            try {
                val outDir = StorageHelper.defaultDownloadDir(appCtx)
                val srcFile = File(srcTrimmed)
                val rawBase = snapDraft.nameOverride.ifBlank { srcFile.name.ifBlank { "torrent" } }
                val baseName = sanitizeSafSegment(rawBase, "torrent")
                val effectiveNameOverride = if (snapDraft.nameOverride.isNotBlank()) baseName else null
                var outFile = File(outDir, "$baseName.torrent")
                var suffix = 1
                while (outFile.exists() && suffix <= 999) {
                    outFile = File(outDir, "$baseName ($suffix).torrent")
                    suffix++
                }
                if (!StorageHelper.isWithinDir(outDir, outFile)) {
                    createTorrentDraft.value = createTorrentDraft.value.copy(errorText = "Invalid torrent name")
                    return@launch
                }
                val trackers = snapDraft.trackersText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                createTorrent(
                    sourcePath = srcFile.absolutePath,
                    outputPath = outFile.absolutePath,
                    pieceLength = snapDraft.pieceSize,
                    trackers = trackers,
                    comment = snapDraft.comment.ifBlank { null },
                    isPrivate = snapDraft.isPrivate,
                    nameOverride = effectiveNameOverride,
                    version = snapDraft.version
                ).onSuccess { res ->
                    createTorrentDraft.value = createTorrentDraft.value.copy(
                        result = res,
                        createdVersion = snapDraft.version
                    )
                    val postResult = runCatching {
                        withContext(ioDispatcher) {
                            StorageHelper.exportToPublicDownloads(appCtx, outFile)
                            if (snapDraft.startSeeding) {
                                val torrentBytes = outFile.readBytes()
                                val expectedName = effectiveNameOverride ?: srcFile.name
                                val saveRoot = if (activeCacheRoot != null || expectedName != srcFile.name) {
                                    val dst = File(outDir, expectedName)
                                    if (!StorageHelper.isWithinDir(outDir, dst)) {
                                        error("Unsafe destination path for seeding")
                                    }
                                    if (dst.exists()) {
                                        error("Destination '${dst.name}' already exists; refusing to overwrite")
                                    }
                                    val free = StorageHelper.availableBytes(outDir.absolutePath)
                                    if (free in 0L until (res.totalBytes + 16L * 1024L * 1024L)) {
                                        error("Not enough free space to copy source for seeding")
                                    }
                                    if (srcFile.isDirectory) {
                                        if (!srcFile.copyRecursively(dst, overwrite = false)) {
                                            error("Failed to copy directory contents for seeding")
                                        }
                                    } else {
                                        srcFile.copyTo(dst, overwrite = false)
                                    }
                                    outDir.absolutePath
                                } else {
                                    srcFile.parentFile?.absolutePath ?: outDir.absolutePath
                                }
                                addTorrentBytes(
                                    bytes = torrentBytes,
                                    saveDir = saveRoot,
                                    priorities = null,
                                    sequential = false,
                                    startNow = true,
                                    recheckAfterAdd = true
                                )
                            }
                            if (activeRootPath != null && StorageHelper.isCreateTorrentStagingPath(appCtx, activeRootPath)) {
                                try {
                                    activeCacheRoot?.deleteRecursively()
                                } finally {
                                    StorageHelper.unregisterCreateStagingDir(activeRootPath)
                                }
                            }
                        }
                    }
                    if (postResult.isSuccess) {
                        if (activeRootPath != null && createTempCacheRootPath.value == activeRootPath) {
                            createTempCacheRootPath.value = null
                            createSourcePath.value = ""
                            createSourceLabel.value = ""
                        }
                        _messages.tryEmit("Created ${outFile.name}")
                    } else {
                        createTorrentDraft.value = createTorrentDraft.value.copy(
                            errorText = "Created .torrent, but post-processing failed: ${postResult.exceptionOrNull()?.message}"
                        )
                    }
                }.onFailure { err ->
                    createTorrentDraft.value = createTorrentDraft.value.copy(
                        errorText = err.message ?: "Failed to create torrent"
                    )
                }
            } finally {
                val exitedDuringHash = createExitedDuringHash
                val replacedRoot = createReplacedStagingDuringHash
                createExitedDuringHash = false
                createReplacedStagingDuringHash = null
                val rootsToClean = listOfNotNull(
                    replacedRoot,
                    activeRootPath.takeIf { exitedDuringHash }
                ).distinct()
                for (root in rootsToClean) {
                    if (StorageHelper.isCreateTorrentStagingPath(appCtx, root)) {
                        withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
                            try {
                                runCatching { File(root).deleteRecursively() }
                            } finally {
                                StorageHelper.unregisterCreateStagingDir(root)
                            }
                        }
                    } else {
                        StorageHelper.unregisterCreateStagingDir(root)
                    }
                }
                if (exitedDuringHash) {
                    createTempCacheRootPath.value = null
                    createSourcePath.value = ""
                    createSourceLabel.value = ""
                    createTorrentDraft.value = CreateTorrentDraft()
                } else {
                    createTorrentDraft.value = createTorrentDraft.value.copy(busy = false, hashingInFlight = false)
                }
            }
        }
    }

    fun loadRestoreBackupFromUri(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    appCtx.contentResolver.openInputStream(uri)?.use {
                        StorageHelper.readBounded(it, 16L * 1024L * 1024L)
                    } ?: error("Cannot read backup file")
                }
            }.onSuccess { bytes ->
                pendingRestoreBytes.value = bytes
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Backup read failed")
            }
        }
    }

    val incomingAddRequest = MutableStateFlow<IncomingAddRequest?>(null)
    val selectedDetail: MutableStateFlow<TorrentDetailUi?> = MutableStateFlow(null)

    private var detailRefreshJob: Job? = null
    private var searchJob: Job? = null
    private var remoteRefreshJob: Job? = null

    private val _searchResults = MutableStateFlow<List<SearchResultItem>>(emptyList())
    val searchResults: StateFlow<List<SearchResultItem>> = _searchResults.asStateFlow()
    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _remoteUiState = MutableStateFlow(RemoteUiState())
    val remoteUiState: StateFlow<RemoteUiState> = _remoteUiState.asStateFlow()

    private val _remoteTorrents = MutableStateFlow<List<RemoteTorrentItem>>(emptyList())
    val remoteTorrents: StateFlow<List<RemoteTorrentItem>> = _remoteTorrents.asStateFlow()

    private val _activeRemoteProfileId = MutableStateFlow<Long?>(null)
    val activeRemoteProfileId: StateFlow<Long?> = _activeRemoteProfileId.asStateFlow()

    private val _isLoadingRemote = MutableStateFlow(false)
    val isLoadingRemote: StateFlow<Boolean> = _isLoadingRemote.asStateFlow()

    private val _searchQueryInput = MutableStateFlow("")
    val searchQueryInput: StateFlow<String> = _searchQueryInput.asStateFlow()
    fun setSearchQueryInput(q: String) { _searchQueryInput.value = q }

    val activeTvPairingPin: StateFlow<String?> = activeTvPairingPinFlow

    fun retrySafExport(infoHash: String) = onRetrySafExportFn(infoHash)

    init {
        viewModelScope.launch {
            engineInitErrorFlow.collect { err ->
                if (!err.isNullOrBlank()) {
                    _messages.tryEmit("Engine failed to start: $err")
                }
            }
        }
    }

    private val allTagsFlow: Flow<List<TorrentTagEntity>> =
        database?.torrentTagDao()?.observeAll() ?: flowOf(emptyList())

    private val filterInputs = combine(_filter, _sort, _selectedTag, _searchQuery, _selectedHash) { f, s, tag, q, h ->
        FilterInputs(f, s, tag, q, h)
    }

    val uiState: StateFlow<TransfersUiState> = combine(
        snapshotFlow,
        filterInputs,
        settingsFlow,
        combine(networkFlow, webUiFlow, usingAltLimitsFlow, allTagsFlow) { n, w, alt, tags ->
            ExtraInputs(n, w, alt, tags)
        }
    ) { snap, fi, settings, extra ->
        val tagsByHash = extra.tags.groupBy({ it.infoHash }, { it.tag })
        val availableTags = extra.tags.map { it.tag }.distinct().sorted()
        val q = fi.query.trim().lowercase()
        val filtered = snap.torrents
            .filter { t ->
                val statusOk = when (fi.filter) {
                    TransferFilter.ALL -> true
                    TransferFilter.ACTIVE -> t.state.isActive
                    TransferFilter.DOWNLOADING -> t.state == TorrentStatus.DOWNLOADING || t.state == TorrentStatus.FETCHING_METADATA
                    TransferFilter.SEEDING -> t.state == TorrentStatus.SEEDING
                    TransferFilter.COMPLETED -> t.state == TorrentStatus.COMPLETED
                    TransferFilter.PAUSED -> t.state == TorrentStatus.PAUSED ||
                        t.state == TorrentStatus.CONSTRAINT_PAUSED ||
                        t.state == TorrentStatus.BLOCKED_BY_VPN ||
                        t.state == TorrentStatus.QUEUED
                    TransferFilter.ERROR -> t.state == TorrentStatus.ERROR
                }
                val tagOk = fi.selectedTag == null || tagsByHash[t.infoHash]?.contains(fi.selectedTag) == true
                val textOk = q.isEmpty() || t.name.lowercase().contains(q) || t.infoHash.contains(q)
                statusOk && tagOk && textOk
            }
            .let { list ->
                when (fi.sort) {
                    TransferSort.ADDED_NEWEST -> list.sortedByDescending { it.addedAtEpochSecs }
                    TransferSort.NAME_ASC -> list.sortedBy { it.name.lowercase() }
                    TransferSort.SPEED_DESC -> list.sortedByDescending { it.downloadSpeedBps + it.uploadSpeedBps }
                    TransferSort.PROGRESS_DESC -> list.sortedByDescending { it.progress }
                    TransferSort.SIZE_DESC -> list.sortedByDescending { it.totalBytes }
                }
            }
        TransfersUiState(
            snapshot = snap,
            filteredTorrents = filtered,
            filter = fi.filter,
            sort = fi.sort,
            selectedTag = fi.selectedTag,
            availableTags = availableTags,
            torrentTags = tagsByHash,
            searchQuery = fi.query,
            selectedHash = fi.selectedHash,
            networkState = extra.net,
            settings = settings,
            webUiStatus = extra.webUi,
            usingAltLimits = extra.usingAlt
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TransfersUiState())

    val rssFeeds: StateFlow<List<RssFeedEntity>> = (database?.rssFeedDao()?.observeAll() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val rssItems: StateFlow<List<RssItemEntity>> = (database?.rssItemDao()?.observeRecent() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val watchedFolders: StateFlow<List<WatchedFolderEntity>> = (database?.watchedFolderDao()?.observeAll() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val searchIndexers: StateFlow<List<SearchIndexerEntity>> = (database?.searchIndexerDao()?.observeAll() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val remoteProfiles: StateFlow<List<RemoteProfileEntity>> = (database?.remoteProfileDao()?.observeAll() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val transferLogs: StateFlow<List<TransferLogEntity>> = (database?.transferLogDao()?.observeRecent() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setFilter(filter: TransferFilter) { _filter.value = filter }
    fun setSort(sort: TransferSort) { _sort.value = sort }
    fun setSelectedTag(tag: String?) { _selectedTag.value = tag }
    fun setSearchQuery(q: String) { _searchQuery.value = q }
    fun selectTorrent(hash: String?) {
        val prev = _selectedHash.value
        _selectedHash.value = hash
        if (prev != hash) {
            selectedDetail.value = null
        }
        refreshSelectedDetail()
    }

    fun inspectMagnet(uri: String) {
        incomingAddRequest.value = IncomingAddRequest.Magnet(uri)
    }

    fun inspectTorrentBytes(bytes: ByteArray) {
        incomingAddRequest.value = IncomingAddRequest.TorrentBytes(bytes)
    }

    fun consumeIncomingAdd() {
        incomingAddRequest.value = null
    }

    fun refreshSelectedDetail() {
        val hash = _selectedHash.value ?: run {
            detailRefreshJob?.cancel()
            detailRefreshJob = null
            selectedDetail.value = null
            return
        }
        detailRefreshJob?.cancel()
        detailRefreshJob = viewModelScope.launch {
            val detail = withContext(ioDispatcher) { runCatching { engine.torrentDetail(hash) }.getOrNull() }
            if (_selectedHash.value == hash) {
                selectedDetail.value = detail
            }
        }
    }

    suspend fun refreshSelectedDetailSuspend(hash: String) {
        val detail = withContext(ioDispatcher) { runCatching { engine.torrentDetail(hash) }.getOrNull() }
        if (_selectedHash.value == hash) {
            selectedDetail.value = detail
        }
    }

    suspend fun parseMagnetResult(uri: String): Result<InspectedTorrentUi> =
        withContext(ioDispatcher) { runCatching { engine.parseMagnet(uri) } }

    suspend fun inspectTorrentBytesResult(bytes: ByteArray): Result<InspectedTorrentUi> =
        withContext(ioDispatcher) { runCatching { engine.inspectTorrentBytes(bytes) } }

    suspend fun fetchTorrentFromUrl(url: String, blockPrivateIps: Boolean = true): Result<ByteArray> =
        withContext(ioDispatcher) {
            runCatching { engine.fetchUrlGated(url, 16L * 1024L * 1024L, blockPrivateIps) }
        }

    fun addMagnet(
        uri: String,
        saveDir: String? = null,
        sequential: Boolean = false,
        startNow: Boolean = true,
        tag: String = "",
        directPlayRam: Boolean = false
    ) {
        viewModelScope.launch {
            runCatching {
                val cleanSave = saveDir?.trim()?.takeIf { it.isNotBlank() }
                if (cleanSave != null && appContext != null &&
                    StorageHelper.isInternalAppPrivatePath(appContext, cleanSave)
                ) {
                    error("Cannot save torrents inside Drift's private app storage")
                }
                val hash = withContext(ioDispatcher) {
                    if (directPlayRam) {
                        engine.addDirectPlayMagnet(uri, uiState.value.settings.directPlayRamMb)
                    } else {
                        engine.addMagnet(uri, cleanSave, sequential, startNow)
                    }
                }
                if (tag.isNotBlank()) {
                    withContext(ioDispatcher) { database?.torrentTagDao()?.insert(TorrentTagEntity(hash, tag.trim())) }
                }
            }.onSuccess {
                onRequestRefresh()
                _messages.tryEmit(if (directPlayRam) "Added in RAM (Direct Play)" else "Magnet added")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Failed to add magnet")
            }
        }
    }

    fun addTorrentBytes(
        bytes: ByteArray,
        saveDir: String? = null,
        priorities: List<FilePriorityModel>? = null,
        sequential: Boolean = false,
        startNow: Boolean = true,
        tag: String = "",
        recheckAfterAdd: Boolean = false
    ) {
        viewModelScope.launch {
            runCatching {
                val cleanSave = saveDir?.trim()?.takeIf { it.isNotBlank() }
                if (cleanSave != null && appContext != null &&
                    StorageHelper.isInternalAppPrivatePath(appContext, cleanSave)
                ) {
                    error("Cannot save torrents inside Drift's private app storage")
                }
                val hash = withContext(ioDispatcher) {
                    val added = engine.addTorrentBytes(bytes, cleanSave, priorities, sequential, startNow)
                    if (recheckAfterAdd) {
                        engine.recheck(added)
                    }
                    added
                }
                if (tag.isNotBlank()) {
                    withContext(ioDispatcher) { database?.torrentTagDao()?.insert(TorrentTagEntity(hash, tag.trim())) }
                }
            }.onSuccess {
                onRequestRefresh()
                _messages.tryEmit("Torrent added")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Failed to add torrent")
            }
        }
    }

    fun pause(hash: String) = engineAction("Paused") { engine.pause(hash) }
    fun resume(hash: String) = engineAction("Resumed") { engine.resume(hash) }
    fun pauseAll() = engineAction("All paused") { engine.pauseAll() }
    fun resumeAll() = engineAction("All resumed") { engine.resumeAll() }

    fun batchPause(hashes: Set<String>) = engineAction("Paused ${hashes.size}") {
        hashes.forEach { engine.pause(it) }
    }

    fun batchResume(hashes: Set<String>) = engineAction("Resumed ${hashes.size}") {
        hashes.forEach { engine.resume(it) }
    }

    private suspend fun cleanupRemovedTorrents(hashes: Collection<String>) {
        if (hashes.isEmpty()) return
        withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
            hashes.forEach { h -> runCatching { onCleanupTorrentFn(h) } }
            runCatching {
                database?.withTransaction {
                    hashes.forEach { h ->
                        database.torrentTagDao().deleteForHash(h)
                        database.exportedTorrentDao().deleteForHash(h)
                        database.exportedFileDao().deleteForHash(h)
                        database.safExportAttemptDao().deleteForHash(h)
                    }
                }
            }
        }
    }

    fun batchRemove(hashes: Set<String>, deleteFiles: Boolean) {
        viewModelScope.launch {
            val removed = mutableListOf<String>()
            var firstError: Throwable? = null
            try {
                withContext(ioDispatcher) {
                    for (h in hashes) {
                        runCatching { engine.remove(h, deleteFiles) }
                            .onSuccess { removed.add(h) }
                            .onFailure { if (firstError == null) firstError = it }
                    }
                }
            } finally {
                cleanupRemovedTorrents(removed)
            }
            if (_selectedHash.value in removed) {
                _selectedHash.value = null
                selectedDetail.value = null
            }
            onRequestRefresh()
            if (firstError == null) {
                _messages.tryEmit("Removed ${removed.size} torrents")
            } else {
                _messages.tryEmit("Removed ${removed.size}/${hashes.size} (${firstError?.message ?: "error"})")
            }
        }
    }

    private fun launchDb(errorMsg: String = "Storage write failed", block: suspend () -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            try {
                block()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                android.util.Log.e("DriftViewModel", errorMsg, t)
                _messages.tryEmit(t.message ?: errorMsg)
            }
        }
    }

    fun batchTag(hashes: Set<String>, tag: String) {
        val clean = tag.trim()
        if (clean.isEmpty()) return
        launchDb("Failed to tag torrents") {
            hashes.forEach { database?.torrentTagDao()?.insert(TorrentTagEntity(it, clean)) }
            _messages.tryEmit("Tagged ${hashes.size} with '$clean'")
        }
    }

    fun addTag(infoHash: String, tag: String) {
        val clean = tag.trim()
        if (clean.isEmpty()) return
        launchDb("Failed to add tag") {
            database?.torrentTagDao()?.insert(TorrentTagEntity(infoHash, clean))
        }
    }

    fun removeTag(infoHash: String, tag: String) {
        launchDb("Failed to remove tag") {
            database?.torrentTagDao()?.delete(TorrentTagEntity(infoHash, tag))
        }
    }

    fun remove(hash: String, deleteFiles: Boolean) {
        viewModelScope.launch {
            var removed = false
            runCatching {
                try {
                    withContext(ioDispatcher) {
                        engine.remove(hash, deleteFiles)
                        removed = true
                    }
                } finally {
                    if (removed) {
                        cleanupRemovedTorrents(listOf(hash))
                    }
                }
            }
                .onSuccess {
                    if (_selectedHash.value == hash) {
                        _selectedHash.value = null
                        selectedDetail.value = null
                    }
                    onRequestRefresh()
                    _messages.tryEmit(if (deleteFiles) "Removed torrent & files" else "Removed torrent")
                }
                .onFailure { _messages.tryEmit(it.message ?: "Remove failed") }
        }
    }

    fun moveTorrentStorage(hash: String, newDir: String) =
        engineAction("Moved storage") {
            val clean = newDir.trim()
            if (appContext != null && StorageHelper.isInternalAppPrivatePath(appContext, clean)) {
                error("Cannot move torrents inside Drift's private app storage")
            }
            engine.moveTorrentStorage(hash, clean)
        }

    fun setSequential(hash: String, sequential: Boolean) =
        engineAction(null) { engine.setSequential(hash, sequential) }

    fun setSuperSeeding(hash: String, enabled: Boolean) =
        engineAction(if (enabled) "Super-seeding enabled" else "Super-seeding disabled") {
            engine.setSuperSeeding(hash, enabled)
        }

    fun setFilePriorities(hash: String, priorities: List<FilePriorityModel>) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    engine.setFilePriorities(hash, priorities)
                    if (priorities.any { it != FilePriorityModel.SKIP }) {
                        onFilePrioritiesChangedFn(hash)
                    }
                }
            }
                .onSuccess {
                    onRequestRefresh()
                    refreshSelectedDetail()
                    _messages.tryEmit("File priorities updated")
                }
                .onFailure { _messages.tryEmit(it.message ?: "Action failed") }
        }
    }

    fun setTorrentLimits(hash: String, dlBps: Long, ulBps: Long) =
        engineAction("Speed limits updated") { engine.setTorrentLimits(hash, dlBps, ulBps) }

    fun setShareLimits(hash: String, limits: ShareLimitsUi) =
        engineAction("Seeding rules updated") { engine.setShareLimits(hash, limits) }

    fun addTracker(hash: String, url: String) =
        engineAction("Tracker added") { engine.addTracker(hash, url) }

    fun removeTracker(hash: String, url: String) =
        engineAction("Tracker removed") { engine.removeTracker(hash, url) }

    fun forceReannounce(hash: String) =
        engineAction("Reannounced to trackers") { engine.forceReannounce(hash) }

    fun recheck(hash: String) =
        engineAction("Piece recheck started") { engine.recheck(hash) }

    suspend fun streamUrl(hash: String, fileIndex: Int): Result<String> =
        withContext(ioDispatcher) { runCatching { engine.streamUrl(hash, fileIndex) } }

    suspend fun createLanCastUrl(hash: String, fileIndex: Int): Result<String> =
        withContext(ioDispatcher) {
            runCatching {
                val lanIp = appContext?.let { DriftEngineRepository.localIpv4Address(it) }
                    ?: error("No LAN Wi-Fi/Ethernet interface available")
                engine.createLanCastUrl(lanIp, hash, fileIndex, 3600L)
            }
        }

    suspend fun exportTorrentBytes(hash: String): Result<ByteArray> =
        withContext(ioDispatcher) { runCatching { engine.exportTorrentBytes(hash) } }

    suspend fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?,
        version: TorrentVersionModel = TorrentVersionModel.V1
    ): Result<CreateTorrentResultUi> = withContext(ioDispatcher) {
        runCatching {
            if (appContext != null && StorageHelper.isInternalAppPrivatePath(appContext, sourcePath, allowCreateStaging = true)) {
                error("Cannot create a torrent from Drift's private app storage")
            }
            if (appContext != null && StorageHelper.isInternalAppPrivatePath(appContext, outputPath)) {
                error("Cannot save a .torrent file inside Drift's private app storage")
            }
            engine.createTorrent(sourcePath, outputPath, pieceLength, trackers, comment, isPrivate, nameOverride, version)
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            runCatching { updateSettingsFn(transform) }
                .onFailure { err -> _messages.tryEmit(err.message ?: "Failed to save settings") }
        }
    }

    fun updateSettingsWithMessage(successMessage: String, transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            runCatching { updateSettingsFn(transform) }
                .onSuccess { _messages.tryEmit(successMessage) }
                .onFailure { err -> _messages.tryEmit(err.message ?: "Failed to save settings") }
        }
    }

    fun importIpBlocklistFromUri(context: Context, uri: Uri, displayName: String) {
        viewModelScope.launch {
            runCatching {
                val baseDir = File(stateDir.ifBlank { context.filesDir.absolutePath })
                val tmpFile = File(baseDir, "ip_blocklist.dat.tmp")
                val outFile = File(baseDir, "ip_blocklist.dat")
                val maxBytes = 64L * 1024L * 1024L
                withContext(ioDispatcher) {
                    baseDir.mkdirs()
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tmpFile.outputStream().use { output ->
                                val buf = ByteArray(16 * 1024)
                                var total = 0L
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    total += n
                                    if (total > maxBytes) {
                                        error("Blocklist file exceeds 64 MiB limit")
                                    }
                                    output.write(buf, 0, n)
                                }
                            }
                        } ?: error("Cannot read blocklist file")
                        val count = engine.loadIpBlocklistFile(tmpFile.absolutePath)
                        if (!tmpFile.renameTo(outFile)) {
                            tmpFile.copyTo(outFile, overwrite = true)
                            tmpFile.delete()
                        }
                        updateSettingsFn {
                            it.copy(
                                ipBlocklistName = "$displayName ($count ranges)",
                                ipBlocklistPath = outFile.absolutePath
                            )
                        }
                        count
                    } catch (t: Throwable) {
                        tmpFile.delete()
                        throw t
                    }
                }
            }.onSuccess { count ->
                onRequestRefresh()
                _messages.tryEmit("Loaded $count IP blocklist ranges")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Blocklist import failed")
            }
        }
    }

    fun importIpBlocklist(name: String, rulesText: String) {
        viewModelScope.launch {
            val count = withContext(ioDispatcher) { engine.loadIpBlocklist(rulesText) }
            updateSettingsFn { it.copy(ipBlocklistName = "$name ($count ranges)") }
            onRequestRefresh()
            _messages.tryEmit("Loaded $count IP blocklist ranges")
        }
    }

    fun configureWebUi(
        enabled: Boolean,
        port: Int,
        username: String,
        rawPassword: String?,
        useTls: Boolean,
        bindLanOnly: Boolean
    ) {
        viewModelScope.launch {
            runCatching {
                val cur = settingsFlow.first()
                val hash = if (enabled && !rawPassword.isNullOrBlank()) {
                    withContext(ioDispatcher) { engine.hashWebUiPassword(rawPassword) }
                } else {
                    cur.webUiPasswordHash
                }
                if (enabled && hash.isBlank()) {
                    error("Set a password before enabling the LAN WebUI")
                }
                val status = onConfigureWebUiFn(enabled, port, username, hash, useTls, bindLanOnly)
                updateSettingsFn {
                    it.copy(
                        webUiEnabled = status.running,
                        webUiPort = port,
                        webUiUsername = username,
                        webUiPasswordHash = hash,
                        webUiUseTls = useTls,
                        webUiBindLanOnly = bindLanOnly
                    )
                }
                status
            }.onSuccess {
                val proto = if (it.useTls) "HTTPS" else "HTTP"
                _messages.tryEmit(if (it.running) "WebUI active ($proto port ${it.port})" else "WebUI stopped")
            }.onFailure {
                _messages.tryEmit(it.message ?: "WebUI configuration failed")
            }
        }
    }

    /**
     * Starts an ephemeral LAN WebUI pairing session with an in-memory PIN that expires after
     * 10 minutes and never overwrites the persisted `webUiPasswordHash` in DataStore.
     */
    fun startTvPairingPin(
        pin: String,
        port: Int,
        username: String,
        useTls: Boolean,
        bindLanOnly: Boolean,
        ttlMs: Long = 10 * 60 * 1000L
    ) {
        viewModelScope.launch {
            runCatching {
                onStartTvPairingPinFn(pin, port, username, useTls, bindLanOnly, ttlMs)
            }.onSuccess { status ->
                _messages.tryEmit("Temporary pairing PIN active for 10 min (port ${status.port})")
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Failed to start TV pairing PIN")
            }
        }
    }

    fun stopTvPairingPin(
        @Suppress("UNUSED_PARAMETER") port: Int = 0,
        @Suppress("UNUSED_PARAMETER") username: String = "",
        @Suppress("UNUSED_PARAMETER") useTls: Boolean = true,
        @Suppress("UNUSED_PARAMETER") bindLanOnly: Boolean = true
    ) {
        viewModelScope.launch {
            runCatching { onStopTvPairingPinFn() }
            _messages.tryEmit("TV pairing session ended")
        }
    }

    fun runSearch(query: String) {
        if (query.isBlank()) return
        searchJob?.cancel()
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            _isSearching.value = true
            try {
                val (results, errors) = withContext(ioDispatcher) {
                    val indexers = database?.searchIndexerDao()?.getEnabled().orEmpty()
                    val all = mutableListOf<SearchResultItem>()
                    val errs = mutableListOf<String>()
                    for (idx in indexers) {
                        runCatching {
                            TorznabClient.search(engine, idx, query) { oldEnc, newEnc ->
                                viewModelScope.launch(ioDispatcher) {
                                    runCatching { database?.searchIndexerDao()?.updateApiKeyEncIfMatches(idx.id, oldEnc, newEnc) }
                                }
                            }
                        }
                            .onSuccess { all.addAll(it) }
                            .onFailure { errs.add("${idx.name}: ${it.message ?: "failed"}") }
                    }
                    all.sortedByDescending { it.seeders } to errs
                }
                if (kotlin.coroutines.coroutineContext[Job] === searchJob) {
                    _searchResults.value = results
                    if (errors.isNotEmpty()) {
                        _messages.tryEmit("Search error — ${errors.first()}")
                    } else if (results.isEmpty()) {
                        _messages.tryEmit("No results (check configured indexers)")
                    }
                }
            } finally {
                if (kotlin.coroutines.coroutineContext[Job] === searchJob) {
                    _isSearching.value = false
                }
            }
        }
        searchJob = job
        job.start()
    }

    fun addSearchIndexer(name: String, baseUrl: String, kind: String, apiKey: String) {
        launchDb("Failed to save search indexer") {
            val cleanUrl = baseUrl.trim()
            if (!cleanUrl.startsWith("https://", true) && !cleanUrl.startsWith("http://", true)) {
                _messages.tryEmit("Indexer URL must use https:// or http://")
                return@launchDb
            }
            val enc = if (apiKey.isNotBlank()) {
                KeystoreCrypto.encryptResult(apiKey, aad = "indexer_api_key").getOrElse { err ->
                    _messages.tryEmit("Keystore encryption failed: ${err.message}")
                    return@launchDb
                }
            } else {
                ""
            }
            database?.searchIndexerDao()?.insert(
                SearchIndexerEntity(name = name.trim(), baseUrl = cleanUrl, kind = kind, apiKeyEnc = enc)
            )
            _messages.tryEmit("Indexer '$name' saved")
        }
    }

    fun deleteSearchIndexer(indexer: SearchIndexerEntity) {
        launchDb("Failed to delete search indexer") { database?.searchIndexerDao()?.delete(indexer) }
    }

    fun addRemoteProfile(name: String, baseUrl: String, username: String, password: String, flavor: String, pin: String) {
        launchDb("Failed to save remote server") {
            val cleanUrl = baseUrl.trim()
            val cleanPin = pin.trim()
            RemoteClient.validateBaseUrlSecurity(cleanUrl, cleanPin)?.let { err ->
                _messages.tryEmit(err)
                return@launchDb
            }
            val enc = if (password.isNotBlank()) {
                KeystoreCrypto.encryptResult(password, aad = "remote_profile_password").getOrElse { err ->
                    _messages.tryEmit("Keystore encryption failed: ${err.message}")
                    return@launchDb
                }
            } else {
                ""
            }
            database?.remoteProfileDao()?.insert(
                RemoteProfileEntity(
                    name = name.trim(),
                    baseUrl = cleanUrl,
                    username = username.trim(),
                    passwordEnc = enc,
                    apiFlavor = flavor,
                    pinnedCertSha256 = cleanPin
                )
            )
            _messages.tryEmit("Remote server saved")
        }
    }

    fun deleteRemoteProfile(profile: RemoteProfileEntity) {
        launchDb("Failed to delete remote server") {
            database?.remoteProfileDao()?.delete(profile)
            if (_activeRemoteProfileId.value == profile.id) {
                remoteRefreshJob?.cancel()
                _activeRemoteProfileId.value = null
                _remoteTorrents.value = emptyList()
                _isLoadingRemote.value = false
                _remoteUiState.value = RemoteUiState()
            }
        }
    }

    fun selectAndRefreshRemoteProfile(profile: RemoteProfileEntity) {
        if (_activeRemoteProfileId.value != profile.id) {
            _remoteTorrents.value = emptyList()
            _remoteUiState.value = RemoteUiState(profileId = profile.id, rows = emptyList(), loading = true, error = null)
        }
        _activeRemoteProfileId.value = profile.id
        refreshRemoteProfile(profile)
    }

    fun refreshRemoteProfile(profile: RemoteProfileEntity) {
        val switching = _activeRemoteProfileId.value != profile.id
        _activeRemoteProfileId.value = profile.id
        remoteRefreshJob?.cancel()
        val prevRows = if (switching) emptyList() else _remoteUiState.value.rows
        _remoteTorrents.value = prevRows
        _isLoadingRemote.value = true
        _remoteUiState.value = RemoteUiState(profileId = profile.id, rows = prevRows, loading = true, error = null)
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val res = withContext(ioDispatcher) {
                    RemoteClient.listTorrents(engine, profile) { oldEnc, newEnc ->
                        viewModelScope.launch(ioDispatcher) {
                            runCatching { database?.remoteProfileDao()?.updatePasswordEncIfMatches(profile.id, oldEnc, newEnc) }
                        }
                    }
                }
                if (kotlin.coroutines.coroutineContext[Job] === remoteRefreshJob &&
                    _activeRemoteProfileId.value == profile.id
                ) {
                    res.onSuccess { rows ->
                        _remoteTorrents.value = rows
                        _remoteUiState.value = RemoteUiState(profileId = profile.id, rows = rows, loading = false, error = null)
                    }.onFailure { err ->
                        val msg = err.message ?: "Remote connection failed"
                        _remoteTorrents.value = emptyList()
                        _remoteUiState.value = RemoteUiState(profileId = profile.id, rows = emptyList(), loading = false, error = msg)
                        _messages.tryEmit(msg)
                    }
                }
            } finally {
                if (kotlin.coroutines.coroutineContext[Job] === remoteRefreshJob &&
                    _activeRemoteProfileId.value == profile.id
                ) {
                    _isLoadingRemote.value = false
                    if (_remoteUiState.value.loading) {
                        _remoteUiState.value = _remoteUiState.value.copy(loading = false)
                    }
                }
            }
        }
        remoteRefreshJob = job
        job.start()
    }

    fun performRemoteAction(profile: RemoteProfileEntity, hash: String, action: String) {
        viewModelScope.launch {
            val res = withContext(ioDispatcher) {
                RemoteClient.remoteAction(engine, profile, hash, action) { oldEnc, newEnc ->
                    viewModelScope.launch(ioDispatcher) {
                        runCatching { database?.remoteProfileDao()?.updatePasswordEncIfMatches(profile.id, oldEnc, newEnc) }
                    }
                }
            }
            res.onSuccess {
                _messages.tryEmit("Remote $action sent")
                if (_activeRemoteProfileId.value == profile.id) {
                    refreshRemoteProfile(profile)
                }
            }.onFailure {
                _messages.tryEmit(it.message ?: "Remote $action failed")
            }
        }
    }

    fun clearLogs() {
        launchDb("Failed to clear logs") { database?.transferLogDao()?.clear() }
    }

    suspend fun exportEncryptedBackup(passphrase: String): Result<ByteArray> = withContext(ioDispatcher) {
        runCatching {
            val s = settingsFlow.first()
            if (s.proxyPasswordDecryptFailed) {
                error("Cannot export backup while saved proxy password could not be decrypted")
            }
            val magnets = snapshotFlow.value.torrents.mapNotNull { t ->
                engine.torrentDetail(t.infoHash)?.magnetUri
            }
            val tags = database?.torrentTagDao()?.getAll().orEmpty().map { it.infoHash to it.tag }
            val feeds = JSONArray().apply {
                database?.rssFeedDao()?.getAll().orEmpty().forEach { f ->
                    put(
                        JSONObject().put("title", f.title).put("url", f.url)
                            .put("includeRegex", f.includeRegex).put("excludeRegex", f.excludeRegex)
                            .put("autoDownload", f.autoDownload).put("refreshMinutes", f.refreshMinutes)
                    )
                }
            }
            val folders = JSONArray().apply {
                database?.watchedFolderDao()?.getAll().orEmpty().forEach { w ->
                    put(
                        JSONObject().put("label", w.label).put("uriOrPath", w.uriOrPath)
                            .put("isSafUri", w.isSafUri).put("autoStart", w.autoStart)
                            .put("deleteSourceAfterAdd", w.deleteSourceAfterAdd)
                    )
                }
            }
            val indexers = JSONArray().apply {
                database?.searchIndexerDao()?.getAll().orEmpty().forEach { i ->
                    val apiKey = if (i.apiKeyEnc.isNotBlank()) {
                        KeystoreCrypto.decryptResult(i.apiKeyEnc, aad = "indexer_api_key").getOrThrow()
                    } else {
                        ""
                    }
                    put(
                        JSONObject().put("name", i.name).put("baseUrl", i.baseUrl)
                            .put("kind", i.kind).put("apiKey", apiKey)
                    )
                }
            }
            val remotes = JSONArray().apply {
                database?.remoteProfileDao()?.getAll().orEmpty().forEach { p ->
                    val pass = if (p.passwordEnc.isNotBlank()) {
                        KeystoreCrypto.decryptResult(p.passwordEnc, aad = "remote_profile_password").getOrThrow()
                    } else {
                        ""
                    }
                    put(
                        JSONObject().put("name", p.name).put("baseUrl", p.baseUrl)
                            .put("username", p.username).put("password", pass)
                            .put("apiFlavor", p.apiFlavor).put("pinnedCertSha256", p.pinnedCertSha256)
                    )
                }
            }
            val json = BackupHelper.serializePayload(s, magnets, tags, feeds, folders, indexers, remotes)
            BackupHelper.encryptBackup(json, passphrase)
        }
    }

    fun exportBackupToUri(context: Context, uri: Uri, passphrase: String) {
        val appCtx = context.applicationContext
        viewModelScope.launch {
            exportEncryptedBackup(passphrase)
                .onSuccess { blob ->
                    val writeRes = runCatching {
                        withContext(ioDispatcher) {
                            appCtx.contentResolver.openOutputStream(uri)?.use { it.write(blob) }
                                ?: error("Cannot open backup destination")
                        }
                    }
                    writeRes
                        .onSuccess {
                            _messages.tryEmit("Encrypted backup saved (${StorageHelper.formatBytes(blob.size.toLong())})")
                        }
                        .onFailure { _messages.tryEmit(it.message ?: "Backup write failed") }
                }
                .onFailure { _messages.tryEmit(it.message ?: "Backup failed") }
        }
    }

    private fun isHttpOrHttpsUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
    }

    private fun optNonNullString(obj: JSONObject, key: String, fallback: String = ""): String =
        if (!obj.has(key) || obj.isNull(key)) fallback else obj.optString(key, fallback)

    private data class BackupFeedDto(
        val title: String,
        val url: String,
        val includeRegex: String,
        val excludeRegex: String,
        val autoDownload: Boolean,
        val refreshMinutes: Int
    )

    private data class BackupFolderDto(
        val label: String,
        val uriOrPath: String,
        val isSafUri: Boolean,
        val autoStart: Boolean,
        val deleteSourceAfterAdd: Boolean
    )

    private data class BackupIndexerDto(
        val name: String,
        val baseUrl: String,
        val kind: String,
        val apiKey: String
    )

    private data class BackupRemoteDto(
        val name: String,
        val baseUrl: String,
        val username: String,
        val password: String,
        val apiFlavor: String,
        val pinnedCertSha256: String
    )

    fun restoreEncryptedBackup(blob: ByteArray, passphrase: String) {
        viewModelScope.launch {
            var restoredLang: String? = null
            var newDisabledFolderCount = 0
            var securityDowngradesBlocked = false
            runCatching {
                withContext(ioDispatcher) {
                    val jsonStr = BackupHelper.decryptBackup(blob, passphrase).getOrThrow()
                    val root = JSONObject(jsonStr)
                    val sObj = root.optJSONObject("settings")

                    // Parse & validate ALL JSON arrays into DTOs before mutating DataStore or Room.
                    val magnets = buildList {
                        root.optJSONArray("magnets")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                if (!arr.isNull(i)) add(arr.getString(i))
                            }
                        }
                    }
                    val tags = buildList {
                        root.optJSONArray("tags")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val hash = optNonNullString(o, "infoHash").trim()
                                val tag = optNonNullString(o, "tag").trim()
                                if (hash.isNotEmpty() && tag.isNotEmpty()) add(hash to tag)
                            }
                        }
                    }
                    val feeds = buildList {
                        root.optJSONArray("feeds")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val feedUrl = optNonNullString(o, "url").trim()
                                if (isHttpOrHttpsUrl(feedUrl)) {
                                    add(
                                        BackupFeedDto(
                                            title = optNonNullString(o, "title", feedUrl).ifBlank { feedUrl },
                                            url = feedUrl,
                                            includeRegex = optNonNullString(o, "includeRegex"),
                                            excludeRegex = optNonNullString(o, "excludeRegex"),
                                            autoDownload = o.optBoolean("autoDownload", false),
                                            refreshMinutes = o.optInt("refreshMinutes", 30).coerceIn(15, 1440)
                                        )
                                    )
                                }
                            }
                        }
                    }
                    val folders = buildList {
                        root.optJSONArray("watchFolders")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val uriOrPath = optNonNullString(o, "uriOrPath").trim()
                                if (uriOrPath.isNotEmpty()) {
                                    add(
                                        BackupFolderDto(
                                            label = optNonNullString(o, "label", uriOrPath).ifBlank { uriOrPath },
                                            uriOrPath = uriOrPath,
                                            isSafUri = o.optBoolean("isSafUri", true),
                                            autoStart = o.optBoolean("autoStart", true),
                                            deleteSourceAfterAdd = o.optBoolean("deleteSourceAfterAdd", false)
                                        )
                                    )
                                }
                            }
                        }
                    }
                    val indexers = buildList {
                        root.optJSONArray("indexers")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val baseUrl = optNonNullString(o, "baseUrl").trim()
                                if (isHttpOrHttpsUrl(baseUrl)) {
                                    add(
                                        BackupIndexerDto(
                                            name = optNonNullString(o, "name", baseUrl).ifBlank { baseUrl },
                                            baseUrl = baseUrl,
                                            kind = optNonNullString(o, "kind", "TORZNAB"),
                                            apiKey = optNonNullString(o, "apiKey")
                                        )
                                    )
                                }
                            }
                        }
                    }
                    val remotes = buildList {
                        root.optJSONArray("remoteProfiles")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val baseUrl = optNonNullString(o, "baseUrl").trim()
                                val pin = optNonNullString(o, "pinnedCertSha256").trim()
                                if (RemoteClient.validateBaseUrlSecurity(baseUrl, pin) == null) {
                                    add(
                                        BackupRemoteDto(
                                            name = optNonNullString(o, "name", baseUrl).ifBlank { baseUrl },
                                            baseUrl = baseUrl,
                                            username = optNonNullString(o, "username"),
                                            password = optNonNullString(o, "password"),
                                            apiFlavor = optNonNullString(o, "apiFlavor", "QBT_V2"),
                                            pinnedCertSha256 = pin
                                        )
                                    )
                                }
                            }
                        }
                    }

                    if (sObj != null) {
                        updateSettingsFn { cur ->
                            val nextLang = optNonNullString(sObj, "appLanguageTag", cur.appLanguageTag)
                            restoredLang = nextLang
                            val nextRatio = sObj.optDouble("defaultMaxRatio", cur.defaultMaxRatio)
                                .takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: cur.defaultMaxRatio

                            val parsedEnc = runCatching {
                                EncryptionOption.valueOf(optNonNullString(sObj, "encryption", cur.encryption.name))
                            }.getOrDefault(cur.encryption)
                            // Never silently downgrade MSE/PE encryption strength.
                            val nextEnc = if (parsedEnc.ordinal < cur.encryption.ordinal) {
                                securityDowngradesBlocked = true
                                cur.encryption
                            } else {
                                parsedEnc
                            }

                            val nextProxyKind = runCatching {
                                ProxyOption.valueOf(optNonNullString(sObj, "proxyKind", cur.proxyKind.name))
                            }.getOrDefault(cur.proxyKind)
                            val nextProxyHost = optNonNullString(sObj, "proxyHost", cur.proxyHost).trim()
                            val nextProxyPort = sObj.optInt("proxyPort", cur.proxyPort).coerceIn(1, 65535)
                            val downgradeBlocked = cur.proxyKind != ProxyOption.NONE && nextProxyKind == ProxyOption.NONE
                            val effectiveProxyKind = if (downgradeBlocked) {
                                securityDowngradesBlocked = true
                                cur.proxyKind
                            } else {
                                nextProxyKind
                            }
                            val effectiveHost = if (downgradeBlocked) cur.proxyHost else nextProxyHost
                            val effectivePort = if (downgradeBlocked) cur.proxyPort else nextProxyPort
                            val actuallyChangedEndpoint = effectiveProxyKind != cur.proxyKind ||
                                effectiveHost != cur.proxyHost ||
                                effectivePort != cur.proxyPort

                            // Preserve full proxy credentials when a NONE downgrade is blocked;
                            // never leak existing Keystore creds to a different proxy host.
                            val nextProxyUser = when {
                                downgradeBlocked -> cur.proxyUsername
                                sObj.has("proxyUsername") && !sObj.isNull("proxyUsername") -> optNonNullString(sObj, "proxyUsername")
                                actuallyChangedEndpoint -> ""
                                else -> cur.proxyUsername
                            }
                            val nextProxyPass = when {
                                downgradeBlocked -> cur.proxyPassword
                                sObj.has("proxyPassword") && !sObj.isNull("proxyPassword") -> optNonNullString(sObj, "proxyPassword")
                                actuallyChangedEndpoint -> ""
                                else -> cur.proxyPassword
                            }
                            val nextHasSavedPass = when {
                                downgradeBlocked -> cur.hasSavedProxyPassword
                                sObj.has("proxyPassword") && !sObj.isNull("proxyPassword") -> nextProxyPass.isNotEmpty()
                                actuallyChangedEndpoint -> false
                                else -> cur.hasSavedProxyPassword
                            }

                            val nextAnon = cur.anonymousMode || sObj.optBoolean("anonymousMode", cur.anonymousMode)
                            val nextHttpsOnly = cur.httpsOnlyTrackers || sObj.optBoolean("httpsOnlyTrackers", cur.httpsOnlyTrackers)
                            val nextProxyPeers = if (cur.proxyKind != ProxyOption.NONE && cur.proxyPeers) true else sObj.optBoolean("proxyPeers", cur.proxyPeers)
                            val nextProxyTrackers = if (cur.proxyKind != ProxyOption.NONE && cur.proxyTrackers) true else sObj.optBoolean("proxyTrackers", cur.proxyTrackers)
                            val nextProxyHostnames = if (cur.proxyKind != ProxyOption.NONE && cur.proxyHostnames) true else sObj.optBoolean("proxyHostnames", cur.proxyHostnames)

                            cur.copy(
                                themeMode = runCatching { ThemeMode.valueOf(optNonNullString(sObj, "themeMode", cur.themeMode.name)) }.getOrDefault(cur.themeMode),
                                dynamicColor = sObj.optBoolean("dynamicColor", cur.dynamicColor),
                                amoledBlack = sObj.optBoolean("amoledBlack", cur.amoledBlack),
                                appLanguageTag = nextLang,
                                // Preserve stricter local privacy & kill-switch settings on restore.
                                vpnOnlyMode = cur.vpnOnlyMode || sObj.optBoolean("vpnOnlyMode", cur.vpnOnlyMode),
                                encryption = nextEnc,
                                anonymousMode = nextAnon,
                                httpsOnlyTrackers = nextHttpsOnly,
                                proxyKind = effectiveProxyKind,
                                proxyHost = effectiveHost,
                                proxyPort = effectivePort,
                                proxyUsername = nextProxyUser,
                                proxyPassword = nextProxyPass,
                                hasSavedProxyPassword = nextHasSavedPass,
                                proxyPeers = nextProxyPeers,
                                proxyTrackers = nextProxyTrackers,
                                proxyHostnames = nextProxyHostnames,
                                proxyKillSwitch = cur.proxyKillSwitch || sObj.optBoolean("proxyKillSwitch", cur.proxyKillSwitch),
                                listenPort = sObj.optInt("listenPort", cur.listenPort).coerceIn(0, 65535),
                                enableDht = sObj.optBoolean("enableDht", cur.enableDht),
                                enablePex = sObj.optBoolean("enablePex", cur.enablePex),
                                enableUtp = sObj.optBoolean("enableUtp", cur.enableUtp),
                                enableUpnp = sObj.optBoolean("enableUpnp", cur.enableUpnp),
                                enableLsd = sObj.optBoolean("enableLsd", cur.enableLsd),
                                enableWebSeeds = sObj.optBoolean("enableWebSeeds", cur.enableWebSeeds),
                                downloadLimitBps = sObj.optLong("downloadLimitBps", cur.downloadLimitBps).coerceAtLeast(0L),
                                uploadLimitBps = sObj.optLong("uploadLimitBps", cur.uploadLimitBps).coerceAtLeast(0L),
                                maxActiveDownloads = sObj.optInt("maxActiveDownloads", cur.maxActiveDownloads).coerceIn(1, 50),
                                maxActiveSeeds = sObj.optInt("maxActiveSeeds", cur.maxActiveSeeds).coerceIn(1, 50),
                                defaultMaxRatio = nextRatio,
                                defaultMaxSeedMinutes = sObj.optLong("defaultMaxSeedMinutes", cur.defaultMaxSeedMinutes).coerceIn(0L, 1_000_000L),
                                wifiOnly = sObj.optBoolean("wifiOnly", cur.wifiOnly),
                                chargingOnly = sObj.optBoolean("chargingOnly", cur.chargingOnly),
                                pauseOnLowBattery = sObj.optBoolean("pauseOnLowBattery", cur.pauseOnLowBattery),
                                startOnBoot = sObj.optBoolean("startOnBoot", cur.startOnBoot),
                                autoShutdownWhenDone = sObj.optBoolean("autoShutdownWhenDone", cur.autoShutdownWhenDone),
                                schedulerEnabled = sObj.optBoolean("schedulerEnabled", cur.schedulerEnabled),
                                schedulerStartHour = sObj.optInt("schedulerStartHour", cur.schedulerStartHour).coerceIn(0, 23),
                                schedulerEndHour = sObj.optInt("schedulerEndHour", cur.schedulerEndHour).coerceIn(0, 23),
                                schedulerDaysMask = sObj.optInt("schedulerDaysMask", cur.schedulerDaysMask) and 0b1111111,
                                schedulerAltDlKbps = sObj.optLong("schedulerAltDlKbps", cur.schedulerAltDlKbps).coerceAtLeast(0L),
                                schedulerAltUlKbps = sObj.optLong("schedulerAltUlKbps", cur.schedulerAltUlKbps).coerceAtLeast(0L),
                                directPlayRamMb = sObj.optInt("directPlayRamMb", cur.directPlayRamMb).coerceIn(16, 512)
                            )
                        }
                    }

                    database?.withTransaction {
                        tags.forEach { (hash, tag) ->
                            database.torrentTagDao().insert(TorrentTagEntity(hash, tag))
                        }
                        val existingUrls = database.rssFeedDao().getAll().map { it.url }.toMutableSet()
                        feeds.forEach { f ->
                            if (existingUrls.add(f.url)) {
                                database.rssFeedDao().insert(
                                    RssFeedEntity(
                                        title = f.title,
                                        url = f.url,
                                        includeRegex = f.includeRegex,
                                        excludeRegex = f.excludeRegex,
                                        autoDownload = f.autoDownload,
                                        refreshMinutes = f.refreshMinutes
                                    )
                                )
                            }
                        }
                        val folderDao = database.watchedFolderDao()
                        folders.forEach { wf ->
                            val existing = folderDao.findByUri(wf.uriOrPath)
                            val preserveEnabled = existing?.enabled ?: false
                            val preserveDeleteSource = existing?.deleteSourceAfterAdd ?: wf.deleteSourceAfterAdd
                            if (!preserveEnabled) newDisabledFolderCount++
                            folderDao.upsertPreservingId(
                                WatchedFolderEntity(
                                    label = wf.label,
                                    uriOrPath = wf.uriOrPath,
                                    isSafUri = wf.isSafUri,
                                    autoStart = wf.autoStart,
                                    deleteSourceAfterAdd = preserveDeleteSource,
                                    enabled = preserveEnabled
                                )
                            )
                        }
                        indexers.forEach { idx ->
                            val enc = if (idx.apiKey.isNotBlank()) {
                                KeystoreCrypto.encryptResult(idx.apiKey, aad = "indexer_api_key").getOrThrow()
                            } else ""
                            database.searchIndexerDao().insert(
                                SearchIndexerEntity(
                                    name = idx.name,
                                    baseUrl = idx.baseUrl,
                                    kind = idx.kind,
                                    apiKeyEnc = enc
                                )
                            )
                        }
                        val existingKeys = database.remoteProfileDao().getAll()
                            .map { Triple(it.baseUrl, it.username, it.apiFlavor) }
                            .toMutableSet()
                        remotes.forEach { rp ->
                            val key = Triple(rp.baseUrl, rp.username, rp.apiFlavor)
                            if (existingKeys.add(key)) {
                                val enc = if (rp.password.isNotBlank()) {
                                    KeystoreCrypto.encryptResult(rp.password, aad = "remote_profile_password").getOrThrow()
                                } else ""
                                database.remoteProfileDao().insert(
                                    RemoteProfileEntity(
                                        name = rp.name,
                                        baseUrl = rp.baseUrl,
                                        username = rp.username,
                                        passwordEnc = enc,
                                        apiFlavor = rp.apiFlavor,
                                        pinnedCertSha256 = rp.pinnedCertSha256
                                    )
                                )
                            }
                        }
                    }

                    magnets.forEach { m ->
                        runCatching { engine.addMagnet(m, null, false, false) }
                    }
                }
            }.onSuccess {
                restoredLang?.let { tag ->
                    if (appContext != null) {
                        withContext(Dispatchers.Main) {
                            val locales = if (tag.isBlank()) {
                                LocaleListCompat.getEmptyLocaleList()
                            } else {
                                LocaleListCompat.forLanguageTags(tag)
                            }
                            AppCompatDelegate.setApplicationLocales(locales)
                        }
                    }
                }
                onRequestRefresh()
                val notes = buildList {
                    if (newDisabledFolderCount > 0) add("review & re-enable $newDisabledFolderCount watch folder(s)")
                    if (securityDowngradesBlocked) add("stricter local privacy settings preserved")
                }
                val msg = if (notes.isEmpty()) "Encrypted backup restored" else "Backup restored (${notes.joinToString("; ")})"
                _messages.tryEmit(msg)
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "Restore failed (wrong passphrase?)")
            }
        }
    }

    fun addRssFeed(feed: RssFeedEntity, syncNow: Boolean = true) {
        launchDb("Failed to save RSS feed") {
            val dao = database?.rssFeedDao()
            if (feed.id != 0L) dao?.update(feed) else dao?.insert(feed)
            if (syncNow) {
                appContext?.let { RssSyncWorker.runNow(it, force = true) }
            }
        }
    }

    fun deleteRssFeed(feed: RssFeedEntity) {
        launchDb("Failed to delete RSS feed") {
            database?.rssItemDao()?.deleteForFeed(feed.id)
            database?.rssFeedDao()?.delete(feed)
        }
    }

    fun addWatchedFolder(folder: WatchedFolderEntity, scanNow: Boolean = true) {
        launchDb("Failed to save watch folder") {
            database?.watchedFolderDao()?.upsertPreservingId(folder)
            if (scanNow) {
                appContext?.let { WatchFolderWorker.runNow(it) }
            }
        }
    }

    fun toggleWatchedFolder(folder: WatchedFolderEntity, enabled: Boolean) {
        launchDb("Failed to update watch folder") {
            database?.watchedFolderDao()?.update(folder.copy(enabled = enabled))
            if (enabled) {
                appContext?.let { WatchFolderWorker.runNow(it) }
            }
        }
    }

    fun deleteWatchedFolder(folder: WatchedFolderEntity) {
        launchDb("Failed to delete watch folder") {
            if (folder.isSafUri) {
                runCatching {
                    appContext?.contentResolver?.releasePersistableUriPermission(
                        Uri.parse(folder.uriOrPath),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
            }
            database?.watchedImportedDao()?.deleteForFolder(folder.id)
            database?.watchedFolderDao()?.delete(folder)
        }
    }

    fun showMessage(msg: String) = _messages.tryEmit(msg)
    fun notifyMessage(msg: String) = _messages.tryEmit(msg)

    private fun engineAction(successMessage: String?, block: () -> Unit) {
        viewModelScope.launch {
            runCatching { withContext(ioDispatcher) { block() } }
                .onSuccess {
                    onRequestRefresh()
                    refreshSelectedDetail()
                    if (successMessage != null) _messages.tryEmit(successMessage)
                }
                .onFailure { _messages.tryEmit(it.message ?: "Action failed") }
        }
    }

    private data class FilterInputs(
        val filter: TransferFilter,
        val sort: TransferSort,
        val selectedTag: String?,
        val query: String,
        val selectedHash: String?
    )

    private data class ExtraInputs(
        val net: NetworkState,
        val webUi: WebUiStatusUi,
        val usingAlt: Boolean,
        val tags: List<TorrentTagEntity>
    )
}
