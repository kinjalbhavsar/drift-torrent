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
    private val engineInitErrorFlow: StateFlow<String?> = MutableStateFlow(null)
) : ViewModel() {

    private val _filter = MutableStateFlow(TransferFilter.ALL)
    private val _sort = MutableStateFlow(TransferSort.ADDED_NEWEST)
    private val _selectedTag = MutableStateFlow<String?>(null)
    private val _searchQuery = MutableStateFlow("")
    private val _selectedHash = MutableStateFlow<String?>(null)
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    val engineInitError: StateFlow<String?> = engineInitErrorFlow

    val incomingAddRequest = MutableStateFlow<IncomingAddRequest?>(null)
    val selectedDetail: MutableStateFlow<TorrentDetailUi?> = MutableStateFlow(null)

    private var detailRefreshJob: Job? = null
    private var searchJob: Job? = null
    private var remoteRefreshJob: Job? = null
    private var tvPinExpiryJob: Job? = null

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

    private val _activeTvPairingPin = MutableStateFlow<String?>(null)
    val activeTvPairingPin: StateFlow<String?> = _activeTvPairingPin.asStateFlow()
    fun setActiveTvPairingPin(pin: String?) { _activeTvPairingPin.value = pin }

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
                    TransferFilter.PAUSED -> t.state == TorrentStatus.PAUSED || t.state == TorrentStatus.BLOCKED_BY_VPN || t.state == TorrentStatus.QUEUED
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
                val cleanSave = saveDir?.takeIf { it.isNotBlank() }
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
                val cleanSave = saveDir?.takeIf { it.isNotBlank() }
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

    fun batchRemove(hashes: Set<String>, deleteFiles: Boolean) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    hashes.forEach { engine.remove(it, deleteFiles) }
                    database?.withTransaction {
                        hashes.forEach { h ->
                            database.torrentTagDao().deleteForHash(h)
                            database.exportedTorrentDao().deleteForHash(h)
                        }
                    }
                }
            }.onSuccess {
                if (_selectedHash.value in hashes) {
                    _selectedHash.value = null
                    selectedDetail.value = null
                }
                onRequestRefresh()
                _messages.tryEmit("Removed ${hashes.size} torrents")
            }.onFailure { _messages.tryEmit(it.message ?: "Batch remove failed") }
        }
    }

    fun batchTag(hashes: Set<String>, tag: String) {
        val clean = tag.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            hashes.forEach { database?.torrentTagDao()?.insert(TorrentTagEntity(it, clean)) }
            _messages.tryEmit("Tagged ${hashes.size} with '$clean'")
        }
    }

    fun addTag(infoHash: String, tag: String) {
        val clean = tag.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            database?.torrentTagDao()?.insert(TorrentTagEntity(infoHash, clean))
        }
    }

    fun removeTag(infoHash: String, tag: String) {
        viewModelScope.launch(ioDispatcher) {
            database?.torrentTagDao()?.delete(TorrentTagEntity(infoHash, tag))
        }
    }

    fun remove(hash: String, deleteFiles: Boolean) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    engine.remove(hash, deleteFiles)
                    database?.withTransaction {
                        database.torrentTagDao().deleteForHash(hash)
                        database.exportedTorrentDao().deleteForHash(hash)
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
        engineAction("Moved storage") { engine.moveTorrentStorage(hash, newDir) }

    fun setSequential(hash: String, sequential: Boolean) =
        engineAction(null) { engine.setSequential(hash, sequential) }

    fun setSuperSeeding(hash: String, enabled: Boolean) =
        engineAction(if (enabled) "Super-seeding enabled" else "Super-seeding disabled") {
            engine.setSuperSeeding(hash, enabled)
        }

    fun setFilePriorities(hash: String, priorities: List<FilePriorityModel>) =
        engineAction("File priorities updated") { engine.setFilePriorities(hash, priorities) }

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
        tvPinExpiryJob?.cancel()
        tvPinExpiryJob = null
        if (!enabled) {
            _activeTvPairingPin.value = null
        }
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
        tvPinExpiryJob?.cancel()
        viewModelScope.launch {
            runCatching {
                val tempHash = withContext(ioDispatcher) { engine.hashWebUiPassword(pin) }
                val status = onConfigureWebUiFn(true, port, username, tempHash, useTls, bindLanOnly)
                if (!status.running) error("WebUI failed to start")
                status
            }.onSuccess { status ->
                _activeTvPairingPin.value = pin
                _messages.tryEmit("Temporary pairing PIN active for 10 min (port ${status.port})")
                tvPinExpiryJob = viewModelScope.launch {
                    kotlinx.coroutines.delay(ttlMs)
                    stopTvPairingPin(port, username, useTls, bindLanOnly)
                }
            }.onFailure { err ->
                _activeTvPairingPin.value = null
                _messages.tryEmit(err.message ?: "Failed to start TV pairing PIN")
            }
        }
    }

    fun stopTvPairingPin(port: Int, username: String, useTls: Boolean, bindLanOnly: Boolean) {
        tvPinExpiryJob?.cancel()
        tvPinExpiryJob = null
        _activeTvPairingPin.value = null
        viewModelScope.launch {
            runCatching {
                onConfigureWebUiFn(false, port, username, "", useTls, bindLanOnly)
            }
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
                        runCatching { TorznabClient.search(engine, idx, query) }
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
        viewModelScope.launch(ioDispatcher) {
            val cleanUrl = baseUrl.trim()
            if (!cleanUrl.startsWith("https://", true) && !cleanUrl.startsWith("http://", true)) {
                _messages.tryEmit("Indexer URL must use https:// or http://")
                return@launch
            }
            val enc = if (apiKey.isNotBlank()) {
                KeystoreCrypto.encryptResult(apiKey, aad = "indexer_api_key").getOrElse { err ->
                    _messages.tryEmit("Keystore encryption failed: ${err.message}")
                    return@launch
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
        viewModelScope.launch(ioDispatcher) { database?.searchIndexerDao()?.delete(indexer) }
    }

    fun addRemoteProfile(name: String, baseUrl: String, username: String, password: String, flavor: String, pin: String) {
        viewModelScope.launch(ioDispatcher) {
            val cleanUrl = baseUrl.trim()
            val cleanPin = pin.trim()
            RemoteClient.validateBaseUrlSecurity(cleanUrl, cleanPin)?.let { err ->
                _messages.tryEmit(err)
                return@launch
            }
            val enc = if (password.isNotBlank()) {
                KeystoreCrypto.encryptResult(password, aad = "remote_profile_password").getOrElse { err ->
                    _messages.tryEmit("Keystore encryption failed: ${err.message}")
                    return@launch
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
        viewModelScope.launch(ioDispatcher) {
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
                val res = withContext(ioDispatcher) { RemoteClient.listTorrents(engine, profile) }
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
                RemoteClient.remoteAction(engine, profile, hash, action)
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
        viewModelScope.launch(ioDispatcher) { database?.transferLogDao()?.clear() }
    }

    suspend fun exportEncryptedBackup(passphrase: String): Result<ByteArray> = withContext(ioDispatcher) {
        runCatching {
            val s = settingsFlow.first()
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

    fun restoreEncryptedBackup(blob: ByteArray, passphrase: String) {
        viewModelScope.launch {
            var restoredLang: String? = null
            var restoredFolderCount = 0
            var securityDowngradesBlocked = false
            runCatching {
                withContext(ioDispatcher) {
                    val jsonStr = BackupHelper.decryptBackup(blob, passphrase).getOrThrow()
                    val root = JSONObject(jsonStr)
                    val sObj = root.optJSONObject("settings")
                    if (sObj != null) {
                        updateSettingsFn { cur ->
                            val nextLang = sObj.optString("appLanguageTag", cur.appLanguageTag)
                            restoredLang = nextLang
                            val nextRatio = sObj.optDouble("defaultMaxRatio", cur.defaultMaxRatio)
                                .takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: cur.defaultMaxRatio

                            val parsedEnc = runCatching {
                                EncryptionOption.valueOf(sObj.optString("encryption", cur.encryption.name))
                            }.getOrDefault(cur.encryption)
                            // Never silently downgrade MSE/PE encryption strength.
                            val nextEnc = if (parsedEnc.ordinal < cur.encryption.ordinal) {
                                securityDowngradesBlocked = true
                                cur.encryption
                            } else {
                                parsedEnc
                            }

                            val nextProxyKind = runCatching {
                                ProxyOption.valueOf(sObj.optString("proxyKind", cur.proxyKind.name))
                            }.getOrDefault(cur.proxyKind)
                            val nextProxyHost = sObj.optString("proxyHost", cur.proxyHost).trim()
                            val nextProxyPort = sObj.optInt("proxyPort", cur.proxyPort).coerceIn(1, 65535)
                            val proxyEndpointChanged = nextProxyKind != cur.proxyKind ||
                                nextProxyHost != cur.proxyHost ||
                                nextProxyPort != cur.proxyPort
                            val effectiveProxyKind = if (cur.proxyKind != ProxyOption.NONE && nextProxyKind == ProxyOption.NONE) {
                                securityDowngradesBlocked = true
                                cur.proxyKind
                            } else {
                                nextProxyKind
                            }
                            val effectiveHost = if (effectiveProxyKind == cur.proxyKind && proxyEndpointChanged && nextProxyKind == ProxyOption.NONE) {
                                cur.proxyHost
                            } else {
                                nextProxyHost
                            }
                            val effectivePort = if (effectiveProxyKind == cur.proxyKind && proxyEndpointChanged && nextProxyKind == ProxyOption.NONE) {
                                cur.proxyPort
                            } else {
                                nextProxyPort
                            }
                            val actuallyChangedEndpoint = effectiveProxyKind != cur.proxyKind ||
                                effectiveHost != cur.proxyHost ||
                                effectivePort != cur.proxyPort

                            // Prevent leaking existing Keystore proxy credentials to a different proxy host.
                            val nextProxyUser = if (sObj.has("proxyUsername")) {
                                sObj.optString("proxyUsername", "")
                            } else if (actuallyChangedEndpoint) {
                                ""
                            } else {
                                cur.proxyUsername
                            }
                            val nextProxyPass = if (sObj.has("proxyPassword")) {
                                sObj.optString("proxyPassword", "")
                            } else if (actuallyChangedEndpoint) {
                                ""
                            } else {
                                cur.proxyPassword
                            }
                            val nextHasSavedPass = if (sObj.has("proxyPassword")) {
                                nextProxyPass.isNotEmpty()
                            } else if (actuallyChangedEndpoint) {
                                false
                            } else {
                                cur.hasSavedProxyPassword
                            }

                            val nextAnon = cur.anonymousMode || sObj.optBoolean("anonymousMode", cur.anonymousMode)
                            val nextHttpsOnly = cur.httpsOnlyTrackers || sObj.optBoolean("httpsOnlyTrackers", cur.httpsOnlyTrackers)
                            val nextProxyPeers = if (cur.proxyKind != ProxyOption.NONE && cur.proxyPeers) true else sObj.optBoolean("proxyPeers", cur.proxyPeers)
                            val nextProxyTrackers = if (cur.proxyKind != ProxyOption.NONE && cur.proxyTrackers) true else sObj.optBoolean("proxyTrackers", cur.proxyTrackers)
                            val nextProxyHostnames = if (cur.proxyKind != ProxyOption.NONE && cur.proxyHostnames) true else sObj.optBoolean("proxyHostnames", cur.proxyHostnames)

                            cur.copy(
                                themeMode = runCatching { ThemeMode.valueOf(sObj.optString("themeMode", cur.themeMode.name)) }.getOrDefault(cur.themeMode),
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
                    root.optJSONArray("magnets")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            runCatching { engine.addMagnet(arr.getString(i), null, false, false) }
                        }
                    }
                    database?.withTransaction {
                        root.optJSONArray("tags")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val hash = o.optString("infoHash").trim()
                                val tag = o.optString("tag").trim()
                                if (hash.isNotEmpty() && tag.isNotEmpty()) {
                                    database.torrentTagDao().insert(TorrentTagEntity(hash, tag))
                                }
                            }
                        }
                        root.optJSONArray("feeds")?.let { arr ->
                            val existingUrls = database.rssFeedDao().getAll().map { it.url }.toMutableSet()
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val feedUrl = o.optString("url").trim()
                                if (isHttpOrHttpsUrl(feedUrl) && existingUrls.add(feedUrl)) {
                                    database.rssFeedDao().insert(
                                        RssFeedEntity(
                                            title = o.optString("title", feedUrl).ifBlank { feedUrl },
                                            url = feedUrl,
                                            includeRegex = o.optString("includeRegex"),
                                            excludeRegex = o.optString("excludeRegex"),
                                            autoDownload = o.optBoolean("autoDownload", false),
                                            refreshMinutes = o.optInt("refreshMinutes", 30).coerceIn(15, 1440)
                                        )
                                    )
                                }
                            }
                        }
                        root.optJSONArray("watchFolders")?.let { arr ->
                            val folderDao = database.watchedFolderDao()
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val uriOrPath = o.optString("uriOrPath").trim()
                                if (uriOrPath.isEmpty()) continue
                                val isSaf = o.optBoolean("isSafUri", true)
                                restoredFolderCount++
                                // Always restore watch folders disabled so users must review & re-enable (especially deleteSourceAfterAdd).
                                folderDao.upsertPreservingId(
                                    WatchedFolderEntity(
                                        label = o.optString("label", uriOrPath),
                                        uriOrPath = uriOrPath,
                                        isSafUri = isSaf,
                                        autoStart = o.optBoolean("autoStart", true),
                                        deleteSourceAfterAdd = o.optBoolean("deleteSourceAfterAdd", false),
                                        enabled = false
                                    )
                                )
                            }
                        }
                        root.optJSONArray("indexers")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val baseUrl = o.optString("baseUrl").trim()
                                if (!isHttpOrHttpsUrl(baseUrl)) continue
                                val key = o.optString("apiKey")
                                val enc = if (key.isNotBlank()) {
                                    KeystoreCrypto.encryptResult(key, aad = "indexer_api_key").getOrThrow()
                                } else ""
                                database.searchIndexerDao().insert(
                                    SearchIndexerEntity(
                                        name = o.optString("name", baseUrl).ifBlank { baseUrl },
                                        baseUrl = baseUrl,
                                        kind = o.optString("kind", "TORZNAB"),
                                        apiKeyEnc = enc
                                    )
                                )
                            }
                        }
                        root.optJSONArray("remoteProfiles")?.let { arr ->
                            val existingKeys = database.remoteProfileDao().getAll()
                                .map { Triple(it.baseUrl, it.username, it.apiFlavor) }
                                .toMutableSet()
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val baseUrl = o.optString("baseUrl").trim()
                                val pin = o.optString("pinnedCertSha256").trim()
                                if (RemoteClient.validateBaseUrlSecurity(baseUrl, pin) != null) continue
                                val username = o.optString("username")
                                val flavor = o.optString("apiFlavor", "QBT_V2")
                                val key = Triple(baseUrl, username, flavor)
                                if (existingKeys.add(key)) {
                                    val pass = o.optString("password")
                                    val enc = if (pass.isNotBlank()) {
                                        KeystoreCrypto.encryptResult(pass, aad = "remote_profile_password").getOrThrow()
                                    } else ""
                                    database.remoteProfileDao().insert(
                                        RemoteProfileEntity(
                                            name = o.optString("name", baseUrl).ifBlank { baseUrl },
                                            baseUrl = baseUrl,
                                            username = username,
                                            passwordEnc = enc,
                                            apiFlavor = flavor,
                                            pinnedCertSha256 = pin
                                        )
                                    )
                                }
                            }
                        }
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
                    if (restoredFolderCount > 0) add("review & re-enable $restoredFolderCount watch folder(s)")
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
        viewModelScope.launch(ioDispatcher) {
            val dao = database?.rssFeedDao()
            if (feed.id != 0L) dao?.update(feed) else dao?.insert(feed)
            if (syncNow) {
                appContext?.let { RssSyncWorker.runNow(it, force = true) }
            }
        }
    }

    fun deleteRssFeed(feed: RssFeedEntity) {
        viewModelScope.launch(ioDispatcher) {
            database?.rssItemDao()?.deleteForFeed(feed.id)
            database?.rssFeedDao()?.delete(feed)
        }
    }

    fun addWatchedFolder(folder: WatchedFolderEntity, scanNow: Boolean = true) {
        viewModelScope.launch(ioDispatcher) {
            database?.watchedFolderDao()?.upsertPreservingId(folder)
            if (scanNow) {
                appContext?.let { WatchFolderWorker.runNow(it) }
            }
        }
    }

    fun deleteWatchedFolder(folder: WatchedFolderEntity) {
        viewModelScope.launch(ioDispatcher) {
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
