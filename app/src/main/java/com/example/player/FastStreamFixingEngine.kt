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
 * Actively monitors both actual rendered video frames and playback position every [CHECK_INTERVAL_MS] (150ms).
 * - If video frames stop advancing for >= [STUCK_THRESHOLD_MS] (450ms) while playing:
 *   - With buffer ahead >= [BUFFER_AVAILABLE_THRESHOLD_MS]: nudges forward cleanly (relying on
 *     `SeekParameters.NEXT_SYNC` so decoding always resumes on a clean keyframe).
 *   - At live edge: snaps forward only if `defaultPositionMs` is strictly ahead of current playback
 *     (never jumping backwards); otherwise nudges ahead or refreshes seamlessly.
 *   - Extended freeze >= [EXTENDED_STALL_THRESHOLD_MS] (1600ms) or >= 2 attempts: triggers 0ms refresh.
 * - Optional [autoStreamFixerEnabled] mode (default OFF): runs a seamless refresh every [AUTO_FIX_INTERVAL_MS]
 *   (30 seconds), repeating 30s after the previous fix or refresh.
 */
@OptIn(UnstableApi::class)
class FastStreamFixingEngine(
    private val player: Player,
    private val handler: Handler,
    private val isLiveStream: () -> Boolean,
    private val onSeamlessRefreshNeeded: () -> Unit,
    private val autoStreamFixerEnabled: Boolean = false,
    private val onRecoveryActionTaken: ((Long) -> Unit)? = null
) {
    private val tag = "FastStreamFixingEngine"
    private val reusableWindow = Timeline.Window()

    private var started = false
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
    private var lastAutoFixElapsedMs: Long = 0L
    private var consecutiveFixCount: Int = 0

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            evaluate(SystemClock.elapsedRealtime())
            if (started) {
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
    }

    fun start(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (started) return
        started = true
        firstFrameRendered = false
        hasVideoFrameSignal = false
        lastVideoFrameElapsedMs = nowElapsedMs
        lastPositionMs = -1L
        lastAdvanceElapsedMs = nowElapsedMs
        lastActionElapsedMs = 0L
        lastAutoFixElapsedMs = nowElapsedMs
        consecutiveFixCount = 0
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, CHECK_INTERVAL_MS)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(checkRunnable)
    }

    fun onFrameRendered(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        firstFrameRendered = true
        lastAdvanceElapsedMs = nowElapsedMs
    }

    fun onVideoFrameRendered(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        firstFrameRendered = true
        hasVideoFrameSignal = true
        lastVideoFrameElapsedMs = nowElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs
    }

    fun onRefreshCompleted(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        lastPositionMs = -1L
        lastAdvanceElapsedMs = nowElapsedMs
        lastVideoFrameElapsedMs = nowElapsedMs
        lastAutoFixElapsedMs = nowElapsedMs
        lastActionElapsedMs = nowElapsedMs
        consecutiveFixCount = 0
    }

    @VisibleForTesting
    internal fun evaluate(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!started || !isLiveStream()) return false

        val playWhenReady = runCatching { player.playWhenReady }.getOrDefault(false)
        if (!playWhenReady) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastVideoFrameElapsedMs = nowElapsedMs
            lastAutoFixElapsedMs = nowElapsedMs
            consecutiveFixCount = 0
            return false
        }

        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            return false
        }

        if (lastAutoFixElapsedMs == 0L) {
            lastAutoFixElapsedMs = nowElapsedMs
        }

        // Scheduled 30s Auto stream fixer (only when user opted in; timer resets after any fix/refresh)
        if (autoStreamFixerEnabled && nowElapsedMs - lastAutoFixElapsedMs >= AUTO_FIX_INTERVAL_MS) {
            Log.d(tag, "Auto stream fixer interval reached (${AUTO_FIX_INTERVAL_MS}ms) -> refreshing live stream")
            markRecoveryState(nowElapsedMs, resetTimerOnly = false)
            consecutiveFixCount = 0
            onRecoveryActionTaken?.invoke(nowElapsedMs)
            onSeamlessRefreshNeeded.invoke()
            return true
        }

        // Before first frame renders, allow initial connection up to INITIAL_GRACE_PERIOD_MS
        if (!firstFrameRendered && state == Player.STATE_BUFFERING) {
            if (nowElapsedMs - lastAdvanceElapsedMs < INITIAL_GRACE_PERIOD_MS) {
                return false
            }
        }

        val currentPos = runCatching { player.currentPosition }.getOrDefault(-1L)
        val bufferedPos = runCatching { player.bufferedPosition }.getOrDefault(-1L)

        // Track actual progress:
        // When real per-frame video callbacks are wired, require real rendered video frame progress in STATE_READY
        // so audio clock drift cannot hide a frozen video frame for 1-2s, and never nudge while frames render smoothly.
        val videoFramesStalledInReady = hasVideoFrameSignal &&
            state == Player.STATE_READY &&
            (nowElapsedMs - lastVideoFrameElapsedMs >= STUCK_THRESHOLD_MS)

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

        val stuckDurationMs = if (videoFramesStalledInReady) {
            nowElapsedMs - lastVideoFrameElapsedMs
        } else {
            nowElapsedMs - lastAdvanceElapsedMs
        }
        if (stuckDurationMs < STUCK_THRESHOLD_MS) {
            return false
        }

        if (nowElapsedMs - lastActionElapsedMs < COOLDOWN_MS) {
            return false
        }

        val bufferedAheadMs = bufferedPos - currentPos

        return when {
            consecutiveFixCount >= 2 || stuckDurationMs >= EXTENDED_STALL_THRESHOLD_MS -> {
                Log.w(tag, "Persistent stuck frame (${stuckDurationMs}ms, consecutive=$consecutiveFixCount) -> triggering seamless refresh")
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount = 0
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                onSeamlessRefreshNeeded.invoke()
                true
            }

            bufferedAheadMs >= BUFFER_AVAILABLE_THRESHOLD_MS -> {
                val nudgeTargetMs = currentPos + MICRO_NUDGE_OFFSET_MS
                Log.d(tag, "Stuck frame detected with ${bufferedAheadMs}ms buffer ahead -> advancing to next keyframe from $nudgeTargetMs ms")
                runCatching {
                    player.seekTo(nudgeTargetMs)
                    player.play()
                }
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount++
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            canSeekToDefaultForward(currentPos) -> {
                Log.d(tag, "Stuck frame detected at live edge (buffer ahead: ${bufferedAheadMs}ms) -> snapping forward to live edge")
                runCatching {
                    player.seekToDefaultPosition()
                    player.play()
                }
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount++
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            bufferedAheadMs >= 80L -> {
                val nudgeTargetMs = currentPos + MICRO_NUDGE_OFFSET_MS
                Log.d(tag, "Stuck near live edge without rewinding -> nudging forward to $nudgeTargetMs ms")
                runCatching {
                    player.seekTo(nudgeTargetMs)
                    player.play()
                }
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount++
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            else -> {
                Log.d(tag, "Stuck at live edge ahead of default offset -> refreshing cleanly without backward seek")
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount = 0
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                onSeamlessRefreshNeeded.invoke()
                true
            }
        }
    }

    private fun markRecoveryState(nowElapsedMs: Long, @Suppress("UNUSED_PARAMETER") resetTimerOnly: Boolean) {
        lastActionElapsedMs = nowElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs
        lastVideoFrameElapsedMs = nowElapsedMs
        lastAutoFixElapsedMs = nowElapsedMs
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
        const val STUCK_THRESHOLD_MS = 450L
        const val EXTENDED_STALL_THRESHOLD_MS = 1_600L
        const val COOLDOWN_MS = 650L
        const val AUTO_FIX_INTERVAL_MS = 30_000L
        const val BUFFER_AVAILABLE_THRESHOLD_MS = 500L
        const val MICRO_NUDGE_OFFSET_MS = 40L
        const val INITIAL_GRACE_PERIOD_MS = 4_000L
    }
}
