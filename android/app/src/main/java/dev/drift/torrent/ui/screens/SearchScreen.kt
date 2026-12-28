package dev.drift.torrent.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.data.db.SearchIndexerEntity
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.theme.LocalDriftSemanticColors
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.launch

/**
 * Play-safe pluggable search UI for user-configured Torznab / Prowlarr / Jackett / OpenSearch
 * indexers. Contains zero hardcoded piracy sites.
 */
@Composable
fun SearchScreen(viewModel: DriftViewModel) {
    val indexers by viewModel.searchIndexers.collectAsStateWithLifecycle()
    val results by viewModel.searchResults.collectAsStateWithLifecycle()
    val isSearching by viewModel.isSearching.collectAsStateWithLifecycle()
    val query by viewModel.searchQueryInput.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var showAddIndexer by remember { mutableStateOf(false) }
    var indexersExpanded by rememberSaveable { mutableStateOf(false) }
    var pendingDeleteIndexer by remember { mutableStateOf<SearchIndexerEntity?>(null) }

    val triggerSearch = {
        if (!isSearching && query.isNotBlank() && indexers.isNotEmpty()) {
            viewModel.runSearch(query)
        }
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
                Text("Search", style = MaterialTheme.typography.headlineMedium)
                FilledTonalIconButton(onClick = { showAddIndexer = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = "Add indexer")
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { viewModel.setSearchQueryInput(it) },
                    placeholder = { Text("Search configured indexers…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { viewModel.setSearchQueryInput("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { triggerSearch() }),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = triggerSearch,
                    enabled = !isSearching && query.isNotBlank() && indexers.isNotEmpty()
                ) {
                    if (isSearching) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    } else {
                        Text("Go")
                    }
                }
            }
        }

        if (indexers.isEmpty()) {
            item {
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(modifier = Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No search indexers configured", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Add your own Prowlarr, Jackett, Torznab, or OpenSearch endpoint. Drift ships with zero built-in piracy sites.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = { showAddIndexer = true }) {
                            Icon(Icons.Rounded.Add, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Add Indexer")
                        }
                    }
                }
            }
        } else {
            item {
                val showList = indexersExpanded || results.isEmpty()
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { indexersExpanded = !showList }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Configured Indexers (${indexers.size})",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Icon(
                                if (showList) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = if (showList) "Collapse indexers" else "Expand indexers"
                            )
                        }
                        AnimatedVisibility(
                            visible = showList,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Column(
                                modifier = Modifier.padding(start = 12.dp, end = 8.dp, bottom = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                indexers.forEach { idx ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(idx.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "${idx.kind} · ${idx.baseUrl}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(onClick = { pendingDeleteIndexer = idx }) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove indexer")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (results.isNotEmpty()) {
            item {
                Text("Results (${results.size})", style = MaterialTheme.typography.titleMedium)
            }
            itemsIndexed(results, key = { idx, item -> "$idx|${item.link}|${item.title}" }) { _, item ->
                val semantic = LocalDriftSemanticColors.current
                val seederColor = when {
                    item.seeders >= 10 -> semantic.success
                    item.seeders >= 1 -> semantic.warning
                    else -> MaterialTheme.colorScheme.error
                }
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${item.indexerName} · ${StorageHelper.formatBytes(item.sizeBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    "S:${item.seeders}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = seederColor
                                )
                                Text(
                                    "L:${item.leechers}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(onClick = {
                            if (item.link.startsWith("magnet:", ignoreCase = true)) {
                                viewModel.addMagnet(item.link)
                            } else if (item.link.startsWith("http://", ignoreCase = true) ||
                                item.link.startsWith("https://", ignoreCase = true)
                            ) {
                                scope.launch {
                                    viewModel.fetchTorrentFromUrl(item.link, blockPrivateIps = !item.allowPrivateIps)
                                        .onSuccess { viewModel.inspectTorrentBytes(it) }
                                        .onFailure { viewModel.notifyMessage(it.message ?: "Failed to fetch .torrent") }
                                }
                            } else {
                                viewModel.notifyMessage("Unsupported result link")
                            }
                        }) {
                            Icon(Icons.Rounded.Download, contentDescription = "Add result")
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(80.dp)) }
    }

    if (showAddIndexer) {
        var name by remember { mutableStateOf("") }
        var baseUrl by remember { mutableStateOf("") }
        var kind by remember { mutableStateOf("TORZNAB") }
        var apiKey by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showAddIndexer = false },
            title = { Text("Add Search Indexer") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("TORZNAB", "OPENSEARCH").forEach { option ->
                            FilterChip(
                                selected = kind == option,
                                onClick = { kind = option },
                                label = { Text(option) }
                            )
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text(if (kind == "TORZNAB") "Torznab URL (e.g. http://nas:9696/1/api)" else "URL template ({searchTerms})") },
                        singleLine = true
                    )
                    if (baseUrl.trim().startsWith("http://", ignoreCase = true) &&
                        !dev.drift.torrent.platform.TorznabClient.isPrivateHostUrl(baseUrl)
                    ) {
                        Text(
                            "Warning: Public http:// transmits search queries and API keys in cleartext. Use https:// when possible.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (kind == "TORZNAB") {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("API Key (Keystore-encrypted)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && (baseUrl.trim().startsWith("http://", true) || baseUrl.trim().startsWith("https://", true)),
                    onClick = {
                        viewModel.addSearchIndexer(name, baseUrl.trim(), kind, apiKey)
                        showAddIndexer = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAddIndexer = false }) { Text("Cancel") } }
        )
    }

    pendingDeleteIndexer?.let { idx ->
        AlertDialog(
            onDismissRequest = { pendingDeleteIndexer = null },
            title = { Text("Remove indexer?") },
            text = { Text("Remove \"${idx.name}\" from configured search indexers?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.deleteSearchIndexer(idx)
                        pendingDeleteIndexer = null
                    }
                ) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteIndexer = null }) { Text("Cancel") } }
        )
    }
}
