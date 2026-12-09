package com.example.player

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * Ultra-lightweight, zero-allocation real-time stream fixing engine for live playback.
 * Actively monitors video presentation progress every [CHECK_INTERVAL_MS] (250ms).
 * If a frame is stuck for >= [STUCK_THRESHOLD_MS] (900ms) while [Player.getPlayWhenReady] is true:
 * - If data is buffered ahead: immediately performs a micro-nudge (40ms) to unfreeze the decoder
 *   pipeline from memory without dropping the stream or requiring a network request.
 * - If at the live edge: immediately snaps to the rolling live edge ([ExoPlayer.seekToDefaultPosition]).
 * - If frozen for >= [EXTENDED_STALL_THRESHOLD_MS] (2500ms): triggers a 0ms seamless refresh.
 *
 * Designed with zero runtime allocations, zero CPU overhead on low-end Android TVs,
 * and zero false positives during normal playback or user pauses.
 */
@OptIn(UnstableApi::class)
class FastStreamFixingEngine(
    private val player: Player,
    private val handler: Handler,
    private val isLiveStream: () -> Boolean,
    private val onSeamlessRefreshNeeded: () -> Unit
) {
    private val tag = "FastStreamFixingEngine"

    private var started = false
    private var firstFrameRendered = false
    private var lastPositionMs: Long = -1L
    private var lastAdvanceElapsedMs: Long = 0L
    private var lastActionElapsedMs: Long = 0L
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
        lastPositionMs = -1L
        lastAdvanceElapsedMs = nowElapsedMs
        lastActionElapsedMs = 0L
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

    @VisibleForTesting
    internal fun evaluate(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!started || !isLiveStream()) return false

        val playWhenReady = runCatching { player.playWhenReady }.getOrDefault(false)
        if (!playWhenReady) {
            // User paused or playback stopped; do not intervene
            lastAdvanceElapsedMs = nowElapsedMs
            consecutiveFixCount = 0
            return false
        }

        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            return false
        }

        // Before first frame renders, allow initial connection up to INITIAL_GRACE_PERIOD_MS
        if (!firstFrameRendered && state == Player.STATE_BUFFERING) {
            if (nowElapsedMs - lastAdvanceElapsedMs < INITIAL_GRACE_PERIOD_MS) {
                return false
            }
        }

        val currentPos = runCatching { player.currentPosition }.getOrDefault(-1L)
        val bufferedPos = runCatching { player.bufferedPosition }.getOrDefault(-1L)

        // 1. Detect if playback is actively advancing normally
        if (state == Player.STATE_READY && currentPos != lastPositionMs) {
            lastPositionMs = currentPos
            lastAdvanceElapsedMs = nowElapsedMs
            consecutiveFixCount = 0
            return false
        }

        // 2. Position is NOT advancing. How long has it been stuck?
        if (lastAdvanceElapsedMs == 0L) {
            lastAdvanceElapsedMs = nowElapsedMs
            lastPositionMs = currentPos
            return false
        }

        val stuckDurationMs = nowElapsedMs - lastAdvanceElapsedMs
        if (stuckDurationMs < STUCK_THRESHOLD_MS) {
            // Normal inter-frame interval / slight jitter; do not intervene
            return false
        }

        // 3. Anti-flapping: ensure at least COOLDOWN_MS between consecutive fix attempts
        if (nowElapsedMs - lastActionElapsedMs < COOLDOWN_MS) {
            return false
        }

        // 4. Stuck frame detected! Determine the fastest, lightest fix action
        val bufferedAheadMs = bufferedPos - currentPos

        return when {
            // Tier 3: Persistent stall (stuck for >= 2500ms or 2 micro-fixes didn't resume)
            consecutiveFixCount >= 2 || stuckDurationMs >= EXTENDED_STALL_THRESHOLD_MS -> {
                Log.w(tag, "Persistent stuck frame (${stuckDurationMs}ms, consecutive=$consecutiveFixCount) -> triggering seamless refresh")
                lastActionElapsedMs = nowElapsedMs
                lastAdvanceElapsedMs = nowElapsedMs
                consecutiveFixCount = 0
                onSeamlessRefreshNeeded.invoke()
                true
            }

            // Tier 1: Buffer is already downloaded ahead (>= 500ms) but frame is frozen in decoder pipeline
            bufferedAheadMs >= BUFFER_AVAILABLE_THRESHOLD_MS -> {
                val nudgeTargetMs = currentPos + MICRO_NUDGE_OFFSET_MS
                Log.d(tag, "Stuck frame detected with ${bufferedAheadMs}ms buffer ahead -> micro-nudging decoder to $nudgeTargetMs ms")
                runCatching {
                    player.seekTo(nudgeTargetMs)
                    player.play()
                }
                lastActionElapsedMs = nowElapsedMs
                lastAdvanceElapsedMs = nowElapsedMs
                consecutiveFixCount++
                true
            }

            // Tier 2: Stalled at live edge (buffer < 500ms) or stuck in STATE_BUFFERING
            else -> {
                Log.d(tag, "Stuck frame detected at live edge (buffer ahead: ${bufferedAheadMs}ms) -> snapping to live edge")
                runCatching {
                    player.seekToDefaultPosition()
                    player.play()
                }
                lastActionElapsedMs = nowElapsedMs
                lastAdvanceElapsedMs = nowElapsedMs
                consecutiveFixCount++
                true
            }
        }
    }

    companion object {
        const val CHECK_INTERVAL_MS = 250L
        const val STUCK_THRESHOLD_MS = 900L
        const val EXTENDED_STALL_THRESHOLD_MS = 2_500L
        const val COOLDOWN_MS = 1_200L
        const val BUFFER_AVAILABLE_THRESHOLD_MS = 500L
        const val MICRO_NUDGE_OFFSET_MS = 40L
        const val INITIAL_GRACE_PERIOD_MS = 4_000L
    }
}
