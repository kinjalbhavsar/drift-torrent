package dev.drift.torrent.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.drift.torrent.BuildConfig
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.data.prefs.ProxyOption
import dev.drift.torrent.data.prefs.ThemeMode
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.viewmodel.DriftViewModel

@Composable
fun SettingsScreen(viewModel: DriftViewModel) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val s = state.settings

    val blocklistPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val label = uri.lastPathSegment?.substringAfterLast('/') ?: "blocklist"
            viewModel.importIpBlocklist(label, text)
        }.onFailure { viewModel.notifyMessage("Failed to load blocklist: ${it.message}") }
    }

    val safExportPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        viewModel.updateSettings { it.copy(safExportTreeUri = uri.toString()) }
        viewModel.notifyMessage("SAF export folder updated")
    }

    var dlCapKb by remember(s.downloadLimitBps) { mutableStateOf(if (s.downloadLimitBps > 0) (s.downloadLimitBps / 1024).toString() else "") }
    var ulCapKb by remember(s.uploadLimitBps) { mutableStateOf(if (s.uploadLimitBps > 0) (s.uploadLimitBps / 1024).toString() else "") }
    var proxyHost by remember(s.proxyHost) { mutableStateOf(s.proxyHost) }
    var proxyPort by remember(s.proxyPort) { mutableStateOf(s.proxyPort.toString()) }
    var proxyUser by remember(s.proxyUsername) { mutableStateOf(s.proxyUsername) }
    var proxyPass by remember(s.proxyPassword) { mutableStateOf(s.proxyPassword) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(8.dp))
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        SettingsSection("Privacy & Security") {
            SwitchRow(
                title = "VPN-only kill switch",
                subtitle = "Immediately cut peer traffic when no VPN tunnel is active",
                checked = s.vpnOnlyMode,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(vpnOnlyMode = v) } }
            )
            OutlinedButton(
                onClick = { NetworkGuard.openVpnSettings(context) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Shield, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Open Android Always-on VPN Settings")
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Rounded.OpenInNew, contentDescription = null)
            }
            HorizontalDivider()
            Text("MSE/PE Protocol Encryption", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EncryptionOption.entries.forEach { opt ->
                    FilterChip(
                        selected = s.encryption == opt,
                        onClick = { viewModel.updateSettings { it.copy(encryption = opt) } },
                        label = { Text(opt.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    )
                }
            }
            SwitchRow(
                title = "Anonymous mode",
                subtitle = "Randomized peer ID; omits client version & User-Agent",
                checked = s.anonymousMode,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(anonymousMode = v) } }
            )
            SwitchRow(
                title = "HTTPS-only trackers",
                subtitle = "Block plain HTTP & UDP tracker announces",
                checked = s.httpsOnlyTrackers,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(httpsOnlyTrackers = v) } }
            )
            SwitchRow(
                title = "Biometric app lock",
                subtitle = "Require fingerprint/face or PIN on launch",
                checked = s.biometricLock,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(biometricLock = v) } }
            )
            SwitchRow(
                title = "Block screenshots (FLAG_SECURE)",
                subtitle = "Hide transfers from Recents & screen capture",
                checked = s.secureScreen,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(secureScreen = v) } }
            )
            OutlinedButton(
                onClick = { blocklistPicker.launch(arrayOf("text/plain", "*/*")) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Block, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (s.ipBlocklistName.isBlank()) "Import IP Blocklist (.p2p / .dat)" else "Blocklist: ${s.ipBlocklistName}")
            }
        }

        SettingsSection("Proxy (SOCKS5 / HTTP)") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProxyOption.entries.forEach { kind ->
                    FilterChip(
                        selected = s.proxyKind == kind,
                        onClick = { viewModel.updateSettings { it.copy(proxyKind = kind) } },
                        label = { Text(if (kind == ProxyOption.HTTP_CONNECT) "HTTP" else kind.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    )
                }
            }
            if (s.proxyKind != ProxyOption.NONE) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = proxyHost, onValueChange = { proxyHost = it }, label = { Text("Host") }, singleLine = true, modifier = Modifier.weight(2f))
                    OutlinedTextField(value = proxyPort, onValueChange = { proxyPort = it.filter { c -> c.isDigit() } }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = proxyUser, onValueChange = { proxyUser = it }, label = { Text("User") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = proxyPass, onValueChange = { proxyPass = it }, label = { Text("Pass") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.weight(1f))
                }
                SwitchRow("Tunnel peer connections", "Route TCP peers via proxy", s.proxyPeers) { v -> viewModel.updateSettings { it.copy(proxyPeers = v) } }
                SwitchRow("Tunnel trackers & DNS", "Prevents DNS leaks; pauses unproxied UDP", s.proxyTrackers) { v -> viewModel.updateSettings { it.copy(proxyTrackers = v) } }
                Button(onClick = {
                    viewModel.updateSettings {
                        it.copy(
                            proxyHost = proxyHost.trim(),
                            proxyPort = proxyPort.toIntOrNull() ?: 1080,
                            proxyUsername = proxyUser.trim(),
                            proxyPassword = proxyPass
                        )
                    }
                    viewModel.notifyMessage("Proxy settings saved (Keystore-encrypted)")
                }) { Text("Apply Proxy") }
            }
        }

        SettingsSection("Storage") {
            Text(
                if (BuildConfig.IS_FOSS) "Flavor: FOSS / Sideload (optional All Files Access enabled)"
                else "Flavor: Google Play (Scoped Storage + MediaStore + SAF)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                "Working dir: ${StorageHelper.defaultDownloadDir(context).absolutePath}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(onClick = { safExportPicker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Folder, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (s.safExportTreeUri.isBlank()) "Pick SAF Export Folder" else "Change SAF Export Folder")
            }
            if (BuildConfig.IS_FOSS) {
                OutlinedButton(
                    onClick = {
                        runCatching {
                            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            context.startActivity(i)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (StorageHelper.hasAllFilesAccess()) "All Files Access: Granted" else "Grant All Files Access")
                }
            }
        }

        SettingsSection("Network & Speed Limits") {
            SwitchRow("Enable DHT (BEP 5/42)", "Disabled automatically on private torrents", s.enableDht) { v -> viewModel.updateSettings { it.copy(enableDht = v) } }
            SwitchRow("Enable PEX (BEP 11)", "Disabled automatically on private torrents", s.enablePex) { v -> viewModel.updateSettings { it.copy(enablePex = v) } }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = dlCapKb, onValueChange = { dlCapKb = it.filter { c -> c.isDigit() } }, label = { Text("DL KB/s (0=∞)") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(value = ulCapKb, onValueChange = { ulCapKb = it.filter { c -> c.isDigit() } }, label = { Text("UL KB/s (0=∞)") }, singleLine = true, modifier = Modifier.weight(1f))
            }
            Button(onClick = {
                val dl = (dlCapKb.toLongOrNull() ?: 0L) * 1024L
                val ul = (ulCapKb.toLongOrNull() ?: 0L) * 1024L
                viewModel.updateSettings { it.copy(downloadLimitBps = dl, uploadLimitBps = ul) }
                viewModel.notifyMessage("Speed limits updated")
            }) { Text("Save Speed Limits") }
        }

        SettingsSection("Power & Constraints") {
            SwitchRow("Wi-Fi / unmetered only", "Pause active transfers on metered cellular", s.wifiOnly) { v -> viewModel.updateSettings { it.copy(wifiOnly = v) } }
            SwitchRow("Charging only", "Run transfers only while connected to power", s.chargingOnly) { v -> viewModel.updateSettings { it.copy(chargingOnly = v) } }
            SwitchRow("Pause on low battery", "Pause below 15% when not charging", s.pauseOnLowBattery) { v -> viewModel.updateSettings { it.copy(pauseOnLowBattery = v) } }
        }

        SettingsSection("Appearance") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = s.themeMode == mode,
                        onClick = { viewModel.updateSettings { it.copy(themeMode = mode) } },
                        label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    )
                }
            }
            SwitchRow("Dynamic Color (Material You)", "Adapt palette to Android wallpaper", s.dynamicColor) { v -> viewModel.updateSettings { it.copy(dynamicColor = v) } }
            SwitchRow("AMOLED pure black", "True #000000 background in dark mode", s.amoledBlack) { v -> viewModel.updateSettings { it.copy(amoledBlack = v) } }
        }

        SettingsSection("About Drift") {
            Text("Drift v${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR})", style = MaterialTheme.typography.titleSmall)
            Text(
                "Memory-safe Rust BitTorrent core · 16 KB page aligned · Jetpack Compose Material 3 Expressive · Zero ads · Zero analytics · MIT License.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(80.dp))
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
