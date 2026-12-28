package com.example.player

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import androidx.core.content.res.ResourcesCompat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.TimeBar
import com.example.R
import com.example.ai.FastSubtitleTranslator
import com.example.ai.SubtitleCueNormalizer
import com.example.ai.SubtitleExtractor
import com.example.ai.SubtitleLanguage
import com.example.ai.TimedSubtitleCue
import com.example.ui.util.ArabicTypography
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion
import com.example.ui.util.ZenToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Formatter
import java.util.Locale

@OptIn(UnstableApi::class)
class VodPlayerUiController(
    private val activity: PlayerActivity,
    private val lifecycleScope: LifecycleCoroutineScope,
    private var playerView: PlayerView,
    private val controllerRoot: View,
    private val aiSubtitleView: SubtitleView,
    private val streamTitle: String,
    private val streamUri: Uri,
    private val headers: Map<String, String>,
    private val externalSubtitleUrl: String?,
    private val onClosePlayer: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val formatBuilder = StringBuilder()
    private val formatter = Formatter(formatBuilder, Locale.US)

    private val hudGroup: View = controllerRoot.findViewById(R.id.vod_hud_group)
    private val btnBack: View = controllerRoot.findViewById(R.id.btn_vod_back)
    private val tvTitle: TextView = controllerRoot.findViewById(R.id.tv_vod_title)
    private val btnDecoder: TextView = controllerRoot.findViewById(R.id.btn_vod_decoder)
    private val btnRew: ImageButton = controllerRoot.findViewById(R.id.btn_vod_rew)
    private val btnPlayPause: ImageButton = controllerRoot.findViewById(R.id.btn_vod_play_pause)
    private val btnFfwd: ImageButton = controllerRoot.findViewById(R.id.btn_vod_ffwd)
    private val tvPosition: TextView = controllerRoot.findViewById(R.id.tv_vod_position)
    private val tvDuration: TextView = controllerRoot.findViewById(R.id.tv_vod_duration)
    private val timeBar: DefaultTimeBar = controllerRoot.findViewById(R.id.vod_time_bar)
    private val btnSoundtrack: View = controllerRoot.findViewById(R.id.btn_vod_soundtrack)
    private val tvSoundtrackLabel: TextView = controllerRoot.findViewById(R.id.tv_vod_soundtrack_label)
    private val btnSubtitles: View = controllerRoot.findViewById(R.id.btn_vod_subtitles)
    private val tvSubtitlesLabel: TextView = controllerRoot.findViewById(R.id.tv_vod_subtitles_label)
    private val btnTranslate: View = controllerRoot.findViewById(R.id.btn_vod_ai_translate)
    private val tvTranslateLabel: TextView = controllerRoot.findViewById(R.id.tv_vod_ai_translate_label)
    private val pbTranslate: ProgressBar = controllerRoot.findViewById(R.id.pb_vod_ai_translate)
    private val tvSeekLeftIndicator: TextView? = controllerRoot.findViewById(R.id.tv_vod_seek_left_indicator)
    private val tvSeekRightIndicator: TextView? = controllerRoot.findViewById(R.id.tv_vod_seek_right_indicator)
    private val legacyErrorOverlay: View = controllerRoot.findViewById(R.id.vod_error_overlay)

    private var engine: VodExoPlayerEngine? = null
    private var attachedPlayer: Player? = null
    private var activeErrorDialog: AlertDialog? = null
    private var isScrubbing = false
    private var isDialogOpen = false
    private var isHudVisible = true
    private var lastKnownDurationMs: Long = 0L
    private var pendingSeekTargetMs: Long? = null
    private var pendingSeekSetAtMs: Long = 0L
    private var pendingDispatchedSeekMs: Long? = null
    private var lastSubtitleWasArabic: Boolean = false
    private var lastVideoWidth: Int = 0
    private var lastVideoHeight: Int = 0
    private var lastVideoPixelRatio: Float = 1f
    private var accumulatedLeftSeekSec = 0
    private var accumulatedRightSeekSec = 0
    private var dpadSeekDirection = 0
    private var dpadSeekHoldStartMs = 0L
    private var dpadSeekLastStepAtMs = 0L
    private var dpadSeekSessionDeltaSec = 0
    private var silentSeekUntilMs = 0L
    private var remoteTapDirection = 0
    private var remoteTapCount = 0
    private var remoteTapLastAtMs = 0L
    private var remoteTapBurstActive = false

    private var touchTapDirection = 0
    private var touchTapCount = 0
    private var touchTapLastAtMs = 0L
    private var touchTapBurstActive = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMovedBeyondSlop = false
    private var lastTouchDownTime = -1L
    private var lastTouchUpTime = -1L

    private val touchSingleTapToggleHudRunnable = Runnable {
        val shouldToggle = !touchTapBurstActive && touchTapCount == 1
        resetTouchTapState()
        if (shouldToggle) {
            if (isHudVisible) hideController() else showController(focusPlayPause = false)
        }
    }

    private val remoteSingleTapShowHudRunnable = Runnable {
        val shouldShow = !remoteTapBurstActive && remoteTapCount == 1 && !isControllerVisible()
        resetRemoteTapState()
        if (shouldShow) {
            showController(focusPlayPause = true)
        }
    }

    private val hideLeftSeekIndicatorRunnable = Runnable {
        accumulatedLeftSeekSec = 0
        if (remoteTapDirection < 0) resetRemoteTapState()
        if (touchTapDirection < 0) resetTouchTapState()
        fadeOutSeekBadge(tvSeekLeftIndicator)
    }
    private val hideRightSeekIndicatorRunnable = Runnable {
        accumulatedRightSeekSec = 0
        if (remoteTapDirection > 0) resetRemoteTapState()
        if (touchTapDirection > 0) resetTouchTapState()
        fadeOutSeekBadge(tvSeekRightIndicator)
    }

    private val dispatchPendingSeekRunnable = Runnable {
        val target = pendingDispatchedSeekMs ?: return@Runnable
        pendingDispatchedSeekMs = null
        val currentEngine = engine ?: return@Runnable
        val p = attachedPlayer ?: return@Runnable
        currentEngine.onSeekInitiated()
        runCatching { p.seekTo(target) }
    }

    private var activeLanguage: SubtitleLanguage? = null
    private var rawTimedCues: List<TimedSubtitleCue> = emptyList()
    private var displayedTranslatedCues: List<TimedSubtitleCue> = emptyList()
    private var lastNativeRenderedLines: List<String> = emptyList()
    private var lastDisplayedSubText: String? = null
    private var lastObservedBufferVersion: Int = -1
    private var isTranslating = false
    private var translationJob: Job? = null
    private var liveSyncJob: Job? = null

    private val hideHudRunnable = Runnable {
        if (!isDialogOpen && !isScrubbing && attachedPlayer?.isPlaying == true) {
            hideController()
        }
    }

    private val progressUpdateRunnable = object : Runnable {
        override fun run() {
            updateProgressAndTime()
            updateTranslatedSubtitleCueForCurrentPos()
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    init {
        legacyErrorOverlay.visibility = View.GONE
        btnDecoder.visibility = View.GONE
        btnTranslate.visibility = View.GONE
        tvSeekLeftIndicator?.visibility = View.GONE
        tvSeekRightIndicator?.visibility = View.GONE
        val isTvDevice = MobileScreenHelper.isTelevisionDevice(activity)
        btnRew.visibility = if (isTvDevice) View.VISIBLE else View.GONE
        btnFfwd.visibility = if (isTvDevice) View.VISIBLE else View.GONE
        if (!isTvDevice) {
            btnPlayPause.nextFocusLeftId = R.id.btn_vod_play_pause
            btnPlayPause.nextFocusRightId = R.id.btn_vod_play_pause
        }
        controllerRoot.isFocusable = false
        controllerRoot.isFocusableInTouchMode = false
        hudGroup.isClickable = false
        hudGroup.isFocusable = false
        makePlayerViewNonFocusable(playerView)
        ArabicTypography.setText(tvTitle, streamTitle.ifBlank { activity.getString(R.string.app_name) }, bold = true)
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        configureSubtitleViewAppearance(aiSubtitleView)
        configureSubtitleViewAppearance(playerView.subtitleView)
        playerView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                refreshSubtitleAppearance()
            }
        }

        // Always route VOD subtitles through our single non-overlapping overlay view
        playerView.subtitleView?.visibility = View.GONE
        aiSubtitleView.visibility = View.VISIBLE

        btnBack.setOnClickListener { onClosePlayer() }
        btnRew.setOnClickListener {
            resetHideTimer()
            performRelativeSeek(-10_000L)
        }
        btnFfwd.setOnClickListener {
            resetHideTimer()
            performRelativeSeek(10_000L)
        }
        btnPlayPause.setOnClickListener {
            resetHideTimer()
            togglePlayPause()
        }

        // Override Media3 DefaultTimeBar's duration/20 increment (e.g. 2:13 jumps) with fixed 30s
        // base step plus smooth animation-scale-independent progressive hold acceleration.
        timeBar.setKeyTimeIncrement(TV_SEEK_BASE_STEP_MS)
        timeBar.setOnKeyListener { _, keyCode, event ->
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> handleProgressiveDpadSeek(isForward = false, event = event)
                KeyEvent.KEYCODE_DPAD_RIGHT -> handleProgressiveDpadSeek(isForward = true, event = event)
                else -> false
            }
        }

        timeBar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                isScrubbing = true
                handler.removeCallbacks(hideHudRunnable)
                tvPosition.text = formatTimeMs(position)
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                tvPosition.text = formatTimeMs(position)
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                isScrubbing = false
                if (!canceled) {
                    handler.removeCallbacks(dispatchPendingSeekRunnable)
                    pendingDispatchedSeekMs = null
                    pendingSeekTargetMs = position.coerceAtLeast(0L)
                    pendingSeekSetAtMs = android.os.SystemClock.elapsedRealtime()
                    engine?.onSeekInitiated()
                    runCatching { attachedPlayer?.seekTo(position) }
                    timeBar.setPosition(position.coerceAtLeast(0L))
                    tvPosition.text = formatTimeMs(position)
                    onSeekCompleted(position * 1000L)
                }
                resetHideTimer()
            }
        })

        btnSoundtrack.setOnClickListener {
            resetHideTimer()
            showSoundtrackDialog()
        }
        btnSubtitles.setOnClickListener {
            resetHideTimer()
            showSubtitlesDialog()
        }
        btnTranslate.setOnClickListener {
            resetHideTimer()
            showLanguageSelectionDialog()
        }

        attachSurfaceGestures(playerView)
        attachSurfaceGestures(controllerRoot)

        handler.post(progressUpdateRunnable)
        showController(focusPlayPause = true)
    }

    private fun togglePlayPause() {
        val p = attachedPlayer ?: return
        runCatching {
            if (p.isPlaying) {
                p.pause()
            } else {
                if (p.playbackState == Player.STATE_ENDED) {
                    engine?.onSeekInitiated()
                    pendingSeekTargetMs = 0L
                    pendingSeekSetAtMs = SystemClock.elapsedRealtime()
                    p.seekTo(0L)
                }
                p.play()
            }
        }
        updatePlayPauseIcon()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachSurfaceGestures(target: View) {
        val touchSlopPx = android.view.ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        target.setOnClickListener(null)
        target.setOnTouchListener { view, event ->
            handleSurfaceTouchEvent(view, event, touchSlopPx)
            true
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun handleSurfaceTouchEvent(target: View, event: MotionEvent, touchSlopPx: Float = 24f): Boolean {
        val now = SystemClock.elapsedRealtime()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Deduplicate if both controllerRoot and playerView see the exact same pointer-down timestamp.
                if (event.downTime == lastTouchDownTime) return true
                lastTouchDownTime = event.downTime

                touchDownX = event.x
                touchDownY = event.y
                touchMovedBeyondSlop = false

                val width = target.width.coerceAtLeast(1)
                val ratio = event.x / width.toFloat()
                val dir = when {
                    ratio < 0.40f -> -1
                    ratio > 0.60f -> 1
                    else -> 0
                }
                handler.removeCallbacks(touchSingleTapToggleHudRunnable)

                val windowMs = if (touchTapBurstActive) {
                    SEEK_BURST_CONTINUE_WINDOW_MS
                } else {
                    TOUCH_MULTI_TAP_WINDOW_MS
                }
                if (dir != 0 && dir == touchTapDirection && (now - touchTapLastAtMs) <= windowMs) {
                    touchTapCount++
                    touchTapLastAtMs = now
                    touchTapBurstActive = true
                    silentSeekUntilMs = now + SILENT_SEEK_SUPPRESS_HUD_MS
                    if (isHudVisible) {
                        hideController()
                    }
                    performRelativeSeek(dir * 10_000L)
                    showDoubleTapSeekFeedback(isForward = dir > 0)
                    return true
                }

                if (dir != touchTapDirection && dir != 0) {
                    clearOppositeSeekIndicator(isForward = dir > 0)
                }
                touchTapDirection = dir
                touchTapCount = 1
                touchTapLastAtMs = now
                touchTapBurstActive = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - touchDownX
                val dy = event.y - touchDownY
                if (dx * dx + dy * dy > touchSlopPx * touchSlopPx) {
                    touchMovedBeyondSlop = true
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (event.downTime == lastTouchUpTime) return true
                lastTouchUpTime = event.downTime

                if (!touchMovedBeyondSlop && !touchTapBurstActive && touchTapCount == 1) {
                    if (touchTapDirection == 0) {
                        // Center tap has no double-tap seek: toggle HUD immediately with zero delay.
                        resetTouchTapState()
                        if (isHudVisible) hideController() else showController(focusPlayPause = false)
                    } else {
                        handler.removeCallbacks(touchSingleTapToggleHudRunnable)
                        handler.postDelayed(touchSingleTapToggleHudRunnable, TOUCH_MULTI_TAP_WINDOW_MS)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(touchSingleTapToggleHudRunnable)
                if (!touchTapBurstActive) {
                    resetTouchTapState()
                }
                return true
            }
        }
        return false
    }

    private fun clearOppositeSeekIndicator(isForward: Boolean) {
        if (isForward) {
            handler.removeCallbacks(hideLeftSeekIndicatorRunnable)
            accumulatedLeftSeekSec = 0
            tvSeekLeftIndicator?.animate()?.cancel()
            tvSeekLeftIndicator?.visibility = View.GONE
        } else {
            handler.removeCallbacks(hideRightSeekIndicatorRunnable)
            accumulatedRightSeekSec = 0
            tvSeekRightIndicator?.animate()?.cancel()
            tvSeekRightIndicator?.visibility = View.GONE
        }
    }

    private fun showDoubleTapSeekFeedback(isForward: Boolean) {
        val badge: TextView?
        val hideRunnable: Runnable
        val label: String
        if (isForward) {
            clearOppositeSeekIndicator(isForward = true)
            handler.removeCallbacks(hideRightSeekIndicatorRunnable)
            accumulatedRightSeekSec += 10
            badge = tvSeekRightIndicator
            hideRunnable = hideRightSeekIndicatorRunnable
            label = "+${accumulatedRightSeekSec}s"
        } else {
            clearOppositeSeekIndicator(isForward = false)
            handler.removeCallbacks(hideLeftSeekIndicatorRunnable)
            accumulatedLeftSeekSec += 10
            badge = tvSeekLeftIndicator
            hideRunnable = hideLeftSeekIndicatorRunnable
            label = "−${accumulatedLeftSeekSec}s"
        }
        if (badge != null) {
            val wasAlreadyVisible = badge.visibility == View.VISIBLE
            badge.animate().cancel()
            badge.text = label
            badge.alpha = 1f
            if (!wasAlreadyVisible) {
                badge.visibility = View.VISIBLE
                if (ValueAnimator.areAnimatorsEnabled()) {
                    badge.scaleX = 0.94f
                    badge.scaleY = 0.94f
                    badge.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(120L)
                        .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                        .start()
                } else {
                    badge.scaleX = 1f
                    badge.scaleY = 1f
                }
            } else {
                // Already visible during rapid multi-tap: update text immediately on frame without restarting scale anim.
                badge.scaleX = 1f
                badge.scaleY = 1f
            }
        }
        handler.postDelayed(hideRunnable, SEEK_BADGE_TIMEOUT_MS)
    }

    internal fun getPendingSeekTargetMs(): Long? = pendingSeekTargetMs

    private fun resetTouchTapState() {
        handler.removeCallbacks(touchSingleTapToggleHudRunnable)
        touchTapDirection = 0
        touchTapCount = 0
        touchTapLastAtMs = 0L
        touchTapBurstActive = false
    }

    private fun resetRemoteTapState() {
        handler.removeCallbacks(remoteSingleTapShowHudRunnable)
        remoteTapDirection = 0
        remoteTapCount = 0
        remoteTapLastAtMs = 0L
        remoteTapBurstActive = false
    }

    private fun fadeOutSeekBadge(badge: TextView?) {
        if (badge == null || badge.visibility != View.VISIBLE) return
        badge.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            badge.animate()
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                .withEndAction {
                    badge.visibility = View.GONE
                    badge.alpha = 1f
                }
                .start()
        } else {
            badge.visibility = View.GONE
            badge.alpha = 1f
        }
    }

    fun refreshSubtitleAppearance() {
        val useArabic = activeLanguage == SubtitleLanguage.ARABIC || lastSubtitleWasArabic
        configureSubtitleViewAppearance(aiSubtitleView, useArabicFont = useArabic)
        configureSubtitleViewAppearance(playerView.subtitleView, useArabicFont = useArabic)
        val activeText = lastDisplayedSubText
        if (activeText != null) {
            val cueBuilder = Cue.Builder().setText(activeText)
            if (resolvePortraitSubtitleTopPx() != null) {
                cueBuilder
                    .setLine(0f, Cue.LINE_TYPE_FRACTION)
                    .setLineAnchor(Cue.ANCHOR_TYPE_START)
            }
            aiSubtitleView.setCues(listOf(cueBuilder.build()))
        }
    }

    private fun resolveSubtitleTypeface(useArabicFont: Boolean): Typeface {
        return if (useArabicFont) {
            ArabicTypography.getCairoBold(activity) ?: Typeface.DEFAULT_BOLD
        } else {
            runCatching { ResourcesCompat.getFont(activity, R.font.space_grotesk_bold) }.getOrNull()
                ?: runCatching { ResourcesCompat.getFont(activity, R.font.space_grotesk) }.getOrNull()
                    ?.let { Typeface.create(it, Typeface.BOLD) }
                ?: Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
    }

    private fun isPhonePortraitMode(): Boolean =
        !MobileScreenHelper.isTelevisionDevice(activity) && MobileScreenHelper.isPortrait(activity)

    private fun resolvePortraitSubtitleTopPx(): Int? {
        if (!isPhonePortraitMode()) return null
        val dm = activity.resources.displayMetrics
        val w = playerView.width.takeIf { it > 0 } ?: dm.widthPixels
        val h = playerView.height.takeIf { it > 0 } ?: dm.heightPixels
        return computePortraitSubtitleTopPx(
            containerWidth = w,
            containerHeight = h,
            videoWidth = lastVideoWidth,
            videoHeight = lastVideoHeight,
            pixelRatio = lastVideoPixelRatio,
            density = dm.density
        )
    }

    private fun configureSubtitleViewAppearance(
        subView: SubtitleView?,
        useArabicFont: Boolean = false,
        forceInsideVideo: Boolean = false
    ) {
        if (subView == null) return
        lastSubtitleWasArabic = useArabicFont
        val isPhonePortrait = isPhonePortraitMode()
        val typeface = resolveSubtitleTypeface(useArabicFont)

        if (isPhonePortrait) {
            subView.setStyle(
                CaptionStyleCompat(
                    0xFFF4F1EA.toInt(),
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                    0xE6000000.toInt(),
                    typeface
                )
            )
            // In portrait phone mode, SubtitleView fractional sizing scales against full screen height
            // (~2400px), producing giant text. Use crisp fixed sp sizing with comfortable margins instead.
            subView.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, if (useArabicFont) 17f else 15f)
            val hPadPx = (24f * activity.resources.displayMetrics.density).toInt()
            val topPx = if (forceInsideVideo) null else resolvePortraitSubtitleTopPx()
            if (topPx != null) {
                subView.setBottomPaddingFraction(0f)
                subView.setPadding(hPadPx, topPx, hPadPx, 0)
            } else {
                subView.setBottomPaddingFraction(0.08f)
                subView.setPadding(hPadPx, 0, hPadPx, 0)
            }
            subView.setApplyEmbeddedStyles(false)
            return
        }

        // TV & phone landscape: crisp sharp black outline border and same Space Grotesk / Cairo Bold font
        subView.setStyle(
            CaptionStyleCompat(
                0xFFF4F1EA.toInt(),
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                typeface
            )
        )
        subView.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.08f)
        subView.setBottomPaddingFraction(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION)
        subView.setPadding(0, 0, 0, 0)
        subView.setApplyEmbeddedStyles(false)
    }

    private fun makePlayerViewNonFocusable(pv: PlayerView) {
        pv.isFocusable = false
        pv.isFocusableInTouchMode = false
        (pv as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    private fun isFocusInsideHud(): Boolean {
        val focused = activity.currentFocus ?: activity.window?.decorView?.findFocus() ?: return false
        var cur: View? = focused
        while (cur != null) {
            if (cur === hudGroup) return cur.isShown
            cur = cur.parent as? View
        }
        return false
    }

    private fun focusDefaultHudControl(): Boolean {
        val candidates = arrayOf(btnPlayPause, btnRew, btnFfwd, timeBar, btnBack, btnSoundtrack, btnSubtitles)
        for (v in candidates) {
            if (v.visibility == View.VISIBLE && v.isEnabled && v.isFocusable) {
                if (v.requestFocus()) return true
            }
        }
        return false
    }

    private fun ensureHudFocusOnTv(forcePlayPause: Boolean) {
        val isTvOrLandscape = MobileScreenHelper.isTelevisionDevice(activity) || !MobileScreenHelper.isPortrait(activity)
        if (!isTvOrLandscape) return
        if (!isHudVisible || hudGroup.visibility != View.VISIBLE) return
        if (forcePlayPause || !isFocusInsideHud()) {
            focusDefaultHudControl()
        }
    }

    fun updatePlayerView(newPlayerView: PlayerView) {
        this.playerView = newPlayerView
        makePlayerViewNonFocusable(newPlayerView)
        newPlayerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        configureSubtitleViewAppearance(newPlayerView.subtitleView)
        newPlayerView.subtitleView?.visibility = View.GONE
        aiSubtitleView.visibility = View.VISIBLE
        newPlayerView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                refreshSubtitleAppearance()
            }
        }
        attachSurfaceGestures(newPlayerView)
    }

    fun attachEngine(newEngine: VodExoPlayerEngine) {
        this.engine = newEngine
        val p = newEngine.player
        this.attachedPlayer = p

        p?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseIcon()
                if (isPlaying) {
                    if (isHudVisible) {
                        resetHideTimer()
                    }
                } else {
                    val currentPlayer = attachedPlayer
                    val ended = currentPlayer?.playbackState == Player.STATE_ENDED
                    val userActuallyPaused = currentPlayer == null || !currentPlayer.playWhenReady
                    val transientSeekBuffer = currentPlayer != null && currentPlayer.playWhenReady &&
                        (currentPlayer.playbackState == Player.STATE_BUFFERING ||
                            pendingSeekTargetMs != null ||
                            SystemClock.elapsedRealtime() < silentSeekUntilMs)
                    if (ended || (userActuallyPaused && !transientSeekBuffer)) {
                        // Only pop up the HUD when truly paused or ended — never during seek buffering.
                        showController(focusPlayPause = true)
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    pendingSeekTargetMs = null
                } else if (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_ENDED) {
                    if (playbackState == Player.STATE_ENDED) {
                        showController(focusPlayPause = true)
                    } else if (isControllerVisible()) {
                        ensureHudFocusOnTv(forcePlayPause = false)
                    }
                }
                updatePlayPauseIcon()
                updateProgressAndTime()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                    pendingSeekTargetMs = null
                }
                updateProgressAndTime()
            }

            override fun onTracksChanged(tracks: Tracks) {
                refreshTrackLabels()
            }

            override fun onCues(cueGroup: CueGroup) {
                handlePlayerCues(cueGroup)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    lastVideoWidth = videoSize.width
                    lastVideoHeight = videoSize.height
                    lastVideoPixelRatio = videoSize.pixelWidthHeightRatio.coerceAtLeast(0.01f)
                    refreshSubtitleAppearance()
                }
            }
        })

        p?.videoSize?.let { vs ->
            if (vs.width > 0 && vs.height > 0) {
                lastVideoWidth = vs.width
                lastVideoHeight = vs.height
                lastVideoPixelRatio = vs.pixelWidthHeightRatio.coerceAtLeast(0.01f)
            }
        }
        refreshSubtitleAppearance()
        updatePlayPauseIcon()
        refreshTrackLabels()
        updateProgressAndTime()
    }

    private fun handlePlayerCues(cueGroup: CueGroup) {
        if (activeLanguage != null) {
            // Translation mode renders strictly from translated non-overlapping cues;
            // never allow raw native text to paint over translated text.
            return
        }

        val cues = cueGroup.cues
        if (cues.isEmpty()) {
            lastNativeRenderedLines = emptyList()
            renderSingleSubtitleText(null)
            return
        }

        val bitmapCues = cues.filter { it.bitmap != null }
        if (bitmapCues.isNotEmpty()) {
            lastNativeRenderedLines = emptyList()
            lastDisplayedSubText = null
            configureSubtitleViewAppearance(aiSubtitleView, useArabicFont = false, forceInsideVideo = true)
            aiSubtitleView.setCues(listOf(bitmapCues.last()))
            return
        }

        val currentLines = extractDistinctCleanLines(cues)
        if (currentLines.isEmpty()) {
            lastNativeRenderedLines = emptyList()
            renderSingleSubtitleText(null)
            return
        }

        val resolvedLines = resolveNonOverlappingNativeLines(lastNativeRenderedLines, currentLines)
        lastNativeRenderedLines = resolvedLines
        renderSingleSubtitleText(resolvedLines.joinToString("\n"))
    }

    private fun renderSingleSubtitleText(text: String?) {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() }
        if (clean == lastDisplayedSubText) return
        lastDisplayedSubText = clean
        if (clean == null) {
            aiSubtitleView.setCues(emptyList())
        } else {
            val isArabicCue = activeLanguage == SubtitleLanguage.ARABIC || ArabicTypography.containsArabic(clean)
            configureSubtitleViewAppearance(aiSubtitleView, useArabicFont = isArabicCue)
            val cueBuilder = Cue.Builder().setText(clean)
            if (resolvePortraitSubtitleTopPx() != null) {
                // Anchor top of subtitle block right beneath the video frame so multi-line cues flow downward
                cueBuilder
                    .setLine(0f, Cue.LINE_TYPE_FRACTION)
                    .setLineAnchor(Cue.ANCHOR_TYPE_START)
            }
            aiSubtitleView.setCues(listOf(cueBuilder.build()))
        }
    }

    fun isControllerVisible(): Boolean = isHudVisible && hudGroup.visibility == View.VISIBLE

    fun showController(focusPlayPause: Boolean = true) {
        isHudVisible = true
        hudGroup.animate().cancel()
        ZenMotion.cancelViewZeroScale(hudGroup)
        val shouldFocus = focusPlayPause || !isFocusInsideHud()
        if (hudGroup.isLaidOut) {
            if (hudGroup.visibility != View.VISIBLE) {
                hudGroup.alpha = 0f
                hudGroup.visibility = View.VISIBLE
            }
            // Request focus immediately so rapid D-pad presses never hit a dead surface mid-fade
            if (shouldFocus) {
                ensureHudFocusOnTv(forcePlayPause = focusPlayPause)
            }
            if (ValueAnimator.areAnimatorsEnabled()) {
                hudGroup.animate()
                    .alpha(1f)
                    .setDuration(180L)
                    .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                    .withEndAction {
                        hudGroup.alpha = 1f
                        if (shouldFocus) {
                            ensureHudFocusOnTv(forcePlayPause = focusPlayPause)
                        }
                    }
                    .start()
            } else {
                val startAlpha = hudGroup.alpha
                val anim = ZenMotion.animateZeroScale(
                    durationMs = 180L,
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                    onUpdate = { _, p ->
                        hudGroup.alpha = startAlpha + (1f - startAlpha) * p
                    },
                    onEnd = {
                        hudGroup.alpha = 1f
                        if (shouldFocus) {
                            ensureHudFocusOnTv(forcePlayPause = focusPlayPause)
                        }
                    }
                )
                ZenMotion.trackViewZeroScale(hudGroup, anim)
            }
        } else {
            hudGroup.alpha = 1f
            hudGroup.visibility = View.VISIBLE
            if (shouldFocus) {
                ensureHudFocusOnTv(forcePlayPause = focusPlayPause)
            }
        }
        resetHideTimer()
    }

    fun hideController() {
        if (isDialogOpen || isScrubbing) return
        isHudVisible = false
        ZenMotion.cancelViewZeroScale(hudGroup)
        hudGroup.animate().cancel()
        if (hudGroup.isLaidOut && hudGroup.visibility == View.VISIBLE) {
            if (ValueAnimator.areAnimatorsEnabled()) {
                hudGroup.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                    .withEndAction {
                        if (!isHudVisible) {
                            hudGroup.visibility = View.GONE
                            hudGroup.alpha = 1f
                        }
                    }
                    .start()
            } else {
                val startAlpha = hudGroup.alpha
                val anim = ZenMotion.animateZeroScale(
                    durationMs = 180L,
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                    onUpdate = { _, p ->
                        hudGroup.alpha = startAlpha * (1f - p)
                    },
                    onEnd = {
                        if (!isHudVisible) {
                            hudGroup.visibility = View.GONE
                            hudGroup.alpha = 1f
                        }
                    }
                )
                ZenMotion.trackViewZeroScale(hudGroup, anim)
            }
        } else {
            hudGroup.visibility = View.GONE
            hudGroup.alpha = 1f
        }
        handler.removeCallbacks(hideHudRunnable)
    }

    private fun resetHideTimer() {
        handler.removeCallbacks(hideHudRunnable)
        if (isHudVisible && !isDialogOpen && !isScrubbing && attachedPlayer?.isPlaying == true) {
            handler.postDelayed(hideHudRunnable, HUD_TIMEOUT_MS)
        }
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (isControllerVisible()) {
                    hideController()
                } else {
                    onClosePlayer()
                }
            }
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_SPACE -> {
                    btnPlayPause.performClick()
                    showController(focusPlayPause = true)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    runCatching { attachedPlayer?.play() }
                    showController(focusPlayPause = false)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    runCatching { attachedPlayer?.pause() }
                    showController(focusPlayPause = true)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    silentSeekUntilMs = SystemClock.elapsedRealtime() + SILENT_SEEK_SUPPRESS_HUD_MS
                    performRelativeSeek(-10_000L)
                    showDoubleTapSeekFeedback(isForward = false)
                    if (isControllerVisible()) resetHideTimer()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    silentSeekUntilMs = SystemClock.elapsedRealtime() + SILENT_SEEK_SUPPRESS_HUD_MS
                    performRelativeSeek(10_000L)
                    showDoubleTapSeekFeedback(isForward = true)
                    if (isControllerVisible()) resetHideTimer()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!isControllerVisible()) {
                        return handleHiddenRemoteDpadTap(isForward = false, event = event)
                    }
                    resetHideTimer()
                    if (!isFocusInsideHud()) {
                        focusDefaultHudControl()
                        return true
                    }
                    return false
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!isControllerVisible()) {
                        return handleHiddenRemoteDpadTap(isForward = true, event = event)
                    }
                    resetHideTimer()
                    if (!isFocusInsideHud()) {
                        focusDefaultHudControl()
                        return true
                    }
                    return false
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MENU -> {
                    if (!isControllerVisible()) {
                        showController(focusPlayPause = true)
                        return true
                    }
                    resetHideTimer()
                    if (!isFocusInsideHud()) {
                        focusDefaultHudControl()
                        return true
                    }
                    return false
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (dpadSeekDirection != 0) {
                    resetDpadSeekSessionAndFlush()
                    return true
                }
                if (remoteTapDirection != 0) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Handles TV remote Left/Right taps when controls are hidden:
     * - 1 tap: waits briefly then opens player UI normally.
     * - 2 taps: seeks ±10s and shows the exact mobile double-tap pop-up (no HUD).
     * - 3 taps: seeks ±20s total, 4 taps: ±30s total, continuing ±10s per tap while active.
     * - Sustained hold (`repeatCount > 0`): delegates smoothly to progressive hold seeking.
     */
    @androidx.annotation.VisibleForTesting
    internal fun handleHiddenRemoteDpadTap(isForward: Boolean, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount in 1..4) {
            // Swallow brief physical/Bluetooth remote repeat bounce on a single press so 1 tap never seeks.
            return true
        }
        if (event.repeatCount >= 5) {
            resetRemoteTapState()
            silentSeekUntilMs = SystemClock.elapsedRealtime() + SILENT_SEEK_SUPPRESS_HUD_MS
            return handleProgressiveDpadSeek(isForward = isForward, event = event)
        }

        val now = SystemClock.elapsedRealtime()
        val dir = if (isForward) 1 else -1
        handler.removeCallbacks(remoteSingleTapShowHudRunnable)

        val windowMs = if (remoteTapBurstActive) {
            SEEK_BURST_CONTINUE_WINDOW_MS
        } else {
            TV_REMOTE_MULTI_TAP_WINDOW_MS
        }
        if (dir != remoteTapDirection || now - remoteTapLastAtMs > windowMs) {
            if (dir != remoteTapDirection) {
                clearOppositeSeekIndicator(isForward = isForward)
            }
            remoteTapDirection = dir
            remoteTapCount = 0
            remoteTapBurstActive = false
        }

        remoteTapCount++
        remoteTapLastAtMs = now

        if (remoteTapCount == 1) {
            handler.postDelayed(remoteSingleTapShowHudRunnable, TV_REMOTE_MULTI_TAP_WINDOW_MS)
            return true
        }

        remoteTapBurstActive = true
        silentSeekUntilMs = now + SILENT_SEEK_SUPPRESS_HUD_MS
        performRelativeSeek(dir * 10_000L)
        showDoubleTapSeekFeedback(isForward = isForward)
        return true
    }

    /**
     * Handles TV D-pad left/right seeking with a deterministic 30s single-tap step and
     * smooth hold/repeat acceleration (30s -> 45s -> 60s -> 90s -> 120s cap) driven strictly
     * by monotonic elapsedRealtime() so behavior is identical at 0x, 0.5x, and 1.0x animation scale.
     */
    @androidx.annotation.VisibleForTesting
    internal fun handleProgressiveDpadSeek(isForward: Boolean, event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            resetDpadSeekSessionAndFlush()
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false

        val now = SystemClock.elapsedRealtime()
        val dir = if (isForward) 1 else -1
        val isNewSession = event.repeatCount == 0 &&
            (dir != dpadSeekDirection || now - dpadSeekLastStepAtMs > TV_SEEK_HOLD_CONTINUE_WINDOW_MS)
        if (isNewSession) {
            dpadSeekDirection = dir
            dpadSeekHoldStartMs = now
            dpadSeekSessionDeltaSec = 0
        }

        val holdDurationMs = if (isNewSession) 0L else (now - dpadSeekHoldStartMs).coerceAtLeast(0L)
        val stepMs = computeProgressiveSeekStepMs(holdDurationMs)
        dpadSeekLastStepAtMs = now
        dpadSeekSessionDeltaSec += (stepMs / 1000L).toInt()

        performRelativeSeek(dir * stepMs)
        showProgressiveSeekBadge(isForward = isForward, totalSeconds = dpadSeekSessionDeltaSec)
        resetHideTimer()
        return true
    }

    private fun resetDpadSeekSessionAndFlush() {
        dpadSeekDirection = 0
        dpadSeekHoldStartMs = 0L
        dpadSeekLastStepAtMs = 0L
        dpadSeekSessionDeltaSec = 0
        if (pendingDispatchedSeekMs != null) {
            handler.removeCallbacks(dispatchPendingSeekRunnable)
            dispatchPendingSeekRunnable.run()
        }
        resetHideTimer()
    }

    private fun showProgressiveSeekBadge(isForward: Boolean, totalSeconds: Int) {
        val badge: TextView?
        val hideRunnable: Runnable
        val label = formatSeekDeltaLabel(totalSeconds, isForward)
        if (isForward) {
            handler.removeCallbacks(hideRightSeekIndicatorRunnable)
            badge = tvSeekRightIndicator
            hideRunnable = hideRightSeekIndicatorRunnable
        } else {
            handler.removeCallbacks(hideLeftSeekIndicatorRunnable)
            badge = tvSeekLeftIndicator
            hideRunnable = hideLeftSeekIndicatorRunnable
        }
        if (badge != null) {
            badge.animate().cancel()
            badge.text = label
            badge.visibility = View.VISIBLE
            badge.alpha = 1f
            badge.scaleX = 1f
            badge.scaleY = 1f
        }
        handler.postDelayed(hideRunnable, SEEK_BADGE_TIMEOUT_MS)
    }

    /**
     * Shows a consistent Obsidian Gold in-app error notification without ever crashing
     * or blocking D-pad navigation inside PlayerActivity.
     */
    fun showErrorDialog(message: String) {
        runCatching { activeErrorDialog?.dismiss() }
        activeErrorDialog = null
        isDialogOpen = false
        showController(focusPlayPause = true)
        val clean = message.trim()
        if (clean.isNotEmpty()) {
            ZenToast.show(activity, clean, ZenToast.LENGTH_LONG)
        }
    }

    fun getCurrentErrorDialog(): AlertDialog? = activeErrorDialog

    private fun updatePlayPauseIcon() {
        val playing = attachedPlayer?.isPlaying == true
        btnPlayPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun performRelativeSeek(deltaMs: Long) {
        val currentEngine = engine ?: return
        val p = attachedPlayer ?: return
        val basePos = pendingSeekTargetMs
            ?: runCatching { p.currentPosition.coerceAtLeast(0L) }.getOrNull()
            ?: 0L
        val rawDur = runCatching { p.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L }.getOrDefault(0L)
        val maxDur = if (rawDur > 0L) rawDur else lastKnownDurationMs
        if (!currentEngine.canSafelySeek() && maxDur <= 0L) return
        val maxTarget = when {
            maxDur > 1000L -> maxDur - 1000L
            maxDur > 0L -> maxDur
            else -> Long.MAX_VALUE
        }
        val target = (basePos + deltaMs).coerceIn(0L, maxTarget)
        pendingSeekTargetMs = target
        pendingSeekSetAtMs = android.os.SystemClock.elapsedRealtime()
        pendingDispatchedSeekMs = target
        tvPosition.text = formatTimeMs(target)
        timeBar.setPosition(target)
        // Coalesce rapid forward/backward taps so we fire one clean HTTP Range seek instead of thrashing sockets
        handler.removeCallbacks(dispatchPendingSeekRunnable)
        handler.postDelayed(dispatchPendingSeekRunnable, SEEK_COALESCE_DELAY_MS)
        updateProgressAndTime()
        updateTranslatedSubtitleCueForCurrentPos()
    }

    @androidx.annotation.VisibleForTesting
    internal fun updateProgressAndTime() {
        val p = attachedPlayer ?: return
        val liveDuration = runCatching { p.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L }.getOrDefault(0L)
        if (liveDuration > 0L) {
            lastKnownDurationMs = liveDuration
        }
        // Never wipe the seek bar duration to 0 during seek/recovery when Player temporarily reports TIME_UNSET
        val duration = if (liveDuration > 0L) liveDuration else lastKnownDurationMs

        val now = android.os.SystemClock.elapsedRealtime()
        val pending = pendingSeekTargetMs
        val usePending = pending != null && (now - pendingSeekSetAtMs < 6_000L)
        if (pending != null && !usePending) {
            pendingSeekTargetMs = null
        }

        val playerPos = runCatching { p.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
        val pos = if (usePending && pending != null) pending else playerPos
        val buffered = runCatching { p.bufferedPosition.coerceAtLeast(0L) }.getOrDefault(0L)

        if (!isScrubbing) {
            tvPosition.text = formatTimeMs(pos)
            timeBar.setPosition(pos)
        }
        if (duration > 0L) {
            tvDuration.text = formatTimeMs(duration)
            timeBar.setDuration(duration)
        }
        timeBar.setBufferedPosition(maxOf(buffered, if (usePending) pos else 0L))
    }

    private fun refreshTrackLabels() {
        val currentEngine = engine ?: return
        val audioTracks = currentEngine.getAudioTracks()
        val selectedAudio = audioTracks.firstOrNull { it.isSelected } ?: audioTracks.firstOrNull()
        btnSoundtrack.isSelected = selectedAudio != null && audioTracks.size > 1
        tvSoundtrackLabel.text = if (selectedAudio != null && selectedAudio.displayTitle.isNotBlank()) {
            "${activity.getString(R.string.vod_soundtrack)} · ${selectedAudio.displayTitle}"
        } else {
            activity.getString(R.string.vod_soundtrack)
        }

        val subTracks = currentEngine.getSubtitleTracks()
        val selectedSub = subTracks.firstOrNull { it.isSelected }
        btnSubtitles.isSelected = selectedSub != null
        tvSubtitlesLabel.text = if (selectedSub != null && selectedSub.displayTitle.isNotBlank()) {
            "${activity.getString(R.string.vod_subtitles)} · ${selectedSub.displayTitle}"
        } else {
            activity.getString(R.string.vod_subtitles)
        }

        updateTranslateButtonUi()
    }

    private fun showSoundtrackDialog() {
        val currentEngine = engine ?: return
        val rawTracks = currentEngine.getAudioTracks()
        if (rawTracks.isEmpty()) {
            showErrorDialog(activity.getString(R.string.vod_no_audio_tracks))
            return
        }

        val tracks = sortAudioTracksByPriority(rawTracks)
        val items = tracks.mapIndexed { idx, track ->
            val details = track.subtitle.ifBlank { "Track ${idx + 1}" }
            val compatTag = if (!track.isSupported) " [Unsupported]" else ""
            "${track.displayTitle} ($details$compatTag)"
        }.toTypedArray()

        val selectedIdx = tracks.indexOfFirst { it.isSelected }.coerceAtLeast(0)
        showThemedSelectionDialog(
            title = "Select Soundtrack (${tracks.size})",
            items = items,
            checkedIndex = selectedIdx
        ) { which ->
            val picked = tracks[which]
            currentEngine.selectAudioTrack(picked)
            refreshTrackLabels()
        }
    }

    private fun showSubtitlesDialog() {
        val currentEngine = engine ?: return
        val tracks = currentEngine.getSubtitleTracks()
        val labels = ArrayList<String>(tracks.size + 1)
        labels.add("Off")
        for (t in tracks) {
            labels.add(t.displayTitle + if (t.isBitmapBased) " (Image)" else "")
        }

        val checked = if (activeLanguage == null) {
            val selIdx = tracks.indexOfFirst { it.isSelected }
            if (selIdx >= 0) selIdx + 1 else 0
        } else {
            0
        }

        showThemedSelectionDialog(
            title = "Select Subtitles",
            items = labels.toTypedArray(),
            checkedIndex = checked
        ) { which ->
            disableLiveTranslation()
            if (which == 0) {
                currentEngine.selectSubtitleTrack(null)
                lastNativeRenderedLines = emptyList()
                renderSingleSubtitleText(null)
            } else {
                val track = tracks[which - 1]
                currentEngine.selectSubtitleTrack(track)
            }
            refreshTrackLabels()
        }
    }

    private fun showLanguageSelectionDialog() {
        val languages = SubtitleLanguage.entries
        val options = ArrayList<String>(languages.size + 1)
        languages.forEach { lang ->
            options.add("${lang.displayName} (${lang.shortBadge})")
        }
        if (activeLanguage != null) {
            options.add(activity.getString(R.string.vod_ai_turn_off))
        }

        val checkedIdx = activeLanguage?.let { languages.indexOf(it) } ?: -1
        showThemedSelectionDialog(
            title = "${activity.getString(R.string.vod_ai_pick_language)}\n${streamTitle.take(48)}",
            items = options.toTypedArray(),
            checkedIndex = checkedIdx
        ) { which ->
            if (which >= languages.size) {
                disableLiveTranslation()
            } else {
                startLiveTranslation(languages[which])
            }
        }
    }

    private fun startLiveTranslation(language: SubtitleLanguage) {
        val currentEngine = engine ?: return
        val subTracks = currentEngine.getSubtitleTracks()
        val bestTextTrack = SubtitleExtractor.selectBestSourceSubtitleTrack(subTracks)

        if (bestTextTrack == null && externalSubtitleUrl.isNullOrBlank() && currentEngine.liveCueBuffer.count() == 0) {
            val onlyBitmap = subTracks.any { it.isBitmapBased }
            val msg = if (onlyBitmap) {
                activity.getString(R.string.vod_bitmap_subs_error)
            } else {
                activity.getString(R.string.vod_no_text_subs_error)
            }
            showErrorDialog(msg)
            return
        }

        translationJob?.cancel()
        liveSyncJob?.cancel()
        activeLanguage = language
        lastNativeRenderedLines = emptyList()
        lastDisplayedSubText = null
        configureSubtitleViewAppearance(aiSubtitleView, useArabicFont = (language == SubtitleLanguage.ARABIC))
        aiSubtitleView.setCues(emptyList())

        // Ensure player subtitle demuxing feeds already-buffered subtitle samples into liveCueBuffer
        if (bestTextTrack != null && !bestTextTrack.isSelected) {
            currentEngine.selectSubtitleTrack(bestTextTrack)
        }

        isTranslating = true
        updateTranslateButtonUi()

        val initialSnapshot = currentEngine.liveCueBuffer.snapshotAll()
        lastObservedBufferVersion = currentEngine.liveCueBuffer.version
        if (initialSnapshot.isNotEmpty()) {
            rawTimedCues = initialSnapshot
            displayedTranslatedCues = FastSubtitleTranslator.applyCachedOnly(initialSnapshot, language)
            updateTranslatedSubtitleCueForCurrentPos()
        }

        val okHttp = currentEngine.subtitleHttpClient
        val streamMeta = currentEngine.latestStreamMetadata
        val urlLower = streamUri.toString().lowercase(Locale.US)
        val canExtractFullFast = !externalSubtitleUrl.isNullOrBlank() ||
            urlLower.contains(".m3u8") ||
            urlLower.contains("extension=m3u8") ||
            urlLower.contains("/hls/") ||
            urlLower.endsWith(".srt") ||
            urlLower.endsWith(".vtt") ||
            urlLower.endsWith(".ass") ||
            streamUri.scheme.equals("file", ignoreCase = true) ||
            streamUri.scheme.equals("content", ignoreCase = true) ||
            streamMeta?.acceptsByteRanges == true

        translationJob = lifecycleScope.launch {
            try {
                // Phase 1: Translate whatever cues are already buffered around current playhead immediately (~50-100ms)
                val anchorUs = getCurrentPosUs()
                val bufferedNow = currentEngine.liveCueBuffer.snapshotAll()
                if (bufferedNow.isNotEmpty()) {
                    mergeRawCues(bufferedNow)
                    FastSubtitleTranslator.streamTranslateFromPosition(
                        cues = rawTimedCues,
                        anchorPositionUs = anchorUs,
                        targetLanguage = language
                    ) {
                        if (activeLanguage == language) {
                            refreshDisplayedCuesFromCache(language)
                        }
                    }
                }

                // Phase 2: Lightweight full-track extraction ONLY when fast/non-disruptive (external, HLS, local, or Range-supported)
                if (canExtractFullFast) {
                    val extracted = runCatching {
                        SubtitleExtractor.extractAllSubtitlesDetailed(
                            context = activity,
                            streamUri = streamUri,
                            headers = currentEngine.sanitizedHeaders.ifEmpty { headers },
                            preferredLanguage = bestTextTrack?.languageCode,
                            externalSubtitleUrl = externalSubtitleUrl,
                            liveBuffer = currentEngine.liveCueBuffer,
                            httpClient = okHttp,
                            streamMetadata = streamMeta
                        ).cues
                    }.getOrDefault(emptyList())

                    if (extracted.isNotEmpty() && activeLanguage == language) {
                        mergeRawCues(extracted)
                        FastSubtitleTranslator.streamTranslateFromPosition(
                            cues = rawTimedCues,
                            anchorPositionUs = getCurrentPosUs(),
                            targetLanguage = language
                        ) {
                            if (activeLanguage == language) {
                                refreshDisplayedCuesFromCache(language)
                            }
                        }
                    }
                }

                isTranslating = false
                if (activeLanguage == language) {
                    refreshDisplayedCuesFromCache(language)
                    startRealTimeBufferWatcher(language)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                isTranslating = false
                if (activeLanguage == language) {
                    updateTranslateButtonUi()
                    startRealTimeBufferWatcher(language)
                }
            }
        }
    }

    private fun onSeekCompleted(newPosUs: Long) {
        val lang = activeLanguage ?: return
        updateTranslatedSubtitleCueForCurrentPos()
        val cues = rawTimedCues
        if (cues.isEmpty()) return

        // Prioritize translating any uncached cues at the new seek target immediately
        val urgentSlice = cues.filter { cue ->
            cue.endUs >= newPosUs &&
                cue.startUs <= newPosUs + 20_000_000L &&
                FastSubtitleTranslator.getCachedLine(cue.text, lang) == null
        }.take(10).map { it.text }

        if (urgentSlice.isNotEmpty()) {
            lifecycleScope.launch {
                runCatching { FastSubtitleTranslator.translateBatch(urgentSlice, lang) }
                if (activeLanguage == lang) {
                    refreshDisplayedCuesFromCache(lang)
                }
            }
        }
    }

    /**
     * Watches ExoPlayer's demux buffer (`liveCueBuffer`) every 250ms while playing so newly demuxed
     * cues are micro-batch translated well ahead of their display start time — zero delay even on
     * rapid back-to-back dialogue.
     */
    private fun startRealTimeBufferWatcher(language: SubtitleLanguage) {
        liveSyncJob?.cancel()
        val currentEngine = engine ?: return
        liveSyncJob = lifecycleScope.launch {
            while (isActive && activeLanguage == language) {
                val ver = currentEngine.liveCueBuffer.version
                val posUs = getCurrentPosUs()
                if (ver != lastObservedBufferVersion) {
                    lastObservedBufferVersion = ver
                    val snap = currentEngine.liveCueBuffer.snapshotAll()
                    if (snap.isNotEmpty()) {
                        mergeRawCues(snap)
                    }
                }

                val lookaheadUncached = rawTimedCues.filter { cue ->
                    cue.endUs >= posUs - 1_000_000L &&
                        cue.startUs <= posUs + LOOKAHEAD_WINDOW_US &&
                        FastSubtitleTranslator.getCachedLine(cue.text, language) == null
                }.take(12).map { it.text }

                if (lookaheadUncached.isNotEmpty()) {
                    FastSubtitleTranslator.translateBatch(lookaheadUncached, language)
                    if (activeLanguage == language) {
                        refreshDisplayedCuesFromCache(language)
                    }
                }
                delay(250L)
            }
        }
    }

    private fun mergeRawCues(incoming: List<TimedSubtitleCue>) {
        if (incoming.isEmpty()) return
        rawTimedCues = if (rawTimedCues.isEmpty()) {
            SubtitleCueNormalizer.normalizeNonOverlapping(incoming)
        } else {
            SubtitleCueNormalizer.normalizeNonOverlapping(rawTimedCues + incoming)
        }
    }

    private fun refreshDisplayedCuesFromCache(language: SubtitleLanguage) {
        val hydrated = FastSubtitleTranslator.applyCachedOnly(rawTimedCues, language)
        displayedTranslatedCues = hydrated
        updateTranslateButtonUi()
        updateTranslatedSubtitleCueForCurrentPos()
    }

    private fun disableLiveTranslation() {
        translationJob?.cancel()
        liveSyncJob?.cancel()
        isTranslating = false
        activeLanguage = null
        rawTimedCues = emptyList()
        displayedTranslatedCues = emptyList()
        lastDisplayedSubText = null
        configureSubtitleViewAppearance(aiSubtitleView, useArabicFont = false)
        aiSubtitleView.setCues(emptyList())
        updateTranslateButtonUi()
    }

    private fun getCurrentPosUs(): Long {
        val p = attachedPlayer ?: return 0L
        return runCatching { p.currentPosition.coerceAtLeast(0L) * 1000L }.getOrDefault(0L)
    }

    private fun updateTranslatedSubtitleCueForCurrentPos() {
        val lang = activeLanguage ?: return
        val currentEngine = engine
        if (currentEngine != null && currentEngine.liveCueBuffer.version != lastObservedBufferVersion) {
            lastObservedBufferVersion = currentEngine.liveCueBuffer.version
            val snap = currentEngine.liveCueBuffer.snapshotAll()
            if (snap.isNotEmpty()) {
                mergeRawCues(snap)
                displayedTranslatedCues = FastSubtitleTranslator.applyCachedOnly(rawTimedCues, lang)
            }
        }

        val cues = displayedTranslatedCues
        if (cues.isEmpty()) return

        val posUs = getCurrentPosUs()
        val activeText = findSingleCueAtTime(cues, posUs)
        renderSingleSubtitleText(activeText)
    }

    private fun updateTranslateButtonUi() {
        btnTranslate.visibility = View.GONE
        pbTranslate.visibility = View.GONE
        btnTranslate.isSelected = false
    }

    private fun showThemedSelectionDialog(
        title: String,
        items: Array<String>,
        checkedIndex: Int,
        onSelected: (Int) -> Unit
    ) {
        isDialogOpen = true
        handler.removeCallbacks(hideHudRunnable)

        val inflater = LayoutInflater.from(activity)
        val contentView = inflater.inflate(R.layout.dialog_vod_track_picker, null)
        val tvPickerTitle = contentView.findViewById<TextView>(R.id.tv_vod_picker_title)
        val scrollView = contentView.findViewById<ScrollView>(R.id.sv_vod_picker_items)
        val itemsContainer = contentView.findViewById<LinearLayout>(R.id.ll_vod_picker_items)
        val btnClose = contentView.findViewById<TextView>(R.id.btn_vod_picker_close)

        tvPickerTitle.text = title
        val goldColor = ContextCompat.getColor(activity, R.color.zen_gold)
        val primaryColor = ContextCompat.getColor(activity, R.color.zen_text_primary)

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setView(contentView)
            .setOnDismissListener {
                isDialogOpen = false
                MobileScreenHelper.applyPlayerImmersiveFullscreen(activity.window, activity)
                resetHideTimer()
            }
            .create()

        var viewToFocus: View? = null
        items.forEachIndexed { index, label ->
            val row = inflater.inflate(R.layout.item_vod_track_option, itemsContainer, false)
            val dot = row.findViewById<View>(R.id.v_track_dot)
            val tvLabel = row.findViewById<TextView>(R.id.tv_track_title)
            val isSelected = index == checkedIndex

            row.isSelected = isSelected
            dot.isSelected = isSelected
            tvLabel.text = label
            tvLabel.setTextColor(if (isSelected) goldColor else primaryColor)
            tvLabel.setTypeface(tvLabel.typeface, if (isSelected) Typeface.BOLD else Typeface.NORMAL)

            row.setOnClickListener {
                dialog.dismiss()
                onSelected(index)
            }
            itemsContainer.addView(row)
            if (isSelected || viewToFocus == null) {
                viewToFocus = row
            }
        }

        btnClose.setOnClickListener { dialog.dismiss() }

        val dm = activity.resources.displayMetrics
        val targetW = minOf((420 * dm.density).toInt(), (dm.widthPixels * 0.88f).toInt())
        val isPortrait = MobileScreenHelper.isPortrait(activity)
        val maxDialogH = (dm.heightPixels * (if (isPortrait) 0.60f else 0.72f)).toInt()
        val chromeOverhead = (132f * dm.density).toInt()
        val maxListH = (maxDialogH - chromeOverhead).coerceAtLeast((120f * dm.density).toInt())
        val listWidth = (targetW - (40f * dm.density).toInt()).coerceAtLeast(1)
        itemsContainer.measure(
            View.MeasureSpec.makeMeasureSpec(listWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        if (scrollView != null) {
            val lp = scrollView.layoutParams
            lp.height = if (itemsContainer.measuredHeight > maxListH) {
                maxListH
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            scrollView.layoutParams = lp
        }

        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { win ->
            win.setBackgroundDrawableResource(android.R.color.transparent)
            MobileScreenHelper.applyPlayerImmersiveFullscreen(win, activity)
            win.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        viewToFocus?.post { viewToFocus?.requestFocus() }
    }

    private fun formatTimeMs(timeMs: Long): String {
        val totalSeconds = (timeMs.coerceAtLeast(0L) + 500L) / 1000L
        val seconds = totalSeconds % 60
        val minutes = (totalSeconds / 60) % 60
        val hours = totalSeconds / 3600
        formatBuilder.setLength(0)
        return if (hours > 0) {
            formatter.format("%d:%02d:%02d", hours, minutes, seconds).toString()
        } else {
            formatter.format("%02d:%02d", minutes, seconds).toString()
        }
    }

    fun release() {
        resetRemoteTapState()
        resetTouchTapState()
        pendingDispatchedSeekMs = null
        translationJob?.cancel()
        liveSyncJob?.cancel()
        runCatching { activeErrorDialog?.dismiss() }
        activeErrorDialog = null
        handler.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val HUD_TIMEOUT_MS = 4500L
        private const val TICK_INTERVAL_MS = 100L
        private const val SEEK_COALESCE_DELAY_MS = 75L
        private const val SEEK_BADGE_TIMEOUT_MS = 600L
        private const val SEEK_BURST_CONTINUE_WINDOW_MS = 750L
        private const val TOUCH_MULTI_TAP_WINDOW_MS = 260L
        private const val SILENT_SEEK_SUPPRESS_HUD_MS = 4_500L
        const val TV_REMOTE_MULTI_TAP_WINDOW_MS = 260L
        private const val LOOKAHEAD_WINDOW_US = 25_000_000L
        const val TV_SEEK_BASE_STEP_MS = 30_000L
        const val TV_SEEK_MAX_STEP_MS = 120_000L
        const val TV_SEEK_HOLD_CONTINUE_WINDOW_MS = 450L

        /**
         * Animation-scale-independent seek ramp for TV D-pad scrubbing:
         * single tap is always 30s, sustained hold ramps smoothly up to a safe 120s cap.
         */
        internal fun computeProgressiveSeekStepMs(holdDurationMs: Long): Long = when {
            holdDurationMs < 900L -> TV_SEEK_BASE_STEP_MS
            holdDurationMs < 2_000L -> 45_000L
            holdDurationMs < 3_500L -> 60_000L
            holdDurationMs < 5_500L -> 90_000L
            else -> TV_SEEK_MAX_STEP_MS
        }

        internal fun formatSeekDeltaLabel(totalSeconds: Int, isForward: Boolean): String {
            val secs = totalSeconds.coerceAtLeast(0)
            val sign = if (isForward) "+" else "−"
            return if (secs >= 60) {
                val mins = secs / 60
                val rem = secs % 60
                "$sign$mins:${rem.toString().padStart(2, '0')}"
            } else {
                "$sign${secs}s"
            }
        }

        /**
         * Returns AT MOST ONE active subtitle string for [posUs].
         * Assumes [cues] are normalized chronologically with zero overlap; if two cues ever tie
         * on start time or edge boundary, picks the newest started cue so old subtitles immediately
         * vanish when the next subtitle arrives.
         */
        internal fun findSingleCueAtTime(cues: List<TimedSubtitleCue>, posUs: Long): String? {
            if (cues.isEmpty()) return null
            var lo = 0
            var hi = cues.lastIndex
            var candidate = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (cues[mid].startUs <= posUs) {
                    candidate = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            if (candidate < 0) return null
            val cue = cues[candidate]
            return if (posUs >= cue.startUs && posUs < cue.endUs) cue.text else null
        }

        internal fun extractDistinctCleanLines(cues: List<Cue>): List<String> {
            val out = ArrayList<String>(cues.size)
            for (c in cues) {
                val clean = SubtitleCueNormalizer.cleanText(c.text?.toString().orEmpty())
                if (clean.isEmpty()) continue
                for (line in clean.lines()) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty() && !out.contains(trimmed)) {
                        out.add(trimmed)
                    }
                }
            }
            return out
        }

        /**
         * When Media3 merges overlapping cues in a single CueGroup, drop any previously shown lines
         * whenever fresh lines appear so older subtitles disappear immediately without overlapping.
         */
        internal fun resolveNonOverlappingNativeLines(
            previousLines: List<String>,
            currentLines: List<String>
        ): List<String> {
            if (currentLines.isEmpty()) return emptyList()
            if (previousLines.isEmpty()) return currentLines
            val fresh = currentLines.filterNot { it in previousLines }
            return if (fresh.isNotEmpty()) fresh else currentLines
        }

        /**
         * Computes the Y pixel coordinate just below the centered RESIZE_MODE_FIT video frame
         * in portrait phone mode. Returns null when insufficient vertical space remains below the video
         * so cues fall back safely inside the bottom of the frame.
         */
        internal fun computePortraitSubtitleTopPx(
            containerWidth: Int,
            containerHeight: Int,
            videoWidth: Int,
            videoHeight: Int,
            pixelRatio: Float,
            density: Float
        ): Int? {
            if (containerWidth <= 0 || containerHeight <= 0) return null
            val aspect = if (videoWidth > 0 && videoHeight > 0) {
                (videoWidth.toFloat() * pixelRatio.coerceAtLeast(0.01f)) / videoHeight.toFloat()
            } else {
                16f / 9f
            }
            val renderedVideoHeight = minOf(containerHeight.toFloat(), containerWidth.toFloat() / aspect)
            val videoBottomY = (containerHeight.toFloat() + renderedVideoHeight) / 2f
            val spaceBelow = (containerHeight.toFloat() - videoBottomY).coerceAtLeast(0f)
            val minSpaceBelowPx = 64f * density
            if (spaceBelow < minSpaceBelowPx) return null
            val gapPx = 12f * density
            return (videoBottomY + gapPx).toInt().coerceAtMost((containerHeight - minSpaceBelowPx * 0.5f).toInt())
        }

        /**
         * Soundtrack language priority requested by user:
         * 0 = Turkish, 1 = Arabic, 2 = English, 3 = all other languages.
         */
        internal fun audioLanguagePriority(languageCode: String?, displayTitle: String?): Int {
            val lang = languageCode?.trim()?.lowercase(Locale.US).orEmpty()
            val title = displayTitle?.trim()?.lowercase(Locale.US).orEmpty()
            return when {
                lang == "tr" || lang.startsWith("tr-") || lang.startsWith("tr_") ||
                    lang == "tur" ||
                    title.contains("turkish") || title.contains("türkçe") || title.contains("turkce") -> 0
                lang == "ar" || lang.startsWith("ar-") || lang.startsWith("ar_") ||
                    lang == "ara" ||
                    title.contains("arabic") || title.contains("العربية") || title.contains("عربي") -> 1
                lang == "en" || lang.startsWith("en-") || lang.startsWith("en_") ||
                    lang == "eng" ||
                    title.contains("english") || title.contains("ingilizce") -> 2
                else -> 3
            }
        }

        internal fun sortAudioTracksByPriority(tracks: List<VodAudioTrack>): List<VodAudioTrack> =
            tracks.withIndex()
                .sortedWith(
                    compareBy(
                        { audioLanguagePriority(it.value.format.language, it.value.displayTitle) },
                        { it.index }
                    )
                )
                .map { it.value }
    }
}
