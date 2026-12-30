package dev.drift.torrent.engine

import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.data.prefs.ProxyOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import uniffi.drift_core.CreateTorrentRequestFfi
import uniffi.drift_core.DriftEngine
import uniffi.drift_core.EncryptionPolicy
import uniffi.drift_core.EngineSettingsFfi
import uniffi.drift_core.FilePriorityFfi
import uniffi.drift_core.HttpHeaderFfi
import uniffi.drift_core.ProxyKindFfi
import uniffi.drift_core.ProxySettingsFfi
import uniffi.drift_core.SessionSnapshotFfi
import uniffi.drift_core.ShareLimitsFfi
import uniffi.drift_core.TorrentDetailFfi
import uniffi.drift_core.TorrentFileInfoFfi
import uniffi.drift_core.TorrentStateFfi
import uniffi.drift_core.TorrentSummaryFfi
import uniffi.drift_core.TorrentVersionFfi
import uniffi.drift_core.WebUiConfigFfi
import uniffi.drift_core.createTorrentFile
import uniffi.drift_core.hashWebuiPassword
import uniffi.drift_core.inspectTorrentBytes as ffiInspectTorrentBytes
import uniffi.drift_core.parseMagnetUri

/**
 * Production [EngineClient] backed by the memory-safe Rust `drift_core` engine via UniFFI 0.33.0.
 * Zero-leak constructor applies VPN block, proxy, and IP filter BEFORE any socket/DHT/resume load.
 */
class NativeEngineClient(
    initialSettings: AppSettings,
    initialVpnBlocked: Boolean,
    initialLanDiscoveryBlocked: Boolean,
    defaultSaveDir: String,
    stateDir: String
) : EngineClient {
    private val native: DriftEngine = DriftEngine(
        buildEngineSettingsFfi(
            settings = initialSettings,
            defaultSaveDir = defaultSaveDir,
            stateDir = stateDir,
            initialVpnBlocked = initialVpnBlocked,
            initialLanDiscoveryBlocked = initialLanDiscoveryBlocked,
            overrideDlBps = null,
            overrideUlBps = null
        )
    )

    override fun snapshot(): SessionSnapshotUi = native.snapshot().toUi()

    override fun recentLogs(): List<EventLogEntryUi> = native.recentLogs().map {
        EventLogEntryUi(
            id = it.id.toLong(),
            timestampEpochSecs = it.timestampEpochSecs.toLong(),
            level = it.level,
            category = it.category,
            message = it.message
        )
    }

    override fun torrentDetail(infoHash: String): TorrentDetailUi? =
        native.torrentDetail(infoHash)?.toUi()

    override fun addMagnet(
        magnetUri: String,
        saveDir: String?,
        sequential: Boolean,
        startImmediately: Boolean
    ): String = native.addMagnet(magnetUri, saveDir, sequential, startImmediately)

    override fun addDirectPlayMagnet(magnetUri: String, ramMb: Int): String =
        native.addDirectPlayMagnet(magnetUri, ramMb.coerceAtLeast(8).toUInt())

    override fun addTorrentBytes(
        bytes: ByteArray,
        saveDir: String?,
        priorities: List<FilePriorityModel>?,
        sequential: Boolean,
        startImmediately: Boolean
    ): String = native.addTorrentBytes(
        torrentBytes = bytes,
        saveDir = saveDir,
        priorities = priorities?.map { it.toFfi() },
        sequential = sequential,
        startImmediately = startImmediately
    )

    override fun exportTorrentBytes(infoHash: String): ByteArray =
        native.exportTorrentBytes(infoHash)

    override fun inspectTorrentBytes(bytes: ByteArray): InspectedTorrentUi =
        inspectTorrentBytesStatic(bytes)

    override fun parseMagnet(uri: String): InspectedTorrentUi =
        parseMagnetStatic(uri)

    override fun pause(infoHash: String) = native.pause(infoHash)
    override fun resume(infoHash: String) = native.resume(infoHash)
    override fun pauseAll() = native.pauseAll()
    override fun resumeAll() = native.resumeAll()
    override fun remove(infoHash: String, deleteFiles: Boolean) = native.remove(infoHash, deleteFiles)
    override fun moveTorrentStorage(infoHash: String, newSaveDir: String) =
        native.moveTorrentStorage(infoHash, newSaveDir)

    override fun setSequential(infoHash: String, sequential: Boolean) =
        native.setSequential(infoHash, sequential)

    override fun setSuperSeeding(infoHash: String, enabled: Boolean) =
        native.setSuperSeeding(infoHash, enabled)

    override fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>) =
        native.setFilePriorities(infoHash, priorities.map { it.toFfi() })

    override fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long) =
        native.setTorrentLimits(infoHash, dlBps.coerceAtLeast(0).toULong(), ulBps.coerceAtLeast(0).toULong())

    override fun setShareLimits(infoHash: String, limits: ShareLimitsUi) =
        native.setShareLimits(
            infoHash,
            ShareLimitsFfi(
                limits.maxRatio.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0,
                limits.maxSeedTimeSecs.coerceAtLeast(0).toULong()
            )
        )

    override fun addTracker(infoHash: String, url: String) = native.addTracker(infoHash, url)
    override fun removeTracker(infoHash: String, url: String) = native.removeTracker(infoHash, url)
    override fun forceReannounce(infoHash: String) = native.forceReannounce(infoHash)
    override fun recheck(infoHash: String) = native.recheck(infoHash)
    override fun streamUrl(infoHash: String, fileIndex: Int): String =
        native.streamUrl(infoHash, fileIndex.coerceAtLeast(0).toUInt())

    override fun createLanCastUrl(bindIp: String, infoHash: String, fileIndex: Int, ttlSecs: Long): String =
        native.createLanCastUrl(bindIp, infoHash, fileIndex.coerceAtLeast(0).toUInt(), ttlSecs.coerceIn(30, 86400).toULong())

    override fun fetchUrlGated(url: String, maxBytes: Long, blockPrivateIps: Boolean): ByteArray =
        native.fetchUrlGated(url, maxBytes.coerceAtLeast(1024).toULong(), blockPrivateIps)

    override fun applySettings(
        settings: AppSettings,
        defaultSaveDir: String,
        stateDir: String,
        overrideDlBps: Long?,
        overrideUlBps: Long?
    ) {
        // Apply proxy BEFORE updateSettings so update_config never spawns DHT/LSD/uTP under a stale proxy.
        native.setProxy(settings.toProxyFfi())
        native.updateSettings(
            buildEngineSettingsFfi(
                settings = settings,
                defaultSaveDir = defaultSaveDir,
                stateDir = stateDir,
                initialVpnBlocked = false,
                initialLanDiscoveryBlocked = false,
                overrideDlBps = overrideDlBps,
                overrideUlBps = overrideUlBps
            )
        )
    }

    override fun setVpnBlocked(blocked: Boolean) = native.setVpnBlocked(blocked)
    override fun setLanDiscoveryBlocked(blocked: Boolean) = native.setLanDiscoveryBlocked(blocked)
    override fun setConstraintPaused(paused: Boolean) = native.setConstraintPaused(paused)
    override fun remoteHttpRequest(
        url: String,
        method: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        pinnedCertSha256: String?,
        maxBytes: Long
    ): RemoteHttpResponseUi {
        val resp = native.remoteHttpRequest(
            url = url,
            method = method,
            headers = headers.map { (k, v) -> HttpHeaderFfi(k, v) },
            body = body,
            pinnedCertSha256 = pinnedCertSha256,
            maxBytes = maxBytes.coerceAtLeast(1024L).toULong()
        )
        return RemoteHttpResponseUi(
            status = resp.status.toInt(),
            setCookies = resp.setCookies,
            body = resp.body
        )
    }
    override fun loadIpBlocklist(rulesText: String): Int = native.loadIpBlocklist(rulesText).toInt()
    override fun loadIpBlocklistFile(path: String): Int = native.loadIpBlocklistFile(path).toInt()

    override fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?,
        version: TorrentVersionModel
    ): CreateTorrentResultUi = createTorrentStatic(
        sourcePath, outputPath, pieceLength, trackers, comment, isPrivate, nameOverride, version
    )

    override fun hashWebUiPassword(password: String): String = hashWebuiPassword(password)

    override fun configureWebUi(
        enabled: Boolean,
        bindAddr: String,
        port: Int,
        username: String,
        passwordHash: String,
        useTls: Boolean
    ): WebUiStatusUi {
        val st = native.configureWebui(
            WebUiConfigFfi(
                enabled = enabled,
                bindAddr = bindAddr,
                port = port.coerceIn(0, 65535).toUShort(),
                username = username,
                passwordHash = passwordHash,
                useTls = useTls
            )
        )
        return WebUiStatusUi(
            running = st.running,
            port = st.port.toInt(),
            useTls = st.useTls,
            certFingerprint = st.certFingerprint
        )
    }

    override fun webUiStatus(): WebUiStatusUi {
        val st = native.webuiStatus()
        return WebUiStatusUi(
            running = st.running,
            port = st.port.toInt(),
            useTls = st.useTls,
            certFingerprint = st.certFingerprint
        )
    }

    override fun shutdown() = native.shutdown()

    companion object {
        fun inspectTorrentBytesStatic(bytes: ByteArray): InspectedTorrentUi {
            val r = ffiInspectTorrentBytes(bytes)
            return InspectedTorrentUi(
                infoHash = r.infoHash,
                name = r.name,
                totalBytes = r.totalBytes.toLong(),
                pieceLength = r.pieceLength.toLong(),
                pieceCount = r.pieceCount.toInt(),
                isPrivate = r.isPrivate,
                version = r.version.toUi(),
                files = r.files.map { it.toUi() },
                trackers = r.trackers,
                magnetUri = r.magnetUri
            )
        }

        fun parseMagnetStatic(uri: String): InspectedTorrentUi {
            val r = parseMagnetUri(uri)
            return InspectedTorrentUi(
                infoHash = r.infoHash,
                name = r.name,
                totalBytes = r.totalBytes.toLong(),
                pieceLength = r.pieceLength.toLong(),
                pieceCount = r.pieceCount.toInt(),
                isPrivate = r.isPrivate,
                version = r.version.toUi(),
                files = r.files.map { it.toUi() },
                trackers = r.trackers,
                magnetUri = r.magnetUri
            )
        }

        fun createTorrentStatic(
            sourcePath: String,
            outputPath: String,
            pieceLength: Long,
            trackers: List<String>,
            comment: String?,
            isPrivate: Boolean,
            nameOverride: String?,
            version: TorrentVersionModel
        ): CreateTorrentResultUi {
            val r = createTorrentFile(
                CreateTorrentRequestFfi(
                    sourcePath = sourcePath,
                    outputPath = outputPath,
                    pieceLength = pieceLength.coerceAtLeast(0).toULong(),
                    trackers = trackers,
                    comment = comment,
                    isPrivate = isPrivate,
                    nameOverride = nameOverride,
                    version = version.toFfi()
                )
            )
            return CreateTorrentResultUi(
                infoHash = r.infoHash,
                outputPath = r.outputPath,
                magnetUri = r.magnetUri,
                totalBytes = r.totalBytes.toLong(),
                pieceCount = r.pieceCount.toInt()
            )
        }

        private fun AppSettings.toProxyFfi(): ProxySettingsFfi {
            val kind = when (proxyKind) {
                ProxyOption.NONE -> ProxyKindFfi.NONE
                ProxyOption.SOCKS5 -> ProxyKindFfi.SOCKS5
                ProxyOption.HTTP_CONNECT -> ProxyKindFfi.HTTP_CONNECT
            }
            return ProxySettingsFfi(
                kind = kind,
                host = proxyHost,
                port = proxyPort.coerceIn(0, 65535).toUShort(),
                username = proxyUsername.ifBlank { null },
                password = proxyPassword.ifBlank { null },
                proxyPeers = proxyPeers,
                proxyTrackers = proxyTrackers,
                proxyHostnames = proxyHostnames,
                proxyKillSwitch = proxyKillSwitch
            )
        }

        private fun buildEngineSettingsFfi(
            settings: AppSettings,
            defaultSaveDir: String,
            stateDir: String,
            initialVpnBlocked: Boolean,
            initialLanDiscoveryBlocked: Boolean,
            overrideDlBps: Long?,
            overrideUlBps: Long?
        ): EngineSettingsFfi {
            val enc = when (settings.encryption) {
                EncryptionOption.OFF -> EncryptionPolicy.OFF
                EncryptionOption.PREFER -> EncryptionPolicy.PREFER
                EncryptionOption.REQUIRE -> EncryptionPolicy.REQUIRE
            }
            val save = settings.customSaveDir.ifBlank { defaultSaveDir }
            return EngineSettingsFfi(
                defaultSaveDir = save,
                stateDir = stateDir,
                listenPort = settings.listenPort.coerceIn(0, 65535).toUShort(),
                encryption = enc,
                enableDht = settings.enableDht,
                enablePex = settings.enablePex,
                anonymousMode = settings.anonymousMode,
                httpsOnlyTrackers = settings.httpsOnlyTrackers,
                downloadLimitBps = (overrideDlBps ?: settings.downloadLimitBps).coerceAtLeast(0).toULong(),
                uploadLimitBps = (overrideUlBps ?: settings.uploadLimitBps).coerceAtLeast(0).toULong(),
                maxActiveDownloads = settings.maxActiveDownloads.coerceAtLeast(1).toUInt(),
                maxActiveSeeds = settings.maxActiveSeeds.coerceAtLeast(1).toUInt(),
                defaultShareLimits = ShareLimitsFfi(
                    maxRatio = settings.defaultMaxRatio.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0,
                    maxSeedTimeSecs = (settings.defaultMaxSeedMinutes.coerceAtLeast(0) * 60L).toULong()
                ),
                initialVpnBlocked = initialVpnBlocked,
                initialLanDiscoveryBlocked = initialLanDiscoveryBlocked,
                initialProxy = settings.toProxyFfi(),
                initialIpFilterPath = settings.ipBlocklistPath.ifBlank { null },
                enableUtp = settings.enableUtp,
                enableUpnp = settings.enableUpnp,
                enableLsd = settings.enableLsd,
                enableWebSeeds = settings.enableWebSeeds,
                directPlayRamMb = settings.directPlayRamMb.coerceIn(16, 512).toUInt()
            )
        }
    }
}

/**
 * Proxy [EngineClient] used during async zero-leak initialization so `DriftApplication.onCreate()`
 * never blocks the main thread and never opens a socket before DataStore/VPN/proxy guards load.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeferredEngineClient(
    private val deferredProvider: () -> CompletableDeferred<EngineClient>,
    private val onEnsureStarted: () -> Unit = {}
) : EngineClient {
    constructor(
        deferred: CompletableDeferred<EngineClient>,
        onEnsureStarted: () -> Unit = {}
    ) : this(deferredProvider = { deferred }, onEnsureStarted = onEnsureStarted)

    private fun readyOrNull(): EngineClient? {
        val deferred = deferredProvider()
        return if (deferred.isCompleted && deferred.getCompletionExceptionOrNull() == null) {
            runCatching { deferred.getCompleted() }.getOrNull()
        } else null
    }

    private fun awaitReady(): EngineClient {
        onEnsureStarted()
        val deferred = deferredProvider()
        if (deferred.isCompleted) {
            deferred.getCompletionExceptionOrNull()?.let { throw it }
            return deferred.getCompleted()
        }
        if (Thread.currentThread() === android.os.Looper.getMainLooper().thread) {
            throw IllegalStateException("Engine is still initializing")
        }
        return runBlocking { deferred.await() }
    }

    override fun snapshot(): SessionSnapshotUi = readyOrNull()?.snapshot() ?: SessionSnapshotUi()
    override fun recentLogs(): List<EventLogEntryUi> = readyOrNull()?.recentLogs().orEmpty()
    override fun torrentDetail(infoHash: String): TorrentDetailUi? = readyOrNull()?.torrentDetail(infoHash)
    override fun addMagnet(magnetUri: String, saveDir: String?, sequential: Boolean, startImmediately: Boolean): String =
        awaitReady().addMagnet(magnetUri, saveDir, sequential, startImmediately)
    override fun addDirectPlayMagnet(magnetUri: String, ramMb: Int): String =
        awaitReady().addDirectPlayMagnet(magnetUri, ramMb)
    override fun addTorrentBytes(
        bytes: ByteArray,
        saveDir: String?,
        priorities: List<FilePriorityModel>?,
        sequential: Boolean,
        startImmediately: Boolean
    ): String = awaitReady().addTorrentBytes(bytes, saveDir, priorities, sequential, startImmediately)
    override fun exportTorrentBytes(infoHash: String): ByteArray =
        awaitReady().exportTorrentBytes(infoHash)
    override fun inspectTorrentBytes(bytes: ByteArray): InspectedTorrentUi =
        NativeEngineClient.inspectTorrentBytesStatic(bytes)
    override fun parseMagnet(uri: String): InspectedTorrentUi =
        NativeEngineClient.parseMagnetStatic(uri)
    override fun pause(infoHash: String) = awaitReady().pause(infoHash)
    override fun resume(infoHash: String) = awaitReady().resume(infoHash)
    override fun pauseAll() { readyOrNull()?.pauseAll() }
    override fun resumeAll() { readyOrNull()?.resumeAll() }
    override fun remove(infoHash: String, deleteFiles: Boolean) = awaitReady().remove(infoHash, deleteFiles)
    override fun moveTorrentStorage(infoHash: String, newSaveDir: String) =
        awaitReady().moveTorrentStorage(infoHash, newSaveDir)
    override fun setSequential(infoHash: String, sequential: Boolean) =
        awaitReady().setSequential(infoHash, sequential)
    override fun setSuperSeeding(infoHash: String, enabled: Boolean) =
        awaitReady().setSuperSeeding(infoHash, enabled)
    override fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>) =
        awaitReady().setFilePriorities(infoHash, priorities)
    override fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long) =
        awaitReady().setTorrentLimits(infoHash, dlBps, ulBps)
    override fun setShareLimits(infoHash: String, limits: ShareLimitsUi) =
        awaitReady().setShareLimits(infoHash, limits)
    override fun addTracker(infoHash: String, url: String) = awaitReady().addTracker(infoHash, url)
    override fun removeTracker(infoHash: String, url: String) = awaitReady().removeTracker(infoHash, url)
    override fun forceReannounce(infoHash: String) = awaitReady().forceReannounce(infoHash)
    override fun recheck(infoHash: String) = awaitReady().recheck(infoHash)
    override fun streamUrl(infoHash: String, fileIndex: Int): String =
        awaitReady().streamUrl(infoHash, fileIndex)
    override fun createLanCastUrl(bindIp: String, infoHash: String, fileIndex: Int, ttlSecs: Long): String =
        awaitReady().createLanCastUrl(bindIp, infoHash, fileIndex, ttlSecs)
    override fun fetchUrlGated(url: String, maxBytes: Long, blockPrivateIps: Boolean): ByteArray =
        awaitReady().fetchUrlGated(url, maxBytes, blockPrivateIps)
    override fun applySettings(
        settings: AppSettings,
        defaultSaveDir: String,
        stateDir: String,
        overrideDlBps: Long?,
        overrideUlBps: Long?
    ) = awaitReady().applySettings(settings, defaultSaveDir, stateDir, overrideDlBps, overrideUlBps)
    override fun setVpnBlocked(blocked: Boolean) { readyOrNull()?.setVpnBlocked(blocked) }
    override fun setLanDiscoveryBlocked(blocked: Boolean) { readyOrNull()?.setLanDiscoveryBlocked(blocked) }
    override fun setConstraintPaused(paused: Boolean) { readyOrNull()?.setConstraintPaused(paused) }
    override fun remoteHttpRequest(
        url: String,
        method: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        pinnedCertSha256: String?,
        maxBytes: Long
    ): RemoteHttpResponseUi = awaitReady().remoteHttpRequest(url, method, headers, body, pinnedCertSha256, maxBytes)
    override fun loadIpBlocklist(rulesText: String): Int = awaitReady().loadIpBlocklist(rulesText)
    override fun loadIpBlocklistFile(path: String): Int = awaitReady().loadIpBlocklistFile(path)
    override fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?,
        version: TorrentVersionModel
    ): CreateTorrentResultUi = NativeEngineClient.createTorrentStatic(
        sourcePath, outputPath, pieceLength, trackers, comment, isPrivate, nameOverride, version
    )
    override fun hashWebUiPassword(password: String): String = hashWebuiPassword(password)
    override fun configureWebUi(
        enabled: Boolean,
        bindAddr: String,
        port: Int,
        username: String,
        passwordHash: String,
        useTls: Boolean
    ): WebUiStatusUi = awaitReady().configureWebUi(enabled, bindAddr, port, username, passwordHash, useTls)
    override fun webUiStatus(): WebUiStatusUi = readyOrNull()?.webUiStatus() ?: WebUiStatusUi()
    override fun shutdown() { readyOrNull()?.shutdown() }
}

private fun SessionSnapshotFfi.toUi() = SessionSnapshotUi(
    downloadSpeedBps = downloadSpeedBps.toLong(),
    uploadSpeedBps = uploadSpeedBps.toLong(),
    totalDownloadedBytes = totalDownloadedBytes.toLong(),
    totalUploadedBytes = totalUploadedBytes.toLong(),
    downloadHistory = downloadHistory.map { it.toLong() },
    uploadHistory = uploadHistory.map { it.toLong() },
    listenPort = listenPort.toInt(),
    dhtNodes = dhtNodes.toInt(),
    vpnBlocked = vpnBlocked,
    ipFilterRules = ipFilterRules.toInt(),
    blocklistFailed = blocklistFailed,
    blocklistError = blocklistError,
    streamingPort = streamingPort.toInt(),
    torrents = torrents.map { it.toUi() }
)

private fun TorrentSummaryFfi.toUi() = TorrentSummaryUi(
    infoHash = infoHash,
    name = name,
    state = state.toUi(),
    userPaused = userPaused,
    progress = progress,
    totalBytes = totalBytes.toLong(),
    completedBytes = completedBytes.toLong(),
    downloadedBytes = downloadedBytes.toLong(),
    uploadedBytes = uploadedBytes.toLong(),
    downloadSpeedBps = downloadSpeedBps.toLong(),
    uploadSpeedBps = uploadSpeedBps.toLong(),
    etaSecs = etaSecs?.toLong(),
    connectedPeers = connectedPeers.toInt(),
    knownPeers = knownPeers.toInt(),
    ratio = ratio,
    isPrivate = isPrivate,
    sequential = sequential,
    superSeeding = superSeeding,
    version = version.toUi(),
    saveDir = saveDir,
    errorMessage = errorMessage,
    addedAtEpochSecs = addedAtEpochSecs.toLong(),
    prioritiesVersion = prioritiesVersion.toLong()
)

private fun TorrentDetailFfi.toUi() = TorrentDetailUi(
    summary = summary.toUi(),
    magnetUri = magnetUri,
    infoHashV2 = infoHashV2,
    version = version.toUi(),
    superSeeding = superSeeding,
    pieceLength = pieceLength.toLong(),
    pieceCount = pieceCount.toInt(),
    pieceStates = PieceStates(pieceStates),
    downloadHistory = downloadHistory.map { it.toLong() },
    uploadHistory = uploadHistory.map { it.toLong() },
    files = files.map { it.toUi() },
    peers = peers.map {
        PeerUi(
            addr = it.addr,
            client = it.client,
            encrypted = it.encrypted,
            incoming = it.incoming,
            peerChoking = it.peerChoking,
            peerInterested = it.peerInterested,
            amInterested = it.amInterested,
            progress = it.progress,
            downloadSpeedBps = it.downloadSpeedBps.toLong(),
            uploadSpeedBps = it.uploadSpeedBps.toLong()
        )
    },
    trackers = trackers.map {
        TrackerUi(
            url = it.url,
            tier = it.tier.toInt(),
            status = it.status,
            seeders = it.seeders.toInt(),
            leechers = it.leechers.toInt(),
            lastAnnounceEpochSecs = it.lastAnnounceEpochSecs?.toLong()
        )
    },
    shareLimits = ShareLimitsUi(shareLimits.maxRatio, shareLimits.maxSeedTimeSecs.toLong()),
    downloadLimitBps = downloadLimitBps.toLong(),
    uploadLimitBps = uploadLimitBps.toLong(),
    comment = comment
)

private fun TorrentFileInfoFfi.toUi() = TorrentFileUi(
    index = index.toInt(),
    path = path,
    length = length.toLong(),
    completedBytes = completedBytes.toLong(),
    progress = progress,
    priority = priority.toUi()
)

private fun TorrentStateFfi.toUi() = when (this) {
    TorrentStateFfi.QUEUED -> TorrentStatus.QUEUED
    TorrentStateFfi.FETCHING_METADATA -> TorrentStatus.FETCHING_METADATA
    TorrentStateFfi.CHECKING -> TorrentStatus.CHECKING
    TorrentStateFfi.DOWNLOADING -> TorrentStatus.DOWNLOADING
    TorrentStateFfi.SEEDING -> TorrentStatus.SEEDING
    TorrentStateFfi.COMPLETED -> TorrentStatus.COMPLETED
    TorrentStateFfi.PAUSED -> TorrentStatus.PAUSED
    TorrentStateFfi.CONSTRAINT_PAUSED -> TorrentStatus.CONSTRAINT_PAUSED
    TorrentStateFfi.BLOCKED_BY_VPN -> TorrentStatus.BLOCKED_BY_VPN
    TorrentStateFfi.ERROR -> TorrentStatus.ERROR
}

private fun FilePriorityFfi.toUi() = when (this) {
    FilePriorityFfi.SKIP -> FilePriorityModel.SKIP
    FilePriorityFfi.LOW -> FilePriorityModel.LOW
    FilePriorityFfi.NORMAL -> FilePriorityModel.NORMAL
    FilePriorityFfi.HIGH -> FilePriorityModel.HIGH
}

private fun FilePriorityModel.toFfi() = when (this) {
    FilePriorityModel.SKIP -> FilePriorityFfi.SKIP
    FilePriorityModel.LOW -> FilePriorityFfi.LOW
    FilePriorityModel.NORMAL -> FilePriorityFfi.NORMAL
    FilePriorityModel.HIGH -> FilePriorityFfi.HIGH
}

private fun TorrentVersionFfi.toUi() = when (this) {
    TorrentVersionFfi.V1 -> TorrentVersionModel.V1
    TorrentVersionFfi.V2 -> TorrentVersionModel.V2
    TorrentVersionFfi.HYBRID -> TorrentVersionModel.HYBRID
}

private fun TorrentVersionModel.toFfi() = when (this) {
    TorrentVersionModel.V1 -> TorrentVersionFfi.V1
    TorrentVersionModel.V2 -> TorrentVersionFfi.V2
    TorrentVersionModel.HYBRID -> TorrentVersionFfi.HYBRID
}
