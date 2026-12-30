package dev.drift.torrent.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.R
import dev.drift.torrent.engine.CreateTorrentResultUi
import dev.drift.torrent.engine.TorrentVersionModel
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val PIECE_SIZE_OPTIONS = listOf(
    0L to "Auto",
    65_536L to "64 KB",
    262_144L to "256 KB",
    1_048_576L to "1 MB",
    4_194_304L to "4 MB"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateTorrentScreen(
    viewModel: DriftViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val noPickerMsg = stringResource(R.string.no_file_picker_available)
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    val sourcePath by viewModel.createSourcePath.collectAsStateWithLifecycle()
    val sourceLabel by viewModel.createSourceLabel.collectAsStateWithLifecycle()
    val tempCacheRootPath by viewModel.createTempCacheRootPath.collectAsStateWithLifecycle()
    val draft by viewModel.createTorrentDraft.collectAsStateWithLifecycle()
    val nameOverride = draft.nameOverride
    val trackersText = draft.trackersText
    val comment = draft.comment
    val isPrivate = draft.isPrivate
    val startSeeding = draft.startSeeding
    val version = draft.version
    val createdVersion = draft.createdVersion
    val pieceSize = draft.pieceSize
    val busy = draft.busy
    val busyStatus = draft.busyStatus
    val errorText = draft.errorText
    val result = draft.result

    DisposableEffect(Unit) {
        onDispose {
            val changingConfig = (context as? android.app.Activity)?.isChangingConfigurations == true
            val isLocked = (context.applicationContext as? dev.drift.torrent.DriftApplication)?.isLockedNow() == true
            // Preserve staged source while rotating, temporarily locked, or actively hashing.
            if (!changingConfig && !isLocked) {
                viewModel.clearCreateStagingIfMatches(viewModel.createTempCacheRootPath.value)
            }
        }
    }

    LaunchedEffect(result) {
        if (result != null) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    val pickSourceFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.dispatchPickerAction(
            context,
            dev.drift.torrent.ui.viewmodel.PendingPickerAction.CreateSourceFile(uri)
        )
    }

    val pickSourceFolder = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        viewModel.dispatchPickerAction(
            context,
            dev.drift.torrent.ui.viewmodel.PendingPickerAction.CreateSourceFolder(treeUri)
        )
    }

    androidx.activity.compose.BackHandler {
        viewModel.cancelCreateStagingAndReset()
        onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Create .torrent") },
                navigationIcon = {
                    IconButton(onClick = {
                        viewModel.cancelCreateStagingAndReset()
                        onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .imePadding()
                .padding(horizontal = 20.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (sourceLabel.isNotBlank()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = sourceLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }
            OutlinedTextField(
                value = sourcePath,
                onValueChange = {
                    if (dev.drift.torrent.BuildConfig.IS_FOSS) {
                        viewModel.onFossManualCreatePathChanged(it)
                    }
                },
                readOnly = !dev.drift.torrent.BuildConfig.IS_FOSS,
                label = {
                    Text(
                        if (dev.drift.torrent.BuildConfig.IS_FOSS) "Source file or folder path"
                        else "Selected source (use Pick File or Pick Folder below)"
                    )
                },
                modifier = Modifier.fillMaxWidth()
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.suppressRelockForExternalPicker()
                        runCatching {
                            pickSourceFile.launch(arrayOf("*/*"))
                        }.onFailure {
                            (context.applicationContext as? dev.drift.torrent.DriftApplication)?.clearRelockSuppression()
                            viewModel.notifyMessage(noPickerMsg)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.FileOpen, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Pick File")
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.suppressRelockForExternalPicker()
                        runCatching {
                            pickSourceFolder.launch(null)
                        }.onFailure {
                            (context.applicationContext as? dev.drift.torrent.DriftApplication)?.clearRelockSuppression()
                            viewModel.notifyMessage(noPickerMsg)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.CreateNewFolder, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Pick Folder")
                }
            }
            OutlinedTextField(
                value = nameOverride,
                onValueChange = { v -> viewModel.updateCreateTorrentDraft { it.copy(nameOverride = v) } },
                label = { Text("Display name (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text("Torrent format (BEP 52)", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TorrentVersionModel.entries.forEach { v ->
                    FilterChip(
                        selected = version == v,
                        onClick = { viewModel.updateCreateTorrentDraft { it.copy(version = v) } },
                        label = { Text(v.label) }
                    )
                }
            }
            Text("Piece size", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PIECE_SIZE_OPTIONS.forEach { (bytes, label) ->
                    FilterChip(
                        selected = pieceSize == bytes,
                        onClick = { viewModel.updateCreateTorrentDraft { it.copy(pieceSize = bytes) } },
                        label = { Text(label) }
                    )
                }
            }
            OutlinedTextField(
                value = trackersText,
                onValueChange = { v -> viewModel.updateCreateTorrentDraft { it.copy(trackersText = v) } },
                label = { Text("Tracker URLs (one per line)") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = comment,
                onValueChange = { v -> viewModel.updateCreateTorrentDraft { it.copy(comment = v) } },
                label = { Text("Comment (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Private torrent (BEP 27)", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Disables DHT, PEX, and LSD for this swarm",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = isPrivate, onCheckedChange = { v -> viewModel.updateCreateTorrentDraft { it.copy(isPrivate = v) } })
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Start seeding after creation", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = startSeeding, onCheckedChange = { v -> viewModel.updateCreateTorrentDraft { it.copy(startSeeding = v) } })
            }

            if (errorText != null) {
                Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(
                enabled = !busy && sourcePath.isNotBlank(),
                onClick = { viewModel.runCreateTorrent(context) },
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (busy) busyStatus else "Create .torrent")
            }

            result?.let { res ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Torrent Created (${(createdVersion ?: version).label})", style = MaterialTheme.typography.titleMedium)
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Hash: ${res.infoHash}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                Text("Size: ${StorageHelper.formatBytes(res.totalBytes)} (${res.pieceCount} pieces)", style = MaterialTheme.typography.bodySmall)
                                Text("Saved: ${res.outputPath}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    StorageHelper.copySensitiveToClipboard(context, "magnet", res.magnetUri)
                                    viewModel.notifyMessage("Magnet link copied")
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Copy Magnet")
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            val uri = withContext(Dispatchers.IO) {
                                                val shareDir = StorageHelper.shareCacheDir(context)
                                                // Clean stale shared .torrent files before staging the new one.
                                                shareDir.listFiles()?.forEach { old ->
                                                    if (old.isFile) runCatching { old.delete() }
                                                }
                                                val src = File(res.outputPath)
                                                val shareFile = File(shareDir, src.name)
                                                if (src.absolutePath != shareFile.absolutePath) {
                                                    src.copyTo(shareFile, overwrite = true)
                                                }
                                                FileProvider.getUriForFile(
                                                    context,
                                                    "${context.packageName}.fileprovider",
                                                    shareFile
                                                )
                                            }
                                            val send = Intent(Intent.ACTION_SEND).apply {
                                                type = "application/x-bittorrent"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(send, "Share .torrent"))
                                        }.onFailure {
                                            viewModel.notifyMessage(it.message ?: "Unable to share .torrent")
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Share .torrent")
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
