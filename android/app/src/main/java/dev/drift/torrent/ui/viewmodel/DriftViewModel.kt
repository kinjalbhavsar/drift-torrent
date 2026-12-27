package dev.drift.torrent.ui.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.drift.torrent.data.db.DriftDatabase
import dev.drift.torrent.data.db.RssFeedEntity
import dev.drift.torrent.data.db.RssItemEntity
import dev.drift.torrent.data.db.WatchedFolderEntity
import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.engine.CreateTorrentResultUi
import dev.drift.torrent.engine.EngineClient
import dev.drift.torrent.engine.FilePriorityModel
import dev.drift.torrent.engine.InspectedTorrentUi
import dev.drift.torrent.engine.SessionSnapshotUi
import dev.drift.torrent.engine.ShareLimitsUi
import dev.drift.torrent.engine.TorrentDetailUi
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.engine.TorrentSummaryUi
import dev.drift.torrent.engine.WebUiStatusUi
import dev.drift.torrent.platform.NetworkState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TransferFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    DOWNLOADING("Downloading"),
    SEEDING("Seeding"),
    COMPLETED("Completed"),
    PAUSED("Paused")
}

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
    val searchQuery: String = "",
    val selectedHash: String? = null,
    val networkState: NetworkState = NetworkState(),
    val settings: AppSettings = AppSettings(),
    val webUiStatus: WebUiStatusUi = WebUiStatusUi()
)

class DriftViewModel(
    private val engine: EngineClient,
    private val snapshotFlow: StateFlow<SessionSnapshotUi>,
    private val settingsFlow: Flow<AppSettings>,
    private val networkFlow: StateFlow<NetworkState>,
    private val webUiFlow: StateFlow<WebUiStatusUi>,
    private val updateSettingsFn: suspend ((AppSettings) -> AppSettings) -> Unit,
    private val onRequestRefresh: () -> Unit = {},
    private val onConfigureWebUiFn: suspend (Boolean, Int, String, String) -> WebUiStatusUi = { _, _, _, _ -> WebUiStatusUi() },
    private val database: DriftDatabase? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _filter = MutableStateFlow(TransferFilter.ALL)
    private val _sort = MutableStateFlow(TransferSort.ADDED_NEWEST)
    private val _searchQuery = MutableStateFlow("")
    private val _selectedHash = MutableStateFlow<String?>(null)
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    val selectedDetail: MutableStateFlow<TorrentDetailUi?> = MutableStateFlow(null)

    private val filterInputs = combine(_filter, _sort, _searchQuery, _selectedHash) { f, s, q, h ->
        FilterInputs(f, s, q, h)
    }

    val uiState: StateFlow<TransfersUiState> = combine(
        snapshotFlow,
        filterInputs,
        settingsFlow,
        networkFlow,
        webUiFlow
    ) { snap, fi, settings, net, webUi ->
        val q = fi.query.trim().lowercase()
        val filtered = snap.torrents
            .filter { t ->
                val statusOk = when (fi.filter) {
                    TransferFilter.ALL -> true
                    TransferFilter.ACTIVE -> t.state.isActive
                    TransferFilter.DOWNLOADING -> t.state == TorrentStatus.DOWNLOADING || t.state == TorrentStatus.FETCHING_METADATA
                    TransferFilter.SEEDING -> t.state == TorrentStatus.SEEDING
                    TransferFilter.COMPLETED -> t.state == TorrentStatus.COMPLETED
                    TransferFilter.PAUSED -> t.state == TorrentStatus.PAUSED || t.state == TorrentStatus.BLOCKED_BY_VPN
                }
                val textOk = q.isEmpty() || t.name.lowercase().contains(q) || t.infoHash.contains(q)
                statusOk && textOk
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
            searchQuery = fi.query,
            selectedHash = fi.selectedHash,
            networkState = net,
            settings = settings,
            webUiStatus = webUi
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TransfersUiState())

    val rssFeeds: StateFlow<List<RssFeedEntity>> = (database?.rssFeedDao()?.observeAll() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val rssItems: StateFlow<List<RssItemEntity>> = (database?.rssItemDao()?.observeRecent() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val watchedFolders: StateFlow<List<WatchedFolderEntity>> = (database?.watchedFolderDao()?.observeAll() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setFilter(filter: TransferFilter) { _filter.value = filter }
    fun setSort(sort: TransferSort) { _sort.value = sort }
    fun setSearchQuery(q: String) { _searchQuery.value = q }
    fun selectTorrent(hash: String?) {
        _selectedHash.value = hash
        refreshSelectedDetail()
    }

    fun refreshSelectedDetail() {
        val hash = _selectedHash.value ?: run {
            selectedDetail.value = null
            return
        }
        viewModelScope.launch {
            val detail = withContext(ioDispatcher) { runCatching { engine.torrentDetail(hash) }.getOrNull() }
            selectedDetail.value = detail
        }
    }

    suspend fun inspectMagnet(uri: String): Result<InspectedTorrentUi> =
        withContext(ioDispatcher) { runCatching { engine.parseMagnet(uri) } }

    suspend fun inspectTorrentBytes(bytes: ByteArray): Result<InspectedTorrentUi> =
        withContext(ioDispatcher) { runCatching { engine.inspectTorrentBytes(bytes) } }

    fun addMagnet(uri: String, saveDir: String? = null, sequential: Boolean = false, startNow: Boolean = true) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) { engine.addMagnet(uri, saveDir, sequential, startNow) }
            }.onSuccess {
                onRequestRefresh()
                _messages.tryEmit("Magnet added")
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
        startNow: Boolean = true
    ) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    engine.addTorrentBytes(bytes, saveDir, priorities, sequential, startNow)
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
    fun remove(hash: String, deleteFiles: Boolean) {
        viewModelScope.launch {
            runCatching { withContext(ioDispatcher) { engine.remove(hash, deleteFiles) } }
                .onSuccess {
                    if (_selectedHash.value == hash) _selectedHash.value = null
                    onRequestRefresh()
                    _messages.tryEmit(if (deleteFiles) "Removed torrent & files" else "Removed torrent")
                }
                .onFailure { _messages.tryEmit(it.message ?: "Remove failed") }
        }
    }

    fun setSequential(hash: String, sequential: Boolean) =
        engineAction(null) { engine.setSequential(hash, sequential) }

    fun setFilePriorities(hash: String, priorities: List<FilePriorityModel>) =
        engineAction("File priorities updated") { engine.setFilePriorities(hash, priorities) }

    fun setTorrentLimits(hash: String, dlBps: Long, ulBps: Long) =
        engineAction("Speed limits updated") { engine.setTorrentLimits(hash, dlBps, ulBps) }

    fun setShareLimits(hash: String, limits: ShareLimitsUi) =
        engineAction("Seeding rules updated") { engine.setShareLimits(hash, limits) }

    fun addTracker(hash: String, url: String) =
        engineAction("Tracker added") { engine.addTracker(hash, url) }

    fun forceReannounce(hash: String) =
        engineAction("Reannounced to trackers") { engine.forceReannounce(hash) }

    fun recheck(hash: String) =
        engineAction("Piece recheck started") { engine.recheck(hash) }

    suspend fun streamUrl(hash: String, fileIndex: Int): Result<String> =
        withContext(ioDispatcher) { runCatching { engine.streamUrl(hash, fileIndex) } }

    suspend fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?
    ): Result<CreateTorrentResultUi> = withContext(ioDispatcher) {
        runCatching {
            engine.createTorrent(sourcePath, outputPath, pieceLength, trackers, comment, isPrivate, nameOverride)
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { updateSettingsFn(transform) }
    }

    fun importIpBlocklist(name: String, rulesText: String) {
        viewModelScope.launch {
            val count = withContext(ioDispatcher) { engine.loadIpBlocklist(rulesText) }
            updateSettingsFn { it.copy(ipBlocklistName = "$name ($count ranges)") }
            onRequestRefresh()
            _messages.tryEmit("Loaded $count IP blocklist ranges")
        }
    }

    fun configureWebUi(enabled: Boolean, port: Int, username: String, rawPassword: String?) {
        viewModelScope.launch {
            runCatching {
                val cur = uiState.value.settings
                val hash = if (!rawPassword.isNullOrBlank()) {
                    withContext(ioDispatcher) { engine.hashWebUiPassword(rawPassword) }
                } else {
                    cur.webUiPasswordHash
                }
                if (enabled && hash.isBlank()) {
                    error("Set a password before enabling the LAN WebUI")
                }
                val status = onConfigureWebUiFn(enabled, port, username, hash)
                updateSettingsFn {
                    it.copy(
                        webUiEnabled = status.running,
                        webUiPort = port,
                        webUiUsername = username,
                        webUiPasswordHash = hash
                    )
                }
                status
            }.onSuccess {
                _messages.tryEmit(if (it.running) "WebUI active on port ${it.port}" else "WebUI stopped")
            }.onFailure {
                _messages.tryEmit(it.message ?: "WebUI configuration failed")
            }
        }
    }

    fun addRssFeed(feed: RssFeedEntity) {
        viewModelScope.launch(ioDispatcher) { database?.rssFeedDao()?.insert(feed) }
    }

    fun deleteRssFeed(feed: RssFeedEntity) {
        viewModelScope.launch(ioDispatcher) {
            database?.rssItemDao()?.deleteForFeed(feed.id)
            database?.rssFeedDao()?.delete(feed)
        }
    }

    fun addWatchedFolder(folder: WatchedFolderEntity) {
        viewModelScope.launch(ioDispatcher) { database?.watchedFolderDao()?.insert(folder) }
    }

    fun deleteWatchedFolder(folder: WatchedFolderEntity) {
        viewModelScope.launch(ioDispatcher) { database?.watchedFolderDao()?.delete(folder) }
    }

    fun notifyMessage(msg: String) {
        _messages.tryEmit(msg)
    }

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
        val query: String,
        val selectedHash: String?
    )
}
