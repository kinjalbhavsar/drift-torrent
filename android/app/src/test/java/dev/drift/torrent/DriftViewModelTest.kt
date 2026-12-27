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

    override fun snapshot(): SessionSnapshotUi = SessionSnapshotUi(
        vpnBlocked = vpnBlockedState,
        torrents = torrents.toList()
    )
    override fun torrentDetail(infoHash: String): TorrentDetailUi? = null
    override fun addMagnet(magnetUri: String, saveDir: String?, sequential: Boolean, startImmediately: Boolean): String {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        torrents.add(
            TorrentSummaryUi(
                infoHash = hash,
                name = "Ubuntu Test ISO",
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
                saveDir = "/tmp",
                errorMessage = null,
                addedAtEpochSecs = 100
            )
        )
        return hash
    }
    override fun addTorrentBytes(bytes: ByteArray, saveDir: String?, priorities: List<FilePriorityModel>?, sequential: Boolean, startImmediately: Boolean) = addMagnet("", saveDir, sequential, startImmediately)
    override fun inspectTorrentBytes(bytes: ByteArray) = throw UnsupportedOperationException()
    override fun parseMagnet(uri: String) = InspectedTorrentUi("abc", "Magnet", 0, 0, 0, false, emptyList(), emptyList(), uri)
    override fun pause(infoHash: String) {
        pausedHashes.add(infoHash)
        torrents.replaceAll { if (it.infoHash == infoHash) it.copy(state = TorrentStatus.PAUSED) else it }
    }
    override fun resume(infoHash: String) {
        torrents.replaceAll { if (it.infoHash == infoHash) it.copy(state = TorrentStatus.DOWNLOADING) else it }
    }
    override fun pauseAll() { torrents.replaceAll { it.copy(state = TorrentStatus.PAUSED) } }
    override fun resumeAll() { torrents.replaceAll { it.copy(state = TorrentStatus.DOWNLOADING) } }
    override fun remove(infoHash: String, deleteFiles: Boolean) { torrents.removeAll { it.infoHash == infoHash } }
    override fun setSequential(infoHash: String, sequential: Boolean) {}
    override fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>) {}
    override fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long) {}
    override fun setShareLimits(infoHash: String, limits: ShareLimitsUi) {}
    override fun addTracker(infoHash: String, url: String) {}
    override fun forceReannounce(infoHash: String) {}
    override fun recheck(infoHash: String) {}
    override fun streamUrl(infoHash: String, fileIndex: Int) = "http://127.0.0.1:9999/stream"
    override fun applySettings(settings: AppSettings, defaultSaveDir: String, stateDir: String) {}
    override fun setVpnBlocked(blocked: Boolean) { vpnBlockedState = blocked }
    override fun loadIpBlocklist(rulesText: String) = 42
    override fun createTorrent(sourcePath: String, outputPath: String, pieceLength: Long, trackers: List<String>, comment: String?, isPrivate: Boolean, nameOverride: String?) = CreateTorrentResultUi("a", outputPath, "magnet:?", 100, 1)
    override fun hashWebUiPassword(password: String) = "pbkdf2\$salt\$hash"
    override fun configureWebUi(enabled: Boolean, port: Int, username: String, passwordHash: String) = WebUiStatusUi(enabled, port)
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
}
