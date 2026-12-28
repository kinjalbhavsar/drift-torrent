package dev.drift.torrent.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Label
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.engine.TorrentSummaryUi
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.SpeedSparklineCard
import dev.drift.torrent.ui.components.WavyTransferProgress
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import dev.drift.torrent.ui.viewmodel.TransferFilter
import dev.drift.torrent.ui.viewmodel.TransferSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun TransfersScreen(
    viewModel: DriftViewModel,
    twoPane: Boolean = false,
    onOpenDetail: (String) -> Unit,
    onOpenAddSheet: () -> Unit,
    onOpenCreateScreen: () -> Unit,
    onJumpToSecurity: () -> Unit
) {
    val context = LocalContext.current
    val noPickerMsg = stringResource(dev.drift.torrent.R.string.no_file_picker_available)
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var showSortMenu by remember { mutableStateOf(false) }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var multiSelected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchRemoveDialog by remember { mutableStateOf(false) }
    var showBatchTagDialog by remember { mutableStateOf(false) }
    var showSelectionOverflow by remember { mutableStateOf(false) }

    val openTorrentFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use {
                        StorageHelper.readBounded(it, 16L * 1024L * 1024L)
                    } ?: error("Unable to read selected file")
                }
            }.onSuccess { bytes ->
                viewModel.inspectTorrentBytes(bytes)
            }.onFailure { err ->
                viewModel.showMessage(err.message ?: "Unable to read .torrent file")
            }
        }
    }

    val selectionMode = multiSelected.isNotEmpty()
    val showSearchField = searchExpanded || state.searchQuery.isNotBlank()
    BackHandler(enabled = selectionMode) { multiSelected = emptySet() }

    Box(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(if (twoPane) 0.48f else 1f)
                    .fillMaxHeight()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                ) {
                    // Pinned header & contextual multi-select bar stay fixed above scrolling list.
                    AnimatedContent(
                        targetState = selectionMode,
                        transitionSpec = { fadeIn() togetherWith fadeOut() },
                        label = "transfers_header",
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    ) { inSelection ->
                        if (inSelection) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(onClick = { multiSelected = emptySet() }) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Exit selection")
                                    }
                                    Text(
                                        text = "${multiSelected.size} selected",
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(onClick = {
                                        multiSelected = state.filteredTorrents.map { it.infoHash }.toSet()
                                    }) {
                                        Icon(Icons.Rounded.SelectAll, contentDescription = "Select all")
                                    }
                                    IconButton(onClick = {
                                        viewModel.batchResume(multiSelected)
                                        multiSelected = emptySet()
                                    }) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume selected")
                                    }
                                    IconButton(onClick = {
                                        viewModel.batchPause(multiSelected)
                                        multiSelected = emptySet()
                                    }) {
                                        Icon(Icons.Rounded.Pause, contentDescription = "Pause selected")
                                    }
                                    Box {
                                        IconButton(onClick = { showSelectionOverflow = true }) {
                                            Icon(Icons.Rounded.MoreVert, contentDescription = "More actions")
                                        }
                                        DropdownMenu(
                                            expanded = showSelectionOverflow,
                                            onDismissRequest = { showSelectionOverflow = false }
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text("Tag selected") },
                                                leadingIcon = { Icon(Icons.Rounded.Label, contentDescription = null) },
                                                onClick = {
                                                    showSelectionOverflow = false
                                                    showBatchTagDialog = true
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Remove selected") },
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Rounded.DeleteOutline,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.error
                                                    )
                                                },
                                                onClick = {
                                                    showSelectionOverflow = false
                                                    showBatchRemoveDialog = true
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("Drift", style = MaterialTheme.typography.headlineMedium)
                                    if (state.usingAltLimits) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.tertiaryContainer
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Icon(Icons.Rounded.Schedule, contentDescription = null, modifier = Modifier.size(13.dp))
                                                Text("Alt", style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = {
                                        if (showSearchField && state.searchQuery.isNotEmpty()) {
                                            viewModel.setSearchQuery("")
                                        }
                                        searchExpanded = !showSearchField
                                    }) {
                                        Icon(
                                            if (showSearchField) Icons.Rounded.Close else Icons.Rounded.Search,
                                            contentDescription = if (showSearchField) "Close search" else "Search transfers"
                                        )
                                    }
                                    IconButton(onClick = onOpenCreateScreen) {
                                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = "Create .torrent")
                                    }
                                    Box {
                                        IconButton(onClick = { showSortMenu = true }) {
                                            Icon(Icons.Rounded.Sort, contentDescription = "Sort transfers")
                                        }
                                        DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                            TransferSort.entries.forEach { sort ->
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            if (state.sort == sort) "✓ ${sort.label}" else sort.label
                                                        )
                                                    },
                                                    onClick = { viewModel.setSort(sort); showSortMenu = false }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "sparkline") {
                            SpeedSparklineCard(
                                downloadSpeedBps = state.snapshot.downloadSpeedBps,
                                uploadSpeedBps = state.snapshot.uploadSpeedBps,
                                downloadHistory = state.snapshot.downloadHistory,
                                uploadHistory = state.snapshot.uploadHistory,
                                vpnActive = state.networkState.isVpnActive,
                                vpnOnlyMode = state.settings.vpnOnlyMode,
                                vpnBlocked = state.snapshot.vpnBlocked,
                                onVpnPillClick = onJumpToSecurity,
                                onPauseAll = { viewModel.pauseAll() },
                                onResumeAll = { viewModel.resumeAll() }
                            )
                        }

                        if (state.snapshot.vpnBlocked) {
                            item(key = "vpn_banner") {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.errorContainer
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("VPN Disconnected — Kill Switch Active", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                                            Text("All peer traffic is blocked until your VPN reconnects.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                                        }
                                        Button(onClick = { NetworkGuard.openVpnSettings(context) }) { Text("VPN") }
                                    }
                                }
                            }
                        }

                        item(key = "search_filters") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                AnimatedVisibility(
                                    visible = showSearchField,
                                    enter = expandVertically() + fadeIn(),
                                    exit = shrinkVertically() + fadeOut()
                                ) {
                                    OutlinedTextField(
                                        value = state.searchQuery,
                                        onValueChange = { viewModel.setSearchQuery(it) },
                                        placeholder = { Text("Search torrents…") },
                                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                        trailingIcon = {
                                            if (state.searchQuery.isNotEmpty()) {
                                                IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                                    Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                                                }
                                            }
                                        },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp)
                                    )
                                }
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    TransferFilter.entries.forEach { f ->
                                        FilterChip(
                                            selected = state.filter == f,
                                            onClick = { viewModel.setFilter(f) },
                                            label = { Text(f.label) }
                                        )
                                    }
                                }
                                if (state.availableTags.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        FilterChip(
                                            selected = state.selectedTag == null,
                                            onClick = { viewModel.setSelectedTag(null) },
                                            label = { Text("All tags") }
                                        )
                                        state.availableTags.forEach { tag ->
                                            FilterChip(
                                                selected = state.selectedTag == tag,
                                                onClick = {
                                                    viewModel.setSelectedTag(if (state.selectedTag == tag) null else tag)
                                                },
                                                leadingIcon = { Icon(Icons.Rounded.Label, contentDescription = null, modifier = Modifier.size(14.dp)) },
                                                label = { Text(tag) }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (state.filteredTorrents.isEmpty()) {
                            item(key = "empty") {
                                val hasAnyTorrents = state.snapshot.torrents.isNotEmpty()
                                Surface(
                                    shape = RoundedCornerShape(22.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        if (hasAnyTorrents) {
                                            Text("No matching transfers", style = MaterialTheme.typography.titleMedium)
                                            Text(
                                                "Adjust your filter, tag, or search query to see your transfers.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            OutlinedButton(onClick = {
                                                viewModel.setFilter(TransferFilter.ALL)
                                                viewModel.setSelectedTag(null)
                                                viewModel.setSearchQuery("")
                                                searchExpanded = false
                                            }) {
                                                Text("Clear filters")
                                            }
                                        } else {
                                            Text("Ready when you are", style = MaterialTheme.typography.titleMedium)
                                            Text(
                                                "Paste a magnet link from your clipboard or open a .torrent file to begin.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                FilledTonalButton(onClick = {
                                                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                    val text = clip?.primaryClip
                                                        ?.takeIf { it.itemCount > 0 }
                                                        ?.getItemAt(0)
                                                        ?.coerceToText(context)
                                                        ?.toString()
                                                        ?.trim()
                                                        .orEmpty()
                                                    val match = Regex("""magnet:\?[^\s]+""", RegexOption.IGNORE_CASE).find(text)?.value
                                                    if (match != null) {
                                                        viewModel.inspectMagnet(match)
                                                    } else {
                                                        onOpenAddSheet()
                                                    }
                                                }) {
                                                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("Paste Magnet")
                                                }
                                                OutlinedButton(onClick = {
                                                    (context.applicationContext as? dev.drift.torrent.DriftApplication)?.suppressRelockForExternalPicker()
                                                    runCatching {
                                                        openTorrentFile.launch(arrayOf("application/x-bittorrent", "*/*"))
                                                    }.onFailure {
                                                        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.clearRelockSuppression()
                                                        viewModel.notifyMessage(noPickerMsg)
                                                    }
                                                }) {
                                                    Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("Open .torrent")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            items(
                                items = state.filteredTorrents,
                                key = { it.infoHash },
                                contentType = { "torrent_card" }
                            ) { torrent ->
                                val isChecked = torrent.infoHash in multiSelected
                                TorrentRowCard(
                                    torrent = torrent,
                                    tags = state.torrentTags[torrent.infoHash].orEmpty(),
                                    selected = isChecked || (twoPane && !selectionMode && state.selectedHash == torrent.infoHash),
                                    multiChecked = isChecked,
                                    modifier = Modifier.animateItem(),
                                    onClick = {
                                        if (selectionMode) {
                                            multiSelected = if (isChecked) multiSelected - torrent.infoHash else multiSelected + torrent.infoHash
                                        } else {
                                            onOpenDetail(torrent.infoHash)
                                        }
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        multiSelected = if (isChecked) multiSelected - torrent.infoHash else multiSelected + torrent.infoHash
                                    },
                                    onTogglePause = {
                                        if (torrent.state == TorrentStatus.PAUSED || torrent.state == TorrentStatus.ERROR || torrent.state == TorrentStatus.QUEUED) {
                                            viewModel.resume(torrent.infoHash)
                                        } else {
                                            viewModel.pause(torrent.infoHash)
                                        }
                                    }
                                )
                            }
                        }

                        item(key = "bottom_spacer") { Spacer(Modifier.height(92.dp)) }
                    }
                }

                // Direct 1-tap primary Add FAB (Create .torrent lives in the top header bar).
                FloatingActionButton(
                    onClick = onOpenAddSheet,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(18.dp)
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "Add torrent")
                }
            }

            if (twoPane) {
                Surface(
                    modifier = Modifier.weight(0.52f).fillMaxHeight(),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    val sel = state.selectedHash
                    if (sel != null) {
                        TorrentDetailScreen(infoHash = sel, viewModel = viewModel, onBack = null)
                    } else {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Select a torrent to inspect", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    if (showBatchRemoveDialog) {
        var deleteFiles by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showBatchRemoveDialog = false },
            title = { Text("Remove ${multiSelected.size} torrents?") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = deleteFiles, onCheckedChange = { deleteFiles = it })
                    Text("Also delete downloaded files")
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.batchRemove(multiSelected, deleteFiles)
                        multiSelected = emptySet()
                        showBatchRemoveDialog = false
                    }
                ) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { showBatchRemoveDialog = false }) { Text("Cancel") } }
        )
    }

    if (showBatchTagDialog) {
        var tagText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showBatchTagDialog = false },
            title = { Text("Tag ${multiSelected.size} torrents") },
            text = {
                OutlinedTextField(
                    value = tagText,
                    onValueChange = { tagText = it },
                    label = { Text("Tag name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    enabled = tagText.isNotBlank(),
                    onClick = {
                        viewModel.batchTag(multiSelected, tagText)
                        multiSelected = emptySet()
                        showBatchTagDialog = false
                    }
                ) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { showBatchTagDialog = false }) { Text("Cancel") } }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TorrentRowCard(
    torrent: TorrentSummaryUi,
    tags: List<String>,
    selected: Boolean,
    multiChecked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onTogglePause: () -> Unit,
    modifier: Modifier = Modifier
) {
    val canResume = torrent.state == TorrentStatus.PAUSED || torrent.state == TorrentStatus.ERROR || torrent.state == TorrentStatus.QUEUED
    val isMoving = torrent.downloadSpeedBps > 0L || torrent.uploadSpeedBps > 0L || torrent.state == TorrentStatus.CHECKING
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (multiChecked) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 8.dp).size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = torrent.name,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (torrent.isPrivate) {
                            Spacer(Modifier.width(5.dp))
                            Icon(Icons.Rounded.Lock, contentDescription = "Private", modifier = Modifier.size(13.dp), tint = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                    Text(
                        text = "${torrent.state.label} · ${String.format(Locale.US, "%.1f%%", torrent.progress * 100f)} · ${StorageHelper.formatBytes(torrent.completedBytes)}/${StorageHelper.formatBytes(torrent.totalBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (torrent.state == TorrentStatus.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (torrent.state == TorrentStatus.ERROR && !torrent.errorMessage.isNullOrBlank()) {
                        Text(
                            text = torrent.errorMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (tags.isNotEmpty()) {
                        Text(
                            text = tags.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                FilledTonalIconButton(onClick = onTogglePause) {
                    Icon(
                        if (canResume) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = if (canResume) "Resume" else "Pause"
                    )
                }
            }

            WavyTransferProgress(
                progress = torrent.progress,
                isActive = torrent.state.isActive,
                isMoving = isMoving,
                isError = torrent.state == TorrentStatus.ERROR || torrent.state == TorrentStatus.BLOCKED_BY_VPN
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "↓ ${StorageHelper.formatSpeed(torrent.downloadSpeedBps)}  ↑ ${StorageHelper.formatSpeed(torrent.uploadSpeedBps)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Peers ${torrent.connectedPeers} · ETA ${StorageHelper.formatEta(torrent.etaSecs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
