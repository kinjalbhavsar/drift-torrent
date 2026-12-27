package dev.drift.torrent.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.CreateTorrentResultUi
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.launch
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
    val scope = rememberCoroutineScope()

    var sourcePath by remember { mutableStateOf("") }
    var nameOverride by remember { mutableStateOf("") }
    var trackersText by remember { mutableStateOf("udp://tracker.opentrackr.org:1337/announce") }
    var comment by remember { mutableStateOf("") }
    var isPrivate by remember { mutableStateOf(false) }
    var pieceSize by remember { mutableLongStateOf(0L) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<CreateTorrentResultUi?>(null) }

    val pickSourceFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val cacheDir = File(context.cacheDir, "create_src").apply { mkdirs() }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "payload.bin" } ?: "payload.bin"
            val dst = File(cacheDir, name)
            context.contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { out -> input.copyTo(out) }
            }
            dst.absolutePath
        }.onSuccess {
            sourcePath = it
            errorText = null
        }.onFailure { errorText = it.message }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Create .torrent") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = sourcePath,
                onValueChange = { sourcePath = it },
                label = { Text("Source file or folder path") },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = { pickSourceFile.launch(arrayOf("*/*")) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.CreateNewFolder, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Pick file via system chooser")
            }
            OutlinedTextField(
                value = nameOverride,
                onValueChange = { nameOverride = it },
                label = { Text("Display name (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text("Piece size", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PIECE_SIZE_OPTIONS.forEach { (bytes, label) ->
                    FilterChip(
                        selected = pieceSize == bytes,
                        onClick = { pieceSize = bytes },
                        label = { Text(label) }
                    )
                }
            }
            OutlinedTextField(
                value = trackersText,
                onValueChange = { trackersText = it },
                label = { Text("Tracker URLs (one per line)") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = comment,
                onValueChange = { comment = it },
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
                Switch(checked = isPrivate, onCheckedChange = { isPrivate = it })
            }

            if (errorText != null) {
                Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(
                enabled = !busy && sourcePath.isNotBlank(),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        val outDir = StorageHelper.defaultDownloadDir(context)
                        val baseName = nameOverride.ifBlank { File(sourcePath).name.ifBlank { "drift" } }
                        val outFile = File(outDir, "$baseName.torrent")
                        val trackers = trackersText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        viewModel.createTorrent(
                            sourcePath = sourcePath.trim(),
                            outputPath = outFile.absolutePath,
                            pieceLength = pieceSize,
                            trackers = trackers,
                            comment = comment.ifBlank { null },
                            isPrivate = isPrivate,
                            nameOverride = nameOverride.ifBlank { null }
                        ).onSuccess {
                            result = it
                            StorageHelper.exportToPublicDownloads(context, outFile)
                            viewModel.notifyMessage("Created ${outFile.name}")
                        }.onFailure {
                            errorText = it.message ?: "Failed to create torrent"
                        }
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.height(18.dp).width(18.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (busy) "Hashing pieces…" else "Create .torrent")
            }

            result?.let { res ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Torrent Created", style = MaterialTheme.typography.titleMedium)
                        Text("Hash: ${res.infoHash}", style = MaterialTheme.typography.bodySmall)
                        Text("Size: ${StorageHelper.formatBytes(res.totalBytes)} (${res.pieceCount} pieces)", style = MaterialTheme.typography.bodySmall)
                        Text("Saved: ${res.outputPath}", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("magnet", res.magnetUri))
                            viewModel.notifyMessage("Magnet link copied")
                        }) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Copy Magnet URI")
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
