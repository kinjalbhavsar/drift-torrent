package dev.drift.torrent

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import dev.drift.torrent.platform.BiometricLockHelper
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.theme.DriftTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Built-in Media3 ExoPlayer activity supporting streaming HTTP Range URLs, subtitle side-loading,
 * seek-aware buffering overlay, audio/subtitle track picker, FLAG_SECURE, biometric lock, and PiP.
 */
class MediaPlayerActivity : AppCompatActivity() {
    private var player: ExoPlayer? = null
    private var currentStreamUrl: String = ""
    private var currentFileIndex: Int = -1
    private var loadedStreamKey: String = ""
    private var currentTitle by mutableStateOf("")
    private var currentInfoHash by mutableStateOf("")
    private var subtitleUriState by mutableStateOf<Uri?>(null)
    private var appliedSubtitleUri: Uri? = null
    private var inPipMode by mutableStateOf(false)
    private var launchingSubtitlePicker = false
    private var lockStateLoaded by mutableStateOf(false)
    private var lockedState by mutableStateOf(false)
    private var lockError by mutableStateOf<String?>(null)
    private var promptInFlight = false
    private var playerViewRef: java.lang.ref.WeakReference<PlayerView>? = null

    private val subtitlePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        launchingSubtitlePicker = false
        if (uri != null) {
            subtitleUriState = uri
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as DriftApplication
        if (app.shouldApplySecureScreenSync()) {
            applySecureFlag(true)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applySystemBars(hidden = true)

        readIntentTarget(intent)
        app.engineRepo.ensureStarted()

        if (currentInfoHash.isBlank() || currentFileIndex < 0) {
            finish()
            return
        }

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val exo = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { player = it }

        lifecycleScope.launch {
            val s = app.settingsRepo.settings.first()
            app.updateSecureScreenCache(s.secureScreen, s.biometricLock)
            applySecureFlag(s.secureScreen || s.biometricLock)
            if (s.biometricLock && !app.isUnlocked.value) {
                lockedState = true
                lockStateLoaded = true
                promptUnlock(app)
            } else {
                lockedState = false
                lockStateLoaded = true
                ensureCurrentMediaLoaded(app, exo, subtitleUriState)
            }
        }
        lifecycleScope.launch {
            app.settingsRepo.settings.collect { s ->
                app.updateSecureScreenCache(s.secureScreen, s.biometricLock)
                applySecureFlag(s.secureScreen || s.biometricLock)
            }
        }
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(app.isUnlocked, app.biometricLockEnabled) { isOpen, lockEnabled ->
                lockEnabled && !isOpen
            }.collect { shouldLock ->
                lockedState = shouldLock
                if (shouldLock) {
                    exo.playWhenReady = false
                    dismissPlayerControllerNow()
                }
            }
        }

        setContent {
            var isBuffering by remember { mutableStateOf(true) }
            var pieceProgressText by remember { mutableStateOf("") }
            var controlsVisible by remember { mutableStateOf(true) }

            DisposableEffect(exo) {
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        isBuffering = playbackState == Player.STATE_BUFFERING
                    }
                }
                exo.addListener(listener)
                onDispose { exo.removeListener(listener) }
            }

            LaunchedEffect(lockedState) {
                if (lockedState) {
                    dismissPlayerControllerNow()
                }
            }

            LaunchedEffect(subtitleUriState, lockedState, lockStateLoaded) {
                val sub = subtitleUriState
                if (lockStateLoaded && !lockedState && sub != null && sub != appliedSubtitleUri && currentStreamUrl.isNotBlank()) {
                    val pos = exo.currentPosition
                    if (loadMedia(exo, currentStreamUrl, currentTarget(), sub, pos)) {
                        appliedSubtitleUri = sub
                    }
                }
            }

            LaunchedEffect(currentInfoHash) {
                if (currentInfoHash.isNotBlank()) {
                    while (true) {
                        val t = app.engineRepo.snapshot.value.torrents.find { it.infoHash == currentInfoHash }
                        if (t != null) {
                            pieceProgressText = "${(t.progress * 100).toInt()}% buffered · ↓ ${StorageHelper.formatSpeed(t.downloadSpeedBps)}"
                        }
                        delay(1_000L)
                    }
                }
            }

            DriftTheme(themeMode = dev.drift.torrent.data.prefs.ThemeMode.DARK, dynamicColor = false, amoledBlack = true) {
                when {
                    !lockStateLoaded -> {
                        Surface(Modifier.fillMaxSize(), color = Color.Black) { }
                    }
                    lockedState -> {
                        Surface(Modifier.fillMaxSize(), color = Color.Black) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    stringResource(R.string.biometric_locked_message),
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleLarge
                                )
                                lockError?.let {
                                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                                }
                                Button(
                                    onClick = { promptUnlock(app) },
                                    modifier = Modifier.padding(top = 16.dp)
                                ) {
                                    Text(stringResource(R.string.biometric_unlock_button))
                                }
                            }
                        }
                    }
                    else -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black)
                        ) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    PlayerView(ctx).apply {
                                        playerViewRef = java.lang.ref.WeakReference(this)
                                        layoutParams = FrameLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT
                                        )
                                        useController = true
                                        setShowSubtitleButton(true)
                                        setControllerVisibilityListener(
                                            PlayerView.ControllerVisibilityListener { visibility ->
                                                controlsVisible = visibility == View.VISIBLE
                                            }
                                        )
                                        this.player = exo
                                    }
                                },
                                update = { view ->
                                    view.useController = !inPipMode
                                    view.player = exo
                                }
                            )

                            AnimatedVisibility(
                                visible = !inPipMode && controlsVisible,
                                enter = fadeIn(),
                                exit = fadeOut(),
                                modifier = Modifier.align(Alignment.TopCenter)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            Brush.verticalGradient(
                                                listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
                                            )
                                        )
                                        .statusBarsPadding()
                                        .padding(horizontal = 8.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(onClick = { finish() }) {
                                        Icon(
                                            Icons.AutoMirrored.Rounded.ArrowBack,
                                            contentDescription = stringResource(R.string.action_back),
                                            tint = Color.White
                                        )
                                    }
                                    Text(
                                        currentTitle,
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                                    )
                                    IconButton(onClick = {
                                        launchingSubtitlePicker = true
                                        app.suppressRelockForExternalPicker()
                                        runCatching {
                                            subtitlePicker.launch(arrayOf("text/*", "application/x-subrip", "application/octet-stream"))
                                        }.onFailure {
                                            launchingSubtitlePicker = false
                                            app.clearRelockSuppression()
                                            Toast.makeText(
                                                this@MediaPlayerActivity,
                                                getString(R.string.no_file_picker_available),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }) {
                                        Icon(
                                            Icons.Rounded.Subtitles,
                                            contentDescription = stringResource(R.string.player_load_subtitles),
                                            tint = Color.White
                                        )
                                    }
                                    IconButton(onClick = { enterPip() }) {
                                        Icon(
                                            Icons.Rounded.PictureInPictureAlt,
                                            contentDescription = stringResource(R.string.player_pip),
                                            tint = Color.White
                                        )
                                    }
                                }
                            }

                            if (isBuffering) {
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .background(Color.Black.copy(alpha = 0.65f))
                                        .padding(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    CircularProgressIndicator(color = Color.White)
                                    if (pieceProgressText.isNotBlank()) {
                                        Text(
                                            pieceProgressText,
                                            color = Color.White,
                                            modifier = Modifier.padding(top = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private data class StreamTarget(
        val infoHash: String,
        val fileIndex: Int,
        val title: String
    ) {
        val key: String get() = "$infoHash:$fileIndex"
    }

    private fun readIntentTarget(intent: Intent) {
        currentInfoHash = intent.getStringExtra(EXTRA_INFO_HASH).orEmpty()
        currentFileIndex = intent.getIntExtra(EXTRA_FILE_INDEX, -1)
        currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Drift Player" }
    }

    private fun currentTarget(): StreamTarget =
        StreamTarget(currentInfoHash, currentFileIndex, currentTitle)

    private fun targetKey(): String = currentTarget().key

    private suspend fun ensureCurrentMediaLoaded(app: DriftApplication, exo: ExoPlayer, subtitleUri: Uri?) {
        val target = currentTarget()
        if (target.infoHash.isBlank() || target.fileIndex < 0) return
        if (loadedStreamKey == target.key && exo.mediaItemCount > 0) {
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
                !lockedState && currentTarget() == target && player === exo
            ) {
                exo.playWhenReady = true
            }
            return
        }
        val url = withContext(Dispatchers.IO) {
            runCatching {
                app.engineRepo.awaitReady()?.streamUrl(target.infoHash, target.fileIndex)
            }.getOrNull()
        }
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ||
            lockedState || app.isLockedNow() || currentTarget() != target || player !== exo
        ) {
            return
        }
        if (url.isNullOrBlank()) {
            Toast.makeText(this, "Stream unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        currentStreamUrl = url
        if (loadMedia(exo, url, target, subtitleUri, 0L)) {
            loadedStreamKey = target.key
            appliedSubtitleUri = subtitleUri
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun dismissPlayerControllerNow() {
        val pv = playerViewRef?.get() ?: return
        pv.findViewById<androidx.media3.ui.PlayerControlView>(
            androidx.media3.ui.R.id.exo_controller
        )?.let { controller ->
            runCatching {
                val field = androidx.media3.ui.PlayerControlView::class.java
                    .getDeclaredField("settingsWindow")
                field.isAccessible = true
                (field.get(controller) as? android.widget.PopupWindow)?.dismiss()
            }
            controller.hideImmediately()
        }
        pv.hideController()
        pv.useController = false
        pv.clearFocus()
    }

    override fun onStart() {
        super.onStart()
        val app = application as DriftApplication
        app.onActivityStarted()
        if (app.isLockedNow()) {
            lockedState = true
            player?.playWhenReady = false
            dismissPlayerControllerNow()
        }
        if (lockStateLoaded && lockedState) {
            promptUnlock(app)
        } else if (lockStateLoaded && !lockedState) {
            player?.let { exo ->
                lifecycleScope.launch {
                    ensureCurrentMediaLoaded(app, exo, subtitleUriState)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val app = application as DriftApplication
        app.checkAndEnforceRelockSync()
        if (app.isLockedNow()) {
            lockedState = true
            player?.playWhenReady = false
            dismissPlayerControllerNow()
        }
        setIntent(intent)
        val prevKey = targetKey()
        readIntentTarget(intent)
        if (currentInfoHash.isBlank() || currentFileIndex < 0) return
        if (targetKey() != prevKey) {
            currentStreamUrl = ""
            subtitleUriState = null
            appliedSubtitleUri = null
        }
        if (lockStateLoaded && !lockedState) {
            player?.let { exo ->
                lifecycleScope.launch {
                    ensureCurrentMediaLoaded(app, exo, subtitleUriState)
                }
            }
        }
    }

    private fun applySystemBars(hidden: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hidden) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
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

    private fun promptUnlock(app: DriftApplication) {
        if (promptInFlight) return
        promptInFlight = true
        lockError = null
        BiometricLockHelper.authenticate(
            activity = this,
            onSuccess = {
                promptInFlight = false
                app.markUnlocked()
                lockedState = false
                player?.let { exo ->
                    lifecycleScope.launch {
                        ensureCurrentMediaLoaded(app, exo, subtitleUriState)
                    }
                }
            },
            onError = {
                promptInFlight = false
                lockError = it
            }
        )
    }

    private suspend fun loadMedia(
        exo: ExoPlayer,
        url: String,
        target: StreamTarget,
        subtitleUri: Uri?,
        seekMs: Long = 0L
    ): Boolean {
        val builder = MediaItem.Builder().setUri(url)
        if (subtitleUri != null) {
            val (displayName, contentMime) = withContext(Dispatchers.IO) {
                val name = StorageHelper.queryDisplayName(this@MediaPlayerActivity, subtitleUri).orEmpty().lowercase()
                val type = runCatching { contentResolver.getType(subtitleUri) }.getOrNull().orEmpty().lowercase()
                name to type
            }
            val mime = when {
                displayName.endsWith(".vtt") || contentMime == MimeTypes.TEXT_VTT -> MimeTypes.TEXT_VTT
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subCfg = MediaItem.SubtitleConfiguration.Builder(subtitleUri)
                .setMimeType(mime)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(subCfg))
        }
        val app = application as DriftApplication
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ||
            lockedState || app.isLockedNow() || currentTarget() != target || player !== exo
        ) {
            return false
        }
        exo.setMediaItem(builder.build(), seekMs)
        exo.prepare()
        exo.playWhenReady = true
        return true
    }

    private fun enterPip() {
        runCatching {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onResume() {
        super.onResume()
        launchingSubtitlePicker = false
        (application as? DriftApplication)?.clearRelockSuppression()
        if (!inPipMode) applySystemBars(hidden = true)
    }

    override fun onStop() {
        player?.playWhenReady = false
        val app = application as DriftApplication
        if (isChangingConfigurations) {
            app.onActivityStoppedConfigChange()
        } else {
            app.onActivityStoppedNonConfig()
        }
        super.onStop()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode = isInPictureInPictureMode
        applySystemBars(hidden = !isInPictureInPictureMode)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!launchingSubtitlePicker && !lockedState && player?.isPlaying == true) {
            enterPip()
        }
    }

    override fun onDestroy() {
        dismissPlayerControllerNow()
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INFO_HASH = "info_hash"
        const val EXTRA_FILE_INDEX = "file_index"
        const val EXTRA_TITLE = "stream_title"

        fun launch(context: Context, infoHash: String, fileIndex: Int, title: String) {
            val intent = Intent(context, MediaPlayerActivity::class.java).apply {
                putExtra(EXTRA_INFO_HASH, infoHash)
                putExtra(EXTRA_FILE_INDEX, fileIndex)
                putExtra(EXTRA_TITLE, title)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }
}
