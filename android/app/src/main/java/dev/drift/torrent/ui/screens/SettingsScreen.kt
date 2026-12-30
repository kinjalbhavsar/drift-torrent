package dev.drift.torrent.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.BuildConfig
import dev.drift.torrent.DriftApplication
import dev.drift.torrent.R
import dev.drift.torrent.data.prefs.EncryptionOption
import dev.drift.torrent.data.prefs.ProxyOption
import dev.drift.torrent.data.prefs.ThemeMode
import dev.drift.torrent.platform.BiometricLockHelper
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LANGUAGE_OPTIONS = listOf(
    "" to "System",
    "en" to "English",
    "es" to "Español",
    "de" to "Deutsch",
    "fr" to "Français",
    "hi" to "हिन्दी"
)

private val DAY_ITEMS = listOf(
    "M" to "Monday",
    "T" to "Tuesday",
    "W" to "Wednesday",
    "T" to "Thursday",
    "F" to "Friday",
    "S" to "Saturday",
    "S" to "Sunday"
)

@Composable
fun SettingsScreen(
    viewModel: DriftViewModel,
    onOpenEventLog: () -> Unit = {}
) {
    val context = LocalContext.current
    val noPickerMsg = stringResource(R.string.no_file_picker_available)
    val scope = rememberCoroutineScope()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val s = state.settings
    val systemDark = isSystemInDarkTheme()
    val isDarkActive = when (s.themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }

    val pendingBackupUri by viewModel.pendingBackupUri.collectAsStateWithLifecycle()
    val pendingRestoreBytes by viewModel.pendingRestoreBytes.collectAsStateWithLifecycle()

    // Tap-to-edit dialogs replace 5 manual inline Save buttons.
    var showProxyDialog by remember { mutableStateOf(false) }
    var showSaveDirDialog by remember { mutableStateOf(false) }
    var showNetworkLimitsDialog by remember { mutableStateOf(false) }
    var showSchedulerDialog by remember { mutableStateOf(false) }
    var showSeedingDefaultsDialog by remember { mutableStateOf(false) }

    val blocklistPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val label = withContext(Dispatchers.IO) {
                StorageHelper.queryDisplayName(context, uri)
                    ?: uri.lastPathSegment?.substringAfterLast('/')
                    ?: "blocklist"
            }
            viewModel.importIpBlocklistFromUri(context, uri, label)
        }
    }

    val safExportPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val granted = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.isSuccess
        if (!granted) {
            viewModel.notifyMessage("Could not persist SAF folder permission")
            return@rememberLauncherForActivityResult
        }
        viewModel.updateSettings { it.copy(safExportTreeUri = uri.toString()) }
        viewModel.notifyMessage("SAF export folder updated")
    }

    val createBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.pendingBackupUri.value = uri.toString()
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.loadRestoreBackupFromUri(context, uri)
    }

    val storageSummary by produceState(initialValue = Pair("", -1L), key1 = s.customSaveDir) {
        value = withContext(Dispatchers.IO) {
            val dir = s.customSaveDir.ifBlank { StorageHelper.defaultDownloadDir(context).absolutePath }
            dir to StorageHelper.availableBytes(dir)
        }
    }
    val activeSaveDir = storageSummary.first
    val freeSpace = storageSummary.second

    val dlCapSummary = if (s.downloadLimitBps > 0) "${s.downloadLimitBps / 1024} KB/s" else "∞"
    val ulCapSummary = if (s.uploadLimitBps > 0) "${s.uploadLimitBps / 1024} KB/s" else "∞"
    val portSummary = if (s.listenPort > 0) s.listenPort.toString() else "Auto"
    val ratioSummary = if (s.defaultMaxRatio > 0.0) s.defaultMaxRatio.toString() else "∞"
    val seedMinSummary = if (s.defaultMaxSeedMinutes > 0L) "${s.defaultMaxSeedMinutes}m" else "∞"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Spacer(Modifier.height(8.dp))
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        SettingsSection("Privacy & Security", initiallyExpanded = true) {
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
                subtitle = "Require fingerprint/face or PIN on launch & resume",
                checked = s.biometricLock,
                onCheckedChange = { v ->
                    if (!v) {
                        viewModel.updateSettings { it.copy(biometricLock = false) }
                    } else if (!BiometricLockHelper.canAuthenticate(context)) {
                        viewModel.notifyMessage("Set up a device PIN, pattern, or biometric first")
                    } else {
                        val activity = context as? androidx.fragment.app.FragmentActivity
                        if (activity == null) {
                            viewModel.notifyMessage("Open Settings on the main screen to enable biometric lock")
                        } else {
                            BiometricLockHelper.authenticate(
                                activity = activity,
                                onSuccess = {
                                    (context.applicationContext as? DriftApplication)?.markUnlocked()
                                    viewModel.updateSettings { it.copy(biometricLock = true) }
                                },
                                onError = { err ->
                                    viewModel.notifyMessage(err)
                                }
                            )
                        }
                    }
                }
            )
            SwitchRow(
                title = "Block screenshots (FLAG_SECURE)",
                subtitle = "Hide transfers from Recents & screen capture",
                checked = s.secureScreen,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(secureScreen = v) } }
            )
            OutlinedButton(
                onClick = {
                    (context.applicationContext as? DriftApplication)?.suppressRelockForExternalPicker()
                    runCatching {
                        blocklistPicker.launch(arrayOf("text/plain", "application/gzip", "*/*"))
                    }.onFailure {
                        (context.applicationContext as? DriftApplication)?.clearRelockSuppression()
                        viewModel.notifyMessage(noPickerMsg)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Block, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (s.ipBlocklistName.isBlank()) "Import IP Blocklist (.p2p / .dat / .gz)" else "Blocklist: ${s.ipBlocklistName}")
            }
            if (state.snapshot.blocklistFailed) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Blocklist failed to load (fail-closed active): ${state.snapshot.blocklistError ?: "unknown error"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
            OutlinedButton(onClick = onOpenEventLog, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.History, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("View Session Event Log")
            }
        }

        SettingsSection("Proxy (SOCKS5 / HTTP)", initiallyExpanded = false) {
            val proxyActive = s.proxyKind != ProxyOption.NONE
            EditSummaryRow(
                title = "Proxy mode & endpoint",
                summary = when {
                    !proxyActive -> "Disabled — tap to configure SOCKS5 or HTTP"
                    s.proxyHost.isBlank() -> "${s.proxyKind.name} (host missing — blocking direct traffic if kill switch on)"
                    else -> "${s.proxyKind.name} · ${s.proxyHost}:${s.proxyPort}${if (s.proxyUsername.isNotBlank()) " (${s.proxyUsername})" else ""}"
                },
                onClick = { showProxyDialog = true }
            )
            if (proxyActive) {
                SwitchRow("Tunnel peer connections", "Route TCP peers via proxy", s.proxyPeers) { v -> viewModel.updateSettings { it.copy(proxyPeers = v) } }
                SwitchRow("Tunnel trackers & HTTP", "Route announces and URL fetches via proxy", s.proxyTrackers) { v -> viewModel.updateSettings { it.copy(proxyTrackers = v) } }
                SwitchRow("Proxy hostnames (remote DNS)", "Prevent local DNS leaks on proxy connections", s.proxyHostnames) { v -> viewModel.updateSettings { it.copy(proxyHostnames = v) } }
                SwitchRow("Strict proxy kill switch", "Block direct fallback if proxy is misconfigured or unreachable", s.proxyKillSwitch) { v -> viewModel.updateSettings { it.copy(proxyKillSwitch = v) } }
            }
        }

        SettingsSection("Storage", initiallyExpanded = false) {
            Text(
                if (BuildConfig.IS_FOSS) "Flavor: FOSS / Sideload (optional All Files Access enabled)"
                else "Flavor: Google Play (Scoped Storage + MediaStore + SAF)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            EditSummaryRow(
                title = "Download location",
                summary = if (freeSpace >= 0) "$activeSaveDir (${StorageHelper.formatBytes(freeSpace)} free)" else activeSaveDir,
                onClick = {
                    if (BuildConfig.IS_FOSS) {
                        showSaveDirDialog = true
                    } else {
                        viewModel.notifyMessage("App-owned storage is required on Google Play; use SAF export below for external folders.")
                    }
                }
            )
            if (!BuildConfig.IS_FOSS) {
                OutlinedButton(
                    onClick = {
                        (context.applicationContext as? DriftApplication)?.suppressRelockForExternalPicker()
                        runCatching {
                            safExportPicker.launch(null)
                        }.onFailure {
                            (context.applicationContext as? DriftApplication)?.clearRelockSuppression()
                            viewModel.notifyMessage(noPickerMsg)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Folder, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (s.safExportTreeUri.isBlank()) "Pick SAF Export Folder" else "Change SAF Export Folder")
                }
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

        SettingsSection("Network, Protocols & Queue", initiallyExpanded = false) {
            SwitchRow("Enable DHT (BEP 5/32/42)", "IPv4/IPv6 Kademlia; off for private torrents", s.enableDht) { v -> viewModel.updateSettings { it.copy(enableDht = v) } }
            SwitchRow("Enable PEX (BEP 11)", "Disabled automatically on private torrents", s.enablePex) { v -> viewModel.updateSettings { it.copy(enablePex = v) } }
            SwitchRow("Enable µTP (BEP 29)", "UDP transport with LEDBAT congestion control", s.enableUtp) { v -> viewModel.updateSettings { it.copy(enableUtp = v) } }
            SwitchRow("Enable UPnP / NAT-PMP / PCP", "Automatic router port forwarding (off on VPN/proxy)", s.enableUpnp) { v -> viewModel.updateSettings { it.copy(enableUpnp = v) } }
            SwitchRow("Enable Local Service Discovery (BEP 14)", "Find peers on local LAN (off on private/VPN/proxy)", s.enableLsd) { v -> viewModel.updateSettings { it.copy(enableLsd = v) } }
            SwitchRow("Enable Web Seeds (BEP 19)", "Download verified pieces from HTTP/HTTPS URL seeds", s.enableWebSeeds) { v -> viewModel.updateSettings { it.copy(enableWebSeeds = v) } }
            HorizontalDivider()
            EditSummaryRow(
                title = "Speed caps, port & queue",
                summary = "DL $dlCapSummary · UL $ulCapSummary · Port $portSummary · RAM ${s.directPlayRamMb} MB · Queue ${s.maxActiveDownloads}/${s.maxActiveSeeds}",
                onClick = { showNetworkLimitsDialog = true }
            )
        }

        SettingsSection("Bandwidth Scheduler", initiallyExpanded = false) {
            SwitchRow("Enable alternate speed schedule", "Apply alternate DL/UL caps during chosen hours/days", s.schedulerEnabled) { v ->
                viewModel.updateSettings { it.copy(schedulerEnabled = v) }
            }
            if (s.schedulerEnabled) {
                EditSummaryRow(
                    title = "Schedule hours & alternate caps",
                    summary = "${s.schedulerStartHour}:00–${s.schedulerEndHour}:00 · ↓ ${s.schedulerAltDlKbps} KB/s · ↑ ${s.schedulerAltUlKbps} KB/s",
                    onClick = { showSchedulerDialog = true }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    DAY_ITEMS.forEachIndexed { idx, (label, fullName) ->
                        val bit = 1 shl idx
                        val selected = (s.schedulerDaysMask and bit) != 0
                        FilterChip(
                            selected = selected,
                            onClick = {
                                val nextMask = if (selected) s.schedulerDaysMask and bit.inv() else s.schedulerDaysMask or bit
                                viewModel.updateSettings { it.copy(schedulerDaysMask = nextMask) }
                            },
                            label = { Text(label) },
                            modifier = Modifier.semantics {
                                contentDescription = "$fullName, ${if (selected) "enabled" else "disabled"}"
                            }
                        )
                    }
                }
            }
        }

        SettingsSection("Power, Boot & Seeding Defaults", initiallyExpanded = false) {
            SwitchRow("Wi-Fi / unmetered only", "Pause active transfers on metered cellular", s.wifiOnly) { v -> viewModel.updateSettings { it.copy(wifiOnly = v) } }
            SwitchRow("Charging only", "Run transfers only while connected to power", s.chargingOnly) { v -> viewModel.updateSettings { it.copy(chargingOnly = v) } }
            SwitchRow("Pause on low battery", "Pause below 15% when not charging", s.pauseOnLowBattery) { v -> viewModel.updateSettings { it.copy(pauseOnLowBattery = v) } }
            SwitchRow("Start on boot", "Resume background engine after device reboot", s.startOnBoot) { v -> viewModel.updateSettings { it.copy(startOnBoot = v) } }
            SwitchRow("Auto-shutdown when done", "Pause transfers once all active downloads finish", s.autoShutdownWhenDone) { v -> viewModel.updateSettings { it.copy(autoShutdownWhenDone = v) } }
            HorizontalDivider()
            EditSummaryRow(
                title = "Default seeding rules",
                summary = "Max ratio $ratioSummary · Max time $seedMinSummary",
                onClick = { showSeedingDefaultsDialog = true }
            )
        }

        SettingsSection("Encrypted Backup & Restore", initiallyExpanded = false) {
            Text(
                "Exports settings, magnets, tags, RSS feeds, watched folders, search indexers, and remote server profiles (including decrypted credentials and API keys inside the encrypted payload) using PBKDF2-HMAC-SHA256 + AES-256-GCM.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        (context.applicationContext as? DriftApplication)?.suppressRelockForExternalPicker()
                        runCatching {
                            createBackupLauncher.launch("drift-backup.drfb")
                        }.onFailure {
                            (context.applicationContext as? DriftApplication)?.clearRelockSuppression()
                            viewModel.notifyMessage(noPickerMsg)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Backup, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Export")
                }
                OutlinedButton(
                    onClick = {
                        (context.applicationContext as? DriftApplication)?.suppressRelockForExternalPicker()
                        runCatching {
                            openBackupLauncher.launch(arrayOf("*/*"))
                        }.onFailure {
                            (context.applicationContext as? DriftApplication)?.clearRelockSuppression()
                            viewModel.notifyMessage(noPickerMsg)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Restore, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Restore")
                }
            }
        }

        SettingsSection("Appearance & Language", initiallyExpanded = false) {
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
            SwitchRow(
                title = "AMOLED pure black",
                subtitle = if (isDarkActive) "True #000000 background in dark mode" else "Available in Dark Mode",
                checked = s.amoledBlack && isDarkActive,
                enabled = isDarkActive,
                onCheckedChange = { v -> viewModel.updateSettings { it.copy(amoledBlack = v) } }
            )
            Text("Language", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                LANGUAGE_OPTIONS.forEach { (tag, label) ->
                    FilterChip(
                        selected = s.appLanguageTag == tag,
                        onClick = {
                            viewModel.updateSettings { it.copy(appLanguageTag = tag) }
                            val locales = if (tag.isBlank()) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag)
                            AppCompatDelegate.setApplicationLocales(locales)
                        },
                        label = { Text(label) }
                    )
                }
            }
        }

        SettingsSection("About Drift", initiallyExpanded = false) {
            Text("Drift v${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR})", style = MaterialTheme.typography.titleSmall)
            Text(
                "Memory-safe Rust BitTorrent core (MPL-2.0) · Android app (GPL-3.0-or-later) · 16 KB page aligned · Jetpack Compose Material 3 · Zero ads · Zero analytics.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "© 2026 Kinjal Bhavsar. Drift name and icon are reserved trademarks.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(80.dp))
    }

    if (showProxyDialog) {
        var kind by remember(s.proxyKind) { mutableStateOf(s.proxyKind) }
        var host by remember(s.proxyHost) { mutableStateOf(s.proxyHost) }
        var port by remember(s.proxyPort) { mutableStateOf(s.proxyPort.toString()) }
        var user by remember(s.proxyUsername) { mutableStateOf(s.proxyUsername) }
        // Write-only password field: never pre-populate or reveal an existing saved password.
        var newPass by remember { mutableStateOf("") }
        var clearSavedPass by remember { mutableStateOf(false) }
        var showPass by remember { mutableStateOf(false) }
        val hostMissingError = kind != ProxyOption.NONE && host.trim().isEmpty()
        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            title = { Text("Proxy Configuration") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProxyOption.entries.forEach { opt ->
                            FilterChip(
                                selected = kind == opt,
                                onClick = { kind = opt },
                                label = { Text(if (opt == ProxyOption.HTTP_CONNECT) "HTTP" else opt.name.lowercase().replaceFirstChar { it.uppercase() }) }
                            )
                        }
                    }
                    if (kind != ProxyOption.NONE) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = { Text("Host") },
                            isError = hostMissingError,
                            supportingText = if (hostMissingError) ({ Text("Required when proxy is enabled") }) else null,
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = { port = it.filter { c -> c.isDigit() } },
                            label = { Text("Port") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true
                        )
                        OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Username (optional)") }, singleLine = true)
                        OutlinedTextField(
                            value = newPass,
                            onValueChange = {
                                newPass = it
                                if (it.isNotEmpty()) clearSavedPass = false
                            },
                            label = {
                                Text(
                                    when {
                                        s.proxyPasswordDecryptFailed -> "New password (saved key unreadable)"
                                        s.hasSavedProxyPassword && !clearSavedPass -> "New password (blank keeps saved)"
                                        else -> "Password (optional)"
                                    }
                                )
                            },
                            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showPass = !showPass }) {
                                    Icon(if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = "Toggle password visibility")
                                }
                            },
                            singleLine = true
                        )
                        if (s.hasSavedProxyPassword && !clearSavedPass) {
                            TextButton(onClick = { clearSavedPass = true; newPass = "" }) {
                                Text("Clear saved password")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !hostMissingError,
                    onClick = {
                        viewModel.updateSettingsWithMessage(
                            if (kind == ProxyOption.NONE) "Proxy disabled" else "Proxy settings saved (Keystore-encrypted)"
                        ) { cur ->
                            val cleanHost = host.trim()
                            val cleanPort = (port.toIntOrNull() ?: 1080).coerceIn(1, 65535)
                            val updatedPassword = when {
                                kind == ProxyOption.NONE || clearSavedPass -> ""
                                newPass.isNotEmpty() -> newPass
                                else -> cur.proxyPassword
                            }
                            val keepSaved = when {
                                kind == ProxyOption.NONE || clearSavedPass -> false
                                newPass.isNotEmpty() -> true
                                else -> cur.hasSavedProxyPassword
                            }
                            cur.copy(
                                proxyKind = kind,
                                proxyHost = if (kind == ProxyOption.NONE) "" else cleanHost,
                                proxyPort = cleanPort,
                                proxyUsername = if (kind == ProxyOption.NONE) "" else user.trim(),
                                proxyPassword = updatedPassword,
                                hasSavedProxyPassword = keepSaved,
                                proxyPasswordDecryptFailed = if (kind == ProxyOption.NONE || clearSavedPass || newPass.isNotEmpty()) false else cur.proxyPasswordDecryptFailed
                            )
                        }
                        showProxyDialog = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showProxyDialog = false }) { Text("Cancel") } }
        )
    }

    if (showSaveDirDialog) {
        var dir by remember(s.customSaveDir) { mutableStateOf(s.customSaveDir) }
        AlertDialog(
            onDismissRequest = { showSaveDirDialog = false },
            title = { Text("Custom Download Path") },
            text = {
                OutlinedTextField(
                    value = dir,
                    onValueChange = { dir = it },
                    label = { Text("Path (blank = app default)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val trimmed = dir.trim()
                    if (trimmed.isNotEmpty() && StorageHelper.isInternalAppPrivatePath(context, trimmed)) {
                        viewModel.notifyMessage("Cannot use Drift's internal app-private storage")
                    } else {
                        viewModel.updateSettingsWithMessage("Default save location updated") {
                            it.copy(customSaveDir = trimmed)
                        }
                        showSaveDirDialog = false
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSaveDirDialog = false }) { Text("Cancel") } }
        )
    }

    if (showNetworkLimitsDialog) {
        var dlCap by remember(s.downloadLimitBps) { mutableStateOf(if (s.downloadLimitBps > 0) (s.downloadLimitBps / 1024).toString() else "") }
        var ulCap by remember(s.uploadLimitBps) { mutableStateOf(if (s.uploadLimitBps > 0) (s.uploadLimitBps / 1024).toString() else "") }
        var listenPort by remember(s.listenPort) { mutableStateOf(if (s.listenPort > 0) s.listenPort.toString() else "") }
        var ramMb by remember(s.directPlayRamMb) { mutableStateOf(s.directPlayRamMb.toString()) }
        var maxDl by remember(s.maxActiveDownloads) { mutableStateOf(s.maxActiveDownloads.toString()) }
        var maxSeed by remember(s.maxActiveSeeds) { mutableStateOf(s.maxActiveSeeds.toString()) }
        AlertDialog(
            onDismissRequest = { showNetworkLimitsDialog = false },
            title = { Text("Speed Caps, Port & Queue") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = dlCap, onValueChange = { dlCap = it.filter { c -> c.isDigit() } }, label = { Text("DL KB/s (0=∞)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = ulCap, onValueChange = { ulCap = it.filter { c -> c.isDigit() } }, label = { Text("UL KB/s (0=∞)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = listenPort, onValueChange = { listenPort = it.filter { c -> c.isDigit() } }, label = { Text("Port (0=Auto)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = ramMb, onValueChange = { ramMb = it.filter { c -> c.isDigit() } }, label = { Text("RAM Play MB") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = maxDl, onValueChange = { maxDl = it.filter { c -> c.isDigit() } }, label = { Text("Max Active DL") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = maxSeed, onValueChange = { maxSeed = it.filter { c -> c.isDigit() } }, label = { Text("Max Seed") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.updateSettings {
                        it.copy(
                            downloadLimitBps = (dlCap.toLongOrNull() ?: 0L).coerceIn(0L, 1_000_000_000L) * 1024L,
                            uploadLimitBps = (ulCap.toLongOrNull() ?: 0L).coerceIn(0L, 1_000_000_000L) * 1024L,
                            listenPort = (listenPort.toIntOrNull() ?: 0).coerceIn(0, 65535),
                            directPlayRamMb = (ramMb.toIntOrNull() ?: 64).coerceIn(16, 512),
                            maxActiveDownloads = (maxDl.toIntOrNull() ?: 4).coerceIn(1, 50),
                            maxActiveSeeds = (maxSeed.toIntOrNull() ?: 4).coerceIn(1, 50)
                        )
                    }
                    viewModel.notifyMessage("Network & queue settings saved")
                    showNetworkLimitsDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showNetworkLimitsDialog = false }) { Text("Cancel") } }
        )
    }

    if (showSchedulerDialog) {
        var startHr by remember(s.schedulerStartHour) { mutableStateOf(s.schedulerStartHour.toString()) }
        var endHr by remember(s.schedulerEndHour) { mutableStateOf(s.schedulerEndHour.toString()) }
        var dlKb by remember(s.schedulerAltDlKbps) { mutableStateOf(s.schedulerAltDlKbps.toString()) }
        var ulKb by remember(s.schedulerAltUlKbps) { mutableStateOf(s.schedulerAltUlKbps.toString()) }
        AlertDialog(
            onDismissRequest = { showSchedulerDialog = false },
            title = { Text("Bandwidth Schedule") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = startHr, onValueChange = { startHr = it.filter { c -> c.isDigit() } }, label = { Text("Start hr (0-23)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = endHr, onValueChange = { endHr = it.filter { c -> c.isDigit() } }, label = { Text("End hr (0-23)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = dlKb, onValueChange = { dlKb = it.filter { c -> c.isDigit() } }, label = { Text("Alt DL KB/s") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = ulKb, onValueChange = { ulKb = it.filter { c -> c.isDigit() } }, label = { Text("Alt UL KB/s") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.updateSettings {
                        it.copy(
                            schedulerStartHour = (startHr.toIntOrNull() ?: 23).coerceIn(0, 23),
                            schedulerEndHour = (endHr.toIntOrNull() ?: 7).coerceIn(0, 23),
                            schedulerAltDlKbps = (dlKb.toLongOrNull() ?: 512L).coerceIn(0L, 1_000_000_000L),
                            schedulerAltUlKbps = (ulKb.toLongOrNull() ?: 128L).coerceIn(0L, 1_000_000_000L)
                        )
                    }
                    viewModel.notifyMessage("Scheduler saved")
                    showSchedulerDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSchedulerDialog = false }) { Text("Cancel") } }
        )
    }

    if (showSeedingDefaultsDialog) {
        var ratio by remember(s.defaultMaxRatio) { mutableStateOf(if (s.defaultMaxRatio > 0) s.defaultMaxRatio.toString() else "") }
        var mins by remember(s.defaultMaxSeedMinutes) { mutableStateOf(if (s.defaultMaxSeedMinutes > 0) s.defaultMaxSeedMinutes.toString() else "") }
        AlertDialog(
            onDismissRequest = { showSeedingDefaultsDialog = false },
            title = { Text("Default Seeding Rules") },
            text = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = ratio, onValueChange = { ratio = it }, label = { Text("Ratio (0=∞)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = mins, onValueChange = { mins = it.filter { c -> c.isDigit() } }, label = { Text("Mins (0=∞)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f))
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.updateSettings {
                        it.copy(
                            defaultMaxRatio = ratio.toDoubleOrNull()?.takeIf { r -> r.isFinite() }?.coerceAtLeast(0.0) ?: 0.0,
                            defaultMaxSeedMinutes = (mins.toLongOrNull() ?: 0L).coerceIn(0L, 1_000_000L)
                        )
                    }
                    viewModel.notifyMessage("Seeding defaults saved")
                    showSeedingDefaultsDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSeedingDefaultsDialog = false }) { Text("Cancel") } }
        )
    }

    if (pendingBackupUri != null) {
        var pass by remember { mutableStateOf("") }
        var confirmPass by remember { mutableStateOf("") }
        var showPass by remember { mutableStateOf(false) }
        val mismatch = confirmPass.isNotEmpty() && pass != confirmPass
        AlertDialog(
            onDismissRequest = {
                viewModel.pendingBackupUri.value = null
            },
            title = { Text("Encrypt Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("Passphrase (min 8 chars)") },
                        visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPass = !showPass }) {
                                Icon(if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = "Toggle passphrase visibility")
                            }
                        },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = confirmPass,
                        onValueChange = { confirmPass = it },
                        label = { Text("Confirm passphrase") },
                        isError = mismatch,
                        supportingText = if (mismatch) { { Text("Passphrases do not match") } } else null,
                        visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pass.length >= 8 && pass == confirmPass,
                    onClick = {
                        val uriStr = pendingBackupUri
                        viewModel.pendingBackupUri.value = null
                        if (!uriStr.isNullOrBlank()) {
                            viewModel.exportBackupToUri(context, Uri.parse(uriStr), pass)
                        }
                    }
                ) { Text("Encrypt & Save") }
            },
            dismissButton = {
                TextButton(onClick = {
                    viewModel.pendingBackupUri.value = null
                }) { Text("Cancel") }
            }
        )
    }

    if (pendingRestoreBytes != null) {
        var pass by remember { mutableStateOf("") }
        var showPass by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { viewModel.pendingRestoreBytes.value = null },
            title = { Text("Decrypt & Restore Backup") },
            text = {
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("Backup passphrase") },
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPass = !showPass }) {
                            Icon(if (showPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = "Toggle passphrase visibility")
                        }
                    },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    enabled = pass.isNotBlank(),
                    onClick = {
                        val bytes = pendingRestoreBytes
                        viewModel.pendingRestoreBytes.value = null
                        if (bytes != null) viewModel.restoreEncryptedBackup(bytes, pass)
                    }
                ) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.pendingRestoreBytes.value = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SettingsSection(
    title: String,
    initiallyExpanded: Boolean = true,
    content: @Composable () -> Unit
) {
    var expanded by rememberSaveable(title) { mutableStateOf(initiallyExpanded) }
    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun EditSummaryRow(
    title: String,
    summary: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
