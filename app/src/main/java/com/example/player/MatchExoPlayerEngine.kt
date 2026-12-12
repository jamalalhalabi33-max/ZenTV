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
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.example.data.matches.MatchRepository
import com.example.data.matches.MatchServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight, live-only ExoPlayer engine tailored for Today's Matches HLS streams:
 * - Single reusable ExoPlayer instance across instant server switching
 * - Automatic CDN domain fallback across a server's candidate URLs
 * - Hardware-primary audio with SilentAudioDetectorProcessor + Watchdog software PCM fallback
 * - Strictly live playback: pausing is overridden back to playing
 */
@OptIn(UnstableApi::class)
class MatchExoPlayerEngine(
    private val context: Context,
    val forceSoftwareVideo: Boolean = false,
    val forceSoftwareAudio: Boolean = false,
    val forceStereoPcm: Boolean = false,
    val recoveryTier: Int = 0,
    private val onStateUpdate: ((isBuffering: Boolean) -> Unit)? = null,
    private val onCodecRecoveryNeeded: ((swVideo: Boolean, swAudio: Boolean, stereoPcm: Boolean) -> Unit)? = null,
    private val onPlaybackError: ((String) -> Unit)? = null
) {
    private val tag = "MatchExoPlayerEngine"
    private val handler = Handler(Looper.getMainLooper())

    private data class RequestHeaders(
        val referer: String = MatchRepository.BASE_URL,
        val origin: String = MatchRepository.BASE_URL.trimEnd('/'),
        val userAgent: String = MatchRepository.DEFAULT_USER_AGENT
    )

    private val activeHeadersRef = AtomicReference(RequestHeaders())

    var player: ExoPlayer? = null
        private set

    private var activeServer: MatchServer? = null
    private var candidateUrls: List<String> = emptyList()
    private var candidateIdx = 0
    private var activeVideoDecoderName: String? = null
    private var activeAudioDecoderName: String? = null
    private var recoveryTriggered = false

    private val silentAudioProcessor = SilentAudioDetectorProcessor()
    private var silentAudioWatchdog: SilentAudioWatchdog? = null

    @Volatile
    private var latestResolvedHost: String? = null

    private var hlsMediaSourceFactory: HlsMediaSource.Factory? = null
    private var defaultMediaSourceFactory: DefaultMediaSourceFactory? = null

    fun initPlayer(): ExoPlayer {
        val matchOkHttp: OkHttpClient = MatchRepository.getHttpClient().newBuilder()
            .dns(FastDns)
            .connectTimeout(3_000, TimeUnit.MILLISECONDS)
            .readTimeout(5_500, TimeUnit.MILLISECONDS)
            .writeTimeout(3_000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .protocols(listOf(Protocol.HTTP_1_1, Protocol.HTTP_2))
            .addInterceptor { chain ->
                val hdrs = activeHeadersRef.get()
                val reqBuilder = chain.request().newBuilder()
                    .header("User-Agent", hdrs.userAgent)
                if (hdrs.referer.isNotBlank()) {
                    reqBuilder.header("Referer", hdrs.referer)
                }
                if (hdrs.origin.isNotBlank()) {
                    reqBuilder.header("Origin", hdrs.origin)
                }
                chain.proceed(reqBuilder.build())
            }
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                latestResolvedHost = host
                FastDns.prewarm(host)
                chain.proceed(req)
            }
            .build()

        val httpDataSourceFactory = OkHttpDataSource.Factory(matchOkHttp)
            .setUserAgent(MatchRepository.DEFAULT_USER_AGENT)

        val baseUpstreamFactory: DataSource.Factory = DefaultDataSource.Factory(context, httpDataSourceFactory)
        val dataSourceFactory: DataSource.Factory = LiveBufferedDataSource.Factory(baseUpstreamFactory)
        val liveLoadErrorPolicy = LiveLoadErrorHandlingPolicy()
        val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
        val extractorsFactory = DefaultExtractorsFactory()
            .setTsExtractorFlags(tsFlags)
            .setTsExtractorTimestampSearchBytes(600 * 188)

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(liveLoadErrorPolicy)
            .setLiveTargetOffsetMs(2_500L)
            .setLiveMinOffsetMs(1_000L)
            .setLiveMaxOffsetMs(12_000L)
            .setLiveMinSpeed(1.0f)
            .setLiveMaxSpeed(1.0f)
        defaultMediaSourceFactory = mediaSourceFactory
        hlsMediaSourceFactory = HlsMediaSource.Factory(dataSourceFactory)
            .setAllowChunklessPreparation(false)
            .setExtractorFactory(
                DefaultHlsExtractorFactory(tsFlags, true)
            )
            .setLoadErrorHandlingPolicy(liveLoadErrorPolicy)

        val constrained = isLowMemoryDevice()
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, 64 * 1024))
            .setBufferDurationsMs(
                if (constrained) 5_000 else 8_000,
                if (constrained) 12_000 else 20_000,
                200,
                600
            )
            .setTargetBufferBytes(if (constrained) 14 * 1024 * 1024 else 32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(0, false)
            .build()

        val (capW, capH) = PlayerStreamHelpers.resolveDisplayCapSize(context)
        val downmixStereo = PlayerStreamHelpers.shouldDownmixSurroundToStereo(context, forceStereoPcm)

        val isTvDevice = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context)
        val trackSelector = DefaultTrackSelector(context).apply {
            val builder = buildUponParameters()
                .setTunnelingEnabled(false)
                .setMaxVideoSize(capW, capH)
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowVideoNonSeamlessAdaptiveness(true)
                .setAllowAudioMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedSampleRateAdaptiveness(true)
                .setAllowAudioMixedChannelCountAdaptiveness(true)
                .setExceedRendererCapabilitiesIfNecessary(true)
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedAudioConstraintsIfNecessary(true)
            if (forceStereoPcm) {
                builder.setMaxAudioChannelCount(2)
            }
            parameters = builder.build()
        }

        val renderersFactory = MatchRenderersFactory(context, downmixStereo, silentAudioProcessor).apply {
            setExtensionRendererMode(
                if (forceSoftwareAudio) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                }
            )
            setAllowedVideoJoiningTimeMs(15_000L)
            setEnableDecoderFallback(true)
            setMediaCodecSelector(buildCodecSelector())
            if (!forceSoftwareVideo && !isTvDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
            .setAudioAttributes(audioAttributes, false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setUsePlatformDiagnostics(false)
            .setVideoChangeFrameRateStrategy(
                if (isTvDevice) {
                    C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
                } else {
                    C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
                }
            )
            .setLivePlaybackSpeedControl(
                DefaultLivePlaybackSpeedControl.Builder()
                    .setFallbackMinPlaybackSpeed(1.0f)
                    .setFallbackMaxPlaybackSpeed(1.0f)
                    .build()
            )
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeVideoDecoderName = decoderName
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeAudioDecoderName = decoderName
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                silentAudioWatchdog?.onVideoFrameRendered()
            }

            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception
            ) {
                silentAudioWatchdog?.onAudioSinkError()
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                silentAudioWatchdog?.onAudioSinkError()
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val isBuffering = playbackState == Player.STATE_BUFFERING
                onStateUpdate?.invoke(isBuffering)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) {
                    exo.playWhenReady = true
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handleError(exo, error)
            }
        })

        silentAudioWatchdog = SilentAudioWatchdog(
            player = exo,
            handler = handler,
            processor = silentAudioProcessor,
            forceSoftwareAudio = forceSoftwareAudio,
            isSoftwareCodec = { ZeroStreamEngine.isSoftwareCodecName(it) },
            activeAudioCodecProvider = { activeAudioDecoderName },
            onFallbackRequired = { reason ->
                if (!recoveryTriggered && !forceSoftwareAudio && recoveryTier < MAX_RECOVERY_TIERS) {
                    recoveryTriggered = true
                    activeAudioDecoderName?.takeIf { it.isNotBlank() }?.let {
                        sessionBlacklistedCodecs.add(it)
                    }
                    Log.w(tag, "Match audio SW fallback ($reason)")
                    handler.post {
                        onCodecRecoveryNeeded?.invoke(forceSoftwareVideo, true, true)
                    }
                }
            },
            initialGracePeriodMs = ZeroStreamEngine.CHANNEL_OPEN_GRACE_PERIOD_MS
        ).also { it.start() }

        player = exo
        return exo
    }

    fun playServer(server: MatchServer) {
        activeServer = server
        candidateUrls = server.allCandidateUrls()
        candidateIdx = 0
        recoveryTriggered = false
        silentAudioWatchdog?.resetChannelOpenTimer()

        activeHeadersRef.set(
            RequestHeaders(
                referer = server.referer.ifBlank { MatchRepository.BASE_URL },
                origin = server.origin.ifBlank { MatchRepository.BASE_URL.trimEnd('/') },
                userAgent = MatchRepository.DEFAULT_USER_AGENT
            )
        )
        startCurrentCandidate()
    }

    private fun startCurrentCandidate() {
        val exo = player ?: return
        val url = candidateUrls.getOrNull(candidateIdx) ?: return
        val uri = Uri.parse(url)
        uri.host?.let { FastDns.prewarm(it) }

        val isHls = activeServer?.isHls != false ||
            url.lowercase(Locale.US).contains(".m3u8")

        val builder = MediaItem.Builder().setUri(uri)
        if (isHls) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                .setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(2_500)
                        .setMinOffsetMs(1_000)
                        .setMaxOffsetMs(12_000)
                        .setMinPlaybackSpeed(1.0f)
                        .setMaxPlaybackSpeed(1.0f)
                        .build()
                )
        }
        val mediaItem = builder.build()

        onStateUpdate?.invoke(true)
        try {
            val source = if (isHls) {
                hlsMediaSourceFactory?.createMediaSource(mediaItem)
            } else {
                defaultMediaSourceFactory?.createMediaSource(mediaItem)
            }
            if (source != null) {
                exo.setMediaSource(source)
            } else {
                exo.setMediaItem(mediaItem)
            }
            exo.prepare()
            exo.playWhenReady = true
        } catch (t: Throwable) {
            onPlaybackError?.invoke(t.localizedMessage ?: "Unable to start live match stream.")
        }
    }

    private fun handleError(exo: ExoPlayer, error: PlaybackException) {
        Log.w(tag, "Match PlaybackException (${error.errorCodeName}): ${error.message}", error)

        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            exo.seekToDefaultPosition()
            exo.prepare()
            exo.playWhenReady = true
            return
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.cause is IOException
        ) {
            candidateUrls.getOrNull(candidateIdx)?.let { u ->
                FastDns.invalidate(Uri.parse(u).host)
            }
            latestResolvedHost?.let { FastDns.invalidate(it) }
        }

        ZeroStreamEngine.extractFailedCodecName(error, activeVideoDecoderName, activeAudioDecoderName)?.let { codec ->
            sessionBlacklistedCodecs.add(codec)
        }

        if (ZeroStreamEngine.isCodecOrRenderFailure(error) &&
            !recoveryTriggered &&
            recoveryTier < MAX_RECOVERY_TIERS &&
            onCodecRecoveryNeeded != null
        ) {
            recoveryTriggered = true
            val isAudioFailure = error.errorCode in 5000..5999 ||
                (error.cause?.message?.contains("audio", ignoreCase = true) == true)
            handler.post {
                onCodecRecoveryNeeded.invoke(
                    forceSoftwareVideo || !isAudioFailure || recoveryTier >= 1,
                    forceSoftwareAudio || isAudioFailure || recoveryTier >= 1,
                    forceStereoPcm || isAudioFailure || recoveryTier >= 1
                )
            }
            return
        }

        // Advance seamlessly through remaining CDN domain mirrors for this server
        if (candidateIdx + 1 < candidateUrls.size) {
            candidateIdx++
            Log.i(tag, "Falling back to mirror CDN #${candidateIdx + 1}: ${candidateUrls[candidateIdx]}")
            handler.post {
                if (player == exo) {
                    startCurrentCandidate()
                }
            }
            return
        }

        val friendly = error.cause?.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: error.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: "This server is offline. Please select another server below."
        handler.post {
            onStateUpdate?.invoke(false)
            onPlaybackError?.invoke(friendly)
        }
    }

    private fun buildCodecSelector(): MediaCodecSelector {
        return MediaCodecSelector { mimeType, requiresSecureDecoder, _ ->
            val rawInfos = try {
                MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, false)
            } catch (_: Throwable) {
                emptyList()
            }
            ZeroStreamEngine.rankDecoderInfos(
                rawInfos = rawInfos,
                mimeType = mimeType,
                useSoftwareVideoFirst = forceSoftwareVideo,
                useSoftwareAudioFirst = forceSoftwareAudio,
                amlogicFix = false,
                blacklistedCodecs = sessionBlacklistedCodecs
            )
        }
    }

    private fun isLowMemoryDevice(): Boolean {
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

    fun release() {
        silentAudioWatchdog?.stop()
        silentAudioWatchdog = null
        handler.removeCallbacksAndMessages(null)
        runCatching { player?.release() }
        player = null
        hlsMediaSourceFactory = null
        defaultMediaSourceFactory = null
        activeServer = null
        candidateUrls = emptyList()
    }

    private class MatchRenderersFactory(
        context: Context,
        private val downmixStereo: Boolean,
        private val silentAudioProcessor: SilentAudioDetectorProcessor
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
                .setMinPcmBufferDurationUs(250_000)
                .setMaxPcmBufferDurationUs(900_000)
                .setPcmBufferMultiplicationFactor(4)
                .build()
            val downmixProcessor = StereoDownmixAudioProcessor(enabled = downmixStereo)
            val normalizerProcessor = BroadcastVolumeNormalizerAudioProcessor()
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackBufferSizeProvider(bufferSizeProvider)
                .setAudioProcessors(arrayOf(downmixProcessor, normalizerProcessor, silentAudioProcessor))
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
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !PlayerStreamHelpers.isAmlogicSoC()) {
                        runCatching { mf.setInteger(MediaFormat.KEY_PRIORITY, 0) }
                    }
                    if (ColorInfo.isTransferHdr(format.colorInfo)) {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                mf.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                                mf.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                if (mf.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                                    mf.removeKey(MediaFormat.KEY_HDR_STATIC_INFO)
                                }
                                if (mf.containsKey("hdr10-plus-info")) {
                                    mf.removeKey("hdr10-plus-info")
                                }
                            }
                        }
                    }
                    return mf
                }
            }
            out.add(renderer)
        }
    }

    companion object {
        private const val MAX_RECOVERY_TIERS = 2
        val sessionBlacklistedCodecs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
