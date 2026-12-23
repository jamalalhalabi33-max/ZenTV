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
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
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
                clientSock.soTimeout = 30_000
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

                val response = openUpstreamWithRecovery(
                    method = method,
                    rangeHeader = rangeHeader,
                    seq = mySeq
                )
                if (response == null) {
                    if (!closed.get() && requestSeq.get() == mySeq) {
                        writeSimpleError(output, 502, "Bad Gateway")
                    }
                    return
                }

                response.use { resp ->
                    val code = resp.code
                    val msg = resp.message.ifBlank { statusReason(code) }
                    val ctype = resp.header("Content-Type")?.takeIf { it.isNotBlank() } ?: lastContentType
                    if (code in 200..299) {
                        lastContentType = ctype
                        val total = VodExoPlayerEngine.parseTotalContentLength(
                            contentRangeHeader = resp.header("Content-Range"),
                            contentLengthHeader = resp.header("Content-Length"),
                            statusCode = code
                        )
                        if (total > 0L) lastTotalLength = total
                    }

                    val headerBuf = StringBuilder(256)
                    headerBuf.append("HTTP/1.1 ").append(code).append(' ').append(msg).append("\r\n")
                    headerBuf.append("Content-Type: ").append(ctype).append("\r\n")
                    resp.header("Content-Length")?.let {
                        headerBuf.append("Content-Length: ").append(it).append("\r\n")
                    }
                    resp.header("Content-Range")?.let {
                        headerBuf.append("Content-Range: ").append(it).append("\r\n")
                    }
                    val acceptRanges = resp.header("Accept-Ranges")
                    if (!acceptRanges.isNullOrBlank()) {
                        headerBuf.append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
                    } else if (code == 206 || lastTotalLength > 0L) {
                        headerBuf.append("Accept-Ranges: bytes\r\n")
                    }
                    headerBuf.append("Connection: close\r\n\r\n")
                    output.write(headerBuf.toString().toByteArray(Charsets.ISO_8859_1))
                    output.flush()

                    if (method != "HEAD" && code in 200..299) {
                        val bodyStream = resp.body?.byteStream() ?: return
                        val fastBuf = ByteArray(16 * 1024)
                        val bulkBuf = ByteArray(64 * 1024)
                        var streamedBytes = 0L
                        while (!closed.get() && requestSeq.get() == mySeq) {
                            // Flush smaller 16KB chunks for the first 128KB so ExoPlayer's extractor
                            // starts decoding keyframes immediately after a 40-50min forward seek.
                            val inFastStart = streamedBytes < 128 * 1024
                            val buf = if (inFastStart) fastBuf else bulkBuf
                            val read = bodyStream.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            if (inFastStart) {
                                output.flush()
                            }
                            streamedBytes += read
                            if (streamedBytes >= 64 * 1024 && lastHealthyBytesAtMs == 0L) {
                                lastHealthyBytesAtMs = System.currentTimeMillis()
                            }
                        }
                        output.flush()
                    }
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

    private fun openUpstreamWithRecovery(
        method: String,
        rangeHeader: String?,
        seq: Long
    ): Response? {
        var attempt = 0
        val maxAttempts = 4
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
                // If cached CDN URL died with IO error, retry initial URL or refresh source
                if (resolvedUpstreamUrl != null) {
                    resolvedUpstreamUrl = null
                    pool.evictAll()
                    if (tryRefreshSourceLocked()) continue
                }
                if (attempt < maxAttempts) {
                    pool.evictAll()
                    runCatching { Thread.sleep(200L * attempt) }
                    continue
                }
                return null
            } ?: return null

            val code = resp.code
            if (code in 200..299 || code == 416) {
                lastResponse?.close()
                return resp
            }

            if (isRecoverableVodHttpStatus(code)) {
                Log.w(tag, "VodStreamProxy received HTTP $code on attempt #$attempt (origHeaders=$useOriginalHeadersMode, cachedUrl=${resolvedUpstreamUrl != null})")
                lastResponse?.close()
                lastResponse = resp
                pool.evictAll()

                // 1) Try alternate header profile once if portal headers differ
                if (!headerFallbackTried && VodExoPlayerEngine.hasPortalSpecificHeaders(baseHeaders)) {
                    headerFallbackTried = true
                    useOriginalHeadersMode = !useOriginalHeadersMode
                    resp.close()
                    lastResponse = null
                    runCatching { Thread.sleep(120L) }
                    continue
                }

                // 2) If a cached final CDN URL expired (401/403/404/410/462), drop it & refresh create_link
                val didRefresh = tryRefreshSourceLocked()
                if (didRefresh) {
                    resp.close()
                    lastResponse = null
                    runCatching { Thread.sleep(180L) }
                    continue
                }

                // 3) If refresh isn't available and we were using a stale cached URL, try initial URL once
                if (resolvedUpstreamUrl != null && attempt < maxAttempts) {
                    resolvedUpstreamUrl = null
                    resp.close()
                    lastResponse = null
                    runCatching { Thread.sleep(180L) }
                    continue
                }
                return resp
            }

            lastResponse?.close()
            return resp
        }
        return lastResponse
    }

    private fun tryRefreshSourceLocked(): Boolean {
        val refresher = onRefreshSource ?: return false
        val now = System.currentTimeMillis()
        if (lastHealthyBytesAtMs > 0L && now - lastHealthyBytesAtMs >= 15_000L) {
            refreshAttempts = 0
        }
        if (refreshAttempts >= MAX_PROXY_REFRESH_ATTEMPTS) return false
        refreshAttempts++
        lastHealthyBytesAtMs = 0L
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
            // Force close on initial play.php resolution so portal never holds open a duplicate slot
            if (!isUsingCachedFinalUrl && !isRedirectHop && currentUrl.contains("play/", ignoreCase = true)) {
                rb.header("Connection", "close")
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
                // Cache the final resolved CDN URL so future seeks/reconnects NEVER re-hit play/movie.php!
                resolvedUpstreamUrl = currentUrl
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
            val head = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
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
        private const val MAX_PROXY_REFRESH_ATTEMPTS = 4
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        internal fun isRecoverableVodHttpStatus(code: Int): Boolean =
            code == 401 || code == 403 || code == 404 || code == 410 ||
                code == 456 || code == 458 || code == 461 || code == 462
    }
}
