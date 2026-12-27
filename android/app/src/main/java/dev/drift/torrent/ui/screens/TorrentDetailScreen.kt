package dev.drift.torrent.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.ShareLimitsUi
import dev.drift.torrent.engine.TorrentFileUi
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.DualSparklineCanvas
import dev.drift.torrent.ui.components.FolderTreeFilePicker
import dev.drift.torrent.ui.components.PieceMapVisualizer
import dev.drift.torrent.ui.components.WavyTransferProgress
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private val DETAIL_TABS = listOf("Overview", "Files", "Peers", "Trackers", "Info")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TorrentDetailScreen(
    infoHash: String,
    viewModel: DriftViewModel,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableIntStateOf(0) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showAddTracker by remember { mutableStateOf(false) }
    var pendingRiskyFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(infoHash) {
        viewModel.selectTorrent(infoHash)
        while (true) {
            viewModel.refreshSelectedDetail()
            delay(1_000L)
        }
    }

    val detail by viewModel.selectedDetail.collectAsState()
    val d = detail

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = d?.summary?.name ?: "Loading…",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (d != null) {
                        val isPaused = d.summary.state == TorrentStatus.PAUSED
                        IconButton(onClick = {
                            if (isPaused) viewModel.resume(infoHash) else viewModel.pause(infoHash)
                        }) {
                            Icon(
                                if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = if (isPaused) "Resume" else "Pause"
                            )
                        }
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove")
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        if (d == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Waiting for torrent metadata…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }

        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            PrimaryScrollableTabRow(selectedTabIndex = activeTab, edgePadding = 12.dp) {
                DETAIL_TABS.forEachIndexed { i, title ->
                    Tab(
                        selected = activeTab == i,
                        onClick = { activeTab = i },
                        text = { Text(title) }
                    )
                }
            }

            when (activeTab) {
                0 -> {
                    var ratioInput by remember(d.shareLimits.maxRatio) { mutableStateOf(if (d.shareLimits.maxRatio > 0) d.shareLimits.maxRatio.toString() else "") }
                    var seedMinInput by remember(d.shareLimits.maxSeedTimeSecs) { mutableStateOf(if (d.shareLimits.maxSeedTimeSecs > 0) (d.shareLimits.maxSeedTimeSecs / 60).toString() else "") }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(d.summary.state.label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                    Text(String.format(Locale.US, "%.1f%%", d.summary.progress * 100f), style = MaterialTheme.typography.titleMedium)
                                }
                                WavyTransferProgress(
                                    progress = d.summary.progress,
                                    isActive = d.summary.state.isActive,
                                    isError = d.summary.state == TorrentStatus.ERROR || d.summary.state == TorrentStatus.BLOCKED_BY_VPN
                                )
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("↓ ${StorageHelper.formatSpeed(d.summary.downloadSpeedBps)} · ↑ ${StorageHelper.formatSpeed(d.summary.uploadSpeedBps)}", style = MaterialTheme.typography.bodySmall)
                                    Text("ETA ${StorageHelper.formatEta(d.summary.etaSecs)}", style = MaterialTheme.typography.bodySmall)
                                }
                                Text(
                                    "${StorageHelper.formatBytes(d.summary.completedBytes)} / ${StorageHelper.formatBytes(d.summary.totalBytes)} · Ratio ${String.format(Locale.US, "%.2f", d.summary.ratio)} · Peers ${d.summary.connectedPeers}/${d.summary.knownPeers}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                DualSparklineCanvas(
                                    downloadHistory = d.downloadHistory,
                                    uploadHistory = d.uploadHistory,
                                    dlColor = MaterialTheme.colorScheme.primary,
                                    ulColor = MaterialTheme.colorScheme.secondary,
                                    gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                    modifier = Modifier.fillMaxWidth().height(56.dp)
                                )
                            }
                        }

                        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Piece Map (${d.pieceCount})", style = MaterialTheme.typography.titleSmall)
                                PieceMapVisualizer(pieceStates = d.pieceStates, height = 56.dp)
                            }
                        }

                        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Sequential download", style = MaterialTheme.typography.bodyLarge)
                                    Switch(checked = d.summary.sequential, onCheckedChange = { viewModel.setSequential(infoHash, it) })
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    FilledTonalButton(onClick = { viewModel.forceReannounce(infoHash) }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Reannounce")
                                    }
                                    FilledTonalButton(onClick = { viewModel.recheck(infoHash) }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Recheck")
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        var exported = 0
                                        d.files.filter { it.progress >= 0.9999f }.forEach { f ->
                                            val local = File(d.summary.saveDir, f.path)
                                            if (StorageHelper.exportToPublicDownloads(context, local) != null) exported++
                                        }
                                        viewModel.notifyMessage(if (exported > 0) "Exported $exported file(s) to Downloads/Drift" else "No completed files to export")
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Export completed to Downloads/Drift")
                                }
                            }
                        }

                        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Seeding Rules", style = MaterialTheme.typography.titleSmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = ratioInput,
                                        onValueChange = { ratioInput = it },
                                        label = { Text("Max Ratio") },
                                        placeholder = { Text("0 = ∞") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = seedMinInput,
                                        onValueChange = { seedMinInput = it },
                                        label = { Text("Max Mins") },
                                        placeholder = { Text("0 = ∞") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Button(onClick = {
                                    viewModel.setShareLimits(
                                        infoHash,
                                        ShareLimitsUi(
                                            maxRatio = ratioInput.toDoubleOrNull() ?: 0.0,
                                            maxSeedTimeSecs = (seedMinInput.toLongOrNull() ?: 0L) * 60L
                                        )
                                    )
                                }) { Text("Save seeding rules") }
                            }
                        }
                    }
                }
                1 -> {
                    if (d.files.isEmpty()) {
                        Text("Metadata not available yet.", modifier = Modifier.padding(24.dp))
                    } else {
                        FolderTreeFilePicker(
                            files = d.files,
                            priorities = d.files.map { it.priority },
                            showProgress = true,
                            onPrioritiesChanged = { viewModel.setFilePriorities(infoHash, it) },
                            onStreamFile = { file: TorrentFileUi ->
                                scope.launch {
                                    viewModel.streamUrl(infoHash, file.index)
                                        .onSuccess { url ->
                                            val name = file.path.substringAfterLast('/')
                                            StorageHelper.openStreamUrl(context, url, name)
                                        }
                                        .onFailure { viewModel.notifyMessage(it.message ?: "Stream unavailable") }
                                }
                            },
                            onOpenFile = { file: TorrentFileUi ->
                                val local = File(d.summary.saveDir, file.path)
                                if (StorageHelper.isHighRiskFile(local.name)) {
                                    pendingRiskyFile = local
                                } else if (!StorageHelper.openLocalFile(context, local)) {
                                    viewModel.notifyMessage("File not found on disk yet")
                                }
                            },
                            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
                2 -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (d.peers.isEmpty()) {
                            item { Text("No active peers connected.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        items(d.peers, key = { it.addr }) { p ->
                            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(p.addr, style = MaterialTheme.typography.titleSmall)
                                            if (p.encrypted) {
                                                Spacer(Modifier.width(6.dp))
                                                Icon(Icons.Rounded.Lock, contentDescription = "MSE/PE Encrypted", tint = Color(0xFF4ADE80), modifier = Modifier.size(14.dp))
                                                Text(" RC4", style = MaterialTheme.typography.labelSmall, color = Color(0xFF4ADE80))
                                            }
                                        }
                                        Text(
                                            "${p.client} · ${if (p.incoming) "IN" else "OUT"} · ${(p.progress * 100).toInt()}%",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("↓ ${StorageHelper.formatSpeed(p.downloadSpeedBps)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                        Text("↑ ${StorageHelper.formatSpeed(p.uploadSpeedBps)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
                3 -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { showAddTracker = true }) {
                                    Icon(Icons.Rounded.Add, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Add Tracker")
                                }
                                OutlinedButton(onClick = { viewModel.forceReannounce(infoHash) }) {
                                    Text("Announce All")
                                }
                            }
                        }
                        items(d.trackers, key = { "${it.tier}:${it.url}" }) { tr ->
                            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                                    Text(tr.url, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "Tier ${tr.tier} · ${tr.status} · S:${tr.seeders} L:${tr.leechers}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                4 -> {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        InfoRow("Info Hash", d.summary.infoHash)
                        InfoRow("Save Location", d.summary.saveDir)
                        InfoRow("Piece Size", StorageHelper.formatBytes(d.pieceLength))
                        InfoRow("Piece Count", d.pieceCount.toString())
                        InfoRow("Swarm Privacy", if (d.summary.isPrivate) "Private (BEP 27 — DHT/PEX disabled)" else "Public")
                        d.comment?.let { InfoRow("Comment", it) }
                        Spacer(Modifier.height(6.dp))
                        PieceMapVisualizer(pieceStates = d.pieceStates, height = 110.dp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cb.setPrimaryClip(ClipData.newPlainText("infohash", d.summary.infoHash))
                                    viewModel.notifyMessage("Info hash copied")
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy Hash")
                            }
                            OutlinedButton(
                                onClick = {
                                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cb.setPrimaryClip(ClipData.newPlainText("magnet", d.magnetUri))
                                    viewModel.notifyMessage("Magnet URI copied")
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy Magnet")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDeleteDialog) {
        var deleteFiles by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Remove Torrent?") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = deleteFiles, onCheckedChange = { deleteFiles = it })
                    Text("Also delete downloaded files from disk")
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.remove(infoHash, deleteFiles)
                        showDeleteDialog = false
                        onBack?.invoke()
                    }
                ) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("Cancel") } }
        )
    }

    if (showAddTracker) {
        var url by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddTracker = false },
            title = { Text("Add Tracker") },
            text = { OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("udp:// or https:// URL") }, singleLine = true) },
            confirmButton = {
                Button(onClick = { viewModel.addTracker(infoHash, url); showAddTracker = false }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { showAddTracker = false }) { Text("Cancel") } }
        )
    }

    pendingRiskyFile?.let { risky ->
        AlertDialog(
            onDismissRequest = { pendingRiskyFile = null },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Executable File Warning") },
            text = { Text("${risky.name} is an executable or installer package downloaded from a peer swarm. Only open it if you completely trust the source.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        StorageHelper.openLocalFile(context, risky)
                        pendingRiskyFile = null
                    }
                ) { Text("Open anyway") }
            },
            dismissButton = { TextButton(onClick = { pendingRiskyFile = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
