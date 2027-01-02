package com.example.player

import android.app.ActivityManager
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import androidx.media3.common.Tracks
import androidx.media3.common.util.Consumer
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
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.example.ai.LiveCueCaptureBuffer
import com.example.settings.PlayerSettings
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
data class VodAudioTrack(
    val groupIndex: Int,
    val trackIndex: Int,
    val group: Tracks.Group,
    val format: Format,
    val displayTitle: String,
    val subtitle: String,
    val isSelected: Boolean,
    val isSupported: Boolean
)

@OptIn(UnstableApi::class)
data class VodSubtitleTrack(
    val groupIndex: Int,
    val trackIndex: Int,
    val group: Tracks.Group,
    val format: Format,
    val displayTitle: String,
    val languageCode: String?,
    val isSelected: Boolean,
    val isBitmapBased: Boolean
)

data class DecoderRecoveryRequest(
    val resumePosMs: Long,
    val forceSoftwareVideo: Boolean,
    val forceSoftwareAudio: Boolean,
    val forceStereoPcm: Boolean,
    val useTextureView: Boolean,
    val preferUniversal8Bit: Boolean,
    val reason: String
)

@OptIn(UnstableApi::class)
class ZeroStreamEngine(
    private val context: Context,
    private val settings: PlayerSettings,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val isVodContent: Boolean = false,
    val forceSoftwareVideo: Boolean = false,
    val forceSoftwareAudio: Boolean = false,
    val forceStereoPcm: Boolean = false,
    val preferUniversal8Bit: Boolean = false,
    private val recoveryTier: Int = 0,
    val liveCueBuffer: LiveCueCaptureBuffer = LiveCueCaptureBuffer(),
    private val onEngineRecoveryNeeded: ((DecoderRecoveryRequest) -> Unit)? = null,
    private val onVodFatalError: ((String) -> Unit)? = null,
    private val portalHost: String? = null,
    private val initialSessionCookies: Map<String, String> = emptyMap(),
    private val onRefreshLiveSource: (suspend () -> Pair<Uri, Map<String, String>>?)? = null,
    private val onBeforeSeamlessRefresh: ((proceed: () -> Unit) -> Unit)? = null,
    private val onDirectStartupError: ((PlaybackException) -> Boolean)? = null
) {
    private val tag = "ZeroStreamEngine"
    private val handler = Handler(Looper.getMainLooper())
    private var engineScope: CoroutineScope? = null
    private val asyncRefreshInFlight = AtomicBoolean(false)
    private val activeHttpCalls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
    @Volatile
    private var engineReleased = false
    @Volatile
    var hasOpenedCurrentChannel: Boolean = false
        private set

    var player: ExoPlayer? = null
        private set

    var httpClient: OkHttpClient? = null
        private set

    var sanitizedHeaders: Map<String, String> = emptyMap()
        private set

    private lateinit var mediaSourceFactory: DefaultMediaSourceFactory
    private var hlsMediaSourceFactory: HlsMediaSource.Factory? = null
    private var httpDataSourceFactory: OkHttpDataSource.Factory? = null
    private var sessionCookieStore: HostScopedCookieJar? = null
    private var currentMediaItem: MediaItem? = null
    private var currentStreamUri: Uri? = null

    @Volatile
    private var latestResolvedHost: String? = null

    private var activeVideoDecoderName: String? = null
    private var activeAudioDecoderName: String? = null

    private var lastObservedPositionMs: Long = -1L
    private var lastObservedBufferedMs: Long = -1L
    private var lastPlaybackAdvanceElapsedMs: Long = 0L
    private var lastBufferAdvanceElapsedMs: Long = 0L
    private val lastNetworkBytesElapsedMs = java.util.concurrent.atomic.AtomicLong(0L)
    private var isWatchdogActive = false
    @androidx.annotation.VisibleForTesting
    internal var channelOpenElapsedMs: Long = 0L

    private var lastRefreshElapsedMs = 0L
    private var lastFastRefreshElapsedMs = 0L
    private var consecutiveFastRefreshCount = 0
    private var consecutiveErrorCount = 0
    private var lastErrorTimestamp = 0L
    private var lastBehindLiveWindowTimestamp = 0L
    private var behindLiveWindowStreak = 0
    private var lastStaticResumePosMs: Long = 0L
    private var recoveryTriggered = false
    private var pendingErrorRetryRunnable: Runnable? = null
    private val silentAudioProcessor = SilentAudioDetectorProcessor()
    private var silentAudioWatchdog: SilentAudioWatchdog? = null
    @androidx.annotation.VisibleForTesting
    internal var streamFixingEngine: FastStreamFixingEngine? = null
        private set

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            checkStreamHealth()
            if (isWatchdogActive) {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    private class HostScopedCookieJar(
        private val portalHostLower: String?
    ) : CookieJar {
        private val dynamicCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, Cookie>>()
        private val seededPairs = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

        fun seedCookiesForHost(host: String?, headerCookie: String?, extraPairs: Map<String, String>) {
            val h = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
            val map = seededPairs.getOrPut(h) { ConcurrentHashMap() }
            if (!headerCookie.isNullOrBlank()) {
                for (segment in headerCookie.split(';')) {
                    val eq = segment.indexOf('=')
                    if (eq > 0) {
                        val k = segment.substring(0, eq).trim()
                        val v = segment.substring(eq + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
                    }
                }
            }
            for ((k, v) in extraPairs) {
                if (k.isNotBlank() && v.isNotBlank()) map[k.trim()] = v.trim()
            }
        }

        fun hasCookiesForHost(host: String): Boolean {
            val h = host.lowercase()
            return !dynamicCookies[h].isNullOrEmpty() || !seededPairs[h].isNullOrEmpty()
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isNotEmpty()) {
                val hostMap = dynamicCookies.getOrPut(url.host.lowercase()) { ConcurrentHashMap() }
                for (cookie in cookies) {
                    hostMap["${cookie.name}|${cookie.path}"] = cookie
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val h = url.host.lowercase()
            val merged = LinkedHashMap<String, Cookie>()
            // 1. Portal-wide session cookies (supports same-root subdomain edge hosts even before explicit seed)
            if (h == portalHostLower ||
                (portalHostLower != null && com.example.data.stalker.StalkerPortalClient.sameRootDomain(h, portalHostLower))
            ) {
                portalHostLower.let { pHost ->
                    com.example.data.stalker.StalkerPortalClient.getSessionCookiesForHost(pHost).forEach { (k, v) ->
                        runCatching {
                            Cookie.Builder().name(k).value(v).domain(h).path("/").build()
                        }.getOrNull()?.let { merged[k] = it }
                    }
                }
                if (h != portalHostLower) {
                    com.example.data.stalker.StalkerPortalClient.getSessionCookiesForHost(h).forEach { (k, v) ->
                        runCatching {
                            Cookie.Builder().name(k).value(v).domain(h).path("/").build()
                        }.getOrNull()?.let { merged[k] = it }
                    }
                }
            }
            // 2. Explicit seeded pairs (initialSessionCookies & updated headers from liveSourceRefreshBlocking/sync)
            seededPairs[h]?.forEach { (k, v) ->
                runCatching {
                    Cookie.Builder().name(k).value(v).domain(h).path("/").build()
                }.getOrNull()?.let { merged[k] = it }
            }
            // 3. Server Set-Cookie cookies received on actual media/redirect responses win last
            dynamicCookies[h]?.values?.forEach { c ->
                merged[c.name] = c
            }
            return if (merged.isEmpty()) emptyList() else merged.values.toList()
        }
    }

    fun initPlayer(): ExoPlayer {
        engineReleased = false
        if (onRefreshLiveSource != null && engineScope == null) {
            engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        val cleanHeaders = sanitizeHeaders(extraHeaders)
        sanitizedHeaders = cleanHeaders

        val normalizedPortalHost = portalHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val cookieJar = HostScopedCookieJar(normalizedPortalHost).also { jar ->
            val targetHost = normalizedPortalHost ?: currentStreamUri?.host?.lowercase()
            val headerCookie = cleanHeaders["Cookie"] ?: cleanHeaders["cookie"]
            if (!targetHost.isNullOrBlank() && (!headerCookie.isNullOrBlank() || initialSessionCookies.isNotEmpty())) {
                jar.seedCookiesForHost(targetHost, headerCookie, initialSessionCookies)
            }
        }
        sessionCookieStore = cookieJar

        val okHttp = if (isVodContent) {
            OkHttpClient.Builder()
                .dns(FastDns)
                .cookieJar(cookieJar)
                .connectTimeout(6000, TimeUnit.MILLISECONDS)
                .readTimeout(15000, TimeUnit.MILLISECONDS)
                .writeTimeout(6000, TimeUnit.MILLISECONDS)
                .connectionPool(ConnectionPool(8, 45, TimeUnit.SECONDS))
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .build()
        } else {
            liveSharedBaseClient.newBuilder()
                .cookieJar(cookieJar)
                .connectTimeout(8000, TimeUnit.MILLISECONDS)
                .readTimeout(15000, TimeUnit.MILLISECONDS)
                .writeTimeout(8000, TimeUnit.MILLISECONDS)
                .addInterceptor { chain ->
                    val call = chain.call()
                    if (engineReleased) {
                        call.cancel()
                        throw IOException("Canceled")
                    }
                    activeHttpCalls.add(call)
                    try {
                        chain.proceed(chain.request())
                    } finally {
                        activeHttpCalls.remove(call)
                    }
                }
                .addNetworkInterceptor { chain ->
                    val orig = chain.request()
                    val hostLower = orig.url.host.lowercase()
                    val isLocalHost = hostLower == "127.0.0.1" || hostLower == "localhost"
                    latestResolvedHost = orig.url.host
                    if (!isLocalHost) {
                        FastDns.prewarm(orig.url.host)
                    }

                    val streamHostLower = currentStreamUri?.host?.lowercase()
                    val isPortalOrEdge = isLocalHost || (streamHostLower != null && (hostLower == streamHostLower ||
                        com.example.data.stalker.StalkerPortalClient.sameRootDomain(hostLower, streamHostLower))) ||
                        (normalizedPortalHost != null && (hostLower == normalizedPortalHost ||
                            com.example.data.stalker.StalkerPortalClient.sameRootDomain(hostLower, normalizedPortalHost)))
                    val req = if (!isPortalOrEdge && !cookieJar.hasCookiesForHost(hostLower)) {
                        // Strip portal-origin Cookie/Authorization/Referer after cross-host 302 CDN redirects
                        val stripped = orig.newBuilder()
                            .removeHeader("Authorization")
                            .removeHeader("Referer")
                        if (orig.header("Cookie") != null) {
                            stripped.removeHeader("Cookie")
                        }
                        stripped.build()
                    } else {
                        orig
                    }
                    chain.proceed(req)
                }
                .build()
        }
        httpClient = okHttp

        val userAgent = cleanHeaders["User-Agent"]
            ?: cleanHeaders["user-agent"]
            ?: "ZeroStream/2.2 (Linux; Android; ExoPlayer/1.5.1)"

        val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(if (isVodContent) 20_000_000L else 6_000_000L)
            .build()

        val byteProgressListener = object : androidx.media3.datasource.TransferListener {
            override fun onTransferInitializing(
                source: DataSource,
                dataSpec: androidx.media3.datasource.DataSpec,
                isNetwork: Boolean
            ) = Unit

            override fun onTransferStart(
                source: DataSource,
                dataSpec: androidx.media3.datasource.DataSpec,
                isNetwork: Boolean
            ) {
                if (isNetwork) {
                    lastNetworkBytesElapsedMs.set(SystemClock.elapsedRealtime())
                }
            }

            override fun onBytesTransferred(
                source: DataSource,
                dataSpec: androidx.media3.datasource.DataSpec,
                isNetwork: Boolean,
                bytesTransferred: Int
            ) {
                if (isNetwork && bytesTransferred > 0) {
                    lastNetworkBytesElapsedMs.set(SystemClock.elapsedRealtime())
                }
            }

            override fun onTransferEnd(
                source: DataSource,
                dataSpec: androidx.media3.datasource.DataSpec,
                isNetwork: Boolean
            ) = Unit
        }

        val httpFactory = OkHttpDataSource.Factory(okHttp)
            .setUserAgent(userAgent)
            .setTransferListener(object : androidx.media3.datasource.TransferListener {
                override fun onTransferInitializing(
                    source: DataSource,
                    dataSpec: androidx.media3.datasource.DataSpec,
                    isNetwork: Boolean
                ) {
                    bandwidthMeter.onTransferInitializing(source, dataSpec, isNetwork)
                    byteProgressListener.onTransferInitializing(source, dataSpec, isNetwork)
                }

                override fun onTransferStart(
                    source: DataSource,
                    dataSpec: androidx.media3.datasource.DataSpec,
                    isNetwork: Boolean
                ) {
                    bandwidthMeter.onTransferStart(source, dataSpec, isNetwork)
                    byteProgressListener.onTransferStart(source, dataSpec, isNetwork)
                }

                override fun onBytesTransferred(
                    source: DataSource,
                    dataSpec: androidx.media3.datasource.DataSpec,
                    isNetwork: Boolean,
                    bytesTransferred: Int
                ) {
                    bandwidthMeter.onBytesTransferred(source, dataSpec, isNetwork, bytesTransferred)
                    byteProgressListener.onBytesTransferred(source, dataSpec, isNetwork, bytesTransferred)
                }

                override fun onTransferEnd(
                    source: DataSource,
                    dataSpec: androidx.media3.datasource.DataSpec,
                    isNetwork: Boolean
                ) {
                    bandwidthMeter.onTransferEnd(source, dataSpec, isNetwork)
                    byteProgressListener.onTransferEnd(source, dataSpec, isNetwork)
                }
            })

        if (cleanHeaders.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(cleanHeaders)
        }
        httpDataSourceFactory = httpFactory

        val baseUpstreamFactory: DataSource.Factory = DefaultDataSource.Factory(context, httpFactory)
        val progressiveUpstreamFactory: DataSource.Factory = if (isVodContent) {
            baseUpstreamFactory
        } else {
            LiveBufferedDataSource.Factory(baseUpstreamFactory)
        }
        val hlsUpstreamFactory: DataSource.Factory = baseUpstreamFactory

        val tsFlags = DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS

        val extractorsFactory = DefaultExtractorsFactory()
            .setTsExtractorFlags(tsFlags)
            .setTsExtractorTimestampSearchBytes(600 * 188)
            .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)

        val liveLoadErrorPolicy = if (isVodContent) null else LiveLoadErrorHandlingPolicy(maxRetries = 2, hlsLiveResilient = false)
        val hlsLiveErrorPolicy = if (isVodContent) null else LiveLoadErrorHandlingPolicy(maxRetries = 10, hlsLiveResilient = true)
        val factory = DefaultMediaSourceFactory(progressiveUpstreamFactory, extractorsFactory)
        if (isVodContent) {
            val capturingSubFactory = CapturingSubtitleParserFactory(
                delegate = DefaultSubtitleParserFactory(),
                buffer = liveCueBuffer
            )
            factory.setSubtitleParserFactory(capturingSubFactory)
            hlsMediaSourceFactory = null
        } else {
            factory.setLoadErrorHandlingPolicy(liveLoadErrorPolicy!!)

            // Must probe first TS segment (allowChunklessPreparation = false) so muxed MP2/AC3/E-AC3
            // audio tracks omitted from HLS master/variant manifests are never silently dropped.
            hlsMediaSourceFactory = HlsMediaSource.Factory(hlsUpstreamFactory)
                .setAllowChunklessPreparation(false)
                .setExtractorFactory(
                    DefaultHlsExtractorFactory(tsFlags, true)
                )
                .setLoadErrorHandlingPolicy(hlsLiveErrorPolicy!!)
        }
        mediaSourceFactory = factory

        val isLowRam = isLowRamDevice()
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        val constrainedHeap = isLowRam || maxHeapMb <= 384L
        val capProfile = PlayerStreamHelpers.resolvePlaybackCapProfile(context)
        val isRealAmlogic = PlayerStreamHelpers.isAmlogicSoC()
        val isTvDevice = capProfile.isTvDevice
        val downmixSurroundToStereo = PlayerStreamHelpers.shouldDownmixSurroundToStereo(context, forceStereoPcm)

        val loadControl = if (isVodContent) {
            DefaultLoadControl.Builder()
                .setAllocator(DefaultAllocator(true, if (constrainedHeap || isTvDevice) 32 * 1024 else 64 * 1024))
                .setBufferDurationsMs(
                    if (constrainedHeap || isTvDevice) 6_000 else 10_000,
                    if (constrainedHeap || isTvDevice) 14_000 else 22_000,
                    250,
                    500
                )
                .setTargetBufferBytes(
                    if (constrainedHeap || isTvDevice) 12 * 1024 * 1024 else 22 * 1024 * 1024
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(if (constrainedHeap || isTvDevice) 3_000 else 8_000, true)
                .build()
        } else {
            val liveBuf = buildLiveBufferConfig(constrainedHeap, isTvDevice)
            DefaultLoadControl.Builder()
                .setAllocator(DefaultAllocator(true, if (constrainedHeap || isTvDevice) 32 * 1024 else 64 * 1024))
                .setBufferDurationsMs(
                    liveBuf.minBufferMs,
                    liveBuf.maxBufferMs,
                    liveBuf.bufferForPlaybackMs,
                    liveBuf.bufferForPlaybackAfterRebufferMs
                )
                .setTargetBufferBytes(liveBuf.targetBufferBytes)
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(liveBuf.backBufferMs, false)
                .build()
        }

        val trackSelector = DefaultTrackSelector(context).apply {
            val builder = PlayerStreamHelpers.applyDeviceVideoCaps(
                buildUponParameters(),
                capProfile
            )
                .setTunnelingEnabled(false)
                .setAllowVideoMixedMimeTypeAdaptiveness(!isTvDevice)
                .setAllowVideoNonSeamlessAdaptiveness(!isTvDevice)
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

        val renderersFactory = UniversalRenderersFactory(
            context = context,
            preferUniversal8Bit = preferUniversal8Bit || forceSoftwareVideo,
            downmixSurroundToStereo = downmixSurroundToStereo,
            capProfile = capProfile,
            silentAudioProcessor = silentAudioProcessor
        ).apply {
            setExtensionRendererMode(
                if (forceSoftwareAudio || !settings.hardwareAudioDecoding) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                }
            )
            setAllowedVideoJoiningTimeMs(if (isTvDevice) 10_000L else 5_000L)
            setEnableDecoderFallback(true)
            setMediaCodecSelector(buildCodecSelector())
            if (!forceSoftwareVideo &&
                (!settings.amlogicFix || !isRealAmlogic) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
            ) {
                forceEnableMediaCodecAsynchronousQueueing()
            }
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exoBuilder = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setBandwidthMeter(bandwidthMeter)
            .setAudioAttributes(audioAttributes, false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setPauseAtEndOfMediaItems(false)
            .setUsePlatformDiagnostics(false)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)

        if (!isVodContent) {
            exoBuilder.setLivePlaybackSpeedControl(
                DefaultLivePlaybackSpeedControl.Builder()
                    .setFallbackMinPlaybackSpeed(1.0f)
                    .setFallbackMaxPlaybackSpeed(1.0f)
                    .build()
            )
        }

        val exo = exoBuilder.build()
        exo.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT

        silentAudioWatchdog = SilentAudioWatchdog(
            player = exo,
            handler = handler,
            processor = silentAudioProcessor,
            forceSoftwareAudio = forceSoftwareAudio || !settings.hardwareAudioDecoding,
            isSoftwareCodec = { isSoftwareCodecName(it) },
            activeAudioCodecProvider = { activeAudioDecoderName },
            onFallbackRequired = { reason ->
                triggerAudioSoftwareFallback(exo, reason)
            },
            initialGracePeriodMs = if (isVodContent) 0L else CHANNEL_OPEN_GRACE_PERIOD_MS
        ).also { it.start() }

        if (!isVodContent) {
            exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.NEXT_SYNC)
            exo.setVideoFrameMetadataListener { _, _, _, _ ->
                streamFixingEngine?.onVideoFrameRendered()
            }
            streamFixingEngine = FastStreamFixingEngine(
                player = exo,
                handler = handler,
                isLiveStream = { !isVodContent && !isStaticLongVod(exo) },
                onSeamlessRefreshNeeded = {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFastRefreshElapsedMs <= 15_000L) {
                        consecutiveFastRefreshCount++
                    } else {
                        consecutiveFastRefreshCount = 0
                    }
                    lastFastRefreshElapsedMs = now
                    val isProxied = StalkerHlsProxyManager.isLocalProxyUri(
                        currentMediaItem?.localConfiguration?.uri ?: currentStreamUri
                    )
                    triggerZeroMsRefresh(
                        forceImmediate = true,
                        resolveFreshUrl = isProxied || consecutiveFastRefreshCount >= 1
                    )
                },
                onRecoveryActionTaken = { actionElapsedMs ->
                    lastPlaybackAdvanceElapsedMs = actionElapsedMs
                    lastBufferAdvanceElapsedMs = actionElapsedMs
                },
                isUltraFastFixerEnabled = { true },
                isProxiedStream = {
                    StalkerHlsProxyManager.isLocalProxyUri(
                        currentMediaItem?.localConfiguration?.uri ?: currentStreamUri
                    )
                }
            )
        }

        setupPlayerListeners(exo)
        player = exo
        return exo
    }

    private fun triggerAudioSoftwareFallback(exo: ExoPlayer, reason: String) {
        if (recoveryTriggered || forceSoftwareAudio || recoveryTier >= MAX_RECOVERY_TIERS) return
        val callback = onEngineRecoveryNeeded ?: return
        recoveryTriggered = true
        activeAudioDecoderName?.takeIf { it.isNotBlank() }?.let {
            sessionBlacklistedCodecs.add(it)
            Log.w(tag, "Blacklisted silent/failing audio codec: $it")
        }
        val resumeAt = if (isVodContent || isStaticLongVod(exo)) {
            runCatching { exo.currentPosition.takeIf { it > 0L } ?: lastStaticResumePosMs }
                .getOrDefault(lastStaticResumePosMs)
                .coerceAtLeast(0L)
        } else {
            0L
        }
        Log.w(tag, "Triggering software audio fallback ($reason)")
        callback.invoke(
            DecoderRecoveryRequest(
                resumePosMs = resumeAt,
                forceSoftwareVideo = forceSoftwareVideo,
                forceSoftwareAudio = true,
                forceStereoPcm = true,
                useTextureView = false,
                preferUniversal8Bit = preferUniversal8Bit,
                reason = reason
            )
        )
    }

    private fun isLowRamDevice(): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val totalMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else 4096L
            am.isLowRamDevice || totalMb <= 2048L
        } catch (_: Exception) {
            false
        }
    }

    fun buildCodecSelector(): MediaCodecSelector {
        return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            selectDecodersForMime(
                mimeType = mimeType,
                requiresSecureDecoder = requiresSecureDecoder,
                requiresTunnelingDecoder = requiresTunnelingDecoder
            )
        }
    }

    internal fun selectDecodersForMime(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
        provider: ((String, Boolean, Boolean) -> List<MediaCodecInfo>)? = null
    ): List<MediaCodecInfo> {
        val tunneling = if (settings.amlogicFix || isVodContent) false else requiresTunnelingDecoder
        val rawInfos = try {
            provider?.invoke(mimeType, requiresSecureDecoder, tunneling)
                ?: MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, tunneling)
        } catch (_: Exception) {
            emptyList()
        }

        return rankDecoderInfos(
            rawInfos = rawInfos,
            mimeType = mimeType,
            useSoftwareVideoFirst = forceSoftwareVideo || !settings.hardwareVideoDecoding,
            useSoftwareAudioFirst = forceSoftwareAudio || !settings.hardwareAudioDecoding,
            amlogicFix = settings.amlogicFix,
            blacklistedCodecs = sessionBlacklistedCodecs
        )
    }

    fun updateDynamicHeaders(newHeaders: Map<String, String>, hostHint: String? = portalHost) {
        if (engineReleased) return
        val clean = sanitizeHeaders(newHeaders)
        if (clean.isEmpty()) return
        sanitizedHeaders = clean
        (clean["User-Agent"] ?: clean["user-agent"])?.let { ua ->
            httpDataSourceFactory?.setUserAgent(ua)
        }
        httpDataSourceFactory?.setDefaultRequestProperties(clean)
        val targetHost = hostHint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: portalHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: currentStreamUri?.host?.lowercase()
        val hdrCookie = clean["Cookie"] ?: clean["cookie"]
        if (!targetHost.isNullOrBlank()) {
            sessionCookieStore?.seedCookiesForHost(
                targetHost,
                hdrCookie,
                com.example.data.stalker.StalkerPortalClient.getSessionCookiesForHost(targetHost)
            )
        }
    }

    fun buildMediaItem(uri: Uri, mimeTypeHint: String? = null): MediaItem {
        currentStreamUri = uri
        latestResolvedHost = uri.host
        uri.host?.let { host ->
            if (host != "127.0.0.1" && !host.equals("localhost", ignoreCase = true)) {
                FastDns.prewarm(host)
            }
            val headerCookie = sanitizedHeaders["Cookie"] ?: sanitizedHeaders["cookie"]
            val hostCookies = if (portalHost.isNullOrBlank() ||
                portalHost.equals(host, ignoreCase = true) ||
                com.example.data.stalker.StalkerPortalClient.sameRootDomain(host, portalHost)
            ) {
                com.example.data.stalker.StalkerPortalClient.getSessionCookiesForHost(portalHost ?: host)
                    .ifEmpty { initialSessionCookies }
            } else {
                emptyMap()
            }
            if (!headerCookie.isNullOrBlank() || hostCookies.isNotEmpty()) {
                sessionCookieStore?.seedCookiesForHost(host, headerCookie, hostCookies)
            }
        }

        val uriStr = uri.toString().lowercase(Locale.US)
        val builder = MediaItem.Builder().setUri(uri)

        var resolvedMimeType: String? = null
        when {
            !mimeTypeHint.isNullOrBlank() -> {
                resolvedMimeType = mimeTypeHint
                builder.setMimeType(resolvedMimeType)
            }
            uriStr.endsWith(".m3u8") ||
                uriStr.contains(".m3u8?") ||
                uriStr.contains("/hls/") ||
                uriStr.contains("extension=m3u8") ||
                uriStr.contains("output=m3u8") ||
                uriStr.contains("type=m3u8") -> {
                resolvedMimeType = MimeTypes.APPLICATION_M3U8
                builder.setMimeType(resolvedMimeType)
            }
            uriStr.endsWith(".mpd") ||
                uriStr.contains(".mpd?") ||
                uriStr.contains("/dash/") ||
                uriStr.contains("extension=mpd") ||
                uriStr.contains("output=mpd") -> {
                resolvedMimeType = MimeTypes.APPLICATION_MPD
                builder.setMimeType(resolvedMimeType)
            }
            uriStr.startsWith("rtsp://") || uriStr.startsWith("rtsps://") -> {
                resolvedMimeType = MimeTypes.APPLICATION_RTSP
                builder.setMimeType(resolvedMimeType)
            }
        }

        if (!isVodContent &&
            (resolvedMimeType == MimeTypes.APPLICATION_M3U8 || resolvedMimeType == MimeTypes.APPLICATION_MPD)
        ) {
            builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setMinPlaybackSpeed(1.0f)
                    .setMaxPlaybackSpeed(1.0f)
                    .build()
            )
        }

        return builder.build()
    }

    private fun isLocalUri(): Boolean {
        val scheme = currentStreamUri?.scheme?.lowercase(Locale.US)
        return scheme == "file" || scheme == "content"
    }

    private fun isStaticLongVod(exo: ExoPlayer): Boolean {
        if (isVodContent || isLocalUri()) return true
        val duration = exo.duration
        return duration != C.TIME_UNSET && duration > 180_000L && !exo.isCurrentMediaItemLive
    }

    fun canSafelySeek(): Boolean {
        val exo = player ?: return false
        return exo.isCurrentMediaItemSeekable &&
            !exo.isCurrentMediaItemLive &&
            isStaticLongVod(exo)
    }

    fun seekSafely(deltaMs: Long) {
        val exo = player ?: return
        if (!canSafelySeek()) return

        val duration = exo.duration
        val current = exo.currentPosition.coerceAtLeast(0L)
        val maxTarget = if (duration > 1000L) duration - 1000L else duration.coerceAtLeast(0L)
        val target = (current + deltaMs).coerceIn(0L, maxTarget)
        exo.seekTo(target)
    }

    fun getAudioTracks(): List<VodAudioTrack> {
        val exo = player ?: return emptyList()
        val result = ArrayList<VodAudioTrack>()
        var trackCounter = 0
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
        return result
    }

    fun selectAudioTrack(track: VodAudioTrack) {
        val exo = player ?: return
        val params = exo.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(track.group.mediaTrackGroup, track.trackIndex))
            .build()
        exo.trackSelectionParameters = params
    }

    fun getSubtitleTracks(): List<VodSubtitleTrack> {
        val exo = player ?: return emptyList()
        val result = ArrayList<VodSubtitleTrack>()
        var counter = 0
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
        return result
    }

    fun selectSubtitleTrack(track: VodSubtitleTrack?) {
        val exo = player ?: return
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

    private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for ((k, v) in headers) {
            val key = k.trim()
            val value = v.trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                if (key.equals("Host", ignoreCase = true) ||
                    key.equals("Connection", ignoreCase = true) ||
                    key.equals("Content-Length", ignoreCase = true)
                ) {
                    continue
                }
                val keyValid = key.all { it.code in 33..126 && it != ':' }
                val valValid = value.all { it.code in 32..126 }
                if (keyValid && valValid) {
                    result[key] = value
                }
            }
        }
        return result
    }

    private fun setupPlayerListeners(exo: ExoPlayer) {
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeVideoDecoderName = decoderName
                Log.d(tag, "Video decoder initialized: $decoderName")
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeAudioDecoderName = decoderName
                Log.d(tag, "Audio decoder initialized: $decoderName")
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                silentAudioWatchdog?.onVideoFrameRendered()
                streamFixingEngine?.onFrameRendered()
            }

            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception
            ) {
                Log.w(tag, "AudioSink error observed: ${audioSinkError.message}", audioSinkError)
                silentAudioWatchdog?.onAudioSinkError()
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                Log.w(tag, "AudioCodec error observed: ${audioCodecError.message}", audioCodecError)
                silentAudioWatchdog?.onAudioSinkError()
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> {
                        if (isStaticLongVod(exo)) {
                            Log.d(tag, "VOD reached natural end.")
                        } else if (settings.zeroRefreshEngine) {
                            consecutiveErrorCount = 0
                            triggerZeroMsRefresh(forceImmediate = true, resolveFreshUrl = true)
                        }
                    }
                    Player.STATE_READY -> {
                        hasOpenedCurrentChannel = true
                        val now = SystemClock.elapsedRealtime()
                        lastObservedPositionMs = exo.currentPosition
                        lastObservedBufferedMs = exo.bufferedPosition
                        lastPlaybackAdvanceElapsedMs = now
                        lastBufferAdvanceElapsedMs = now
                        consecutiveErrorCount = 0
                        streamFixingEngine?.onPlaybackReady(now)
                        if (!isVodContent && !exo.playWhenReady) {
                            exo.playWhenReady = true
                        }
                    }
                    Player.STATE_BUFFERING -> {
                        if (isStaticLongVod(exo) && exo.currentPosition > 0) {
                            lastStaticResumePosMs = exo.currentPosition
                        }
                    }
                    Player.STATE_IDLE -> {}
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!isVodContent && !playWhenReady && !engineReleased) {
                    exo.playWhenReady = true
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (engineReleased) return
                Log.w(tag, "Player error (${error.errorCodeName}): ${error.message}", error)
                com.example.diagnostics.ZenLogRecorder.error(
                    com.example.diagnostics.ZenLogRecorder.LogCategory.PLAYBACK_LIVE,
                    tag,
                    "Live TV error (${error.errorCodeName}, host=${currentStreamUri?.host}): ${error.message}",
                    error
                )

                if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.cause is IOException
                ) {
                    currentStreamUri?.host?.takeUnless {
                        it == "127.0.0.1" || it.equals("localhost", ignoreCase = true)
                    }?.let {
                        FastDns.invalidate(it)
                        FastDns.prewarm(it)
                    }
                    latestResolvedHost?.takeUnless {
                        it == "127.0.0.1" || it.equals("localhost", ignoreCase = true)
                    }?.let { host ->
                        if (host != currentStreamUri?.host) {
                            FastDns.invalidate(host)
                            FastDns.prewarm(host)
                        }
                    }
                }

                if (isVodContent || isStaticLongVod(exo)) {
                    handleVodPlaybackError(exo, error)
                    return
                }

                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBehindLiveWindowTimestamp < 20_000L) {
                        behindLiveWindowStreak++
                    } else {
                        behindLiveWindowStreak = 1
                    }
                    lastBehindLiveWindowTimestamp = now
                    consecutiveErrorCount = 0
                    lastPlaybackAdvanceElapsedMs = now
                    lastBufferAdvanceElapsedMs = now
                    val isProxied = StalkerHlsProxyManager.isLocalProxyUri(
                        currentMediaItem?.localConfiguration?.uri ?: currentStreamUri
                    )
                    if (behindLiveWindowStreak >= 4 && (onRefreshLiveSource != null || isProxied) && settings.zeroRefreshEngine) {
                        Log.w(tag, "Repeated BEHIND_LIVE_WINDOW ($behindLiveWindowStreak) — refreshing live stream token")
                        behindLiveWindowStreak = 0
                        triggerZeroMsRefresh(forceImmediate = true, resolveFreshUrl = true)
                    } else {
                        Log.w(tag, "Behind live window — snapping back to live edge immediately")
                        exo.seekToDefaultPosition()
                        exo.prepare()
                        exo.playWhenReady = true
                    }
                    return
                }

                val isLiveAudioFailure = error.errorCode in 5000..5999 ||
                    (error.cause?.message?.contains("audio", ignoreCase = true) == true)
                if (isLiveAudioFailure && !forceSoftwareAudio && !recoveryTriggered &&
                    recoveryTier < MAX_RECOVERY_TIERS && onEngineRecoveryNeeded != null
                ) {
                    triggerAudioSoftwareFallback(exo, "Live audio error ${error.errorCodeName}")
                    return
                }

                if (!StalkerHlsProxyManager.isLocalProxyUri(
                        currentMediaItem?.localConfiguration?.uri ?: currentStreamUri
                    ) && onDirectStartupError?.invoke(error) == true
                ) {
                    return
                }

                if (settings.zeroRefreshEngine) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastErrorTimestamp < 12_000L) {
                        consecutiveErrorCount++
                    } else {
                        consecutiveErrorCount = 1
                    }
                    lastErrorTimestamp = now

                    val isLocalProxyHttpError = StalkerHlsProxyManager.isLocalProxyUri(
                        currentMediaItem?.localConfiguration?.uri ?: currentStreamUri
                    ) && error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                    val hasResolver = onRefreshLiveSource != null
                    val delayMs = if (isLocalProxyHttpError) {
                        when (consecutiveErrorCount) {
                            1 -> 1_500L
                            2 -> 3_000L
                            3 -> 6_000L
                            else -> 8_000L
                        }
                    } else {
                        when {
                            consecutiveErrorCount <= 1 -> if (hasResolver) 0L else 250L
                            consecutiveErrorCount == 2 -> 400L
                            consecutiveErrorCount == 3 -> 1_000L
                            else -> 2_500L
                        }
                    }
                    val shouldResolveFresh = if (isLocalProxyHttpError) {
                        consecutiveErrorCount >= 2
                    } else {
                        hasResolver || consecutiveErrorCount >= 2
                    }
                    pendingErrorRetryRunnable?.let { handler.removeCallbacks(it) }
                    val retryTask = Runnable {
                        pendingErrorRetryRunnable = null
                        if (player == exo) {
                            triggerZeroMsRefresh(forceImmediate = true, resolveFreshUrl = shouldResolveFresh)
                        }
                    }
                    pendingErrorRetryRunnable = retryTask
                    if (delayMs == 0L) {
                        handler.post(retryTask)
                    } else {
                        handler.postDelayed(retryTask, delayMs)
                    }
                }
            }
        })
    }

    private fun handleVodPlaybackError(exo: ExoPlayer, error: PlaybackException) {
        val resumeAt = (exo.currentPosition.takeIf { it > 0 } ?: lastStaticResumePosMs).coerceAtLeast(0L)

        // Extract and blacklist failing codec (e.g. c2.mtk.hevc.decoder on 10-bit HEVC MKVs)
        extractFailedCodecName(error, activeVideoDecoderName, activeAudioDecoderName)?.let { codec ->
            sessionBlacklistedCodecs.add(codec)
            Log.w(tag, "Blacklisted failing codec for universal compatibility: $codec")
        }

        val isDecoderOrAudioFailure = isCodecOrRenderFailure(error)
        if (isDecoderOrAudioFailure && !recoveryTriggered && recoveryTier < MAX_RECOVERY_TIERS) {
            val isAudioError = error.errorCode in 5000..5999 ||
                (error.cause?.message?.contains("audio", ignoreCase = true) == true)

            val nextSoftwareVideo = forceSoftwareVideo || !isAudioError || recoveryTier >= 1
            val nextSoftwareAudio = forceSoftwareAudio || isAudioError || recoveryTier >= 1
            val nextStereoPcm = forceStereoPcm || isAudioError || recoveryTier >= 1
            val nextTextureView = recoveryTier >= 1
            val nextRequest = DecoderRecoveryRequest(
                resumePosMs = resumeAt,
                forceSoftwareVideo = nextSoftwareVideo,
                forceSoftwareAudio = nextSoftwareAudio,
                forceStereoPcm = nextStereoPcm,
                useTextureView = nextTextureView,
                preferUniversal8Bit = true,
                reason = error.errorCodeName
            )

            if (onEngineRecoveryNeeded != null) {
                recoveryTriggered = true
                handler.post {
                    onEngineRecoveryNeeded.invoke(nextRequest)
                }
                return
            }
        }

        consecutiveErrorCount++
        val isTransientIo = error.errorCode in 2000..2999
        val item = currentMediaItem
        if (item != null && isTransientIo && consecutiveErrorCount <= 2) {
            handler.postDelayed({
                if (player == exo) {
                    try {
                        exo.setMediaItem(item, resumeAt)
                        exo.prepare()
                        exo.playWhenReady = true
                    } catch (e: Throwable) {
                        Log.e(tag, "VOD IO recovery failed: ${e.message}")
                        onVodFatalError?.invoke(error.errorCodeName)
                    }
                }
            }, 600L)
        } else {
            onVodFatalError?.invoke(error.localizedMessage ?: error.errorCodeName)
        }
    }

    private fun createConfiguredMediaSource(item: MediaItem): MediaSource {
        val hlsFactory = hlsMediaSourceFactory
        if (!isVodContent &&
            hlsFactory != null &&
            item.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8
        ) {
            return hlsFactory.createMediaSource(item)
        }
        return mediaSourceFactory.createMediaSource(item)
    }

    fun playStream(mediaItem: MediaItem, startPositionMs: Long = 0L) {
        hasOpenedCurrentChannel = false
        currentMediaItem = mediaItem
        lastStaticResumePosMs = startPositionMs.coerceAtLeast(0L)
        consecutiveFastRefreshCount = 0
        lastFastRefreshElapsedMs = 0L
        consecutiveErrorCount = 0
        recoveryTriggered = false
        val now = SystemClock.elapsedRealtime()
        channelOpenElapsedMs = now
        lastObservedPositionMs = -1L
        lastObservedBufferedMs = -1L
        lastPlaybackAdvanceElapsedMs = now
        lastBufferAdvanceElapsedMs = now
        lastNetworkBytesElapsedMs.set(0L)
        player?.let { exo ->
            val mediaSource = createConfiguredMediaSource(mediaItem)
            if (startPositionMs > 0L) {
                exo.setMediaSource(mediaSource, startPositionMs)
            } else {
                exo.setMediaSource(mediaSource, true)
            }
            exo.prepare()
            exo.playWhenReady = true
            if (!isVodContent) {
                silentAudioWatchdog?.resetChannelOpenTimer(now)
                startWatchdog()
                streamFixingEngine?.resetForNewChannel(now)
            }
        }
    }

    fun markChannelOpened() {
        hasOpenedCurrentChannel = true
    }

    fun triggerZeroMsRefresh(forceImmediate: Boolean = false, resolveFreshUrl: Boolean = false) {
        if (engineReleased) return
        val exo = player ?: return
        val item = currentMediaItem ?: return

        val now = SystemClock.elapsedRealtime()
        if (!forceImmediate && (now - channelOpenElapsedMs < CHANNEL_OPEN_GRACE_PERIOD_MS || now - lastRefreshElapsedMs < MIN_WATCHDOG_REFRESH_GAP_MS)) {
            return
        }
        lastRefreshElapsedMs = now
        pendingErrorRetryRunnable?.let {
            handler.removeCallbacks(it)
            pendingErrorRetryRunnable = null
        }

        val activeUri = item.localConfiguration?.uri ?: currentStreamUri
        val isProxiedLive = !isVodContent && StalkerHlsProxyManager.isLocalProxyUri(activeUri)
        val resolver = onRefreshLiveSource
        val scope = engineScope
        if (!isVodContent && (resolveFreshUrl || isProxiedLive) && (resolver != null || isProxiedLive)) {
            if (!asyncRefreshInFlight.compareAndSet(false, true)) {
                return
            }
            val ioScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
                engineScope = it
            }
            ioScope.launch {
                val refreshed = try {
                    resolver?.invoke()
                } catch (_: Throwable) {
                    null
                } finally {
                    asyncRefreshInFlight.set(false)
                }
                if (refreshed == null && isProxiedLive) {
                    val sid = StalkerHlsProxyManager.extractSessionIdFromUri(activeUri)
                    if (sid != null) {
                        StalkerHlsProxyManager.restartLiveStreamUpstream(context, sid)
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (engineReleased || player !== exo) return@withContext
                    val nextItem = if (refreshed != null) {
                        val (freshUri, freshHeaders) = refreshed
                        val clean = sanitizeHeaders(freshHeaders)
                        if (clean.isNotEmpty()) {
                            sanitizedHeaders = clean
                            (clean["User-Agent"] ?: clean["user-agent"])?.let { ua ->
                                httpDataSourceFactory?.setUserAgent(ua)
                            }
                            httpDataSourceFactory?.setDefaultRequestProperties(clean)
                            val targetHost = portalHost?.trim()?.lowercase() ?: freshUri.host?.lowercase()
                            val hdrCookie = clean["Cookie"] ?: clean["cookie"]
                            sessionCookieStore?.seedCookiesForHost(
                                targetHost,
                                hdrCookie,
                                com.example.data.stalker.StalkerPortalClient.getSessionCookiesForHost(targetHost)
                            )
                        }
                        buildMediaItem(freshUri).also { currentMediaItem = it }
                    } else {
                        item
                    }
                    executeSeamlessRefresh(exo, nextItem)
                }
            }
            return
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            executeSeamlessRefresh(exo, item)
        } else {
            handler.post { executeSeamlessRefresh(exo, item) }
        }
    }

    private fun executeSeamlessRefresh(exo: ExoPlayer, item: MediaItem) {
        try {
            if (engineReleased || player == null || player != exo) return
            val applySwap = {
                if (!engineReleased && player == exo) {
                    val now = SystemClock.elapsedRealtime()
                    lastObservedPositionMs = -1L
                    lastObservedBufferedMs = -1L
                    lastPlaybackAdvanceElapsedMs = now
                    lastBufferAdvanceElapsedMs = now
                    streamFixingEngine?.onRefreshCompleted(now)

                    // Keep existing ExoPlayer + attached Surface untouched so last rendered frame stays visible (0 black screen)
                    exo.setMediaSource(createConfiguredMediaSource(item), true)
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }
            val holdHook = onBeforeSeamlessRefresh
            if (holdHook != null) {
                holdHook.invoke(applySwap)
            } else {
                applySwap()
            }
        } catch (e: Exception) {
            Log.e(tag, "Error during 0ms refresh: ${e.message}")
        }
    }

    private fun startWatchdog() {
        if (!settings.zeroRefreshEngine) return
        isWatchdogActive = true
        val now = SystemClock.elapsedRealtime()
        lastPlaybackAdvanceElapsedMs = now
        lastBufferAdvanceElapsedMs = now
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun stopWatchdog() {
        isWatchdogActive = false
        handler.removeCallbacks(watchdogRunnable)
    }

    @androidx.annotation.VisibleForTesting
    internal fun checkStreamHealth(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val exo = player ?: return
        if (!exo.playWhenReady) {
            exo.playWhenReady = true
            return
        }

        if (isStaticLongVod(exo)) {
            return
        }

        val now = nowElapsedMs
        val currentPos = exo.currentPosition
        val bufferedPos = exo.bufferedPosition

        // Fast and normal recovery strictly locked out during first 20 seconds of channel opening
        if (now - channelOpenElapsedMs < CHANNEL_OPEN_GRACE_PERIOD_MS) {
            lastObservedPositionMs = currentPos
            lastObservedBufferedMs = bufferedPos
            lastPlaybackAdvanceElapsedMs = now
            lastBufferAdvanceElapsedMs = now
            return
        }

        if (lastPlaybackAdvanceElapsedMs == 0L) lastPlaybackAdvanceElapsedMs = now
        if (lastBufferAdvanceElapsedMs == 0L) lastBufferAdvanceElapsedMs = now

        if (currentPos != lastObservedPositionMs) {
            lastObservedPositionMs = currentPos
            lastPlaybackAdvanceElapsedMs = now
        }
        if (bufferedPos != lastObservedBufferedMs) {
            lastObservedBufferedMs = bufferedPos
            lastBufferAdvanceElapsedMs = now
        }

        val playStalledMs = now - lastPlaybackAdvanceElapsedMs
        val bufStalledMs = now - lastBufferAdvanceElapsedMs

        when (exo.playbackState) {
            Player.STATE_BUFFERING -> {
                val lastNetMs = lastNetworkBytesElapsedMs.get()
                val activelyDownloadingFirstSegment = !hasOpenedCurrentChannel &&
                    lastNetMs >= channelOpenElapsedMs &&
                    (now - lastNetMs) < DEAD_BUFFERING_STALL_MS &&
                    (now - channelOpenElapsedMs) < MAX_OPEN_BYTE_FLOW_WAIT_MS
                if (activelyDownloadingFirstSegment) {
                    return
                }
                // Dead socket / hung segment (including position 0 after connect/reconnect)
                if ((playStalledMs >= DEAD_BUFFERING_STALL_MS && bufStalledMs >= DEAD_BUFFERING_STALL_MS) ||
                    playStalledMs >= MAX_BUFFERING_STALL_MS
                ) {
                    triggerZeroMsRefresh(forceImmediate = false, resolveFreshUrl = true)
                }
            }
            Player.STATE_READY -> {
                // AudioTrack / decoder clock freeze while reporting STATE_READY
                if (playStalledMs >= READY_FREEZE_STALL_MS) {
                    triggerZeroMsRefresh(forceImmediate = false, resolveFreshUrl = true)
                }
            }
            else -> {}
        }
    }

    fun cancelActiveHttpCalls() {
        if (activeHttpCalls.isEmpty()) return
        val snapshot = activeHttpCalls.toList()
        activeHttpCalls.clear()
        snapshot.forEach { call -> runCatching { call.cancel() } }
    }

    fun cancelChannelOpenAndStop() {
        release()
    }

    fun release() {
        engineReleased = true
        asyncRefreshInFlight.set(false)
        engineScope?.cancel()
        engineScope = null
        silentAudioWatchdog?.stop()
        silentAudioWatchdog = null
        streamFixingEngine?.stop()
        streamFixingEngine = null
        stopWatchdog()
        pendingErrorRetryRunnable = null
        handler.removeCallbacksAndMessages(null)
        cancelActiveHttpCalls()
        runCatching { player?.stop() }
        runCatching { player?.clearVideoSurface() }
        runCatching { player?.release() }
        player = null
        hlsMediaSourceFactory = null
        httpDataSourceFactory = null
        sessionCookieStore = null
        currentMediaItem = null
    }

    private class CapturingSubtitleParserFactory(
        private val delegate: DefaultSubtitleParserFactory,
        private val buffer: LiveCueCaptureBuffer
    ) : SubtitleParser.Factory {
        override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)

        override fun getCueReplacementBehavior(format: Format): Int =
            delegate.getCueReplacementBehavior(format)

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
                    inner.parse(data, offset, length, outputOptions) { cuesWithTiming ->
                        buffer.onCuesParsed(cuesWithTiming)
                        output.accept(cuesWithTiming)
                    }
                }

                override fun getCueReplacementBehavior(): Int = inner.cueReplacementBehavior

                override fun reset() {
                    inner.reset()
                }
            }
        }
    }

    private class UniversalRenderersFactory(
        context: Context,
        private val preferUniversal8Bit: Boolean,
        private val downmixSurroundToStereo: Boolean,
        private val capProfile: PlayerStreamHelpers.PlaybackCapProfile,
        private val silentAudioProcessor: SilentAudioDetectorProcessor
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
                .setMinPcmBufferDurationUs(250_000)
                .setMaxPcmBufferDurationUs(if (capProfile.isTvDevice) 500_000 else 750_000)
                .setPcmBufferMultiplicationFactor(if (capProfile.isTvDevice) 3 else 4)
                .build()
            val downmixProcessor = StereoDownmixAudioProcessor(enabled = downmixSurroundToStereo)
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
            val compatRenderer = object : MediaCodecVideoRenderer(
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
                    PlayerStreamHelpers.applyLowOverheadMediaFormat(
                        mf = mf,
                        format = format,
                        profile = capProfile,
                        preferUniversal8Bit = preferUniversal8Bit
                    )
                    return mf
                }
            }
            out.add(compatRenderer)
        }
    }

    companion object {
        private const val MAX_RECOVERY_TIERS = 2
        private const val WATCHDOG_INTERVAL_MS = 400L
        private const val MIN_WATCHDOG_REFRESH_GAP_MS = 1_500L
        internal const val CHANNEL_OPEN_GRACE_PERIOD_MS = 5_000L
        private const val MAX_OPEN_BYTE_FLOW_WAIT_MS = 12_000L
        private const val DEAD_BUFFERING_STALL_MS = 2_000L
        private const val MAX_BUFFERING_STALL_MS = 3_500L
        private const val READY_FREEZE_STALL_MS = 2_000L

        private val CODEC_NAME_REGEX = Regex("""Decoder(?:\s+init)?\s+failed:\s*([^\s,]+)""", RegexOption.IGNORE_CASE)

        internal data class LiveBufferConfig(
            val minBufferMs: Int,
            val maxBufferMs: Int,
            val bufferForPlaybackMs: Int,
            val bufferForPlaybackAfterRebufferMs: Int,
            val targetBufferBytes: Int,
            val backBufferMs: Int
        )

        internal fun buildLiveBufferConfig(
            constrainedHeap: Boolean,
            isTvDevice: Boolean = false
        ): LiveBufferConfig {
            return when {
                isTvDevice && constrainedHeap -> LiveBufferConfig(
                    minBufferMs = 5_000,
                    maxBufferMs = 5_000,
                    bufferForPlaybackMs = 400,
                    bufferForPlaybackAfterRebufferMs = 800,
                    targetBufferBytes = 15 * 1024 * 1024,
                    backBufferMs = 0
                )
                isTvDevice -> LiveBufferConfig(
                    minBufferMs = 5_000,
                    maxBufferMs = 5_000,
                    bufferForPlaybackMs = 350,
                    bufferForPlaybackAfterRebufferMs = 700,
                    targetBufferBytes = 20 * 1024 * 1024,
                    backBufferMs = 0
                )
                constrainedHeap -> LiveBufferConfig(
                    minBufferMs = 8_000,
                    maxBufferMs = 8_000,
                    bufferForPlaybackMs = 350,
                    bufferForPlaybackAfterRebufferMs = 700,
                    targetBufferBytes = 25 * 1024 * 1024,
                    backBufferMs = 1_000
                )
                else -> LiveBufferConfig(
                    minBufferMs = 8_000,
                    maxBufferMs = 8_000,
                    bufferForPlaybackMs = 300,
                    bufferForPlaybackAfterRebufferMs = 600,
                    targetBufferBytes = 30 * 1024 * 1024,
                    backBufferMs = 2_000
                )
            }
        }

        private val liveSharedBaseClient: OkHttpClient
            get() = com.example.data.network.NetworkClients.liveBaseClient

        val sessionBlacklistedCodecs: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun clearBlacklistedCodecs() {
            sessionBlacklistedCodecs.clear()
        }

        fun isSoftwareCodecName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            return name.startsWith("OMX.google.", ignoreCase = true) ||
                name.startsWith("c2.android.", ignoreCase = true) ||
                name.startsWith("OMX.ffmpeg.", ignoreCase = true) ||
                name.contains("ffmpeg", ignoreCase = true) ||
                name.contains(".sw.", ignoreCase = true)
        }

        fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
            return info.softwareOnly || isSoftwareCodecName(info.name)
        }

        fun rankDecoderInfos(
            rawInfos: List<MediaCodecInfo>,
            mimeType: String,
            useSoftwareVideoFirst: Boolean,
            useSoftwareAudioFirst: Boolean,
            amlogicFix: Boolean,
            blacklistedCodecs: Set<String>
        ): List<MediaCodecInfo> {
            val isVideo = MimeTypes.isVideo(mimeType)
            val isAudio = MimeTypes.isAudio(mimeType)

            val eligible = rawInfos.filterNot { blacklistedCodecs.contains(it.name) }
                .ifEmpty { rawInfos }

            val swFirst = (isVideo && useSoftwareVideoFirst) || (isAudio && useSoftwareAudioFirst)
            return if (swFirst) {
                val sw = eligible.filter { isSoftwareCodec(it) }
                val hw = eligible.filterNot { isSoftwareCodec(it) }
                sw + hw
            } else if (amlogicFix && isVideo) {
                val amlogicHw = eligible.filter {
                    !it.tunneling && !isSoftwareCodec(it) && PlayerStreamHelpers.isPreferredAmlogicVideoCodec(it.name)
                }
                val otherNonTunneledHw = eligible.filter {
                    !it.tunneling && !isSoftwareCodec(it) && !PlayerStreamHelpers.isPreferredAmlogicVideoCodec(it.name)
                }
                val tunneledHw = eligible.filter { it.tunneling && !isSoftwareCodec(it) }
                val sw = eligible.filter { isSoftwareCodec(it) }
                (amlogicHw + otherNonTunneledHw + tunneledHw + sw).distinctBy { it.name }
            } else {
                val hw = eligible.filterNot { isSoftwareCodec(it) }
                val sw = eligible.filter { isSoftwareCodec(it) }
                hw + sw
            }
        }

        fun isCodecOrRenderFailure(error: PlaybackException): Boolean {
            if (error.errorCode in 4001..4006 ||
                error.errorCode in 5001..5004 ||
                error.errorCode in 7000..7002
            ) {
                return true
            }
            var cause: Throwable? = error.cause
            var depth = 0
            while (cause != null && depth < 6) {
                val cls = cause.javaClass.name
                val msg = cause.message.orEmpty()
                if (cause is MediaCodecRenderer.DecoderInitializationException ||
                    cause is MediaCodecUtil.DecoderQueryException ||
                    cls.contains("CodecException") ||
                    cls.contains("DecoderException") ||
                    msg.contains("Decoder init failed", ignoreCase = true) ||
                    msg.contains("Decoder failed", ignoreCase = true)
                ) {
                    return true
                }
                cause = cause.cause
                depth++
            }
            return false
        }

        fun extractFailedCodecName(
            error: PlaybackException,
            activeVideoCodec: String?,
            activeAudioCodec: String?
        ): String? {
            var cause: Throwable? = error.cause
            var depth = 0
            while (cause != null && depth < 6) {
                if (cause is MediaCodecRenderer.DecoderInitializationException && cause.codecInfo != null) {
                    return cause.codecInfo?.name
                }
                val msg = cause.message
                if (!msg.isNullOrBlank()) {
                    val m = CODEC_NAME_REGEX.find(msg)
                    if (m != null) return m.groupValues[1].trim()
                }
                cause = cause.cause
                depth++
            }
            val topMsg = error.message
            if (!topMsg.isNullOrBlank()) {
                val m = CODEC_NAME_REGEX.find(topMsg)
                if (m != null) return m.groupValues[1].trim()
            }
            return if (error.errorCode in 5000..5999) activeAudioCodec else activeVideoCodec
        }
    }
}
