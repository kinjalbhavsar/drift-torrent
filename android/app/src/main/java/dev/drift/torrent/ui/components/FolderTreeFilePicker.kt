package dev.drift.torrent.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.FilePriorityModel
import dev.drift.torrent.engine.TorrentFileUi
import dev.drift.torrent.platform.StorageHelper

private enum class MediaFilter(val label: String, val exts: Set<String>) {
    ALL("All", emptySet()),
    VIDEO("Video", setOf("mp4", "mkv", "avi", "webm", "mov", "m4v")),
    AUDIO("Audio", setOf("mp3", "flac", "ogg", "wav", "m4a", "aac")),
    IMAGES("Images", setOf("jpg", "jpeg", "png", "webp", "gif")),
    DOCS("Docs", setOf("pdf", "epub", "txt", "md", "srt", "doc", "docx")),
    ARCHIVES("Archives", setOf("zip", "tar", "gz", "7z", "rar", "xz", "iso"))
}

private sealed interface TreeRow {
    val key: String
    val depth: Int

    data class FolderRow(
        override val key: String,
        override val depth: Int,
        val name: String,
        val fileIndices: List<Int>,
        val totalBytes: Long,
        val selectedCount: Int,
        val expanded: Boolean
    ) : TreeRow

    data class FileRow(
        override val key: String,
        override val depth: Int,
        val name: String,
        val file: TorrentFileUi
    ) : TreeRow
}

/**
 * Virtualized collapsible folder-tree file picker supporting search, media-type filters,
 * tri-state folder checkboxes, bulk selection, and optional stream/open callbacks.
 */
@Composable
fun FolderTreeFilePicker(
    files: List<TorrentFileUi>,
    priorities: List<FilePriorityModel>,
    onPrioritiesChanged: (List<FilePriorityModel>) -> Unit,
    modifier: Modifier = Modifier,
    showProgress: Boolean = false,
    onStreamFile: ((TorrentFileUi) -> Unit)? = null,
    onOpenFile: ((TorrentFileUi) -> Unit)? = null
) {
    var query by remember { mutableStateOf("") }
    var mediaFilter by remember { mutableStateOf(MediaFilter.ALL) }
    val expandedFolders = remember { mutableStateMapOf<String, Boolean>() }

    val filteredFiles = remember(files, query, mediaFilter) {
        val q = query.trim().lowercase()
        files.filter { f ->
            val matchText = q.isEmpty() || f.path.lowercase().contains(q)
            val ext = f.path.substringAfterLast('.', "").lowercase()
            val matchMedia = mediaFilter == MediaFilter.ALL || ext in mediaFilter.exts
            matchText && matchMedia
        }
    }

    val rows = remember(filteredFiles, priorities, expandedFolders.toMap()) {
        buildTreeRows(filteredFiles, priorities, expandedFolders)
    }

    val selectedCount = files.indices.count { priorities.getOrNull(it) != FilePriorityModel.SKIP }
    val selectedBytes = files.filterIndexed { i, _ ->
        priorities.getOrNull(i) != FilePriorityModel.SKIP
    }.sumOf { it.length }
    val totalBytes = files.sumOf { it.length }

    Column(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Filter files…") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(
                            androidx.compose.material.icons.Icons.Rounded.Close,
                            contentDescription = "Clear filter"
                        )
                    }
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MediaFilter.entries.forEach { mf ->
                FilterChip(
                    selected = mediaFilter == mf,
                    onClick = { mediaFilter = mf },
                    label = { Text(mf.label) }
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row {
                TextButton(onClick = {
                    val next = priorities.toMutableList()
                    filteredFiles.forEach { if (it.index in next.indices) next[it.index] = FilePriorityModel.NORMAL }
                    onPrioritiesChanged(next)
                }) { Text("All") }
                TextButton(onClick = {
                    val next = priorities.toMutableList()
                    filteredFiles.forEach { if (it.index in next.indices) next[it.index] = FilePriorityModel.SKIP }
                    onPrioritiesChanged(next)
                }) { Text("None") }
                TextButton(onClick = {
                    val next = priorities.toMutableList()
                    filteredFiles.forEach {
                        if (it.index in next.indices) {
                            next[it.index] = if (next[it.index] == FilePriorityModel.SKIP) FilePriorityModel.NORMAL else FilePriorityModel.SKIP
                        }
                    }
                    onPrioritiesChanged(next)
                }) { Text("Invert") }
            }
            Text(
                text = "$selectedCount/${files.size} · ${StorageHelper.formatBytes(selectedBytes)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
        ) {
            items(rows, key = { it.key }) { row ->
                val indentDp = (row.depth * 14).coerceAtMost(56).dp
                when (row) {
                    is TreeRow.FolderRow -> {
                        val state = when {
                            row.selectedCount == 0 -> ToggleableState.Off
                            row.selectedCount == row.fileIndices.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expandedFolders[row.key] = !row.expanded }
                                .padding(start = indentDp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TriStateCheckbox(
                                state = state,
                                onClick = {
                                    val target = if (state == ToggleableState.On) FilePriorityModel.SKIP else FilePriorityModel.NORMAL
                                    val next = priorities.toMutableList()
                                    row.fileIndices.forEach { idx ->
                                        if (idx in next.indices) next[idx] = target
                                    }
                                    onPrioritiesChanged(next)
                                }
                            )
                            Icon(
                                imageVector = if (row.expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${row.selectedCount}/${row.fileIndices.size} files · ${StorageHelper.formatBytes(row.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    is TreeRow.FileRow -> {
                        val prio = priorities.getOrNull(row.file.index) ?: FilePriorityModel.NORMAL
                        val checked = prio != FilePriorityModel.SKIP
                        val isMedia = row.name.substringAfterLast('.', "").lowercase() in MediaFilter.VIDEO.exts + MediaFilter.AUDIO.exts
                        var prioMenuOpen by remember(row.file.index) { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (onOpenFile != null && showProgress && row.file.progress >= 0.9999f) {
                                        onOpenFile(row.file)
                                    } else {
                                        val next = priorities.toMutableList()
                                        if (row.file.index in next.indices) {
                                            next[row.file.index] = if (checked) FilePriorityModel.SKIP else FilePriorityModel.NORMAL
                                            onPrioritiesChanged(next)
                                        }
                                    }
                                }
                                .padding(start = indentDp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { isChecked ->
                                    val next = priorities.toMutableList()
                                    if (row.file.index in next.indices) {
                                        next[row.file.index] = if (isChecked) FilePriorityModel.NORMAL else FilePriorityModel.SKIP
                                        onPrioritiesChanged(next)
                                    }
                                }
                            )
                            Icon(
                                imageVector = Icons.Rounded.InsertDriveFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                val detail = if (showProgress) {
                                    "${StorageHelper.formatBytes(row.file.length)} · ${(row.file.progress * 100).toInt()}% · ${prio.label}"
                                } else {
                                    StorageHelper.formatBytes(row.file.length)
                                }
                                Text(
                                    detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            androidx.compose.foundation.layout.Box {
                                Surface(
                                    onClick = { prioMenuOpen = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = when (prio) {
                                        FilePriorityModel.SKIP -> MaterialTheme.colorScheme.surfaceContainerHighest
                                        FilePriorityModel.LOW -> MaterialTheme.colorScheme.tertiaryContainer
                                        FilePriorityModel.NORMAL -> MaterialTheme.colorScheme.secondaryContainer
                                        FilePriorityModel.HIGH -> MaterialTheme.colorScheme.primaryContainer
                                    }
                                ) {
                                    Text(
                                        text = prio.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        color = when (prio) {
                                            FilePriorityModel.SKIP -> MaterialTheme.colorScheme.onSurfaceVariant
                                            FilePriorityModel.LOW -> MaterialTheme.colorScheme.onTertiaryContainer
                                            FilePriorityModel.NORMAL -> MaterialTheme.colorScheme.onSecondaryContainer
                                            FilePriorityModel.HIGH -> MaterialTheme.colorScheme.onPrimaryContainer
                                        }
                                    )
                                }
                                androidx.compose.material3.DropdownMenu(
                                    expanded = prioMenuOpen,
                                    onDismissRequest = { prioMenuOpen = false }
                                ) {
                                    FilePriorityModel.entries.forEach { option ->
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(option.label) },
                                            onClick = {
                                                prioMenuOpen = false
                                                val next = priorities.toMutableList()
                                                if (row.file.index in next.indices) {
                                                    next[row.file.index] = option
                                                    onPrioritiesChanged(next)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                            if (onStreamFile != null && isMedia && checked) {
                                IconButton(onClick = { onStreamFile(row.file) }) {
                                    Icon(
                                        Icons.Rounded.PlayCircleOutline,
                                        contentDescription = "Stream preview",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Selected ${StorageHelper.formatBytes(selectedBytes)} of ${StorageHelper.formatBytes(totalBytes)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

private fun buildTreeRows(
    files: List<TorrentFileUi>,
    priorities: List<FilePriorityModel>,
    expandedMap: Map<String, Boolean>
): List<TreeRow> {
    data class Node(
        val name: String,
        val fullPath: String,
        val folders: LinkedHashMap<String, Node> = linkedMapOf(),
        val files: MutableList<Pair<String, TorrentFileUi>> = mutableListOf()
    )

    val root = Node("", "")
    for (f in files) {
        val parts = f.path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) continue
        var cur = root
        for (i in 0 until parts.lastIndex) {
            val seg = parts[i]
            val nextPath = if (cur.fullPath.isEmpty()) seg else "${cur.fullPath}/$seg"
            cur = cur.folders.getOrPut(seg) { Node(seg, nextPath) }
        }
        cur.files.add(parts.last() to f)
    }

    fun collectIndices(n: Node): List<Int> {
        val out = mutableListOf<Int>()
        n.files.forEach { out.add(it.second.index) }
        n.folders.values.forEach { out.addAll(collectIndices(it)) }
        return out
    }

    fun collectBytes(n: Node): Long =
        n.files.sumOf { it.second.length } + n.folders.values.sumOf { collectBytes(it) }

    val rows = mutableListOf<TreeRow>()
    fun walk(n: Node, depth: Int) {
        n.folders.values.forEach { child ->
            val key = "dir:${child.fullPath}"
            // Auto-expand single top-level folder.
            val expanded = expandedMap[key] ?: (depth == 0 && root.folders.size == 1 && root.files.isEmpty())
            val indices = collectIndices(child)
            val sel = indices.count { priorities.getOrNull(it) != FilePriorityModel.SKIP }
            rows.add(
                TreeRow.FolderRow(
                    key = key,
                    depth = depth,
                    name = child.name,
                    fileIndices = indices,
                    totalBytes = collectBytes(child),
                    selectedCount = sel,
                    expanded = expanded
                )
            )
            if (expanded) walk(child, depth + 1)
        }
        n.files.forEach { (fname, file) ->
            rows.add(
                TreeRow.FileRow(
                    key = "file:${file.index}",
                    depth = depth,
                    name = fname,
                    file = file
                )
            )
        }
    }
    walk(root, 0)
    return rows
}
