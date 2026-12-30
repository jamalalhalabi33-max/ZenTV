package com.example.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import com.example.ai.LiveCueCaptureBuffer
import com.example.data.network.NetworkClients
import okhttp3.OkHttpClient
import java.util.Locale

data class VodStreamMetadata(
    val resolvedUrl: String,
    val contentLength: Long,
    val acceptsByteRanges: Boolean,
    val contentType: String
)

/**
 * Pure Media3 (ExoPlayer) backend for Movies & Shows matching Just Player Pro's defaults —
 * no libmpv, no loopback proxy server, no custom header spoofing, and no custom recovery loops.
 *
 * When a [tokenRefresher] is provided (for short-lived token streams like `/play/movie.php`),
 * wraps the HTTP DataSource directly with [TokenRefreshingHttpDataSource] so expired tokens
 * refresh silently in the background on Media3's loader thread with zero playback resets,
 * capped to a 15–20s pre-buffer ahead of playback.
 *
 * Live TV continues using ZeroStreamEngine untouched.
 */
@OptIn(UnstableApi::class)
class VodExoPlayerEngine(
    private val context: Context,
    extraHeaders: Map<String, String> = emptyMap(),
    val liveCueBuffer: LiveCueCaptureBuffer = LiveCueCaptureBuffer(),
    private val initialStreamUri: Uri? = null,
    private val tokenRefresher: ((failedUri: Uri, currentHeaders: Map<String, String>) -> Pair<Uri, Map<String, String>>?)? = null,
    private val smartTokenRefresher: ((failedUri: Uri, currentHeaders: Map<String, String>, forceSessionRefresh: Boolean) -> Pair<Uri, Map<String, String>>?)? = null,
    private val isTvDevice: Boolean = com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context),
    private val onRawPlayerError: ((PlaybackException) -> Unit)? = null,
    private val onPlaybackError: ((String) -> Unit)? = null
) {
    var player: ExoPlayer? = null
        private set

    val sanitizedHeaders: Map<String, String> = sanitizeHeaders(extraHeaders)

    var tokenState: TokenRefreshingHttpDataSource.TokenState? = null
        private set

    @Volatile
    var latestStreamMetadata: VodStreamMetadata? = null
        private set

    val subtitleHttpClient: OkHttpClient
        get() = NetworkClients.subtitleClient

    fun initPlayer(): ExoPlayer {
        val upstreamFactory: DataSource.Factory = if ((smartTokenRefresher != null || tokenRefresher != null) && initialStreamUri != null) {
            val state = if (smartTokenRefresher != null) {
                TokenRefreshingHttpDataSource.TokenState(
                    initialUri = initialStreamUri,
                    initialHeaders = sanitizedHeaders,
                    smartTokenRefresher = smartTokenRefresher
                )
            } else {
                TokenRefreshingHttpDataSource.TokenState(
                    initialUri = initialStreamUri,
                    initialHeaders = sanitizedHeaders,
                    tokenRefresher = tokenRefresher!!
                )
            }
            tokenState = state
            TokenRefreshingHttpDataSource.Factory(state = state)
        } else {
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .apply {
                    if (sanitizedHeaders.isNotEmpty()) {
                        setDefaultRequestProperties(sanitizedHeaders)
                        sanitizedHeaders.entries
                            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                            ?.value
                            ?.let { setUserAgent(it) }
                    }
                }
        }

        val dataSourceFactory = DefaultDataSource.Factory(context, upstreamFactory)
        val extractorsFactory = DefaultExtractorsFactory()
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = PlayerStreamHelpers.applyDefaultTrackPreferences(
                buildUponParameters()
            ).build()
        }
        val loadControl = buildCappedVodLoadControl(isTvDevice = isTvDevice)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()
        exo.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val rawHandler = onRawPlayerError
                if (rawHandler != null) {
                    rawHandler.invoke(error)
                } else {
                    onPlaybackError?.invoke(buildFriendlyErrorMessage(error))
                }
            }
        })

        player = exo
        return exo
    }

    fun buildMediaItem(
        uri: Uri,
        externalSubtitleUrl: String? = null,
        mimeTypeHint: String? = null
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(uri)
        val uriStr = uri.toString().lowercase(Locale.US)
        when {
            !mimeTypeHint.isNullOrBlank() -> builder.setMimeType(mimeTypeHint)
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
            uriStr.startsWith("rtsp://") || uriStr.startsWith("rtsps://") -> builder.setMimeType(MimeTypes.APPLICATION_RTSP)
        }

        if (!externalSubtitleUrl.isNullOrBlank()) {
            val subUri = Uri.parse(externalSubtitleUrl.trim())
            val subMime = guessSubtitleMimeType(externalSubtitleUrl)
            val subConfig = MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(subMime)
                .build()
            builder.setSubtitleConfigurations(listOf(subConfig))
        }

        return builder.build()
    }

    fun playStream(mediaItem: MediaItem, startPositionMs: Long = 0L) {
        val exo = player ?: return
        if (startPositionMs > 0L) {
            exo.setMediaItem(mediaItem, startPositionMs)
        } else {
            exo.setMediaItem(mediaItem)
        }
        exo.prepare()
        exo.playWhenReady = true
    }

    /**
     * Seamlessly resumes playback at [resumePositionMs] with a refreshed token URI/headers
     * without releasing the player or interrupting UI state.
     */
    fun resumeWithFreshToken(
        freshUri: Uri,
        freshHeaders: Map<String, String>,
        resumePositionMs: Long,
        playWhenReady: Boolean,
        externalSubtitleUrl: String? = null,
        mimeTypeHint: String? = null
    ) {
        val exo = player ?: return
        tokenState?.updateFromExternalRefresh(freshUri, sanitizeHeaders(freshHeaders))
        val item = buildMediaItem(freshUri, externalSubtitleUrl, mimeTypeHint)
        exo.setMediaItem(item, resumePositionMs.coerceAtLeast(0L))
        exo.prepare()
        exo.playWhenReady = playWhenReady
    }

    fun onSeekInitiated() {
        // Silently pre-revive stale play_tokens in parallel with Media3's seek flush so unbuffered seeks don't wait 2-3s.
        tokenState?.preReviveIfStaleAsync(maxAgeMs = 8_000L)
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
                    val subtitle = listOf(
                        formatCodecShortName(fmt.sampleMimeType, fmt.codecs),
                        formatChannels(fmt.channelCount),
                        if (fmt.bitrate > 0) "${fmt.bitrate / 1000} kbps" else ""
                    ).filter { it.isNotBlank() }.joinToString(" • ")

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
            exo.trackSelectionParameters = exo.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .addOverride(TrackSelectionOverride(track.group.mediaTrackGroup, track.trackIndex))
                .build()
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

    /**
     * Stops playback and detaches the video surface BEFORE releasing MediaCodec so Android
     * never logs `cancelBuffer: BufferQueue has no connected producer`.
     */
    fun release() {
        val exo = player
        player = null
        if (exo != null) {
            runCatching { exo.playWhenReady = false }
            runCatching { exo.stop() }
            runCatching { exo.clearVideoSurface() }
            runCatching { exo.release() }
        }
    }

    companion object {
        const val SEEK_INCREMENT_MS = 10_000L

        // TV keeps the capped 15–20s window; Mobile pre-buffers a full 30 seconds ahead.
        const val VOD_MIN_BUFFER_MS = 15_000
        const val VOD_MAX_BUFFER_MS = 20_000
        const val VOD_MOBILE_MIN_BUFFER_MS = 30_000
        const val VOD_MOBILE_MAX_BUFFER_MS = 30_000
        const val VOD_PLAYBACK_START_BUFFER_MS = 2_000
        const val VOD_PLAYBACK_REBUFFER_MS = 3_000

        internal fun resolveVodBufferDurationsMs(isTvDevice: Boolean): Pair<Int, Int> =
            if (isTvDevice) VOD_MIN_BUFFER_MS to VOD_MAX_BUFFER_MS
            else VOD_MOBILE_MIN_BUFFER_MS to VOD_MOBILE_MAX_BUFFER_MS

        internal fun buildCappedVodLoadControl(isTvDevice: Boolean = true): DefaultLoadControl {
            val (minBufferMs, maxBufferMs) = resolveVodBufferDurationsMs(isTvDevice)
            return DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    minBufferMs,
                    maxBufferMs,
                    VOD_PLAYBACK_START_BUFFER_MS,
                    VOD_PLAYBACK_REBUFFER_MS
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(0, false)
                .build()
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

        private fun guessSubtitleMimeType(url: String): String {
            val lower = url.lowercase(Locale.US).substringBefore('?')
            return when {
                lower.endsWith(".vtt") -> MimeTypes.TEXT_VTT
                lower.endsWith(".ass") || lower.endsWith(".ssa") -> MimeTypes.TEXT_SSA
                lower.endsWith(".ttml") || lower.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
        }

        private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
            if (headers.isEmpty()) return emptyMap()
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
