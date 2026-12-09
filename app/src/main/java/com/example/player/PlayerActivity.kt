package com.example.player

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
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
import com.example.data.settings.LiveFrameMotionMode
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
    private var afrHelper: AutoFrameRateHelper? = null
    private var vodUiController: VodPlayerUiController? = null
    private var matchUiController: MatchPlayerUiController? = null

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

    private var rawSurfaceView: SurfaceView? = null
    private var rawTextureView: TextureView? = null
    private var liveMotionSurfaceView: LiveFrameMotionSurfaceView? = null
    private var vodPlayerView: PlayerView? = null
    private var aiSubtitleView: SubtitleView? = null
    private var rootContainer: FrameLayout? = null
    private var fallbackErrorDialog: AlertDialog? = null

    @androidx.annotation.VisibleForTesting
    internal fun getLiveMotionSurfaceView(): LiveFrameMotionSurfaceView? = liveMotionSurfaceView

    private fun activeLiveFrameMotionMode(): LiveFrameMotionMode =
        PlayerUiSettingsManager(this).getLiveFrameMotionMode()

    private var activeStreamUri: Uri? = null
    private var activeHeaders: Map<String, String> = emptyMap()
    private var activeTitle: String = ""
    private var activeExternalSubUrl: String? = null
    private var activeMatchWatchUrl: String = ""
    private var activeMatchExternalId: String = ""
    private var resolvedMatchServers: List<MatchServer> = emptyList()
    private var activeMatchServerIdx: Int = 0
    private var matchResolveJob: Job? = null
    private var activeStalkerContext: StalkerPlaybackContext? = null
    private var activeStalkerSessionSeq: Long? = null
    private var stalkerKeepAliveJob: Job? = null
    private var stalkerStoppedNotified = false
    private val stalkerPortalClient by lazy { StalkerPortalClient() }
    private val sharedLiveCueBuffer = LiveCueCaptureBuffer()

    private var isVodPlayback = false
    private var isMatchPlayback = false
    private var forceLiveM3u8Playback = false
    private var currentVideoWidth = 0
    private var currentVideoHeight = 0
    private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null
    private var activeRecoveryTier = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyMobileLandscapeOrientation()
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
        setContentView(container)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isMatchPlayback) {
                    val handled = matchUiController?.handleKeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
                    ) == true
                    if (!handled) closeAndFinishPlayer()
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
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val isMain = thread === Looper.getMainLooper().thread
            if (!isMain && !isFinishing && !isDestroyed) {
                Log.e(tag, "Caught background thread exception safely in PlayerActivity (${thread.name}): ${throwable.message}", throwable)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val msg = throwable.localizedMessage ?: getString(R.string.vod_error_playback)
                        if (isMatchPlayback) {
                            matchUiController?.showErrorDialog(msg) ?: showStandaloneDismissDialog(msg)
                        } else if (isVodPlayback) {
                            vodUiController?.showErrorDialog(msg) ?: showStandaloneDismissDialog(msg)
                        } else {
                            showStandaloneDismissDialog(msg)
                        }
                    }
                }
            } else {
                previousUncaughtHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyMobileLandscapeOrientation()
        setupCleanEdgeToEdge()
        startPlaybackFromIntent(intent)
    }

    private fun applyMobileLandscapeOrientation() {
        if (!MobileScreenHelper.isTelevisionDevice(this)) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun startPlaybackFromIntent(targetIntent: Intent?) {
        matchResolveJob?.cancel()
        matchResolveJob = null
        stalkerKeepAliveJob?.cancel()
        stalkerKeepAliveJob = null
        stalkerStoppedNotified = false

        isMatchPlayback = targetIntent?.getBooleanExtra(EXTRA_IS_MATCH, false) ?: false
        isVodPlayback = !isMatchPlayback && (targetIntent?.getBooleanExtra(EXTRA_IS_VOD, false) ?: false)
        forceLiveM3u8Playback = !isMatchPlayback && !isVodPlayback && (targetIntent?.getBooleanExtra(EXTRA_FORCE_M3U8, false) == true)
        activeTitle = targetIntent?.getStringExtra(EXTRA_TITLE)?.trim().orEmpty()
        activeExternalSubUrl = targetIntent?.getStringExtra(EXTRA_SUBTITLE_URL)?.trim()
        activeStalkerContext = StalkerPlaybackContext.fromJsonString(
            targetIntent?.getStringExtra(EXTRA_STALKER_CONTEXT)
        )
        activeStalkerSessionSeq = activeStalkerContext?.let { ctx ->
            if (!isVodPlayback && !isMatchPlayback) {
                StalkerPortalClient.markPlaybackSessionActive(ctx.portalId)
            } else {
                null
            }
        }

        if (isMatchPlayback) {
            val watchUrl = targetIntent?.getStringExtra(EXTRA_MATCH_WATCH_URL)?.trim().orEmpty()
                .ifBlank { targetIntent?.dataString.orEmpty() }
            val extId = targetIntent?.getStringExtra(EXTRA_MATCH_EXTERNAL_ID)?.trim().orEmpty()
            if (watchUrl.isBlank()) {
                Log.e(tag, "Invalid match URL")
                finish()
                return
            }
            activeMatchWatchUrl = watchUrl
            activeMatchExternalId = extId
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
            finish()
            return
        }

        activeStreamUri = streamUri
        activeHeaders = headers
        sharedLiveCueBuffer.clear()

        if (isVodPlayback) {
            activeRecoveryTier = 0
            startVodPlayback(streamUri, headers)
        } else {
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
        forceStandardSurface: Boolean = false,
        recoveryTier: Int = 0
    ) {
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

            val motionMode = if (!forceStandardSurface && !useTextureView) {
                activeLiveFrameMotionMode()
            } else {
                LiveFrameMotionMode.OFF
            }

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
                }
            } else {
                layoutInflater.inflate(R.layout.view_vod_player_surface, container, false) as PlayerView
            }.apply {
                useController = false
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                setShutterBackgroundColor(Color.TRANSPARENT)
            }
            vodPlayerView = pv
            if (motionMode != LiveFrameMotionMode.OFF) {
                pv.visibility = View.GONE
            }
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
            controller.updatePlayerView(pv)

            val engine = MatchExoPlayerEngine(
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
                            forceStandardSurface = forceStandardSurface,
                            recoveryTier = recoveryTier + 1
                        )
                    }
                },
                onPlaybackError = { errMsg ->
                    if (!isFinishing && !isDestroyed) {
                        controller.showErrorDialog(errMsg)
                    }
                }
            )
            matchEngine = engine
            val exo = engine.initPlayer()

            if (motionMode != LiveFrameMotionMode.OFF) {
                val motionView = LiveFrameMotionSurfaceView(
                    context = this,
                    mode = motionMode,
                    onSurfaceReady = { surface ->
                        if (!isFinishing && !isDestroyed && matchEngine === engine) {
                            exo.setVideoSurface(surface)
                        }
                    },
                    onFallbackToStandardSurface = { reason ->
                        Log.w(tag, "Match motion view fallback ($reason), reverting to standard PlayerView")
                        if (!isFinishing && !isDestroyed && matchEngine === engine) {
                            startMatchPlayback(
                                watchUrl = watchUrl,
                                externalMatchId = externalMatchId,
                                forceSoftwareVideo = forceSoftwareVideo,
                                forceSoftwareAudio = forceSoftwareAudio,
                                forceStereoPcm = forceStereoPcm,
                                useTextureView = useTextureView,
                                forceStandardSurface = true,
                                recoveryTier = recoveryTier
                            )
                        }
                    }
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        android.view.Gravity.CENTER
                    )
                }
                liveMotionSurfaceView = motionView
                container.addView(motionView, 0)
            } else {
                pv.player = exo
            }

            exo.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                        if ((videoSize.width > 1920 || videoSize.height > 1080) &&
                            liveMotionSurfaceView != null &&
                            PlayerStreamHelpers.isFhdOrSmallerDisplay(this@PlayerActivity)
                        ) {
                            bypassMotionViewToHardwareSurface(exo, pv)
                        }
                        liveMotionSurfaceView?.setVideoSize(videoSize.width, videoSize.height)
                        if (liveMotionSurfaceView != null) {
                            adjustAspectRatio(
                                videoSize.width,
                                videoSize.height,
                                videoSize.pixelWidthHeightRatio
                            )
                        }
                    }
                }
            })

            if (resolvedMatchServers.isNotEmpty()) {
                val idx = activeMatchServerIdx.coerceIn(0, resolvedMatchServers.lastIndex)
                controller.setServers(resolvedMatchServers, idx)
                engine.playServer(resolvedMatchServers[idx])
                return
            }

            controller.setConnecting(true)
            matchResolveJob?.cancel()
            matchResolveJob = lifecycleScope.launch {
                try {
                    val result = MatchRepository.resolveMatchStreams(watchUrl, externalMatchId)
                    if (isFinishing || isDestroyed) return@launch
                    if (result.servers.isEmpty()) {
                        controller.setConnecting(false)
                        controller.showErrorDialog(
                            result.errorMessage ?: getString(R.string.vod_error_playback)
                        )
                    } else {
                        resolvedMatchServers = result.servers
                        activeMatchServerIdx = 0
                        controller.setServers(result.servers, 0)
                        engine.playServer(result.servers[0])
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (!isFinishing && !isDestroyed) {
                        controller.setConnecting(false)
                        controller.showErrorDialog(t.localizedMessage ?: getString(R.string.vod_error_playback))
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(tag, "Match playback error caught safely: ${t.message}", t)
            val errMsg = t.localizedMessage ?: getString(R.string.vod_error_playback)
            matchUiController?.showErrorDialog(errMsg) ?: showStandaloneDismissDialog(errMsg)
        }
    }

    private fun releaseActiveMatchEngineOnly(container: FrameLayout, keepUiController: Boolean) {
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
        liveMotionSurfaceView?.let { mv ->
            runCatching { matchEngine?.player?.setVideoSurface(null) }
            runCatching { streamEngine?.player?.setVideoSurface(null) }
            mv.release()
            if (keepUiController) {
                container.removeView(mv)
            }
        }
        liveMotionSurfaceView = null
        matchEngine?.release()
        matchEngine = null
        streamEngine?.let { prior ->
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
     * Movies & Shows (VOD): Uses ExoPlayer with universal 8-bit SDR color format,
     * fast OkHttp+LoadControl buffering, automatic software decoder fallback,
     * custom native HUD, and non-crashing Error Dialog with Dismiss button.
     */
    private fun startVodPlayback(
        streamUri: Uri,
        headers: Map<String, String>,
        startPositionMs: Long = 0L,
        forceSoftwareVideo: Boolean = false,
        forceSoftwareAudio: Boolean = false,
        forceStereoPcm: Boolean = false,
        useTextureView: Boolean = false,
        recoveryTier: Int = 0
    ) {
        val container = rootContainer ?: return
        try {
            val prevController = vodUiController
            releaseActiveVodEngineOnly(container, keepUiController = prevController != null)
            activeRecoveryTier = recoveryTier

            // Universal 8-bit color space on window
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    if (window.colorMode != ActivityInfo.COLOR_MODE_DEFAULT) {
                        window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
                    }
                }
            }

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
                }
            } else {
                (layoutInflater.inflate(R.layout.view_vod_player_surface, container, false) as PlayerView).apply {
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setShutterBackgroundColor(Color.TRANSPARENT)
                }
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

            val controller = prevController ?: run {
                val hudView = layoutInflater.inflate(R.layout.view_vod_controller, container, false)
                container.addView(hudView)
                val titleDisplay = activeTitle.ifBlank {
                    streamUri.lastPathSegment ?: getString(R.string.app_name)
                }
                VodPlayerUiController(
                    activity = this,
                    lifecycleScope = lifecycleScope,
                    playerView = pv,
                    controllerRoot = hudView,
                    aiSubtitleView = subOverlay,
                    streamTitle = titleDisplay,
                    streamUri = streamUri,
                    headers = headers,
                    externalSubtitleUrl = activeExternalSubUrl,
                    onClosePlayer = { closeAndFinishPlayer() }
                ).also { vodUiController = it }
            }

            val engine = VodExoPlayerEngine(
                context = this,
                extraHeaders = headers,
                forceSoftwareVideo = forceSoftwareVideo,
                forceSoftwareAudio = forceSoftwareAudio,
                forceStereoPcm = forceStereoPcm,
                recoveryTier = recoveryTier,
                liveCueBuffer = sharedLiveCueBuffer,
                onCodecRecoveryNeeded = { req ->
                    if (!isFinishing && !isDestroyed) {
                        Log.i(tag, "Recovering VOD playback (tier=${req.nextTier}, swVideo=${req.forceSoftwareVideo}, swAudio=${req.forceSoftwareAudio}, stereo=${req.forceStereoPcm}, texture=${req.useTextureView}) at ${req.resumePosMs}ms")
                        startVodPlayback(
                            streamUri = streamUri,
                            headers = headers,
                            startPositionMs = req.resumePosMs,
                            forceSoftwareVideo = req.forceSoftwareVideo,
                            forceSoftwareAudio = req.forceSoftwareAudio,
                            forceStereoPcm = req.forceStereoPcm,
                            useTextureView = req.useTextureView,
                            recoveryTier = req.nextTier
                        )
                    }
                },
                onPlaybackError = { errMsg ->
                    if (!isFinishing && !isDestroyed) {
                        vodUiController?.showErrorDialog(errMsg) ?: showStandaloneDismissDialog(errMsg)
                    }
                }
            )
            vodEngine = engine
            val exoPlayer = engine.initPlayer()

            exoPlayer.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                    }
                }
            })

            pv.player = exoPlayer
            controller.updatePlayerView(pv)
            controller.attachEngine(engine)

            val mediaItem = engine.buildMediaItem(streamUri)
            engine.playStream(mediaItem, startPositionMs)
        } catch (t: Throwable) {
            Log.e(tag, "VOD playback error caught safely (no crash): ${t.message}", t)
            val errMsg = t.localizedMessage ?: getString(R.string.vod_error_playback)
            vodUiController?.showErrorDialog(errMsg) ?: showStandaloneDismissDialog(errMsg)
        }
    }

    private fun releaseActiveVodEngineOnly(container: FrameLayout, keepUiController: Boolean) {
        if (!keepUiController) {
            vodUiController?.release()
            vodUiController = null
             aiSubtitleView = null
        }
        vodPlayerView?.let { oldPv ->
            oldPv.player = null
            if (keepUiController) {
                container.removeView(oldPv)
            }
        }
        vodPlayerView = null
        vodEngine?.release()
        vodEngine = null
        liveMotionSurfaceView?.let { mv ->
            runCatching { streamEngine?.player?.setVideoSurface(null) }
            mv.release()
        }
        liveMotionSurfaceView = null
        streamEngine?.let { prior ->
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
     * Live TV: Preserves ZeroStreamEngine 0ms refresh engine, FastDns, watchdog, AFR,
     * and switches cleanly between standard raw SurfaceView/TextureView and
     * LiveFrameMotionSurfaceView when experimental Frame Blending or 60fps Interpolation is enabled.
     */
    private fun startLiveTvPlayback(
        streamUri: Uri,
        headers: Map<String, String>,
        forceSoftwareAudio: Boolean = false,
        forceStereoPcm: Boolean = false,
        forceStandardSurface: Boolean = false,
        recoveryTier: Int = 0
    ) {
        streamUri.host?.let { FastDns.prewarm(it) }
        val container = rootContainer ?: return
        try {
            releaseActiveEngines(container)

            if (settings.autoFrameRate && afrHelper == null) {
                try {
                    afrHelper = AutoFrameRateHelper(this)
                } catch (e: Exception) {
                    Log.w(tag, "Failed to initialize AFR: ${e.message}")
                }
            }

            val stalkerCtx = activeStalkerContext
            val portalHost = stalkerCtx?.let { ctx ->
                val origin = StalkerPortalClient.extractPortalOrigin(ctx.endpointUrl ?: ctx.portalUrl)
                runCatching { Uri.parse(origin).host?.lowercase() }.getOrNull()
            }
            val initialCookies = StalkerPortalClient.getSessionCookiesForHost(portalHost)

            val engine = ZeroStreamEngine(
                context = this,
                settings = settings,
                extraHeaders = headers,
                isVodContent = false,
                forceSoftwareAudio = forceSoftwareAudio,
                forceStereoPcm = forceStereoPcm,
                recoveryTier = recoveryTier,
                liveCueBuffer = sharedLiveCueBuffer,
                onEngineRecoveryNeeded = { req ->
                    if (!isFinishing && !isDestroyed && recoveryTier < 2) {
                        Log.i(tag, "Live TV audio software fallback (${req.reason}) -> swAudio=${req.forceSoftwareAudio}, stereo=${req.forceStereoPcm}")
                        startLiveTvPlayback(
                            streamUri = activeStreamUri ?: streamUri,
                            headers = activeHeaders.ifEmpty { headers },
                            forceSoftwareAudio = req.forceSoftwareAudio,
                            forceStereoPcm = req.forceStereoPcm,
                            forceStandardSurface = forceStandardSurface,
                            recoveryTier = recoveryTier + 1
                        )
                    }
                },
                portalHost = portalHost,
                initialSessionCookies = initialCookies,
                onRefreshLiveSource = if (stalkerCtx != null) {
                    {
                        val currentCtx = activeStalkerContext ?: stalkerCtx
                        val staleUrl = activeStreamUri?.toString()
                        withContext(Dispatchers.IO) {
                            val db = ZenDatabaseHelper.getInstance(applicationContext)
                            val latestPortal = db.getStalkerPortalById(currentCtx.portalId) ?: currentCtx.toPortal()
                            val settingsMgr = PlayerUiSettingsManager(applicationContext)
                            val preferM3u8 = forceLiveM3u8Playback || settingsMgr.isLiveM3u8Enabled()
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
                                val finalUrl = settingsMgr
                                    .applyLiveM3u8Preference(freshUrl, isVod = false, forceM3u8 = forceLiveM3u8Playback)
                                val freshHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                                    portal = updatedPortal,
                                    streamUrl = finalUrl,
                                    includeLiveSessionAuth = true
                                )
                                activeStalkerContext = currentCtx.copy(
                                    endpointUrl = updatedPortal.endpointUrl,
                                    lastToken = updatedPortal.lastToken,
                                    watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(updatedPortal.id),
                                    stbModel = updatedPortal.stbModel
                                )
                                val parsedUri = Uri.parse(finalUrl)
                                activeStreamUri = parsedUri
                                activeHeaders = freshHeaders
                                parsedUri to freshHeaders
                            } else {
                                null
                            }
                        }
                    }
                } else null
            )
            streamEngine = engine
            val exoPlayer = engine.initPlayer()

            val motionMode = if (!forceStandardSurface) {
                activeLiveFrameMotionMode()
            } else {
                LiveFrameMotionMode.OFF
            }

            if (motionMode != LiveFrameMotionMode.OFF) {
                val motionView = LiveFrameMotionSurfaceView(
                    context = this,
                    mode = motionMode,
                    onSurfaceReady = { surface ->
                        if (!isFinishing && !isDestroyed && streamEngine === engine) {
                            exoPlayer.setVideoSurface(surface)
                        }
                    },
                    onFallbackToStandardSurface = { reason ->
                        Log.w(tag, "Live TV motion view fallback ($reason), reverting to standard SurfaceView")
                        if (!isFinishing && !isDestroyed && streamEngine === engine) {
                            startLiveTvPlayback(
                                streamUri = streamUri,
                                headers = headers,
                                forceSoftwareAudio = forceSoftwareAudio,
                                forceStereoPcm = forceStereoPcm,
                                forceStandardSurface = true,
                                recoveryTier = recoveryTier
                            )
                        }
                    }
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        android.view.Gravity.CENTER
                    )
                }
                liveMotionSurfaceView = motionView
                container.addView(motionView)
            } else if (settings.useSurfaceView) {
                val surfaceView = SurfaceView(this).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    isClickable = false
                    isFocusable = false
                    holder.setKeepScreenOn(true)
                    holder.setFormat(PixelFormat.OPAQUE)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            val fps = exoPlayer.videoFormat?.frameRate ?: 0f
                            if (settings.autoFrameRate && fps > 0f) {
                                afrHelper?.applyFrameRate(fps, holder.surface)
                            }
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                        override fun surfaceDestroyed(holder: SurfaceHolder) {}
                    })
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

            exoPlayer.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                        if ((videoSize.width > 1920 || videoSize.height > 1080) &&
                            liveMotionSurfaceView != null &&
                            PlayerStreamHelpers.isFhdOrSmallerDisplay(this@PlayerActivity)
                        ) {
                            bypassLiveMotionToSurfaceView(exoPlayer, container)
                        }
                        liveMotionSurfaceView?.setVideoSize(videoSize.width, videoSize.height)
                        adjustAspectRatio(
                            videoSize.width,
                            videoSize.height,
                            videoSize.pixelWidthHeightRatio
                        )
                        val rawFps = exoPlayer.videoFormat?.frameRate ?: 0f
                        if (liveMotionSurfaceView == null && settings.autoFrameRate && rawFps > 0f) {
                            afrHelper?.applyFrameRate(rawFps, rawSurfaceView?.holder?.surface)
                        }
                    }
                }
            })

            val mediaItem = engine.buildMediaItem(streamUri)
            engine.playStream(mediaItem)
            startStalkerKeepAliveIfNeeded()
        } catch (t: Throwable) {
            Log.e(tag, "Live TV playback error caught safely: ${t.message}", t)
            showStandaloneDismissDialog(t.localizedMessage ?: getString(R.string.vod_error_playback))
        }
    }

    private fun bypassMotionViewToHardwareSurface(exo: androidx.media3.exoplayer.ExoPlayer, pv: PlayerView) {
        val mv = liveMotionSurfaceView ?: return
        Log.i(tag, "4K stream on <=1080p display: switching seamlessly to HWC PlayerView for 60fps playback")
        liveMotionSurfaceView = null
        pv.visibility = View.VISIBLE
        pv.player = exo
        runCatching { rootContainer?.removeView(mv) }
        mv.release()
    }

    private fun bypassLiveMotionToSurfaceView(exo: androidx.media3.exoplayer.ExoPlayer, container: FrameLayout) {
        val mv = liveMotionSurfaceView ?: return
        Log.i(tag, "4K Live TV on <=1080p display: switching seamlessly to HWC SurfaceView for 60fps downscale")
        liveMotionSurfaceView = null
        val surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                android.view.Gravity.CENTER
            )
            isClickable = false
            isFocusable = false
            holder.setKeepScreenOn(true)
            holder.setFormat(PixelFormat.OPAQUE)
        }
        rawSurfaceView = surfaceView
        container.addView(surfaceView, 0)
        exo.setVideoSurfaceView(surfaceView)
        runCatching { container.removeView(mv) }
        mv.release()
    }

    private fun syncStalkerPlaybackHeaders(portal: StalkerPortal) {
        val streamUrl = activeStreamUri?.toString() ?: return
        val freshHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
            portal = portal,
            streamUrl = streamUrl,
            includeLiveSessionAuth = true
        )
        activeHeaders = freshHeaders
        val origin = StalkerPortalClient.extractPortalOrigin(portal.endpointUrl ?: portal.portalUrl)
        val portalHost = runCatching { Uri.parse(origin).host?.lowercase() }.getOrNull()
        streamEngine?.updateDynamicHeaders(freshHeaders, portalHost)
    }

    private fun startStalkerKeepAliveIfNeeded() {
        val ctx = activeStalkerContext ?: return
        if (isVodPlayback || isMatchPlayback) return
        if (stalkerKeepAliveJob?.isActive == true) return
        stalkerStoppedNotified = false

        stalkerKeepAliveJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(650L)
            if (!isActive) return@launch
            val db = ZenDatabaseHelper.getInstance(applicationContext)
            var currentPortal = db.getStalkerPortalById(ctx.portalId) ?: ctx.toPortal()
            val mediaItem = ctx.toMediaItem()
            currentPortal = stalkerPortalClient.notifyPlaybackStarted(
                portal = currentPortal,
                item = mediaItem,
                curPlayType = 1
            ) { hs ->
                db.updateStalkerPortalSession(currentPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
            }
            activeStalkerContext = ctx.copy(
                endpointUrl = currentPortal.endpointUrl,
                lastToken = currentPortal.lastToken,
                watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(currentPortal.id),
                stbModel = currentPortal.stbModel
            )
            if (currentPortal.endpointUrl != ctx.endpointUrl || currentPortal.lastToken != ctx.lastToken) {
                syncStalkerPlaybackHeaders(currentPortal)
            }
            var lastTelemetryElapsedMs = android.os.SystemClock.elapsedRealtime()

            while (isActive) {
                val wdSec = StalkerPortalClient.getWatchdogTimeoutSec(currentPortal.id)
                    .takeIf { it > 0 } ?: ctx.watchdogTimeoutSec
                val intervalMs = (wdSec / 2L).coerceIn(10L, 20L) * 1000L
                delay(intervalMs)
                if (!isActive) break
                try {
                    val priorToken = currentPortal.lastToken
                    currentPortal = stalkerPortalClient.sendWatchdogHeartbeat(
                        portal = currentPortal,
                        curPlayType = 1,
                        init = 0
                    ) { hs ->
                        db.updateStalkerPortalSession(currentPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
                    }
                    activeStalkerContext = (activeStalkerContext ?: ctx).copy(
                        endpointUrl = currentPortal.endpointUrl,
                        lastToken = currentPortal.lastToken,
                        watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(currentPortal.id),
                        stbModel = currentPortal.stbModel
                    )
                    if (currentPortal.lastToken != priorToken) {
                        syncStalkerPlaybackHeaders(currentPortal)
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastTelemetryElapsedMs >= 45_000L) {
                        lastTelemetryElapsedMs = now
                        currentPortal = stalkerPortalClient.sendLiveTelemetryPing(
                            portal = currentPortal,
                            item = mediaItem
                        ) { hs ->
                            db.updateStalkerPortalSession(currentPortal.id, hs.endpointUrl, hs.token, hs.stbModel)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(tag, "Stalker watchdog ping hiccup: ${t.message}")
                }
            }
        }
    }

    private fun notifyStalkerStoppedAsync() {
        val ctx = activeStalkerContext ?: return
        if (isVodPlayback || isMatchPlayback || stalkerStoppedNotified) return
        stalkerStoppedNotified = true
        val portalSnapshot = ctx.toPortal()
        val itemSnapshot = ctx.toMediaItem()
        val seqSnapshot = activeStalkerSessionSeq
        Thread({
            runCatching { stalkerPortalClient.notifyPlaybackStopped(portalSnapshot, seqSnapshot, itemSnapshot) }
        }, "stalker-stop-notify").apply { isDaemon = true }.start()
    }

    private fun releaseActiveEngines(container: FrameLayout) {
        matchResolveJob?.cancel()
        matchResolveJob = null
        matchUiController?.release()
        matchUiController = null
        liveMotionSurfaceView?.let { mv ->
            runCatching { matchEngine?.player?.setVideoSurface(null) }
            runCatching { streamEngine?.player?.setVideoSurface(null) }
            mv.release()
        }
        liveMotionSurfaceView = null
        matchEngine?.release()
        matchEngine = null
        vodUiController?.release()
        vodUiController = null
        vodPlayerView?.player = null
        vodPlayerView = null
        aiSubtitleView = null

        vodEngine?.release()
        vodEngine = null

        streamEngine?.let { prior ->
            rawSurfaceView?.let { runCatching { prior.player?.clearVideoSurfaceView(it) } }
            rawTextureView?.let { runCatching { prior.player?.clearVideoTextureView(it) } }
            prior.release()
        }
        streamEngine = null
        rawSurfaceView = null
        rawTextureView = null
        container.removeAllViews()
    }

    private fun showStandaloneDismissDialog(message: String) {
        if (isFinishing || isDestroyed) return
        runCatching { fallbackErrorDialog?.dismiss() }
        val dialog = AlertDialog.Builder(this, R.style.Theme_ZenTV_Dialog)
            .setTitle(getString(R.string.vod_error_playback))
            .setMessage(message)
            .setPositiveButton(getString(R.string.vod_dismiss)) { d, _ -> d.dismiss() }
            .create()
        fallbackErrorDialog = dialog
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
            androidx.core.content.ContextCompat.getColor(this, R.color.zen_gold)
        )
    }

    private fun setupCleanEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )

        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())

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

    private fun adjustAspectRatio(videoWidth: Int, videoHeight: Int, pixelWidthHeightRatio: Float) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val videoView: View = liveMotionSurfaceView ?: rawSurfaceView ?: rawTextureView ?: return

        videoView.post {
            val containerWidth = rootContainer?.width ?: 0
            val containerHeight = rootContainer?.height ?: 0
            if (containerWidth <= 0 || containerHeight <= 0) return@post

            val effectivePixelRatio = if (pixelWidthHeightRatio > 0f) pixelWidthHeightRatio else 1f
            val videoRatio = (videoWidth.toFloat() * effectivePixelRatio) / videoHeight.toFloat()
            val containerRatio = containerWidth.toFloat() / containerHeight.toFloat()

            val targetW: Int
            val targetH: Int
            if (videoRatio > containerRatio) {
                targetW = containerWidth
                targetH = (containerWidth / videoRatio).toInt()
            } else {
                targetW = (containerHeight * videoRatio).toInt()
                targetH = containerHeight
            }

            val lp = videoView.layoutParams as? FrameLayout.LayoutParams ?: return@post
            if (lp.width != targetW || lp.height != targetH || lp.gravity != android.view.Gravity.CENTER) {
                lp.width = targetW
                lp.height = targetH
                lp.gravity = android.view.Gravity.CENTER
                videoView.layoutParams = lp
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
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
        if (!isVodPlayback && !isMatchPlayback && streamEngine != null && activeStalkerContext != null) {
            startStalkerKeepAliveIfNeeded()
        }
    }

    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            if (isFinishing || isMatchPlayback) {
                releaseAllPlayers()
                if (isMatchPlayback && !isFinishing) {
                    finish()
                }
            } else {
                stalkerKeepAliveJob?.cancel()
                stalkerKeepAliveJob = null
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
        matchResolveJob?.cancel()
        matchResolveJob = null
        stalkerKeepAliveJob?.cancel()
        stalkerKeepAliveJob = null
        notifyStalkerStoppedAsync()
        runCatching { afrHelper?.restore() }
        runCatching { fallbackErrorDialog?.dismiss() }
        fallbackErrorDialog = null
        matchUiController?.release()
        matchUiController = null
        liveMotionSurfaceView?.let { mv ->
            runCatching { matchEngine?.player?.setVideoSurface(null) }
            runCatching { streamEngine?.player?.setVideoSurface(null) }
            mv.release()
        }
        liveMotionSurfaceView = null
        matchEngine?.release()
        matchEngine = null
        vodUiController?.release()
        vodUiController = null
        vodPlayerView?.player = null
        vodPlayerView = null
        vodEngine?.release()
        vodEngine = null
        streamEngine?.let { engine ->
            rawSurfaceView?.let { runCatching { engine.player?.clearVideoSurfaceView(it) } }
            rawTextureView?.let { runCatching { engine.player?.clearVideoTextureView(it) } }
            engine.release()
        }
        streamEngine = null
    }

    override fun onDestroy() {
        super.onDestroy()
        previousUncaughtHandler?.let { Thread.setDefaultUncaughtExceptionHandler(it) }
        previousUncaughtHandler = null
        releaseAllPlayers()
    }

    companion object {
        const val EXTRA_IS_VOD = "extra_is_vod"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE_URL = "extra_subtitle_url"
        const val EXTRA_STALKER_CONTEXT = "extra_stalker_context"
        const val EXTRA_FORCE_M3U8 = "extra_force_m3u8"
        const val EXTRA_IS_MATCH = "extra_is_match"
        const val EXTRA_MATCH_WATCH_URL = "extra_match_watch_url"
        const val EXTRA_MATCH_EXTERNAL_ID = "extra_match_external_id"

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
            title: String
        ) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_IS_MATCH, true)
                putExtra(EXTRA_MATCH_WATCH_URL, watchUrl)
                putExtra(EXTRA_MATCH_EXTERNAL_ID, externalMatchId)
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
