package dev.drift.torrent.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.TorrentStatus
import dev.drift.torrent.engine.TorrentSummaryUi
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.SpeedSparklineCard
import dev.drift.torrent.ui.components.WavyTransferProgress
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import dev.drift.torrent.ui.viewmodel.TransferFilter
import dev.drift.torrent.ui.viewmodel.TransferSort
import java.util.Locale

@Composable
fun TransfersScreen(
    viewModel: DriftViewModel,
    onOpenDetail: (String) -> Unit,
    onOpenAddSheet: () -> Unit,
    onOpenCreateScreen: () -> Unit,
    onJumpToSecurity: () -> Unit
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    var showSortMenu by remember { mutableStateOf(false) }
    var fabExpanded by remember { mutableStateOf(false) }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val twoPane = maxWidth >= 840.dp

        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(if (twoPane) 0.48f else 1f)
                    .fillMaxHeight()
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item(key = "header") {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Drift", style = MaterialTheme.typography.headlineMedium)
                            Box {
                                IconButton(onClick = { showSortMenu = true }) {
                                    Icon(Icons.Rounded.Sort, contentDescription = "Sort transfers")
                                }
                                DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                    TransferSort.entries.forEach { sort ->
                                        DropdownMenuItem(
                                            text = { Text(sort.label) },
                                            onClick = { viewModel.setSort(sort); showSortMenu = false }
                                        )
                                    }
                                }
                            }
                        }
                    }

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
                            OutlinedTextField(
                                value = state.searchQuery,
                                onValueChange = { viewModel.setSearchQuery(it) },
                                placeholder = { Text("Search torrents…") },
                                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp)
                            )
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
                        }
                    }

                    if (state.filteredTorrents.isEmpty()) {
                        item(key = "empty") {
                            Surface(
                                shape = RoundedCornerShape(22.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("No transfers here", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "Tap + to paste a magnet link, open a .torrent file, or create a new torrent.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    } else {
                        items(
                            items = state.filteredTorrents,
                            key = { it.infoHash },
                            contentType = { "torrent_card" }
                        ) { torrent ->
                            TorrentRowCard(
                                torrent = torrent,
                                selected = twoPane && state.selectedHash == torrent.infoHash,
                                onClick = {
                                    if (twoPane) viewModel.selectTorrent(torrent.infoHash)
                                    else onOpenDetail(torrent.infoHash)
                                },
                                onTogglePause = {
                                    if (torrent.state == TorrentStatus.PAUSED) viewModel.resume(torrent.infoHash)
                                    else viewModel.pause(torrent.infoHash)
                                }
                            )
                        }
                    }

                    item(key = "bottom_spacer") { Spacer(Modifier.height(92.dp)) }
                }

                // Expressive expandable FAB menu
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(18.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (fabExpanded) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text("Create .torrent", modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
                            }
                            SmallFloatingActionButton(onClick = { fabExpanded = false; onOpenCreateScreen() }) {
                                Icon(Icons.Rounded.CreateNewFolder, contentDescription = "Create .torrent")
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text("Add Magnet / File", modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
                            }
                            ExtendedFloatingActionButton(
                                text = { Text("Add") },
                                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                                onClick = { fabExpanded = false; onOpenAddSheet() }
                            )
                        }
                    }
                    FloatingActionButton(
                        onClick = { fabExpanded = !fabExpanded },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ) {
                        Icon(
                            if (fabExpanded) Icons.Rounded.Close else Icons.Rounded.Add,
                            contentDescription = "Add torrent"
                        )
                    }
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
}

@Composable
private fun TorrentRowCard(
    torrent: TorrentSummaryUi,
    selected: Boolean,
    onClick: () -> Unit,
    onTogglePause: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalIconButton(onClick = onTogglePause, modifier = Modifier.size(34.dp)) {
                    Icon(
                        if (torrent.state == TorrentStatus.PAUSED) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = if (torrent.state == TorrentStatus.PAUSED) "Resume" else "Pause",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            WavyTransferProgress(
                progress = torrent.progress,
                isActive = torrent.state.isActive,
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
