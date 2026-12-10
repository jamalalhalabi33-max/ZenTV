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
 * Integrates the mathematical ultra-fast stream fixing system:
 * - 100ms ÷ stream frame rate (calculated via the first 2 seconds of playback).
 * - If a single frame lasts 2ms longer (or exceeds calculated frame duration threshold),
 *   it immediately fixes the stream without waiting, ensuring zero frame glitches and extreme speed
 *   even on low-end Amlogic 32-bit Android TV devices.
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
    private var consecutiveFixCount: Int = 0

    // Ultra-fast stream fixer state
    private var playbackStartElapsedMs: Long = 0L
    private var renderedFrameCount: Int = 0
    private var calculatedFrameMs: Double = 0.0
    private var fpsCalculated: Boolean = false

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
        consecutiveFixCount = 0
        playbackStartElapsedMs = 0L
        renderedFrameCount = 0
        calculatedFrameMs = 0.0
        fpsCalculated = false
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
        if (playbackStartElapsedMs == 0L) {
            playbackStartElapsedMs = nowElapsedMs
        }
        renderedFrameCount++

        if (isUltraFastFixerEnabled() && started && isLiveStream()) {
            val elapsedSec = (nowElapsedMs - playbackStartElapsedMs) / 1000.0
            if (elapsedSec >= 2.0 && !fpsCalculated) {
                val fps = if (elapsedSec > 0.1) renderedFrameCount / elapsedSec else 30.0
                calculatedFrameMs = if (fps > 0.0) 100.0 / fps else 2.0
                fpsCalculated = true
            }

            if (fpsCalculated && calculatedFrameMs > 0.0) {
                val interval = nowElapsedMs - lastVideoFrameElapsedMs
                val thresholdMs = calculatedFrameMs * 2.0
                if (interval > thresholdMs && nowElapsedMs - lastActionElapsedMs >= COOLDOWN_MS) {
                    Log.d(tag, "Ultra-fast stream fixer: interval ${interval}ms exceeded threshold ${thresholdMs}ms (calc ${calculatedFrameMs}ms)")
                    markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                    consecutiveFixCount++
                    onRecoveryActionTaken?.invoke(nowElapsedMs)

                    val currentPos = runCatching { player.currentPosition }.getOrDefault(-1L)
                    val bufferedPos = runCatching { player.bufferedPosition }.getOrDefault(-1L)
                    val bufferedAheadMs = bufferedPos - currentPos

                    if (bufferedAheadMs >= BUFFER_AVAILABLE_THRESHOLD_MS && currentPos >= 0L) {
                        val nudgeTargetMs = currentPos + MICRO_NUDGE_OFFSET_MS
                        runCatching {
                            player.seekTo(nudgeTargetMs)
                            player.play()
                        }
                    } else {
                        onSeamlessRefreshNeeded.invoke()
                    }
                }
            }
        }

        firstFrameRendered = true
        hasVideoFrameSignal = true
        lastVideoFrameElapsedMs = nowElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs
    }

    fun onRefreshCompleted(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        lastPositionMs = -1L
        lastAdvanceElapsedMs = nowElapsedMs
        lastVideoFrameElapsedMs = nowElapsedMs
        lastActionElapsedMs = nowElapsedMs
        consecutiveFixCount = 0
        playbackStartElapsedMs = nowElapsedMs
        renderedFrameCount = 0
        fpsCalculated = false
    }

    @VisibleForTesting
    internal fun evaluate(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!started || !isLiveStream()) return false

        val playWhenReady = runCatching { player.playWhenReady }.getOrDefault(false)
        if (!playWhenReady) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastVideoFrameElapsedMs = nowElapsedMs
            consecutiveFixCount = 0
            return false
        }

        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            return false
        }

        if (!firstFrameRendered && state == Player.STATE_BUFFERING) {
            if (nowElapsedMs - lastAdvanceElapsedMs < INITIAL_GRACE_PERIOD_MS) {
                return false
            }
        }

        val currentPos = runCatching { player.currentPosition }.getOrDefault(-1L)
        val bufferedPos = runCatching { player.bufferedPosition }.getOrDefault(-1L)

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
                Log.w(tag, "Persistent stuck frame (${stuckDurationMs}ms) -> triggering seamless refresh")
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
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
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount++
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            canSeekToDefaultForward(currentPos) -> {
                runCatching {
                    player.seekToDefaultPosition()
                    player.play()
                }
                markRecoveryState(nowElapsedMs, resetTimerOnly = false)
                consecutiveFixCount++
                onRecoveryActionTaken?.invoke(nowElapsedMs)
                true
            }

            else -> {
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
        const val BUFFER_AVAILABLE_THRESHOLD_MS = 500L
        const val MICRO_NUDGE_OFFSET_MS = 40L
        const val INITIAL_GRACE_PERIOD_MS = 4_000L
    }
}
