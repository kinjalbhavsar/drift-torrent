package dev.drift.torrent.ui.tv

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.engine.TorrentSummaryUi
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.QrCodeCanvas
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private enum class TvSection(val label: String) {
    TRANSFERS("Transfers"),
    REMOTE_QR("Add via Phone"),
    SETTINGS("Settings")
}

private val DriftTvColors = darkColorScheme(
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
        var section by remember { mutableStateOf(TvSection.TRANSFERS) }
        var selectedHash by remember { mutableStateOf<String?>(null) }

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
                        onClick = { section = TvSection.TRANSFERS; selectedHash = null },
                        leadingContent = { Icon(Icons.Rounded.Downloading, contentDescription = null) }
                    ) { Text(TvSection.TRANSFERS.label) }
                    NavigationDrawerItem(
                        selected = section == TvSection.REMOTE_QR,
                        onClick = { section = TvSection.REMOTE_QR; selectedHash = null },
                        leadingContent = { Icon(Icons.Rounded.QrCode2, contentDescription = null) }
                    ) { Text(TvSection.REMOTE_QR.label) }
                    NavigationDrawerItem(
                        selected = section == TvSection.SETTINGS,
                        onClick = { section = TvSection.SETTINGS; selectedHash = null },
                        leadingContent = { Icon(Icons.Rounded.Settings, contentDescription = null) }
                    ) { Text(TvSection.SETTINGS.label) }
                }
            }
        ) {
            // Standard TV overscan-safe margins: 48dp horizontal, 27dp vertical.
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DriftTvColors.background)
                    .padding(horizontal = 48.dp, vertical = 27.dp)
            ) {
                when {
                    selectedHash != null -> TvTorrentDetailView(
                        infoHash = selectedHash!!,
                        viewModel = viewModel,
                        onBack = { selectedHash = null }
                    )
                    section == TvSection.TRANSFERS -> TvTransfersView(
                        viewModel = viewModel,
                        onOpenDetail = { selectedHash = it },
                        onOpenQr = { section = TvSection.REMOTE_QR }
                    )
                    section == TvSection.REMOTE_QR -> TvQrRemoteView(viewModel)
                    section == TvSection.SETTINGS -> TvSettingsView(viewModel)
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
    val state by viewModel.uiState.collectAsState()
    val snap = state.snapshot

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Transfers", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = DriftTvColors.onSurface)
                Text(
                    "↓ ${StorageHelper.formatSpeed(snap.downloadSpeedBps)}   ↑ ${StorageHelper.formatSpeed(snap.uploadSpeedBps)}   ·   ${if (snap.vpnBlocked) "VPN BLOCKED" else if (state.networkState.isVpnActive) "VPN Protected" else "Direct"}",
                    fontSize = 14.sp,
                    color = if (snap.vpnBlocked) DriftTvColors.error else DriftTvColors.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onOpenQr) { Text("Add from Phone (QR)") }
                Button(onClick = { viewModel.pauseAll() }) { Text("Pause All") }
            }
        }

        if (snap.torrents.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("No active transfers on TV", fontSize = 22.sp, color = DriftTvColors.onSurface)
                    Text("Use 'Add from Phone (QR)' to paste magnets from any phone or laptop on Wi-Fi.", color = DriftTvColors.onSurfaceVariant)
                    Button(onClick = onOpenQr) { Text("Open QR Remote") }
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
                                    fontSize = 14.sp,
                                    color = DriftTvColors.primary
                                )
                            }
                            LinearProgressIndicator(
                                progress = { t.progress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(8.dp),
                                color = DriftTvColors.primary,
                                trackColor = Color(0xFF232E3C),
                                strokeCap = StrokeCap.Round
                            )
                            Text(
                                "↓ ${StorageHelper.formatSpeed(t.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(t.uploadSpeedBps)} · Peers ${t.connectedPeers} · ETA ${StorageHelper.formatEta(t.etaSecs)}",
                                fontSize = 13.sp,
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
    val scope = rememberCoroutineScope()

    LaunchedEffect(infoHash) {
        viewModel.selectTorrent(infoHash)
        while (true) {
            viewModel.refreshSelectedDetail()
            delay(1_000L)
        }
    }

    val d by viewModel.selectedDetail.collectAsState()
    val detail = d ?: return

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(detail.summary.name, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            "${detail.summary.state.label} · ${String.format(Locale.US, "%.1f%%", detail.summary.progress * 100f)} · ↓ ${StorageHelper.formatSpeed(detail.summary.downloadSpeedBps)}",
            color = DriftTvColors.primary
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val isPaused = detail.summary.state == TorrentStatus.PAUSED
            Button(onClick = { if (isPaused) viewModel.resume(infoHash) else viewModel.pause(infoHash) }) {
                Icon(if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (isPaused) "Resume" else "Pause")
            }
            val firstMedia = detail.files.firstOrNull { f ->
                val ext = f.path.substringAfterLast('.', "").lowercase()
                ext in setOf("mp4", "mkv", "avi", "webm", "mov", "m4v", "mp3", "flac")
            }
            if (firstMedia != null) {
                Button(onClick = {
                    scope.launch {
                        viewModel.streamUrl(infoHash, firstMedia.index).onSuccess { url ->
                            StorageHelper.openStreamUrl(context, url, firstMedia.path.substringAfterLast('/'))
                        }
                    }
                }) { Text("Stream to Player") }
            }
            Button(onClick = onBack) { Text("Back") }
        }

        Text("Files (${detail.files.size})", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(detail.files, key = { it.index }) { f ->
                Card(onClick = {
                    scope.launch {
                        viewModel.streamUrl(infoHash, f.index).onSuccess { url ->
                            StorageHelper.openStreamUrl(context, url, f.path.substringAfterLast('/'))
                        }
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(f.path, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${StorageHelper.formatBytes(f.length)} · ${(f.progress * 100).toInt()}%", color = DriftTvColors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvQrRemoteView(viewModel: DriftViewModel) {
    val state by viewModel.uiState.collectAsState()
    val ip = remember { DriftEngineRepository.localIpv4Address() ?: "127.0.0.1" }
    val status = state.webUiStatus
    val url = "http://$ip:${if (status.running) status.port else state.settings.webUiPort}"

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("Add Torrents from Phone", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        if (status.running) {
            QrCodeCanvas(content = url, size = 220.dp)
            Spacer(Modifier.height(14.dp))
            Text(url, fontSize = 22.sp, color = DriftTvColors.primary, fontWeight = FontWeight.SemiBold)
            Text("Scan with your phone camera on the same Wi-Fi network.", color = DriftTvColors.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            Button(onClick = {
                viewModel.configureWebUi(false, state.settings.webUiPort, state.settings.webUiUsername, null)
            }) { Text("Stop Remote WebUI") }
        } else {
            Text(
                if (state.settings.webUiPasswordHash.isBlank())
                    "Set a WebUI password on mobile/settings first, or enable WebUI with default setup."
                else
                    "Start the password-protected LAN WebUI to display a pairing QR code.",
                color = DriftTvColors.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = {
                viewModel.configureWebUi(true, state.settings.webUiPort, state.settings.webUiUsername, null)
            }) { Text("Start LAN WebUI") }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSettingsView(viewModel: DriftViewModel) {
    val state by viewModel.uiState.collectAsState()
    val s = state.settings
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("TV Settings", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Card(
            onClick = { viewModel.updateSettings { it.copy(vpnOnlyMode = !it.vpnOnlyMode) } },
            modifier = Modifier.fillMaxWidth()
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
    }
}
