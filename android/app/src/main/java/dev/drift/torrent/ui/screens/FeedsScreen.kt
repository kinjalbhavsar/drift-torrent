package dev.drift.torrent.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RssFeed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.data.db.RssFeedEntity
import dev.drift.torrent.data.db.WatchedFolderEntity
import dev.drift.torrent.platform.RssSyncWorker
import dev.drift.torrent.platform.WatchFolderWorker
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FeedsScreen(viewModel: DriftViewModel) {
    val context = LocalContext.current
    val noPickerMsg = stringResource(dev.drift.torrent.R.string.no_file_picker_available)
    val scope = rememberCoroutineScope()
    val feeds by viewModel.rssFeeds.collectAsStateWithLifecycle()
    val items by viewModel.rssItems.collectAsStateWithLifecycle()
    val folders by viewModel.watchedFolders.collectAsStateWithLifecycle()
    var editingFeed by remember { mutableStateOf<RssFeedEntity?>(null) }
    var showFeedDialog by remember { mutableStateOf(false) }
    val showAddFolderDialog by viewModel.pendingWatchFolderDialog.collectAsStateWithLifecycle()
    var pendingDeleteFeed by remember { mutableStateOf<RssFeedEntity?>(null) }
    var pendingDeleteFolder by remember { mutableStateOf<WatchedFolderEntity?>(null) }

    val watchFolderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.dispatchPickerAction(
            context,
            dev.drift.torrent.ui.viewmodel.PendingPickerAction.WatchFolder(uri)
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Automation", style = MaterialTheme.typography.headlineMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalIconButton(onClick = {
                        RssSyncWorker.runNow(context)
                        WatchFolderWorker.runNow(context)
                        viewModel.notifyMessage("Refreshing feeds & watch folders…")
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh now")
                    }
                    FilledTonalIconButton(onClick = {
                        editingFeed = null
                        showFeedDialog = true
                    }) {
                        Icon(Icons.Rounded.Add, contentDescription = "Add RSS feed")
                    }
                }
            }
        }

        item {
            Text("RSS / Atom Feeds", style = MaterialTheme.typography.titleMedium)
        }

        if (feeds.isEmpty()) {
            item {
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
                        Text("No feeds added yet", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Add an RSS or Atom feed with regex filters to automatically enqueue matching releases.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = {
                            editingFeed = null
                            showFeedDialog = true
                        }) {
                            Icon(Icons.Rounded.RssFeed, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Add Feed")
                        }
                    }
                }
            }
        } else {
            items(feeds, key = { "feed:${it.id}" }) { feed ->
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.clickable {
                        editingFeed = feed
                        showFeedDialog = true
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(feed.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(feed.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (feed.includeRegex.isNotBlank() || feed.excludeRegex.isNotBlank()) {
                                Text(
                                    "Include: ${feed.includeRegex.ifBlank { "*" }} · Exclude: ${feed.excludeRegex.ifBlank { "none" }}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Text(
                                "Every ${feed.refreshMinutes}m · ${if (feed.autoDownload) "Auto-download" else "Manual"} · Tap to edit",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (feed.lastError != null) {
                                Text(feed.lastError, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        IconButton(onClick = { pendingDeleteFeed = feed }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete feed")
                        }
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Watched Folders", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = {
                    (context.applicationContext as? dev.drift.torrent.DriftApplication)?.suppressRelockForExternalPicker()
                    runCatching {
                        watchFolderPicker.launch(null)
                    }.onFailure {
                        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.clearRelockSuppression()
                        viewModel.notifyMessage(noPickerMsg)
                    }
                }) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Add Folder")
                }
            }
        }

        if (folders.isEmpty()) {
            item {
                Text(
                    "Any .torrent file placed in a watched folder is automatically added to Drift.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(folders, key = { "folder:${it.id}" }) { folder ->
                val hasPersistedGrant = remember(folder.uriOrPath, folder.isSafUri, folder.deleteSourceAfterAdd, folders) {
                    !folder.isSafUri || runCatching {
                        context.contentResolver.persistedUriPermissions.any { perm ->
                            perm.uri.toString() == folder.uriOrPath &&
                                perm.isReadPermission &&
                                (!folder.deleteSourceAfterAdd || perm.isWritePermission)
                        }
                    }.getOrDefault(false)
                }
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(folder.label, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${if (folder.enabled) "Enabled" else "Disabled"} · ${if (folder.isSafUri) "SAF" else folder.uriOrPath} · ${if (folder.autoStart) "Auto-start" else "Paused"}${if (folder.deleteSourceAfterAdd) " · Delete .torrent" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (folder.enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                            )
                            if (folder.isSafUri && !hasPersistedGrant) {
                                Text(
                                    "Permission needed — re-pick folder",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        Switch(
                            checked = folder.enabled,
                            onCheckedChange = { enabled ->
                                if (enabled && folder.isSafUri && !hasPersistedGrant) {
                                    viewModel.notifyMessage("Re-pick folder to grant required permission")
                                } else {
                                    viewModel.toggleWatchedFolder(folder, enabled)
                                }
                            }
                        )
                        IconButton(onClick = { pendingDeleteFolder = folder }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove watched folder")
                        }
                    }
                }
            }
        }

        if (items.isNotEmpty()) {
            item { Text("Recent Matches", style = MaterialTheme.typography.titleMedium) }
            items(items.take(25), key = { "item:${it.id}" }) { item ->
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (item.downloaded) "Downloaded" else if (item.matched) "Matched filter" else "Skipped",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (item.matched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val isMagnet = item.link.startsWith("magnet:", ignoreCase = true)
                        val isHttp = item.link.startsWith("http://", ignoreCase = true) ||
                            item.link.startsWith("https://", ignoreCase = true)
                        if (isMagnet || isHttp) {
                            IconButton(onClick = {
                                if (isMagnet) {
                                    viewModel.addMagnet(item.link)
                                } else {
                                    scope.launch {
                                        viewModel.fetchTorrentFromUrl(item.link, blockPrivateIps = true)
                                            .onSuccess { viewModel.inspectTorrentBytes(it) }
                                            .onFailure { viewModel.notifyMessage(it.message ?: "Failed to fetch .torrent") }
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.Download, contentDescription = "Download item")
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(80.dp)) }
    }

    if (showFeedDialog) {
        val existing = editingFeed
        var title by remember(existing) { mutableStateOf(existing?.title.orEmpty()) }
        var url by remember(existing) { mutableStateOf(existing?.url.orEmpty()) }
        var includeRegex by remember(existing) { mutableStateOf(existing?.includeRegex.orEmpty()) }
        var excludeRegex by remember(existing) { mutableStateOf(existing?.excludeRegex.orEmpty()) }
        var refreshMinutesText by remember(existing) { mutableStateOf((existing?.refreshMinutes ?: 30).toString()) }
        var autoDl by remember(existing) { mutableStateOf(existing?.autoDownload ?: true) }

        val includeError = remember(includeRegex) {
            dev.drift.torrent.platform.RssParser.validateRegex(includeRegex)
        }
        val excludeError = remember(excludeRegex) {
            dev.drift.torrent.platform.RssParser.validateRegex(excludeRegex)
        }

        AlertDialog(
            onDismissRequest = { showFeedDialog = false },
            title = { Text(if (existing == null) "Add RSS / Atom Feed" else "Edit RSS / Atom Feed") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Label") }, singleLine = true)
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("Feed URL (https://...)") }, singleLine = true)
                    OutlinedTextField(
                        value = includeRegex,
                        onValueChange = { includeRegex = it },
                        label = { Text("Include regex (optional)") },
                        isError = includeError != null,
                        supportingText = includeError?.let { { Text("Invalid regex: $it") } },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = excludeRegex,
                        onValueChange = { excludeRegex = it },
                        label = { Text("Exclude regex (optional)") },
                        isError = excludeError != null,
                        supportingText = excludeError?.let { { Text("Invalid regex: $it") } },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = refreshMinutesText,
                        onValueChange = { refreshMinutesText = it.filter { c -> c.isDigit() } },
                        label = { Text("Refresh interval (minutes, min 15)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-download matches")
                        Switch(checked = autoDl, onCheckedChange = { autoDl = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = (url.trim().startsWith("http://", ignoreCase = true) ||
                        url.trim().startsWith("https://", ignoreCase = true)) &&
                        includeError == null && excludeError == null,
                    onClick = {
                        val updated = (existing ?: RssFeedEntity(title = "", url = "")).copy(
                            title = title.ifBlank { url.substringAfter("://").substringBefore('/') },
                            url = url.trim(),
                            includeRegex = includeRegex.trim(),
                            excludeRegex = excludeRegex.trim(),
                            autoDownload = autoDl,
                            refreshMinutes = (refreshMinutesText.toIntOrNull() ?: 30).coerceIn(15, 1440)
                        )
                        viewModel.addRssFeed(updated)
                        showFeedDialog = false
                    }
                ) { Text(if (existing == null) "Add" else "Save") }
            },
            dismissButton = { TextButton(onClick = { showFeedDialog = false }) { Text("Cancel") } }
        )
    }

    showAddFolderDialog?.let { (label, uriStr) ->
        var autoStart by remember(uriStr) { mutableStateOf(true) }
        var deleteAfter by remember(uriStr) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { viewModel.dismissWatchFolderDialog() },
            title = { Text("Watch \"$label\"") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-start added torrents", modifier = Modifier.weight(1f))
                        Switch(checked = autoStart, onCheckedChange = { autoStart = it })
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Delete .torrent after adding", modifier = Modifier.weight(1f))
                        Switch(checked = deleteAfter, onCheckedChange = { deleteAfter = it })
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.addWatchedFolder(
                        WatchedFolderEntity(
                            label = label,
                            uriOrPath = uriStr,
                            isSafUri = true,
                            autoStart = autoStart,
                            deleteSourceAfterAdd = deleteAfter
                        )
                    )
                    viewModel.notifyMessage("Watching $label")
                    viewModel.dismissWatchFolderDialog()
                }) { Text("Watch") }
            },
            dismissButton = { TextButton(onClick = { viewModel.dismissWatchFolderDialog() }) { Text("Cancel") } }
        )
    }

    pendingDeleteFeed?.let { feed ->
        AlertDialog(
            onDismissRequest = { pendingDeleteFeed = null },
            title = { Text("Delete feed?") },
            text = { Text("Delete \"${feed.title}\" and its match history?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.deleteRssFeed(feed)
                        pendingDeleteFeed = null
                    }
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteFeed = null }) { Text("Cancel") } }
        )
    }

    pendingDeleteFolder?.let { folder ->
        AlertDialog(
            onDismissRequest = { pendingDeleteFolder = null },
            title = { Text("Remove watched folder?") },
            text = { Text("Stop watching \"${folder.label}\" for new .torrent files?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.deleteWatchedFolder(folder)
                        pendingDeleteFolder = null
                    }
                ) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteFolder = null }) { Text("Cancel") } }
        )
    }
}
