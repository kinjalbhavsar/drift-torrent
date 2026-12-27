package dev.drift.torrent.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.FilePriorityModel
import dev.drift.torrent.engine.InspectedTorrentUi
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.FolderTreeFilePicker
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddTorrentSheet(
    viewModel: DriftViewModel,
    initialMagnet: String? = null,
    initialTorrentBytes: ByteArray? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var magnetInput by remember { mutableStateOf(initialMagnet.orEmpty()) }
    var torrentBytes by remember { mutableStateOf(initialTorrentBytes) }
    var inspected by remember { mutableStateOf<InspectedTorrentUi?>(null) }
    var priorities by remember { mutableStateOf<List<FilePriorityModel>>(emptyList()) }
    var sequential by remember { mutableStateOf(false) }
    var startImmediately by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(initialMagnet, initialTorrentBytes) {
        if (initialTorrentBytes != null) {
            viewModel.inspectTorrentBytes(initialTorrentBytes)
                .onSuccess {
                    inspected = it
                    priorities = List(it.files.size) { FilePriorityModel.NORMAL }
                    errorText = null
                }
                .onFailure { errorText = it.message }
        } else if (!initialMagnet.isNullOrBlank()) {
            viewModel.inspectMagnet(initialMagnet)
                .onSuccess {
                    inspected = it
                    errorText = null
                }
                .onFailure { errorText = it.message }
        }
    }

    val openTorrentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Unable to read selected file")
        }.onSuccess { bytes ->
            torrentBytes = bytes
            scope.launch {
                viewModel.inspectTorrentBytes(bytes)
                    .onSuccess {
                        inspected = it
                        priorities = List(it.files.size) { FilePriorityModel.NORMAL }
                        errorText = null
                    }
                    .onFailure { errorText = it.message }
            }
        }.onFailure { errorText = it.message }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Text("Add Torrent", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(12.dp))

            if (torrentBytes == null) {
                OutlinedTextField(
                    value = magnetInput,
                    onValueChange = {
                        magnetInput = it
                        errorText = null
                    },
                    label = { Text("Magnet link (magnet:?xt=urn:btih:...)") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (text.startsWith("magnet:")) {
                                magnetInput = text
                                scope.launch {
                                    viewModel.inspectMagnet(text)
                                        .onSuccess { inspected = it; errorText = null }
                                        .onFailure { errorText = it.message }
                                }
                            } else {
                                errorText = "Clipboard does not contain a magnet link"
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Paste")
                    }
                    OutlinedButton(
                        onClick = { openTorrentLauncher.launch(arrayOf("application/x-bittorrent", "*/*")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.FileOpen, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Open .torrent")
                    }
                }
            }

            if (errorText != null) {
                Spacer(Modifier.height(8.dp))
                Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            val meta = inspected
            if (meta != null) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(meta.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (meta.isPrivate) {
                        Icon(Icons.Rounded.Lock, contentDescription = "Private torrent", tint = MaterialTheme.colorScheme.tertiary)
                        Spacer(Modifier.width(4.dp))
                        Text("Private (BEP 27)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                }
                Text(
                    "${StorageHelper.formatBytes(meta.totalBytes)} · ${meta.trackers.size} trackers · ${meta.infoHash.take(12)}…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (meta.files.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    FolderTreeFilePicker(
                        files = meta.files,
                        priorities = priorities,
                        onPrioritiesChanged = { priorities = it },
                        modifier = Modifier.heightIn(max = 260.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Sequential download (streaming ready)", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = sequential, onCheckedChange = { sequential = it })
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Start immediately", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = startImmediately, onCheckedChange = { startImmediately = it })
            }

            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val b = torrentBytes
                        if (b != null) {
                            viewModel.addTorrentBytes(b, null, priorities.ifEmpty { null }, sequential, startImmediately)
                            onDismiss()
                        } else if (magnetInput.trim().startsWith("magnet:")) {
                            viewModel.addMagnet(magnetInput.trim(), null, sequential, startImmediately)
                            onDismiss()
                        } else {
                            errorText = "Enter a valid magnet link or pick a .torrent file"
                        }
                    }
                ) {
                    Text("Add")
                }
            }
        }
    }
}
