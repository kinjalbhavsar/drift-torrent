package dev.drift.torrent.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.FileDownload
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
import androidx.compose.material3.InputChip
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.drift.torrent.MediaPlayerActivity
import dev.drift.torrent.R
import dev.drift.torrent.engine.FilePriorityModel
import dev.drift.torrent.engine.ShareLimitsUi
import dev.drift.torrent.engine.TorrentFileUi
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.DualSparklineCanvas
import dev.drift.torrent.ui.components.FolderTreeFilePicker
import dev.drift.torrent.ui.components.PieceMapVisualizer
import dev.drift.torrent.ui.components.WavyTransferProgress
import dev.drift.torrent.ui.theme.LocalDriftSemanticColors
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private val DETAIL_TABS = listOf("Overview", "Files", "Peers", "Trackers", "Info")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TorrentDetailScreen(
    infoHash: String,
    viewModel: DriftViewModel,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var activeTab by remember(infoHash) { mutableIntStateOf(0) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showAddTracker by remember { mutableStateOf(false) }
    var showMoveStorage by remember { mutableStateOf(false) }
    var showAddTag by remember { mutableStateOf(false) }
    var lanCastUrl by remember { mutableStateOf<String?>(null) }
    var pendingRiskyFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(infoHash, lifecycleOwner) {
        viewModel.selectTorrent(infoHash)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                viewModel.refreshSelectedDetailSuspend(infoHash)
                delay(1_000L)
            }
        }
    }

    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val detail by viewModel.selectedDetail.collectAsStateWithLifecycle()
    val d = detail?.takeIf { it.summary.infoHash == infoHash }
    val tags = state.torrentTags[infoHash].orEmpty()

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                windowInsets = if (onBack == null) WindowInsets(0) else TopAppBarDefaults.windowInsets,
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
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                        }
                    }
                },
                actions = {
                    if (d != null) {
                        val canResume = d.summary.state == TorrentStatus.PAUSED ||
                            d.summary.state == TorrentStatus.ERROR ||
                            d.summary.state == TorrentStatus.QUEUED
                        IconButton(onClick = {
                            if (canResume) viewModel.resume(infoHash) else viewModel.pause(infoHash)
                        }) {
                            Icon(
                                if (canResume) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = if (canResume) "Resume" else "Pause"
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

            val firstMedia = d.files.firstOrNull { f ->
                val ext = f.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
                ext in setOf("mp4", "mkv", "avi", "webm", "mov", "m4v", "mp3", "flac")
            }

            AnimatedContent(
                targetState = activeTab,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "detail_tab",
                modifier = Modifier.weight(1f)
            ) { tabIdx ->
                when (tabIdx) {
                    0 -> {
                        var ratioInput by remember(infoHash, d.shareLimits.maxRatio) {
                            mutableStateOf(if (d.shareLimits.maxRatio > 0) d.shareLimits.maxRatio.toString() else "")
                        }
                        var seedMinInput by remember(infoHash, d.shareLimits.maxSeedTimeSecs) {
                            mutableStateOf(if (d.shareLimits.maxSeedTimeSecs > 0) (d.shareLimits.maxSeedTimeSecs / 60).toString() else "")
                        }
                        var dlLimitKb by remember(infoHash, d.downloadLimitBps) {
                            mutableStateOf(if (d.downloadLimitBps > 0) (d.downloadLimitBps / 1024).toString() else "")
                        }
                        var ulLimitKb by remember(infoHash, d.uploadLimitBps) {
                            mutableStateOf(if (d.uploadLimitBps > 0) (d.uploadLimitBps / 1024).toString() else "")
                        }
                        val isMoving = d.summary.downloadSpeedBps > 0L || d.summary.uploadSpeedBps > 0L || d.summary.state == TorrentStatus.CHECKING

                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .imePadding()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            if (d.summary.state == TorrentStatus.ERROR && !d.summary.errorMessage.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                                        Text(
                                            d.summary.errorMessage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                            }

                            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            d.summary.state.label,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = if (d.summary.state == TorrentStatus.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                        )
                                        Text(String.format(Locale.US, "%.1f%%", d.summary.progress * 100f), style = MaterialTheme.typography.titleMedium)
                                    }
                                    WavyTransferProgress(
                                        progress = d.summary.progress,
                                        isActive = d.summary.state.isActive,
                                        isMoving = isMoving,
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

                            if (firstMedia != null) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    Button(
                                        onClick = {
                                            MediaPlayerActivity.launch(context, infoHash, firstMedia.index, firstMedia.path.substringAfterLast('/'))
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Play in Drift")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                viewModel.createLanCastUrl(infoHash, firstMedia.index)
                                                    .onSuccess { lanCastUrl = it }
                                                    .onFailure { viewModel.notifyMessage(it.message ?: "LAN cast unavailable") }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Rounded.Cast, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("LAN Cast")
                                    }
                                }
                            }

                            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Piece Map (${d.pieceCount})", style = MaterialTheme.typography.titleSmall)
                                    PieceMapVisualizer(pieceStates = d.pieceStates, height = 64.dp)
                                }
                            }

                            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Tags", style = MaterialTheme.typography.titleSmall)
                                        TextButton(onClick = { showAddTag = true }) { Text("+ Add tag") }
                                    }
                                    if (tags.isEmpty()) {
                                        Text("No tags assigned.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    } else {
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            tags.forEach { tag ->
                                                InputChip(
                                                    selected = false,
                                                    onClick = { viewModel.removeTag(infoHash, tag) },
                                                    label = { Text(tag) },
                                                    trailingIcon = { Icon(Icons.Rounded.Close, contentDescription = "Remove tag", modifier = Modifier.size(14.dp)) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Sequential download", style = MaterialTheme.typography.bodyLarge)
                                        Switch(checked = d.summary.sequential, onCheckedChange = { viewModel.setSequential(infoHash, it) })
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Super-seeding (BEP 16)", style = MaterialTheme.typography.bodyLarge)
                                        Switch(checked = d.superSeeding, onCheckedChange = { viewModel.setSuperSeeding(infoHash, it) })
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
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        OutlinedButton(onClick = { showMoveStorage = true }, modifier = Modifier.weight(1f)) {
                                            Icon(Icons.Rounded.DriveFileMove, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Move")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                scope.launch {
                                                    viewModel.exportTorrentBytes(infoHash)
                                                        .onSuccess { bytes ->
                                                            val saved = withContext(Dispatchers.IO) {
                                                                if (bytes.isEmpty()) return@withContext false
                                                                val tmp = File(StorageHelper.shareCacheDir(context), "${d.summary.infoHash.take(12)}.torrent")
                                                                tmp.writeBytes(bytes)
                                                                val uri = StorageHelper.exportToPublicDownloads(context, tmp)
                                                                tmp.delete()
                                                                uri != null
                                                            }
                                                            viewModel.notifyMessage(if (saved) "Exported .torrent to Downloads/Drift" else "Metadata not ready to export")
                                                        }
                                                        .onFailure { viewModel.notifyMessage(it.message ?: "Export failed") }
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(".torrent")
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val exported = withContext(Dispatchers.IO) {
                                                    var count = 0
                                                    val baseDir = File(d.summary.saveDir)
                                                    d.files.filter {
                                                        it.priority != FilePriorityModel.SKIP && it.length > 0L && it.completedBytes >= it.length
                                                    }.forEach { f ->
                                                        val local = File(baseDir, f.path)
                                                        if (StorageHelper.isWithinDir(baseDir, local) &&
                                                            StorageHelper.exportToPublicDownloads(context, local) != null
                                                        ) {
                                                            count++
                                                        }
                                                    }
                                                    count
                                                }
                                                viewModel.notifyMessage(if (exported > 0) "Exported $exported file(s) to Downloads/Drift" else "No completed files to export")
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Export completed to Downloads/Drift")
                                    }
                                    val safFailures by viewModel.safExportFailures.collectAsStateWithLifecycle()
                                    val safErr = safFailures[infoHash]
                                    if (!safErr.isNullOrBlank()) {
                                        Text(
                                            "Auto-export failed: $safErr",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                        OutlinedButton(
                                            onClick = { viewModel.retrySafExport(infoHash) },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("Retry SAF Export")
                                        }
                                    }
                                }
                            }

                            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Per-Torrent Speed Limits", style = MaterialTheme.typography.titleSmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedTextField(
                                            value = dlLimitKb,
                                            onValueChange = { dlLimitKb = it.filter { c -> c.isDigit() } },
                                            label = { Text("DL KB/s") },
                                            placeholder = { Text("0 = ∞") },
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        OutlinedTextField(
                                            value = ulLimitKb,
                                            onValueChange = { ulLimitKb = it.filter { c -> c.isDigit() } },
                                            label = { Text("UL KB/s") },
                                            placeholder = { Text("0 = ∞") },
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    Button(onClick = {
                                        viewModel.setTorrentLimits(
                                            infoHash,
                                            (dlLimitKb.toLongOrNull() ?: 0L).coerceIn(0L, 1_000_000_000L) * 1024L,
                                            (ulLimitKb.toLongOrNull() ?: 0L).coerceIn(0L, 1_000_000_000L) * 1024L
                                        )
                                    }) { Text("Save speed limits") }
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
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        OutlinedTextField(
                                            value = seedMinInput,
                                            onValueChange = { seedMinInput = it.filter { c -> c.isDigit() } },
                                            label = { Text("Max Mins") },
                                            placeholder = { Text("0 = ∞") },
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    Button(onClick = {
                                        viewModel.setShareLimits(
                                            infoHash,
                                            ShareLimitsUi(
                                                maxRatio = ratioInput.toDoubleOrNull()?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0,
                                                maxSeedTimeSecs = (seedMinInput.toLongOrNull() ?: 0L).coerceIn(0L, 1_000_000L) * 60L
                                            )
                                        )
                                    }) { Text("Save seeding rules") }
                                }
                            }
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                    1 -> {
                        if (d.files.isEmpty()) {
                            Text("Metadata not available yet.", modifier = Modifier.padding(24.dp))
                        } else {
                            Column(modifier = Modifier.fillMaxSize()) {
                                if (firstMedia != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        FilledTonalButton(
                                            onClick = {
                                                MediaPlayerActivity.launch(context, infoHash, firstMedia.index, firstMedia.path.substringAfterLast('/'))
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Play in Drift")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                scope.launch {
                                                    viewModel.createLanCastUrl(infoHash, firstMedia.index)
                                                        .onSuccess { lanCastUrl = it }
                                                        .onFailure { viewModel.notifyMessage(it.message ?: "LAN cast unavailable") }
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(Icons.Rounded.Cast, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("LAN Cast URL")
                                        }
                                    }
                                }
                                androidx.compose.runtime.key(infoHash) {
                                    FolderTreeFilePicker(
                                        files = d.files,
                                        priorities = d.files.map { it.priority },
                                        showProgress = true,
                                        onPrioritiesChanged = { viewModel.setFilePriorities(infoHash, it) },
                                        onStreamFile = { file: TorrentFileUi ->
                                            val name = file.path.substringAfterLast('/')
                                            MediaPlayerActivity.launch(context, infoHash, file.index, name)
                                        },
                                        onOpenFile = { file: TorrentFileUi ->
                                            val baseDir = File(d.summary.saveDir)
                                            val local = File(baseDir, file.path)
                                            if (!StorageHelper.isWithinDir(baseDir, local)) {
                                                viewModel.notifyMessage("Blocked unsafe file path")
                                            } else if (StorageHelper.isHighRiskFile(local.name)) {
                                                pendingRiskyFile = local
                                            } else {
                                                when (StorageHelper.openLocalFileResult(context, local)) {
                                                    StorageHelper.OpenFileResult.OPENED -> {}
                                                    StorageHelper.OpenFileResult.NOT_FOUND ->
                                                        viewModel.notifyMessage("File not found on disk yet")
                                                    StorageHelper.OpenFileResult.OUTSIDE_FILE_PROVIDER_ROOT ->
                                                        viewModel.notifyMessage("Cannot open directly: folder is outside app FileProvider roots. Export to Downloads or open from a file manager.")
                                                    StorageHelper.OpenFileResult.FAILED ->
                                                        viewModel.notifyMessage("Could not open file with an external app")
                                                }
                                            }
                                        },
                                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                    2 -> {
                        val successColor = LocalDriftSemanticColors.current.success
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (d.peers.isEmpty()) {
                                item { Text("No active peers connected.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            }
                            itemsIndexed(d.peers, key = { idx, p -> "${p.addr}:$idx" }) { _, p ->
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
                                                    Icon(Icons.Rounded.Lock, contentDescription = "MSE/PE Encrypted", tint = successColor, modifier = Modifier.size(14.dp))
                                                    Text(" RC4", style = MaterialTheme.typography.labelSmall, color = successColor)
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
                            itemsIndexed(d.trackers, key = { idx, tr -> "${tr.tier}:${tr.url}:$idx" }) { _, tr ->
                                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(tr.url, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "Tier ${tr.tier} · ${tr.status} · S:${tr.seeders} L:${tr.leechers}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        IconButton(onClick = { viewModel.removeTracker(infoHash, tr.url) }) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove tracker")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        Column(
                            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            InfoRow("Protocol Version", d.version.label)
                            InfoRow("Info Hash (v1/trunc)", d.summary.infoHash, monospace = true)
                            d.infoHashV2?.let { InfoRow("Info Hash v2 (SHA-256)", it, monospace = true) }
                            InfoRow("Save Location", d.summary.saveDir, monospace = true)
                            InfoRow("Piece Size", StorageHelper.formatBytes(d.pieceLength))
                            InfoRow("Piece Count", d.pieceCount.toString())
                            InfoRow("Swarm Privacy", if (d.summary.isPrivate) "Private (BEP 27 — DHT/PEX/LSD disabled)" else "Public")
                            d.comment?.let { InfoRow("Comment", it) }
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = {
                                        StorageHelper.copySensitiveToClipboard(context, "infohash", d.summary.infoHash)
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
                                        StorageHelper.copySensitiveToClipboard(context, "magnet", d.magnetUri)
                                        viewModel.notifyMessage("Magnet URI copied")
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Copy Magnet")
                                }
                            }
                            Spacer(Modifier.height(24.dp))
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
                Button(
                    enabled = url.isNotBlank(),
                    onClick = { viewModel.addTracker(infoHash, url.trim()); showAddTracker = false }
                ) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { showAddTracker = false }) { Text("Cancel") } }
        )
    }

    if (showMoveStorage && d != null) {
        var newDir by remember { mutableStateOf(d.summary.saveDir) }
        AlertDialog(
            onDismissRequest = { showMoveStorage = false },
            title = { Text("Move Storage") },
            text = {
                if (dev.drift.torrent.BuildConfig.IS_FOSS) {
                    OutlinedTextField(
                        value = newDir,
                        onValueChange = { newDir = it },
                        label = { Text("Destination directory") },
                        singleLine = true
                    )
                } else {
                    Text(
                        "On Google Play, downloads stay inside app-owned storage. Use SAF Export Folder in Settings to copy completed files elsewhere.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                if (dev.drift.torrent.BuildConfig.IS_FOSS) {
                    Button(
                        enabled = newDir.isNotBlank(),
                        onClick = {
                            val target = newDir.trim()
                            if (StorageHelper.isInternalAppPrivatePath(context, target)) {
                                viewModel.notifyMessage("Blocked unsafe path inside app-private storage")
                            } else {
                                viewModel.moveTorrentStorage(infoHash, target)
                                showMoveStorage = false
                            }
                        }
                    ) { Text("Move") }
                }
            },
            dismissButton = { TextButton(onClick = { showMoveStorage = false }) { Text(if (dev.drift.torrent.BuildConfig.IS_FOSS) "Cancel" else "Close") } }
        )
    }

    if (showAddTag) {
        var tag by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddTag = false },
            title = { Text("Add Tag") },
            text = { OutlinedTextField(value = tag, onValueChange = { tag = it }, label = { Text("Tag name") }, singleLine = true) },
            confirmButton = {
                Button(
                    enabled = tag.isNotBlank(),
                    onClick = {
                        viewModel.addTag(infoHash, tag)
                        showAddTag = false
                    }
                ) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { showAddTag = false }) { Text("Cancel") } }
        )
    }

    lanCastUrl?.let { url ->
        AlertDialog(
            onDismissRequest = { lanCastUrl = null },
            title = { Text("LAN Cast Stream URL") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Expires in 1 hour. Open in VLC, Kodi, or any LAN media player:", style = MaterialTheme.typography.bodySmall)
                    SelectionContainer {
                        Text(url, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    StorageHelper.copySensitiveToClipboard(context, "lan_cast_url", url)
                    viewModel.notifyMessage("LAN cast URL copied")
                    lanCastUrl = null
                }) { Text("Copy URL") }
            },
            dismissButton = { TextButton(onClick = { lanCastUrl = null }) { Text("Close") } }
        )
    }

    pendingRiskyFile?.let { risky ->
        AlertDialog(
            onDismissRequest = { pendingRiskyFile = null },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Executable File Warning") },
            text = { Text("${risky.name}: ${stringResource(R.string.risky_file_warning)}") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        when (StorageHelper.openLocalFileResult(context, risky)) {
                            StorageHelper.OpenFileResult.OPENED -> {}
                            StorageHelper.OpenFileResult.NOT_FOUND ->
                                viewModel.notifyMessage("File not found on disk yet")
                            StorageHelper.OpenFileResult.OUTSIDE_FILE_PROVIDER_ROOT ->
                                viewModel.notifyMessage("Cannot open directly: folder is outside app FileProvider roots.")
                            StorageHelper.OpenFileResult.FAILED ->
                                viewModel.notifyMessage("Could not open file with an external app")
                        }
                        pendingRiskyFile = null
                    }
                ) { Text("Open anyway") }
            },
            dismissButton = { TextButton(onClick = { pendingRiskyFile = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, monospace: Boolean = false) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer {
                Text(
                    value,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
                )
            }
        }
    }
}
