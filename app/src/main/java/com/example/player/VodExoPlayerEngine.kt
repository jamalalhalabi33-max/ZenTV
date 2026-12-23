package com.example.player

import android.app.ActivityManager
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.example.ai.LiveCueCaptureBuffer
import com.example.data.network.NetworkClients
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class VodStreamMetadata(
    val resolvedUrl: String,
    val contentLength: Long,
    val acceptsByteRanges: Boolean,
    val contentType: String
)

data class VodRecoveryRequest(
    val resumePosMs: Long,
    val forceSoftwareVideo: Boolean,
    val forceSoftwareAudio: Boolean,
    val forceStereoPcm: Boolean = false,
    val useTextureView: Boolean,
    val nextTier: Int,
    val useOriginalHeaders: Boolean = false
)

/**
 * High-speed ExoPlayer VOD engine dedicated exclusively to Movies & Shows.
 * - Uses OkHttp + FastDns + persistent ConnectionPool + tuned LoadControl for fast VOD buffering
 * - Preserves stock DefaultTrackSelector defaults on tier 0 & universal 8-bit SDR compatibility
 * - Auto-blacklists failing hardware decoders (e.g. c2.mtk.hevc.decoder on 10-bit MKVs) & recovers cleanly
 * - Hardware audio decoding primary with automatic software stereo PCM fallback if audio fails or outputs silence
 * - Never throws uncaught exceptions out to Android; routes unrecoverable failures to Dismiss Error Dialog
 * - Live TV continues using ZeroStreamEngine untouched.
 */
@OptIn(UnstableApi::class)
class VodExoPlayerEngine(
    private val context: Context,
    extraHeaders: Map<String, String> = emptyMap(),
    val forceSoftwareVideo: Boolean = false,
    val forceSoftwareAudio: Boolean = false,
    val forceStereoPcm: Boolean = false,
    val recoveryTier: Int = 0,
    val useOriginalHeaders: Boolean = false,
    val liveCueBuffer: LiveCueCaptureBuffer = LiveCueCaptureBuffer(),
    private val coroutineScope: CoroutineScope? = null,
    private val onRefreshVodSource: (suspend () -> Pair<Uri, Map<String, String>>?)? = null,
    private val onCodecRecoveryNeeded: ((VodRecoveryRequest) -> Unit)? = null,
    private val onPlaybackError: ((String) -> Unit)? = null
) {
    private val tag = "VodExoPlayerEngine"
    private val handler = Handler(Looper.getMainLooper())

    var player: ExoPlayer? = null
        private set

    val sanitizedHeaders: Map<String, String> = sanitizeHeaders(extraHeaders)

    @Volatile
    var effectiveRequestHeaders: Map<String, String> = buildEffectiveVodHeaders(sanitizedHeaders, useOriginalHeaders)
        private set

    @Volatile
    var latestStreamMetadata: VodStreamMetadata? = null
        private set

    @Volatile
    private var dynamicHeaderOverride: Map<String, String>? = null

    private var currentMediaItem: MediaItem? = null
    private var currentStreamUri: Uri? = null
    private var activeVideoDecoderName: String? = null
    private var activeAudioDecoderName: String? = null
    private var lastValidPosMs: Long = 0L
    private var recoveryTriggered = false
    private var ioRetryCount = 0
    private var runtimeCheckRetryCount = 0
    private var hwVideoRetryDone = false
    private val usePortalHeaders: Boolean = useOriginalHeaders
    private var portalHeaderFallbackTried: Boolean = useOriginalHeaders
    private var vodRefreshAttempts: Int = 0
    private var isRefreshingSource: Boolean = false
    private var lastReadyAtMs: Long = 0L
    private var isReleased: Boolean = false
    private var vodStreamProxy: VodStreamProxy? = null
    private var sessionOkHttpClient: OkHttpClient? = null
    private var lastRawStreamUri: Uri? = null
    private var stallWatchPosMs: Long = -1L
    private var stallWatchBufferedMs: Long = -1L
    private var stallWatchTicks: Int = 0
    private var stallRecoveryCycles: Int = 0

    private val resetHealthyCountersRunnable = Runnable {
        if (!isReleased) {
            vodRefreshAttempts = 0
            stallRecoveryCycles = 0
        }
    }

    private val vodStallWatchdogRunnable = object : Runnable {
        override fun run() {
            if (isReleased) return
            val exo = player ?: return
            if (exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING) {
                val pos = runCatching { exo.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                val buf = runCatching { exo.bufferedPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                if (pos > 0L) lastValidPosMs = pos
                if (pos == stallWatchPosMs && buf == stallWatchBufferedMs) {
                    stallWatchTicks++
                } else {
                    stallWatchPosMs = pos
                    stallWatchBufferedMs = buf
                    stallWatchTicks = 0
                }
                if (stallWatchTicks >= VOD_STALL_WATCHDOG_TICKS && !isRefreshingSource) {
                    stallWatchTicks = 0
                    val resumePos = pos.takeIf { it > 0L } ?: lastValidPosMs
                    if (stallRecoveryCycles < MAX_VOD_SOURCE_REFRESHES) {
                        stallRecoveryCycles++
                        Log.w(tag, "VOD buffering stall detected for ${VOD_STALL_WATCHDOG_TICKS * 2}s at ${resumePos}ms — forcing source recovery")
                        runCatching { sessionOkHttpClient?.connectionPool?.evictAll() }
                        val refreshed = attemptVodSourceRefresh(
                            exo = exo,
                            resumePos = resumePos,
                            error = null,
                            reason = "VOD buffering stall watchdog"
                        )
                        if (!refreshed) {
                            runCatching {
                                exo.seekTo(resumePos)
                                exo.prepare()
                                exo.playWhenReady = true
                            }
                        }
                    }
                }
                handler.postDelayed(this, VOD_STALL_POLL_INTERVAL_MS)
            } else {
                stallWatchTicks = 0
            }
        }
    }

    private val sessionCookieJar = object : okhttp3.CookieJar {
        private val store = ConcurrentHashMap<String, List<okhttp3.Cookie>>()
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            if (cookies.isNotEmpty()) {
                store[url.host.lowercase(Locale.US)] = cookies
            }
        }

        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> =
            store[url.host.lowercase(Locale.US)] ?: emptyList()

        fun clear() = store.clear()
    }

    val subtitleHttpClient: OkHttpClient by lazy {
        sharedSubtitleOkHttpClient
    }

    fun initPlayer(): ExoPlayer {
        val effectiveHeaders = buildEffectiveVodHeaders(sanitizedHeaders, usePortalHeaders)
        effectiveRequestHeaders = effectiveHeaders
        val userAgent = effectiveHeaders["User-Agent"]
            ?: effectiveHeaders["user-agent"]
            ?: DEFAULT_BROWSER_USER_AGENT

        val constrained = isConstrainedMemoryDevice()
        val isTvDevice = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)
        val disableHeavyAudioFx = constrained || isTvDevice || isAmlogicOrLowEndTvSoc()
        val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(INITIAL_BITRATE_ESTIMATE_BPS)
            .build()

        val vodOkHttp = sharedVodOkHttpClient.newBuilder()
            .cookieJar(sessionCookieJar)
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .connectionPool(okhttp3.ConnectionPool(2, 10, java.util.concurrent.TimeUnit.SECONDS))
            .addInterceptor { chain ->
                val override = dynamicHeaderOverride
                val req = if (override != null && override.isNotEmpty()) {
                    val b = chain.request().newBuilder()
                    for ((k, v) in override) {
                        b.header(k, v)
                    }
                    b.build()
                } else {
                    chain.request()
                }
                chain.proceed(req)
            }
            .addNetworkInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                captureStreamMetadataFromResponse(resp)
                resp
            }
            .build()
        sessionOkHttpClient = vodOkHttp

        val httpDataSourceFactory = OkHttpDataSource.Factory(vodOkHttp)
            .setUserAgent(userAgent)
            .setTransferListener(bandwidthMeter)
            .setDefaultRequestProperties(effectiveHeaders)

        val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)

        val extractorsFactory = DefaultExtractorsFactory()
            .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)

        val capturingSubFactory = SafeCapturingSubtitleParserFactory(
            delegate = DefaultSubtitleParserFactory(),
            buffer = liveCueBuffer
        )

        val vodLoadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(MAX_VOD_LOAD_RETRIES) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val cause = loadErrorInfo.exception
                if (cause is HttpDataSource.InvalidResponseCodeException &&
                    VodStreamProxy.isRecoverableVodHttpStatus(cause.responseCode)
                ) {
                    // Never hammer a dead 401/403/404/410/456/458/461/462 URL with blind retries;
                    // escalate immediately to handleVodError() for header fallback / create_link refresh.
                    return C.TIME_UNSET
                }
                val base = super.getRetryDelayMsFor(loadErrorInfo)
                if (base == C.TIME_UNSET) return C.TIME_UNSET
                return (250L * loadErrorInfo.errorCount.coerceAtLeast(1)).coerceAtMost(2_500L)
            }
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setSubtitleParserFactory(capturingSubFactory)
            .setLoadErrorHandlingPolicy(vodLoadErrorPolicy)

        val loadControl = buildOptimizedVodLoadControl(constrained)
        val trackSelector = DefaultTrackSelector(context).apply {
            if (forceStereoPcm) {
                parameters = buildUponParameters()
                    .setMaxAudioChannelCount(2)
                    .build()
            }
        }

        val downmixStereo = PlayerStreamHelpers.shouldDownmixSurroundToStereo(context, forceStereoPcm)
        val disableAsyncQueueing = isTvDevice || constrained || isAmlogicOrLowEndTvSoc() || Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q
        val renderersFactory = VodRenderersFactory(
            context = context,
            downmixStereo = downmixStereo,
            preferUniversal8Bit = forceSoftwareVideo || recoveryTier >= 1,
            enableVolumeNormalizer = !disableHeavyAudioFx
        ).apply {
            setExtensionRendererMode(
                if (forceSoftwareAudio) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                }
            )
            setEnableDecoderFallback(true)
            setMediaCodecSelector(buildCodecSelector())
            if (disableAsyncQueueing) {
                forceDisableMediaCodecAsynchronousQueueing()
            } else if (!forceSoftwareVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                forceEnableMediaCodecAsynchronousQueueing()
            }
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setBandwidthMeter(bandwidthMeter)
            .setAudioAttributes(audioAttributes, false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setUsePlatformDiagnostics(false)
            .setSeekParameters(SeekParameters.CLOSEST_SYNC)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeVideoDecoderName = decoderName
                Log.d(tag, "VOD Video decoder initialized: $decoderName")
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeAudioDecoderName = decoderName
                Log.d(tag, "VOD Audio decoder initialized: $decoderName")
            }

            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception
            ) {
                Log.w(tag, "VOD AudioSink error observed: ${audioSinkError.message}", audioSinkError)
                com.example.diagnostics.ZenLogRecorder.warn(
                    com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_VOD,
                    tag,
                    "VOD AudioSink error: ${audioSinkError.message}",
                    audioSinkError
                )
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                Log.w(tag, "VOD AudioCodec error observed: ${audioCodecError.message}", audioCodecError)
                com.example.diagnostics.ZenLogRecorder.warn(
                    com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_VOD,
                    tag,
                    "VOD AudioCodec error: ${audioCodecError.message}",
                    audioCodecError
                )
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                val p = player ?: return
                val posMs = runCatching { p.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                if (cueGroup.cues.isEmpty()) return
                val text = cueGroup.cues
                    .mapNotNull { it.text?.toString()?.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
                    .trim()
                if (text.isNotEmpty()) {
                    liveCueBuffer.onSimpleCue(posMs * 1000L, text)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    ioRetryCount = 0
                    runtimeCheckRetryCount = 0
                    stallWatchTicks = 0
                    handler.removeCallbacks(vodStallWatchdogRunnable)
                    val now = System.currentTimeMillis()
                    if (lastReadyAtMs == 0L) {
                        lastReadyAtMs = now
                    }
                    handler.removeCallbacks(resetHealthyCountersRunnable)
                    handler.postDelayed(resetHealthyCountersRunnable, VOD_HEALTHY_RESET_DELAY_MS)
                    val pos = runCatching { exo.currentPosition }.getOrDefault(0L)
                    if (pos > 0L) lastValidPosMs = pos
                } else if (playbackState == Player.STATE_BUFFERING) {
                    handler.removeCallbacks(resetHealthyCountersRunnable)
                    val pos = runCatching { exo.currentPosition }.getOrDefault(0L)
                    if (pos > 0L) lastValidPosMs = pos
                    stallWatchPosMs = pos
                    stallWatchBufferedMs = runCatching { exo.bufferedPosition }.getOrDefault(0L)
                    stallWatchTicks = 0
                    handler.removeCallbacks(vodStallWatchdogRunnable)
                    if (exo.playWhenReady) {
                        handler.postDelayed(vodStallWatchdogRunnable, VOD_STALL_POLL_INTERVAL_MS)
                    }
                } else {
                    handler.removeCallbacks(vodStallWatchdogRunnable)
                    handler.removeCallbacks(resetHealthyCountersRunnable)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && exo.playbackState == Player.STATE_BUFFERING) {
                    handler.removeCallbacks(vodStallWatchdogRunnable)
                    handler.postDelayed(vodStallWatchdogRunnable, VOD_STALL_POLL_INTERVAL_MS)
                } else if (!playWhenReady) {
                    handler.removeCallbacks(vodStallWatchdogRunnable)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handler.removeCallbacks(vodStallWatchdogRunnable)
                handler.removeCallbacks(resetHealthyCountersRunnable)
                handleVodError(exo, error)
            }
        })

        player = exo
        return exo
    }

    private fun captureStreamMetadataFromResponse(resp: okhttp3.Response) {
        runCatching {
            val code = resp.code
            if (code !in 200..299) return
            val finalUrl = resp.request.url.toString()
            val ctype = resp.header("Content-Type")?.trim().orEmpty()
            val lowerType = ctype.lowercase(Locale.US)
            // Ignore secondary subtitle / VTT playlist responses when tracking video container metadata
            if (lowerType.contains("vtt") || lowerType.contains("subrip") || lowerType.contains("mpegurl")) {
                return
            }
            val prev = latestStreamMetadata
            if (prev != null && prev.resolvedUrl == finalUrl && prev.contentLength > 0L) return
            val acceptRanges = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true ||
                code == 206
            val contentLength = parseTotalContentLength(
                contentRangeHeader = resp.header("Content-Range"),
                contentLengthHeader = resp.header("Content-Length"),
                statusCode = code
            )
            latestStreamMetadata = VodStreamMetadata(
                resolvedUrl = finalUrl,
                contentLength = contentLength,
                acceptsByteRanges = acceptRanges,
                contentType = ctype
            )
        }
    }

    private fun buildOptimizedVodLoadControl(constrained: Boolean): DefaultLoadControl {
        val isTv = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)
        val useCompact = constrained || isTv || isAmlogicOrLowEndTvSoc()
        return DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, if (useCompact) 32 * 1024 else 64 * 1024))
            .setBufferDurationsMs(
                if (useCompact) LOW_RAM_MIN_BUFFER_MS else VOD_MIN_BUFFER_MS,
                if (useCompact) LOW_RAM_MAX_BUFFER_MS else VOD_MAX_BUFFER_MS,
                if (useCompact) LOW_RAM_PLAYBACK_START_BUFFER_MS else VOD_PLAYBACK_START_BUFFER_MS,
                if (useCompact) LOW_RAM_PLAYBACK_REBUFFER_MS else VOD_PLAYBACK_REBUFFER_MS
            )
            .setTargetBufferBytes(
                if (useCompact) LOW_RAM_TARGET_BUFFER_BYTES else VOD_TARGET_BUFFER_BYTES
            )
            // Prioritize time over byte cap so DefaultLoadControl never stops loading
            // while STATE_BUFFERING on high-bitrate MKVs or post-seek interleave gaps.
            .setPrioritizeTimeOverSizeThresholds(VOD_PRIORITIZE_TIME_OVER_SIZE)
            .setBackBuffer(
                if (useCompact) 0 else VOD_BACK_BUFFER_MS,
                false
            )
            .build()
    }

    private fun isAmlogicOrLowEndTvSoc(): Boolean {
        val combined = "${Build.HARDWARE} ${Build.BOARD} ${Build.MODEL} ${Build.DEVICE} ${Build.PRODUCT}".lowercase(Locale.US)
        return combined.contains("amlogic") ||
            combined.contains("meson") ||
            combined.contains("gxl") ||
            combined.contains("g12") ||
            combined.contains("s805") ||
            combined.contains("s905") ||
            combined.contains("mitv-aesp0") ||
            combined.contains("aquaman") ||
            combined.contains("mtk")
    }

    private fun isConstrainedMemoryDevice(): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val totalMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else 2048L
            val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
            am?.isLowRamDevice == true || totalMb <= 1500L || maxHeapMb <= 256L
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildCodecSelector(): MediaCodecSelector {
        return MediaCodecSelector { mimeType, requiresSecureDecoder, _ ->
            val rawInfos = try {
                MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, false)
            } catch (_: Throwable) {
                emptyList()
            }
            val eligible = rawInfos
                .filterNot { it.name.endsWith(".secure", ignoreCase = true) || sessionBlacklistedCodecs.contains(it.name) }
                .ifEmpty { rawInfos }
            val isVideo = MimeTypes.isVideo(mimeType)
            val isAudio = MimeTypes.isAudio(mimeType)
            val swFirst = (isVideo && forceSoftwareVideo) || (isAudio && forceSoftwareAudio)
            if (swFirst) {
                val sw = eligible.filter { ZeroStreamEngine.isSoftwareCodec(it) }
                val hw = eligible.filterNot { ZeroStreamEngine.isSoftwareCodec(it) }
                sw + hw
            } else {
                val hw = eligible.filterNot { ZeroStreamEngine.isSoftwareCodec(it) }
                val sw = eligible.filter { ZeroStreamEngine.isSoftwareCodec(it) }
                hw + sw
            }
        }
    }

    private fun handleVodError(exo: ExoPlayer, error: PlaybackException) {
        val httpCode = extractHttpStatusCode(error)
        val errMsg = "VOD PlaybackException (${error.errorCodeName}, http=$httpCode, pos=${lastValidPosMs}ms, host=${currentStreamUri?.host}): ${error.message}"
        Log.w(tag, errMsg, error)
        com.example.diagnostics.ZenLogRecorder.error(
            com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_VOD,
            tag,
            errMsg,
            error
        )

        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) {
            FastDns.invalidate(currentStreamUri?.host)
        }

        val resumePos = runCatching {
            exo.currentPosition.takeIf { it > 0L } ?: lastValidPosMs
        }.getOrDefault(lastValidPosMs).coerceAtLeast(0L)
        lastValidPosMs = resumePos

        if (httpCode != null && VodStreamProxy.isRecoverableVodHttpStatus(httpCode)) {
            runCatching { sessionOkHttpClient?.connectionPool?.evictAll() }
            sessionCookieJar.clear()
        }

        val isExpiredOrDeniedHttp = httpCode != null && VodStreamProxy.isRecoverableVodHttpStatus(httpCode)
        val isTokenExpiryHttp = httpCode == 462 || httpCode == 401 || httpCode == 410 || httpCode == 403
        if (isTokenExpiryHttp && attemptVodSourceRefresh(exo, resumePos, error, "HTTP $httpCode")) {
            return
        }

        // If clean browser headers were rejected with 401/403/456/458/461/462, retry once with original portal headers
        if (httpCode != null &&
            (httpCode == 401 || httpCode == 403 || httpCode == 456 || httpCode == 458 || httpCode == 461 || httpCode == 462) &&
            !usePortalHeaders &&
            !portalHeaderFallbackTried &&
            !recoveryTriggered &&
            hasPortalSpecificHeaders(sanitizedHeaders) &&
            onCodecRecoveryNeeded != null
        ) {
            portalHeaderFallbackTried = true
            recoveryTriggered = true
            Log.i(tag, "VOD HTTP $httpCode with browser headers; retrying once with original portal headers at ${resumePos}ms")
            val req = VodRecoveryRequest(
                resumePosMs = resumePos,
                forceSoftwareVideo = forceSoftwareVideo,
                forceSoftwareAudio = forceSoftwareAudio,
                forceStereoPcm = forceStereoPcm,
                useTextureView = false,
                nextTier = recoveryTier,
                useOriginalHeaders = true
            )
            handler.post {
                onCodecRecoveryNeeded.invoke(req)
            }
            return
        }

        if (isExpiredOrDeniedHttp && attemptVodSourceRefresh(exo, resumePos, error, "HTTP $httpCode")) {
            return
        }

        val isAudioFailure = error.errorCode in 5000..5999 ||
            (error.cause?.message?.contains("audio", ignoreCase = true) == true)
        val isLowEndTv = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context) ||
            isConstrainedMemoryDevice() ||
            isAmlogicOrLowEndTvSoc()

        if (ZeroStreamEngine.isCodecOrRenderFailure(error) && !isAudioFailure && isLowEndTv && !hwVideoRetryDone && !forceSoftwareVideo) {
            // Transient flush/seek codec errors on Amlogic S805Y must NEVER blacklist the sole HW decoder
            // on the first glitch — retry cleanly in hardware first before ever falling back to SW slideshow.
            hwVideoRetryDone = true
            val item = currentMediaItem
            if (item != null) {
                Log.w(tag, "Retrying VOD hardware video decoder once before blacklisting/SW fallback at ${resumePos}ms")
                handler.post {
                    if (player == exo) {
                        runCatching {
                            if (resumePos > 0L) exo.setMediaItem(item, resumePos) else exo.setMediaItem(item)
                            exo.prepare()
                            exo.playWhenReady = true
                        }
                    }
                }
                return
            }
        }

        ZeroStreamEngine.extractFailedCodecName(error, activeVideoDecoderName, activeAudioDecoderName)?.let { codec ->
            sessionBlacklistedCodecs.add(codec)
            Log.w(tag, "Blacklisted failing VOD codec for 8-bit compatibility: $codec")
        }

        if (ZeroStreamEngine.isCodecOrRenderFailure(error) &&
            !recoveryTriggered &&
            recoveryTier < MAX_RECOVERY_TIERS &&
            onCodecRecoveryNeeded != null
        ) {
            recoveryTriggered = true
            val escalateToSwVideo = forceSoftwareVideo || (!isAudioFailure && (!isLowEndTv || recoveryTier >= 1))
            val nextReq = VodRecoveryRequest(
                resumePosMs = resumePos,
                forceSoftwareVideo = escalateToSwVideo,
                forceSoftwareAudio = forceSoftwareAudio || isAudioFailure || recoveryTier >= 1,
                forceStereoPcm = forceStereoPcm || isAudioFailure || recoveryTier >= 1,
                useTextureView = recoveryTier >= 1,
                nextTier = recoveryTier + 1,
                useOriginalHeaders = usePortalHeaders
            )
            handler.post {
                onCodecRecoveryNeeded.invoke(nextReq)
            }
            return
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) {
            val stuckItem = currentMediaItem
            val isStuckBuffering = isStuckBufferingRuntimeError(error)
            if (isStuckBuffering && stuckItem != null && runtimeCheckRetryCount < MAX_RUNTIME_CHECK_RETRIES) {
                runtimeCheckRetryCount++
                Log.w(tag, "Recovering VOD from stuck-buffering runtime error (#$runtimeCheckRetryCount) at ${resumePos}ms")
                handler.postDelayed({
                    if (player == exo && !isReleased) {
                        runCatching {
                            if (resumePos > 0L) {
                                exo.setMediaItem(stuckItem, resumePos)
                            } else {
                                exo.setMediaItem(stuckItem)
                            }
                            exo.prepare()
                            exo.playWhenReady = true
                        }.onFailure { t ->
                            onPlaybackError?.invoke(t.localizedMessage ?: buildFriendlyErrorMessage(error))
                        }
                    }
                }, (150L * runtimeCheckRetryCount).coerceAtMost(500L))
                return
            }
            if (!recoveryTriggered && recoveryTier < MAX_RECOVERY_TIERS && onCodecRecoveryNeeded != null) {
                recoveryTriggered = true
                Log.w(tag, "Rebuilding VOD player after runtime check failure at ${resumePos}ms (tier=${recoveryTier + 1})")
                val rebuildReq = VodRecoveryRequest(
                    resumePosMs = resumePos,
                    forceSoftwareVideo = forceSoftwareVideo,
                    forceSoftwareAudio = forceSoftwareAudio,
                    forceStereoPcm = forceStereoPcm,
                    useTextureView = false,
                    nextTier = recoveryTier + 1,
                    useOriginalHeaders = usePortalHeaders
                )
                handler.post {
                    onCodecRecoveryNeeded.invoke(rebuildReq)
                }
                return
            }
        }

        val isTransientIo = !isExpiredOrDeniedHttp &&
            (error.errorCode in 2000..2999 || error.errorCode in 3001..3004)
        val item = currentMediaItem
        if (isTransientIo && item != null && ioRetryCount < MAX_TRANSIENT_IO_RETRIES) {
            ioRetryCount++
            runCatching { sessionOkHttpClient?.connectionPool?.evictAll() }
            // Reuse the post-redirect resolved CDN URL when retrying directly so single-use play_token URLs
            // are never hammered twice.
            val retryItem = if (vodStreamProxy == null) {
                val resolved = latestStreamMetadata?.resolvedUrl
                val orig = lastRawStreamUri?.toString()
                if (!resolved.isNullOrBlank() && resolved != orig && (resolved.startsWith("http://") || resolved.startsWith("https://"))) {
                    buildMediaItemDirect(Uri.parse(resolved))
                } else {
                    item
                }
            } else {
                item
            }
            Log.i(tag, "Retrying VOD stream after transient error (#$ioRetryCount, http=$httpCode) at ${resumePos}ms")
            handler.postDelayed({
                if (player == exo && !isReleased) {
                    runCatching {
                        if (resumePos > 0L) {
                            exo.setMediaItem(retryItem, resumePos)
                        } else {
                            exo.setMediaItem(retryItem)
                        }
                        exo.prepare()
                        exo.playWhenReady = true
                    }.onFailure { t ->
                        onPlaybackError?.invoke(t.localizedMessage ?: buildFriendlyErrorMessage(error))
                    }
                }
            }, (300L * ioRetryCount).coerceAtMost(1_500L))
            return
        }

        if (isTransientIo && attemptVodSourceRefresh(exo, resumePos, error, "IO retries exhausted")) {
            return
        }

        val friendly = buildFriendlyErrorMessage(error)
        handler.post {
            onPlaybackError?.invoke(friendly)
        }
    }

    private fun attemptVodSourceRefresh(
        exo: ExoPlayer,
        resumePos: Long,
        error: PlaybackException?,
        reason: String
    ): Boolean {
        val refresher = onRefreshVodSource ?: return false
        val scope = coroutineScope ?: return false
        if (isRefreshingSource || isReleased) return true
        val now = System.currentTimeMillis()
        if (lastReadyAtMs > 0L && now - lastReadyAtMs >= VOD_REFRESH_RESET_WINDOW_MS) {
            vodRefreshAttempts = 0
        }
        if (vodRefreshAttempts >= MAX_VOD_SOURCE_REFRESHES) return false

        vodRefreshAttempts++
        isRefreshingSource = true
        lastReadyAtMs = 0L
        val attemptNum = vodRefreshAttempts
        val fallbackErrorMsg = error?.let { buildFriendlyErrorMessage(it) } ?: "Unable to resume playback."
        Log.i(tag, "Refreshing VOD source URL (#$attemptNum, reason=$reason) to resume at ${resumePos}ms")
        scope.launch {
            val refreshed = try {
                refresher.invoke()
            } catch (t: Throwable) {
                Log.w(tag, "VOD source refresh failed: ${t.message}", t)
                null
            }
            handler.post {
                isRefreshingSource = false
                if (isReleased || player != exo) return@post
                if (refreshed != null) {
                    val (freshUri, freshHeaders) = refreshed
                    if (usePortalHeaders && freshHeaders.isNotEmpty()) {
                        val effective = buildEffectiveVodHeaders(freshHeaders, useOriginalHeaders = true)
                        dynamicHeaderOverride = effective
                        effectiveRequestHeaders = effective
                    }
                    ioRetryCount = 0
                    val freshItem = buildMediaItem(freshUri)
                    currentMediaItem = freshItem
                    Log.i(tag, "Resuming VOD playback with refreshed URL at ${resumePos}ms")
                    runCatching {
                        if (resumePos > 0L) {
                            exo.setMediaItem(freshItem, resumePos)
                        } else {
                            exo.setMediaItem(freshItem)
                        }
                        exo.prepare()
                        exo.playWhenReady = true
                    }.onFailure { t ->
                        onPlaybackError?.invoke(t.localizedMessage ?: fallbackErrorMsg)
                    }
                } else if (error != null) {
                    onPlaybackError?.invoke(fallbackErrorMsg)
                }
            }
        }
        return true
    }

    fun buildMediaItem(uri: Uri): MediaItem {
        lastRawStreamUri = uri
        latestStreamMetadata = null
        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)
        val shouldProxy = (scheme == "http" || scheme == "https") &&
            !host.isNullOrBlank() &&
            host != "127.0.0.1" &&
            host != "localhost" &&
            !isReleased

        val playbackUri = if (shouldProxy) {
            vodStreamProxy?.stop()
            val proxy = VodStreamProxy(
                initialUrl = uri.toString(),
                initialHeaders = sanitizedHeaders,
                preferOriginalHeaders = usePortalHeaders,
                onRefreshSource = onRefreshVodSource?.let { refresher ->
                    {
                        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                            refresher.invoke()?.let { (u, h) -> u.toString() to h }
                        }
                    }
                }
            )
            val proxiedUri = proxy.start()
            if (proxiedUri != null) {
                vodStreamProxy = proxy
                proxiedUri
            } else {
                vodStreamProxy = null
                uri
            }
        } else {
            uri
        }

        currentStreamUri = playbackUri
        uri.host?.let { FastDns.prewarm(it) }
        return buildMediaItemDirect(playbackUri, originalHintUri = uri)
    }

    private fun buildMediaItemDirect(uri: Uri, originalHintUri: Uri = uri): MediaItem {
        val uriStr = originalHintUri.toString().lowercase(Locale.US)
        val builder = MediaItem.Builder().setUri(uri)
        when {
            uriStr.endsWith(".m3u8") ||
                uriStr.contains(".m3u8?") ||
                uriStr.contains("/hls/") ||
                uriStr.contains("extension=m3u8") ||
                uriStr.contains("output=m3u8") ||
                uriStr.contains("type=m3u8") -> builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            uriStr.endsWith(".mpd") ||
                uriStr.contains(".mpd?") ||
                uriStr.contains("/dash/") ||
                uriStr.contains("extension=mpd") ||
                uriStr.contains("output=mpd") -> builder.setMimeType(MimeTypes.APPLICATION_MPD)
            uriStr.startsWith("rtsp://") -> builder.setMimeType(MimeTypes.APPLICATION_RTSP)
        }
        return builder.build()
    }

    fun playStream(mediaItem: MediaItem, startPositionMs: Long = 0L) {
        val exo = player ?: return
        currentMediaItem = mediaItem
        lastValidPosMs = startPositionMs.coerceAtLeast(0L)
        recoveryTriggered = false
        ioRetryCount = 0
        runtimeCheckRetryCount = 0
        lastReadyAtMs = 0L
        try {
            if (startPositionMs > 0L) {
                exo.setMediaItem(mediaItem, startPositionMs)
            } else {
                exo.setMediaItem(mediaItem)
            }
            exo.prepare()
            exo.playWhenReady = true
        } catch (t: Throwable) {
            Log.e(tag, "VOD playStream caught safely: ${t.message}", t)
            onPlaybackError?.invoke(t.localizedMessage ?: "Unable to start playback.")
        }
    }

    fun onSeekInitiated() {
        // No-op: Live-TV SilentAudioWatchdog is intentionally absent on VOD playback.
    }

    fun canSafelySeek(): Boolean {
        val exo = player ?: return false
        return runCatching {
            exo.isCurrentMediaItemSeekable && !exo.isCurrentMediaItemLive
        }.getOrDefault(false)
    }

    fun seekSafely(deltaMs: Long, knownDurationMs: Long = 0L, basePosMs: Long? = null): Long? {
        val exo = player ?: return null
        return runCatching {
            if (!exo.isCurrentMediaItemSeekable || exo.isCurrentMediaItemLive) return@runCatching null
            val rawDur = exo.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: knownDurationMs
            val current = (basePosMs ?: exo.currentPosition).coerceAtLeast(0L)
            val maxTarget = when {
                rawDur > 1000L -> rawDur - 1000L
                rawDur > 0L -> rawDur
                else -> Long.MAX_VALUE
            }
            val target = (current + deltaMs).coerceIn(0L, maxTarget)
            onSeekInitiated()
            exo.seekTo(target)
            target
        }.getOrNull()
    }

    fun getAudioTracks(): List<VodAudioTrack> {
        val exo = player ?: return emptyList()
        val result = ArrayList<VodAudioTrack>()
        var trackCounter = 0
        runCatching {
            exo.currentTracks.groups.forEachIndexed { groupIdx, group ->
                if (group.type != C.TRACK_TYPE_AUDIO) return@forEachIndexed
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    trackCounter++
                    val langName = resolveLanguageName(fmt.language)
                    val label = fmt.label?.trim().orEmpty()
                    val title = when {
                        langName != null && label.isNotBlank() && !label.equals(langName, ignoreCase = true) ->
                            "$langName — $label"
                        langName != null -> langName
                        label.isNotBlank() -> label
                        else -> "Audio Track $trackCounter"
                    }
                    val codecTag = formatCodecShortName(fmt.sampleMimeType, fmt.codecs)
                    val channelTag = formatChannels(fmt.channelCount)
                    val bitrateTag = if (fmt.bitrate > 0) "${fmt.bitrate / 1000} kbps" else ""
                    val subtitle = listOf(codecTag, channelTag, bitrateTag)
                        .filter { it.isNotBlank() }
                        .joinToString(" • ")

                    result.add(
                        VodAudioTrack(
                            groupIndex = groupIdx,
                            trackIndex = i,
                            group = group,
                            format = fmt,
                            displayTitle = title,
                            subtitle = subtitle,
                            isSelected = group.isTrackSelected(i),
                            isSupported = group.isTrackSupported(i)
                        )
                    )
                }
            }
        }
        return result
    }

    fun selectAudioTrack(track: VodAudioTrack) {
        val exo = player ?: return
        runCatching {
            val params = exo.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .addOverride(TrackSelectionOverride(track.group.mediaTrackGroup, track.trackIndex))
                .build()
            exo.trackSelectionParameters = params
        }
    }

    fun getSubtitleTracks(): List<VodSubtitleTrack> {
        val exo = player ?: return emptyList()
        val result = ArrayList<VodSubtitleTrack>()
        var counter = 0
        runCatching {
            exo.currentTracks.groups.forEachIndexed { groupIdx, group ->
                if (group.type != C.TRACK_TYPE_TEXT) return@forEachIndexed
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    counter++
                    val langName = resolveLanguageName(fmt.language)
                    val label = fmt.label?.trim().orEmpty()
                    val title = when {
                        langName != null && label.isNotBlank() && !label.equals(langName, ignoreCase = true) ->
                            "$langName ($label)"
                        langName != null -> langName
                        label.isNotBlank() -> label
                        else -> "Subtitle $counter"
                    }
                    val mime = fmt.sampleMimeType
                    val isBitmap = mime == MimeTypes.APPLICATION_PGS ||
                        mime == MimeTypes.APPLICATION_VOBSUB ||
                        mime == MimeTypes.APPLICATION_DVBSUBS
                    result.add(
                        VodSubtitleTrack(
                            groupIndex = groupIdx,
                            trackIndex = i,
                            group = group,
                            format = fmt,
                            displayTitle = title,
                            languageCode = fmt.language,
                            isSelected = group.isTrackSelected(i),
                            isBitmapBased = isBitmap
                        )
                    )
                }
            }
        }
        return result
    }

    fun selectSubtitleTrack(track: VodSubtitleTrack?) {
        val exo = player ?: return
        runCatching {
            val builder = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            if (track == null) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            } else {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                builder.addOverride(TrackSelectionOverride(track.group.mediaTrackGroup, track.trackIndex))
            }
            exo.trackSelectionParameters = builder.build()
        }
    }

    fun release() {
        isReleased = true
        handler.removeCallbacksAndMessages(null)
        vodStreamProxy?.stop()
        vodStreamProxy = null
        runCatching { sessionOkHttpClient?.connectionPool?.evictAll() }
        sessionOkHttpClient = null
        sessionCookieJar.clear()
        runCatching { player?.release() }
        player = null
        currentMediaItem = null
    }

    /**
     * Wraps SubtitleParser so malformed/corrupt subtitle packets inside any container
     * are safely ignored instead of crashing the playback thread, while capturing every
     * demuxed cue ahead of playback into LiveCueCaptureBuffer.
     */
    private class SafeCapturingSubtitleParserFactory(
        private val delegate: DefaultSubtitleParserFactory,
        private val buffer: LiveCueCaptureBuffer
    ) : SubtitleParser.Factory {
        override fun supportsFormat(format: Format): Boolean =
            runCatching { delegate.supportsFormat(format) }.getOrDefault(false)

        override fun getCueReplacementBehavior(format: Format): Int =
            runCatching { delegate.getCueReplacementBehavior(format) }
                .getOrDefault(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)

        override fun create(format: Format): SubtitleParser {
            val inner = delegate.create(format)
            return object : SubtitleParser {
                override fun parse(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    outputOptions: SubtitleParser.OutputOptions,
                    output: Consumer<CuesWithTiming>
                ) {
                    try {
                        inner.parse(data, offset, length, outputOptions) { cuesWithTiming ->
                            runCatching { buffer.onCuesParsed(cuesWithTiming) }
                            output.accept(cuesWithTiming)
                        }
                    } catch (_: Throwable) {
                        // Never allow corrupt embedded subtitles to crash or halt video playback
                    }
                }

                override fun getCueReplacementBehavior(): Int = inner.cueReplacementBehavior

                override fun reset() {
                    runCatching { inner.reset() }
                }
            }
        }
    }

    /**
     * Standard Media3 DefaultRenderersFactory tailored strictly for non-live VOD playback
     * (no Live-TV latency flags or codec caps; strips HDR metadata only on recovery tier >= 1).
     */
    private class VodRenderersFactory(
        context: Context,
        private val downmixStereo: Boolean,
        private val preferUniversal8Bit: Boolean,
        private val enableVolumeNormalizer: Boolean
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val downmixProcessor = StereoDownmixAudioProcessor(enabled = downmixStereo)
            val processors = if (enableVolumeNormalizer) {
                arrayOf(downmixProcessor, BroadcastVolumeNormalizerAudioProcessor())
            } else {
                arrayOf(downmixProcessor)
            }
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(processors)
                .build()
        }

        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>
        ) {
            if (!preferUniversal8Bit) {
                super.buildVideoRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    allowedVideoJoiningTimeMs,
                    out
                )
                return
            }
            val renderer = object : MediaCodecVideoRenderer(
                context,
                codecAdapterFactory,
                mediaCodecSelector,
                allowedVideoJoiningTimeMs,
                enableDecoderFallback,
                eventHandler,
                eventListener,
                MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
            ) {
                override fun getMediaFormat(
                    format: Format,
                    codecMimeType: String,
                    codecMaxValues: CodecMaxValues,
                    codecOperatingRate: Float,
                    deviceNeedsNoPostProcessWorkaround: Boolean,
                    tunnelingAudioSessionId: Int
                ): MediaFormat {
                    val mf = super.getMediaFormat(
                        format,
                        codecMimeType,
                        codecMaxValues,
                        codecOperatingRate,
                        deviceNeedsNoPostProcessWorkaround,
                        tunnelingAudioSessionId
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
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
                    return mf
                }
            }
            out.add(renderer)
        }
    }

    companion object {
        const val VOD_MIN_BUFFER_MS = 30_000
        const val VOD_MAX_BUFFER_MS = 60_000
        const val VOD_PLAYBACK_START_BUFFER_MS = 1_000
        const val VOD_PLAYBACK_REBUFFER_MS = 1_500
        const val VOD_TARGET_BUFFER_BYTES = 48 * 1024 * 1024
        const val VOD_BACK_BUFFER_MS = 10_000
        const val VOD_PRIORITIZE_TIME_OVER_SIZE = true

        const val LOW_RAM_MIN_BUFFER_MS = 12_000
        const val LOW_RAM_MAX_BUFFER_MS = 60_000
        const val LOW_RAM_PLAYBACK_START_BUFFER_MS = 1_000
        const val LOW_RAM_PLAYBACK_REBUFFER_MS = 1_500
        const val LOW_RAM_TARGET_BUFFER_BYTES = 16 * 1024 * 1024
        const val LOW_RAM_BACK_BUFFER_MS = 5_000

        const val INITIAL_BITRATE_ESTIMATE_BPS = 35_000_000L
        private const val MAX_RECOVERY_TIERS = 2
        private const val MAX_TRANSIENT_IO_RETRIES = 4
        private const val MAX_RUNTIME_CHECK_RETRIES = 2
        private const val MAX_VOD_LOAD_RETRIES = 4
        private const val MAX_VOD_SOURCE_REFRESHES = 6
        private const val VOD_REFRESH_RESET_WINDOW_MS = 20_000L
        private const val VOD_HEALTHY_RESET_DELAY_MS = 5_000L
        private const val VOD_STALL_POLL_INTERVAL_MS = 2_000L
        private const val VOD_STALL_WATCHDOG_TICKS = 8
        private const val DEFAULT_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        // HTTP/1.1 avoids HTTP/2 single-stream WINDOW_UPDATE throttling on IPTV/Stalker VOD CDNs
        val sharedVodOkHttpClient: OkHttpClient
            get() = NetworkClients.vodClient

        private val sharedSubtitleOkHttpClient: OkHttpClient
            get() = NetworkClients.subtitleClient

        val sessionBlacklistedCodecs: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun clearBlacklistedCodecs() {
            sessionBlacklistedCodecs.clear()
        }

        internal fun isStuckBufferingRuntimeError(error: PlaybackException): Boolean {
            if (error.errorCode != PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) return false
            val causeMsg = error.cause?.message.orEmpty()
            val topMsg = error.message.orEmpty()
            return causeMsg.contains("Playback stuck buffering", ignoreCase = true) ||
                topMsg.contains("Playback stuck buffering", ignoreCase = true)
        }

        internal fun extractHttpStatusCode(error: PlaybackException): Int? {
            var cur: Throwable? = error.cause
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is HttpDataSource.InvalidResponseCodeException) {
                    return cur.responseCode
                }
                cur = cur.cause
                depth++
            }
            return null
        }

        internal fun isStbCookie(cookieValue: String): Boolean {
            val lower = cookieValue.lowercase(Locale.US)
            return lower.contains("mac=") || lower.contains("stb_lang=") || lower.contains("timezone=")
        }

        internal fun hasPortalSpecificHeaders(headers: Map<String, String>): Boolean {
            for ((k, v) in headers) {
                if (k.equals("X-User-Agent", ignoreCase = true)) return true
                if (k.equals("Cookie", ignoreCase = true) && isStbCookie(v)) return true
                if (k.equals("User-Agent", ignoreCase = true)) {
                    val lower = v.lowercase(Locale.US)
                    if (lower.contains("mag2") ||
                        lower.contains("infomir") ||
                        lower.contains("qtwebkit") ||
                        lower.contains("smarttv") ||
                        lower.contains("stb")
                    ) {
                        return true
                    }
                }
            }
            return false
        }

        internal fun buildEffectiveVodHeaders(
            rawHeaders: Map<String, String>,
            useOriginalHeaders: Boolean
        ): Map<String, String> {
            val clean = sanitizeHeaders(rawHeaders)
            val out = LinkedHashMap<String, String>(clean.size + 3)
            if (useOriginalHeaders) {
                for ((k, v) in clean) {
                    if (k.equals("Connection", ignoreCase = true) ||
                        k.equals("Host", ignoreCase = true) ||
                        k.equals("Accept-Encoding", ignoreCase = true)
                    ) {
                        continue
                    }
                    out[k] = v
                }
            } else {
                for ((k, v) in clean) {
                    if (k.equals("X-User-Agent", ignoreCase = true) ||
                        k.equals("Connection", ignoreCase = true) ||
                        k.equals("Host", ignoreCase = true) ||
                        k.equals("Accept-Encoding", ignoreCase = true) ||
                        k.equals("User-Agent", ignoreCase = true)
                    ) {
                        continue
                    }
                    if (k.equals("Cookie", ignoreCase = true) && isStbCookie(v)) {
                        continue
                    }
                    out[k] = v
                }
                out["User-Agent"] = DEFAULT_BROWSER_USER_AGENT
            }
            if (out.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                out["User-Agent"] = DEFAULT_BROWSER_USER_AGENT
            }
            if (out.keys.none { it.equals("Accept", ignoreCase = true) }) {
                out["Accept"] = "*/*"
            }
            out["Accept-Encoding"] = "identity"
            return out
        }

        internal fun parseTotalContentLength(
            contentRangeHeader: String?,
            contentLengthHeader: String?,
            statusCode: Int
        ): Long {
            if (!contentRangeHeader.isNullOrBlank()) {
                val totalPart = contentRangeHeader.substringAfter('/', "").trim()
                val total = totalPart.toLongOrNull()
                if (total != null && total > 0L) return total
            }
            if (statusCode == 200 && !contentLengthHeader.isNullOrBlank()) {
                val len = contentLengthHeader.trim().toLongOrNull()
                if (len != null && len > 0L) return len
            }
            return -1L
        }

        fun buildFriendlyErrorMessage(error: PlaybackException): String {
            val causeMsg = error.cause?.message?.trim().orEmpty()
            val topMsg = error.message?.trim().orEmpty()
            return when {
                causeMsg.isNotEmpty() -> causeMsg
                topMsg.isNotEmpty() -> topMsg
                else -> error.errorCodeName
            }
        }

        private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
            val result = LinkedHashMap<String, String>(headers.size)
            for ((k, v) in headers) {
                val key = k.trim()
                val value = v.trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    val keyValid = key.all { it.code in 33..126 && it != ':' }
                    val valValid = value.all { it.code in 32..126 }
                    if (keyValid && valValid) {
                        result[key] = value
                    }
                }
            }
            return result
        }

        private fun resolveLanguageName(langCode: String?): String? {
            val clean = langCode?.trim()?.lowercase(Locale.US)
            if (clean.isNullOrEmpty() || clean == "und" || clean == "unknown") return null
            val display = Locale.forLanguageTag(clean).getDisplayLanguage(Locale.ENGLISH)
            return display.takeIf { it.isNotBlank() && !it.equals(clean, ignoreCase = true) }
                ?.replaceFirstChar { it.uppercase() }
                ?: clean.uppercase(Locale.US)
        }

        private fun formatCodecShortName(mime: String?, codecs: String?): String {
            return when (mime?.lowercase(Locale.US)) {
                MimeTypes.AUDIO_AAC -> "AAC"
                MimeTypes.AUDIO_AC3 -> "Dolby AC3"
                MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby E-AC3"
                MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
                MimeTypes.AUDIO_TRUEHD -> "TrueHD"
                MimeTypes.AUDIO_OPUS -> "Opus"
                MimeTypes.AUDIO_VORBIS -> "Vorbis"
                MimeTypes.AUDIO_MPEG -> "MP3"
                MimeTypes.AUDIO_FLAC -> "FLAC"
                MimeTypes.AUDIO_RAW -> "PCM"
                else -> codecs?.uppercase(Locale.US) ?: mime?.substringAfter('/')?.uppercase(Locale.US).orEmpty()
            }
        }

        private fun formatChannels(channelCount: Int): String {
            return when (channelCount) {
                1 -> "Mono"
                2 -> "Stereo"
                6 -> "5.1"
                8 -> "7.1"
                in 3..16 -> "${channelCount}ch"
                else -> ""
            }
        }
    }
}
