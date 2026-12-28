package dev.drift.torrent.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.data.db.RemoteProfileEntity
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.components.QrCodeCanvas
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun WebUiScreen(viewModel: DriftViewModel) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val status = state.webUiStatus
    val settings = state.settings
    val remoteProfiles by viewModel.remoteProfiles.collectAsStateWithLifecycle()
    val remoteUi by viewModel.remoteUiState.collectAsStateWithLifecycle()
    val remoteTorrents = remoteUi.rows
    val activeRemoteId = remoteUi.profileId
    val isLoadingRemote = remoteUi.loading
    val activeRemoteProfile = remoteProfiles.find { it.id == activeRemoteId }

    var activeTab by rememberSaveable { mutableIntStateOf(0) }
    var portText by remember(settings.webUiPort) { mutableStateOf(settings.webUiPort.toString()) }
    var username by remember(settings.webUiUsername) { mutableStateOf(settings.webUiUsername) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var useTls by remember(settings.webUiUseTls) { mutableStateOf(settings.webUiUseTls) }
    var bindLanOnly by remember(settings.webUiBindLanOnly) { mutableStateOf(settings.webUiBindLanOnly) }
    var showAllInterfacesWarning by remember { mutableStateOf(false) }
    var ipRefreshKey by remember { mutableIntStateOf(0) }
    var showAddProfile by remember { mutableStateOf(false) }
    var pendingDeleteProfile by remember { mutableStateOf<RemoteProfileEntity?>(null) }
    var pendingDeleteRemoteHash by remember { mutableStateOf<Pair<RemoteProfileEntity, String>?>(null) }

    val lanIp by produceState(initialValue = "127.0.0.1", key1 = ipRefreshKey, key2 = state.networkState) {
        value = withContext(Dispatchers.IO) {
            DriftEngineRepository.localIpv4Address(context) ?: "127.0.0.1"
        }
    }
    val hasLanIp = lanIp != "127.0.0.1"
    val activeTls = if (status.running) status.useTls else useTls
    val scheme = if (activeTls) "https" else "http"
    val portNum = if (status.running) status.port else (portText.toIntOrNull() ?: 8080)
    val url = "$scheme://$lanIp:$portNum"
    val hasUnsavedChanges = (portText.toIntOrNull() ?: settings.webUiPort) != settings.webUiPort ||
        username.trim() != settings.webUiUsername ||
        password.isNotBlank() ||
        useTls != settings.webUiUseTls ||
        bindLanOnly != settings.webUiBindLanOnly

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Remote", style = MaterialTheme.typography.headlineMedium)
            if (activeTab == 0) {
                IconButton(onClick = { ipRefreshKey++ }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh LAN IP")
                }
            } else {
                Button(onClick = { showAddProfile = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Add Server")
                }
            }
        }

        PrimaryTabRow(selectedTabIndex = activeTab) {
            Tab(selected = activeTab == 0, onClick = { activeTab = 0 }, text = { Text("Local WebUI") })
            Tab(selected = activeTab == 1, onClick = { activeTab = 1 }, text = { Text("Remote Servers") })
        }

        if (activeTab == 0) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Spacer(Modifier.height(4.dp))

                Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (status.running) "Active on LAN (${scheme.uppercase()})" else "Disabled",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (status.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                if (status.running) url else "Off by default for security",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = status.running,
                            onCheckedChange = { enable ->
                                viewModel.configureWebUi(
                                    enabled = enable,
                                    port = portText.toIntOrNull() ?: 8080,
                                    username = username.trim().ifBlank { "admin" },
                                    rawPassword = if (enable) password.ifBlank { null } else null,
                                    useTls = useTls,
                                    bindLanOnly = bindLanOnly
                                )
                                if (enable && password.isNotBlank()) password = ""
                            }
                        )
                    }
                }

                if (status.running) {
                    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (!hasLanIp) {
                                Icon(Icons.Rounded.WifiOff, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                                Text(
                                    "No LAN Wi-Fi address detected. Connect to Wi-Fi and tap Refresh to show the QR code.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text("Scan from phone or laptop on the same Wi-Fi", style = MaterialTheme.typography.bodyMedium)
                                QrCodeCanvas(content = url, size = 190.dp)
                                SelectionContainer {
                                    Text(url, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            status.certFingerprint?.let { fp ->
                                SelectionContainer {
                                    Text(
                                        "TLS SHA-256: $fp",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            OutlinedButton(onClick = {
                                StorageHelper.copySensitiveToClipboard(context, "webui_url", url)
                                viewModel.notifyMessage("WebUI URL copied")
                            }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Copy URL")
                            }
                        }
                    }
                }

                Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(modifier = Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Security, Credentials & Port", style = MaterialTheme.typography.titleMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("HTTPS (self-signed TLS)", style = MaterialTheme.typography.bodyLarge)
                                Text("Encrypts credentials & cookies on LAN", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = useTls, onCheckedChange = { useTls = it })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Bind LAN interface only", style = MaterialTheme.typography.bodyLarge)
                                Text("Avoid exposing on cellular/public interfaces", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = bindLanOnly,
                                onCheckedChange = { checked ->
                                    if (!checked) {
                                        showAllInterfacesWarning = true
                                    } else {
                                        bindLanOnly = true
                                    }
                                }
                            )
                        }
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                            label = { Text("Port (e.g. 8080)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = { Text("Username") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text(if (settings.webUiPasswordHash.isBlank()) "Password (required)" else "New password (leave blank to keep)") },
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showPassword = !showPassword }) {
                                    Icon(
                                        if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = if (showPassword) "Hide password" else "Show password"
                                    )
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        AnimatedVisibility(visible = hasUnsavedChanges && status.running) {
                            Text(
                                "Unsaved changes — tap Apply & Restart WebUI to take effect.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        Button(
                            onClick = {
                                viewModel.configureWebUi(
                                    enabled = true,
                                    port = portText.toIntOrNull() ?: 8080,
                                    username = username.trim().ifBlank { "admin" },
                                    rawPassword = password.ifBlank { null },
                                    useTls = useTls,
                                    bindLanOnly = bindLanOnly
                                )
                                password = ""
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (status.running) "Apply & Restart WebUI" else "Save & Start WebUI")
                        }
                    }
                }

                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Rounded.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "Hardened Rust server: optional TLS, PBKDF2-HMAC-SHA256 hashing, HttpOnly SameSite=Strict cookies, anti-DNS-rebinding Host/Origin checks, brute-force lockout, and qBittorrent v2 API compatibility.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(80.dp))
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (remoteProfiles.isEmpty()) {
                    item {
                        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Text(
                                "Connect to another Drift instance or a desktop qBittorrent server over LAN/VPN (supports SHA-256 certificate pinning).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                } else {
                    items(remoteProfiles, key = { "prof:${it.id}" }) { profile ->
                        val isActive = profile.id == activeRemoteId
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = if (isActive) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.selectAndRefreshRemoteProfile(profile) }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(profile.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "${profile.apiFlavor} · ${profile.baseUrl}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = { viewModel.selectAndRefreshRemoteProfile(profile) }) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = "Fetch torrents")
                                }
                                IconButton(onClick = { pendingDeleteProfile = profile }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete profile")
                                }
                            }
                        }
                    }
                }

                if (isLoadingRemote) {
                    item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
                }

                activeRemoteProfile?.let { prof ->
                    item {
                        Text(
                            "${prof.name} · ${remoteTorrents.size} torrent${if (remoteTorrents.size == 1) "" else "s"}",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    if (!remoteUi.error.isNullOrBlank()) {
                        item {
                            Text(
                                remoteUi.error.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    } else if (remoteTorrents.isEmpty() && !isLoadingRemote) {
                        item {
                            Text(
                                "No torrents reported by ${prof.name}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    items(remoteTorrents, key = { "rem:${it.hash}" }) { t ->
                        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(t.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${t.state} · ${(t.progress * 100).toInt()}% · ↓ ${StorageHelper.formatSpeed(t.dlSpeed)} ↑ ${StorageHelper.formatSpeed(t.ulSpeed)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { viewModel.performRemoteAction(prof, t.hash, "resume") }) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume remote")
                                }
                                IconButton(onClick = { viewModel.performRemoteAction(prof, t.hash, "pause") }) {
                                    Icon(Icons.Rounded.Pause, contentDescription = "Pause remote")
                                }
                                IconButton(onClick = { pendingDeleteRemoteHash = prof to t.hash }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete remote")
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(80.dp)) }
            }
        }
    }

    if (showAllInterfacesWarning) {
        AlertDialog(
            onDismissRequest = { showAllInterfacesWarning = false },
            title = { Text("Expose WebUI on all interfaces?") },
            text = {
                Text("Binding to 0.0.0.0 makes the WebUI reachable beyond your local Wi-Fi (including cellular or VPN interfaces where permitted). Keep TLS and a strong password enabled.")
            },
            confirmButton = {
                Button(onClick = {
                    bindLanOnly = false
                    showAllInterfacesWarning = false
                }) { Text("Allow 0.0.0.0") }
            },
            dismissButton = {
                TextButton(onClick = { showAllInterfacesWarning = false }) { Text("Keep LAN only") }
            }
        )
    }

    if (showAddProfile) {
        var name by remember { mutableStateOf("") }
        var baseUrl by remember { mutableStateOf("https://") }
        var user by remember { mutableStateOf("admin") }
        var pass by remember { mutableStateOf("") }
        var flavor by remember { mutableStateOf("QBT_V2") }
        var pin by remember { mutableStateOf("") }
        val urlErr = dev.drift.torrent.platform.RemoteClient.validateBaseUrlSecurity(baseUrl, pin)
        val isPublicHttp = baseUrl.trim().startsWith("http://", ignoreCase = true) &&
            !dev.drift.torrent.platform.TorznabClient.isPrivateHostUrl(baseUrl)

        AlertDialog(
            onDismissRequest = { showAddProfile = false },
            title = { Text("Add Remote Server") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("QBT_V2", "DRIFT").forEach { f ->
                            FilterChip(selected = flavor == f, onClick = { flavor = f }, label = { Text(f) })
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL") },
                        isError = baseUrl.length > 8 && urlErr != null,
                        supportingText = when {
                            baseUrl.length > 8 && urlErr != null -> ({ Text(urlErr) })
                            isPublicHttp -> ({ Text("Warning: unencrypted HTTP sends credentials in cleartext", color = MaterialTheme.colorScheme.error) })
                            else -> null
                        },
                        singleLine = true
                    )
                    OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Username") }, singleLine = true)
                    OutlinedTextField(value = pass, onValueChange = { pass = it }, label = { Text("Password") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                    OutlinedTextField(value = pin, onValueChange = { pin = it }, label = { Text("TLS SHA-256 Pin (optional)") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && urlErr == null,
                    onClick = {
                        viewModel.addRemoteProfile(name, baseUrl, user, pass, flavor, pin)
                        showAddProfile = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAddProfile = false }) { Text("Cancel") } }
        )
    }

    pendingDeleteProfile?.let { prof ->
        AlertDialog(
            onDismissRequest = { pendingDeleteProfile = null },
            title = { Text("Delete server profile?") },
            text = { Text("Remove saved remote server \"${prof.name}\"?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.deleteRemoteProfile(prof)
                        pendingDeleteProfile = null
                    }
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteProfile = null }) { Text("Cancel") } }
        )
    }

    pendingDeleteRemoteHash?.let { (prof, hash) ->
        AlertDialog(
            onDismissRequest = { pendingDeleteRemoteHash = null },
            title = { Text("Remove remote torrent?") },
            text = { Text("Remove this torrent from ${prof.name}? Downloaded files on the server will be kept.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.performRemoteAction(prof, hash, "delete")
                        pendingDeleteRemoteHash = null
                    }
                ) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteRemoteHash = null }) { Text("Cancel") } }
        )
    }
}
