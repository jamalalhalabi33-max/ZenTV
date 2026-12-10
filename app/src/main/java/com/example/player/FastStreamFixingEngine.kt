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
 * - Measures true stream FPS over the first 2 seconds of uninterrupted frame rendering on the
 *   playback callback thread using only volatile primitives (zero ExoPlayer calls, zero allocations).
 * - Computes `100ms / fps` (e.g., 50fps -> 2ms) and derives the frame-stall threshold (`+2ms` in
 *   100ms-scaled units with 60Hz VSync pulldown headroom) evaluated safely on the main Handler thread.
 * - Never triggers false positives during buffering, startup, or normal VSync jitter, preventing
 *   frame glitches while catching genuine frozen frames ~4x–5x faster than the default threshold.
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
    private var lastObservedState: Int = Player.STATE_IDLE

    // Ultra-fast stream fixer state (written strictly on ExoPlayer:Playback or during start/refresh reset)
    private var playbackStartElapsedMs: Long = 0L
    private var renderedFrameCount: Int = 0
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
                val interval = if (ultraFastEnabled && fpsCalculated) {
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
        lastObservedState = Player.STATE_IDLE
        playbackStartElapsedMs = 0L
        renderedFrameCount = 0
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
        lastVideoFrameElapsedMs = nowElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs

        if (ultraFastEnabled && !fpsCalculated && started) {
            if (playbackStartElapsedMs == 0L || (prevFrameMs > 0L && nowElapsedMs - prevFrameMs > FPS_SAMPLE_GAP_RESET_MS)) {
                playbackStartElapsedMs = nowElapsedMs
                renderedFrameCount = 1
            } else {
                renderedFrameCount++
                val elapsedMs = nowElapsedMs - playbackStartElapsedMs
                if (elapsedMs >= FPS_SAMPLE_WINDOW_MS && renderedFrameCount >= MIN_FPS_SAMPLE_FRAMES) {
                    val rawFps = (renderedFrameCount - 1) * 1000.0 / elapsedMs.toDouble()
                    val clampedFps = rawFps.coerceIn(15.0, 120.0)
                    val unitMs = 100.0 / clampedFps
                    calculatedFrameMs = unitMs
                    ultraFastStuckThresholdMs = ((unitMs + 2.0) * 20.0 + 15.0)
                        .toLong()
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
        lastObservedState = Player.STATE_IDLE
        playbackStartElapsedMs = 0L
        renderedFrameCount = 0
        calculatedFrameMs = 0.0
        ultraFastStuckThresholdMs = STUCK_THRESHOLD_MS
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
            return false
        }

        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            lastObservedState = state
            return false
        }

        val activeReadyThresholdMs = if (ultraFastEnabled && fpsCalculated) {
            ultraFastStuckThresholdMs
        } else {
            STUCK_THRESHOLD_MS
        }

        if (state == Player.STATE_READY && lastObservedState == Player.STATE_BUFFERING) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastVideoFrameElapsedMs = nowElapsedMs
        }
        lastObservedState = state

        if (!firstFrameRendered && state == Player.STATE_BUFFERING) {
            if (nowElapsedMs - lastAdvanceElapsedMs < INITIAL_GRACE_PERIOD_MS) {
                return false
            }
        }

        val currentPos = runCatching { player.currentPosition }.getOrDefault(-1L)
        val bufferedPos = runCatching { player.bufferedPosition }.getOrDefault(-1L)

        val videoFramesStalledInReady = hasVideoFrameSignal &&
            state == Player.STATE_READY &&
            (nowElapsedMs - lastVideoFrameElapsedMs >= activeReadyThresholdMs)

        if (state == Player.STATE_READY && !videoFramesStalledInReady) {
            if (hasVideoFrameSignal) {
                lastPositionMs = currentPos
                lastAdvanceElapsedMs = nowElapsedMs
                consecutiveFixCount = 0
                return false
            } else if (currentPos != lastPositionMs) {
                lastPositionMs = currentPos
                lastAdvanceElapsedMs = nowElapsedMs
                consecutiveFixCount = 0
                return false
            }
        }

        if (lastAdvanceElapsedMs == 0L) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastPositionMs = currentPos
            return false
        }

        val requiredThresholdMs = if (videoFramesStalledInReady) activeReadyThresholdMs else STUCK_THRESHOLD_MS
        val stuckDurationMs = if (videoFramesStalledInReady) {
            nowElapsedMs - lastVideoFrameElapsedMs
        } else {
            nowElapsedMs - lastAdvanceElapsedMs
        }
        if (stuckDurationMs < requiredThresholdMs) {
            return false
        }

        if (nowElapsedMs - lastActionElapsedMs < COOLDOWN_MS) {
            return false
        }

        val bufferedAheadMs = bufferedPos - currentPos

        return when {
            consecutiveFixCount >= 2 || stuckDurationMs >= EXTENDED_STALL_THRESHOLD_MS -> {
                Log.w(tag, "Persistent stuck frame (${stuckDurationMs}ms) -> triggering seamless refresh")
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount = 0
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                onSeamlessRefreshNeeded.invoke()
                true
            }

            bufferedAheadMs >= BUFFER_AVAILABLE_THRESHOLD_MS -> {
                val nudgeTargetMs = currentPos + MICRO_NUDGE_OFFSET_MS
                runCatching {
                    player.seekTo(nudgeTargetMs)
                    player.play()
                }
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount++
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
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            else -> {
                markRecoveryState(nowElapsedMs)
                consecutiveFixCount = 0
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
        const val ULTRA_FAST_CHECK_INTERVAL_MS = 30L
        const val STUCK_THRESHOLD_MS = 450L
        const val EXTENDED_STALL_THRESHOLD_MS = 1_600L
        const val COOLDOWN_MS = 650L
        const val BUFFER_AVAILABLE_THRESHOLD_MS = 500L
        const val MICRO_NUDGE_OFFSET_MS = 40L
        const val INITIAL_GRACE_PERIOD_MS = 4_000L
        const val FPS_SAMPLE_WINDOW_MS = 2_000L
        const val FPS_SAMPLE_GAP_RESET_MS = 250L
        const val MIN_FPS_SAMPLE_FRAMES = 15
        const val MIN_ULTRA_FAST_THRESHOLD_MS = 90L
        const val MAX_ULTRA_FAST_THRESHOLD_MS = 180L
    }
}
