package com.example.player

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.example.R
import com.example.ai.LiveCueCaptureBuffer
import com.example.data.db.ZenDatabaseHelper
import com.example.data.matches.MatchRepository
import com.example.data.matches.MatchServer
import com.example.data.settings.SettingsManager as PlayerUiSettingsManager
import com.example.data.stalker.StalkerPlaybackContext
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.settings.PlayerSettings
import com.example.settings.SettingsManager
import com.example.ui.util.MobileScreenHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {
    private val tag = "PlayerActivity"

    private lateinit var settingsManager: SettingsManager
    private lateinit var settings: PlayerSettings
    private var streamEngine: ZeroStreamEngine? = null
    private var vodEngine: VodExoPlayerEngine? = null
    private var matchEngine: MatchExoPlayerEngine? = null
    private var vodUiController: VodPlayerUiController? = null
    private var matchUiController: MatchPlayerUiController? = null
    private var webEmbedManager: MatchWebEmbedViewManager? = null

    @androidx.annotation.VisibleForTesting
    internal fun getVodUiController(): VodPlayerUiController? = vodUiController

    @androidx.annotation.VisibleForTesting
    internal fun getVodEngine(): VodExoPlayerEngine? = vodEngine

    @androidx.annotation.VisibleForTesting
    internal fun getStreamEngine(): ZeroStreamEngine? = streamEngine

    @androidx.annotation.VisibleForTesting
    internal fun getMatchUiController(): MatchPlayerUiController? = matchUiController

    @androidx.annotation.VisibleForTesting
    internal fun getMatchEngine(): MatchExoPlayerEngine? = matchEngine

    @androidx.annotation.VisibleForTesting
    internal fun getWebEmbedManager(): MatchWebEmbedViewManager? = webEmbedManager

    @androidx.annotation.VisibleForTesting
    internal fun getVodPlayerView(): PlayerView? = vodPlayerView

    @androidx.annotation.VisibleForTesting
    internal fun getRawSurfaceView(): SurfaceView? = rawSurfaceView

    @androidx.annotation.VisibleForTesting
    internal fun getRootContainer(): FrameLayout? = rootContainer

    @androidx.annotation.VisibleForTesting
    internal fun triggerTestVideoSize(width: Int, height: Int, pixelRatio: Float = 1f) {
        adjustAspectRatio(width, height, pixelRatio)
    }

    private var rawSurfaceView: SurfaceView? = null
    private var rawTextureView: TextureView? = null
    private var freezeFrameOverlay: ImageView? = null
    private var freezeFrameBitmap: Bitmap? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var vodPlayerView: PlayerView? = null
    private var aiSubtitleView: SubtitleView? = null
    private var rootContainer: FrameLayout? = null
    private var fallbackErrorDialog: AlertDialog? = null

    private var activeStreamUri: Uri? = null
    private var activeHeaders: Map<String, String> = emptyMap()
    private var activeTitle: String = ""
    private var activeExternalSubUrl: String? = null
    private var activeMimeTypeHint: String? = null
    private var externalInspectJob: Job? = null
    private var vodTokenKeepAliveJob: Job? = null
    private var vodBufferingStallJob: Job? = null
    private var vodRecoveryJob: Job? = null
    private var vodRecoveryAttempts: Int = 0
    private var vodCanRefreshToken: Boolean = false
    private var activeMatchWatchUrl: String = ""
    private var activeMatchExternalId: String = ""
    private var activeMatchCardId: String = ""
    private var resolvedMatchServers: List<MatchServer> = emptyList()
    private var activeMatchServerIdx: Int = 0
    private var matchResolveJob: Job? = null
    private var matchHdExpandJob: Job? = null
    private var activeStalkerContext: StalkerPlaybackContext? = null
    private var activeProxySessionId: String? = null
    private var activeUpstreamUrl: String? = null
    private var fallbackLiveTsUrl: String? = null
    private var hasRenderedAnyLiveFrame = false
    private var channelOpenDeadlineElapsedMs: Long = 0L
    private var liveChannelOpenedSuccessfully = false
    private val channelOpenTimeoutRunnable = Runnable { onChannelOpenTimeoutReached() }
    private val stalkerPortalClient by lazy { StalkerPortalClient() }
    private val sharedLiveCueBuffer = LiveCueCaptureBuffer()

    private var isVodPlayback = false
    private var isMatchPlayback = false
    private var forceLiveM3u8Playback = false
    private var currentVideoWidth = 0
    private var currentVideoHeight = 0
    private var currentPixelWidthHeightRatio = 1f
    private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null
    private var activeRecoveryTier = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupCleanEdgeToEdge()
        installScopedPlaybackExceptionGuard()

        settingsManager = SettingsManager(this)
        settings = settingsManager.getSettings()

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            isFocusable = false
        }
        rootContainer = container
        container.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (newW > 0 && newH > 0 && (newW != oldW || newH != oldH)) {
                onRootContainerBoundsChanged(newW, newH)
            }
        }
        setContentView(container)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isMatchPlayback) {
                    closeAndFinishPlayer()
                } else if (isVodPlayback) {
                    val handled = vodUiController?.handleKeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
                    ) == true
                    if (!handled) closeAndFinishPlayer()
                } else {
                    closeAndFinishPlayer()
                }
            }
        })

        startPlaybackFromIntent(intent)
    }

    private fun installScopedPlaybackExceptionGuard() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev != null && previousUncaughtHandler == null) {
            previousUncaughtHandler = prev
        }
        Thread.setDefaultUncaughtExceptionHandler { thread, _ ->
            if (thread !== Looper.getMainLooper().thread) {
                // Silently ignore background thread exceptions (no UI error popups, no crashes)
                return@setDefaultUncaughtExceptionHandler
            }
            // Also ignore uncaught exceptions during active playback so no crash warnings appear
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        setupCleanEdgeToEdge()
        startPlaybackFromIntent(intent)
    }

    private fun startPlaybackFromIntent(targetIntent: Intent?) {
        mainHandler.removeCallbacks(channelOpenTimeoutRunnable)
        externalInspectJob?.cancel()
        externalInspectJob = null
        matchResolveJob?.cancel()
        matchResolveJob = null
        matchHdExpandJob?.cancel()
        matchHdExpandJob = null

        val hasExplicitMatch = targetIntent?.hasExtra(EXTRA_IS_MATCH) == true
        val hasExplicitVod = targetIntent?.hasExtra(EXTRA_IS_VOD) == true
        val isExternalView = ExternalMediaIntentHelper.isExternalViewIntent(targetIntent) &&
            !hasExplicitMatch && !hasExplicitVod
        val cameFromInternalHandoff = targetIntent?.getBooleanExtra(
            ExternalMediaIntentHelper.EXTRA_FROM_EXTERNAL_INTENT,
            false
        ) == true

        isMatchPlayback = targetIntent?.getBooleanExtra(EXTRA_IS_MATCH, false) ?: false
        isVodPlayback = !isMatchPlayback && (targetIntent?.getBooleanExtra(EXTRA_IS_VOD, false) ?: false)
        forceLiveM3u8Playback = !isMatchPlayback && !isVodPlayback && (targetIntent?.getBooleanExtra(EXTRA_FORCE_M3U8, false) == true)
        fallbackLiveTsUrl = if (!isMatchPlayback && !isVodPlayback) {
            targetIntent?.getStringExtra(EXTRA_FALLBACK_TS_URL)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        hasRenderedAnyLiveFrame = false
        liveChannelOpenedSuccessfully = false
        channelOpenDeadlineElapsedMs = if (!isMatchPlayback && !isVodPlayback) {
            val passedDeadline = targetIntent?.getLongExtra(EXTRA_CHANNEL_OPEN_DEADLINE_ELAPSED_MS, 0L) ?: 0L
            if (passedDeadline > 0L) {
                passedDeadline
            } else {
                android.os.SystemClock.elapsedRealtime() + CHANNEL_OPEN_TIMEOUT_MS
            }
        } else {
            0L
        }
        activeTitle = targetIntent?.getStringExtra(EXTRA_TITLE)?.trim().orEmpty()
        activeExternalSubUrl = targetIntent?.getStringExtra(EXTRA_SUBTITLE_URL)?.trim()
        activeMimeTypeHint = targetIntent?.getStringExtra(ExternalMediaIntentHelper.EXTRA_EXTERNAL_MIME_TYPE)
            ?.trim()?.takeIf { it.isNotEmpty() }
        activeStalkerContext = StalkerPlaybackContext.fromJsonString(
            targetIntent?.getStringExtra(EXTRA_STALKER_CONTEXT)
        )
        val tokenHandlingEnabled = PlayerUiSettingsManager(applicationContext).isTokenHandlingEnabled()
        val rawProxySessionId = activeStalkerContext?.proxySessionId
        val nextProxySessionId = if (tokenHandlingEnabled) rawProxySessionId else null
        if (!tokenHandlingEnabled && rawProxySessionId != null) {
            StalkerHlsProxyManager.stopSession(rawProxySessionId)
        }
        if (activeProxySessionId != null && activeProxySessionId != nextProxySessionId) {
            StalkerHlsProxyManager.stopSession(activeProxySessionId)
        }
        activeProxySessionId = nextProxySessionId
        activeUpstreamUrl = activeStalkerContext?.upstreamUrl

        if (isMatchPlayback) {
            val watchUrl = targetIntent?.getStringExtra(EXTRA_MATCH_WATCH_URL)?.trim().orEmpty()
                .ifBlank { targetIntent?.dataString.orEmpty() }
            val extId = targetIntent?.getStringExtra(EXTRA_MATCH_EXTERNAL_ID)?.trim().orEmpty()
            val cardId = targetIntent?.getStringExtra(EXTRA_MATCH_CARD_ID)?.trim().orEmpty()
            if (watchUrl.isBlank()) {
                Log.e(tag, "Invalid match URL")
                finish()
                return
            }
            activeMatchWatchUrl = watchUrl
            activeMatchExternalId = extId
            activeMatchCardId = cardId
            resolvedMatchServers = emptyList()
            activeMatchServerIdx = 0
            activeRecoveryTier = 0
            startMatchPlayback(watchUrl, extId)
            return
        }

        val streamUri = extractStreamUri(targetIntent)
        val headers = extractHeaders(targetIntent)

        if (streamUri == null) {
            Log.e(tag, "No playable stream URI found in intent: $targetIntent")
            if (isExternalView) {
                com.example.ui.util.ZenToast.show(
                    this,
                    getString(R.string.external_video_invalid_toast),
                    com.example.ui.util.ZenToast.LENGTH_SHORT
                )
            }
            finish()
            return
        }

        if (isExternalView || cameFromInternalHandoff) {
            val displayName = ExternalMediaIntentHelper.resolveDisplayName(this, streamUri)
            val resolvedMime = activeMimeTypeHint
                ?: targetIntent?.type?.takeIf { it.isNotBlank() }
                ?: runCatching { contentResolver.getType(streamUri) }.getOrNull()
            if (activeTitle.isBlank()) {
                activeTitle = ExternalMediaIntentHelper.stripVideoTitle(displayName)
            }

            if (isExternalView && !cameFromInternalHandoff &&
                ExternalMediaIntentHelper.isLocalUri(streamUri) &&
                ExternalMediaIntentHelper.isLikelyPlaylistCandidate(streamUri, resolvedMime, displayName)
            ) {
                externalInspectJob = lifecycleScope.launch {
                    val head = withContext(Dispatchers.IO) {
                        ExternalMediaIntentHelper.peekHeadText(applicationContext, streamUri)
                    }
                    if (isFinishing || isDestroyed) return@launch
                    val shouldImport = head != null &&
                        !ExternalMediaIntentHelper.shouldPlayAsHlsManifest(head) &&
                        ExternalMediaIntentHelper.hasPlayablePlaylistEntries(head)
                    if (shouldImport) {
                        val importIntent = Intent(this@PlayerActivity, com.example.MainActivity::class.java).apply {
                            action = Intent.ACTION_VIEW
                            setDataAndType(streamUri, resolvedMime ?: "audio/x-mpegurl")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            putExtra(ExternalMediaIntentHelper.EXTRA_FORCE_IMPORT_PLAYLIST, true)
                        }
                        runCatching { startActivity(importIntent) }
                        finish()
                        return@launch
                    }
                    isVodPlayback = ExternalMediaIntentHelper.shouldOpenAsVod(streamUri, resolvedMime, displayName)
                    activeMimeTypeHint = ExternalMediaIntentHelper.resolveMimeTypeHint(streamUri, resolvedMime, displayName)
                    launchResolvedStream(streamUri, headers)
                }
                return
            }

            if (!hasExplicitVod) {
                isVodPlayback = ExternalMediaIntentHelper.shouldOpenAsVod(streamUri, resolvedMime, displayName)
            }
            if (activeMimeTypeHint.isNullOrBlank()) {
                activeMimeTypeHint = ExternalMediaIntentHelper.resolveMimeTypeHint(streamUri, resolvedMime, displayName)
            }
        }

        launchResolvedStream(streamUri, headers)
    }

    private fun launchResolvedStream(streamUri: Uri, headers: Map<String, String>) {
        activeStreamUri = streamUri
        activeHeaders = headers
        sharedLiveCueBuffer.clear()

        if (isVodPlayback) {
            channelOpenDeadlineElapsedMs = 0L
            com.example.diagnostics.ZenLogRecorder.setActivePlaybackCategory(
                com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_VOD
            )
            activeRecoveryTier = 0
            startVodPlayback(streamUri, headers)
        } else {
            if (channelOpenDeadlineElapsedMs <= 0L) {
                channelOpenDeadlineElapsedMs = android.os.SystemClock.elapsedRealtime() + CHANNEL_OPEN_TIMEOUT_MS
            }
            com.example.diagnostics.ZenLogRecorder.setActivePlaybackCategory(
                com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_LIVE
            )
            startLiveTvPlayback(streamUri, headers)
        }
    }

    /**
     * Live Match mode: Uses ZenTV's built-in Obsidian Gold UI (no pause/seek controls),
     * resolves all available match servers from watchUrl, and switches servers seamlessly in-place.
     */
    private fun startMatchPlayback(
        watchUrl: String,
        externalMatchId: String,
        forceSoftwareVideo: Boolean = false,
        forceSoftwareAudio: Boolean = false,
        forceStereoPcm: Boolean = false,
        useTextureView: Boolean = false,
        recoveryTier: Int = 0
    ) {
        com.example.diagnostics.ZenLogRecorder.setActivePlaybackCategory(
            com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_MATCHES
        )
        val container = rootContainer ?: return
        try {
            val prevController = matchUiController
            releaseActiveMatchEngineOnly(container, keepUiController = prevController != null)
            activeRecoveryTier = recoveryTier

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    if (window.colorMode != ActivityInfo.COLOR_MODE_DEFAULT) {
                        window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
                    }
                }
            }

            val resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            val pv = if (useTextureView) {
                PlayerView(this).apply {
                    id = R.id.vod_player_view
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(Color.BLACK)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    keepScreenOn = true
                    useController = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.TRANSPARENT)
                    setResizeMode(resizeMode)
                }
            } else {
                (layoutInflater.inflate(R.layout.view_vod_player_surface, container, false) as PlayerView).apply {
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.TRANSPARENT)
                    setResizeMode(resizeMode)
                }
            }
            vodPlayerView = pv
            container.addView(pv, 0)

            val controller = prevController ?: run {
                val hudView = layoutInflater.inflate(R.layout.view_match_controller, container, false)
                container.addView(hudView)
                MatchPlayerUiController(
                    activity = this,
                    playerView = pv,
                    controllerRoot = hudView,
                    onServerSelected = { index, server ->
                        activeMatchServerIdx = index
                        matchEngine?.playServer(server)
                    },
                    onClosePlayer = { closeAndFinishPlayer() }
                ).also { matchUiController = it }
            }
            controller.onEmbedFocusReturnRequested = {
                webEmbedManager?.getFocusableView()?.requestFocus()
            }
            // Start hidden (Zero-UI) until server pills are resolved for direct-HLS matches
            controller.setEmbedMode(true)
            controller.updatePlayerView(pv)

            fun attachExoPlayerAndPlay(serversToPlay: List<com.example.data.matches.MatchServer>, indexToPlay: Int) {
                if (pv.parent == null) {
                    container.addView(pv, 0)
                }
                vodPlayerView = pv
                controller.updatePlayerView(pv)

                val engine = matchEngine ?: MatchExoPlayerEngine(
                    context = this,
                    forceSoftwareVideo = forceSoftwareVideo,
                    forceSoftwareAudio = forceSoftwareAudio,
                    forceStereoPcm = forceStereoPcm,
                    recoveryTier = recoveryTier,
                    onStateUpdate = { isBuffering ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                controller.setConnecting(isBuffering)
                            }
                        }
                    },
                    onCodecRecoveryNeeded = { swVideo, swAudio, stereoPcm ->
                        if (!isFinishing && !isDestroyed && recoveryTier < 2) {
                            startMatchPlayback(
                                watchUrl = watchUrl,
                                externalMatchId = externalMatchId,
                                forceSoftwareVideo = swVideo,
                                forceSoftwareAudio = swAudio,
                                forceStereoPcm = stereoPcm,
                                useTextureView = recoveryTier >= 1,
                                recoveryTier = recoveryTier + 1
                            )
                        }
                    },
                    onPlaybackError = { msg ->
                        Log.w(tag, "Match playback error: $msg")
                        if (!isFinishing && !isDestroyed) {
                            controller.setConnecting(false)
                            com.example.ui.util.ZenToast.show(
                                this,
                                msg.ifBlank { "Unable to play this match server." },
                                com.example.ui.util.ZenToast.LENGTH_LONG
                            )
                        }
                    }
                ).also { createdEngine ->
                    matchEngine = createdEngine
                    val exo = createdEngine.initPlayer()
                    pv.player = exo
                    exo.addListener(object : Player.Listener {
                        override fun onVideoSizeChanged(videoSize: VideoSize) {
                            if (videoSize.width > 0 && videoSize.height > 0) {
                                currentVideoWidth = videoSize.width
                                currentVideoHeight = videoSize.height
                                currentPixelWidthHeightRatio = videoSize.pixelWidthHeightRatio
                                if (!MobileScreenHelper.isTelevisionDevice(this@PlayerActivity)) {
                                    vodPlayerView?.apply {
                                        setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
                                        requestLayout()
                                    }
                                }
                            }
                        }
                    })
                }
                controller.setEmbedMode(false)
                controller.setServers(serversToPlay, indexToPlay)
                engine.playServer(serversToPlay[indexToPlay])
            }

            if (resolvedMatchServers.isNotEmpty()) {
                val idx = activeMatchServerIdx.coerceIn(0, resolvedMatchServers.lastIndex)
                attachExoPlayerAndPlay(resolvedMatchServers, idx)
                return
            }

            controller.setConnecting(true)
            matchResolveJob?.cancel()
            matchResolveJob = lifecycleScope.launch {
                try {
                    val result = MatchRepository.resolveMatchStreams(
                        watchUrl = watchUrl,
                        externalMatchId = externalMatchId,
                        matchCardId = activeMatchCardId
                    )
                    if (isFinishing || isDestroyed) return@launch
                    if (result.servers.isEmpty()) {
                        val embedUrl = result.embedUrl?.takeIf { it.isNotBlank() }
                        if (embedUrl != null) {
                            startMatchWebEmbed(
                                embedUrl = embedUrl,
                                referer = result.embedReferer.ifBlank { result.watchUrl }
                            )
                            return@launch
                        }
                        val reason = result.errorMessage?.takeIf { it.isNotBlank() }
                            ?: "No playable stream servers found for this match."
                        Log.w(tag, "Match resolve returned 0 servers for $watchUrl: $reason")
                        controller.setConnecting(false)
                        com.example.ui.util.ZenToast.show(
                            this@PlayerActivity,
                            reason,
                            com.example.ui.util.ZenToast.LENGTH_LONG
                        )
                    } else {
                        resolvedMatchServers = result.servers
                        activeMatchServerIdx = 0
                        attachExoPlayerAndPlay(result.servers, 0)
                        // Probe HLS master playlists in the background (max 64KB each) to add "Server X HD" pills
                        // without delaying initial playback on low-end Android TV devices.
                        matchHdExpandJob?.cancel()
                        matchHdExpandJob = lifecycleScope.launch {
                            val expanded = MatchRepository.expandServersWithHdVariants(result.servers)
                            if (isFinishing || isDestroyed || expanded.size <= result.servers.size) return@launch
                            val activeUrl = resolvedMatchServers.getOrNull(activeMatchServerIdx)?.streamUrl.orEmpty()
                            resolvedMatchServers = expanded
                            val newActiveIdx = expanded.indexOfFirst { it.streamUrl == activeUrl }
                                .takeIf { it >= 0 } ?: 0
                            activeMatchServerIdx = newActiveIdx
                            matchUiController?.updateServersPreservingState(expanded, activeUrl)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(tag, "Match resolve failed for $watchUrl", t)
                    if (!isFinishing && !isDestroyed) {
                        controller.setConnecting(false)
                        com.example.ui.util.ZenToast.show(
                            this@PlayerActivity,
                            t.localizedMessage?.takeIf { it.isNotBlank() }
                                ?: "Failed to load match streams.",
                            com.example.ui.util.ZenToast.LENGTH_LONG
                        )
                    }
                }
            }
        } catch (_: Throwable) {
            matchUiController?.setConnecting(false)
        }
    }

    private fun startMatchWebEmbed(embedUrl: String, referer: String) {
        val container = rootContainer ?: return
        val controller = matchUiController ?: return
        matchHdExpandJob?.cancel()
        matchHdExpandJob = null

        // Release ExoPlayer & PlayerView BEFORE attaching WebView so low-end TVs never contend for hardware codecs
        vodPlayerView?.let { oldPv ->
            oldPv.player = null
            container.removeView(oldPv)
        }
        vodPlayerView = null
        matchEngine?.release()
        matchEngine = null

        controller.setEmbedMode(true)
        controller.setConnecting(true)

        val manager = webEmbedManager ?: MatchWebEmbedViewManager(
            context = this,
            container = container,
            onPageReady = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        matchUiController?.setConnecting(false)
                    }
                }
            },
            onRendererDied = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        closeAndFinishPlayer()
                    }
                }
            }
        ).also { webEmbedManager = it }
        manager.attachAndLoad(embedUrl = embedUrl, referer = referer)
    }

    private fun releaseActiveMatchEngineOnly(container: FrameLayout, keepUiController: Boolean) {
        webEmbedManager?.release()
        webEmbedManager = null
        if (!keepUiController) {
            matchUiController?.release()
            matchUiController = null
        }
        vodUiController?.release()
        vodUiController = null
        aiSubtitleView = null

        vodPlayerView?.let { oldPv ->
            oldPv.player = null
            if (keepUiController) {
                container.removeView(oldPv)
            }
        }
        vodPlayerView = null
        vodEngine?.release()
        vodEngine = null
        matchEngine?.release()
        matchEngine = null
        streamEngine?.let { prior ->
            runCatching { prior.player?.stop() }
            rawSurfaceView?.let { runCatching { prior.player?.clearVideoSurfaceView(it) } }
            rawTextureView?.let { runCatching { prior.player?.clearVideoTextureView(it) } }
            prior.release()
        }
        streamEngine = null
        rawSurfaceView = null
        rawTextureView = null
        if (!keepUiController) {
            container.removeAllViews()
        }
    }

    /**
     * Movies & Shows (VOD): Pure Media3 backend matching Just Player Pro defaults —
     * opens the link directly with no proxy, no watchdog, and no custom recovery loops.
     */
    private fun startVodPlayback(
        streamUri: Uri,
        headers: Map<String, String>,
        startPositionMs: Long = 0L
    ) {
        val container = rootContainer ?: return
        try {
            val prevController = vodUiController
            releaseActiveVodEngineOnly(container, keepUiController = prevController != null)

            val pv = (layoutInflater.inflate(R.layout.view_vod_player_surface, container, false) as PlayerView).apply {
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                setKeepContentOnPlayerReset(true)
                setShutterBackgroundColor(Color.TRANSPARENT)
                setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
            }
            vodPlayerView = pv
            container.addView(pv, 0)

            val subOverlay = aiSubtitleView ?: SubtitleView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                visibility = View.GONE
            }.also {
                aiSubtitleView = it
                container.addView(it)
            }

            val uiMgr = PlayerUiSettingsManager(applicationContext)
            val tokenHandlingEnabled = uiMgr.isTokenHandlingEnabled()
            val effectiveVodUri = streamUri
            val effectiveVodHeaders = headers
            activeStreamUri = streamUri
            activeHeaders = headers

            val controller = prevController ?: run {
                val hudView = layoutInflater.inflate(R.layout.view_vod_controller, container, false)
                container.addView(hudView)
                val titleDisplay = activeTitle.ifBlank {
                    effectiveVodUri.lastPathSegment ?: getString(R.string.app_name)
                }
                VodPlayerUiController(
                    activity = this,
                    lifecycleScope = lifecycleScope,
                    playerView = pv,
                    controllerRoot = hudView,
                    aiSubtitleView = subOverlay,
                    streamTitle = titleDisplay,
                    streamUri = effectiveVodUri,
                    headers = effectiveVodHeaders,
                    externalSubtitleUrl = activeExternalSubUrl,
                    onClosePlayer = { closeAndFinishPlayer() }
                ).also { vodUiController = it }
            }

            val rawStreamStr = effectiveVodUri.toString()
            val isTv = MobileScreenHelper.isTelevisionDevice(this@PlayerActivity)
            val canRefreshToken = tokenHandlingEnabled &&
                (activeStalkerContext != null || StalkerPortalClient.isPlayPhpEndpoint(rawStreamStr))
            vodCanRefreshToken = canRefreshToken
            vodRecoveryAttempts = 0
            val engine = VodExoPlayerEngine(
                context = this,
                extraHeaders = effectiveVodHeaders,
                liveCueBuffer = sharedLiveCueBuffer,
                initialStreamUri = effectiveVodUri,
                isTvDevice = isTv,
                smartTokenRefresher = if (canRefreshToken) {
                    { failedUri, _, forceSession ->
                        refreshVodTokenSync(failedUri.toString(), forceSessionRefresh = forceSession)
                    }
                } else {
                    null
                },
                onRawPlayerError = if (canRefreshToken) {
                    { error -> scheduleVodErrorRecovery(error) }
                } else {
                    null
                }
            )
            vodEngine = engine
            val exoPlayer = engine.initPlayer()

            exoPlayer.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                        currentPixelWidthHeightRatio = videoSize.pixelWidthHeightRatio
                        if (!isTv) {
                            vodPlayerView?.apply {
                                setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
                                requestLayout()
                            }
                        }
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_READY -> {
                            vodBufferingStallJob?.cancel()
                            vodBufferingStallJob = null
                            vodRecoveryAttempts = 0
                        }
                        Player.STATE_BUFFERING -> {
                            if (canRefreshToken && exoPlayer.playWhenReady) {
                                scheduleVodBufferingStallRefresh(engine, exoPlayer)
                            }
                        }
                        else -> Unit
                    }
                }
            })

            pv.player = exoPlayer
            controller.updatePlayerView(pv)
            controller.attachEngine(engine)

            val mediaItem = engine.buildMediaItem(effectiveVodUri, activeExternalSubUrl, activeMimeTypeHint)
            engine.playStream(mediaItem, startPositionMs)
            if (canRefreshToken) {
                startVodTokenKeepAliveLoop()
            }
        } catch (_: Throwable) {
            // Silently ignored — no error popups or crashes
        }
    }

    /**
     * Periodically sends MAG watchdog heartbeats in the background so Stalker/Ministra portals
     * keep the VOD session & play_token alive continuously while watching or paused.
     */
    private fun startVodTokenKeepAliveLoop() {
        vodTokenKeepAliveJob?.cancel()
        if (!vodCanRefreshToken || activeStalkerContext == null) return
        vodTokenKeepAliveJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && isVodPlayback && !isFinishing && !isDestroyed) {
                val ctx = activeStalkerContext ?: break
                val intervalMs = (ctx.watchdogTimeoutSec.coerceIn(15, 25)) * 1000L
                delay(intervalMs)
                if (!isActive || !isVodPlayback || isFinishing || isDestroyed) break
                runCatching {
                    val db = ZenDatabaseHelper.getInstance(applicationContext)
                    val portal = db.getStalkerPortalById(ctx.portalId) ?: ctx.toPortal()
                    val previousToken = portal.lastToken
                    val updated = stalkerPortalClient.sendWatchdogHeartbeat(
                        portal = portal,
                        curPlayType = 2
                    ) { hs ->
                        db.updateStalkerPortalSession(portal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    if (updated.lastToken != previousToken) {
                        activeStalkerContext = ctx.copy(
                            endpointUrl = updated.endpointUrl,
                            lastToken = updated.lastToken,
                            watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(updated.id),
                            stbModel = updated.stbModel
                        )
                        // Portal rotated/re-authed session — silently revive the VOD token before user seeks.
                        val stale = activeStreamUri?.toString().orEmpty()
                        val refreshed = refreshVodTokenSync(stale, forceSessionRefresh = false)
                        if (refreshed != null) {
                            vodEngine?.tokenState?.updateFromExternalRefresh(refreshed.first, refreshed.second)
                        }
                    }
                }.onFailure {
                    // Heartbeat failed — attempt background token revival without disrupting playback.
                    runCatching {
                        val stale = activeStreamUri?.toString().orEmpty()
                        val refreshed = refreshVodTokenSync(stale, forceSessionRefresh = false)
                        if (refreshed != null) {
                            vodEngine?.tokenState?.updateFromExternalRefresh(refreshed.first, refreshed.second)
                        }
                    }
                }
            }
        }
    }

    /**
     * Detects when seeking to an unbuffered part stalls in STATE_BUFFERING (e.g. dead token
     * silently hanging or returning stalled bytes) and silently refreshes the token in background.
     */
    private fun scheduleVodBufferingStallRefresh(engine: VodExoPlayerEngine, exoPlayer: Player) {
        vodBufferingStallJob?.cancel()
        vodBufferingStallJob = lifecycleScope.launch {
            delay(VOD_STALL_SOFT_REFRESH_MS)
            if (!isActive || vodEngine !== engine || isFinishing || isDestroyed) return@launch
            if (exoPlayer.playbackState != Player.STATE_BUFFERING || !exoPlayer.playWhenReady) return@launch

            val tState = engine.tokenState
            if (tState != null) {
                val gen = tState.tokenGeneration
                withContext(Dispatchers.IO) {
                    tState.refreshToken(failedGen = gen, forceSessionRefresh = false)
                }
            }

            delay(VOD_STALL_HARD_RECOVERY_MS - VOD_STALL_SOFT_REFRESH_MS)
            if (!isActive || vodEngine !== engine || isFinishing || isDestroyed) return@launch
            if (exoPlayer.playbackState != Player.STATE_BUFFERING || !exoPlayer.playWhenReady) return@launch

            val staleUrl = activeStreamUri?.toString().orEmpty()
            val resumePos = (vodUiController?.getPendingSeekTargetMs() ?: exoPlayer.currentPosition).coerceAtLeast(0L)
            val wasPlaying = exoPlayer.playWhenReady
            val fresh = withContext(Dispatchers.IO) {
                refreshVodTokenSync(staleUrl, forceSessionRefresh = true)
            }
            if (fresh != null && isActive && vodEngine === engine && !isFinishing && !isDestroyed) {
                engine.resumeWithFreshToken(
                    freshUri = fresh.first,
                    freshHeaders = fresh.second,
                    resumePositionMs = resumePos,
                    playWhenReady = wasPlaying,
                    externalSubtitleUrl = activeExternalSubUrl,
                    mimeTypeHint = activeMimeTypeHint
                )
            }
        }
    }

    /**
     * Transparent background recovery if Media3 surfaces a terminal error after exhausting
     * in-flight DataSource token retries (e.g. dead token during an unbuffered seek).
     */
    private fun scheduleVodErrorRecovery(error: PlaybackException) {
        val engine = vodEngine ?: return
        val exo = engine.player ?: return
        if (!vodCanRefreshToken || isFinishing || isDestroyed) return
        if (vodRecoveryAttempts >= MAX_VOD_RECOVERY_ATTEMPTS) {
            vodUiController?.showErrorDialog(VodExoPlayerEngine.buildFriendlyErrorMessage(error))
            return
        }
        val attempt = vodRecoveryAttempts++
        val resumePos = (vodUiController?.getPendingSeekTargetMs() ?: exo.currentPosition).coerceAtLeast(0L)
        val wasPlaying = exo.playWhenReady
        val staleUrl = activeStreamUri?.toString().orEmpty()

        vodRecoveryJob?.cancel()
        vodRecoveryJob = lifecycleScope.launch {
            val backoffMs = VOD_RECOVERY_BACKOFF_MS.getOrElse(attempt) { 1_500L }
            if (backoffMs > 0L) delay(backoffMs)
            if (!isActive || vodEngine !== engine || isFinishing || isDestroyed) return@launch

            val fresh = withContext(Dispatchers.IO) {
                refreshVodTokenSync(staleUrl, forceSessionRefresh = attempt >= 1)
            }
            if (fresh != null && isActive && vodEngine === engine && !isFinishing && !isDestroyed) {
                engine.resumeWithFreshToken(
                    freshUri = fresh.first,
                    freshHeaders = fresh.second,
                    resumePositionMs = resumePos,
                    playWhenReady = wasPlaying,
                    externalSubtitleUrl = activeExternalSubUrl,
                    mimeTypeHint = activeMimeTypeHint
                )
            } else if (isActive && vodEngine === engine && attempt >= MAX_VOD_RECOVERY_ATTEMPTS - 1) {
                vodUiController?.showErrorDialog(VodExoPlayerEngine.buildFriendlyErrorMessage(error))
            }
        }
    }

    /**
     * Synchronously refreshes or revives an expiring Stalker/play.php VOD URL on a background thread
     * without touching UI, codecs, or active playback state.
     *
     * When [forceSessionRefresh] is false, calls `create_link` fast without rejecting the same token
     * string (many Stalker portals revive the exact same `play_token` when `create_link` is re-called).
     * When [forceSessionRefresh] is true (or the fast call returned empty), forces a fresh handshake.
     */
    private fun refreshVodTokenSync(
        staleUrl: String,
        forceSessionRefresh: Boolean = false
    ): Pair<Uri, Map<String, String>>? {
        return runCatching {
            val db = ZenDatabaseHelper.getInstance(applicationContext)
            val currentCtx = activeStalkerContext
            if (currentCtx != null) {
                val latestPortal = db.getStalkerPortalById(currentCtx.portalId) ?: currentCtx.toPortal()
                val item = currentCtx.toMediaItem()
                var (updatedPortal, freshUrl) = stalkerPortalClient.resolvePlaybackUrl(
                    portal = latestPortal,
                    item = item,
                    forceSessionRefresh = forceSessionRefresh,
                    avoidStaleUrl = if (forceSessionRefresh) staleUrl else null,
                    preferLiveM3u8 = false
                ) { hs ->
                    db.updateStalkerPortalSession(latestPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
                }
                if (!forceSessionRefresh &&
                    (freshUrl.isNullOrBlank() || !StalkerPortalClient.isValidPlayableUrl(freshUrl))
                ) {
                    val retryPair = stalkerPortalClient.resolvePlaybackUrl(
                        portal = updatedPortal,
                        item = item,
                        forceSessionRefresh = true,
                        avoidStaleUrl = staleUrl,
                        preferLiveM3u8 = false
                    ) { hs ->
                        db.updateStalkerPortalSession(latestPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    updatedPortal = retryPair.first
                    freshUrl = retryPair.second
                }
                if (!freshUrl.isNullOrBlank() && StalkerPortalClient.isValidPlayableUrl(freshUrl)) {
                    val freshHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                        portal = updatedPortal,
                        streamUrl = freshUrl,
                        includeLiveSessionAuth = StalkerPortalClient.isPlayPhpEndpoint(freshUrl)
                    )
                    activeStalkerContext = currentCtx.copy(
                        endpointUrl = updatedPortal.endpointUrl,
                        lastToken = updatedPortal.lastToken,
                        watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(updatedPortal.id),
                        stbModel = updatedPortal.stbModel
                    )
                    val parsedUri = Uri.parse(freshUrl)
                    activeStreamUri = parsedUri
                    activeHeaders = freshHeaders
                    return@runCatching parsedUri to freshHeaders
                }
            }

            if (StalkerPortalClient.isPlayPhpEndpoint(staleUrl)) {
                val refreshPair = stalkerPortalClient.refreshPlayUrlDirectly(
                    rawPlayUrl = staleUrl,
                    forceSessionRefresh = forceSessionRefresh,
                    portalLookup = { origin, mac ->
                        val normTargetOrigin = StalkerPortalClient.extractPortalOrigin(origin).lowercase()
                        db.getStalkerPortals().firstOrNull { p ->
                            val pMac = StalkerPortalClient.normalizeMac(p.macAddress)
                            val pOrigin = StalkerPortalClient.extractPortalOrigin(p.endpointUrl ?: p.portalUrl).lowercase()
                            pMac == mac && pOrigin == normTargetOrigin
                        }
                    }
                )
                val updatedPortal = refreshPair?.first
                val freshUrl = refreshPair?.second
                if (updatedPortal != null && !freshUrl.isNullOrBlank() && StalkerPortalClient.isValidPlayableUrl(freshUrl)) {
                    if (!updatedPortal.id.startsWith("ephemeral_")) {
                        db.updateStalkerPortalSession(
                            updatedPortal.id,
                            updatedPortal.endpointUrl,
                            updatedPortal.lastToken,
                            updatedPortal.stbModel
                        )
                    }
                    val freshHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                        portal = updatedPortal,
                        streamUrl = freshUrl,
                        includeLiveSessionAuth = StalkerPortalClient.isPlayPhpEndpoint(freshUrl)
                    )
                    val parsedUri = Uri.parse(freshUrl)
                    activeStreamUri = parsedUri
                    activeHeaders = freshHeaders
                    return@runCatching parsedUri to freshHeaders
                }
            }
            null
        }.getOrNull()
    }

    private fun releaseActiveVodEngineOnly(container: FrameLayout, keepUiController: Boolean) {
        vodTokenKeepAliveJob?.cancel()
        vodTokenKeepAliveJob = null
        vodBufferingStallJob?.cancel()
        vodBufferingStallJob = null
        vodRecoveryJob?.cancel()
        vodRecoveryJob = null
        if (!keepUiController) {
            vodUiController?.release()
            vodUiController = null
            aiSubtitleView = null
        }
        vodEngine?.release()
        vodEngine = null
        vodPlayerView?.let { oldPv ->
            oldPv.player = null
            if (keepUiController) {
                container.removeView(oldPv)
            }
        }
        vodPlayerView = null
        streamEngine?.let { prior ->
            runCatching { prior.player?.stop() }
            rawSurfaceView?.let { runCatching { prior.player?.clearVideoSurfaceView(it) } }
            rawTextureView?.let { runCatching { prior.player?.clearVideoTextureView(it) } }
            prior.release()
        }
        streamEngine = null
        rawSurfaceView = null
        rawTextureView = null
        if (!keepUiController) {
            container.removeAllViews()
        }
    }

    /**
     * Live TV: Preserves ZeroStreamEngine 0ms refresh engine, FastDns, watchdog, and AFR.
     */
    private fun startLiveTvPlayback(
        streamUri: Uri,
        headers: Map<String, String>,
        forceSoftwareAudio: Boolean = false,
        forceStereoPcm: Boolean = false,
        recoveryTier: Int = 0
    ) {
        streamUri.host?.takeUnless {
            it == "127.0.0.1" || it.equals("localhost", ignoreCase = true)
        }?.let { FastDns.prewarm(it) }
        val container = rootContainer ?: return
        try {
            releaseActiveEngines(container)

            val stalkerCtx = activeStalkerContext
            val portalHost = stalkerCtx?.let { ctx ->
                val origin = StalkerPortalClient.extractPortalOrigin(ctx.endpointUrl ?: ctx.portalUrl)
                runCatching { Uri.parse(origin).host?.lowercase() }.getOrNull()
            }
            val initialCookies = StalkerPortalClient.getSessionCookiesForHost(portalHost)

            val uiSettingsMgr = PlayerUiSettingsManager(applicationContext)
            val tokenHandlingEnabled = uiSettingsMgr.isTokenHandlingEnabled()
            val effectiveLiveUri = streamUri
            val effectiveLiveHeaders = headers
            activeStreamUri = streamUri
            activeHeaders = headers
            val effectiveEngineSettings = if (tokenHandlingEnabled) {
                settings
            } else {
                settings.copy(zeroRefreshEngine = false)
            }
            val engine = ZeroStreamEngine(
                context = this,
                settings = effectiveEngineSettings,
                extraHeaders = effectiveLiveHeaders,
                isVodContent = false,
                forceSoftwareAudio = forceSoftwareAudio,
                forceStereoPcm = forceStereoPcm,
                recoveryTier = recoveryTier,
                liveCueBuffer = sharedLiveCueBuffer,
                onEngineRecoveryNeeded = { req ->
                    if (!isFinishing && !isDestroyed && recoveryTier < 2) {
                        Log.i(tag, "Live TV audio software fallback (${req.reason}) -> swAudio=${req.forceSoftwareAudio}, stereo=${req.forceStereoPcm}")
                        startLiveTvPlayback(
                            streamUri = activeStreamUri ?: effectiveLiveUri,
                            headers = activeHeaders.ifEmpty { effectiveLiveHeaders },
                            forceSoftwareAudio = req.forceSoftwareAudio,
                            forceStereoPcm = req.forceStereoPcm,
                            recoveryTier = recoveryTier + 1
                        )
                    }
                },
                portalHost = portalHost,
                initialSessionCookies = if (tokenHandlingEnabled) initialCookies else emptyMap(),
                onRefreshLiveSource = if (tokenHandlingEnabled && stalkerCtx != null) {
                    {
                        val currentCtx = activeStalkerContext ?: stalkerCtx
                        val staleUrl = activeUpstreamUrl
                            ?: activeStreamUri?.takeUnless { StalkerHlsProxyManager.isLocalProxyUri(it) }?.toString()
                        withContext(Dispatchers.IO) {
                            val db = ZenDatabaseHelper.getInstance(applicationContext)
                            val latestPortal = db.getStalkerPortalById(currentCtx.portalId) ?: currentCtx.toPortal()
                            val uiMgr = PlayerUiSettingsManager(applicationContext)
                            val preferM3u8 = forceLiveM3u8Playback || uiMgr.isFullHlsModeEnabled()
                            val item = currentCtx.toMediaItem()
                            var (updatedPortal, freshUrl) = stalkerPortalClient.resolvePlaybackUrl(
                                portal = latestPortal,
                                item = item,
                                forceSessionRefresh = false,
                                avoidStaleUrl = staleUrl,
                                preferLiveM3u8 = preferM3u8
                            ) { hs ->
                                db.updateStalkerPortalSession(latestPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
                            }
                            if ((freshUrl.isNullOrBlank() || !StalkerPortalClient.isValidPlayableUrl(freshUrl)) &&
                                staleUrl != null
                            ) {
                                val retryPair = stalkerPortalClient.resolvePlaybackUrl(
                                    portal = updatedPortal,
                                    item = item,
                                    forceSessionRefresh = true,
                                    avoidStaleUrl = staleUrl,
                                    preferLiveM3u8 = preferM3u8
                                ) { hs ->
                                    db.updateStalkerPortalSession(latestPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
                                }
                                updatedPortal = retryPair.first
                                freshUrl = retryPair.second
                            }
                            if (!freshUrl.isNullOrBlank() && StalkerPortalClient.isValidPlayableUrl(freshUrl)) {
                                val seedHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                                    portal = updatedPortal,
                                    streamUrl = freshUrl,
                                    includeLiveSessionAuth = true
                                )
                                val finalUrl = if (preferM3u8 && !LiveHlsUrlResolver.isProbablyHlsUrl(freshUrl)) {
                                    LiveHlsUrlResolver.resolveWithTsFallback(
                                        originalUrl = freshUrl,
                                        headers = seedHeaders,
                                        fullHlsEnabled = true
                                    ).url
                                } else {
                                    freshUrl
                                }
                                val freshHeaders = if (finalUrl == freshUrl) {
                                    seedHeaders
                                } else {
                                    StalkerPortalClient.buildStreamPlaybackHeaders(
                                        portal = updatedPortal,
                                        streamUrl = finalUrl,
                                        includeLiveSessionAuth = true
                                    )
                                }
                                activeUpstreamUrl = finalUrl
                                val refreshedProxyUrl = StalkerHlsProxyManager.updateLiveStream(
                                    context = applicationContext,
                                    sessionId = activeProxySessionId,
                                    freshUrl = finalUrl,
                                    token = updatedPortal.lastToken,
                                    headers = freshHeaders
                                ) ?: StalkerHlsProxyManager.prepareLiveStream(
                                    context = applicationContext,
                                    portal = updatedPortal,
                                    item = item,
                                    resolvedUrl = finalUrl,
                                    headers = freshHeaders
                                )?.also { created ->
                                    activeProxySessionId = created.sessionId
                                }?.proxyUrl
                                if (refreshedProxyUrl == null) {
                                    activeProxySessionId = null
                                }
                                val updatedCtx = currentCtx.copy(
                                    endpointUrl = updatedPortal.endpointUrl,
                                    lastToken = updatedPortal.lastToken,
                                    watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(updatedPortal.id),
                                    stbModel = updatedPortal.stbModel,
                                    proxySessionId = activeProxySessionId,
                                    upstreamUrl = finalUrl
                                )
                                activeStalkerContext = updatedCtx
                                val parsedUri = Uri.parse(refreshedProxyUrl ?: finalUrl)
                                val effectiveHeaders = if (refreshedProxyUrl != null) emptyMap() else freshHeaders
                                activeStreamUri = parsedUri
                                activeHeaders = effectiveHeaders
                                parsedUri to effectiveHeaders
                            } else {
                                null
                            }
                        }
                    }
                } else null,
                onBeforeSeamlessRefresh = { proceed ->
                    captureAndHoldLastLiveFrame(proceed)
                },
                onDirectStartupError = {
                    val tsFallback = fallbackLiveTsUrl
                    if (!isFinishing && !isDestroyed && !tsFallback.isNullOrBlank() &&
                        !hasRenderedAnyLiveFrame && tsFallback != (activeStreamUri ?: streamUri).toString()
                    ) {
                        fallbackLiveTsUrl = null
                        LiveHlsUrlResolver.invalidateCachedStrategyForUrl((activeStreamUri ?: streamUri).toString())
                        val tsUri = Uri.parse(tsFallback)
                        activeStreamUri = tsUri
                        Log.w(tag, "Direct HLS URL failed before playback start; falling back to original .ts stream")
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                startLiveTvPlayback(
                                    streamUri = tsUri,
                                    headers = activeHeaders.ifEmpty { headers },
                                    forceSoftwareAudio = forceSoftwareAudio,
                                    forceStereoPcm = forceStereoPcm,
                                    recoveryTier = recoveryTier
                                )
                            }
                        }
                        true
                    } else {
                        false
                    }
                }
            )
            streamEngine = engine
            val exoPlayer = engine.initPlayer()

            var firstLiveFrameRendered = false
            if (settings.useSurfaceView) {
                val surfaceView = SurfaceView(this).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    isClickable = false
                    isFocusable = false
                    holder.setKeepScreenOn(true)
                }
                rawSurfaceView = surfaceView
                container.addView(surfaceView)
                exoPlayer.setVideoSurfaceView(surfaceView)
            } else {
                val textureView = TextureView(this).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    isClickable = false
                    isFocusable = false
                    keepScreenOn = true
                }
                rawTextureView = textureView
                container.addView(textureView)
                exoPlayer.setVideoTextureView(textureView)
            }
            val overlay = ImageView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            freezeFrameOverlay = overlay
            container.addView(overlay)

            exoPlayer.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        markLiveChannelOpened()
                    }
                }

                override fun onRenderedFirstFrame() {
                    firstLiveFrameRendered = true
                    hasRenderedAnyLiveFrame = true
                    markLiveChannelOpened()
                    clearFreezeFrameOverlay()
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                        currentPixelWidthHeightRatio = videoSize.pixelWidthHeightRatio
                        adjustAspectRatio(
                            videoSize.width,
                            videoSize.height,
                            videoSize.pixelWidthHeightRatio
                        )
                    }
                }
            })

            scheduleLiveChannelOpenTimeout()
            val mediaItem = engine.buildMediaItem(effectiveLiveUri, activeMimeTypeHint)
            engine.playStream(mediaItem)
        } catch (_: Throwable) {
            // Silently ignored — no error popups or crashes
        }
    }

    private fun scheduleLiveChannelOpenTimeout() {
        mainHandler.removeCallbacks(channelOpenTimeoutRunnable)
        if (isMatchPlayback || isVodPlayback || liveChannelOpenedSuccessfully) return
        val deadline = channelOpenDeadlineElapsedMs.takeIf { it > 0L }
            ?: (android.os.SystemClock.elapsedRealtime() + CHANNEL_OPEN_TIMEOUT_MS).also {
                channelOpenDeadlineElapsedMs = it
            }
        val remainingMs = (deadline - android.os.SystemClock.elapsedRealtime())
            .coerceIn(50L, CHANNEL_OPEN_TIMEOUT_MS)
        mainHandler.postDelayed(channelOpenTimeoutRunnable, remainingMs)
    }

    private fun markLiveChannelOpened() {
        if (!liveChannelOpenedSuccessfully) {
            liveChannelOpenedSuccessfully = true
            mainHandler.removeCallbacks(channelOpenTimeoutRunnable)
            streamEngine?.markChannelOpened()
        }
    }

    private fun onChannelOpenTimeoutReached() {
        if (isMatchPlayback || isVodPlayback || liveChannelOpenedSuccessfully || isFinishing || isDestroyed) {
            return
        }
        Log.w(tag, "Live channel failed to open within ${CHANNEL_OPEN_TIMEOUT_MS}ms — cancelling stream & proxy")
        val proxySid = activeProxySessionId
        val stalkerCtx = activeStalkerContext
        activeProxySessionId = null
        activeUpstreamUrl = null
        streamEngine?.cancelChannelOpenAndStop()
        streamEngine = null
        if (!proxySid.isNullOrBlank()) {
            StalkerHlsProxyManager.stopSession(proxySid)
        }
        if (stalkerCtx != null && !stalkerCtx.endpointUrl.isNullOrBlank()) {
            Thread({
                runCatching {
                    stalkerPortalClient.notifyPlaybackStopped(stalkerCtx.toPortal())
                }
            }, "ZenOpenTimeoutStop").apply {
                isDaemon = true
                start()
            }
        }
        com.example.ui.util.ZenToast.show(
            this,
            R.string.channel_open_timeout_toast,
            com.example.ui.util.ZenToast.LENGTH_SHORT
        )
        closeAndFinishPlayer()
    }

    private fun releaseActiveEngines(container: FrameLayout) {
        matchResolveJob?.cancel()
        matchResolveJob = null
        matchHdExpandJob?.cancel()
        matchHdExpandJob = null
        webEmbedManager?.release()
        webEmbedManager = null
        matchUiController?.release()
        matchUiController = null
        matchEngine?.release()
        matchEngine = null
        vodUiController?.release()
        vodUiController = null
        vodEngine?.release()
        vodEngine = null
        vodPlayerView?.player = null
        vodPlayerView = null
        aiSubtitleView = null

        streamEngine?.let { prior ->
            runCatching { prior.player?.stop() }
            rawSurfaceView?.let { runCatching { prior.player?.clearVideoSurfaceView(it) } }
            rawTextureView?.let { runCatching { prior.player?.clearVideoTextureView(it) } }
            prior.release()
        }
        streamEngine = null
        rawSurfaceView = null
        rawTextureView = null
        clearFreezeFrameOverlay()
        freezeFrameOverlay = null
        container.removeAllViews()
    }

    private fun captureAndHoldLastLiveFrame(proceed: () -> Unit) {
        if (isFinishing || isDestroyed) {
            proceed()
            return
        }
        val overlay = freezeFrameOverlay
        if (overlay == null) {
            proceed()
            return
        }
        val tex = rawTextureView
        if (tex != null && tex.isAvailable && tex.width > 0 && tex.height > 0) {
            val bmp = runCatching { tex.bitmap }.getOrNull()
            if (bmp != null) {
                showFreezeFrameBitmap(overlay, tex, bmp)
            }
            proceed()
            return
        }
        val surfView = rawSurfaceView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            surfView != null &&
            surfView.holder.surface.isValid &&
            surfView.width > 0 &&
            surfView.height > 0
        ) {
            val targetW = surfView.width.coerceAtMost(1280)
            val targetH = (targetW.toFloat() * surfView.height / surfView.width.coerceAtLeast(1))
                .toInt()
                .coerceIn(1, 720)
            val bmp = runCatching { Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565) }.getOrNull()
            if (bmp != null) {
                var resumed = false
                val resumeOnce = {
                    if (!resumed) {
                        resumed = true
                        proceed()
                    }
                }
                val timeoutGuard = Runnable { resumeOnce() }
                mainHandler.postDelayed(timeoutGuard, 55L)
                runCatching {
                    PixelCopy.request(surfView, bmp, { copyResult ->
                        mainHandler.removeCallbacks(timeoutGuard)
                        if (copyResult == PixelCopy.SUCCESS && !isFinishing && !isDestroyed) {
                            showFreezeFrameBitmap(overlay, surfView, bmp)
                        } else {
                            runCatching { bmp.recycle() }
                        }
                        resumeOnce()
                    }, mainHandler)
                }.onFailure {
                    mainHandler.removeCallbacks(timeoutGuard)
                    runCatching { bmp.recycle() }
                    resumeOnce()
                }
                return
            }
        }
        proceed()
    }

    private fun showFreezeFrameBitmap(overlay: ImageView, videoView: View, bitmap: Bitmap) {
        val old = freezeFrameBitmap
        freezeFrameBitmap = bitmap
        overlay.layoutParams = FrameLayout.LayoutParams(
            videoView.width.takeIf { it > 0 } ?: FrameLayout.LayoutParams.MATCH_PARENT,
            videoView.height.takeIf { it > 0 } ?: FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        overlay.scaleType = ImageView.ScaleType.FIT_XY
        overlay.setImageBitmap(bitmap)
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        if (old != null && old !== bitmap) {
            runCatching { old.recycle() }
        }
        mainHandler.removeCallbacks(clearFreezeSafetyRunnable)
        mainHandler.postDelayed(clearFreezeSafetyRunnable, 4_000L)
    }

    private val clearFreezeSafetyRunnable = Runnable {
        clearFreezeFrameOverlay()
    }

    private fun clearFreezeFrameOverlay() {
        mainHandler.removeCallbacks(clearFreezeSafetyRunnable)
        val overlay = freezeFrameOverlay
        if (overlay != null && overlay.visibility != View.GONE) {
            overlay.visibility = View.GONE
            overlay.setImageDrawable(null)
        }
        freezeFrameBitmap?.let { bmp ->
            freezeFrameBitmap = null
            runCatching { bmp.recycle() }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun showStandaloneDismissDialog(message: String) {
        runCatching { fallbackErrorDialog?.dismiss() }
        fallbackErrorDialog = null
    }

    private fun setupCleanEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !MobileScreenHelper.isTelevisionDevice(this)) {
            runCatching {
                val lp = window.attributes
                if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    window.attributes = lp
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val lp = window.attributes
                if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    window.attributes = lp
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
        }

        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
            runCatching { window.decorView.systemGestureExclusionRects = emptyList() }
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!MobileScreenHelper.isTelevisionDevice(this)) {
            setupCleanEdgeToEdge()
            applyMobileContainScalingNow()
            vodUiController?.refreshSubtitleAppearance()
        }
    }

    private fun onRootContainerBoundsChanged(newW: Int, newH: Int) {
        if (MobileScreenHelper.isTelevisionDevice(this)) {
            applyLiveAspectRatioForBounds(newW, newH, immediateLayout = false)
            return
        }
        vodPlayerView?.let { pv ->
            pv.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
            pv.measure(
                View.MeasureSpec.makeMeasureSpec(newW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(newH, View.MeasureSpec.EXACTLY)
            )
            pv.layout(0, 0, newW, newH)
            pv.videoSurfaceView?.requestLayout()
        }
        applyLiveAspectRatioForBounds(newW, newH, immediateLayout = true)
    }

    @androidx.annotation.VisibleForTesting
    internal fun applyMobileContainScalingNow() {
        vodPlayerView?.let { pv ->
            pv.setResizeMode(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
            pv.requestLayout()
        }
        val container = rootContainer
        val cw = container?.width ?: 0
        val ch = container?.height ?: 0
        if (cw > 0 && ch > 0) {
            applyLiveAspectRatioForBounds(cw, ch, immediateLayout = false)
        } else {
            adjustAspectRatio(currentVideoWidth, currentVideoHeight, currentPixelWidthHeightRatio)
        }
    }

    private fun adjustAspectRatio(videoWidth: Int, videoHeight: Int, pixelWidthHeightRatio: Float) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        currentVideoWidth = videoWidth
        currentVideoHeight = videoHeight
        currentPixelWidthHeightRatio = if (pixelWidthHeightRatio > 0f) pixelWidthHeightRatio else 1f

        val container = rootContainer ?: return
        val containerWidth = container.width
        val containerHeight = container.height
        if (containerWidth > 0 && containerHeight > 0) {
            applyLiveAspectRatioForBounds(containerWidth, containerHeight, immediateLayout = false)
            return
        }

        val videoView: View = rawSurfaceView ?: rawTextureView ?: return
        videoView.post {
            val cw = rootContainer?.width ?: 0
            val ch = rootContainer?.height ?: 0
            if (cw > 0 && ch > 0) {
                applyLiveAspectRatioForBounds(cw, ch, immediateLayout = false)
            }
        }
    }

    private fun applyLiveAspectRatioForBounds(
        containerWidth: Int,
        containerHeight: Int,
        immediateLayout: Boolean
    ) {
        if (containerWidth <= 0 || containerHeight <= 0) return
        if (currentVideoWidth <= 0 || currentVideoHeight <= 0) return
        val videoView: View = rawSurfaceView ?: rawTextureView ?: return

        val effectivePixelRatio = if (currentPixelWidthHeightRatio > 0f) currentPixelWidthHeightRatio else 1f
        val videoRatio = (currentVideoWidth.toFloat() * effectivePixelRatio) / currentVideoHeight.toFloat()
        val containerRatio = containerWidth.toFloat() / containerHeight.toFloat()

        val targetW: Int
        val targetH: Int
        if (videoRatio > containerRatio) {
            targetW = containerWidth
            targetH = (containerWidth / videoRatio).toInt().coerceAtLeast(1)
        } else {
            targetW = (containerHeight * videoRatio).toInt().coerceAtLeast(1)
            targetH = containerHeight
        }

        val lp = videoView.layoutParams as? FrameLayout.LayoutParams ?: return
        val alreadyFullMatchParent = targetW == containerWidth &&
            targetH == containerHeight &&
            lp.width == FrameLayout.LayoutParams.MATCH_PARENT &&
            lp.height == FrameLayout.LayoutParams.MATCH_PARENT
        val sizeDeltaSignificant = lp.width <= 0 || lp.height <= 0 ||
            kotlin.math.abs(lp.width - targetW) > 1 ||
            kotlin.math.abs(lp.height - targetH) > 1
        if (!alreadyFullMatchParent &&
            (sizeDeltaSignificant || lp.gravity != android.view.Gravity.CENTER)
        ) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = android.view.Gravity.CENTER
            videoView.layoutParams = lp
        }
        if (immediateLayout) {
            val left = ((containerWidth - targetW) / 2).coerceAtLeast(0)
            val top = ((containerHeight - targetH) / 2).coerceAtLeast(0)
            videoView.measure(
                View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(targetH, View.MeasureSpec.EXACTLY)
            )
            videoView.layout(left, top, left + targetW, top + targetH)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val mController = matchUiController
        if (isMatchPlayback && mController != null) {
            if (mController.handleKeyEvent(event)) {
                return true
            }
        }
        val controller = vodUiController
        if (isVodPlayback && controller != null) {
            if (controller.handleKeyEvent(event)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isVodPlayback || isMatchPlayback) {
            return super.onKeyDown(keyCode, event)
        }

        when (keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> {
                closeAndFinishPlayer()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                streamEngine?.player?.play()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (streamEngine?.canSafelySeek() == true) {
                    streamEngine?.seekSafely(-10_000L)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (streamEngine?.canSafelySeek() == true) {
                    streamEngine?.seekSafely(10_000L)
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val activePlayer = when {
            isMatchPlayback -> matchEngine?.player
            isVodPlayback -> vodEngine?.player
            else -> streamEngine?.player
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            activePlayer?.isPlaying == true &&
            currentVideoWidth > 0 && currentVideoHeight > 0
        ) {
            try {
                val rational = Rational(
                    currentVideoWidth.coerceAtLeast(1),
                    currentVideoHeight.coerceAtLeast(1)
                )
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(rational)
                    .build()
                enterPictureInPictureMode(params)
            } catch (e: Throwable) {
                Log.w(tag, "PiP error: ${e.message}")
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!isInPictureInPictureMode && !isFinishing) {
            setupCleanEdgeToEdge()
        }
    }

    override fun onStart() {
        super.onStart()
        if (isVodPlayback && vodCanRefreshToken && vodEngine != null && vodTokenKeepAliveJob?.isActive != true) {
            startVodTokenKeepAliveLoop()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isMatchPlayback) {
            webEmbedManager?.onResume()
        }
    }

    override fun onPause() {
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip && isMatchPlayback) {
            webEmbedManager?.onPause()
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            vodTokenKeepAliveJob?.cancel()
            vodTokenKeepAliveJob = null
            vodBufferingStallJob?.cancel()
            vodBufferingStallJob = null
            if (isFinishing || isMatchPlayback) {
                releaseAllPlayers()
                if (isMatchPlayback && !isFinishing) {
                    finish()
                }
            } else {
                vodEngine?.player?.pause()
                streamEngine?.player?.pause()
            }
        }
    }

    private fun closeAndFinishPlayer() {
        releaseAllPlayers()
        if (!isFinishing && !isDestroyed) {
            finish()
        }
    }

    private fun releaseAllPlayers() {
        mainHandler.removeCallbacks(channelOpenTimeoutRunnable)
        vodTokenKeepAliveJob?.cancel()
        vodTokenKeepAliveJob = null
        vodBufferingStallJob?.cancel()
        vodBufferingStallJob = null
        vodRecoveryJob?.cancel()
        vodRecoveryJob = null
        matchResolveJob?.cancel()
        matchResolveJob = null
        matchHdExpandJob?.cancel()
        matchHdExpandJob = null
        activeStalkerContext = null
        runCatching { fallbackErrorDialog?.dismiss() }
        fallbackErrorDialog = null
        webEmbedManager?.release()
        webEmbedManager = null
        matchUiController?.release()
        matchUiController = null
        matchEngine?.release()
        matchEngine = null
        vodUiController?.release()
        vodUiController = null
        vodEngine?.release()
        vodEngine = null
        vodPlayerView?.player = null
        vodPlayerView = null
        streamEngine?.let { prior ->
            runCatching { prior.player?.stop() }
            rawSurfaceView?.let { runCatching { prior.player?.clearVideoSurfaceView(it) } }
            rawTextureView?.let { runCatching { prior.player?.clearVideoTextureView(it) } }
            prior.release()
        }
        streamEngine = null
        rawSurfaceView = null
        rawTextureView = null
        activeProxySessionId?.let { sid ->
            StalkerHlsProxyManager.stopSession(sid)
        }
        activeProxySessionId = null
        activeUpstreamUrl = null
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(channelOpenTimeoutRunnable)
        externalInspectJob?.cancel()
        externalInspectJob = null
        releaseAllPlayers()
        com.example.diagnostics.ZenLogRecorder.setActivePlaybackCategory(null)
        previousUncaughtHandler?.let { Thread.setDefaultUncaughtExceptionHandler(it) }
        previousUncaughtHandler = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_OPEN_TIMEOUT_MS = 15_000L
        private const val VOD_STALL_SOFT_REFRESH_MS = 1_200L
        private const val VOD_STALL_HARD_RECOVERY_MS = 3_500L
        private const val MAX_VOD_RECOVERY_ATTEMPTS = 5
        private val VOD_RECOVERY_BACKOFF_MS = longArrayOf(0L, 200L, 500L, 1_200L, 2_000L)
        const val EXTRA_CHANNEL_OPEN_DEADLINE_ELAPSED_MS = "extra_channel_open_deadline_elapsed_ms"
        const val EXTRA_IS_VOD = "extra_is_vod"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE_URL = "extra_subtitle_url"
        const val EXTRA_STALKER_CONTEXT = "extra_stalker_context"
        const val EXTRA_FORCE_M3U8 = "extra_force_m3u8"
        const val EXTRA_FALLBACK_TS_URL = "extra_fallback_ts_url"
        const val EXTRA_IS_MATCH = "extra_is_match"
        const val EXTRA_MATCH_WATCH_URL = "extra_match_watch_url"
        const val EXTRA_MATCH_EXTERNAL_ID = "extra_match_external_id"
        const val EXTRA_MATCH_CARD_ID = "extra_match_card_id"

        private val URL_EXTRACT_REGEX =
            Regex("""(https?|rtmps?|rtsp|mms|mmsh|udp|rtp|content|file)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

        fun launch(
            context: Context,
            uri: Uri,
            headers: Map<String, String> = emptyMap(),
            isVod: Boolean = false,
            title: String? = null,
            subtitleUrl: String? = null
        ) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                data = uri
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_IS_VOD, isVod)
                if (!title.isNullOrBlank()) {
                    putExtra(EXTRA_TITLE, title)
                }
                if (!subtitleUrl.isNullOrBlank()) {
                    putExtra(EXTRA_SUBTITLE_URL, subtitleUrl)
                }
                for ((key, value) in headers) {
                    putExtra("header_$key", value)
                }
            }
            context.startActivity(intent)
        }

        fun launchMatch(
            context: Context,
            watchUrl: String,
            externalMatchId: String,
            title: String,
            matchCardId: String = ""
        ) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_IS_MATCH, true)
                putExtra(EXTRA_MATCH_WATCH_URL, watchUrl)
                putExtra(EXTRA_MATCH_EXTERNAL_ID, externalMatchId)
                if (matchCardId.isNotBlank()) {
                    putExtra(EXTRA_MATCH_CARD_ID, matchCardId)
                }
                if (title.isNotBlank()) {
                    putExtra(EXTRA_TITLE, title)
                }
            }
            context.startActivity(intent)
        }

        private fun cleanRawUrl(raw: String): String {
            var url = raw.trim()
            url = url.replace("&amp;", "&")

            val prefixes = listOf("iptv://", "vlc://", "mx://", "play://", "intent://")
            for (p in prefixes) {
                if (url.startsWith(p, ignoreCase = true)) {
                    val candidate = url.substring(p.length)
                    if (candidate.startsWith("http://", ignoreCase = true) ||
                        candidate.startsWith("https://", ignoreCase = true) ||
                        candidate.startsWith("rtmp://", ignoreCase = true) ||
                        candidate.startsWith("rtsp://", ignoreCase = true)
                    ) {
                        url = candidate
                    }
                    break
                }
            }
            return url
        }

        private fun parseCandidateUri(raw: String?): Uri? {
            if (raw.isNullOrBlank()) return null
            val cleaned = cleanRawUrl(raw)
            val candidateStr = if (cleaned.contains(" ") || cleaned.contains("\n")) {
                URL_EXTRACT_REGEX.find(cleaned)?.value ?: cleaned
            } else {
                cleaned
            }
            return try {
                val uri = Uri.parse(candidateStr)
                if (!uri.scheme.isNullOrBlank()) uri else null
            } catch (_: Exception) {
                null
            }
        }

        private fun extractStreamUri(intent: Intent?): Uri? {
            if (intent == null) return null

            intent.data?.let {
                val candidate = parseCandidateUri(it.toString())
                if (candidate != null) return candidate
            }
            parseCandidateUri(intent.dataString)?.let { return it }

            intent.clipData?.let { clipData ->
                for (i in 0 until clipData.itemCount) {
                    val item = clipData.getItemAt(i)
                    item.uri?.let {
                        val candidate = parseCandidateUri(it.toString())
                        if (candidate != null) return candidate
                    }
                    item.text?.toString()?.let {
                        val candidate = parseCandidateUri(it)
                        if (candidate != null) return candidate
                    }
                }
            }

            val urlKeys = listOf(
                "url", "uri", "video_url", "videoUrl", "stream_url", "streamUrl",
                "media_url", "mediaUrl", "content_url", "contentUrl", "play_url",
                "playUrl", "playlist_url", "m3u8_url", "live_url", "liveUrl",
                "link", "path", "source", "target_url", "targetUrl",
                "secure_uri", "video", "stream", "file",
                Intent.EXTRA_TEXT, Intent.EXTRA_PROCESS_TEXT, "android.intent.extra.ORIGINATING_URI"
            )
            for (key in urlKeys) {
                try {
                    intent.getStringExtra(key)?.let {
                        val candidate = parseCandidateUri(it)
                        if (candidate != null) return candidate
                    }
                } catch (_: Exception) {}
            }

            val parcelKeys = listOf(Intent.EXTRA_STREAM, "uri", "url", "video_uri", "videoUri")
            for (key in parcelKeys) {
                try {
                    val uriObj = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(key, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(key) as? Uri
                    }
                    uriObj?.let {
                        val candidate = parseCandidateUri(it.toString())
                        if (candidate != null) return candidate
                    }
                } catch (_: Exception) {}
            }

            intent.extras?.let { extras ->
                for (key in extras.keySet()) {
                    try {
                        val raw = extras.get(key)?.toString()
                        if (!raw.isNullOrBlank() && URL_EXTRACT_REGEX.containsMatchIn(raw)) {
                            val candidate = parseCandidateUri(raw)
                            if (candidate != null) return candidate
                        }
                    } catch (_: Exception) {}
                }
            }

            return null
        }

        private fun extractHeaders(intent: Intent?): Map<String, String> {
            val headers = mutableMapOf<String, String>()
            if (intent == null) return headers

            try {
                listOf("headers", "http_headers", "extra_headers").forEach { bundleKey ->
                    intent.getBundleExtra(bundleKey)?.let { bundle ->
                        for (key in bundle.keySet()) {
                            bundle.getString(key)?.let { headers[key] = it }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("PlayerActivity", "Error parsing bundle headers: ${e.message}")
            }

            try {
                listOf("headers", "http_headers", "extra_headers").forEach { mapKey ->
                    @Suppress("UNCHECKED_CAST")
                    (intent.getSerializableExtra(mapKey) as? Map<*, *>)?.let { map ->
                        for ((k, v) in map) {
                            if (k != null && v != null) {
                                headers[k.toString()] = v.toString()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("PlayerActivity", "Error parsing map headers: ${e.message}")
            }

            try {
                listOf("headers", "http_headers").forEach { arrayKey ->
                    intent.getStringArrayExtra(arrayKey)?.let { array ->
                        for (header in array) {
                            val parts = header.split(":", limit = 2)
                            if (parts.size == 2) {
                                headers[parts[0].trim()] = parts[1].trim()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("PlayerActivity", "Error parsing array headers: ${e.message}")
            }

            try {
                intent.getStringExtra("headers")?.let { jsonStr ->
                    if (jsonStr.trim().startsWith("{")) {
                        val json = JSONObject(jsonStr)
                        for (key in json.keys()) {
                            headers[key] = json.optString(key)
                        }
                    }
                }
            } catch (_: Exception) {}

            try {
                listOf("User-Agent", "user_agent", "userAgent").forEach { key ->
                    intent.getStringExtra(key)?.let { headers["User-Agent"] = it }
                }
                listOf("Referer", "referer", "referrer", "Referrer").forEach { key ->
                    intent.getStringExtra(key)?.let { headers["Referer"] = it }
                }
                listOf("Authorization", "authorization", "auth").forEach { key ->
                    intent.getStringExtra(key)?.let { headers["Authorization"] = it }
                }
                listOf("Cookie", "cookie").forEach { key ->
                    intent.getStringExtra(key)?.let { headers["Cookie"] = it }
                }
            } catch (e: Exception) {
                Log.w("PlayerActivity", "Error parsing direct headers: ${e.message}")
            }

            try {
                intent.extras?.let { extras ->
                    for (key in extras.keySet()) {
                        if (key.startsWith("header_")) {
                            extras.getString(key)?.let {
                                headers[key.removePrefix("header_")] = it
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("PlayerActivity", "Error parsing header_ extras: ${e.message}")
            }

            return headers
        }
    }
}
