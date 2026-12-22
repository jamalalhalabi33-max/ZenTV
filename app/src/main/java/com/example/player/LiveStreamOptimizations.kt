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
        var retryAfterMs = 0L
        if (ex is HttpDataSource.InvalidResponseCodeException) {
            val nonRetryable = if (hlsLiveResilient) {
                HLS_NON_RETRYABLE_HTTP_CODES
            } else {
                NON_RETRYABLE_HTTP_CODES
            }
            if (nonRetryable.contains(ex.responseCode)) {
                return C.TIME_UNSET
            }
            if (ex.responseCode == 503 || ex.responseCode == 429) {
                retryAfterMs = parseRetryAfterMs(ex.headerFields)
            }
        }
        val baseDelay = if (hlsLiveResilient) {
            when (loadErrorInfo.errorCount) {
                1 -> 50L
                2 -> 150L
                3 -> 320L
                4 -> 500L
                5 -> 700L
                6 -> 850L
                7 -> 950L
                in 8..10 -> 1000L
                else -> C.TIME_UNSET
            }
        } else {
            when (loadErrorInfo.errorCount) {
                1 -> 0L
                2 -> 80L
                else -> C.TIME_UNSET
            }
        }
        if (baseDelay == C.TIME_UNSET) return C.TIME_UNSET
        return maxOf(baseDelay, retryAfterMs)
    }

    companion object {
        private val NON_RETRYABLE_HTTP_CODES = setOf(400, 401, 403, 404, 410, 451)
        private val HLS_NON_RETRYABLE_HTTP_CODES = setOf(400, 401, 403, 410, 451)

        internal fun parseRetryAfterMs(headers: Map<String, List<String>>): Long {
            val raw = headers.entries
                .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value
                ?.firstOrNull()
                ?.trim()
                ?: return 0L
            val seconds = raw.toLongOrNull() ?: return 0L
            if (seconds <= 0L) return 0L
            return (seconds * 1000L).coerceIn(500L, 10_000L)
        }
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

