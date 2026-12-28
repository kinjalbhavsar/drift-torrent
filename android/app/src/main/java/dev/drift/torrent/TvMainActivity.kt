package dev.drift.torrent

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import androidx.tv.material3.Button as TvButton
import androidx.tv.material3.MaterialTheme as TvTheme
import androidx.tv.material3.Text as TvText
import dev.drift.torrent.platform.BiometricLockHelper
import dev.drift.torrent.ui.theme.DriftTheme
import dev.drift.torrent.ui.tv.DriftTvApp
import dev.drift.torrent.ui.tv.DriftTvColors
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class TvMainActivity : AppCompatActivity() {
    private val app by lazy { application as DriftApplication }
    private val viewModel: DriftViewModel by viewModels { app.viewModelFactory() }

    private var lockStateLoaded by mutableStateOf(false)
    private var lockedState by mutableStateOf(false)
    private var lockError by mutableStateOf<String?>(null)
    private var promptInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (app.shouldApplySecureScreenSync()) {
            applySecureFlag(true)
        }
        app.engineRepo.ensureStarted()

        lifecycleScope.launch {
            val s = app.settingsRepo.settings.first()
            applyLocale(s.appLanguageTag)
            app.updateSecureScreenCache(s.secureScreen, s.biometricLock)
            applySecureFlag(s.secureScreen || s.biometricLock)
            app.checkAndEnforceRelockSync()
            if (s.biometricLock && !app.isUnlocked.value) {
                lockedState = true
                lockStateLoaded = true
                promptUnlock()
            } else {
                app.markUnlocked()
                lockedState = false
                lockStateLoaded = true
            }
        }
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(app.isUnlocked, app.biometricLockEnabled) { isOpen, lockEnabled ->
                lockEnabled && !isOpen
            }.collect { shouldLock ->
                lockedState = shouldLock
            }
        }
        lifecycleScope.launch {
            app.settingsRepo.settings.collect { s ->
                app.updateSecureScreenCache(s.secureScreen, s.biometricLock)
                applySecureFlag(s.secureScreen || s.biometricLock)
            }
        }

        setContent {
            DriftTheme(themeMode = dev.drift.torrent.data.prefs.ThemeMode.DARK, dynamicColor = false, amoledBlack = true) {
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                    if (lockStateLoaded) {
                        DriftTvApp(viewModel = viewModel)
                    }
                    if (!lockStateLoaded) {
                        Surface(Modifier.fillMaxSize(), color = Color(0xFF0A0D12)) { }
                    } else if (lockedState) {
                        TvTheme(colorScheme = DriftTvColors) {
                            Surface(Modifier.fillMaxSize(), color = Color(0xFF0A0D12)) {
                                val unlockFocus = remember { FocusRequester() }
                                LaunchedEffect(Unit) { runCatching { unlockFocus.requestFocus() } }
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .padding(48.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    TvText(stringResource(R.string.biometric_locked_message), color = Color(0xFFE6ECF4))
                                    lockError?.let {
                                        Spacer(Modifier.height(8.dp))
                                        TvText(it, color = Color(0xFFFF8A80))
                                    }
                                    Spacer(Modifier.height(16.dp))
                                    TvButton(
                                        onClick = { promptUnlock() },
                                        modifier = Modifier.focusRequester(unlockFocus)
                                    ) {
                                        TvText(stringResource(R.string.biometric_unlock_button))
                                    }
                                }
                            }
                        }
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
            app.onActivityStoppedNonConfig()
        }
        super.onStop()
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
            },
            onError = {
                promptInFlight = false
                lockError = it
            }
        )
    }
}
