package com.example.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import java.io.FileNotFoundException
import kotlin.math.abs
import kotlin.math.min

/**
 * Live error handling policy:
 * - Default mode (`hlsLiveResilient = false`): Immediate 0ms retry on first transient IO/socket error,
 *   80ms on second, then fail fast so callers can switch CDN mirrors or refresh token immediately.
 * - Live HLS resilient mode (`hlsLiveResilient = true`): Keeps fast retries (50ms -> 150ms -> 350ms -> 700ms)
 *   for transient HTTP 404/408/429/5xx segment propagation blips and socket hiccups so HlsMediaSource
 *   recovers seamlessly inline without forcing a full media-source reset, while still failing fast on
 *   401/403/410/451 auth errors and malformed containers.
 */
@OptIn(UnstableApi::class)
internal class LiveLoadErrorHandlingPolicy(
    private val maxRetries: Int = 2,
    private val hlsLiveResilient: Boolean = false
) : DefaultLoadErrorHandlingPolicy(maxRetries) {

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = maxRetries

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = loadErrorInfo.exception
        if (ex is ParserException ||
            ex is FileNotFoundException ||
            ex is HttpDataSource.CleartextNotPermittedException ||
            ex is Loader.UnexpectedLoaderException
        ) {
            return C.TIME_UNSET
        }
        if (ex is HttpDataSource.InvalidResponseCodeException) {
            val nonRetryable = if (hlsLiveResilient) {
                HLS_NON_RETRYABLE_HTTP_CODES
            } else {
                NON_RETRYABLE_HTTP_CODES
            }
            if (nonRetryable.contains(ex.responseCode)) {
                return C.TIME_UNSET
            }
        }
        return if (hlsLiveResilient) {
            when (loadErrorInfo.errorCount) {
                1 -> 50L
                2 -> 150L
                3 -> 350L
                4 -> 700L
                5 -> 1200L
                else -> C.TIME_UNSET
            }
        } else {
            when (loadErrorInfo.errorCount) {
                1 -> 0L
                2 -> 80L
                else -> C.TIME_UNSET
            }
        }
    }

    companion object {
        private val NON_RETRYABLE_HTTP_CODES = setOf(400, 401, 403, 404, 410, 451)
        private val HLS_NON_RETRYABLE_HTTP_CODES = setOf(400, 401, 403, 410, 451)
    }
}

/**
 * 64 KB non-blocking read-ahead DataSource wrapper for live streams.
 * Coalesces tiny TS/demuxer reads (e.g. 188B packets) from a reusable buffer without waiting
 * to fill the whole 64 KB buffer on startup, eliminating excess socket syscalls and GC churn
 * on low-end ARMv7a TVs and phones.
 */
@OptIn(UnstableApi::class)
internal class LiveBufferedDataSource(
    private val upstream: DataSource,
    bufferSizeBytes: Int = DEFAULT_BUFFER_SIZE_BYTES
) : DataSource {

    private val readAheadBuf = ByteArray(bufferSizeBytes)
    private var bufPos = 0
    private var bufLen = 0
    private var hitEof = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        bufPos = 0
        bufLen = 0
        hitEof = false
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        val buffered = bufLen - bufPos
        if (buffered > 0) {
            val toCopy = min(length, buffered)
            System.arraycopy(readAheadBuf, bufPos, buffer, offset, toCopy)
            bufPos += toCopy
            return toCopy
        }

        if (hitEof) return C.RESULT_END_OF_INPUT

        // Skip intermediate copy for large consumer buffers
        if (length >= readAheadBuf.size) {
            val directRead = upstream.read(buffer, offset, length)
            if (directRead == C.RESULT_END_OF_INPUT) {
                hitEof = true
            }
            return directRead
        }

        val filled = upstream.read(readAheadBuf, 0, readAheadBuf.size)
        if (filled == C.RESULT_END_OF_INPUT) {
            hitEof = true
            return C.RESULT_END_OF_INPUT
        }
        if (filled <= 0) return filled

        bufLen = filled
        val toCopy = min(length, filled)
        System.arraycopy(readAheadBuf, 0, buffer, offset, toCopy)
        bufPos = toCopy
        return toCopy
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        bufPos = 0
        bufLen = 0
        hitEof = false
        upstream.close()
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val bufferSizeBytes: Int = DEFAULT_BUFFER_SIZE_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return LiveBufferedDataSource(upstreamFactory.createDataSource(), bufferSizeBytes)
        }
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE_BYTES = 64 * 1024
    }
}

/**
 * Thread-safe shared HLS target state allowing [SmartLiveHlsDataSource] instances across playlists
 * and segments to transparently follow refreshed Stalker `create_link` manifest URLs & headers.
 */
@OptIn(UnstableApi::class)
internal class SharedHlsLiveTargetState {
    private val lock = Any()
    @Volatile var initialRootUriStr: String? = null
    @Volatile var activeRootUri: Uri? = null
    @Volatile var activeHeaders: Map<String, String> = emptyMap()
    @Volatile private var lastRefreshElapsedMs: Long = 0L

    fun reset(rootUri: Uri, headers: Map<String, String>) {
        synchronized(lock) {
            initialRootUriStr = rootUri.toString()
            activeRootUri = rootUri
            activeHeaders = headers
            lastRefreshElapsedMs = 0L
        }
    }

    fun updateTarget(uri: Uri, headers: Map<String, String>) {
        synchronized(lock) {
            if (initialRootUriStr == null) {
                initialRootUriStr = uri.toString()
            }
            activeRootUri = uri
            if (headers.isNotEmpty()) {
                activeHeaders = headers
            }
            lastRefreshElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    fun resolveIfRootStale(spec: DataSpec): DataSpec {
        val initStr = initialRootUriStr ?: return spec
        val activeUri = activeRootUri ?: return spec
        val specStr = spec.uri.toString()
        if (specStr == initStr && activeUri.toString() != specStr) {
            val mergedHeaders = if (activeHeaders.isNotEmpty()) {
                LinkedHashMap<String, String>(spec.httpRequestHeaders.size + activeHeaders.size).apply {
                    putAll(spec.httpRequestHeaders)
                    putAll(activeHeaders)
                }
            } else {
                spec.httpRequestHeaders
            }
            return spec.buildUpon()
                .setUri(activeUri)
                .setHttpRequestHeaders(mergedHeaders)
                .build()
        }
        return spec
    }

    fun refreshWithCooldown(
        failedUri: Uri,
        resolver: () -> Pair<Uri, Map<String, String>>?
    ): Pair<Uri, Map<String, String>>? {
        synchronized(lock) {
            val now = android.os.SystemClock.elapsedRealtime()
            val curActive = activeRootUri
            if (curActive != null &&
                curActive.toString() != failedUri.toString() &&
                now - lastRefreshElapsedMs in 0L..REFRESH_COOLDOWN_MS
            ) {
                return curActive to activeHeaders
            }
            val fresh = resolver.invoke() ?: return null
            if (initialRootUriStr == null) {
                initialRootUriStr = failedUri.toString()
            }
            activeRootUri = fresh.first
            if (fresh.second.isNotEmpty()) {
                activeHeaders = fresh.second
            }
            lastRefreshElapsedMs = android.os.SystemClock.elapsedRealtime()
            return fresh
        }
    }

    companion object {
        private const val REFRESH_COOLDOWN_MS = 2_500L
    }
}

/**
 * Smart HLS DataSource that bypasses read-ahead buffer allocations for small text playlists
 * (`.m3u8`, `.mpd`, `.key`, `.vtt`) polled every 1–4 seconds while still coalescing reads with a
 * 64 KB reusable buffer for `.ts` / `.aac` / `.m4s` media segments, AND transparently renews
 * expired Stalker Live TV manifest tokens inline on auth/EOF errors.
 */
@OptIn(UnstableApi::class)
internal class SmartLiveHlsDataSource(
    private val upstream: DataSource,
    private val bufferSizeBytes: Int = LiveBufferedDataSource.DEFAULT_BUFFER_SIZE_BYTES,
    private val liveSourceResolver: (() -> Pair<Uri, Map<String, String>>?)? = null,
    private val sharedTargetState: SharedHlsLiveTargetState? = null
) : DataSource {

    private var readAheadBuf: ByteArray? = null
    private var bufPos = 0
    private var bufLen = 0
    private var hitEof = false
    private var bypassBuffering = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        bufPos = 0
        bufLen = 0
        hitEof = false
        val effectiveSpec = sharedTargetState?.resolveIfRootStale(dataSpec) ?: dataSpec
        val uriLower = effectiveSpec.uri.toString().lowercase()
        val isManifest = isManifestOrSmallMetadataUri(uriLower)
        bypassBuffering = isManifest

        val length = try {
            upstream.open(effectiveSpec)
        } catch (ioe: java.io.IOException) {
            val resolver = liveSourceResolver
            if (isManifest &&
                resolver != null &&
                ioe !is HttpDataSource.CleartextNotPermittedException &&
                isRootManifestRequest(effectiveSpec.uri)
            ) {
                val refreshed = sharedTargetState?.refreshWithCooldown(effectiveSpec.uri, resolver)
                    ?: runCatching { resolver.invoke() }.getOrNull()
                if (refreshed != null) {
                    runCatching { upstream.close() }
                    val mergedHeaders = if (refreshed.second.isNotEmpty()) {
                        LinkedHashMap<String, String>(effectiveSpec.httpRequestHeaders.size + refreshed.second.size).apply {
                            putAll(effectiveSpec.httpRequestHeaders)
                            putAll(refreshed.second)
                        }
                    } else {
                        effectiveSpec.httpRequestHeaders
                    }
                    val freshSpec = effectiveSpec.buildUpon()
                        .setUri(refreshed.first)
                        .setHttpRequestHeaders(mergedHeaders)
                        .build()
                    val freshLen = upstream.open(freshSpec)
                    checkContentTypeBypass()
                    return freshLen
                }
            }
            throw ioe
        }
        checkContentTypeBypass()
        return length
    }

    private fun checkContentTypeBypass() {
        if (!bypassBuffering) {
            val ct = upstream.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.firstOrNull()?.lowercase().orEmpty()
            if (ct.contains("mpegurl") || ct.contains("dash+xml") || ct.startsWith("text/")) {
                bypassBuffering = true
            }
        }
    }

    private fun isRootManifestRequest(uri: Uri): Boolean {
        val state = sharedTargetState ?: return true
        val uriStr = uri.toString()
        val initStr = state.initialRootUriStr
        val activeStr = state.activeRootUri?.toString()
        if (initStr == null || uriStr == initStr || uriStr == activeStr) return true
        val lower = uriStr.lowercase()
        return lower.contains("/play/")
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bypassBuffering) {
            return upstream.read(buffer, offset, length)
        }
        val localBuf = readAheadBuf ?: ByteArray(bufferSizeBytes).also { readAheadBuf = it }
        val buffered = bufLen - bufPos
        if (buffered > 0) {
            val toCopy = min(length, buffered)
            System.arraycopy(localBuf, bufPos, buffer, offset, toCopy)
            bufPos += toCopy
            return toCopy
        }
        if (hitEof) return C.RESULT_END_OF_INPUT
        if (length >= localBuf.size) {
            val directRead = upstream.read(buffer, offset, length)
            if (directRead == C.RESULT_END_OF_INPUT) hitEof = true
            return directRead
        }
        val filled = upstream.read(localBuf, 0, localBuf.size)
        if (filled == C.RESULT_END_OF_INPUT) {
            hitEof = true
            return C.RESULT_END_OF_INPUT
        }
        if (filled <= 0) return filled
        bufLen = filled
        val toCopy = min(length, filled)
        System.arraycopy(localBuf, 0, buffer, offset, toCopy)
        bufPos = toCopy
        return toCopy
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        bufPos = 0
        bufLen = 0
        hitEof = false
        upstream.close()
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val bufferSizeBytes: Int = LiveBufferedDataSource.DEFAULT_BUFFER_SIZE_BYTES,
        private val liveSourceResolver: (() -> Pair<Uri, Map<String, String>>?)? = null,
        private val sharedTargetState: SharedHlsLiveTargetState? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return SmartLiveHlsDataSource(
                upstreamFactory.createDataSource(),
                bufferSizeBytes,
                liveSourceResolver,
                sharedTargetState
            )
        }
    }

    companion object {
        internal fun isManifestOrSmallMetadataUri(uriLower: String): Boolean {
            return uriLower.contains(".m3u8") ||
                uriLower.contains("extension=m3u8") ||
                uriLower.contains("output=m3u8") ||
                uriLower.contains("type=m3u8") ||
                uriLower.contains(".mpd") ||
                uriLower.contains(".key") ||
                uriLower.contains(".vtt")
        }
    }
}

/**
 * Unstoppable progressive Live TV DataSource wrapper.
 * Emulates MAG / STB Emu Pro connection continuity: when an endless live HTTP `.ts` or
 * `/play/live.php` socket closes early (EOF / server keep-alive cutoff) or drops transiently
 * mid-playback, silently re-opens or regenerates a fresh `play_token` inline, realigns on an
 * MPEG-TS `0x47` 188-byte packet boundary, deduplicates backward 2–3s edge pre-roll overlap
 * using MPEG-TS PES PTS tracking, and emits continuous bytes while ExoPlayer's forward buffer
 * absorbs the reconnect seamlessly.
 */
@OptIn(UnstableApi::class)
internal class ContinuousLiveDataSource(
    private val upstream: DataSource,
    private val liveSourceResolver: (() -> Pair<Uri, Map<String, String>>?)? = null,
    bufferSizeBytes: Int = LiveBufferedDataSource.DEFAULT_BUFFER_SIZE_BYTES,
    private val assumeContinuousLive: Boolean = false
) : DataSource {

    private val readAheadBuf = ByteArray(bufferSizeBytes)
    private var bufPos = 0
    private var bufLen = 0
    private var pendingPadBytes = 0
    private var closed = false
    private var isEndlessLive = false
    private var bytesStreamedTotal = 0L
    private var currentSpec: DataSpec? = null
    private var maxEmittedPts90kHz = -1L
    private var leftoverPacketBytes = 0
    private val packetCheckScratch = ByteArray(TS_PACKET_BYTES)

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closed = false
        bufPos = 0
        bufLen = 0
        pendingPadBytes = 0
        bytesStreamedTotal = 0L
        maxEmittedPts90kHz = -1L
        leftoverPacketBytes = 0
        currentSpec = dataSpec

        val length = upstream.open(dataSpec)
        isEndlessLive = classifyAsEndlessLive(
            spec = dataSpec,
            openedLength = length,
            responseHeaders = upstream.responseHeaders,
            assumeContinuousLive = assumeContinuousLive
        )
        return if (isEndlessLive && length > 0L) C.LENGTH_UNSET.toLong() else length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (closed) return C.RESULT_END_OF_INPUT

        if (pendingPadBytes > 0) {
            val padCopy = min(length, pendingPadBytes)
            java.util.Arrays.fill(buffer, offset, offset + padCopy, TS_STUFFING_BYTE)
            pendingPadBytes -= padCopy
            bytesStreamedTotal += padCopy
            leftoverPacketBytes = 0
            return padCopy
        }

        val buffered = bufLen - bufPos
        if (buffered > 0) {
            val toCopy = min(length, buffered)
            System.arraycopy(readAheadBuf, bufPos, buffer, offset, toCopy)
            trackEmittedTsPts(readAheadBuf, bufPos, toCopy)
            bufPos += toCopy
            bytesStreamedTotal += toCopy
            return toCopy
        }

        try {
            val n = if (length >= readAheadBuf.size) {
                upstream.read(buffer, offset, length)
            } else {
                val filled = upstream.read(readAheadBuf, 0, readAheadBuf.size)
                if (filled > 0) {
                    bufPos = 0
                    bufLen = filled
                    val toCopy = min(length, filled)
                    System.arraycopy(readAheadBuf, 0, buffer, offset, toCopy)
                    bufPos = toCopy
                    toCopy
                } else {
                    filled
                }
            }

            if (n > 0) {
                trackEmittedTsPts(buffer, offset, n)
                bytesStreamedTotal += n
                return n
            }

            if (n == C.RESULT_END_OF_INPUT && isEndlessLive && !closed) {
                val recovered = tryInlineReconnect(
                    buffer,
                    offset,
                    length,
                    forceTokenRefresh = (bytesStreamedTotal == 0L)
                )
                if (recovered > 0) return recovered
            }
            return n
        } catch (ioe: java.io.IOException) {
            if (!isEndlessLive || closed ||
                ioe is HttpDataSource.CleartextNotPermittedException
            ) {
                throw ioe
            }
            val authOrGone = ioe is HttpDataSource.InvalidResponseCodeException &&
                NON_RETRYABLE_AUTH_CODES.contains(ioe.responseCode)
            if (bytesStreamedTotal > 0L || authOrGone || ioe is java.net.SocketTimeoutException || ioe is java.io.EOFException) {
                val recovered = tryInlineReconnect(buffer, offset, length, forceTokenRefresh = authOrGone)
                if (recovered > 0) return recovered
            }
            throw ioe
        }
    }

    private fun trackEmittedTsPts(data: ByteArray, offset: Int, length: Int) {
        if (!isEndlessLive || length <= 0) return
        var pos = offset
        val end = offset + length

        if (leftoverPacketBytes > 0) {
            val needed = TS_PACKET_BYTES - leftoverPacketBytes
            if (length < needed) {
                System.arraycopy(data, pos, packetCheckScratch, leftoverPacketBytes, length)
                leftoverPacketBytes += length
                return
            }
            System.arraycopy(data, pos, packetCheckScratch, leftoverPacketBytes, needed)
            leftoverPacketBytes = 0
            pos += needed
            extractPacketPts90kHz(packetCheckScratch, 0)?.let { pts ->
                updateMaxEmittedPts(pts)
            }
        }

        while (pos + TS_PACKET_BYTES <= end) {
            if (data[pos] == TS_SYNC_BYTE) {
                extractPacketPts90kHz(data, pos)?.let { pts ->
                    updateMaxEmittedPts(pts)
                }
                pos += TS_PACKET_BYTES
            } else {
                // Resynchronize within block if unaligned padding appeared
                var nextSync = pos + 1
                while (nextSync < end && data[nextSync] != TS_SYNC_BYTE) {
                    nextSync++
                }
                pos = nextSync
            }
        }

        val rem = end - pos
        if (rem > 0) {
            System.arraycopy(data, pos, packetCheckScratch, 0, rem)
            leftoverPacketBytes = rem
        }
    }

    private fun updateMaxEmittedPts(pts: Long) {
        if (maxEmittedPts90kHz < 0L) {
            maxEmittedPts90kHz = pts
            return
        }
        val delta = signedPtsDelta90kHz(pts, maxEmittedPts90kHz)
        if (delta > 0L && delta < DISCONTINUITY_JUMP_TICKS) {
            maxEmittedPts90kHz = pts
        }
    }

    private fun tryInlineReconnect(
        outBuffer: ByteArray,
        outOffset: Int,
        outLength: Int,
        forceTokenRefresh: Boolean
    ): Int {
        val baseSpec = currentSpec ?: return C.RESULT_END_OF_INPUT
        val baseUrlLower = baseSpec.uri.toString().lowercase()
        val urlLooksTokened = baseUrlLower.contains("play_token=") ||
            baseUrlLower.contains("token=") ||
            baseUrlLower.contains("hash=") ||
            baseUrlLower.contains("expires=") ||
            baseUrlLower.contains("md5=") ||
            baseUrlLower.contains("sig=")
        val previousMaxPts = maxEmittedPts90kHz

        for (attempt in 0 until MAX_INLINE_RECONNECTS) {
            if (closed) return C.RESULT_END_OF_INPUT
            runCatching { upstream.close() }

            val delayMs = when (attempt) {
                0 -> 0L
                1 -> 150L
                2 -> 400L
                else -> 800L
            }
            if (delayMs > 0L) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return C.RESULT_END_OF_INPUT
                }
            }
            if (closed) return C.RESULT_END_OF_INPUT

            var targetUri = baseSpec.uri
            var targetHeaders = baseSpec.httpRequestHeaders
            // Try reopening non-tokenized URLs at 0ms first so brief TCP keep-alive drops don't
            // force unnecessary portal calls on attempt 0.
            val shouldResolveFresh = forceTokenRefresh || attempt >= 1 || urlLooksTokened
            if (shouldResolveFresh && liveSourceResolver != null) {
                val fresh = runCatching { liveSourceResolver?.invoke() }.getOrNull()
                if (fresh != null) {
                    targetUri = fresh.first
                    targetHeaders = if (fresh.second.isNotEmpty()) fresh.second else targetHeaders
                }
            }

            val reconnectSpec = DataSpec.Builder()
                .setUri(targetUri)
                .setPosition(0L)
                .setLength(C.LENGTH_UNSET.toLong())
                .setHttpRequestHeaders(targetHeaders)
                .setFlags(baseSpec.flags)
                .build()
            currentSpec = reconnectSpec

            try {
                val rem = (bytesStreamedTotal % TS_PACKET_BYTES).toInt()
                val padNeeded = if (rem > 0) TS_PACKET_BYTES - rem else 0
                leftoverPacketBytes = 0
                upstream.open(reconnectSpec)
                val filled = upstream.read(readAheadBuf, 0, readAheadBuf.size)
                if (filled > 0) {
                    var syncStart = findTsPacketSyncOffset(readAheadBuf, filled)
                    var validLen = filled

                    if (previousMaxPts >= 0L) {
                        val alignedSkipResult = alignReconnectAfterPtsOverlap(
                            initialSyncPos = syncStart,
                            initialFilled = validLen,
                            previousMaxPts = previousMaxPts
                        )
                        syncStart = alignedSkipResult.first
                        validLen = alignedSkipResult.second
                        if (validLen <= syncStart) {
                            continue
                        }
                    }

                    bufPos = syncStart
                    bufLen = validLen
                    if (padNeeded > 0) {
                        val padCopy = min(outLength, padNeeded)
                        java.util.Arrays.fill(outBuffer, outOffset, outOffset + padCopy, TS_STUFFING_BYTE)
                        pendingPadBytes = padNeeded - padCopy
                        bytesStreamedTotal += padCopy
                        return padCopy
                    }
                    val available = bufLen - bufPos
                    if (available > 0) {
                        val toCopy = min(outLength, available)
                        System.arraycopy(readAheadBuf, bufPos, outBuffer, outOffset, toCopy)
                        trackEmittedTsPts(readAheadBuf, bufPos, toCopy)
                        bufPos += toCopy
                        bytesStreamedTotal += toCopy
                        return toCopy
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return C.RESULT_END_OF_INPUT
            } catch (_: java.io.IOException) {
                // Retry next attempt cleanly
            }
        }
        return C.RESULT_END_OF_INPUT
    }

    /**
     * Fast-forwards past duplicate/backward pre-roll packets bursting out of edge live TS caches
     * upon reconnect until PTS catches up to [previousMaxPts] (within [PTS_OVERLAP_TOLERANCE_TICKS]).
     * Returns `(startPos, validLen)` or [RECONNECT_ABORT_DISCONTINUITY] on >30s timeline jump.
     */
    private fun alignReconnectAfterPtsOverlap(
        initialSyncPos: Int,
        initialFilled: Int,
        previousMaxPts: Long
    ): Pair<Int, Int> {
        var pos = initialSyncPos
        var len = initialFilled
        var scannedBytes = 0
        var sawBackwardOverlap = false
        var bestResumePos = initialSyncPos

        while (true) {
            while (pos + TS_PACKET_BYTES <= len) {
                val pts = if (readAheadBuf[pos] == TS_SYNC_BYTE) {
                    extractPacketPts90kHz(readAheadBuf, pos)
                } else {
                    null
                }
                if (pts != null) {
                    val delta = signedPtsDelta90kHz(pts, previousMaxPts)
                    if (abs(delta) > DISCONTINUITY_JUMP_TICKS) {
                        // Upstream encoder clock reset / ad splice: adopt new PTS timeline cleanly
                        // instead of aborting live HTTP playback mid-stream.
                        maxEmittedPts90kHz = pts
                        return pos to len
                    }
                    if (delta < -PTS_OVERLAP_TOLERANCE_TICKS) {
                        // Still inside edge server backward pre-roll window -> keep skipping cleanly
                        sawBackwardOverlap = true
                        bestResumePos = pos + TS_PACKET_BYTES
                    } else {
                        // Caught up to (or seamlessly ahead of) last emitted PTS!
                        if (!sawBackwardOverlap && delta > MAX_ACCEPTABLE_FORWARD_SKIP_TICKS) {
                            // Server jumped >4s ahead right at reconnect; still resume smoothly at packet boundary
                            return pos to len
                        }
                        return pos to len
                    }
                }
                pos += TS_PACKET_BYTES
                scannedBytes += TS_PACKET_BYTES
            }

            if (!sawBackwardOverlap) {
                // No PTS observed in initial chunk (or all synthetic packets) -> emit verbatim
                return initialSyncPos to initialFilled
            }
            if (scannedBytes >= MAX_OVERLAP_SCAN_BYTES || closed) {
                // Reached scan budget without catching up completely -> emit from tail if valid bytes remain
                return if (bestResumePos < len) bestResumePos to len else pos to len
            }

            // Carry trailing fractional packet bytes across chunk read so 188B alignment never drifts
            val rem = (len - pos).coerceAtLeast(0)
            if (rem > 0) {
                System.arraycopy(readAheadBuf, pos, readAheadBuf, 0, rem)
            }
            val nextRead = upstream.read(readAheadBuf, rem, readAheadBuf.size - rem)
            if (nextRead <= 0) {
                return len to len
            }
            len = rem + nextRead
            pos = 0
            bestResumePos = 0
        }
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        closed = true
        bufPos = 0
        bufLen = 0
        pendingPadBytes = 0
        maxEmittedPts90kHz = -1L
        leftoverPacketBytes = 0
        runCatching { upstream.close() }
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val liveSourceResolver: (() -> Pair<Uri, Map<String, String>>?)? = null,
        private val bufferSizeBytes: Int = LiveBufferedDataSource.DEFAULT_BUFFER_SIZE_BYTES,
        private val assumeContinuousLive: Boolean = false
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return ContinuousLiveDataSource(
                upstreamFactory.createDataSource(),
                liveSourceResolver,
                bufferSizeBytes,
                assumeContinuousLive
            )
        }
    }

    companion object {
        private const val MAX_INLINE_RECONNECTS = 4
        private const val TS_PACKET_BYTES = 188
        private const val TS_SYNC_BYTE = 0x47.toByte()
        private const val TS_STUFFING_BYTE = 0xFF.toByte()
        private const val MIN_BOUNDED_LENGTH_THRESHOLD = 32L * 1024L * 1024L
        private const val PTS_MODULO = 1L shl 33
        private const val PTS_HALF_MODULO = 1L shl 32
        private const val PTS_OVERLAP_TOLERANCE_TICKS = 2_250L // ~25ms at 90kHz
        private const val MAX_ACCEPTABLE_FORWARD_SKIP_TICKS = 4L * 90_000L
        private const val DISCONTINUITY_JUMP_TICKS = 30L * 90_000L
        private const val MAX_OVERLAP_SCAN_BYTES = 1 * 1024 * 1024
        private val NON_RETRYABLE_AUTH_CODES = setOf(401, 403, 410, 451)

        internal fun signedPtsDelta90kHz(candidatePts: Long, referencePts: Long): Long {
            var diff = (candidatePts - referencePts) % PTS_MODULO
            if (diff > PTS_HALF_MODULO) diff -= PTS_MODULO
            if (diff < -PTS_HALF_MODULO) diff += PTS_MODULO
            return diff
        }

        internal fun extractPacketPts90kHz(buffer: ByteArray, packetOffset: Int): Long? {
            if (packetOffset + TS_PACKET_BYTES > buffer.size) return null
            if (buffer[packetOffset] != TS_SYNC_BYTE) return null
            val b1 = buffer[packetOffset + 1].toInt() and 0xFF
            // PUSI (Payload Unit Start Indicator) must be set for PES header start
            if ((b1 and 0x40) == 0) return null
            val b3 = buffer[packetOffset + 3].toInt() and 0xFF
            val hasPayload = (b3 and 0x10) != 0
            if (!hasPayload) return null
            val hasAdaptation = (b3 and 0x20) != 0
            var payloadOffset = packetOffset + 4
            if (hasAdaptation) {
                val adaptLen = buffer[packetOffset + 4].toInt() and 0xFF
                payloadOffset = packetOffset + 5 + adaptLen
            }
            // Need at least 14 bytes for PES start code (3) + stream_id (1) + len (2) + flags (3) + PTS (5)
            if (payloadOffset + 14 > packetOffset + TS_PACKET_BYTES) return null
            if (buffer[payloadOffset] != 0x00.toByte() ||
                buffer[payloadOffset + 1] != 0x00.toByte() ||
                buffer[payloadOffset + 2] != 0x01.toByte()
            ) {
                return null
            }
            val ptsDtsFlags = (buffer[payloadOffset + 7].toInt() and 0xC0) ushr 6
            if ((ptsDtsFlags and 0x02) == 0) return null

            val p0 = buffer[payloadOffset + 9].toInt() and 0xFF
            val p1 = buffer[payloadOffset + 10].toInt() and 0xFF
            val p2 = buffer[payloadOffset + 11].toInt() and 0xFF
            val p3 = buffer[payloadOffset + 12].toInt() and 0xFF
            val p4 = buffer[payloadOffset + 13].toInt() and 0xFF

            // Verify MPEG-TS PES PTS marker bits (xxxx_xxx1, xxxx_xxxx, xxxx_xxx1, xxxx_xxxx, xxxx_xxx1)
            if ((p0 and 0x01) == 0 || (p2 and 0x01) == 0 || (p4 and 0x01) == 0) return null

            return (((p0.toLong() and 0x0EL) shl 29) or
                ((p1.toLong() and 0xFFL) shl 22) or
                ((p2.toLong() and 0xFEL) shl 14) or
                ((p3.toLong() and 0xFFL) shl 7) or
                ((p4.toLong() and 0xFEL) ushr 1))
        }

        internal fun classifyAsEndlessLive(
            spec: DataSpec,
            openedLength: Long,
            responseHeaders: Map<String, List<String>>,
            assumeContinuousLive: Boolean = false
        ): Boolean {
            if (spec.position > 0L) return false
            if (spec.length != C.LENGTH_UNSET.toLong()) return false
            if (!assumeContinuousLive && openedLength > 0L && openedLength <= MIN_BOUNDED_LENGTH_THRESHOLD) return false

            val uriLower = spec.uri.toString().lowercase()
            if (uriLower.contains(".m3u8") ||
                uriLower.contains(".mpd") ||
                uriLower.contains(".key") ||
                uriLower.contains(".vtt") ||
                uriLower.contains(".srt") ||
                uriLower.contains(".mp4") ||
                uriLower.contains(".mkv")
            ) {
                return false
            }
            val ct = responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.firstOrNull()?.lowercase().orEmpty()
            if (ct.contains("mpegurl") ||
                ct.contains("dash+xml") ||
                ct.startsWith("text/") ||
                ct.contains("json")
            ) {
                return false
            }
            return true
        }

        internal fun findTsPacketSyncOffset(buffer: ByteArray, length: Int): Int {
            if (length <= TS_PACKET_BYTES) return 0
            val requireTripleSync = length >= TS_PACKET_BYTES * 3
            val tailSpan = if (requireTripleSync) TS_PACKET_BYTES * 2 else TS_PACKET_BYTES
            val searchLimit = min(length - tailSpan, TS_PACKET_BYTES * 2)
            for (i in 0 until searchLimit) {
                if (buffer[i] == TS_SYNC_BYTE &&
                    buffer[i + TS_PACKET_BYTES] == TS_SYNC_BYTE &&
                    (!requireTripleSync || buffer[i + TS_PACKET_BYTES * 2] == TS_SYNC_BYTE)
                ) {
                    return i
                }
            }
            return 0
        }
    }
}
