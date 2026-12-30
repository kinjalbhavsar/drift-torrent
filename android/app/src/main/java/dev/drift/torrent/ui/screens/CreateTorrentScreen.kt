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
    val tempCacheRoot = tempCacheRootPath?.let { File(it) }
    var nameOverride by remember { mutableStateOf("") }
    var trackersText by remember { mutableStateOf("udp://tracker.opentrackr.org:1337/announce") }
    var comment by remember { mutableStateOf("") }
    var isPrivate by remember { mutableStateOf(false) }
    var startSeeding by remember { mutableStateOf(false) }
    var version by remember { mutableStateOf(TorrentVersionModel.HYBRID) }
    var createdVersion by remember { mutableStateOf<TorrentVersionModel?>(null) }
    var pieceSize by remember { mutableLongStateOf(0L) }
    var busy by remember { mutableStateOf(false) }
    var hashingInFlight by remember { mutableStateOf(false) }
    var disposedDuringHash by remember { mutableStateOf(false) }
    var busyStatus by remember { mutableStateOf("Hashing pieces…") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<CreateTorrentResultUi?>(null) }

    fun sanitizeSafSegment(raw: String, fallback: String): String {
        val cleaned = raw
            .replace(Regex("""[/\\:*?"<>|\u0000-\u001F]"""), "_")
            .replace("..", "_")
            .trim { it == '.' || it.isWhitespace() }
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned
    }

    fun allocateUniqueFile(parent: File, requestedName: String, cacheRoot: File): File {
        val dot = requestedName.lastIndexOf('.')
        val stem = if (dot > 0) requestedName.substring(0, dot) else requestedName
        val ext = if (dot > 0) requestedName.substring(dot) else ""
        var candidate = File(parent, requestedName)
        var suffix = 1
        while (true) {
            if (!StorageHelper.isWithinDir(cacheRoot, candidate)) {
                error("Unsafe destination path outside staging directory")
            }
            if (!candidate.exists() && candidate.createNewFile()) {
                return candidate
            }
            if (suffix > 999) error("Too many filename collisions for '$requestedName'")
            candidate = File(parent, "$stem ($suffix)$ext")
            suffix++
        }
    }

    fun allocateUniqueDir(parent: File, requestedName: String, cacheRoot: File): File {
        var candidate = File(parent, requestedName)
        var suffix = 1
        while (true) {
            if (!StorageHelper.isWithinDir(cacheRoot, candidate)) {
                error("Unsafe destination directory outside staging directory")
            }
            if (!candidate.exists() && candidate.mkdirs()) {
                return candidate
            }
            if (suffix > 999) error("Too many folder collisions for '$requestedName'")
            candidate = File(parent, "$requestedName ($suffix)")
            suffix++
        }
    }

    fun copyStreamCheckingSpace(input: java.io.InputStream, dst: File, cacheRoot: File) {
        if (!StorageHelper.isWithinDir(cacheRoot, dst)) {
            error("Unsafe destination path outside staging directory")
        }
        dst.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            var bytesSinceCheck = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                bytesSinceCheck += n
                if (bytesSinceCheck >= 1024L * 1024L) {
                    val free = StorageHelper.availableBytes(cacheRoot.absolutePath)
                    if (free in 0L until (16L * 1024L * 1024L)) {
                        error("Not enough free space to stage source files")
                    }
                    bytesSinceCheck = 0L
                }
                out.write(buf, 0, n)
            }
        }
    }

    DisposableEffect(Unit) {
        val cacheTarget = File(context.cacheDir, "create_src")
        onDispose {
            val changingConfig = (context as? android.app.Activity)?.isChangingConfigurations == true
            val isLocked = (context.applicationContext as? dev.drift.torrent.DriftApplication)?.isLockedNow() == true
            // Preserve staged source while rotating, temporarily locked, or actively hashing.
            if (!changingConfig && !isLocked && !hashingInFlight) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching { cacheTarget.deleteRecursively() }
                }
                viewModel.createTempCacheRootPath.value = null
            } else if (hashingInFlight && !changingConfig && !isLocked) {
                disposedDuringHash = true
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
        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.clearRelockSuppression()
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            busyStatus = "Copying source file…"
            val cacheDir = File(context.cacheDir, "create_src")
            var succeeded = false
            try {
                val res = withContext(Dispatchers.IO) {
                    cacheDir.deleteRecursively()
                    cacheDir.mkdirs()
                    val rawName = StorageHelper.queryDisplayName(context, uri)
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                        ?: "payload.bin"
                    val safeName = sanitizeSafSegment(rawName, "payload.bin")
                    val free = StorageHelper.availableBytes(cacheDir.absolutePath)
                    if (free in 0L until (16L * 1024L * 1024L)) {
                        error("Not enough free space to stage source file")
                    }
                    val dst = allocateUniqueFile(cacheDir, safeName, cacheDir)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        copyStreamCheckingSpace(input, dst, cacheDir)
                    } ?: error("Cannot read selected file")
                    Triple(cacheDir, dst.absolutePath, rawName)
                }
                viewModel.createTempCacheRootPath.value = res.first.absolutePath
                viewModel.createSourcePath.value = res.second
                viewModel.createSourceLabel.value = res.third
                errorText = null
                succeeded = true
            } catch (t: Throwable) {
                errorText = t.message
                if (t is kotlinx.coroutines.CancellationException) throw t
            } finally {
                if (!succeeded) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching { cacheDir.deleteRecursively() }
                    }
                }
                busy = false
            }
        }
    }

    val pickSourceFolder = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        (context.applicationContext as? dev.drift.torrent.DriftApplication)?.clearRelockSuppression()
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            busyStatus = "Copying folder contents…"
            val cacheRoot = File(context.cacheDir, "create_src")
            var succeeded = false
            try {
                val res = withContext(Dispatchers.IO) {
                    val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: error("Cannot open folder")
                    cacheRoot.deleteRecursively()
                    cacheRoot.mkdirs()
                    val rawFolder = rootDoc.name ?: "folder"
                    val folderName = sanitizeSafSegment(rawFolder, "folder")
                    val targetDir = allocateUniqueDir(cacheRoot, folderName, cacheRoot)
                    fun copyDoc(doc: DocumentFile, dstDir: File) {
                        doc.listFiles().forEach { child ->
                            val rawChild = child.name ?: error("Folder contains an unnamed unreadable entry")
                            val nm = sanitizeSafSegment(rawChild, "item")
                            if (child.isDirectory) {
                                val childDst = allocateUniqueDir(dstDir, nm, cacheRoot)
                                copyDoc(child, childDst)
                            } else if (child.isFile) {
                                val uniqueDst = allocateUniqueFile(dstDir, nm, cacheRoot)
                                val input = context.contentResolver.openInputStream(child.uri)
                                    ?: error("Cannot read '$rawChild' in selected folder")
                                input.use { copyStreamCheckingSpace(it, uniqueDst, cacheRoot) }
                            }
                        }
                    }
                    copyDoc(rootDoc, targetDir)
                    Triple(cacheRoot, targetDir.absolutePath, rawFolder)
                }
                viewModel.createTempCacheRootPath.value = res.first.absolutePath
                viewModel.createSourcePath.value = res.second
                viewModel.createSourceLabel.value = "Folder: ${res.third}"
                errorText = null
                succeeded = true
            } catch (t: Throwable) {
                errorText = t.message
                if (t is kotlinx.coroutines.CancellationException) throw t
            } finally {
                if (!succeeded) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching { cacheRoot.deleteRecursively() }
                    }
                }
                busy = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Create .torrent") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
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
                        viewModel.createSourcePath.value = it
                        viewModel.createSourceLabel.value = ""
                        viewModel.createTempCacheRootPath.value = null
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
                onValueChange = { nameOverride = it },
                label = { Text("Display name (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text("Torrent format (BEP 52)", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TorrentVersionModel.entries.forEach { v ->
                    FilterChip(
                        selected = version == v,
                        onClick = { version = v },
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Start seeding after creation", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = startSeeding, onCheckedChange = { startSeeding = it })
            }

            if (errorText != null) {
                Text(errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(
                enabled = !busy && sourcePath.isNotBlank(),
                onClick = {
                    val srcTrimmed = sourcePath.trim()
                    if (StorageHelper.isInternalAppPrivatePath(context, srcTrimmed, allowCreateStaging = true)) {
                        errorText = "Cannot create a torrent from internal app-private files"
                        return@Button
                    }
                    busy = true
                    hashingInFlight = true
                    disposedDuringHash = false
                    busyStatus = "Hashing pieces…"
                    errorText = null
                    val selectedVersion = version
                    val activeCacheRoot = tempCacheRoot
                    scope.launch {
                        try {
                            val outDir = StorageHelper.defaultDownloadDir(context)
                            val srcFile = File(srcTrimmed)
                            val rawBase = nameOverride.ifBlank { srcFile.name.ifBlank { "torrent" } }
                            val baseName = sanitizeSafSegment(rawBase, "torrent")
                            val effectiveNameOverride = if (nameOverride.isNotBlank()) baseName else null
                            var outFile = File(outDir, "$baseName.torrent")
                            var suffix = 1
                            while (outFile.exists() && suffix <= 999) {
                                outFile = File(outDir, "$baseName ($suffix).torrent")
                                suffix++
                            }
                            if (!StorageHelper.isWithinDir(outDir, outFile)) {
                                errorText = "Invalid torrent name"
                                return@launch
                            }
                            val trackers = trackersText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            viewModel.createTorrent(
                                sourcePath = srcFile.absolutePath,
                                outputPath = outFile.absolutePath,
                                pieceLength = pieceSize,
                                trackers = trackers,
                                comment = comment.ifBlank { null },
                                isPrivate = isPrivate,
                                nameOverride = effectiveNameOverride,
                                version = selectedVersion
                            ).onSuccess { res ->
                                result = res
                                createdVersion = selectedVersion
                                val postResult = runCatching {
                                    withContext(Dispatchers.IO) {
                                        StorageHelper.exportToPublicDownloads(context, outFile)
                                        if (startSeeding) {
                                            val torrentBytes = outFile.readBytes()
                                            val expectedName = effectiveNameOverride ?: srcFile.name
                                            val saveRoot = if (activeCacheRoot != null || expectedName != srcFile.name) {
                                                val dst = File(outDir, expectedName)
                                                if (!StorageHelper.isWithinDir(outDir, dst)) {
                                                    error("Unsafe destination path for seeding")
                                                }
                                                if (dst.exists()) {
                                                    error("Destination '${dst.name}' already exists; refusing to overwrite")
                                                }
                                                val free = StorageHelper.availableBytes(outDir.absolutePath)
                                                if (free in 0L until (res.totalBytes + 16L * 1024L * 1024L)) {
                                                    error("Not enough free space to copy source for seeding")
                                                }
                                                if (srcFile.isDirectory) {
                                                    if (!srcFile.copyRecursively(dst, overwrite = false)) {
                                                        error("Failed to copy directory contents for seeding")
                                                    }
                                                } else {
                                                    srcFile.copyTo(dst, overwrite = false)
                                                }
                                                outDir.absolutePath
                                            } else {
                                                srcFile.parentFile?.absolutePath ?: outDir.absolutePath
                                            }
                                            viewModel.addTorrentBytes(
                                                bytes = torrentBytes,
                                                saveDir = saveRoot,
                                                priorities = null,
                                                sequential = false,
                                                startNow = true,
                                                recheckAfterAdd = true
                                            )
                                        }
                                        activeCacheRoot?.deleteRecursively()
                                    }
                                }
                                if (postResult.isSuccess) {
                                    viewModel.createTempCacheRootPath.value = null
                                    viewModel.notifyMessage("Created ${outFile.name}")
                                } else {
                                    errorText = "Created .torrent, but post-processing failed: ${postResult.exceptionOrNull()?.message}"
                                }
                            }.onFailure {
                                errorText = it.message ?: "Failed to create torrent"
                            }
                        } finally {
                            hashingInFlight = false
                            if (disposedDuringHash && activeCacheRoot != null) {
                                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                    runCatching { activeCacheRoot.deleteRecursively() }
                                }
                                viewModel.createTempCacheRootPath.value = null
                            }
                            busy = false
                        }
                    }
                },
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
