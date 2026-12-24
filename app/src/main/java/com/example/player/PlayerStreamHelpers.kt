package com.example.player

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Shared low-overhead playback helpers for audio compatibility, Amlogic detection,
 * and display/hardware-aware adaptive resolution & bitrate capping (without changing FPS).
 */
internal object PlayerStreamHelpers {

    data class PlaybackCapProfile(
        val maxWidth: Int,
        val maxHeight: Int,
        val maxVideoBitrate: Int,
        val isTvDevice: Boolean,
        val isConstrainedHardware: Boolean,
        val forceSdrToneMapBypass: Boolean
    )

    const val TV_CONSTRAINED_MAX_VIDEO_BITRATE = 8_000_000
    const val TV_STANDARD_MAX_VIDEO_BITRATE = 10_000_000
    const val MOBILE_LOW_RAM_MAX_VIDEO_BITRATE = 14_000_000
    const val MOBILE_STANDARD_MAX_VIDEO_BITRATE = 18_000_000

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

    fun isLowMemoryHardware(context: Context): Boolean {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val totalMb = if (mi.totalMem > 0L) mi.totalMem / (1024L * 1024L) else 4096L
            val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
            am?.isLowRamDevice == true || totalMb <= 1536L || maxHeapMb <= 256L
        }.getOrDefault(false)
    }

    /**
     * Returns the physical display width/height cap `(maxWidth, maxHeight)` in landscape orientation.
     * For 1080p (FHD) or smaller displays, Android TVs, or low-RAM devices, caps adaptive HLS/DASH
     * selection at 1920x1080. Mobile high-res panels get a lighter 1440p cap to tame heavy raw feeds.
     */
    fun resolveDisplayCapSize(context: Context): Pair<Int, Int> {
        val isTvDevice = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)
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
        val lowMemDevice = isLowMemoryHardware(context)
        return if (isTvDevice || shortEdge <= 1080 || lowMemDevice) {
            1920 to 1080
        } else {
            minOf(longEdge, 2560) to minOf(shortEdge, 1440)
        }
    }

    /**
     * Resolves device-side quality & bitrate caps (MiTV-AESP0 1080p 32-bit Amlogic profile on Android TV,
     * lighter resource-protection profile on Mobile). Never alters or caps stream FPS.
     */
    fun resolvePlaybackCapProfile(context: Context): PlaybackCapProfile {
        val isTvDevice = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)
        val isLowMem = isLowMemoryHardware(context)
        val is32Bit = Build.SUPPORTED_64_BIT_ABIS.isEmpty()
        val isAmlogic = isAmlogicSoC()
        val isConstrainedHardware = isLowMem || is32Bit || (isTvDevice && isAmlogic)
        val (capW, capH) = resolveDisplayCapSize(context)
        val maxBitrate = when {
            isTvDevice && isConstrainedHardware -> TV_CONSTRAINED_MAX_VIDEO_BITRATE
            isTvDevice -> TV_STANDARD_MAX_VIDEO_BITRATE
            isLowMem -> MOBILE_LOW_RAM_MAX_VIDEO_BITRATE
            else -> MOBILE_STANDARD_MAX_VIDEO_BITRATE
        }
        return PlaybackCapProfile(
            maxWidth = capW,
            maxHeight = capH,
            maxVideoBitrate = maxBitrate,
            isTvDevice = isTvDevice,
            isConstrainedHardware = isConstrainedHardware,
            forceSdrToneMapBypass = isTvDevice && isConstrainedHardware
        )
    }

    val PREFERRED_AUDIO_LANGUAGES = arrayOf("tr", "ar", "en")

    @OptIn(UnstableApi::class)
    fun applyDefaultTrackPreferences(
        builder: DefaultTrackSelector.Parameters.Builder
    ): DefaultTrackSelector.Parameters.Builder {
        return builder
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
            .setPreferredAudioLanguages(*PREFERRED_AUDIO_LANGUAGES)
    }

    @OptIn(UnstableApi::class)
    fun applyDeviceVideoCaps(
        builder: DefaultTrackSelector.Parameters.Builder,
        profile: PlaybackCapProfile
    ): DefaultTrackSelector.Parameters.Builder {
        // Strictly cap resolution and bitrate without touching frame rate constraints
        return applyDefaultTrackPreferences(
            builder
                .setMaxVideoSize(profile.maxWidth, profile.maxHeight)
                .setMaxVideoBitrate(profile.maxVideoBitrate)
        )
    }

    fun isHevcMime(mimeType: String?): Boolean =
        mimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)

    fun isPreferredAmlogicVideoCodec(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase(Locale.US)
        if (lower.endsWith(".secure")) return false
        return lower.startsWith("omx.amlogic.") || lower.startsWith("c2.amlogic.")
    }

    @OptIn(UnstableApi::class)
    fun applyLowOverheadMediaFormat(
        mf: MediaFormat,
        format: Format,
        profile: PlaybackCapProfile,
        preferUniversal8Bit: Boolean
    ) {
        val isAmlogic = isAmlogicSoC()
        val isHevc = isHevcMime(format.sampleMimeType)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isAmlogic) {
            // Priority 0 = realtime VPU decode clock for smooth 50/60fps & HEVC decoding on non-Amlogic devices
            runCatching { mf.setInteger(MediaFormat.KEY_PRIORITY, 0) }
        }
        if (profile.isTvDevice) {
            // Prevent Codec2/OMX from pre-allocating 4K CMA/ION decode scratch buffers when stream is <= 1080p
            val safeMaxW = if (format.width > 0) maxOf(format.width, profile.maxWidth) else profile.maxWidth
            val safeMaxH = if (format.height > 0) maxOf(format.height, profile.maxHeight) else profile.maxHeight
            runCatching {
                mf.setInteger(MediaFormat.KEY_MAX_WIDTH, safeMaxW)
                mf.setInteger(MediaFormat.KEY_MAX_HEIGHT, safeMaxH)
            }
            if (isHevc && isAmlogic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && format.frameRate >= 45f) {
                // Safe explicit frame-rate hint (never Short.MAX_VALUE on API 28 Amlogic OMX) for steady 50/60fps HEVC
                val safeRate = format.frameRate.coerceIn(50f, 60f)
                runCatching { mf.setFloat(MediaFormat.KEY_OPERATING_RATE, safeRate) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && profile.isConstrainedHardware && !isHevc) {
                // Keep HEVC free to schedule frame reordering cleanly while capping non-HEVC constrained clocks
                runCatching { mf.setInteger(MediaFormat.KEY_LOW_LATENCY, 0) }
            }
        }
        // Only strip HDR metadata when recovering (preferUniversal8Bit); forcing BT709 on Tier 0 causes
        // surface format mismatch glitches & extra VPU conversion load on HLG/HDR10 HEVC streams.
        if (preferUniversal8Bit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (mf.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                        mf.removeKey(MediaFormat.KEY_HDR_STATIC_INFO)
                    }
                    if (mf.containsKey("hdr10-plus-info")) {
                        mf.removeKey("hdr10-plus-info")
                    }
                }
                mf.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                mf.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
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
