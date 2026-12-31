package dev.drift.torrent.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.Card
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme as TvTheme
import androidx.tv.material3.NavigationDrawer
import androidx.tv.material3.NavigationDrawerItem
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import dev.drift.torrent.MediaPlayerActivity
import dev.drift.torrent.R
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.engine.TorrentSummaryUi
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.QrCodeCanvas
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import java.util.Locale

private enum class TvSection(val label: String) {
    TRANSFERS("Transfers"),
    REMOTE_QR("Add via Phone"),
    SETTINGS("Settings")
}

internal val DriftTvColors = darkColorScheme(
    primary = Color(0xFF4FD1C5),
    onPrimary = Color(0xFF003734),
    secondary = Color(0xFF91C7F4),
    background = Color(0xFF0A0D12),
    surface = Color(0xFF141B24),
    onSurface = Color(0xFFE6ECF4),
    onSurfaceVariant = Color(0xFF9AA7B8),
    error = Color(0xFFFF8A80)
)

/**
 * Dedicated 10-foot Android TV D-Pad interface built with Compose for TV Material 3.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DriftTvApp(viewModel: DriftViewModel) {
    TvTheme(colorScheme = DriftTvColors) {
        val sectionOrdinal by viewModel.tvSectionOrdinal.collectAsStateWithLifecycle()
        val section = TvSection.entries.getOrElse(sectionOrdinal) { TvSection.TRANSFERS }
        val selectedHash by viewModel.tvSelectedHash.collectAsStateWithLifecycle()
        fun setSection(next: TvSection) { viewModel.tvSectionOrdinal.value = next.ordinal }
        fun setSelectedHash(next: String?) { viewModel.tvSelectedHash.value = next }
        var toastText by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(Unit) {
            viewModel.messages.collectLatest { msg ->
                toastText = msg
                delay(3_000L)
                toastText = null
            }
        }

        LaunchedEffect(Unit) {
            viewModel.pendingUnlockNotice.collect { notice ->
                if (notice != null) {
                    viewModel.consumePendingUnlockNotice()?.let { msg ->
                        toastText = msg
                        try {
                            delay(3_000L)
                        } finally {
                            if (toastText == msg) toastText = null
                        }
                    }
                }
            }
        }

        BackHandler(enabled = selectedHash != null || section != TvSection.TRANSFERS) {
            if (selectedHash != null) {
                setSelectedHash(null)
                viewModel.selectTorrent(null)
            } else {
                setSection(TvSection.TRANSFERS)
            }
        }

        NavigationDrawer(
            drawerContent = {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .background(Color(0xFF0E131B))
                        .padding(horizontal = 12.dp, vertical = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Drift",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = DriftTvColors.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                    NavigationDrawerItem(
                        selected = section == TvSection.TRANSFERS,
                        onClick = { setSection(TvSection.TRANSFERS); setSelectedHash(null); viewModel.selectTorrent(null) },
                        leadingContent = { Icon(Icons.Rounded.Downloading, contentDescription = null) }
                    ) { Text(TvSection.TRANSFERS.label) }
                    NavigationDrawerItem(
                        selected = section == TvSection.REMOTE_QR,
                        onClick = { setSection(TvSection.REMOTE_QR); setSelectedHash(null); viewModel.selectTorrent(null) },
                        leadingContent = { Icon(Icons.Rounded.QrCode2, contentDescription = null) }
                    ) { Text(TvSection.REMOTE_QR.label) }
                    NavigationDrawerItem(
                        selected = section == TvSection.SETTINGS,
                        onClick = { setSection(TvSection.SETTINGS); setSelectedHash(null); viewModel.selectTorrent(null) },
                        leadingContent = { Icon(Icons.Rounded.Settings, contentDescription = null) }
                    ) { Text(TvSection.SETTINGS.label) }
                }
            }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DriftTvColors.background)
            ) {
                // Standard TV overscan-safe margins inside Surface so background fills edge-to-edge.
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(DriftTvColors.background)
                            .padding(horizontal = 48.dp, vertical = 27.dp)
                    ) {
                        when {
                            selectedHash != null -> TvTorrentDetailView(
                                infoHash = selectedHash!!,
                                viewModel = viewModel,
                                onBack = { setSelectedHash(null); viewModel.selectTorrent(null) }
                            )
                            section == TvSection.TRANSFERS -> TvTransfersView(
                                viewModel = viewModel,
                                onOpenDetail = { setSelectedHash(it) },
                                onOpenQr = { setSection(TvSection.REMOTE_QR) }
                            )
                            section == TvSection.REMOTE_QR -> TvQrRemoteView(viewModel)
                            section == TvSection.SETTINGS -> TvSettingsView(viewModel)
                        }
                    }
                }

                toastText?.let { msg ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 28.dp)
                            .background(Color(0xE61F2937), RoundedCornerShape(12.dp))
                            .padding(horizontal = 20.dp, vertical = 10.dp)
                    ) {
                        Text(msg, color = Color.White, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvTransfersView(
    viewModel: DriftViewModel,
    onOpenDetail: (String) -> Unit,
    onOpenQr: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snap = state.snapshot
    val primaryFocus = remember { FocusRequester() }

    LaunchedEffect(snap.torrents.isEmpty()) {
        runCatching { primaryFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Transfers", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = DriftTvColors.onSurface)
                Text(
                    "↓ ${StorageHelper.formatSpeed(snap.downloadSpeedBps)}   ↑ ${StorageHelper.formatSpeed(snap.uploadSpeedBps)}   ·   ${if (snap.vpnBlocked) "VPN BLOCKED" else if (state.networkState.isVpnActive) "VPN interface active" else "Direct"}",
                    style = TextStyle(fontSize = 14.sp, fontFeatureSettings = "tnum"),
                    color = if (snap.vpnBlocked) DriftTvColors.error else DriftTvColors.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onOpenQr,
                    modifier = if (snap.torrents.isNotEmpty()) Modifier.focusRequester(primaryFocus) else Modifier
                ) { Text("Add from Phone (QR)") }
                Button(onClick = { viewModel.resumeAll() }) { Text("Resume All") }
                Button(onClick = { viewModel.pauseAll() }) { Text("Pause All") }
            }
        }

        if (snap.torrents.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("No active transfers on TV", fontSize = 22.sp, color = DriftTvColors.onSurface)
                    Text("Use 'Add from Phone (QR)' to paste magnets from any phone or laptop on Wi-Fi.", color = DriftTvColors.onSurfaceVariant)
                    Button(
                        onClick = onOpenQr,
                        modifier = Modifier.focusRequester(primaryFocus)
                    ) { Text("Open QR Remote") }
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                items(snap.torrents, key = { it.infoHash }) { t: TorrentSummaryUi ->
                    Card(
                        onClick = { onOpenDetail(t.infoHash) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(t.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    "${t.state.label} · ${String.format(Locale.US, "%.1f%%", t.progress * 100f)}",
                                    style = TextStyle(fontSize = 14.sp, fontFeatureSettings = "tnum"),
                                    color = if (t.state == TorrentStatus.ERROR) DriftTvColors.error else DriftTvColors.primary
                                )
                            }
                            LinearProgressIndicator(
                                progress = { t.progress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(8.dp),
                                color = if (t.state == TorrentStatus.ERROR) DriftTvColors.error else DriftTvColors.primary,
                                trackColor = Color(0xFF232E3C),
                                strokeCap = StrokeCap.Round
                            )
                            Text(
                                "↓ ${StorageHelper.formatSpeed(t.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(t.uploadSpeedBps)} · Peers ${t.connectedPeers} · ETA ${StorageHelper.formatEta(t.etaSecs)}",
                                style = TextStyle(fontSize = 13.sp, fontFeatureSettings = "tnum"),
                                color = DriftTvColors.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvTorrentDetailView(
    infoHash: String,
    viewModel: DriftViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val primaryActionFocus = remember { FocusRequester() }

    LaunchedEffect(infoHash, lifecycleOwner) {
        viewModel.selectTorrent(infoHash)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                viewModel.refreshSelectedDetailSuspend(infoHash)
                delay(1_000L)
            }
        }
    }

    val d by viewModel.selectedDetail.collectAsStateWithLifecycle()
    val detail = d?.takeIf { it.summary.infoHash == infoHash }
    if (detail == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(color = DriftTvColors.primary)
                Text("Loading torrent details…", color = DriftTvColors.onSurfaceVariant)
                Button(onClick = onBack) { Text("Back") }
            }
        }
        return
    }

    LaunchedEffect(infoHash) {
        runCatching { primaryActionFocus.requestFocus() }
    }

    val mediaExts = setOf("mp4", "mkv", "avi", "webm", "mov", "m4v", "mp3", "flac")
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(detail.summary.name, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "${detail.summary.state.label} · ${String.format(Locale.US, "%.1f%%", detail.summary.progress * 100f)} · ↓ ${StorageHelper.formatSpeed(detail.summary.downloadSpeedBps)}",
                style = TextStyle(fontSize = 15.sp, fontFeatureSettings = "tnum"),
                color = if (detail.summary.state == TorrentStatus.ERROR) DriftTvColors.error else DriftTvColors.primary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val canResume = detail.summary.state == TorrentStatus.PAUSED ||
                    detail.summary.state == TorrentStatus.ERROR ||
                    detail.summary.state == TorrentStatus.QUEUED
                Button(
                    onClick = { if (canResume) viewModel.resume(infoHash) else viewModel.pause(infoHash) },
                    modifier = Modifier.focusRequester(primaryActionFocus)
                ) {
                    Icon(if (canResume) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (canResume) "Resume" else "Pause")
                }
                val firstMedia = detail.files.firstOrNull { f ->
                    f.path.substringAfterLast('.', "").lowercase(Locale.ROOT) in mediaExts
                }
                if (firstMedia != null) {
                    Button(onClick = {
                        MediaPlayerActivity.launch(context, infoHash, firstMedia.index, firstMedia.path.substringAfterLast('/'))
                    }) { Text("Play in Drift") }
                }
                Button(onClick = { showDeleteConfirm = true }) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Delete")
                }
                Button(onClick = onBack) { Text("Back") }
            }

            Text("Files (${detail.files.size})", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(detail.files, key = { it.index }) { f ->
                    val fileName = f.path.substringAfterLast('/')
                    val isMedia = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT) in mediaExts
                    Card(onClick = {
                        if (StorageHelper.isHighRiskFile(fileName) || !isMedia) {
                            viewModel.notifyMessage("Opening non-media or executable files is blocked on Android TV")
                        } else {
                            MediaPlayerActivity.launch(context, infoHash, f.index, fileName)
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(f.path, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(
                                "${StorageHelper.formatBytes(f.length)} · ${(f.progress * 100).toInt()}%",
                                style = TextStyle(fontFeatureSettings = "tnum"),
                                color = DriftTvColors.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (showDeleteConfirm) {
            TvConfirmOverlay(
                onDismissRequest = { showDeleteConfirm = false },
                title = "Remove Torrent?",
                message = "Choose whether to keep or delete downloaded files from disk.",
                actions = {
                    val cancelFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
                    Button(
                        onClick = { showDeleteConfirm = false },
                        modifier = Modifier.focusRequester(cancelFocus)
                    ) { Text("Cancel") }
                    Button(onClick = {
                        viewModel.remove(infoHash, deleteFiles = false)
                        showDeleteConfirm = false
                        onBack()
                    }) { Text("Keep Files") }
                    Button(onClick = {
                        viewModel.remove(infoHash, deleteFiles = true)
                        showDeleteConfirm = false
                        onBack()
                    }) { Text("Delete + Files") }
                }
            )
        }
    }
}

@Composable
private fun TvConfirmOverlay(
    onDismissRequest: () -> Unit,
    title: String,
    message: String,
    actions: @Composable () -> Unit
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismissRequest,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.78f)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .width(560.dp)
                    .background(DriftTvColors.surface, RoundedCornerShape(20.dp))
                    .border(1.dp, DriftTvColors.primary.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                    .padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = DriftTvColors.onSurface)
                Text(message, fontSize = 15.sp, color = DriftTvColors.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    actions()
                }
            }
        }
    }
}

private fun generatePairingPin(): String {
    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val rng = SecureRandom()
    return (1..8).map { chars[rng.nextInt(chars.length)] }.joinToString("")
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvQrRemoteView(viewModel: DriftViewModel) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val generatedPin by viewModel.activeTvPairingPin.collectAsStateWithLifecycle()
    val ip by produceState(initialValue = "127.0.0.1", key1 = state.networkState) {
        value = withContext(Dispatchers.IO) {
            DriftEngineRepository.localIpv4Address(context) ?: "127.0.0.1"
        }
    }
    val hasLanIp = ip != "127.0.0.1"
    val status = state.webUiStatus
    val settings = state.settings
    val primaryFocus = remember { FocusRequester() }

    LaunchedEffect(status.running) {
        runCatching { primaryFocus.requestFocus() }
    }

    val scheme = if (status.useTls || (!status.running && settings.webUiUseTls)) "https" else "http"
    val url = "$scheme://$ip:${if (status.running) status.port else settings.webUiPort}"

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("Add Torrents from Phone", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        if (status.running) {
            if (hasLanIp) {
                QrCodeCanvas(content = url, size = 210.dp)
                Spacer(Modifier.height(12.dp))
                Text(url, fontSize = 20.sp, color = DriftTvColors.primary, fontWeight = FontWeight.SemiBold)
            } else {
                Icon(Icons.Rounded.WifiOff, contentDescription = null, tint = DriftTvColors.error)
                Spacer(Modifier.height(8.dp))
                Text(
                    "No LAN Wi-Fi or Ethernet address detected. Connect your TV to your home network to show the QR code.",
                    color = DriftTvColors.error
                )
            }
            Spacer(Modifier.height(6.dp))
            if (generatedPin != null) {
                Text(
                    "Login: ${settings.webUiUsername}  ·  Temp PIN (10m): $generatedPin",
                    fontSize = 18.sp,
                    fontFamily = FontFamily.Monospace,
                    color = DriftTvColors.onSurface
                )
            } else {
                Text(
                    "Using saved WebUI password for \"${settings.webUiUsername}\". Generate a temporary PIN below if you need to re-pair.",
                    fontSize = 14.sp,
                    color = DriftTvColors.onSurfaceVariant
                )
            }
            status.certFingerprint?.let { fp ->
                Text(
                    "TLS SHA-256: $fp",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = DriftTvColors.onSurfaceVariant
                )
            }
            if (hasLanIp) {
                Text("Scan with your phone camera on the same Wi-Fi network.", color = DriftTvColors.onSurfaceVariant)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        val pin = generatePairingPin()
                        viewModel.startTvPairingPin(
                            pin = pin,
                            port = status.port.takeIf { it > 0 } ?: settings.webUiPort,
                            username = settings.webUiUsername,
                            useTls = settings.webUiUseTls,
                            bindLanOnly = settings.webUiBindLanOnly
                        )
                    },
                    modifier = Modifier.focusRequester(primaryFocus)
                ) { Text("Generate Temporary PIN (10m)") }
                Button(onClick = {
                    if (generatedPin != null) {
                        viewModel.stopTvPairingPin(
                            port = settings.webUiPort,
                            username = settings.webUiUsername,
                            useTls = settings.webUiUseTls,
                            bindLanOnly = settings.webUiBindLanOnly
                        )
                    } else {
                        viewModel.configureWebUi(
                            enabled = false,
                            port = settings.webUiPort,
                            username = settings.webUiUsername,
                            rawPassword = null,
                            useTls = settings.webUiUseTls,
                            bindLanOnly = settings.webUiBindLanOnly
                        )
                    }
                }) { Text("Stop Remote WebUI") }
            }
        } else {
            Text(
                "Start the encrypted LAN WebUI with a temporary 10-minute pairing PIN (does not overwrite saved passwords).",
                color = DriftTvColors.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    if (settings.webUiPasswordHash.isBlank()) {
                        val pin = generatePairingPin()
                        viewModel.startTvPairingPin(
                            pin = pin,
                            port = settings.webUiPort,
                            username = settings.webUiUsername,
                            useTls = settings.webUiUseTls,
                            bindLanOnly = settings.webUiBindLanOnly
                        )
                    } else {
                        viewModel.configureWebUi(
                            enabled = true,
                            port = settings.webUiPort,
                            username = settings.webUiUsername,
                            rawPassword = null,
                            useTls = settings.webUiUseTls,
                            bindLanOnly = settings.webUiBindLanOnly
                        )
                    }
                },
                modifier = Modifier.focusRequester(primaryFocus)
            ) { Text("Start LAN WebUI") }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSettingsView(viewModel: DriftViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val s = state.settings
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("TV Settings", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Card(
            onClick = { viewModel.updateSettings { it.copy(vpnOnlyMode = !it.vpnOnlyMode) } },
            modifier = Modifier.fillMaxWidth().focusRequester(firstFocus)
        ) {
            Row(modifier = Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Shield, contentDescription = null, tint = DriftTvColors.primary)
                    Spacer(Modifier.width(12.dp))
                    Text("VPN-Only Kill Switch", fontSize = 18.sp)
                }
                Text(if (s.vpnOnlyMode) "ON" else "OFF", color = if (s.vpnOnlyMode) DriftTvColors.primary else DriftTvColors.onSurfaceVariant)
            }
        }
        Card(
            onClick = {
                val next = when (s.encryption) {
                    EncryptionOption.OFF -> EncryptionOption.PREFER
                    EncryptionOption.PREFER -> EncryptionOption.REQUIRE
                    EncryptionOption.REQUIRE -> EncryptionOption.OFF
                }
                viewModel.updateSettings { it.copy(encryption = next) }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(modifier = Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("MSE/PE Encryption", fontSize = 18.sp)
                Text(s.encryption.name, color = DriftTvColors.primary)
            }
        }
        Card(
            onClick = { viewModel.updateSettings { it.copy(wifiOnly = !it.wifiOnly) } },
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(modifier = Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Unmetered / Ethernet-Wi-Fi Only", fontSize = 18.sp)
                Text(if (s.wifiOnly) "ON" else "OFF", color = if (s.wifiOnly) DriftTvColors.primary else DriftTvColors.onSurfaceVariant)
            }
        }
        Card(
            onClick = { viewModel.updateSettings { it.copy(pauseOnLowBattery = !it.pauseOnLowBattery) } },
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(modifier = Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Pause on Low Battery (below 15%)", fontSize = 18.sp)
                Text(if (s.pauseOnLowBattery) "ON" else "OFF", color = if (s.pauseOnLowBattery) DriftTvColors.primary else DriftTvColors.onSurfaceVariant)
            }
        }
    }
}
