package com.example.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Pure Media3 [DataSource] that silently refreshes short-lived stream tokens in the background
 * on Media3's loader thread — zero loopback proxy, zero player resets, zero codec releases,
 * and zero visible pauses or interruptions.
 *
 * - Uses a monotonic [TokenState.tokenGeneration] counter so concurrent/back-to-back refreshes
 *   coalesce cleanly with zero stale-token races.
 * - Tracks exact byte offset ([currentByteOffset]) and full content length ([totalKnownLength]).
 * - Caches the post-redirect CDN URL for the active token generation so seeks within a valid
 *   window never burn a single-use `play_token`.
 * - On HTTP token-expiry/denial errors (401, 403, 404, 410, 456, 458, 461, 462, 502-504),
 *   mid-stream IOException (connection reset/timeout), or premature EOF before [totalKnownLength],
 *   silently refreshes the token and resumes reading from the exact next unread byte.
 */
@OptIn(UnstableApi::class)
class TokenRefreshingHttpDataSource(
    private val state: TokenState,
    private val transferListener: TransferListener? = null,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val maxRefreshAttempts: Int = DEFAULT_MAX_REFRESH_ATTEMPTS
) : DataSource {

    private var activeSource: DefaultHttpDataSource? = null
    private var activeDataSpec: DataSpec? = null
    private var currentByteOffset: Long = 0L
    private var bytesReadInOpen: Long = 0L
    private var requestedLength: Long = C.LENGTH_UNSET.toLong()
    private var totalKnownLength: Long = -1L
    private var activeTokenGen: Long = 0L
    private var lastAttemptedUri: Uri? = null

    @Volatile
    private var closedByCaller: Boolean = false

    val currentRefreshCount: Int
        get() = state.refreshCount

    override fun addTransferListener(transferListener: TransferListener) {
        activeSource?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closedByCaller = false
        activeDataSpec = dataSpec
        currentByteOffset = dataSpec.position.coerceAtLeast(0L)
        bytesReadInOpen = 0L
        requestedLength = dataSpec.length
        totalKnownLength = -1L

        val incomingUri = dataSpec.uri
        if (!state.isManagedUri(incomingUri)) {
            val direct = createInnerSource(state.currentHeaders)
            activeSource = direct
            lastAttemptedUri = incomingUri
            val len = direct.open(dataSpec)
            captureLengthFromSource(direct, len)
            return len
        }

        var attempt = 0
        var lastError: IOException? = null
        while (attempt <= maxRefreshAttempts && !closedByCaller) {
            val (targetUri, targetHeaders, targetGen) = state.snapshotForOpen(incomingUri)
            activeTokenGen = targetGen
            val openSpec = dataSpec.buildUpon()
                .setUri(targetUri)
                .setPosition(currentByteOffset)
                .setLength(remainingLength())
                .build()

            val inner = createInnerSource(targetHeaders)
            lastAttemptedUri = targetUri
            try {
                val reportedLength = inner.open(openSpec)
                validateMediaResponse(inner, reportedLength)
                activeSource = inner
                state.markTokenAlive()
                val resolvedUri = inner.uri
                if (resolvedUri != null && resolvedUri != targetUri && isHttpUri(resolvedUri)) {
                    state.recordResolvedCdnUri(forTokenGen = targetGen, resolvedUri = resolvedUri)
                }
                captureLengthFromSource(inner, reportedLength)
                return if (requestedLength == C.LENGTH_UNSET.toLong() && totalKnownLength > currentByteOffset) {
                    totalKnownLength - currentByteOffset
                } else {
                    reportedLength
                }
            } catch (io: IOException) {
                closeQuietly(inner)
                lastError = io
                if (closedByCaller) throw io

                val shouldRecover = isRecoverableError(io) && attempt < maxRefreshAttempts
                if (!shouldRecover) throw io

                val wasUsingCachedCdn = state.clearCachedCdnIfMatches(targetUri, targetGen)
                val forceSession = attempt >= 1
                if (!wasUsingCachedCdn || isTokenExpiryStatus(io) || forceSession) {
                    val refreshed = state.refreshToken(
                        failedGen = targetGen,
                        forceSessionRefresh = forceSession
                    )
                    if (!refreshed) {
                        Log.w(TAG, "Token refresh unavailable on open() after error: ${io.message}")
                        throw io
                    }
                }
                attempt++
            }
        }
        throw lastError ?: IOException("Failed to open stream after token refresh attempts")
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var reconnects = 0

        while (!closedByCaller) {
            val inner = activeSource
            if (inner == null) {
                if (reconnects >= maxRefreshAttempts || !reconnectAtCurrentOffset(lastError = null)) {
                    return C.RESULT_END_OF_INPUT
                }
                reconnects++
                continue
            }

            try {
                val readCount = inner.read(buffer, offset, length)
                if (readCount > 0) {
                    bytesReadInOpen += readCount
                    currentByteOffset += readCount
                    return readCount
                }

                // End of input on this socket — verify genuine EOF vs premature cutoff from dying token.
                if (isPrematureEof()) {
                    if (reconnects >= maxRefreshAttempts || closedByCaller) {
                        return C.RESULT_END_OF_INPUT
                    }
                    Log.i(
                        TAG,
                        "Premature EOF at byte $currentByteOffset (total=$totalKnownLength) — refreshing token silently"
                    )
                    closeQuietly(inner)
                    activeSource = null
                    if (!reconnectAtCurrentOffset(lastError = null)) {
                        return C.RESULT_END_OF_INPUT
                    }
                    reconnects++
                    continue
                }

                return C.RESULT_END_OF_INPUT
            } catch (io: IOException) {
                if (closedByCaller) throw io
                closeQuietly(inner)
                activeSource = null
                if (!isRecoverableError(io) || reconnects >= maxRefreshAttempts) {
                    throw io
                }
                Log.i(
                    TAG,
                    "Mid-stream drop at byte $currentByteOffset (${io.message}) — refreshing token silently"
                )
                if (!reconnectAtCurrentOffset(lastError = io)) {
                    throw io
                }
                reconnects++
            }
        }
        throw IOException("Stream closed")
    }

    override fun getUri(): Uri? = activeSource?.uri ?: activeDataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeSource?.responseHeaders ?: emptyMap()

    override fun close() {
        closedByCaller = true
        val inner = activeSource
        activeSource = null
        closeQuietly(inner)
    }

    private fun reconnectAtCurrentOffset(lastError: IOException?): Boolean {
        val baseSpec = activeDataSpec ?: return false
        if (!state.isManagedUri(baseSpec.uri) || closedByCaller) return false

        val failedUri = lastAttemptedUri ?: state.currentTokenUri
        val failedGen = activeTokenGen
        val wasCachedCdn = state.clearCachedCdnIfMatches(failedUri, failedGen)
        val forceRefreshFirst = !wasCachedCdn || (lastError != null && isTokenExpiryStatus(lastError))

        var attempt = 0
        while (attempt < maxRefreshAttempts && !closedByCaller) {
            val forceSession = attempt >= 1
            if (attempt > 0 || forceRefreshFirst) {
                if (!state.refreshToken(failedGen = activeTokenGen, forceSessionRefresh = forceSession)) {
                    return false
                }
            }

            val (nextUri, nextHeaders, nextGen) = state.snapshotForOpen(baseSpec.uri)
            activeTokenGen = nextGen
            val nextSpec = baseSpec.buildUpon()
                .setUri(nextUri)
                .setPosition(currentByteOffset)
                .setLength(remainingLength())
                .build()

            val nextInner = createInnerSource(nextHeaders)
            lastAttemptedUri = nextUri
            try {
                val reported = nextInner.open(nextSpec)
                validateMediaResponse(nextInner, reported)
                activeSource = nextInner
                state.markTokenAlive()
                val resolvedUri = nextInner.uri
                if (resolvedUri != null && resolvedUri != nextUri && isHttpUri(resolvedUri)) {
                    state.recordResolvedCdnUri(forTokenGen = nextGen, resolvedUri = resolvedUri)
                }
                captureLengthFromSource(nextInner, reported)
                return true
            } catch (io: IOException) {
                closeQuietly(nextInner)
                if (closedByCaller || !isRecoverableError(io)) return false
                state.clearCachedCdnIfMatches(nextUri, nextGen)
                attempt++
            }
        }
        return false
    }

    /**
     * Rejects dead-token HTTP 200 error pages (e.g. HTML/JSON login or expired-token messages)
     * and unexpected 0-byte bodies so the retry loop refreshes the token instead of stalling.
     */
    private fun validateMediaResponse(source: DefaultHttpDataSource, reportedLength: Long) {
        val contentType = source.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()
        if (contentType == "text/html" ||
            contentType == "application/json" ||
            contentType == "text/plain" ||
            contentType == "application/xml" ||
            contentType == "text/xml"
        ) {
            throw IOException("Dead token returned non-media Content-Type: $contentType")
        }
        if (reportedLength == 0L && requestedLength != 0L) {
            val knownEnd = totalKnownLength
            if (knownEnd <= 0L || currentByteOffset < knownEnd) {
                throw IOException("Dead token returned empty body at offset $currentByteOffset")
            }
        }
    }

    private fun remainingLength(): Long {
        return if (requestedLength != C.LENGTH_UNSET.toLong()) {
            (requestedLength - bytesReadInOpen).coerceAtLeast(0L)
        } else {
            C.LENGTH_UNSET.toLong()
        }
    }

    private fun isPrematureEof(): Boolean {
        if (requestedLength != C.LENGTH_UNSET.toLong()) {
            return bytesReadInOpen < requestedLength
        }
        return totalKnownLength > 0L && currentByteOffset < totalKnownLength
    }

    private fun captureLengthFromSource(source: DefaultHttpDataSource, reportedLength: Long) {
        val hdrs = source.responseHeaders
        val contentRange = hdrs.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()
        val parsedTotal = parseContentRangeTotal(contentRange)
        if (parsedTotal > 0L) {
            totalKnownLength = parsedTotal
            return
        }
        if (reportedLength > 0L && totalKnownLength <= 0L) {
            totalKnownLength = currentByteOffset + reportedLength
        }
    }

    private fun createInnerSource(headers: Map<String, String>): DefaultHttpDataSource {
        val factory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(connectTimeoutMs)
            .setReadTimeoutMs(readTimeoutMs)
        if (headers.isNotEmpty()) {
            factory.setDefaultRequestProperties(headers)
            headers.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                ?.value
                ?.let { factory.setUserAgent(it) }
        }
        transferListener?.let { factory.setTransferListener(it) }
        return factory.createDataSource()
    }

    private fun closeQuietly(source: DataSource?) {
        if (source == null) return
        try {
            source.close()
        } catch (_: Throwable) {
            // Ignore close errors on dead upstream sockets.
        }
    }

    data class TokenSnapshot(
        val uri: Uri,
        val headers: Map<String, String>,
        val generation: Long
    )

    /**
     * Thread-safe token holder shared across all [TokenRefreshingHttpDataSource] instances
     * created by one [Factory] so seeks and parallel reads share the freshest token.
     */
    class TokenState(
        val initialUri: Uri,
        initialHeaders: Map<String, String>,
        private val smartTokenRefresher: (
            failedUri: Uri,
            currentHeaders: Map<String, String>,
            forceSessionRefresh: Boolean
        ) -> Pair<Uri, Map<String, String>>?
    ) {
        constructor(
            initialUri: Uri,
            initialHeaders: Map<String, String>,
            tokenRefresher: (failedUri: Uri, currentHeaders: Map<String, String>) -> Pair<Uri, Map<String, String>>?
        ) : this(
            initialUri = initialUri,
            initialHeaders = initialHeaders,
            smartTokenRefresher = { failedUri, headers, _ -> tokenRefresher(failedUri, headers) }
        )

        private val lock = Any()

        @Volatile
        var currentTokenUri: Uri = initialUri
            private set

        @Volatile
        var currentHeaders: Map<String, String> = initialHeaders
            private set

        @Volatile
        var tokenGeneration: Long = 0L
            private set

        private var cachedCdnUri: Uri? = null
        private var cachedCdnForGen: Long = -1L

        @Volatile
        var refreshCount: Int = 0
            private set

        @Volatile
        var lastTokenAliveElapsedMs: Long = android.os.SystemClock.elapsedRealtime()
            private set

        private val preReviveRunning = java.util.concurrent.atomic.AtomicBoolean(false)

        private val knownTokenUris = HashSet<String>().apply { add(initialUri.toString()) }

        fun isManagedUri(uri: Uri): Boolean {
            synchronized(lock) {
                return knownTokenUris.contains(uri.toString())
            }
        }

        fun snapshotForOpen(requestedUri: Uri): TokenSnapshot {
            synchronized(lock) {
                val uriToUse = if (knownTokenUris.contains(requestedUri.toString())) {
                    val cdn = cachedCdnUri
                    if (cdn != null && cachedCdnForGen == tokenGeneration) cdn else currentTokenUri
                } else {
                    requestedUri
                }
                return TokenSnapshot(uri = uriToUse, headers = currentHeaders, generation = tokenGeneration)
            }
        }

        fun recordResolvedCdnUri(forTokenGen: Long, resolvedUri: Uri) {
            synchronized(lock) {
                if (forTokenGen == tokenGeneration) {
                    cachedCdnUri = resolvedUri
                    cachedCdnForGen = forTokenGen
                    knownTokenUris.add(resolvedUri.toString())
                }
            }
        }

        fun clearCachedCdnIfMatches(uri: Uri, gen: Long): Boolean {
            synchronized(lock) {
                val cdn = cachedCdnUri
                if (cdn != null && cachedCdnForGen == gen && cdn == uri) {
                    cachedCdnUri = null
                    cachedCdnForGen = -1L
                    return true
                }
                return false
            }
        }

        fun markTokenAlive() {
            lastTokenAliveElapsedMs = android.os.SystemClock.elapsedRealtime()
        }

        fun preReviveIfStaleAsync(maxAgeMs: Long = 8_000L) {
            val ageMs = android.os.SystemClock.elapsedRealtime() - lastTokenAliveElapsedMs
            if (ageMs < maxAgeMs) return
            if (!preReviveRunning.compareAndSet(false, true)) return
            val targetGen = tokenGeneration
            preReviveExecutor.execute {
                try {
                    refreshToken(failedGen = targetGen, forceSessionRefresh = false)
                } finally {
                    preReviveRunning.set(false)
                }
            }
        }

        fun updateFromExternalRefresh(freshUri: Uri, freshHeaders: Map<String, String>) {
            val freshStr = freshUri.toString()
            if (freshStr.isBlank() || !isHttpUri(freshUri)) return
            synchronized(lock) {
                currentTokenUri = freshUri
                if (freshHeaders.isNotEmpty()) {
                    currentHeaders = freshHeaders
                }
                cachedCdnUri = null
                cachedCdnForGen = -1L
                knownTokenUris.add(freshStr)
                tokenGeneration++
                refreshCount++
                lastTokenAliveElapsedMs = android.os.SystemClock.elapsedRealtime()
            }
        }

        fun refreshToken(failedGen: Long, forceSessionRefresh: Boolean = false): Boolean {
            synchronized(lock) {
                // Another request already refreshed past the token generation that failed — reuse it cleanly.
                if (tokenGeneration > failedGen && !forceSessionRefresh) {
                    return true
                }
                val result = try {
                    smartTokenRefresher(currentTokenUri, currentHeaders, forceSessionRefresh)
                } catch (t: Throwable) {
                    Log.w(TAG, "Token refresher threw exception: ${t.message}", t)
                    null
                } ?: return false

                val (freshUri, freshHeaders) = result
                val freshStr = freshUri.toString()
                if (freshStr.isBlank() || !isHttpUri(freshUri)) return false

                // Even if the portal returned the SAME token string, calling create_link revived it
                // server-side — clear cached CDN and bump generation so open() retries immediately.
                currentTokenUri = freshUri
                if (freshHeaders.isNotEmpty()) {
                    currentHeaders = freshHeaders
                }
                cachedCdnUri = null
                cachedCdnForGen = -1L
                knownTokenUris.add(freshStr)
                tokenGeneration++
                refreshCount++
                lastTokenAliveElapsedMs = android.os.SystemClock.elapsedRealtime()
                Log.i(
                    TAG,
                    "Silently refreshed VOD token (#$refreshCount, gen=$tokenGeneration, forced=$forceSessionRefresh) -> host=${freshUri.host}"
                )
                return true
            }
        }
    }

    class Factory(
        private val state: TokenState,
        private val transferListener: TransferListener? = null,
        private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        private val maxRefreshAttempts: Int = DEFAULT_MAX_REFRESH_ATTEMPTS
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = TokenRefreshingHttpDataSource(
            state = state,
            transferListener = transferListener,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            maxRefreshAttempts = maxRefreshAttempts
        )
    }

    companion object {
        private const val TAG = "TokenRefreshingDS"
        const val DEFAULT_CONNECT_TIMEOUT_MS = 6_000
        const val DEFAULT_READ_TIMEOUT_MS = 10_000
        const val DEFAULT_MAX_REFRESH_ATTEMPTS = 6

        private val preReviveExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "vod-token-previve").apply { isDaemon = true }
        }

        internal val TOKEN_EXPIRY_HTTP_CODES = setOf(401, 403, 404, 410, 416, 456, 458, 461, 462)
        private val RECOVERABLE_HTTP_CODES = TOKEN_EXPIRY_HTTP_CODES + setOf(408, 429, 500, 502, 503, 504)

        internal fun isTokenExpiryStatus(error: Throwable): Boolean {
            val code = extractHttpCode(error)
            if (code != null) {
                return code in TOKEN_EXPIRY_HTTP_CODES
            }
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 6) {
                val msg = cur.message
                if (msg != null && msg.startsWith("Dead token returned ")) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun isRecoverableError(error: Throwable): Boolean {
            val code = extractHttpCode(error)
            if (code != null) {
                return code in RECOVERABLE_HTTP_CODES
            }
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 6) {
                if (cur is IOException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun extractHttpCode(error: Throwable): Int? {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 6) {
                if (cur is HttpDataSource.InvalidResponseCodeException) {
                    return cur.responseCode
                }
                cur = cur.cause
                depth++
            }
            return null
        }

        internal fun parseContentRangeTotal(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            val totalPart = header.substringAfter('/', "").trim()
            return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: -1L
        }

        private fun isHttpUri(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase() ?: return false
            return scheme == "http" || scheme == "https"
        }
    }
}
