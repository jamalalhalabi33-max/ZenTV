package com.example.player

import android.os.Handler
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Zero-allocation PCM pass-through AudioProcessor that observes whether decoded audio
 * contains real audible samples. Once any non-zero audio sample is seen, scanning stops
 * immediately so normal playback incurs ~0 CPU overhead.
 */
@OptIn(UnstableApi::class)
class SilentAudioDetectorProcessor : BaseAudioProcessor() {

    @Volatile
    var nonZeroAudioObserved: Boolean = false
        internal set

    @Volatile
    var totalBytesQueued: Long = 0L
        internal set

    @Volatile
    var totalPcmMs: Long = 0L
        internal set

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            C.ENCODING_PCM_8BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        if (!nonZeroAudioObserved) {
            totalBytesQueued += remaining
            val bytesPerSecond = inputAudioFormat.bytesPerFrame.toLong() * inputAudioFormat.sampleRate.toLong()
            if (bytesPerSecond > 0L) {
                totalPcmMs += (remaining * 1000L) / bytesPerSecond
            }
            if (hasAudibleSignal(inputBuffer, inputAudioFormat.encoding)) {
                nonZeroAudioObserved = true
            }
        }

        val outputBuffer = replaceOutputBuffer(remaining)
        outputBuffer.put(inputBuffer)
        outputBuffer.flip()
    }

    override fun onFlush() {
        // Keep cumulative signals; reset timer logic lives in SilentAudioWatchdog
    }

    override fun onReset() {
        nonZeroAudioObserved = false
        totalBytesQueued = 0L
        totalPcmMs = 0L
    }

    @VisibleForTesting
    internal fun resetStatsForTest() {
        onReset()
    }

    companion object {
        internal fun hasAudibleSignal(buffer: ByteBuffer, encoding: Int): Boolean {
            val startPos = buffer.position()
            val limit = buffer.limit()
            val len = limit - startPos
            if (len <= 0) return false

            return when (encoding) {
                C.ENCODING_PCM_16BIT -> {
                    val order = buffer.order()
                    val step = 16 // sample every 8 frames (16 bytes) for ultra-fast scan
                    var idx = startPos
                    while (idx + 1 < limit) {
                        val b0 = buffer.get(idx).toInt()
                        val b1 = buffer.get(idx + 1).toInt()
                        val sample = if (order == ByteOrder.LITTLE_ENDIAN) {
                            ((b1 shl 8) or (b0 and 0xFF)).toShort().toInt()
                        } else {
                            ((b0 shl 8) or (b1 and 0xFF)).toShort().toInt()
                        }
                        if (abs(sample) > 4) return true
                        idx += step
                    }
                    false
                }

                C.ENCODING_PCM_FLOAT -> {
                    val order = buffer.order()
                    val step = 16
                    var idx = startPos
                    while (idx + 3 < limit) {
                        val bits = if (order == ByteOrder.LITTLE_ENDIAN) {
                            (buffer.get(idx).toInt() and 0xFF) or
                                ((buffer.get(idx + 1).toInt() and 0xFF) shl 8) or
                                ((buffer.get(idx + 2).toInt() and 0xFF) shl 16) or
                                ((buffer.get(idx + 3).toInt() and 0xFF) shl 24)
                        } else {
                            ((buffer.get(idx).toInt() and 0xFF) shl 24) or
                                ((buffer.get(idx + 1).toInt() and 0xFF) shl 16) or
                                ((buffer.get(idx + 2).toInt() and 0xFF) shl 8) or
                                (buffer.get(idx + 3).toInt() and 0xFF)
                        }
                        val sample = java.lang.Float.intBitsToFloat(bits)
                        if (!sample.isNaN() && abs(sample) > 0.0002f) return true
                        idx += step
                    }
                    false
                }

                else -> {
                    val step = 8
                    var idx = startPos
                    while (idx < limit) {
                        val b = buffer.get(idx).toInt()
                        if (b != 0 && b != -1) return true
                        idx += step
                    }
                    false
                }
            }
        }
    }
}

/**
 * Monitors active hardware audio playback and triggers a one-shot automatic fallback
 * to software audio + stereo PCM downmix when:
 * 1) AudioSink / AudioTrack fails on the hardware path, OR
 * 2) An audio track is selected and video is playing, yet the HW decoder outputs 0 bytes for >= 2.4s, OR
 * 3) HW decoder outputs >= 3.2s of all-zero silent PCM frames while player volume > 0.
 *
 * Normal working streams confirm non-zero audio within ~20ms and stop this watchdog immediately.
 */
@OptIn(UnstableApi::class)
class SilentAudioWatchdog(
    private val player: ExoPlayer,
    private val handler: Handler,
    private val processor: SilentAudioDetectorProcessor,
    private val forceSoftwareAudio: Boolean,
    private val isSoftwareCodec: (String?) -> Boolean,
    private val activeAudioCodecProvider: () -> String?,
    private val onFallbackRequired: (String) -> Unit,
    private val initialGracePeriodMs: Long = 0L
) {
    private var started = false
    private var fallbackFired = false
    private var audioSinkErrorSeen = false
    private var videoFrameRendered = false
    private var readyWithAudioSinceMs = 0L
    @Volatile
    private var channelOpenElapsedMs = SystemClock.elapsedRealtime()

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!started || fallbackFired) return
            if (processor.nonZeroAudioObserved) {
                stop()
                return
            }
            evaluateHealth(SystemClock.elapsedRealtime())
            if (started && !fallbackFired) {
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
    }

    fun start(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (forceSoftwareAudio || fallbackFired) return
        started = true
        channelOpenElapsedMs = nowElapsedMs
        readyWithAudioSinceMs = 0L
        audioSinkErrorSeen = false
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, CHECK_INTERVAL_MS)
    }

    fun resetChannelOpenTimer(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        channelOpenElapsedMs = nowElapsedMs
        readyWithAudioSinceMs = 0L
        audioSinkErrorSeen = false
    }

    fun stop() {
        started = false
        handler.removeCallbacks(checkRunnable)
    }

    fun onVideoFrameRendered() {
        videoFrameRendered = true
    }

    fun onAudioSinkError() {
        if (forceSoftwareAudio || fallbackFired) return
        audioSinkErrorSeen = true
        val now = SystemClock.elapsedRealtime()
        if (initialGracePeriodMs > 0L && now - channelOpenElapsedMs < initialGracePeriodMs) {
            return
        }
        fireFallback("AudioSink error on hardware decoder (${activeAudioCodecProvider() ?: "unknown"})")
    }

    @VisibleForTesting
    internal fun evaluateHealth(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (forceSoftwareAudio || fallbackFired || processor.nonZeroAudioObserved) {
            return false
        }
        if (initialGracePeriodMs > 0L && nowElapsedMs - channelOpenElapsedMs < initialGracePeriodMs) {
            readyWithAudioSinceMs = 0L
            return false
        }
        if (audioSinkErrorSeen) {
            fireFallback("AudioSink error on hardware decoder")
            return true
        }
        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        val playWhenReady = runCatching { player.playWhenReady }.getOrDefault(false)
        val volume = runCatching { player.volume }.getOrDefault(1f)
        if (state != Player.STATE_READY || !playWhenReady || volume <= 0f) {
            readyWithAudioSinceMs = 0L
            return false
        }

        val hasSelectedAudio = runCatching {
            player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
        }.getOrDefault(false)
        if (!hasSelectedAudio) {
            readyWithAudioSinceMs = 0L
            return false
        }

        val codecName = activeAudioCodecProvider()
        if (codecName != null && isSoftwareCodec(codecName)) {
            return false
        }

        if (readyWithAudioSinceMs == 0L) {
            readyWithAudioSinceMs = nowElapsedMs
            return false
        }

        val elapsed = nowElapsedMs - readyWithAudioSinceMs
        if (processor.totalBytesQueued == 0L && elapsed >= NO_AUDIO_BYTES_TIMEOUT_MS &&
            (videoFrameRendered || elapsed >= NO_AUDIO_BYTES_HARD_TIMEOUT_MS)
        ) {
            fireFallback("No audio frames delivered from hardware decoder (${codecName ?: "uninitialized"})")
            return true
        }

        if (processor.totalPcmMs >= SILENT_PCM_TIMEOUT_MS && !processor.nonZeroAudioObserved) {
            fireFallback("Hardware audio decoder ($codecName) emitted ${processor.totalPcmMs}ms of silent PCM")
            return true
        }

        return false
    }

    private fun fireFallback(reason: String) {
        if (fallbackFired || forceSoftwareAudio) return
        fallbackFired = true
        stop()
        handler.post {
            onFallbackRequired(reason)
        }
    }

    companion object {
        private const val CHECK_INTERVAL_MS = 800L
        internal const val NO_AUDIO_BYTES_TIMEOUT_MS = 2400L
        internal const val NO_AUDIO_BYTES_HARD_TIMEOUT_MS = 2800L
        internal const val SILENT_PCM_TIMEOUT_MS = 3200L
    }
}
