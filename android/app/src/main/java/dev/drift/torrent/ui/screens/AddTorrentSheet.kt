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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.BuildConfig
import dev.drift.torrent.DriftApplication
import dev.drift.torrent.R
import dev.drift.torrent.engine.FilePriorityModel
import dev.drift.torrent.engine.InspectedTorrentUi
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.FolderTreeFilePicker
import dev.drift.torrent.ui.theme.LocalDriftSemanticColors
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddTorrentSheet(
    viewModel: DriftViewModel,
    initialMagnet: String? = null,
    initialTorrentBytes: ByteArray? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val noPickerMsg = stringResource(R.string.no_file_picker_available)
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    val defaultDir = state.settings.customSaveDir.ifBlank { viewModel.defaultSaveDir }
    var magnetOrUrlInput by remember { mutableStateOf(initialMagnet.orEmpty()) }
    var torrentBytes by remember { mutableStateOf(initialTorrentBytes) }
    var inspected by remember { mutableStateOf<InspectedTorrentUi?>(null) }
    var priorities by remember { mutableStateOf<List<FilePriorityModel>>(emptyList()) }
    var saveDir by remember(defaultDir) { mutableStateOf(defaultDir) }
    var tagInput by remember { mutableStateOf("") }
    var sequential by remember { mutableStateOf(false) }
    var directPlayRam by remember { mutableStateOf(false) }
    var startImmediately by remember { mutableStateOf(true) }
    var fetchingUrl by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val freeSpaceBytes by produceState(initialValue = -1L, key1 = saveDir) {
        value = if (saveDir.isNotBlank()) {
            withContext(Dispatchers.IO) { StorageHelper.availableBytes(saveDir) }
        } else {
            -1L
        }
    }

    LaunchedEffect(initialMagnet, initialTorrentBytes) {
        magnetOrUrlInput = initialMagnet.orEmpty()
        torrentBytes = initialTorrentBytes
        if (initialTorrentBytes != null) {
            directPlayRam = false
            viewModel.inspectTorrentBytesResult(initialTorrentBytes)
                .onSuccess {
                    inspected = it
                    priorities = List(it.files.size) { FilePriorityModel.NORMAL }
                    errorText = null
                }
                .onFailure { errorText = it.message }
        } else if (!initialMagnet.isNullOrBlank()) {
            priorities = emptyList()
            viewModel.parseMagnetResult(initialMagnet)
                .onSuccess {
                    inspected = it
                    errorText = null
                }
                .onFailure { errorText = it.message }
        } else {
            inspected = null
            priorities = emptyList()
            errorText = null
        }
    }

    // 250ms debounced magnet parsing while typing/editing manually.
    LaunchedEffect(magnetOrUrlInput, torrentBytes) {
        if (torrentBytes != null) return@LaunchedEffect
        val trimmed = magnetOrUrlInput.trim()
        if (!trimmed.startsWith("magnet:", ignoreCase = true)) {
            if (trimmed.isEmpty()) inspected = null
            return@LaunchedEffect
        }
        delay(250L)
        viewModel.parseMagnetResult(trimmed)
            .onSuccess {
                inspected = it
                errorText = null
            }
            .onFailure { errorText = it.message }
    }

    val openTorrentLauncher = rememberLauncherForActivityResult(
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
                torrentBytes = bytes
                directPlayRam = false
                viewModel.inspectTorrentBytesResult(bytes)
                    .onSuccess {
                        inspected = it
                        priorities = List(it.files.size) { FilePriorityModel.NORMAL }
                        errorText = null
                    }
                    .onFailure { errorText = it.message }
            }.onFailure { errorText = it.message }
        }
    }

    val selectedBytes = remember(inspected, priorities) {
        val meta = inspected ?: return@remember 0L
        if (meta.files.isEmpty()) meta.totalBytes
        else meta.files.filterIndexed { i, _ ->
            priorities.getOrNull(i) != FilePriorityModel.SKIP
        }.sumOf { it.length }
    }
    val lowDiskSpace = !directPlayRam && freeSpaceBytes >= 0L && selectedBytes > freeSpaceBytes
    val canAdd = !fetchingUrl && (torrentBytes != null || magnetOrUrlInput.trim().isNotEmpty())

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
            ) {
                Text("Add Torrent", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(12.dp))

                if (torrentBytes == null) {
                    OutlinedTextField(
                        value = magnetOrUrlInput,
                        onValueChange = {
                            magnetOrUrlInput = it
                            errorText = null
                        },
                        label = { Text("Magnet link or .torrent URL") },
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
                                val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val text = clip?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                    ?.trim()
                                    .orEmpty()
                                if (text.startsWith("magnet:", ignoreCase = true) ||
                                    text.startsWith("http://", ignoreCase = true) ||
                                    text.startsWith("https://", ignoreCase = true)
                                ) {
                                    magnetOrUrlInput = text
                                    errorText = null
                                } else {
                                    val magnetMatch = Regex("""magnet:\?[^\s]+""", RegexOption.IGNORE_CASE).find(text)?.value
                                    if (magnetMatch != null) {
                                        magnetOrUrlInput = magnetMatch
                                        errorText = null
                                    } else {
                                        errorText = "Clipboard does not contain a magnet or URL"
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Paste")
                        }
                        OutlinedButton(
                            onClick = {
                                (context.applicationContext as? DriftApplication)?.suppressRelockForExternalPicker()
                                runCatching {
                                    openTorrentLauncher.launch(arrayOf("application/x-bittorrent", "*/*"))
                                }.onFailure {
                                    (context.applicationContext as? DriftApplication)?.clearRelockSuppression()
                                    viewModel.notifyMessage(noPickerMsg)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.FileOpen, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("File")
                        }
                    }
                    if (magnetOrUrlInput.trim().startsWith("http://", ignoreCase = true) ||
                        magnetOrUrlInput.trim().startsWith("https://", ignoreCase = true)
                    ) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedButton(
                            enabled = !fetchingUrl,
                            onClick = {
                                fetchingUrl = true
                                errorText = null
                                scope.launch {
                                    viewModel.fetchTorrentFromUrl(magnetOrUrlInput.trim())
                                        .onSuccess { bytes ->
                                            torrentBytes = bytes
                                            directPlayRam = false
                                            viewModel.inspectTorrentBytesResult(bytes)
                                                .onSuccess {
                                                    inspected = it
                                                    priorities = List(it.files.size) { FilePriorityModel.NORMAL }
                                                }
                                                .onFailure { errorText = it.message }
                                        }
                                        .onFailure { errorText = it.message ?: "Failed to fetch .torrent URL" }
                                    fetchingUrl = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (fetchingUrl) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                            } else {
                                Icon(Icons.Rounded.Link, contentDescription = null)
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(if (fetchingUrl) "Fetching .torrent…" else "Fetch .torrent URL")
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                (context.applicationContext as? DriftApplication)?.suppressRelockForExternalPicker()
                                runCatching {
                                    openTorrentLauncher.launch(arrayOf("application/x-bittorrent", "*/*"))
                                }.onFailure {
                                    (context.applicationContext as? DriftApplication)?.clearRelockSuppression()
                                    viewModel.notifyMessage(noPickerMsg)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.SwapHoriz, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Change .torrent")
                        }
                        TextButton(onClick = {
                            torrentBytes = null
                            inspected = null
                            priorities = emptyList()
                            errorText = null
                        }) {
                            Text("Use magnet")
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
                        "${meta.version.label} · ${StorageHelper.formatBytes(meta.totalBytes)} · ${meta.trackers.size} trackers · ${meta.infoHash.take(12)}…",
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
                val isMagnetInput = torrentBytes == null && magnetOrUrlInput.trim().startsWith("magnet:", ignoreCase = true)
                val effectiveDirectPlay = directPlayRam && isMagnetInput
                if (!effectiveDirectPlay) {
                    OutlinedTextField(
                        value = saveDir,
                        onValueChange = { if (BuildConfig.IS_FOSS) saveDir = it },
                        readOnly = !BuildConfig.IS_FOSS,
                        label = {
                            Text(if (BuildConfig.IS_FOSS) "Save directory" else "Save directory (App storage · use SAF export in Settings)")
                        },
                        supportingText = if (freeSpaceBytes >= 0) {
                            {
                                Text(
                                    text = if (lowDiskSpace) {
                                        "Low disk space: ${StorageHelper.formatBytes(freeSpaceBytes)} free, ${StorageHelper.formatBytes(selectedBytes)} selected"
                                    } else {
                                        "Free space: ${StorageHelper.formatBytes(freeSpaceBytes)}"
                                    },
                                    color = if (lowDiskSpace) LocalDriftSemanticColors.current.warning else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                }
                OutlinedTextField(
                    value = tagInput,
                    onValueChange = { tagInput = it },
                    label = { Text("Tag / category (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Sequential download (streaming ready)", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = sequential || effectiveDirectPlay, onCheckedChange = { sequential = it }, enabled = !effectiveDirectPlay)
                }
                if (isMagnetInput) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Direct Play in RAM (${state.settings.directPlayRamMb} MB)", style = MaterialTheme.typography.bodyMedium)
                            Text("Stream magnet payload without writing to disk", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = directPlayRam, onCheckedChange = { directPlayRam = it })
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Start immediately", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = startImmediately || effectiveDirectPlay, onCheckedChange = { startImmediately = it }, enabled = !effectiveDirectPlay)
                }
                Spacer(Modifier.height(12.dp))
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                Spacer(Modifier.width(8.dp))
                Button(
                    enabled = canAdd,
                    onClick = {
                        val b = torrentBytes
                        val trimmed = magnetOrUrlInput.trim()
                        if (b != null) {
                            viewModel.addTorrentBytes(
                                bytes = b,
                                saveDir = saveDir.ifBlank { null },
                                priorities = priorities.ifEmpty { null },
                                sequential = sequential,
                                startNow = startImmediately,
                                tag = tagInput
                            )
                            onDismiss()
                        } else if (trimmed.startsWith("magnet:", ignoreCase = true)) {
                            viewModel.addMagnet(
                                uri = trimmed,
                                saveDir = saveDir.ifBlank { null },
                                sequential = sequential || directPlayRam,
                                startNow = startImmediately || directPlayRam,
                                tag = tagInput,
                                directPlayRam = directPlayRam
                            )
                            onDismiss()
                        } else if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                            fetchingUrl = true
                            scope.launch {
                                viewModel.fetchTorrentFromUrl(trimmed)
                                    .onSuccess { fetched ->
                                        viewModel.addTorrentBytes(
                                            bytes = fetched,
                                            saveDir = saveDir.ifBlank { null },
                                            priorities = null,
                                            sequential = sequential,
                                            startNow = startImmediately,
                                            tag = tagInput
                                        )
                                        onDismiss()
                                    }
                                    .onFailure { errorText = it.message ?: "Failed to fetch .torrent URL" }
                                fetchingUrl = false
                            }
                        } else {
                            errorText = "Enter a valid magnet link, .torrent URL, or pick a file"
                        }
                    }
                ) {
                    Text(if (fetchingUrl) "Adding…" else "Add")
                }
            }
        }
    }
}
