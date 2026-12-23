package com.example.player

import android.net.Uri
import android.util.Log
import com.example.BuildConfig
import com.example.data.network.NetworkClients
import com.example.diagnostics.ZenLogRecorder
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-socket loopback HTTP proxy dedicated exclusively to VOD (Movies & Shows).
 *
 * Why this guarantees app-side VOD stability (including Stalker `play/movie.php` & HTTP 462 servers):
 * - Uses an isolated per-session CookieJar so stale cookies never leak across movies or portals.
 * - Follows 301/302/303/307/308 redirects ONCE and caches the final resolved CDN URL so subsequent
 *   Range seeks & reconnects NEVER re-hit a single-use `play_token` on `play/movie.php`.
 * - Cancels and closes any previous upstream socket BEFORE opening a new upstream request, avoiding
 *   single-connection server rejections (HTTP 462 / 456 / 458 / 461).
 * - Transparently falls back between clean browser headers and original portal STB headers, and
 *   invokes [onRefreshSource] (`create_link`) when a token or URL expires or returns HTTP 462,
 *   resuming the exact requested Range offset without tearing down ExoPlayer or MediaCodec.
 */
class VodStreamProxy(
    initialUrl: String,
    initialHeaders: Map<String, String>,
    private val preferOriginalHeaders: Boolean = false,
    private val onRefreshSource: (() -> Pair<String, Map<String, String>>?)? = null
) {
    private val tag = "VodStreamProxy"
    private val sessionId = UUID.randomUUID().toString()
    private val closed = AtomicBoolean(false)
    private val requestSeq = AtomicLong(0L)
    private val activeUpstreamCall = AtomicReference<Call?>(null)
    private val activeUpstreamLock = Any()

    @Volatile
    private var initialUpstreamUrl: String = initialUrl

    @Volatile
    private var resolvedUpstreamUrl: String? = null

    @Volatile
    private var baseHeaders: Map<String, String> = initialHeaders

    @Volatile
    private var useOriginalHeadersMode: Boolean = preferOriginalHeaders

    @Volatile
    private var headerFallbackTried: Boolean = false

    @Volatile
    private var refreshAttempts: Int = 0

    @Volatile
    private var lastHealthyBytesAtMs: Long = 0L

    @Volatile
    private var lastContentType: String = "video/mp4"

    @Volatile
    private var lastTotalLength: Long = -1L

    private val sessionCookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, MutableMap<String, Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val hostMap = store.getOrPut(url.host.lowercase(Locale.US)) { ConcurrentHashMap() }
            for (c in cookies) {
                hostMap[c.name] = c
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = url.host.lowercase(Locale.US)
            val direct = store[host]
            if (!direct.isNullOrEmpty()) return direct.values.toList()
            // Also check parent domain cookies when redirected to CDN subdomains
            val out = ArrayList<Cookie>()
            for ((k, map) in store) {
                if (host.endsWith(".$k")) {
                    out.addAll(map.values)
                }
            }
            return out
        }

        fun clear() = store.clear()
    }

    private val pool = ConnectionPool(1, 10, TimeUnit.SECONDS)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(Dns.SYSTEM)
        .cookieJar(sessionCookieJar)
        .connectionPool(pool)
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .protocols(listOf(Protocol.HTTP_1_1))
        .apply {
            if (BuildConfig.LOG_EDITION) {
                addInterceptor { chain ->
                    val req = chain.request()
                    val summary = "${req.method} ${req.url.host}${req.url.encodedPath}"
                    try {
                        val resp = chain.proceed(req)
                        if (resp.code >= 400 && ZenLogRecorder.isLogging()) {
                            ZenLogRecorder.warn(
                                ZenLogRecorder.LogCategory.PLAYBACK_VOD,
                                "OkHttp/VodProxy",
                                "HTTP ${resp.code} ${resp.message} ($summary)"
                            )
                        }
                        resp
                    } catch (io: IOException) {
                        if (!chain.call().isCanceled() && !NetworkClients.isIntentionalCancelException(io) && ZenLogRecorder.isLogging()) {
                            ZenLogRecorder.error(
                                ZenLogRecorder.LogCategory.PLAYBACK_VOD,
                                "OkHttp/VodProxy",
                                "Network IO failure ($summary): ${io.message}",
                                io
                            )
                        }
                        throw io
                    }
                }
            }
        }
        .build()

    private val refreshLock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptExecutor: ExecutorService? = null
    private var workerExecutor: ExecutorService? = null

    @Volatile
    var proxyPort: Int = 0
        private set

    fun start(): Uri? {
        if (closed.get()) return null
        return try {
            val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            proxyPort = socket.localPort
            acceptExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "ZenVodProxyAccept").apply { isDaemon = true }
            }
            workerExecutor = Executors.newCachedThreadPool { r ->
                Thread(r, "ZenVodProxyWorker").apply { isDaemon = true }
            }
            acceptExecutor?.execute { acceptLoop(socket) }
            val extHint = inferExtensionHint(initialUpstreamUrl)
            Uri.parse("http://127.0.0.1:$proxyPort/vod/$sessionId/stream$extHint")
        } catch (t: Throwable) {
            Log.w(tag, "Failed to start VodStreamProxy: ${t.message}", t)
            stop()
            null
        }
    }

    fun getResolvedUpstreamUrl(): String? = resolvedUpstreamUrl

    fun getLastContentType(): String = lastContentType

    fun getLastTotalLength(): Long = lastTotalLength

    fun updateSource(newUrl: String, newHeaders: Map<String, String>) {
        initialUpstreamUrl = newUrl
        resolvedUpstreamUrl = null
        baseHeaders = newHeaders
        headerFallbackTried = false
        refreshAttempts = 0
        sessionCookieJar.clear()
        cancelActiveUpstreamAndEvict()
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return
        cancelActiveUpstreamAndEvict()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptExecutor?.shutdownNow()
        acceptExecutor = null
        workerExecutor?.shutdownNow()
        workerExecutor = null
        runCatching { client.dispatcher.executorService.shutdown() }
        sessionCookieJar.clear()
    }

    private fun cancelActiveUpstreamAndEvict() {
        val old = activeUpstreamCall.getAndSet(null)
        if (old != null) {
            runCatching { old.cancel() }
        }
        runCatching { pool.evictAll() }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!closed.get() && !server.isClosed) {
            val clientSock = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            val worker = workerExecutor ?: run {
                runCatching { clientSock.close() }
                break
            }
            runCatching {
                clientSock.tcpNoDelay = true
                clientSock.soTimeout = 45_000
                worker.execute { handleClientSocket(clientSock) }
            }.onFailure {
                runCatching { clientSock.close() }
            }
        }
    }

    private fun handleClientSocket(socket: Socket) {
        val mySeq = requestSeq.incrementAndGet()
        try {
            socket.use { sock ->
                val input = BufferedInputStream(sock.getInputStream(), 8 * 1024)
                val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                val requestHead = readHttpRequestHead(input) ?: return
                val requestLine = requestHead.firstOrNull() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleError(output, 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                if (method != "GET" && method != "HEAD") {
                    writeSimpleError(output, 405, "Method Not Allowed")
                    return
                }
                var rangeHeader: String? = null
                for (i in 1 until requestHead.size) {
                    val line = requestHead[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim()
                        if (name.equals("Range", ignoreCase = true)) {
                            rangeHeader = line.substring(colon + 1).trim().takeIf { it.isNotEmpty() }
                        }
                    }
                }
                val parsedReqRange = parseByteRangeHeader(rangeHeader)

                // Close/cancel any previous upstream socket BEFORE opening a new one so single-connection
                // IPTV servers (like play/movie.php returning HTTP 462) never see overlapping sockets.
                val prevCall = activeUpstreamCall.getAndSet(null)
                if (prevCall != null) {
                    runCatching { prevCall.cancel() }
                    // Bail out in 0ms if a newer seek superseded this one during rapid forward/back spam
                    if (closed.get() || requestSeq.get() != mySeq) return
                    runCatching { pool.evictAll() }
                    val pauseMs = if (resolvedUpstreamUrl != null) 15L else 40L
                    runCatching { Thread.sleep(pauseMs) }
                }

                if (closed.get() || requestSeq.get() != mySeq) return

                val initialResponse = openUpstreamWithRecovery(
                    method = method,
                    rangeHeader = rangeHeader,
                    seq = mySeq
                )
                if (initialResponse == null) {
                    if (!closed.get() && requestSeq.get() == mySeq) {
                        writeSimpleError(output, 502, "Bad Gateway")
                    }
                    return
                }

                val code = initialResponse.code
                val msg = initialResponse.message.ifBlank { statusReason(code) }
                val ctype = initialResponse.header("Content-Type")?.takeIf { it.isNotBlank() } ?: lastContentType
                val contentRangeHdr = initialResponse.header("Content-Range")
                val contentLengthHdr = initialResponse.header("Content-Length")
                if (code in 200..299) {
                    lastContentType = ctype
                    refreshAttempts = 0
                    val total = VodExoPlayerEngine.parseTotalContentLength(
                        contentRangeHeader = contentRangeHdr,
                        contentLengthHeader = contentLengthHdr,
                        statusCode = code
                    )
                    if (total > 0L) lastTotalLength = total
                }

                val headerBuf = StringBuilder(320)
                headerBuf.append("HTTP/1.1 ").append(code).append(' ').append(msg).append("\r\n")
                headerBuf.append("Content-Type: ").append(ctype).append("\r\n")
                headerBuf.append("Cache-Control: no-cache, no-store, must-revalidate\r\n")
                headerBuf.append("Pragma: no-cache\r\n")
                if (code == 462 || code == 401) {
                    headerBuf.append("X-Token-Expired: true\r\n")
                }
                contentLengthHdr?.let {
                    headerBuf.append("Content-Length: ").append(it).append("\r\n")
                }
                contentRangeHdr?.let {
                    headerBuf.append("Content-Range: ").append(it).append("\r\n")
                }
                val acceptRanges = initialResponse.header("Accept-Ranges")
                if (!acceptRanges.isNullOrBlank()) {
                    headerBuf.append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
                } else if (code == 206 || lastTotalLength > 0L) {
                    headerBuf.append("Accept-Ranges: bytes\r\n")
                }
                headerBuf.append("Connection: close\r\n\r\n")
                output.write(headerBuf.toString().toByteArray(Charsets.ISO_8859_1))
                output.flush()

                if (method == "HEAD" || code !in 200..299) {
                    initialResponse.close()
                    return
                }

                val initialParsedRange = parseContentRangeHeader(contentRangeHdr)
                val responseStartOffset = when {
                    code == 206 && initialParsedRange != null -> initialParsedRange.first
                    code == 206 && parsedReqRange != null -> parsedReqRange.first
                    else -> 0L
                }
                val expectedBodyBytes = when {
                    !contentLengthHdr.isNullOrBlank() -> contentLengthHdr.trim().toLongOrNull() ?: -1L
                    code == 206 && initialParsedRange != null && initialParsedRange.second >= initialParsedRange.first ->
                        (initialParsedRange.second - initialParsedRange.first + 1L)
                    else -> -1L
                }
                val canResumeByRange = code == 206 ||
                    lastTotalLength > 0L ||
                    acceptRanges?.contains("bytes", ignoreCase = true) == true

                if (expectedBodyBytes == 0L) {
                    initialResponse.close()
                    return
                }

                var currentResp: Response? = initialResponse
                var currentBodyStream = initialResponse.body?.byteStream()
                var currentSegmentOpenedAtMs = System.currentTimeMillis()
                var streamedBytes = 0L
                var seamlessReconnects = 0
                var consecutiveZeroProgressReconnects = 0
                val fastBuf = ByteArray(16 * 1024)
                val bulkBuf = ByteArray(64 * 1024)

                try {
                    while (!closed.get() && requestSeq.get() == mySeq) {
                        val bodyStream = currentBodyStream
                        var upstreamReadFailed = false
                        var bytesThisSegment = 0L

                        if (bodyStream != null) {
                            while (!closed.get() && requestSeq.get() == mySeq) {
                                // Flush smaller 16KB chunks for the first 128KB so ExoPlayer's extractor
                                // starts decoding keyframes immediately after a 40-50min forward seek.
                                val inFastStart = streamedBytes < 128 * 1024
                                val buf = if (inFastStart) fastBuf else bulkBuf
                                val maxToRead = if (expectedBodyBytes > 0L) {
                                    minOf(buf.size.toLong(), expectedBodyBytes - streamedBytes).toInt()
                                } else {
                                    buf.size
                                }
                                if (maxToRead <= 0) break

                                val read = try {
                                    bodyStream.read(buf, 0, maxToRead)
                                } catch (io: IOException) {
                                    if (!closed.get() && requestSeq.get() == mySeq) {
                                        upstreamReadFailed = true
                                        Log.w(tag, "VodStreamProxy upstream read interrupted at offset ${responseStartOffset + streamedBytes}: ${io.message}")
                                    }
                                    -1
                                }
                                if (read <= 0) break

                                // Throws IOException directly out of loop if ExoPlayer closed the local socket
                                output.write(buf, 0, read)
                                if (inFastStart) {
                                    output.flush()
                                }
                                streamedBytes += read
                                bytesThisSegment += read
                                refreshAttempts = 0
                                if (streamedBytes >= 64 * 1024) {
                                    lastHealthyBytesAtMs = System.currentTimeMillis()
                                }
                                if (expectedBodyBytes > 0L && streamedBytes >= expectedBodyBytes) {
                                    break
                                }
                            }
                        } else {
                            upstreamReadFailed = true
                        }

                        runCatching { currentResp?.close() }
                        currentResp = null
                        currentBodyStream = null

                        if (closed.get() || requestSeq.get() != mySeq) break
                        if (expectedBodyBytes >= 0L && streamedBytes >= expectedBodyBytes) break
                        if (expectedBodyBytes < 0L && !upstreamReadFailed) {
                            // Unbounded 200 OK stream ended cleanly without Content-Length
                            break
                        }
                        if (!canResumeByRange && parsedReqRange == null && expectedBodyBytes <= 0L) {
                            break
                        }
                        if (sock.isClosed || sock.isOutputShutdown) break

                        if (bytesThisSegment > 0L) {
                            consecutiveZeroProgressReconnects = 0
                        } else {
                            consecutiveZeroProgressReconnects++
                        }
                        if (consecutiveZeroProgressReconnects >= 3 || seamlessReconnects >= MAX_SEAMLESS_CONTINUATIONS) {
                            break
                        }
                        seamlessReconnects++

                        val resumeOffset = responseStartOffset + streamedBytes
                        val reqEnd = parsedReqRange?.second
                        if (reqEnd != null && resumeOffset > reqEnd) break
                        val nextRange = if (reqEnd != null) {
                            "bytes=$resumeOffset-$reqEnd"
                        } else {
                            "bytes=$resumeOffset-"
                        }

                        val prevActive = activeUpstreamCall.getAndSet(null)
                        if (prevActive != null) {
                            runCatching { prevActive.cancel() }
                        }
                        runCatching { pool.evictAll() }

                        // If upstream stopped unexpectedly mid-transfer without progressing (or after a long token window),
                        // drop cached CDN URL & refresh source proactively so a killed 30s token never repeats.
                        val segmentAgeMs = System.currentTimeMillis() - currentSegmentOpenedAtMs
                        val forceTokenRefresh = consecutiveZeroProgressReconnects >= 1 ||
                            seamlessReconnects >= 2 ||
                            segmentAgeMs >= 18_000L
                        if (forceTokenRefresh) {
                            resolvedUpstreamUrl = null
                            tryRefreshSourceLocked(force = true)
                        }

                        Log.i(tag, "VodStreamProxy seamlessly continuing stream #$seamlessReconnects at $nextRange (tokenRefresh=$forceTokenRefresh)")
                        val nextResp = openUpstreamWithRecovery(
                            method = "GET",
                            rangeHeader = nextRange,
                            seq = mySeq
                        ) ?: break

                        if (nextResp.code !in 200..299 || closed.get() || requestSeq.get() != mySeq) {
                            nextResp.close()
                            break
                        }

                        val nextContentRange = parseContentRangeHeader(nextResp.header("Content-Range"))
                        val nextStart = when {
                            nextResp.code == 206 && nextContentRange != null -> nextContentRange.first
                            nextResp.code == 206 -> resumeOffset
                            else -> 0L
                        }
                        if (nextStart > resumeOffset) {
                            Log.w(tag, "VodStreamProxy seamless resume mismatch: expected <= $resumeOffset, got $nextStart")
                            nextResp.close()
                            break
                        }

                        val skipBytes = resumeOffset - nextStart
                        if (skipBytes > 512L * 1024L && nextResp.code == 200) {
                            // Server ignored Range and restarted from byte 0 far into the file; abort instead of downloading megabytes
                            nextResp.close()
                            break
                        }
                        val nextStream = nextResp.body?.byteStream()
                        if (nextStream == null) {
                            nextResp.close()
                            break
                        }
                        if (skipBytes > 0L && !skipExactBytes(nextStream, skipBytes, seq = mySeq)) {
                            nextResp.close()
                            break
                        }

                        currentResp = nextResp
                        currentBodyStream = nextStream
                        currentSegmentOpenedAtMs = System.currentTimeMillis()
                    }
                    runCatching { output.flush() }
                } finally {
                    runCatching { currentResp?.close() }
                }
            }
        } catch (_: IOException) {
            // Normal on seek cancel or player close
        } catch (t: Throwable) {
            Log.w(tag, "VodStreamProxy request error: ${t.message}")
        } finally {
            if (requestSeq.get() == mySeq) {
                activeUpstreamCall.set(null)
            }
        }
    }

    private fun skipExactBytes(stream: java.io.InputStream, bytesToSkip: Long, seq: Long): Boolean {
        var remaining = bytesToSkip
        val scratch = ByteArray(16 * 1024)
        while (remaining > 0L && !closed.get() && requestSeq.get() == seq) {
            val chunk = minOf(remaining, scratch.size.toLong()).toInt()
            val n = try {
                stream.read(scratch, 0, chunk)
            } catch (_: IOException) {
                return false
            }
            if (n <= 0) return false
            remaining -= n
        }
        return remaining == 0L
    }

    private fun openUpstreamWithRecovery(
        method: String,
        rangeHeader: String?,
        seq: Long
    ): Response? {
        var attempt = 0
        val maxAttempts = 5
        var lastResponse: Response? = null

        while (attempt < maxAttempts && !closed.get() && requestSeq.get() == seq) {
            attempt++
            val targetUrl = resolvedUpstreamUrl ?: initialUpstreamUrl
            val headers = VodExoPlayerEngine.buildEffectiveVodHeaders(
                rawHeaders = baseHeaders,
                useOriginalHeaders = useOriginalHeadersMode
            )

            val resp = try {
                executeFollowingRedirectsOnce(
                    startUrl = targetUrl,
                    method = method,
                    headers = headers,
                    rangeHeader = rangeHeader,
                    isUsingCachedFinalUrl = (resolvedUpstreamUrl != null),
                    seq = seq
                )
            } catch (io: IOException) {
                if (closed.get() || requestSeq.get() != seq) return null
                Log.w(tag, "VodStreamProxy IO on attempt #$attempt ($targetUrl): ${io.message}")
                if (resolvedUpstreamUrl != null) {
                    resolvedUpstreamUrl = null
                    pool.evictAll()
                    if (tryRefreshSourceLocked(force = false)) continue
                } else {
                    pool.evictAll()
                    if (tryRefreshSourceLocked(force = false)) continue
                }
                if (attempt < maxAttempts) {
                    pool.evictAll()
                    runCatching { Thread.sleep(150L * attempt) }
                    continue
                }
                return null
            } ?: return null

            val code = resp.code
            if (code in 200..299 || code == 416) {
                lastResponse?.close()
                refreshAttempts = 0
                return resp
            }

            if (isRecoverableVodHttpStatus(code)) {
                Log.w(tag, "VodStreamProxy received HTTP $code on attempt #$attempt (origHeaders=$useOriginalHeadersMode, cachedUrl=${resolvedUpstreamUrl != null})")
                lastResponse?.close()
                lastResponse = resp
                pool.evictAll()

                val isTokenExpiryCode = (code == 462 || code == 401 || code == 410 || code == 403)
                if (isTokenExpiryCode && onRefreshSource != null) {
                    // Token expired on play/*.php or edge CDN: refresh play_token / create_link FIRST!
                    val didRefresh = tryRefreshSourceLocked(force = false)
                    if (didRefresh) {
                        resp.close()
                        lastResponse = null
                        runCatching { Thread.sleep(120L) }
                        continue
                    }
                }

                // Fallback header profile toggle if portal headers differ and refresh either wasn't needed or failed
                if (!headerFallbackTried && VodExoPlayerEngine.hasPortalSpecificHeaders(baseHeaders)) {
                    headerFallbackTried = true
                    useOriginalHeadersMode = !useOriginalHeadersMode
                    resp.close()
                    lastResponse = null
                    runCatching { Thread.sleep(100L) }
                    continue
                }

                // General refresh fallback for other recoverable codes (404/456/458/461)
                if (!isTokenExpiryCode && onRefreshSource != null) {
                    val didRefresh = tryRefreshSourceLocked(force = false)
                    if (didRefresh) {
                        resp.close()
                        lastResponse = null
                        runCatching { Thread.sleep(150L) }
                        continue
                    }
                }

                // Final fallback: drop cached CDN URL and retry initial upstream URL once
                if (resolvedUpstreamUrl != null && attempt < maxAttempts) {
                    resolvedUpstreamUrl = null
                    resp.close()
                    lastResponse = null
                    runCatching { Thread.sleep(150L) }
                    continue
                }
                return resp
            }

            lastResponse?.close()
            return resp
        }
        return lastResponse
    }

    private fun tryRefreshSourceLocked(force: Boolean): Boolean {
        val refresher = onRefreshSource ?: return false
        val beforeUrl = initialUpstreamUrl
        synchronized(refreshLock) {
            if (closed.get()) return false
            // If another thread already refreshed initialUpstreamUrl while we waited, reuse it immediately
            if (!force && initialUpstreamUrl != beforeUrl) {
                resolvedUpstreamUrl = null
                return true
            }
            if (refreshAttempts >= MAX_CONSECUTIVE_REFRESH_FAILURES) return false
            refreshAttempts++
            val refreshed = runCatching { refresher.invoke() }.getOrNull() ?: return false
            val (freshUrl, freshHeaders) = refreshed
            if (freshUrl.isBlank()) return false
            synchronized(activeUpstreamLock) {
                initialUpstreamUrl = freshUrl
                resolvedUpstreamUrl = null
                if (freshHeaders.isNotEmpty()) {
                    baseHeaders = freshHeaders
                }
                headerFallbackTried = false
                sessionCookieJar.clear()
            }
            pool.evictAll()
            return true
        }
    }

    private fun executeFollowingRedirectsOnce(
        startUrl: String,
        method: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        isUsingCachedFinalUrl: Boolean,
        seq: Long
    ): Response? {
        var currentUrl = startUrl
        var hops = 0
        while (hops <= MAX_REDIRECT_HOPS && !closed.get() && requestSeq.get() == seq) {
            val httpUrl = currentUrl.toHttpUrlOrNull() ?: throw IOException("Invalid URL: $currentUrl")
            val isRedirectHop = hops > 0
            val rb = Request.Builder().url(httpUrl)
            if (method == "HEAD") rb.head() else rb.get()

            for ((k, v) in headers) {
                // On cross-host redirect to CDN, keep User-Agent & Accept; skip portal Cookie/Referer/Authorization
                if (isRedirectHop && !sameHost(startUrl, currentUrl)) {
                    if (k.equals("Cookie", ignoreCase = true) ||
                        k.equals("Authorization", ignoreCase = true) ||
                        k.equals("Referer", ignoreCase = true)
                    ) {
                        continue
                    }
                }
                rb.header(k, v)
            }
            if (!rangeHeader.isNullOrBlank()) {
                rb.header("Range", rangeHeader)
            }
            val isPlayPhp = com.example.data.stalker.StalkerPortalClient.isPlayPhpEndpoint(currentUrl) ||
                currentUrl.contains("play/", ignoreCase = true)
            // Force close on initial play.php resolution so portal never holds open a duplicate slot;
            // send keep-alive + no-cache on media CDN requests so playback stays hot.
            if (!isUsingCachedFinalUrl && !isRedirectHop && isPlayPhp) {
                rb.header("Connection", "close")
            } else {
                rb.header("Connection", "keep-alive")
                rb.header("Cache-Control", "no-cache")
                rb.header("Pragma", "no-cache")
            }

            val call = client.newCall(rb.build())
            activeUpstreamCall.set(call)
            val resp = call.execute()
            if (resp.code in REDIRECT_CODES) {
                val location = resp.header("Location")?.trim()
                val nextUrl = if (!location.isNullOrEmpty()) {
                    httpUrl.resolve(location)?.toString()
                } else null
                resp.close()
                if (nextUrl.isNullOrBlank()) {
                    throw IOException("Redirect without Location from $currentUrl")
                }
                currentUrl = nextUrl
                hops++
                continue
            }

            if (resp.code in 200..299) {
                // Cache the final resolved CDN URL when redirected (or non-play.php) so future seeks NEVER re-hit play_token!
                // Never cache a raw /play/*.php endpoint as "resolved" when no redirect happened (hops == 0).
                if (isRedirectHop || !com.example.data.stalker.StalkerPortalClient.isPlayPhpEndpoint(currentUrl)) {
                    resolvedUpstreamUrl = currentUrl
                }
            }
            return resp
        }
        throw IOException("Too many redirects for $startUrl")
    }

    private fun readHttpRequestHead(input: BufferedInputStream): List<String>? {
        val lines = ArrayList<String>(12)
        val lineBuf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) {
                val line = lineBuf.toString("ISO-8859-1").trimEnd('\r')
                lineBuf.reset()
                if (line.isEmpty()) break
                lines.add(line)
                if (lines.size > 64) break
            } else {
                lineBuf.write(b)
                if (lineBuf.size() > 8192) break
            }
        }
        return if (lines.isEmpty()) null else lines
    }

    private fun writeSimpleError(out: OutputStream, code: Int, reason: String) {
        runCatching {
            val body = "$code $reason\n".toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: text/plain\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()
        }
    }

    private fun sameHost(a: String, b: String): Boolean {
        val ha = a.toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return false
        val hb = b.toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return false
        return ha == hb
    }

    private fun inferExtensionHint(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            clean.endsWith(".m3u8") || url.lowercase(Locale.US).contains("extension=m3u8") -> ".m3u8"
            clean.endsWith(".mpd") -> ".mpd"
            clean.endsWith(".mkv") -> ".mkv"
            clean.endsWith(".avi") -> ".avi"
            clean.endsWith(".ts") -> ".ts"
            clean.endsWith(".webm") -> ".webm"
            else -> ".mp4"
        }
    }

    private fun statusReason(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        410 -> "Gone"
        416 -> "Range Not Satisfiable"
        456 -> "Client Limit"
        458 -> "Access Denied"
        461 -> "Not Found"
        462 -> "Token Rejected"
        else -> "Error"
    }

    companion object {
        private const val MAX_REDIRECT_HOPS = 6
        private const val MAX_CONSECUTIVE_REFRESH_FAILURES = 6
        private const val MAX_SEAMLESS_CONTINUATIONS = 64
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        internal fun parseByteRangeHeader(rangeHeader: String?): Pair<Long, Long?>? {
            if (rangeHeader.isNullOrBlank()) return null
            val trimmed = rangeHeader.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            if (spec.isEmpty() || spec.startsWith('-')) return null
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
            val endPart = spec.substring(dash + 1).trim()
            val end = if (endPart.isEmpty()) null else endPart.toLongOrNull() ?: return null
            if (start < 0L || (end != null && end < start)) return null
            return start to end
        }

        internal fun parseContentRangeHeader(contentRangeHeader: String?): Triple<Long, Long, Long?>? {
            if (contentRangeHeader.isNullOrBlank()) return null
            val trimmed = contentRangeHeader.trim()
            if (!trimmed.startsWith("bytes ", ignoreCase = true)) return null
            val spec = trimmed.substring(6).trim()
            val slash = spec.indexOf('/')
            val rangePart = if (slash >= 0) spec.substring(0, slash).trim() else spec
            val totalPart = if (slash >= 0) spec.substring(slash + 1).trim() else ""
            val dash = rangePart.indexOf('-')
            if (dash < 0) return null
            val start = rangePart.substring(0, dash).trim().toLongOrNull() ?: return null
            val end = rangePart.substring(dash + 1).trim().toLongOrNull() ?: return null
            val total = totalPart.toLongOrNull()
            return Triple(start, end, total)
        }

        internal fun isRecoverableVodHttpStatus(code: Int): Boolean =
            code == 401 || code == 403 || code == 404 || code == 410 ||
                code == 456 || code == 458 || code == 461 || code == 462
    }
}
