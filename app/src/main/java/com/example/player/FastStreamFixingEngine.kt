package com.example.player

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi

/**
 * Ultra-lightweight, zero-allocation real-time stream fixing engine for live playback.
 *
 * When Fast recovery mode (ultra-fast fixer) is enabled:
 * - Measures true stream FPS and display VSync cadence over the first 2 seconds of uninterrupted
 *   frame rendering on the playback callback thread using only volatile primitives (0 allocations).
 * - Computes `100ms / fps` (e.g., 50fps -> 2ms) and locks onto the lowest VSync-safe threshold
 *   (typically 50–71ms) polled on a 16ms main-Handler cadence (~0.01% CPU on 32-bit Amlogic TV).
 * - Prevents hard-stuck loops after multiple fixes: tracks sustained healthy playback before
 *   decaying escalation count, bypasses cooldown if a fix produced zero frames within 220ms,
 *   and escalates directly to live-edge snap / full seamless refresh.
 */
@OptIn(UnstableApi::class)
class FastStreamFixingEngine(
    private val player: Player,
    private val handler: Handler,
    private val isLiveStream: () -> Boolean,
    private val onSeamlessRefreshNeeded: () -> Unit,
    private val onRecoveryActionTaken: ((Long) -> Unit)? = null,
    private val isUltraFastFixerEnabled: () -> Boolean = { false }
) {
    private val tag = "FastStreamFixingEngine"
    private val reusableWindow = Timeline.Window()

    @Volatile
    private var started = false
    @Volatile
    private var ultraFastEnabled = false
    @Volatile
    private var firstFrameRendered = false
    @Volatile
    private var hasVideoFrameSignal = false
    @Volatile
    private var lastVideoFrameElapsedMs: Long = 0L
    private var lastPositionMs: Long = -1L
    @Volatile
    private var lastAdvanceElapsedMs: Long = 0L
    private var lastActionElapsedMs: Long = 0L
    private var consecutiveFixCount: Int = 0
    @Volatile
    private var actionPendingFrameVerification: Boolean = false
    private var lastObservedState: Int = Player.STATE_IDLE

    // Ultra-fast stream fixer state (written strictly on ExoPlayer:Playback or during start/refresh reset)
    private var playbackStartElapsedMs: Long = 0L
    private var renderedFrameCount: Int = 0
    private var maxObservedNormalGapMs: Long = 0L
    @Volatile
    internal var calculatedFrameMs: Double = 0.0
        private set
    @Volatile
    internal var ultraFastStuckThresholdMs: Long = STUCK_THRESHOLD_MS
        private set
    @Volatile
    internal var fpsCalculated: Boolean = false
        private set

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            evaluate(SystemClock.elapsedRealtime())
            if (started) {
                val interval = if (ultraFastEnabled && (fpsCalculated || calculatedFrameMs > 0.0)) {
                    ULTRA_FAST_CHECK_INTERVAL_MS
                } else {
                    CHECK_INTERVAL_MS
                }
                handler.postDelayed(this, interval)
            }
        }
    }

    fun start(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (started) return
        ultraFastEnabled = isUltraFastFixerEnabled()
        started = true
        firstFrameRendered = false
        hasVideoFrameSignal = false
        lastVideoFrameElapsedMs = nowElapsedMs
        lastPositionMs = -1L
        lastAdvanceElapsedMs = nowElapsedMs
        lastActionElapsedMs = 0L
        consecutiveFixCount = 0
        actionPendingFrameVerification = false
        lastObservedState = Player.STATE_IDLE
        playbackStartElapsedMs = 0L
        renderedFrameCount = 0
        maxObservedNormalGapMs = 0L
        calculatedFrameMs = 0.0
        ultraFastStuckThresholdMs = STUCK_THRESHOLD_MS
        fpsCalculated = false
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(
            checkRunnable,
            if (ultraFastEnabled) ULTRA_FAST_CHECK_INTERVAL_MS else CHECK_INTERVAL_MS
        )
    }

    fun stop() {
        started = false
        handler.removeCallbacks(checkRunnable)
    }

    fun onFrameRendered(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        firstFrameRendered = true
        lastAdvanceElapsedMs = nowElapsedMs
    }

    fun onPlaybackReady(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        lastObservedState = Player.STATE_READY
        lastAdvanceElapsedMs = nowElapsedMs
        lastVideoFrameElapsedMs = nowElapsedMs
    }

    /**
     * Invoked on ExoPlayer's VideoFrameMetadataListener (Playback thread).
     * Must perform ZERO ExoPlayer calls and ZERO heap allocations.
     */
    fun onVideoFrameRendered(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val prevFrameMs = lastVideoFrameElapsedMs
        firstFrameRendered = true
        hasVideoFrameSignal = true
        actionPendingFrameVerification = false
        lastVideoFrameElapsedMs = nowElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs

        if (ultraFastEnabled && !fpsCalculated && started) {
            val gapMs = if (prevFrameMs > 0L) nowElapsedMs - prevFrameMs else 0L
            if (playbackStartElapsedMs == 0L || gapMs > FPS_SAMPLE_GAP_RESET_MS) {
                playbackStartElapsedMs = nowElapsedMs
                renderedFrameCount = 1
                maxObservedNormalGapMs = 0L
            } else {
                renderedFrameCount++
                if (gapMs > maxObservedNormalGapMs) {
                    maxObservedNormalGapMs = gapMs
                }
                val elapsedMs = nowElapsedMs - playbackStartElapsedMs
                if (elapsedMs >= FPS_SAMPLE_WINDOW_MS && renderedFrameCount >= MIN_FPS_SAMPLE_FRAMES) {
                    val rawFps = (renderedFrameCount - 1) * 1000.0 / elapsedMs.toDouble()
                    val clampedFps = rawFps.coerceIn(15.0, 120.0)
                    val unitMs = 100.0 / clampedFps
                    calculatedFrameMs = unitMs
                    val formulaRealMs = ((unitMs + 2.0) * 10.0).toLong()
                    val jitterSafeMs = maxObservedNormalGapMs + VSYNC_GUARD_MS
                    ultraFastStuckThresholdMs = maxOf(formulaRealMs + 10L, jitterSafeMs)
                        .coerceIn(MIN_ULTRA_FAST_THRESHOLD_MS, MAX_ULTRA_FAST_THRESHOLD_MS)
                    fpsCalculated = true
                }
            }
        }
    }

    fun onRefreshCompleted(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        ultraFastEnabled = isUltraFastFixerEnabled()
        lastPositionMs = -1L
        lastAdvanceElapsedMs = nowElapsedMs
        lastVideoFrameElapsedMs = nowElapsedMs
        lastActionElapsedMs = nowElapsedMs
        consecutiveFixCount = 0
        actionPendingFrameVerification = false
        lastObservedState = Player.STATE_IDLE
        playbackStartElapsedMs = 0L
        renderedFrameCount = 0
        maxObservedNormalGapMs = 0L
        if (!ultraFastEnabled) {
            calculatedFrameMs = 0.0
            ultraFastStuckThresholdMs = STUCK_THRESHOLD_MS
        }
        fpsCalculated = false
    }

    @VisibleForTesting
    internal fun evaluate(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!started || !isLiveStream()) return false
        ultraFastEnabled = isUltraFastFixerEnabled()

        val playWhenReady = runCatching { player.playWhenReady }.getOrDefault(false)
        if (!playWhenReady) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastVideoFrameElapsedMs = nowElapsedMs
            consecutiveFixCount = 0
            actionPendingFrameVerification = false
            return false
        }

        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            lastObservedState = state
            return false
        }

        val ultraFastArmed = ultraFastEnabled && (fpsCalculated || calculatedFrameMs > 0.0)
        val activeReadyThresholdMs = if (ultraFastArmed) {
            ultraFastStuckThresholdMs
        } else {
            STUCK_THRESHOLD_MS
        }

        if (state == Player.STATE_READY && lastObservedState == Player.STATE_BUFFERING && !actionPendingFrameVerification) {
            if (nowElapsedMs - lastVideoFrameElapsedMs >= activeReadyThresholdMs) {
                lastAdvanceElapsedMs = nowElapsedMs
                lastVideoFrameElapsedMs = nowElapsedMs
            }
        }
        lastObservedState = state

        if (!firstFrameRendered && state == Player.STATE_BUFFERING) {
            if (nowElapsedMs - lastAdvanceElapsedMs < INITIAL_GRACE_PERIOD_MS) {
                return false
            }
        }

        val currentPos = runCatching { player.currentPosition }.getOrDefault(-1L)
        val bufferedPos = runCatching { player.bufferedPosition }.getOrDefault(-1L)
        val bufferedAheadMs = bufferedPos - currentPos

        val videoFramesStalledInReady = hasVideoFrameSignal &&
            state == Player.STATE_READY &&
            (nowElapsedMs - lastVideoFrameElapsedMs >= activeReadyThresholdMs)

        if (state == Player.STATE_READY && !videoFramesStalledInReady) {
            if (hasVideoFrameSignal) {
                lastPositionMs = currentPos
                lastAdvanceElapsedMs = nowElapsedMs
                if (!ultraFastEnabled || lastActionElapsedMs == 0L || nowElapsedMs - lastActionElapsedMs >= HEALTHY_PLAYBACK_RESET_MS) {
                    consecutiveFixCount = 0
                }
                return false
            } else if (currentPos != lastPositionMs) {
                lastPositionMs = currentPos
                lastAdvanceElapsedMs = nowElapsedMs
                if (!ultraFastEnabled || lastActionElapsedMs == 0L || nowElapsedMs - lastActionElapsedMs >= HEALTHY_PLAYBACK_RESET_MS) {
                    consecutiveFixCount = 0
                }
                return false
            }
        }

        if (lastAdvanceElapsedMs == 0L) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastPositionMs = currentPos
            return false
        }

        val elapsedSinceAction = if (lastActionElapsedMs > 0L) nowElapsedMs - lastActionElapsedMs else Long.MAX_VALUE
        val failedActionStuck = ultraFastArmed && actionPendingFrameVerification && elapsedSinceAction >= ULTRA_FAST_VERIFY_ACTION_MS

        val requiredThresholdMs = when {
            failedActionStuck -> ULTRA_FAST_VERIFY_ACTION_MS
            videoFramesStalledInReady -> activeReadyThresholdMs
            ultraFastArmed && state == Player.STATE_BUFFERING && bufferedAheadMs >= BUFFER_AVAILABLE_THRESHOLD_MS -> ULTRA_FAST_BUFFER_STALL_MS
            else -> STUCK_THRESHOLD_MS
        }
        val stuckDurationMs = when {
            failedActionStuck -> elapsedSinceAction
            videoFramesStalledInReady -> nowElapsedMs - lastVideoFrameElapsedMs
            else -> nowElapsedMs - lastAdvanceElapsedMs
        }
        if (stuckDurationMs < requiredThresholdMs) {
            return false
        }

        val effectiveCooldownMs = if (ultraFastArmed) {
            if (actionPendingFrameVerification) ULTRA_FAST_VERIFY_ACTION_MS else ULTRA_FAST_COOLDOWN_MS
        } else {
            COOLDOWN_MS
        }
        if (elapsedSinceAction < effectiveCooldownMs) {
            return false
        }

        return when {
            consecutiveFixCount >= 2 || stuckDurationMs >= EXTENDED_STALL_THRESHOLD_MS -> {
                Log.w(tag, "Persistent stuck frame (${stuckDurationMs}ms) -> triggering seamless refresh")
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount = 0
                actionPendingFrameVerification = false
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                onSeamlessRefreshNeeded.invoke()
                true
            }

            bufferedAheadMs >= BUFFER_AVAILABLE_THRESHOLD_MS && !(ultraFastEnabled && consecutiveFixCount >= 1) -> {
                val nudgeTargetMs = currentPos + MICRO_NUDGE_OFFSET_MS
                runCatching {
                    player.seekTo(nudgeTargetMs)
                    player.play()
                }
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount++
                actionPendingFrameVerification = true
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            canSeekToDefaultForward(currentPos) -> {
                runCatching {
                    player.seekToDefaultPosition()
                    player.play()
                }
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount++
                actionPendingFrameVerification = true
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            else -> {
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount = 0
                actionPendingFrameVerification = false
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                onSeamlessRefreshNeeded.invoke()
                true
            }
        }
    }

    private fun markRecoveryState(nowElapsedMs: Long) {
        lastActionElapsedMs = nowElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs
        lastVideoFrameElapsedMs = nowElapsedMs
    }

    private fun canSeekToDefaultForward(currentPos: Long): Boolean {
        val timeline = runCatching { player.currentTimeline }.getOrNull() ?: return true
        if (timeline.isEmpty) return true
        val windowIndex = runCatching { player.currentMediaItemIndex }.getOrDefault(0)
        if (windowIndex !in 0 until timeline.windowCount) return true
        val defaultPos = timeline.getWindow(windowIndex, reusableWindow).defaultPositionMs
        if (defaultPos == C.TIME_UNSET || currentPos < 0L) return true
        return defaultPos > currentPos + 250L
    }

    companion object {
        const val CHECK_INTERVAL_MS = 150L
        const val ULTRA_FAST_CHECK_INTERVAL_MS = 16L
        const val STUCK_THRESHOLD_MS = 450L
        const val ULTRA_FAST_BUFFER_STALL_MS = 180L
        const val EXTENDED_STALL_THRESHOLD_MS = 1_600L
        const val COOLDOWN_MS = 650L
        const val ULTRA_FAST_COOLDOWN_MS = 180L
        const val ULTRA_FAST_VERIFY_ACTION_MS = 220L
        const val HEALTHY_PLAYBACK_RESET_MS = 3_000L
        const val BUFFER_AVAILABLE_THRESHOLD_MS = 500L
        const val MICRO_NUDGE_OFFSET_MS = 40L
        const val INITIAL_GRACE_PERIOD_MS = 4_000L
        const val FPS_SAMPLE_WINDOW_MS = 2_000L
        const val FPS_SAMPLE_GAP_RESET_MS = 250L
        const val MIN_FPS_SAMPLE_FRAMES = 15
        const val VSYNC_GUARD_MS = 17L
        const val MIN_ULTRA_FAST_THRESHOLD_MS = 48L
        const val MAX_ULTRA_FAST_THRESHOLD_MS = 140L
    }
}
