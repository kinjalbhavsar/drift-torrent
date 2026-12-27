package dev.drift.torrent.engine

import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.data.prefs.ProxyOption
import uniffi.drift_core.CreateTorrentRequestFfi
import uniffi.drift_core.DriftEngine
import uniffi.drift_core.EncryptionPolicy
import uniffi.drift_core.EngineSettingsFfi
import uniffi.drift_core.FilePriorityFfi
import uniffi.drift_core.ProxyKindFfi
import uniffi.drift_core.ProxySettingsFfi
import uniffi.drift_core.SessionSnapshotFfi
import uniffi.drift_core.ShareLimitsFfi
import uniffi.drift_core.TorrentDetailFfi
import uniffi.drift_core.TorrentFileInfoFfi
import uniffi.drift_core.TorrentStateFfi
import uniffi.drift_core.TorrentSummaryFfi
import uniffi.drift_core.WebUiConfigFfi
import uniffi.drift_core.createTorrentFile
import uniffi.drift_core.hashWebuiPassword
import uniffi.drift_core.inspectTorrentBytes as ffiInspectTorrentBytes
import uniffi.drift_core.parseMagnetUri

/**
 * Production [EngineClient] backed by the memory-safe Rust `drift_core` engine via UniFFI 0.33.0.
 */
class NativeEngineClient(
    defaultSaveDir: String,
    stateDir: String
) : EngineClient {
    private val native: DriftEngine = DriftEngine(
        EngineSettingsFfi(
            defaultSaveDir = defaultSaveDir,
            stateDir = stateDir,
            listenPort = 0u,
            encryption = EncryptionPolicy.PREFER,
            enableDht = true,
            enablePex = true,
            anonymousMode = false,
            httpsOnlyTrackers = false,
            downloadLimitBps = 0uL,
            uploadLimitBps = 0uL,
            maxActiveDownloads = 4u,
            maxActiveSeeds = 4u,
            defaultShareLimits = ShareLimitsFfi(0.0, 0uL)
        )
    )

    override fun snapshot(): SessionSnapshotUi = native.snapshot().toUi()

    override fun torrentDetail(infoHash: String): TorrentDetailUi? =
        native.torrentDetail(infoHash)?.toUi()

    override fun addMagnet(
        magnetUri: String,
        saveDir: String?,
        sequential: Boolean,
        startImmediately: Boolean
    ): String = native.addMagnet(magnetUri, saveDir, sequential, startImmediately)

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

    override fun inspectTorrentBytes(bytes: ByteArray): InspectedTorrentUi {
        val r = ffiInspectTorrentBytes(bytes)
        return InspectedTorrentUi(
            infoHash = r.infoHash,
            name = r.name,
            totalBytes = r.totalBytes.toLong(),
            pieceLength = r.pieceLength.toLong(),
            pieceCount = r.pieceCount.toInt(),
            isPrivate = r.isPrivate,
            files = r.files.map { it.toUi() },
            trackers = r.trackers,
            magnetUri = r.magnetUri
        )
    }

    override fun parseMagnet(uri: String): InspectedTorrentUi {
        val r = parseMagnetUri(uri)
        return InspectedTorrentUi(
            infoHash = r.infoHash,
            name = r.name,
            totalBytes = r.totalBytes.toLong(),
            pieceLength = r.pieceLength.toLong(),
            pieceCount = r.pieceCount.toInt(),
            isPrivate = r.isPrivate,
            files = r.files.map { it.toUi() },
            trackers = r.trackers,
            magnetUri = r.magnetUri
        )
    }

    override fun pause(infoHash: String) = native.pause(infoHash)
    override fun resume(infoHash: String) = native.resume(infoHash)
    override fun pauseAll() = native.pauseAll()
    override fun resumeAll() = native.resumeAll()
    override fun remove(infoHash: String, deleteFiles: Boolean) = native.remove(infoHash, deleteFiles)
    override fun setSequential(infoHash: String, sequential: Boolean) = native.setSequential(infoHash, sequential)
    override fun setFilePriorities(infoHash: String, priorities: List<FilePriorityModel>) =
        native.setFilePriorities(infoHash, priorities.map { it.toFfi() })

    override fun setTorrentLimits(infoHash: String, dlBps: Long, ulBps: Long) =
        native.setTorrentLimits(infoHash, dlBps.coerceAtLeast(0).toULong(), ulBps.coerceAtLeast(0).toULong())

    override fun setShareLimits(infoHash: String, limits: ShareLimitsUi) =
        native.setShareLimits(
            infoHash,
            ShareLimitsFfi(limits.maxRatio.coerceAtLeast(0.0), limits.maxSeedTimeSecs.coerceAtLeast(0).toULong())
        )

    override fun addTracker(infoHash: String, url: String) = native.addTracker(infoHash, url)
    override fun forceReannounce(infoHash: String) = native.forceReannounce(infoHash)
    override fun recheck(infoHash: String) = native.recheck(infoHash)
    override fun streamUrl(infoHash: String, fileIndex: Int): String =
        native.streamUrl(infoHash, fileIndex.coerceAtLeast(0).toUInt())

    override fun applySettings(settings: AppSettings, defaultSaveDir: String, stateDir: String) {
        val enc = when (settings.encryption) {
            EncryptionOption.OFF -> EncryptionPolicy.OFF
            EncryptionOption.PREFER -> EncryptionPolicy.PREFER
            EncryptionOption.REQUIRE -> EncryptionPolicy.REQUIRE
        }
        val save = settings.customSaveDir.ifBlank { defaultSaveDir }
        native.updateSettings(
            EngineSettingsFfi(
                defaultSaveDir = save,
                stateDir = stateDir,
                listenPort = settings.listenPort.coerceIn(0, 65535).toUShort(),
                encryption = enc,
                enableDht = settings.enableDht,
                enablePex = settings.enablePex,
                anonymousMode = settings.anonymousMode,
                httpsOnlyTrackers = settings.httpsOnlyTrackers,
                downloadLimitBps = settings.downloadLimitBps.coerceAtLeast(0).toULong(),
                uploadLimitBps = settings.uploadLimitBps.coerceAtLeast(0).toULong(),
                maxActiveDownloads = settings.maxActiveDownloads.coerceAtLeast(1).toUInt(),
                maxActiveSeeds = settings.maxActiveSeeds.coerceAtLeast(1).toUInt(),
                defaultShareLimits = ShareLimitsFfi(
                    maxRatio = settings.defaultMaxRatio.coerceAtLeast(0.0),
                    maxSeedTimeSecs = (settings.defaultMaxSeedMinutes.coerceAtLeast(0) * 60L).toULong()
                )
            )
        )
        val proxyKind = when (settings.proxyKind) {
            ProxyOption.NONE -> ProxyKindFfi.NONE
            ProxyOption.SOCKS5 -> ProxyKindFfi.SOCKS5
            ProxyOption.HTTP_CONNECT -> ProxyKindFfi.HTTP_CONNECT
        }
        native.setProxy(
            ProxySettingsFfi(
                kind = proxyKind,
                host = settings.proxyHost,
                port = settings.proxyPort.coerceIn(0, 65535).toUShort(),
                username = settings.proxyUsername.ifBlank { null },
                password = settings.proxyPassword.ifBlank { null },
                proxyPeers = settings.proxyPeers,
                proxyTrackers = settings.proxyTrackers,
                proxyHostnames = settings.proxyHostnames
            )
        )
    }

    override fun setVpnBlocked(blocked: Boolean) = native.setVpnBlocked(blocked)
    override fun loadIpBlocklist(rulesText: String): Int = native.loadIpBlocklist(rulesText).toInt()

    override fun createTorrent(
        sourcePath: String,
        outputPath: String,
        pieceLength: Long,
        trackers: List<String>,
        comment: String?,
        isPrivate: Boolean,
        nameOverride: String?
    ): CreateTorrentResultUi {
        val r = createTorrentFile(
            CreateTorrentRequestFfi(
                sourcePath = sourcePath,
                outputPath = outputPath,
                pieceLength = pieceLength.coerceAtLeast(0).toULong(),
                trackers = trackers,
                comment = comment,
                isPrivate = isPrivate,
                nameOverride = nameOverride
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

    override fun hashWebUiPassword(password: String): String = hashWebuiPassword(password)

    override fun configureWebUi(
        enabled: Boolean,
        port: Int,
        username: String,
        passwordHash: String
    ): WebUiStatusUi {
        val st = native.configureWebui(
            WebUiConfigFfi(
                enabled = enabled,
                port = port.coerceIn(0, 65535).toUShort(),
                username = username,
                passwordHash = passwordHash
            )
        )
        return WebUiStatusUi(running = st.running, port = st.port.toInt())
    }

    override fun webUiStatus(): WebUiStatusUi {
        val st = native.webuiStatus()
        return WebUiStatusUi(running = st.running, port = st.port.toInt())
    }

    override fun shutdown() = native.shutdown()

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
        streamingPort = streamingPort.toInt(),
        torrents = torrents.map { it.toUi() }
    )

    private fun TorrentSummaryFfi.toUi() = TorrentSummaryUi(
        infoHash = infoHash,
        name = name,
        state = state.toUi(),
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
        saveDir = saveDir,
        errorMessage = errorMessage,
        addedAtEpochSecs = addedAtEpochSecs.toLong()
    )

    private fun TorrentFileInfoFfi.toUi() = TorrentFileUi(
        index = index.toInt(),
        path = path,
        length = length.toLong(),
        completedBytes = completedBytes.toLong(),
        progress = progress,
        priority = priority.toUi()
    )

    private fun TorrentDetailFfi.toUi() = TorrentDetailUi(
        summary = summary.toUi(),
        magnetUri = magnetUri,
        pieceLength = pieceLength.toLong(),
        pieceCount = pieceCount.toInt(),
        pieceStates = pieceStates.toList(),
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
        shareLimits = ShareLimitsUi(
            maxRatio = shareLimits.maxRatio,
            maxSeedTimeSecs = shareLimits.maxSeedTimeSecs.toLong()
        ),
        downloadLimitBps = downloadLimitBps.toLong(),
        uploadLimitBps = uploadLimitBps.toLong(),
        comment = comment
    )

    private fun TorrentStateFfi.toUi() = when (this) {
        TorrentStateFfi.QUEUED -> TorrentStatus.QUEUED
        TorrentStateFfi.FETCHING_METADATA -> TorrentStatus.FETCHING_METADATA
        TorrentStateFfi.CHECKING -> TorrentStatus.CHECKING
        TorrentStateFfi.DOWNLOADING -> TorrentStatus.DOWNLOADING
        TorrentStateFfi.SEEDING -> TorrentStatus.SEEDING
        TorrentStateFfi.COMPLETED -> TorrentStatus.COMPLETED
        TorrentStateFfi.PAUSED -> TorrentStatus.PAUSED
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
}
