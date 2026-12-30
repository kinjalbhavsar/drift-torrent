package dev.drift.torrent.ui.screens

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.RssFeed
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.R
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import dev.drift.torrent.ui.viewmodel.IncomingAddRequest

enum class DriftTab(@StringRes val labelRes: Int, val icon: ImageVector) {
    TRANSFERS(R.string.tab_transfers, Icons.Rounded.Downloading),
    SEARCH(R.string.tab_search, Icons.Rounded.Search),
    FEEDS(R.string.tab_feeds, Icons.Rounded.RssFeed),
    REMOTE(R.string.tab_remote, Icons.Rounded.Public),
    SETTINGS(R.string.tab_settings, Icons.Rounded.Settings)
}

private enum class DriftRootRoute {
    MAIN, DETAIL, CREATE, EVENT_LOG
}

@Composable
fun DriftApp(viewModel: DriftViewModel) {
    val currentTabOrdinal by viewModel.currentTabOrdinal.collectAsStateWithLifecycle()
    val currentTab = DriftTab.entries.getOrElse(currentTabOrdinal) { DriftTab.TRANSFERS }
    var savedDetailHash by rememberSaveable { mutableStateOf<String?>(null) }
    val detailFullScreen by viewModel.detailFullScreen.collectAsStateWithLifecycle()
    val showCreateScreen by viewModel.showCreateScreen.collectAsStateWithLifecycle()
    val showEventLogScreen by viewModel.showEventLogScreen.collectAsStateWithLifecycle()
    val showAddSheet by viewModel.showAddSheet.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val incomingAdd by viewModel.incomingAddRequest.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var restored by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (uiState.selectedHash == null && savedDetailHash != null) {
            viewModel.selectTorrent(savedDetailHash)
        }
        restored = true
    }

    LaunchedEffect(uiState.selectedHash, restored) {
        if (restored) {
            savedDetailHash = uiState.selectedHash
            if (uiState.selectedHash == null) {
                viewModel.detailFullScreen.value = false
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val pendingUnlockNotice by viewModel.pendingUnlockNotice.collectAsStateWithLifecycle()
    LaunchedEffect(pendingUnlockNotice) {
        if (pendingUnlockNotice != null) {
            viewModel.consumePendingUnlockNotice()?.let { msg ->
                snackbarHostState.showSnackbar(msg)
            }
        }
    }

    LaunchedEffect(incomingAdd) {
        if (incomingAdd != null) {
            viewModel.showAddSheet.value = true
        }
    }

    // Sub-screen navigation with root SnackbarHost preserved across every route.
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding().imePadding()
            )
        }
    ) { outerPadding ->
        BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(outerPadding)) {
            val isWide = maxWidth >= 840.dp
            val activeDetailHash = uiState.selectedHash ?: savedDetailHash
            val route = when {
                showCreateScreen -> DriftRootRoute.CREATE
                showEventLogScreen -> DriftRootRoute.EVENT_LOG
                detailFullScreen && !isWide && activeDetailHash != null -> DriftRootRoute.DETAIL
                else -> DriftRootRoute.MAIN
            }

            AnimatedContent(
                targetState = route,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                label = "root_route"
            ) { targetRoute ->
                when (targetRoute) {
                    DriftRootRoute.CREATE -> {
                        BackHandler { viewModel.showCreateScreen.value = false }
                        CreateTorrentScreen(viewModel = viewModel, onBack = { viewModel.showCreateScreen.value = false })
                    }
                    DriftRootRoute.EVENT_LOG -> {
                        BackHandler { viewModel.showEventLogScreen.value = false }
                        EventLogScreen(viewModel = viewModel, onBack = { viewModel.showEventLogScreen.value = false })
                    }
                    DriftRootRoute.DETAIL -> {
                        val hash = activeDetailHash.orEmpty()
                        BackHandler {
                            viewModel.detailFullScreen.value = false
                            savedDetailHash = null
                            viewModel.selectTorrent(null)
                        }
                        TorrentDetailScreen(
                            infoHash = hash,
                            viewModel = viewModel,
                            onBack = {
                                viewModel.detailFullScreen.value = false
                                savedDetailHash = null
                                viewModel.selectTorrent(null)
                            }
                        )
                    }
                    DriftRootRoute.MAIN -> {
                        val tabLabels = DriftTab.entries.associateWith { stringResource(it.labelRes) }
                        NavigationSuiteScaffold(
                            navigationSuiteItems = {
                                DriftTab.entries.forEach { tab ->
                                    val label = tabLabels.getValue(tab)
                                    item(
                                        selected = currentTab == tab,
                                        onClick = { viewModel.currentTabOrdinal.value = tab.ordinal },
                                        icon = { Icon(tab.icon, contentDescription = label) },
                                        label = { Text(label) }
                                    )
                                }
                            }
                        ) {
                            AnimatedContent(
                                targetState = currentTab,
                                transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                                label = "main_tab"
                            ) { tab ->
                                when (tab) {
                                    DriftTab.TRANSFERS -> TransfersScreen(
                                        viewModel = viewModel,
                                        twoPane = isWide,
                                        onOpenDetail = { hash ->
                                            savedDetailHash = hash
                                            viewModel.selectTorrent(hash)
                                            viewModel.detailFullScreen.value = !isWide
                                        },
                                        onOpenAddSheet = { viewModel.showAddSheet.value = true },
                                        onOpenCreateScreen = { viewModel.showCreateScreen.value = true },
                                        onJumpToSecurity = { viewModel.currentTabOrdinal.value = DriftTab.SETTINGS.ordinal }
                                    )
                                    DriftTab.SEARCH -> SearchScreen(viewModel)
                                    DriftTab.FEEDS -> FeedsScreen(viewModel)
                                    DriftTab.REMOTE -> WebUiScreen(viewModel)
                                    DriftTab.SETTINGS -> SettingsScreen(
                                        viewModel = viewModel,
                                        onOpenEventLog = { viewModel.showEventLogScreen.value = true }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddSheet) {
        val magnet = (incomingAdd as? IncomingAddRequest.Magnet)?.uri
        val bytes = (incomingAdd as? IncomingAddRequest.TorrentBytes)?.bytes
        AddTorrentSheet(
            viewModel = viewModel,
            initialMagnet = magnet,
            initialTorrentBytes = bytes,
            onDismiss = {
                viewModel.showAddSheet.value = false
                viewModel.consumeIncomingAdd()
                viewModel.resetAddTorrentDraft()
            }
        )
    }
}
