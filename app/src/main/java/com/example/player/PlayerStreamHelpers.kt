package com.example.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.view.Display
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Shared low-overhead playback helpers for audio compatibility, Amlogic detection,
 * and display-aware adaptive resolution capping (auto-FHD 1080p60 on FHD displays).
 */
internal object PlayerStreamHelpers {

    /**
     * Detects genuine Amlogic SoCs rather than letting the default `amlogicFix=true` preference
     * disable asynchronous MediaCodec queueing on Qualcomm, MediaTek, Exynos, and Google Tensor devices.
     */
    fun isAmlogicSoC(): Boolean {
        val fingerprint = listOf(
            Build.HARDWARE.orEmpty(),
            Build.BOARD.orEmpty(),
            Build.DEVICE.orEmpty(),
            Build.MANUFACTURER.orEmpty(),
            Build.MODEL.orEmpty()
        ).joinToString(" ").lowercase(Locale.US)
        return fingerprint.contains("amlogic") ||
            fingerprint.contains("meson") ||
            fingerprint.contains("aml")
    }

    /**
     * Returns the physical display width/height cap `(maxWidth, maxHeight)` in landscape orientation.
     * For 1080p (FHD) or smaller displays, caps adaptive HLS/DASH selection at 1920x1080 so
     * multi-variant 4K channels automatically choose crisp 1080p60 without unnecessary 4K decode lag.
     * Single-variant 4K-only streams still play normally because `exceedVideoConstraintsIfNecessary=true`.
     */
    fun resolveDisplayCapSize(context: Context): Pair<Int, Int> {
        var physW = 0
        var physH = 0
        runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                ?: @Suppress("DEPRECATION")
                (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
            if (display != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val mode = display.mode
                physW = mode.physicalWidth
                physH = mode.physicalHeight
            }
        }
        if (physW <= 0 || physH <= 0) {
            val metrics = context.resources.displayMetrics
            physW = metrics.widthPixels
            physH = metrics.heightPixels
        }
        val longEdge = maxOf(physW, physH).coerceAtLeast(1280)
        val shortEdge = minOf(physW, physH).coerceAtLeast(720)
        val lowMemDevice = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val totalMb = if (mi.totalMem > 0L) mi.totalMem / (1024L * 1024L) else 4096L
            am?.isLowRamDevice == true || totalMb <= 2048L
        }.getOrDefault(false)
        return if (shortEdge <= 1080 || lowMemDevice) {
            1920 to 1080
        } else {
            longEdge to shortEdge
        }
    }

    fun isFhdOrSmallerDisplay(context: Context): Boolean {
        val (_, capH) = resolveDisplayCapSize(context)
        return capH <= 1080
    }

    fun shouldDownmixSurroundToStereo(context: Context, forceStereoPcm: Boolean): Boolean {
        if (forceStereoPcm) return true
        // Android TV HDMI EDIDs frequently advertise 6/8ch for compressed passthrough while rejecting
        // or stalling multi-channel decoded PCM in DefaultAudioSink; stereo PCM guarantees reliable startup.
        if (com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)) return true
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am != null) {
                val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                if (devices.isEmpty()) return true
                !devices.any { dev -> dev.channelCounts.any { it > 2 } }
            } else {
                true
            }
        } catch (_: Throwable) {
            true
        }
    }
}

/**
 * Lightweight PCM-16 surround-to-stereo downmixer (`3..8ch -> 2ch`).
 * When input is already Mono or Stereo (<= 2 channels), [onConfigure] returns
 * [AudioProcessor.AudioFormat.NOT_SET], leaving [isActive] false for zero CPU overhead.
 * When decoding 5.1 / 7.1 AC-3 / E-AC-3 / DTS streams via FFmpeg or MediaCodec, preserves
 * center-channel dialogue and guarantees AudioTrack compatibility on stereo speakers/TVs.
 */
@OptIn(UnstableApi::class)
internal class StereoDownmixAudioProcessor(
    private val enabled: Boolean
) : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!enabled) return AudioProcessor.AudioFormat.NOT_SET
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 3..8) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            C.ENCODING_PCM_16BIT
        )
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val ch = inputAudioFormat.channelCount
        val bytesPerInFrame = ch * 2
        val remaining = inputBuffer.remaining()
        val frames = if (bytesPerInFrame > 0) remaining / bytesPerInFrame else 0
        if (frames <= 0) return

        val inOrder = inputBuffer.order()
        val outBuffer = replaceOutputBuffer(frames * 4).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until frames) {
            val base = inputBuffer.position() + i * bytesPerInFrame
            val fl = readSample(inputBuffer, base, inOrder)
            val fr = readSample(inputBuffer, base + 2, inOrder)
            val fc = if (ch >= 3) readSample(inputBuffer, base + 4, inOrder) else 0f

            val lOut: Float
            val rOut: Float
            when (ch) {
                6 -> {
                    // 5.1: FL, FR, FC, LFE, BL, BR
                    val bl = readSample(inputBuffer, base + 8, inOrder)
                    val br = readSample(inputBuffer, base + 10, inOrder)
                    lOut = (fl + 0.707f * fc + 0.707f * bl) * 0.65f
                    rOut = (fr + 0.707f * fc + 0.707f * br) * 0.65f
                }
                8 -> {
                    // 7.1: FL, FR, FC, LFE, BL, BR, SL, SR
                    val bl = readSample(inputBuffer, base + 8, inOrder)
                    val br = readSample(inputBuffer, base + 10, inOrder)
                    val sl = readSample(inputBuffer, base + 12, inOrder)
                    val sr = readSample(inputBuffer, base + 14, inOrder)
                    lOut = (fl + 0.707f * fc + 0.5f * bl + 0.5f * sl) * 0.60f
                    rOut = (fr + 0.707f * fc + 0.5f * br + 0.5f * sr) * 0.60f
                }
                else -> {
                    var extraL = 0f
                    var extraR = 0f
                    for (cIdx in 3 until ch) {
                        val s = readSample(inputBuffer, base + cIdx * 2, inOrder)
                        if (cIdx % 2 == 1) extraL += s * 0.5f else extraR += s * 0.5f
                    }
                    lOut = (fl + 0.707f * fc + extraL) * 0.70f
                    rOut = (fr + 0.707f * fc + extraR) * 0.70f
                }
            }
            outBuffer.putShort(lOut.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            outBuffer.putShort(rOut.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        inputBuffer.position(inputBuffer.position() + frames * bytesPerInFrame)
        outBuffer.flip()
    }

    private fun readSample(buf: ByteBuffer, offset: Int, order: ByteOrder): Float {
        val b0 = buf.get(offset).toInt()
        val b1 = buf.get(offset + 1).toInt()
        val s = if (order == ByteOrder.LITTLE_ENDIAN) {
            ((b1 shl 8) or (b0 and 0xFF)).toShort().toInt()
        } else {
            ((b0 shl 8) or (b1 and 0xFF)).toShort().toInt()
        }
        return s.toFloat()
    }
}
