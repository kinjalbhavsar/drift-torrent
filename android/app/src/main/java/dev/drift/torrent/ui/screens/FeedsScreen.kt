package dev.drift.torrent.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RssFeed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.documentfile.provider.DocumentFile
import dev.drift.torrent.data.db.RssFeedEntity
import dev.drift.torrent.data.db.WatchedFolderEntity
import dev.drift.torrent.platform.RssSyncWorker
import dev.drift.torrent.platform.WatchFolderWorker
import dev.drift.torrent.ui.viewmodel.DriftViewModel

@Composable
fun FeedsScreen(viewModel: DriftViewModel) {
    val context = LocalContext.current
    val feeds by viewModel.rssFeeds.collectAsState()
    val items by viewModel.rssItems.collectAsState()
    val folders by viewModel.watchedFolders.collectAsState()
    var showAddFeed by remember { mutableStateOf(false) }

    val watchFolderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val label = DocumentFile.fromTreeUri(context, uri)?.name ?: "Watched Folder"
        viewModel.addWatchedFolder(
            WatchedFolderEntity(label = label, uriOrPath = uri.toString(), isSafUri = true)
        )
        WatchFolderWorker.runNow(context)
        viewModel.notifyMessage("Watching $label")
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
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
                Text("Feeds & Watch", style = MaterialTheme.typography.headlineMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalIconButton(onClick = {
                        RssSyncWorker.runNow(context)
                        WatchFolderWorker.runNow(context)
                        viewModel.notifyMessage("Refreshing feeds & watch folders…")
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh now")
                    }
                    FilledTonalIconButton(onClick = { showAddFeed = true }) {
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
                        Button(onClick = { showAddFeed = true }) {
                            Icon(Icons.Rounded.RssFeed, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Add Feed")
                        }
                    }
                }
            }
        } else {
            items(feeds, key = { "feed:${it.id}" }) { feed ->
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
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
                            if (feed.lastError != null) {
                                Text(feed.lastError, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        IconButton(onClick = { viewModel.deleteRssFeed(feed) }) {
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
                OutlinedButton(onClick = { watchFolderPicker.launch(null) }) {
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
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(folder.label, style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (folder.isSafUri) "SAF directory" else folder.uriOrPath,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { viewModel.deleteWatchedFolder(folder) }) {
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
                        if (item.link.startsWith("magnet:")) {
                            IconButton(onClick = { viewModel.addMagnet(item.link) }) {
                                Icon(Icons.Rounded.Download, contentDescription = "Download item")
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(80.dp)) }
    }

    if (showAddFeed) {
        var title by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("") }
        var includeRegex by remember { mutableStateOf("") }
        var excludeRegex by remember { mutableStateOf("") }
        var autoDl by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showAddFeed = false },
            title = { Text("Add RSS / Atom Feed") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Label") }, singleLine = true)
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("Feed URL (https://...)") }, singleLine = true)
                    OutlinedTextField(value = includeRegex, onValueChange = { includeRegex = it }, label = { Text("Include regex (optional)") }, singleLine = true)
                    OutlinedTextField(value = excludeRegex, onValueChange = { excludeRegex = it }, label = { Text("Exclude regex (optional)") }, singleLine = true)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-download matches")
                        Switch(checked = autoDl, onCheckedChange = { autoDl = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = url.startsWith("http"),
                    onClick = {
                        viewModel.addRssFeed(
                            RssFeedEntity(
                                title = title.ifBlank { url.substringAfter("://").substringBefore('/') },
                                url = url.trim(),
                                includeRegex = includeRegex.trim(),
                                excludeRegex = excludeRegex.trim(),
                                autoDownload = autoDl
                            )
                        )
                        RssSyncWorker.runNow(context)
                        showAddFeed = false
                    }
                ) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { showAddFeed = false }) { Text("Cancel") } }
        )
    }
}
