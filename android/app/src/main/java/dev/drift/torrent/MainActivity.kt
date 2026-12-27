package dev.drift.torrent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import dev.drift.torrent.data.prefs.AppSettings
import dev.drift.torrent.platform.BiometricLockHelper
import dev.drift.torrent.ui.screens.DriftApp
import dev.drift.torrent.ui.theme.DriftTheme
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Primary phone / foldable / tablet activity.
 * Extends [FragmentActivity] as required by AndroidX [BiometricPrompt].
 */
class MainActivity : FragmentActivity() {
    private lateinit var viewModel: DriftViewModel
    private var isLocked by mutableStateOf(false)
    private var incomingMagnet by mutableStateOf<String?>(null)
    private var incomingTorrentBytes by mutableStateOf<ByteArray?>(null)

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Transfer notifications stay best-effort if denied. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val app = application as DriftApplication
        viewModel = app.createViewModel()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        lifecycleScope.launch {
            app.settingsRepo.settings.collect { settings ->
                if (settings.secureScreen) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }

        lifecycleScope.launch {
            val initial = app.settingsRepo.settings.first()
            if (initial.biometricLock && BiometricLockHelper.canAuthenticate(this@MainActivity)) {
                isLocked = true
                promptUnlock()
            }
        }

        handleIntent(intent)

        setContent {
            val state by viewModel.uiState.collectAsState()
            val settings: AppSettings = state.settings
            DriftTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor,
                amoledBlack = settings.amoledBlack
            ) {
                DriftApp(
                    viewModel = viewModel,
                    isLocked = isLocked,
                    onRequestUnlock = { promptUnlock() },
                    incomingMagnet = incomingMagnet,
                    incomingTorrentBytes = incomingTorrentBytes,
                    onClearIncoming = {
                        incomingMagnet = null
                        incomingTorrentBytes = null
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        (application as DriftApplication).engineRepo.setForeground(true)
    }

    override fun onStop() {
        (application as DriftApplication).engineRepo.setForeground(false)
        super.onStop()
    }

    private fun promptUnlock() {
        if (!BiometricLockHelper.canAuthenticate(this)) {
            isLocked = false
            return
        }
        BiometricLockHelper.authenticate(
            activity = this,
            onSuccess = { isLocked = false },
            onError = { /* Stay locked until user retries or authenticates. */ }
        )
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (data.scheme == "magnet") {
                    incomingMagnet = data.toString()
                } else {
                    runCatching {
                        contentResolver.openInputStream(data)?.use { it.readBytes() }
                    }.getOrNull()?.let { incomingTorrentBytes = it }
                }
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                val magnetLine = text.lines().firstOrNull { it.trim().startsWith("magnet:") }?.trim()
                if (!magnetLine.isNullOrBlank()) {
                    incomingMagnet = magnetLine
                }
            }
        }
    }
}
