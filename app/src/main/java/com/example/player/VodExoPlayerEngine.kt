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
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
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
import java.io.IOException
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
    val nextTier: Int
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
    val liveCueBuffer: LiveCueCaptureBuffer = LiveCueCaptureBuffer(),
    private val onCodecRecoveryNeeded: ((VodRecoveryRequest) -> Unit)? = null,
    private val onPlaybackError: ((String) -> Unit)? = null
) {
    private val tag = "VodExoPlayerEngine"
    private val handler = Handler(Looper.getMainLooper())

    var player: ExoPlayer? = null
        private set

    val sanitizedHeaders: Map<String, String> = sanitizeHeaders(extraHeaders)

    @Volatile
    var latestStreamMetadata: VodStreamMetadata? = null
        private set

    @Volatile
    private var pinnedResolvedUri: Uri? = null

    private var currentMediaItem: MediaItem? = null
    private var currentStreamUri: Uri? = null
    private var activeVideoDecoderName: String? = null
    private var activeAudioDecoderName: String? = null
    private var lastValidPosMs: Long = 0L
    private var recoveryTriggered = false
    private var ioRetryCount = 0
    private val silentAudioProcessor = SilentAudioDetectorProcessor()
    private var silentAudioWatchdog: SilentAudioWatchdog? = null

    val subtitleHttpClient: OkHttpClient by lazy {
        sharedSubtitleOkHttpClient
    }

    fun initPlayer(): ExoPlayer {
        val cleanHeaders = sanitizedHeaders
        val userAgent = cleanHeaders["User-Agent"]
            ?: cleanHeaders["user-agent"]
            ?: DEFAULT_BROWSER_USER_AGENT

        val effectiveHeaders = LinkedHashMap<String, String>(cleanHeaders.size + 3).apply {
            putAll(cleanHeaders)
            if (keys.none { it.equals("Accept", ignoreCase = true) }) {
                put("Accept", "*/*")
            }
            if (keys.none { it.equals("Connection", ignoreCase = true) }) {
                put("Connection", "keep-alive")
            }
        }

        val constrained = isConstrainedMemoryDevice()
        val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(INITIAL_BITRATE_ESTIMATE_BPS)
            .build()

        val vodOkHttp = sharedVodOkHttpClient.newBuilder()
            .addNetworkInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                captureStreamMetadataFromResponse(resp)
                resp
            }
            .build()

        val httpDataSourceFactory = OkHttpDataSource.Factory(vodOkHttp)
            .setUserAgent(userAgent)
            .setTransferListener(bandwidthMeter)
            .setDefaultRequestProperties(effectiveHeaders)

        val readAheadBytes = if (constrained) LOW_RAM_READ_AHEAD_BYTES else VOD_READ_AHEAD_BYTES
        val resilientHttpFactory = VodResilientDataSource.Factory(
            upstreamFactory = httpDataSourceFactory,
            bufferSizeBytes = readAheadBytes,
            originalUriProvider = { currentStreamUri },
            pinnedUriProvider = { pinnedResolvedUri },
            onInvalidatePinnedUri = { pinnedResolvedUri = null },
            metadataProvider = { latestStreamMetadata }
        )
        val dataSourceFactory = DefaultDataSource.Factory(context, resilientHttpFactory)

        val extractorsFactory = DefaultExtractorsFactory()
            .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setConstantBitrateSeekingEnabled(true)

        val capturingSubFactory = SafeCapturingSubtitleParserFactory(
            delegate = DefaultSubtitleParserFactory(),
            buffer = liveCueBuffer
        )

        val vodLoadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(MAX_VOD_LOAD_RETRIES) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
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
        val renderersFactory = VodRenderersFactory(
            context = context,
            downmixStereo = downmixStereo,
            preferUniversal8Bit = forceSoftwareVideo || recoveryTier >= 1,
            silentAudioProcessor = silentAudioProcessor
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
            if (!forceSoftwareVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
                Log.w(tag, "VOD AudioSink error observed: ${audioSinkError.message}", audioSinkError)
                silentAudioWatchdog?.onAudioSinkError()
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                Log.w(tag, "VOD AudioCodec error observed: ${audioCodecError.message}", audioCodecError)
                silentAudioWatchdog?.onAudioSinkError()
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
                    val pos = runCatching { exo.currentPosition }.getOrDefault(0L)
                    if (pos > 0L) lastValidPosMs = pos
                } else if (playbackState == Player.STATE_BUFFERING) {
                    val pos = runCatching { exo.currentPosition }.getOrDefault(0L)
                    if (pos > 0L) lastValidPosMs = pos
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handleVodError(exo, error)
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
                triggerAudioSoftwareFallback(exo, reason)
            }
        ).also { it.start() }

        player = exo
        return exo
    }

    private fun triggerAudioSoftwareFallback(exo: ExoPlayer, reason: String) {
        if (recoveryTriggered || forceSoftwareAudio || recoveryTier >= MAX_RECOVERY_TIERS) return
        val callback = onCodecRecoveryNeeded ?: return
        recoveryTriggered = true
        activeAudioDecoderName?.takeIf { it.isNotBlank() }?.let {
            sessionBlacklistedCodecs.add(it)
            Log.w(tag, "Blacklisted silent/failing VOD audio codec: $it")
        }
        val resumePos = runCatching {
            exo.currentPosition.takeIf { it > 0L } ?: lastValidPosMs
        }.getOrDefault(lastValidPosMs).coerceAtLeast(0L)
        lastValidPosMs = resumePos
        Log.w(tag, "Triggering VOD software audio fallback ($reason)")
        callback.invoke(
            VodRecoveryRequest(
                resumePosMs = resumePos,
                forceSoftwareVideo = forceSoftwareVideo,
                forceSoftwareAudio = true,
                forceStereoPcm = true,
                useTextureView = false,
                nextTier = recoveryTier + 1
            )
        )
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
            val origStr = currentStreamUri?.toString()
            if (!origStr.isNullOrBlank() && finalUrl != origStr && finalUrl.startsWith("http", ignoreCase = true)) {
                pinnedResolvedUri = Uri.parse(finalUrl)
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
        val useCompact = constrained || isTv
        return DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, if (useCompact) 48 * 1024 else 64 * 1024))
            .setBufferDurationsMs(
                if (useCompact) LOW_RAM_MIN_BUFFER_MS else VOD_MIN_BUFFER_MS,
                if (useCompact) LOW_RAM_MAX_BUFFER_MS else VOD_MAX_BUFFER_MS,
                VOD_PLAYBACK_START_BUFFER_MS,
                VOD_PLAYBACK_REBUFFER_MS
            )
            .setTargetBufferBytes(
                if (useCompact) LOW_RAM_TARGET_BUFFER_BYTES else VOD_TARGET_BUFFER_BYTES
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(
                if (useCompact) LOW_RAM_BACK_BUFFER_MS else VOD_BACK_BUFFER_MS,
                true
            )
            .build()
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
        Log.w(tag, "VOD PlaybackException (${error.errorCodeName}): ${error.message}", error)

        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) {
            FastDns.invalidate(currentStreamUri?.host)
            FastDns.invalidate(pinnedResolvedUri?.host)
        }

        val resumePos = runCatching {
            exo.currentPosition.takeIf { it > 0L } ?: lastValidPosMs
        }.getOrDefault(lastValidPosMs).coerceAtLeast(0L)
        lastValidPosMs = resumePos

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
            val isAudioFailure = error.errorCode in 5000..5999 ||
                (error.cause?.message?.contains("audio", ignoreCase = true) == true)
            val nextReq = VodRecoveryRequest(
                resumePosMs = resumePos,
                forceSoftwareVideo = forceSoftwareVideo || !isAudioFailure || recoveryTier >= 1,
                forceSoftwareAudio = forceSoftwareAudio || isAudioFailure || recoveryTier >= 1,
                forceStereoPcm = forceStereoPcm || isAudioFailure || recoveryTier >= 1,
                useTextureView = recoveryTier >= 1,
                nextTier = recoveryTier + 1
            )
            handler.post {
                onCodecRecoveryNeeded.invoke(nextReq)
            }
            return
        }

        val isTransientIo = error.errorCode in 2000..2999 || error.errorCode in 3001..3004
        val item = currentMediaItem
        if (isTransientIo && item != null && ioRetryCount < MAX_TRANSIENT_IO_RETRIES) {
            ioRetryCount++
            if (ioRetryCount >= 2) {
                // Re-resolve from original URL if CDN token rotated after long pause/playback
                pinnedResolvedUri = null
            }
            Log.i(tag, "Retrying VOD stream after transient error (#$ioRetryCount) at ${resumePos}ms")
            handler.postDelayed({
                if (player == exo) {
                    runCatching {
                        if (resumePos > 0L) {
                            exo.setMediaItem(item, resumePos)
                        } else {
                            exo.setMediaItem(item)
                        }
                        exo.prepare()
                        exo.playWhenReady = true
                    }.onFailure { t ->
                        onPlaybackError?.invoke(t.localizedMessage ?: buildFriendlyErrorMessage(error))
                    }
                }
            }, 350L)
            return
        }

        val friendly = buildFriendlyErrorMessage(error)
        handler.post {
            onPlaybackError?.invoke(friendly)
        }
    }

    fun buildMediaItem(uri: Uri): MediaItem {
        currentStreamUri = uri
        pinnedResolvedUri = null
        latestStreamMetadata = null
        uri.host?.let { FastDns.prewarm(it) }
        val uriStr = uri.toString().lowercase(Locale.US)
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

    fun canSafelySeek(): Boolean {
        val exo = player ?: return false
        return runCatching {
            exo.isCurrentMediaItemSeekable && !exo.isCurrentMediaItemLive
        }.getOrDefault(false)
    }

    fun seekSafely(deltaMs: Long) {
        val exo = player ?: return
        runCatching {
            if (!exo.isCurrentMediaItemSeekable || exo.isCurrentMediaItemLive) return
            val duration = exo.duration
            val current = exo.currentPosition.coerceAtLeast(0L)
            val maxTarget = if (duration > 1000L) duration - 1000L else duration.coerceAtLeast(0L)
            val target = (current + deltaMs).coerceIn(0L, maxTarget)
            exo.seekTo(target)
        }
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
        silentAudioWatchdog?.stop()
        silentAudioWatchdog = null
        handler.removeCallbacksAndMessages(null)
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
        private val silentAudioProcessor: SilentAudioDetectorProcessor
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val downmixProcessor = StereoDownmixAudioProcessor(enabled = downmixStereo)
            val normalizerProcessor = BroadcastVolumeNormalizerAudioProcessor()
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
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

    /**
     * Resilient read-ahead VOD HTTP DataSource:
     * 1) Pins post-redirect CDN URLs (e.g. `movie.php?play_token=...` -> CDN `/live/play/...`) so
     *    MKV Cues probes, +1h seeks, and reconnects hit the CDN directly without burning single-use tokens.
     * 2) Coalesces small extractor reads into 128KB-256KB socket bursts.
     * 3) Transparently resumes via HTTP `Range` if the CDN drops an idle/paused socket prematurely
     *    (premature `RESULT_END_OF_INPUT` or transient `IOException` before `totalContentLength`).
     */
    private class VodResilientDataSource(
        private val upstream: DataSource,
        bufferSizeBytes: Int,
        private val originalUriProvider: () -> Uri?,
        private val pinnedUriProvider: () -> Uri?,
        private val onInvalidatePinnedUri: () -> Unit,
        private val metadataProvider: () -> VodStreamMetadata?
    ) : DataSource {
        private val readAheadBuffer = ByteArray(bufferSizeBytes)
        private var bufPos = 0
        private var bufLimit = 0
        private var remainingExpected = C.LENGTH_UNSET.toLong()
        private var currentDataSpec: DataSpec? = null
        private var currentStreamPos: Long = 0L
        private var knownTotalEndPos: Long = C.LENGTH_UNSET.toLong()
        private var bytesReadThisOpen: Long = 0L
        private var activeReopenAttempts: Int = 0

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        private fun resolveSpecUri(spec: DataSpec): DataSpec {
            val orig = originalUriProvider()
            val pinned = pinnedUriProvider()
            return if (pinned != null && orig != null && spec.uri == orig) {
                spec.withUri(pinned)
            } else {
                spec
            }
        }

        override fun open(dataSpec: DataSpec): Long {
            bufPos = 0
            bufLimit = 0
            bytesReadThisOpen = 0L
            activeReopenAttempts = 0
            currentDataSpec = dataSpec
            currentStreamPos = dataSpec.position.coerceAtLeast(0L)
            remainingExpected = dataSpec.length

            val targetSpec = resolveSpecUri(dataSpec)
            val openedLen = try {
                upstream.open(targetSpec)
            } catch (err: HttpDataSource.InvalidResponseCodeException) {
                if (targetSpec.uri != dataSpec.uri &&
                    (err.responseCode == 401 || err.responseCode == 403 || err.responseCode == 404 || err.responseCode == 410)
                ) {
                    onInvalidatePinnedUri()
                    runCatching { upstream.close() }
                    upstream.open(dataSpec)
                } else {
                    throw err
                }
            }
            updateExpectedBounds(dataSpec, openedLen)
            return openedLen
        }

        private fun updateExpectedBounds(spec: DataSpec, openedLen: Long) {
            if (remainingExpected == C.LENGTH_UNSET.toLong() && openedLen != C.LENGTH_UNSET.toLong()) {
                remainingExpected = openedLen
            }
            knownTotalEndPos = when {
                spec.length != C.LENGTH_UNSET.toLong() -> spec.position + spec.length
                openedLen != C.LENGTH_UNSET.toLong() -> spec.position + openedLen
                else -> metadataProvider()?.contentLength?.takeIf { it > 0L } ?: C.LENGTH_UNSET.toLong()
            }
        }

        private fun canAttemptRangeReconnect(): Boolean {
            if (activeReopenAttempts >= MAX_PREMATURE_EOF_RECONNECTS) return false
            val meta = metadataProvider()
            val supportsRanges = meta?.acceptsByteRanges == true || currentStreamPos > 0L
            if (!supportsRanges) return false
            if (knownTotalEndPos != C.LENGTH_UNSET.toLong() && currentStreamPos < knownTotalEndPos) {
                return true
            }
            return meta != null && meta.contentLength > 0L && currentStreamPos < meta.contentLength
        }

        private fun tryReopenAtCurrentPosition(): Boolean {
            val baseSpec = currentDataSpec ?: return false
            if (!canAttemptRangeReconnect()) return false
            activeReopenAttempts++
            bufPos = 0
            bufLimit = 0
            val nextRemaining = if (knownTotalEndPos != C.LENGTH_UNSET.toLong()) {
                (knownTotalEndPos - currentStreamPos).coerceAtLeast(1L)
            } else {
                C.LENGTH_UNSET.toLong()
            }
            val reopenSpec = resolveSpecUri(
                baseSpec.buildUpon()
                    .setPosition(currentStreamPos)
                    .setLength(if (baseSpec.length != C.LENGTH_UNSET.toLong()) nextRemaining else C.LENGTH_UNSET.toLong())
                    .build()
            )
            runCatching { upstream.close() }
            if (activeReopenAttempts > 1) {
                runCatching { Thread.sleep(150L) }
            }
            return try {
                val openedLen = upstream.open(reopenSpec)
                remainingExpected = if (reopenSpec.length != C.LENGTH_UNSET.toLong()) reopenSpec.length else openedLen
                bytesReadThisOpen = 0L
                true
            } catch (_: Throwable) {
                if (reopenSpec.uri != baseSpec.uri) {
                    onInvalidatePinnedUri()
                    val fallbackSpec = reopenSpec.withUri(baseSpec.uri)
                    runCatching { upstream.close() }
                    try {
                        val openedLen = upstream.open(fallbackSpec)
                        remainingExpected = if (fallbackSpec.length != C.LENGTH_UNSET.toLong()) fallbackSpec.length else openedLen
                        bytesReadThisOpen = 0L
                        true
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    false
                }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (bufPos < bufLimit) {
                val avail = bufLimit - bufPos
                val toCopy = minOf(length, avail)
                System.arraycopy(readAheadBuffer, bufPos, buffer, offset, toCopy)
                bufPos += toCopy
                currentStreamPos += toCopy
                activeReopenAttempts = 0
                return toCopy
            }

            if (length >= readAheadBuffer.size) {
                while (true) {
                    val directRead = try {
                        upstream.read(buffer, offset, length)
                    } catch (e: IOException) {
                        if (tryReopenAtCurrentPosition()) continue else throw e
                    }
                    if (directRead == C.RESULT_END_OF_INPUT) {
                        if (tryReopenAtCurrentPosition()) continue
                        return C.RESULT_END_OF_INPUT
                    }
                    if (directRead > 0) {
                        bytesReadThisOpen += directRead
                        currentStreamPos += directRead
                        activeReopenAttempts = 0
                        if (remainingExpected != C.LENGTH_UNSET.toLong()) {
                            remainingExpected = (remainingExpected - directRead).coerceAtLeast(0L)
                        }
                    }
                    return directRead
                }
            }

            while (true) {
                val maxChunk = if (remainingExpected != C.LENGTH_UNSET.toLong()) {
                    minOf(readAheadBuffer.size.toLong(), remainingExpected).toInt()
                } else {
                    readAheadBuffer.size
                }
                if (maxChunk <= 0) {
                    if (tryReopenAtCurrentPosition()) continue
                    return C.RESULT_END_OF_INPUT
                }

                val filled = try {
                    upstream.read(readAheadBuffer, 0, maxChunk)
                } catch (e: IOException) {
                    if (tryReopenAtCurrentPosition()) continue else throw e
                }
                if (filled == C.RESULT_END_OF_INPUT) {
                    if (tryReopenAtCurrentPosition()) continue
                    return C.RESULT_END_OF_INPUT
                }
                if (filled > 0) {
                    bytesReadThisOpen += filled
                    activeReopenAttempts = 0
                    if (remainingExpected != C.LENGTH_UNSET.toLong()) {
                        remainingExpected = (remainingExpected - filled).coerceAtLeast(0L)
                    }
                }
                bufPos = 0
                bufLimit = filled
                val toCopy = minOf(length, filled)
                System.arraycopy(readAheadBuffer, 0, buffer, offset, toCopy)
                bufPos = toCopy
                currentStreamPos += toCopy
                return toCopy
            }
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): MutableMap<String, MutableList<String>> = upstream.responseHeaders

        override fun close() {
            bufPos = 0
            bufLimit = 0
            remainingExpected = C.LENGTH_UNSET.toLong()
            currentDataSpec = null
            bytesReadThisOpen = 0L
            activeReopenAttempts = 0
            upstream.close()
        }

        class Factory(
            private val upstreamFactory: DataSource.Factory,
            private val bufferSizeBytes: Int,
            private val originalUriProvider: () -> Uri?,
            private val pinnedUriProvider: () -> Uri?,
            private val onInvalidatePinnedUri: () -> Unit,
            private val metadataProvider: () -> VodStreamMetadata?
        ) : DataSource.Factory {
            override fun createDataSource(): DataSource = VodResilientDataSource(
                upstream = upstreamFactory.createDataSource(),
                bufferSizeBytes = bufferSizeBytes,
                originalUriProvider = originalUriProvider,
                pinnedUriProvider = pinnedUriProvider,
                onInvalidatePinnedUri = onInvalidatePinnedUri,
                metadataProvider = metadataProvider
            )
        }
    }

    companion object {
        const val VOD_MIN_BUFFER_MS = 25_000
        const val VOD_MAX_BUFFER_MS = 60_000
        const val VOD_PLAYBACK_START_BUFFER_MS = 350
        const val VOD_PLAYBACK_REBUFFER_MS = 400
        const val VOD_TARGET_BUFFER_BYTES = 32 * 1024 * 1024
        const val VOD_BACK_BUFFER_MS = 15_000

        const val LOW_RAM_MIN_BUFFER_MS = 20_000
        const val LOW_RAM_MAX_BUFFER_MS = 50_000
        const val LOW_RAM_TARGET_BUFFER_BYTES = 20 * 1024 * 1024
        const val LOW_RAM_BACK_BUFFER_MS = 12_000

        private const val VOD_READ_AHEAD_BYTES = 256 * 1024
        private const val LOW_RAM_READ_AHEAD_BYTES = 128 * 1024

        const val INITIAL_BITRATE_ESTIMATE_BPS = 35_000_000L
        private const val MAX_RECOVERY_TIERS = 2
        private const val MAX_TRANSIENT_IO_RETRIES = 6
        private const val MAX_VOD_LOAD_RETRIES = 6
        private const val MAX_PREMATURE_EOF_RECONNECTS = 5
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
