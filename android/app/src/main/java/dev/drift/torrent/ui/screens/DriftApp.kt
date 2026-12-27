package dev.drift.torrent.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.RssFeed
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.drift.torrent.ui.viewmodel.DriftViewModel

enum class DriftTab(val label: String, val icon: ImageVector) {
    TRANSFERS("Transfers", Icons.Rounded.Downloading),
    FEEDS("Feeds", Icons.Rounded.RssFeed),
    REMOTE("Remote", Icons.Rounded.Public),
    SETTINGS("Settings", Icons.Rounded.Settings)
}

@Composable
fun DriftApp(
    viewModel: DriftViewModel,
    isLocked: Boolean,
    onRequestUnlock: () -> Unit,
    incomingMagnet: String?,
    incomingTorrentBytes: ByteArray?,
    onClearIncoming: () -> Unit
) {
    var currentTab by remember { mutableStateOf(DriftTab.TRANSFERS) }
    var detailHash by remember { mutableStateOf<String?>(null) }
    var showCreateScreen by remember { mutableStateOf(false) }
    var showAddSheet by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LaunchedEffect(incomingMagnet, incomingTorrentBytes) {
        if (!incomingMagnet.isNullOrBlank() || incomingTorrentBytes != null) {
            showAddSheet = true
        }
    }

    if (isLocked) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Drift is locked", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 16.dp))
                Text(
                    "Authenticate to view active transfers",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
                Button(onClick = onRequestUnlock, modifier = Modifier.padding(top = 12.dp)) {
                    Text("Unlock")
                }
            }
        }
        return
    }

    if (showCreateScreen) {
        CreateTorrentScreen(viewModel = viewModel, onBack = { showCreateScreen = false })
        return
    }

    detailHash?.let { hash ->
        TorrentDetailScreen(
            infoHash = hash,
            viewModel = viewModel,
            onBack = { detailHash = null }
        )
        return
    }

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            DriftTab.entries.forEach { tab ->
                item(
                    selected = currentTab == tab,
                    onClick = { currentTab = tab },
                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                    label = { Text(tab.label) }
                )
            }
        }
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                when (currentTab) {
                    DriftTab.TRANSFERS -> TransfersScreen(
                        viewModel = viewModel,
                        onOpenDetail = { detailHash = it },
                        onOpenAddSheet = { showAddSheet = true },
                        onOpenCreateScreen = { showCreateScreen = true },
                        onJumpToSecurity = { currentTab = DriftTab.SETTINGS }
                    )
                    DriftTab.FEEDS -> FeedsScreen(viewModel)
                    DriftTab.REMOTE -> WebUiScreen(viewModel)
                    DriftTab.SETTINGS -> SettingsScreen(viewModel)
                }
            }
        }
    }

    if (showAddSheet) {
        AddTorrentSheet(
            viewModel = viewModel,
            initialMagnet = incomingMagnet,
            initialTorrentBytes = incomingTorrentBytes,
            onDismiss = {
                showAddSheet = false
                onClearIncoming()
            }
        )
    }
}
