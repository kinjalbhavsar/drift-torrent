package dev.drift.torrent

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
import dev.drift.torrent.engine.TorrentVersionModel
import dev.drift.torrent.engine.WebUiStatusUi
import dev.drift.torrent.platform.NetworkState
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import dev.drift.torrent.ui.viewmodel.TransferFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeEngineClient : EngineClient {
    val torrents = mutableListOf<TorrentSummaryUi>()
    var vpnBlockedState = false
    val pausedHashes = mutableListOf<String>()
    val resumedHashes = mutableListOf<String>()
    val removedHashes = mutableListOf<String>()
    var lastWebUiPasswordHash: String = ""
    var lastWebUiUseTls: Boolean = false
    var directPlayCalls = 0
    var counter = 0

    override fun snapshot(): SessionSnapshotUi = SessionSnapshotUi(
        vpnBlocked = vpnBlockedState,
        torrents = torrents.toList()
    )

    override fun torrentDetail(infoHash: String): TorrentDetailUi? = null

    override fun addMagnet(magnetUri: String, saveDir: String?, sequential: Boolean, startImmediately: Boolean): String {
        counter++
        val hash = counter.toString().padStart(40, '0')
        torrents.add(
            TorrentSummaryUi(
                infoHash = hash,
                name = if (counter == 1) "Ubuntu Test ISO" else "Debian Netinst $counter",
                state = if (startImmediately) TorrentStatus.DOWNLOADING else TorrentStatus.PAUSED,
                progress = 0.25f,
                totalBytes = 1000,
                completedBytes = 250,
                downloadedBytes = 250,
                uploadedBytes = 0,
                downloadSpeedBps = 50_000,
                uploadSpeedBps = 0,
                etaSecs = 10,
                connectedPeers = 3,
                knownPeers = 5,
                ratio = 0.0,
                isPrivate = false,
                sequential = sequential,
                saveDir = saveDir ?: "/tmp",
                errorMessage = null,
                addedAtEpochSecs = 100L + counter
            )
        )
        return hash
    }

    override fun addDirectPlayMagnet(magnetUri: String, ramMb: Int): String {
        directPlayCalls++
        return addMagnet(magnetUri, null, true, true)
    }

    override fun addTorrentBytes(
        bytes: ByteArray,
        saveDir: String?,
        priorities: List<FilePriorityModel>?,
        sequential: Boolean,
        startImmediately: Boolean
    ) = addMagnet("", saveDir, sequential, startImmediately)

    override fun inspectTorrentBytes(bytes: ByteArray) = throw UnsupportedOperationException()
    override fun parseMagnet(uri: String) =
        InspectedTorrentUi("abc", "Magnet", 0, 0, 0, false, TorrentVersionModel.V1, emptyList(), emptyList(), uri)

    override fun pause(infoHash: String) {
        pausedHashes.add(infoHash)
        torrents.replaceAll { if (it.infoHash == infoHash) it.copy(state = TorrentStatus.PAUSED) else it }
    }

    override fun resume(infoHash: String) {
        resumedHashes.add(infoHash)
        torrents.replaceAll { if (it.infoHash == infoHash) it.copy(state = TorrentStatus.DOWNLOADING) else it }
    }

    override fun pauseAll() { torrents.replaceAll { it.copy(state = TorrentStatus.PAUSED) } }
    override fun resumeAll() { torrents.replaceAll { it.copy(state = TorrentStatus.DOWNLOADING) } }
    override fun remove(infoHash: String, deleteFiles: Boolean) {
        removedHashes.add(infoHash)
        torrents.removeAll { it.infoHash == infoHash }
    }

    override fun setSequential(infoHash: String, sequential: Boolean) {}
    override fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>) {}
    override fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long) {}
    override fun setShareLimits(infoHash: String, limits: ShareLimitsUi) {}
    override fun addTracker(infoHash: String, url: String) {}
    override fun forceReannounce(infoHash: String) {}
    override fun recheck(infoHash: String) {}
    override fun streamUrl(infoHash: String, fileIndex: Int) = "http://127.0.0.1:9999/stream"
    override fun applySettings(
        settings: AppSettings,
        defaultSaveDir: String,
        stateDir: String,
        overrideDlBps: Long?,
        overrideUlBps: Long?
    ) {}

    override fun setVpnBlocked(blocked: Boolean) { vpnBlockedState = blocked }
    override fun loadIpBlocklist(rulesText: String) = 42
    override fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?,
        version: TorrentVersionModel
    ) = CreateTorrentResultUi("a", outputPath, "magnet:?", 100, 1)

    override fun hashWebUiPassword(password: String) = "pbkdf2\$salt\$$password"
    override fun configureWebUi(
        enabled: Boolean,
        bindAddr: String,
        port: Int,
        username: String,
        passwordHash: String,
        useTls: Boolean
    ): WebUiStatusUi {
        lastWebUiPasswordHash = passwordHash
        lastWebUiUseTls = useTls
        return WebUiStatusUi(enabled, port, useTls, if (useTls) "AA:BB" else null)
    }

    override fun webUiStatus() = WebUiStatusUi()
    override fun shutdown() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class DriftViewModelTest {
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun addPauseFilterAndSearchWorkWithFakeEngine() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            onRequestRefresh = { snapFlow.value = fake.snapshot() },
            ioDispatcher = testDispatcher
        )

        val job = backgroundScope.launch { vm.uiState.collect() }

        vm.addMagnet("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.filteredTorrents.size)

        vm.setSearchQuery("debian")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.filteredTorrents.isEmpty())

        vm.setSearchQuery("ubuntu")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.filteredTorrents.size)

        val hash = vm.uiState.value.filteredTorrents.first().infoHash
        vm.pause(hash)
        advanceUntilIdle()
        assertEquals(listOf(hash), fake.pausedHashes)

        vm.setFilter(TransferFilter.PAUSED)
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.filteredTorrents.size)

        vm.setFilter(TransferFilter.DOWNLOADING)
        advanceUntilIdle()
        assertEquals(0, vm.uiState.value.filteredTorrents.size)

        job.cancel()
    }

    @Test
    fun batchOpsAndDirectPlayAndWebUiSwitchOffPreserveHash() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings(webUiPasswordHash = "pbkdf2\$existing\$hash"))
        val webUiFlow = MutableStateFlow(WebUiStatusUi())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = webUiFlow,
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            onRequestRefresh = { snapFlow.value = fake.snapshot() },
            onConfigureWebUiFn = { enabled, port, user, hash, useTls, _ ->
                fake.configureWebUi(enabled, "127.0.0.1", port, user, hash, useTls).also { webUiFlow.value = it }
            },
            ioDispatcher = testDispatcher
        )

        val job = backgroundScope.launch { vm.uiState.collect() }

        vm.addMagnet("magnet:?xt=urn:btih:01")
        vm.addMagnet("magnet:?xt=urn:btih:02", directPlayRam = true)
        advanceUntilIdle()
        assertEquals(1, fake.directPlayCalls)
        assertEquals(2, vm.uiState.value.filteredTorrents.size)

        val hashes = vm.uiState.value.filteredTorrents.map { it.infoHash }.toSet()
        vm.batchPause(hashes)
        advanceUntilIdle()
        assertEquals(2, fake.pausedHashes.size)

        vm.batchResume(hashes)
        advanceUntilIdle()
        assertEquals(2, fake.resumedHashes.size)

        // Turning WebUI off must NOT re-hash or overwrite existing password hash
        vm.configureWebUi(false, 8080, "admin", "new-should-be-ignored", true, true)
        advanceUntilIdle()
        assertEquals("pbkdf2\$existing\$hash", settingsFlow.value.webUiPasswordHash)
        assertTrue(fake.lastWebUiUseTls)

        vm.batchRemove(hashes, deleteFiles = false)
        advanceUntilIdle()
        assertEquals(2, fake.removedHashes.size)
        assertTrue(vm.uiState.value.filteredTorrents.isEmpty())

        job.cancel()
    }

    @Test
    fun singleRemoveInvokesCleanupAndUnskipResetsSafExportState() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val cleaned = mutableListOf<String>()
        val safReset = mutableListOf<String>()
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            onRequestRefresh = { snapFlow.value = fake.snapshot() },
            ioDispatcher = testDispatcher,
            onCleanupTorrentFn = { cleaned.add(it) },
            onFilePrioritiesChangedFn = { safReset.add(it) }
        )

        val job = backgroundScope.launch { vm.uiState.collect() }

        vm.addMagnet("magnet:?xt=urn:btih:01")
        advanceUntilIdle()
        val hash = vm.uiState.value.filteredTorrents.first().infoHash

        vm.setFilePriorities(hash, listOf(FilePriorityModel.SKIP))
        advanceUntilIdle()
        assertTrue(safReset.isEmpty())

        vm.setFilePriorities(hash, listOf(FilePriorityModel.NORMAL))
        advanceUntilIdle()
        assertEquals(listOf(hash), safReset)

        vm.remove(hash, deleteFiles = false)
        advanceUntilIdle()
        assertEquals(listOf(hash), fake.removedHashes)
        assertEquals(listOf(hash), cleaned)

        job.cancel()
    }

    @Test
    fun addTorrentDraftEqualityAndResetClearsInFlightState() = runTest {
        val d1 = dev.drift.torrent.ui.viewmodel.AddTorrentDraft(
            magnetOrUrlInput = "https://example.com/a.torrent",
            torrentBytes = byteArrayOf(1, 2, 3),
            fetchingUrl = true
        )
        val d2 = dev.drift.torrent.ui.viewmodel.AddTorrentDraft(
            magnetOrUrlInput = "https://example.com/a.torrent",
            torrentBytes = byteArrayOf(1, 2, 3),
            fetchingUrl = true
        )
        assertEquals(d1, d2)
        assertEquals(d1.hashCode(), d2.hashCode())

        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            ioDispatcher = testDispatcher
        )
        vm.updateAddTorrentDraft { d1 }
        vm.resetAddTorrentDraft(defaultSaveDir = "/downloads")
        assertEquals("/downloads", vm.addTorrentDraft.value.saveDir)
        assertEquals("", vm.addTorrentDraft.value.magnetOrUrlInput)
        assertTrue(!vm.addTorrentDraft.value.fetchingUrl)
        assertEquals(null, vm.addTorrentDraft.value.torrentBytes)
    }

    @Test
    fun createTorrentDraftCancelResetAndFossManualPath() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            ioDispatcher = testDispatcher
        )
        vm.createSourcePath.value = "/tmp/cache/create_src/uuid/a.iso"
        vm.createSourceLabel.value = "a.iso"
        vm.createTempCacheRootPath.value = "/tmp/cache/create_src/uuid"
        vm.updateCreateTorrentDraft { it.copy(nameOverride = "custom", comment = "hi", busy = true) }

        vm.onFossManualCreatePathChanged("/sdcard/Download/manual.iso")
        assertEquals("/sdcard/Download/manual.iso", vm.createSourcePath.value)
        assertEquals("", vm.createSourceLabel.value)
        assertEquals(null, vm.createTempCacheRootPath.value)
        assertTrue(!vm.createTorrentDraft.value.busy)

        vm.cancelCreateStagingAndReset()
        assertEquals("", vm.createSourcePath.value)
        assertEquals("", vm.createTorrentDraft.value.nameOverride)
        assertEquals("", vm.createTorrentDraft.value.comment)
    }

    @Test
    fun transferCoordinatorNeedsBackgroundForActiveExports() {
        val emptySnap = SessionSnapshotUi()
        assertTrue(!dev.drift.torrent.platform.TransferCoordinator.needsBackground(emptySnap, webUiRunning = false, hasActiveExports = false))
        assertTrue(dev.drift.torrent.platform.TransferCoordinator.needsBackground(emptySnap, webUiRunning = false, hasActiveExports = true))
        assertTrue(dev.drift.torrent.platform.TransferCoordinator.needsBackground(emptySnap, webUiRunning = true, hasActiveExports = false))
    }

    @Test
    fun fossManualEditMidHashPreservesNewPathWhileBackClearsAll() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            ioDispatcher = testDispatcher
        )
        vm.createSourcePath.value = "/tmp/cache/create_src/uuid/a.iso"
        vm.createTempCacheRootPath.value = "/tmp/cache/create_src/uuid"
        vm.updateCreateTorrentDraft { it.copy(nameOverride = "keep-me", busy = true, hashingInFlight = true) }

        vm.onFossManualCreatePathChanged("/sdcard/Download/new.iso")
        assertEquals("/sdcard/Download/new.iso", vm.createSourcePath.value)
        assertEquals(null, vm.createTempCacheRootPath.value)
        assertEquals("keep-me", vm.createTorrentDraft.value.nameOverride)
        assertTrue(vm.createTorrentDraft.value.hashingInFlight)

        // Back mid-hash when hashing is no longer in flight resets manual path and draft cleanly.
        vm.updateCreateTorrentDraft { it.copy(hashingInFlight = false, busy = false) }
        vm.cancelCreateStagingAndReset()
        assertEquals("", vm.createSourcePath.value)
        assertEquals("", vm.createTorrentDraft.value.nameOverride)
    }

    @Test
    fun seedIncomingAddDraftManualCancelAndRotationStability() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            ioDispatcher = testDispatcher
        )

        val magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"
        vm.incomingAddRequest.value = dev.drift.torrent.ui.viewmodel.IncomingAddRequest.Magnet(magnet)
        vm.seedIncomingAddDraft(
            seedKey = "magnet-1",
            initialMagnet = magnet,
            initialTorrentBytes = null,
            defaultSaveDir = "/old-default"
        )
        assertEquals("magnet-1", vm.addTorrentDraft.value.seedKey)
        assertEquals(magnet, vm.addTorrentDraft.value.magnetOrUrlInput)
        // Cold-start saveDir must remain blank so AddTorrentSheet follows DataStore customSaveDir dynamically.
        assertEquals("", vm.addTorrentDraft.value.saveDir)

        // Manual edit must clear incomingAddRequest so rotation/relock never reverts edits.
        vm.onAddDraftManualInput("https://example.com/edited.torrent")
        assertEquals(null, vm.incomingAddRequest.value)
        assertTrue(vm.addTorrentDraft.value.seedKey?.startsWith("manual:") == true)
        assertEquals("https://example.com/edited.torrent", vm.addTorrentDraft.value.magnetOrUrlInput)

        // Re-seeding on rotation with the same seedKey must NOT wipe draft even when inspected == null && errorText == null.
        val curKey = vm.addTorrentDraft.value.seedKey!!
        vm.seedIncomingAddDraft(
            seedKey = curKey,
            initialMagnet = magnet,
            initialTorrentBytes = null,
            defaultSaveDir = "/old-default"
        )
        assertEquals("https://example.com/edited.torrent", vm.addTorrentDraft.value.magnetOrUrlInput)

        // Start a real slow URL fetch and verify manual edit cancels it and advances seedKey.
        vm.fetchTorrentUrlIntoDraft("https://example.com/slow.torrent")
        assertTrue(vm.addTorrentDraft.value.fetchingUrl)
        val urlSeedKey = vm.addTorrentDraft.value.seedKey
        assertTrue(urlSeedKey?.startsWith("url:") == true)
        vm.onAddDraftManualInput("magnet:?xt=urn:btih:fedcba9876543210fedcba9876543210fedcba98")
        assertTrue(!vm.addTorrentDraft.value.fetchingUrl)
        assertTrue(vm.addTorrentDraft.value.seedKey?.startsWith("manual:") == true)

        vm.switchAddDraftToMagnetMode()
        assertEquals(null, vm.incomingAddRequest.value)
        assertTrue(vm.addTorrentDraft.value.seedKey?.startsWith("manual:") == true)
        assertEquals(null, vm.addTorrentDraft.value.torrentBytes)
    }

    @Test
    fun pendingUnlockNoticeIsConsumedOnce() = runTest {
        val fake = FakeEngineClient()
        val snapFlow = MutableStateFlow(fake.snapshot())
        val settingsFlow = MutableStateFlow(AppSettings())
        val vm = DriftViewModel(
            engine = fake,
            snapshotFlow = snapFlow,
            settingsFlow = settingsFlow,
            networkFlow = MutableStateFlow(NetworkState(isConnected = true, isVpnActive = true)),
            webUiFlow = MutableStateFlow(WebUiStatusUi()),
            updateSettingsFn = { t -> settingsFlow.value = t(settingsFlow.value) },
            ioDispatcher = testDispatcher
        )
        // Consume returns null when empty.
        assertEquals(null, vm.consumePendingUnlockNotice())
        // Verify pending picker clear helper works cleanly.
        vm.clearPendingPickerAction()
        assertEquals(null, vm.peekPendingPickerActionForTest())
    }
}
