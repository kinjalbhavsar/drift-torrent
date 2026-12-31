package dev.drift.torrent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dev.drift.torrent.data.prefs.ThemeMode
import dev.drift.torrent.platform.BiometricLockHelper
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.screens.DriftApp
import dev.drift.torrent.ui.theme.DriftTheme
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private val app by lazy { application as DriftApplication }
    private val viewModel: DriftViewModel by viewModels { app.viewModelFactory() }

    private var lockStateLoaded by mutableStateOf(false)
    private var lockedState by mutableStateOf(false)
    private var unlocked by mutableStateOf(false)
    private var lockError by mutableStateOf<String?>(null)
    private var promptInFlight = false
    private var isFreshLaunch = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        if (app.shouldApplySecureScreenSync()) {
            applySecureFlag(true)
        }
        app.engineRepo.ensureStarted()

        // Fail-closed: hold any incoming intent in ViewModel until lock status is verified & unlocked.
        isFreshLaunch = savedInstanceState == null &&
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
        if (isFreshLaunch) {
            viewModel.setPendingIntent(intent)
        }

        lifecycleScope.launch {
            val s = app.settingsRepo.settings.first()
            applyLocale(s.appLanguageTag)
            app.updateSecureScreenCache(s.secureScreen, s.biometricLock)
            applySecureFlag(s.secureScreen || s.biometricLock)
            app.checkAndEnforceRelockSync()
            if (s.biometricLock && !app.isUnlocked.value) {
                lockedState = true
                unlocked = false
                lockStateLoaded = true
                promptUnlock()
            } else {
                app.markUnlocked()
                lockedState = false
                unlocked = true
                lockStateLoaded = true
                consumePendingIntent()
            }
        }

        lifecycleScope.launch {
            combine(app.isUnlocked, app.biometricLockEnabled) { isOpen, lockEnabled ->
                lockEnabled && !isOpen
            }.collect { shouldLock ->
                lockedState = shouldLock
                unlocked = !shouldLock
            }
        }

        lifecycleScope.launch {
            app.settingsRepo.settings.collect { s ->
                app.updateSecureScreenCache(s.secureScreen, s.biometricLock)
                applySecureFlag(s.secureScreen || s.biometricLock)
            }
        }

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val settings = uiState.settings
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }
            var notifRequested by rememberSaveable { mutableStateOf(false) }
            val hasTorrents = uiState.snapshot.torrents.isNotEmpty()

            DisposableEffect(darkTheme) {
                val barStyle = if (darkTheme) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    )
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
                onDispose { }
            }

            LaunchedEffect(unlocked, lockedState, lockStateLoaded) {
                if (unlocked && !lockedState && lockStateLoaded) {
                    consumePendingIntent()
                    viewModel.consumePendingPickerAction(this@MainActivity)
                }
            }

            LaunchedEffect(hasTorrents, unlocked, lockedState, lockStateLoaded) {
                if (!notifRequested && lockStateLoaded && !lockedState && unlocked && hasTorrents &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifRequested = true
                    runCatching { notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                }
            }

            DriftTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor,
                amoledBlack = settings.amoledBlack
            ) {
                when {
                    !lockStateLoaded -> {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = MaterialTheme.colorScheme.background
                        ) { }
                    }
                    lockedState -> {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = MaterialTheme.colorScheme.background
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    Icons.Rounded.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    stringResource(R.string.biometric_locked_message),
                                    style = MaterialTheme.typography.titleLarge
                                )
                                lockError?.let { err ->
                                    Spacer(Modifier.height(8.dp))
                                    Text(err, color = MaterialTheme.colorScheme.error)
                                }
                                Spacer(Modifier.height(16.dp))
                                Button(onClick = { promptUnlock() }) {
                                    Text(stringResource(R.string.biometric_unlock_button))
                                }
                            }
                        }
                    }
                    else -> {
                        DriftApp(viewModel = viewModel)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.onActivityStarted()
        if (app.isLockedNow()) {
            lockedState = true
            unlocked = false
        }
        if (lockStateLoaded && lockedState) {
            promptUnlock()
        }
    }

    override fun onResume() {
        super.onResume()
        app.clearRelockSuppression()
    }

    override fun onStop() {
        if (isChangingConfigurations) {
            app.onActivityStoppedConfigChange()
        } else {
            viewModel.clearPendingPickerAction()
            app.onActivityStoppedNonConfig()
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        app.checkAndEnforceRelockSync()
        if (app.isLockedNow()) {
            lockedState = true
            unlocked = false
        }
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        setIntent(intent)
        viewModel.setPendingIntent(intent)
        if (unlocked && !lockedState && lockStateLoaded) {
            consumePendingIntent()
        }
    }

    private fun applySecureFlag(secure: Boolean) {
        if (secure) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun applyLocale(tag: String) {
        val target = if (tag.isBlank()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
        val current = AppCompatDelegate.getApplicationLocales()
        if (current.toLanguageTags() != target.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(target)
        }
    }

    private fun promptUnlock() {
        if (promptInFlight) return
        promptInFlight = true
        lockError = null
        BiometricLockHelper.authenticate(
            activity = this,
            onSuccess = {
                promptInFlight = false
                app.markUnlocked()
                lockedState = false
                unlocked = true
                consumePendingIntent()
                viewModel.consumePendingPickerAction(this@MainActivity)
            },
            onError = { err ->
                promptInFlight = false
                lockError = err
                if (viewModel.clearPendingPickerAction()) {
                    viewModel.showPendingUnlockNotice("Unlock cancelled — please pick again")
                }
            }
        )
    }

    private fun isDisallowedExternalUri(uri: Uri): Boolean {
        val selfAuthority = "${packageName}.fileprovider"
        val cleanAuthority = uri.authority?.substringAfterLast('@')
        if (uri.scheme.equals("content", ignoreCase = true) &&
            cleanAuthority.equals(selfAuthority, ignoreCase = true)
        ) {
            return true
        }
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: return true
            val targetCanon = runCatching { java.io.File(path).canonicalPath }.getOrNull() ?: return true
            val dataCanon = runCatching { dataDir.canonicalPath }.getOrNull() ?: return true
            if (targetCanon == dataCanon || targetCanon.startsWith("$dataCanon/")) {
                return true
            }
        }
        return false
    }

    private val intentLoadGen = java.util.concurrent.atomic.AtomicLong(0L)
    private var intentLoadJob: kotlinx.coroutines.Job? = null

    private fun consumePendingIntent() {
        val intent = viewModel.takePendingIntent() ?: return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val action = intent.action ?: return
        when (action) {
            Intent.ACTION_VIEW -> {
                val uri: Uri = intent.data ?: return
                intentLoadJob?.cancel()
                val myGen = intentLoadGen.incrementAndGet()
                if (uri.scheme.equals("magnet", ignoreCase = true)) {
                    viewModel.inspectMagnet(uri.toString())
                } else {
                    if (isDisallowedExternalUri(uri)) {
                        viewModel.showMessage("Blocked unsupported internal URI")
                        return
                    }
                    // Read .torrent URI off main thread with strict 16 MB cap and interruptible 10s timeout.
                    intentLoadJob = lifecycleScope.launch {
                        val cancelSignal = android.os.CancellationSignal()
                        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
                        val streamRef = java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>(null)
                        val readJob = lifecycleScope.async(Dispatchers.IO) {
                            runCatching {
                                val afd = try {
                                    contentResolver.openAssetFileDescriptor(uri, "r", cancelSignal)
                                } catch (_: android.os.OperationCanceledException) {
                                    return@runCatching null
                                } catch (_: Throwable) {
                                    null
                                }
                                if (timedOut.get()) {
                                    runCatching { afd?.close() }
                                    return@runCatching null
                                }
                                if (afd != null) {
                                    afd.use { descriptor ->
                                        val input = descriptor.createInputStream()
                                        streamRef.set(input)
                                        if (timedOut.get()) {
                                            runCatching { streamRef.getAndSet(null)?.close() }
                                            return@runCatching null
                                        }
                                        input.use {
                                            StorageHelper.readBounded(it, 16L * 1024L * 1024L)
                                        }
                                    }
                                } else {
                                    if (timedOut.get()) return@runCatching null
                                    val input = contentResolver.openInputStream(uri) ?: return@runCatching null
                                    streamRef.set(input)
                                    if (timedOut.get()) {
                                        runCatching { streamRef.getAndSet(null)?.close() }
                                        return@runCatching null
                                    }
                                    input.use {
                                        StorageHelper.readBounded(it, 16L * 1024L * 1024L)
                                    }
                                }
                            }.getOrNull()
                        }
                        val bytes = try {
                            kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                                readJob.await()
                            }
                        } finally {
                            timedOut.set(true)
                            readJob.cancel()
                            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                                runCatching { cancelSignal.cancel() }
                                runCatching { streamRef.getAndSet(null)?.close() }
                            }
                        }
                        if (intentLoadGen.get() != myGen) return@launch
                        if (bytes != null && bytes.isNotEmpty()) {
                            viewModel.inspectTorrentBytes(bytes)
                        } else {
                            viewModel.showMessage("Could not read .torrent file")
                        }
                    }
                }
            }
            Intent.ACTION_SEND -> {
                intentLoadJob?.cancel()
                intentLoadGen.incrementAndGet()
                val txt = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                val match = Regex("""magnet:\?[^\s]+""", RegexOption.IGNORE_CASE).find(txt)?.value
                if (match != null) {
                    viewModel.inspectMagnet(match)
                } else {
                    viewModel.showMessage(getString(R.string.no_magnet_found_in_shared_text))
                }
            }
        }
    }
}
