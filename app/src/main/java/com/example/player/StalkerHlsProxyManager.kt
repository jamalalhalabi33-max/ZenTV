package com.example.player

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerPlaybackContext
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.data.stalker.StbDeviceProfile
import com.stalkerhek.tv.engine.RustEngineBridge
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the local continuous HLS proxy for Stalker Live TV streams.
 *
 * Uses the Rust `libstalkerhek_engine.so` (Stalkerhek Tokio/Axum/Rustls native core)
 * whenever available on Android ABIs (armeabi-v7a, arm64-v8a, x86_64, x86), and provides a
 * compact pure-Kotlin localhost HTTP HLS proxy + MPEG-TS->HLS segmenter fallback for
 * JVM unit tests and non-NDK local builds.
 */
object StalkerHlsProxyManager {
    private const val TAG = "StalkerHlsProxy"

    data class ProxiedStream(
        val sessionId: String,
        val proxyUrl: String,
        val upstreamUrl: String,
        val usingNativeRust: Boolean
    )

    @Volatile
    private var nativeInitialized = false

    @Volatile
    private var activeSessionId: String? = null

    private val kotlinFallbackServer by lazy { LocalFallbackHlsServer() }

    fun ensureInitialized(context: Context) {
        if (RustEngineBridge.isNativeLoaded && !nativeInitialized) {
            synchronized(this) {
                if (!nativeInitialized) {
                    val dataDir = java.io.File(context.filesDir, "stalkerhek").apply { mkdirs() }.absolutePath
                    val res = RustEngineBridge.safeInit(dataDir)
                    if (res != null) {
                        nativeInitialized = true
                    }
                }
            }
        }
    }

    private val LOCAL_PROXY_PATH_REGEX =
        Regex("^/live/[^/]+/(index\\.m3u8|sub\\.m3u8|seg/\\d+\\.ts|res)$")

    fun isLocalProxyUri(uri: Uri?): Boolean {
        if (uri == null) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host != "127.0.0.1" && host != "localhost") return false
        val path = uri.path.orEmpty()
        val port = uri.port
        val kotlinPort = kotlinFallbackServer.currentPort()
        if (port > 0 && kotlinPort > 0 && port == kotlinPort && path.startsWith("/live/")) {
            return true
        }
        return LOCAL_PROXY_PATH_REGEX.matches(path)
    }

    fun prepareLiveStream(
        context: Context,
        portal: StalkerPortal,
        item: StalkerMediaItem,
        resolvedUrl: String,
        headers: Map<String, String>
    ): ProxiedStream? {
        val ctx = StalkerPlaybackContext.from(
            portal = portal,
            item = item,
            watchdogTimeoutSec = StalkerPortalClient.getWatchdogTimeoutSec(portal.id),
            upstreamUrl = resolvedUrl
        )
        return prepareLiveStream(context, ctx, resolvedUrl, headers)
    }

    fun prepareLiveStream(
        context: Context,
        playbackCtx: StalkerPlaybackContext,
        resolvedUrl: String,
        headers: Map<String, String>
    ): ProxiedStream? {
        val cleanUrl = resolvedUrl.trim()
        if (cleanUrl.isEmpty()) return null
        if (isLocalProxyUri(Uri.parse(cleanUrl))) {
            return ProxiedStream(
                sessionId = playbackCtx.proxySessionId ?: "existing",
                proxyUrl = cleanUrl,
                upstreamUrl = playbackCtx.upstreamUrl ?: cleanUrl,
                usingNativeRust = RustEngineBridge.isNativeLoaded
            )
        }

        val appCtx = context.applicationContext
        ensureInitialized(appCtx)

        val prev = activeSessionId
        val nextSessionId = "ch_${System.currentTimeMillis().toString(36)}"

        // Try native Rust Stalkerhek engine first
        if (RustEngineBridge.isNativeLoaded) {
            val cfgJson = buildConfigJson(nextSessionId, playbackCtx, cleanUrl, headers)
            val rawResp = RustEngineBridge.safeRegisterLiveStream(cfgJson)
            if (!rawResp.isNullOrBlank()) {
                try {
                    val json = JSONObject(rawResp)
                    if (json.optBoolean("ok", false)) {
                        val sid = json.optString("sessionId", nextSessionId)
                        val pUrl = json.optString("proxyUrl", "")
                        if (pUrl.isNotBlank()) {
                            if (prev != null && prev != sid) {
                                stopSession(prev)
                            }
                            activeSessionId = sid
                            return ProxiedStream(
                                sessionId = sid,
                                proxyUrl = pUrl,
                                upstreamUrl = cleanUrl,
                                usingNativeRust = true
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed parsing native register response: ${e.message}")
                }
            }
        }

        // Fallback to pure-Kotlin localhost HLS proxy server (always works on JVM / non-NDK builds)
        val pUrl = kotlinFallbackServer.registerSession(
            sessionId = nextSessionId,
            playbackCtx = playbackCtx,
            resolvedUrl = cleanUrl,
            headers = headers
        ) ?: return null

        if (prev != null && prev != nextSessionId) {
            stopSession(prev)
        }
        activeSessionId = nextSessionId
        return ProxiedStream(
            sessionId = nextSessionId,
            proxyUrl = pUrl,
            upstreamUrl = cleanUrl,
            usingNativeRust = false
        )
    }

    fun updateLiveStream(
        context: Context,
        sessionId: String?,
        freshUrl: String,
        token: String?,
        headers: Map<String, String>
    ): String? {
        val cleanUrl = freshUrl.trim()
        if (cleanUrl.isEmpty()) return null
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: activeSessionId ?: return null

        ensureInitialized(context.applicationContext)

        if (RustEngineBridge.isNativeLoaded) {
            val payload = JSONObject().apply {
                put("resolvedUrl", cleanUrl)
                if (!token.isNullOrBlank()) put("token", token)
                if (headers.isNotEmpty()) {
                    val hdrObj = JSONObject()
                    headers.forEach { (k, v) -> hdrObj.put(k, v) }
                    put("headers", hdrObj)
                }
            }.toString()
            val raw = RustEngineBridge.safeUpdateLiveStream(sid, payload)
            val statusRaw = RustEngineBridge.nativeGetLiveProxyStatus()
            try {
                val upOk = !raw.isNullOrBlank() && JSONObject(raw).optBoolean("ok", false)
                val port = JSONObject(statusRaw).optInt("port", 0)
                if (upOk && port > 0) {
                    return "http://127.0.0.1:$port/live/$sid/index.m3u8"
                }
            } catch (_: Exception) {
            }
        }

        return kotlinFallbackServer.updateSessionTarget(sid, cleanUrl, token, headers)
    }

    fun restartLiveStreamUpstream(context: Context, sessionId: String? = null): Boolean {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: activeSessionId ?: return false
        ensureInitialized(context.applicationContext)
        var ok = false
        if (RustEngineBridge.isNativeLoaded) {
            val raw = RustEngineBridge.safeUpdateLiveStream(sid, """{"forceReset":true}""")
            ok = runCatching { !raw.isNullOrBlank() && JSONObject(raw).optBoolean("ok", false) }
                .getOrDefault(false)
        }
        if (kotlinFallbackServer.forceRestartUpstream(sid)) {
            ok = true
        }
        return ok
    }

    fun extractSessionIdFromUri(uri: Uri?): String? {
        if (uri == null) return null
        val path = uri.path.orEmpty()
        if (!path.startsWith("/live/")) return null
        val sid = path.removePrefix("/live/").substringBefore('/')
        return sid.takeIf { it.isNotBlank() }
    }

    fun stopSession(sessionId: String?) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        if (activeSessionId == sid) {
            activeSessionId = null
        }
        if (RustEngineBridge.isNativeLoaded) {
            RustEngineBridge.safeStopLiveStream(sid)
        }
        kotlinFallbackServer.stopSession(sid)
    }

    fun stopAllSessions() {
        activeSessionId = null
        RustEngineBridge.safeShutdown()
        kotlinFallbackServer.stopAll()
    }

    private fun buildConfigJson(
        sessionId: String,
        ctx: StalkerPlaybackContext,
        resolvedUrl: String,
        headers: Map<String, String>
    ): String {
        val profile = StbDeviceProfile.resolve(ctx.stbModel)
        val hdrObj = JSONObject()
        headers.forEach { (k, v) -> hdrObj.put(k, v) }
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("resolvedUrl", resolvedUrl)
            put("cmd", ctx.cmd)
            put("streamId", ctx.streamId)
            put("portalUrl", ctx.portalUrl)
            put("endpointUrl", ctx.endpointUrl ?: "")
            put("mac", ctx.macAddress)
            put("serialNumber", ctx.serialNumber)
            put("deviceId", ctx.deviceId)
            put("deviceId2", ctx.deviceId)
            put("signature", ctx.deviceId)
            put("token", ctx.lastToken ?: "")
            put("stbModel", profile.model)
            put("timezone", TimeZone.getDefault().id.ifBlank { "UTC" })
            put("userAgent", headers["User-Agent"] ?: profile.userAgent)
            put("xUserAgent", headers["X-User-Agent"] ?: profile.xUserAgent)
            put("headers", hdrObj)
            put("preferEuDns", false)
        }.toString()
    }

    // -------------------------------------------------------------------------
    // Pure-Kotlin Localhost HLS Proxy & Live MPEG-TS -> HLS Segmenter Fallback
    // -------------------------------------------------------------------------
    internal class LocalFallbackHlsServer {
        private enum class Mode { UNKNOWN, UPSTREAM_HLS, RAW_TS }

        private data class TsSegment(
            val seq: Int,
            val durationSec: Float,
            val discontinuity: Boolean,
            val data: ByteArray
        )

        private class SessionState(
            val id: String,
            var playbackCtx: StalkerPlaybackContext,
            @Volatile var currentUrl: String,
            @Volatile var headers: Map<String, String>
        ) {
            @Volatile var mode: Mode = Mode.UNKNOWN
            @Volatile var stopped: Boolean = false
            @Volatile var lastAccessMs: Long = System.currentTimeMillis()
            @Volatile var pumpRunning: Boolean = false
            val upstreamGeneration = AtomicInteger(0)
            val activePumpCall = AtomicReference<Call?>(null)
            val ringLock = Any()
            val segments = ArrayDeque<TsSegment>()
            var nextSeq = 0
            var seqOffset = 0
            var lastEmittedSeq = 0
            var injectDiscontinuityOnce = false
            var lastValidPlaylist: String? = null
            var staleReplayCount = 0
            var initialProbedPlaylist: Pair<String, String>? = null
            val refreshLock = Any()
            val portalClient = StalkerPortalClient()

            fun touch() {
                lastAccessMs = System.currentTimeMillis()
            }

            fun cancelActiveUpstreamCall() {
                activePumpCall.getAndSet(null)?.let { call ->
                    runCatching { call.cancel() }
                }
            }
        }

        private val sessions = ConcurrentHashMap<String, SessionState>()
        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "ZenHlsProxyWorker").apply { isDaemon = true }
        }
        private var serverSocket: ServerSocket? = null
        @Volatile
        private var boundPort: Int = 0
        private val serverLock = Any()

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(7, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS)
                .writeTimeout(7, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectionPool(ConnectionPool(4, 20, TimeUnit.SECONDS))
                .build()
        }

        fun currentPort(): Int = boundPort

        fun ensureStarted(): Int {
            val existing = boundPort
            if (existing > 0 && serverSocket?.isClosed == false) return existing
            synchronized(serverLock) {
                val again = boundPort
                if (again > 0 && serverSocket?.isClosed == false) return again
                val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                boundPort = ss.localPort
                val acceptThread = Thread({
                    while (!ss.isClosed) {
                        try {
                            val client = ss.accept()
                            executor.execute { handleClientSocket(client) }
                        } catch (_: Throwable) {
                            if (ss.isClosed) break
                        }
                    }
                }, "ZenHlsProxyAccept")
                acceptThread.isDaemon = true
                acceptThread.start()
                return boundPort
            }
        }

        fun registerSession(
            sessionId: String,
            playbackCtx: StalkerPlaybackContext,
            resolvedUrl: String,
            headers: Map<String, String>
        ): String? {
            val port = runCatching { ensureStarted() }.getOrNull() ?: return null
            if (sessions.size >= 4) {
                val now = System.currentTimeMillis()
                sessions.entries.removeIf { (k, s) ->
                    k != sessionId && (s.stopped || now - s.lastAccessMs > 120_000L).also { remove ->
                        if (remove) {
                            s.stopped = true
                            s.cancelActiveUpstreamCall()
                        }
                    }
                }
            }
            val session = SessionState(
                id = sessionId,
                playbackCtx = playbackCtx,
                currentUrl = resolvedUrl,
                headers = headers
            )
            sessions.put(sessionId, session)?.let { old ->
                old.stopped = true
                old.cancelActiveUpstreamCall()
            }
            return "http://127.0.0.1:$port/live/$sessionId/index.m3u8"
        }

        fun updateSessionTarget(
            sessionId: String,
            newUrl: String,
            newToken: String?,
            newHeaders: Map<String, String>
        ): String? {
            val sess = sessions[sessionId] ?: return null
            sess.touch()
            sess.currentUrl = newUrl
            if (!newToken.isNullOrBlank()) {
                sess.playbackCtx = sess.playbackCtx.copy(lastToken = newToken)
            }
            if (newHeaders.isNotEmpty()) {
                sess.headers = newHeaders
            }
            resetSessionUpstreamState(sess)
            val port = boundPort
            return if (port > 0) "http://127.0.0.1:$port/live/$sessionId/index.m3u8" else null
        }

        fun forceRestartUpstream(sessionId: String): Boolean {
            val sess = sessions[sessionId] ?: return false
            sess.touch()
            resetSessionUpstreamState(sess)
            return true
        }

        private fun resetSessionUpstreamState(sess: SessionState) {
            sess.upstreamGeneration.incrementAndGet()
            sess.cancelActiveUpstreamCall()
            sess.mode = Mode.UNKNOWN
            synchronized(sess.ringLock) {
                sess.injectDiscontinuityOnce = true
                sess.initialProbedPlaylist = null
                sess.lastValidPlaylist = null
                sess.staleReplayCount = 0
                sess.segments.clear()
            }
        }

        fun stopSession(sessionId: String) {
            sessions.remove(sessionId)?.let {
                it.stopped = true
                it.cancelActiveUpstreamCall()
            }
        }

        fun stopAll() {
            sessions.values.forEach {
                it.stopped = true
                it.cancelActiveUpstreamCall()
            }
            sessions.clear()
            synchronized(serverLock) {
                runCatching { serverSocket?.close() }
                serverSocket = null
                boundPort = 0
            }
        }

        private fun handleClientSocket(socket: Socket) {
            socket.use { sock ->
                runCatching { sock.soTimeout = 15_000 }
                val input = BufferedInputStream(sock.getInputStream())
                val reqLine = readAsciiLine(input) ?: return
                var hostHeader = "127.0.0.1:$boundPort"
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Host:", ignoreCase = true)) {
                        val h = line.substringAfter(':').trim()
                        if (h.isNotEmpty()) hostHeader = h
                    }
                }
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val rawTarget = parts[1]
                val pathOnly = rawTarget.substringBefore('?')
                val query = rawTarget.substringAfter('?', "")
                val out = sock.getOutputStream()

                if (pathOnly == "/health") {
                    writeResponse(out, 200, "application/json", """{"ok":true,"port":$boundPort,"fallback":true}""".toByteArray())
                    return
                }

                if (!pathOnly.startsWith("/live/")) {
                    writeSimpleStatus(out, 404)
                    return
                }
                val rest = pathOnly.removePrefix("/live/")
                val slashIdx = rest.indexOf('/')
                if (slashIdx <= 0) {
                    writeSimpleStatus(out, 404)
                    return
                }
                val sid = rest.substring(0, slashIdx)
                val subPath = rest.substring(slashIdx + 1)
                val sess = sessions[sid]
                if (sess == null || sess.stopped) {
                    writeSimpleStatus(out, 404)
                    return
                }
                sess.touch()

                when {
                    subPath == "index.m3u8" -> handleIndexPlaylist(sess, hostHeader, out)
                    subPath == "sub.m3u8" -> handleSubPlaylist(sess, query, hostHeader, out)
                    subPath.startsWith("seg/") && subPath.endsWith(".ts") -> {
                        val seq = subPath.removePrefix("seg/").removeSuffix(".ts").toIntOrNull()
                        if (seq == null) {
                            writeSimpleStatus(out, 400)
                        } else {
                            handleSegmentFetch(sess, seq, out)
                        }
                    }
                    subPath == "res" -> handleResourceProxy(sess, query, out)
                    else -> writeSimpleStatus(out, 404)
                }
            }
        }

        private fun handleIndexPlaylist(sess: SessionState, host: String, out: OutputStream) {
            if (sess.mode == Mode.UNKNOWN) {
                probeSession(sess)
            }
            when (sess.mode) {
                Mode.RAW_TS -> serveTsPlaylist(sess, host, out)
                Mode.UPSTREAM_HLS -> serveUpstreamPlaylist(sess, null, host, out)
                Mode.UNKNOWN -> {
                    refreshStalkerUpstream(sess, forceRefresh = true)
                    probeSession(sess)
                    when (sess.mode) {
                        Mode.RAW_TS -> serveTsPlaylist(sess, host, out)
                        Mode.UPSTREAM_HLS -> serveUpstreamPlaylist(sess, null, host, out)
                        Mode.UNKNOWN -> writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                    }
                }
            }
        }

        private fun handleSubPlaylist(sess: SessionState, query: String, host: String, out: OutputStream) {
            val encoded = extractQueryParam(query, "u") ?: return writeSimpleStatus(out, 400)
            val targetUrl = decodeBase64Url(encoded) ?: return writeSimpleStatus(out, 400)
            serveUpstreamPlaylist(sess, targetUrl, host, out)
        }

        private fun handleSegmentFetch(sess: SessionState, seq: Int, out: OutputStream) {
            sess.touch()
            val data = synchronized(sess.ringLock) {
                sess.segments.firstOrNull { it.seq == seq }?.data
            }
            if (data == null) {
                writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                return
            }
            writeResponse(out, 200, "video/mp2t", data)
        }

        private fun handleResourceProxy(sess: SessionState, query: String, out: OutputStream) {
            val encoded = extractQueryParam(query, "u") ?: return writeSimpleStatus(out, 400)
            val targetUrl = decodeBase64Url(encoded) ?: return writeSimpleStatus(out, 400)
            for (attempt in 0..1) {
                val opened = runCatching { openUpstreamWithRedirects(sess, targetUrl) }.getOrNull()
                if (opened == null) {
                    if (attempt == 0) Thread.sleep(100)
                    continue
                }
                val (resp, _) = opened
                resp.use { r ->
                    if (!r.isSuccessful) {
                        if (r.code in setOf(401, 403, 410, 458)) {
                            executor.execute { refreshStalkerUpstream(sess, forceRefresh = true) }
                            writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                            return
                        }
                        if (attempt == 0 && r.code >= 500) {
                            Thread.sleep(100)
                            return@use
                        }
                        writeSimpleStatus(out, r.code)
                        return
                    }
                    val ct = r.header("Content-Type")?.takeIf { it.isNotBlank() } ?: "video/mp2t"
                    val bodyStream = r.body?.byteStream() ?: return writeSimpleStatus(out, 502)
                    val len = r.body?.contentLength() ?: -1L
                    val hdr = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: $ct\r\n")
                        append("Cache-Control: no-store\r\n")
                        append("Access-Control-Allow-Origin: *\r\n")
                        if (len >= 0) append("Content-Length: $len\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = bodyStream.read(buf)
                        if (read <= 0) break
                        sess.touch()
                        out.write(buf, 0, read)
                    }
                    out.flush()
                    return
                }
            }
            writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
        }

        private fun probeSession(sess: SessionState) {
            val url = sess.currentUrl
            if (url.isBlank()) return
            val opened = runCatching { openUpstreamWithRedirects(sess, url) }.getOrNull() ?: return
            val (resp, finalUrl) = opened
            resp.use { r ->
                if (!r.isSuccessful) return
                val ct = r.header("Content-Type").orEmpty().lowercase(Locale.US)
                val body = r.body ?: return
                val stream = body.byteStream()
                val buf = ByteArray(512)
                val read = stream.read(buf)
                if (read <= 0) return
                val head = String(buf, 0, minOf(read, 64), Charsets.UTF_8).trimStart('\uFEFF').trimStart()
                val looksHls = head.startsWith("#EXTM3U") ||
                    ((ct.contains("mpegurl") || ct.contains("x-mpegurl")) && buf[0] != 0x47.toByte())
                sess.currentUrl = finalUrl
                if (looksHls) {
                    val full = ByteArrayOutputStream(8192)
                    full.write(buf, 0, read)
                    val tmp = ByteArray(8192)
                    while (full.size() < 2 * 1024 * 1024) {
                        val n = stream.read(tmp)
                        if (n <= 0) break
                        full.write(tmp, 0, n)
                    }
                    val fullText = String(full.toByteArray(), Charsets.UTF_8)
                    if (fullText.contains("#EXTM3U")) {
                        synchronized(sess.ringLock) {
                            sess.initialProbedPlaylist = fullText to finalUrl
                        }
                    }
                    sess.mode = Mode.UPSTREAM_HLS
                } else {
                    sess.mode = Mode.RAW_TS
                    ensureTsPumpStarted(sess)
                }
            }
        }

        private fun ensureTsPumpStarted(sess: SessionState) {
            synchronized(sess.ringLock) {
                if (sess.pumpRunning) return
                sess.pumpRunning = true
            }
            executor.execute {
                runTsPumpLoop(sess)
            }
        }

        private fun runTsPumpLoop(sess: SessionState) {
            val assembler = TsAssembler()
            var failures = 0
            val buf = ByteArray(16 * 1024)
            try {
                while (!sess.stopped &&
                    sess.mode == Mode.RAW_TS &&
                    System.currentTimeMillis() - sess.lastAccessMs <= 120_000L
                ) {
                    val myGen = sess.upstreamGeneration.get()
                    val opened = runCatching {
                        openUpstreamWithRedirects(sess, sess.currentUrl, trackAsPumpCall = true)
                    }.getOrNull()
                    if (sess.stopped || myGen != sess.upstreamGeneration.get() || sess.mode != Mode.RAW_TS) {
                        assembler.markDiscontinuity()
                        continue
                    }
                    if (opened == null) {
                        failures++
                        refreshStalkerUpstream(sess, forceRefresh = failures >= 2)
                        Thread.sleep((200L * failures.coerceAtMost(5)))
                        continue
                    }
                    val (resp, finalUrl) = opened
                    var switchedToHls = false
                    var bytesReadConn = 0L
                    resp.use { r ->
                        if (!r.isSuccessful) {
                            failures++
                            refreshStalkerUpstream(sess, r.code in setOf(401, 403, 410, 458) || failures >= 2)
                            Thread.sleep((200L * failures.coerceAtMost(5)))
                            return@use
                        }
                        val ct = r.header("Content-Type").orEmpty().lowercase(Locale.US)
                        if (ct.contains("mpegurl") || ct.contains("x-mpegurl")) {
                            sess.currentUrl = finalUrl
                            sess.mode = Mode.UPSTREAM_HLS
                            switchedToHls = true
                            return@use
                        }
                        failures = 0
                        val stream = r.body?.byteStream() ?: return@use
                        while (!sess.stopped &&
                            myGen == sess.upstreamGeneration.get() &&
                            sess.mode == Mode.RAW_TS &&
                            System.currentTimeMillis() - sess.lastAccessMs <= 120_000L
                        ) {
                            val n = try {
                                stream.read(buf)
                            } catch (_: Throwable) {
                                -1
                            }
                            if (n <= 0) break
                            if (myGen != sess.upstreamGeneration.get() || sess.stopped) break
                            if (bytesReadConn == 0L && n >= 7) {
                                val head = String(buf, 0, minOf(n, 32), Charsets.UTF_8).trimStart()
                                if (head.startsWith("#EXTM3U")) {
                                    sess.currentUrl = finalUrl
                                    sess.mode = Mode.UPSTREAM_HLS
                                    switchedToHls = true
                                    break
                                }
                            }
                            bytesReadConn += n
                            val ready = assembler.push(buf, n)
                            if (ready.isNotEmpty()) {
                                sess.touch()
                                synchronized(sess.ringLock) {
                                    val discOnce = sess.injectDiscontinuityOnce
                                    if (discOnce) sess.injectDiscontinuityOnce = false
                                    for (idx in ready.indices) {
                                        val seg = ready[idx]
                                        val seq = sess.nextSeq++
                                        val markDisc = seg.discontinuity || (idx == 0 && discOnce)
                                        sess.segments.addLast(
                                            if (markDisc == seg.discontinuity) seg.copy(seq = seq)
                                            else TsSegment(seq, seg.durationSec, true, seg.data)
                                        )
                                        while (sess.segments.size > 6) {
                                            sess.segments.removeFirst()
                                        }
                                    }
                                }
                            }
                        }
                    }

                    sess.activePumpCall.set(null)
                    if (myGen == sess.upstreamGeneration.get()) {
                        assembler.flushReady()?.let { flushed ->
                            synchronized(sess.ringLock) {
                                val seq = sess.nextSeq++
                                sess.segments.addLast(flushed.copy(seq = seq))
                                while (sess.segments.size > 6) {
                                    sess.segments.removeFirst()
                                }
                            }
                        }
                    }
                    assembler.markDiscontinuity()
                    if (switchedToHls || sess.stopped || sess.mode != Mode.RAW_TS) break
                    if (myGen != sess.upstreamGeneration.get()) {
                        failures = 0
                        continue
                    }
                    if (bytesReadConn < 32 * 1024) {
                        failures++
                    }
                    refreshStalkerUpstream(sess, forceRefresh = failures >= 2)
                    Thread.sleep(120L)
                }
            } finally {
                sess.activePumpCall.set(null)
                synchronized(sess.ringLock) {
                    sess.pumpRunning = false
                }
            }
        }

        private fun serveTsPlaylist(sess: SessionState, host: String, out: OutputStream) {
            ensureTsPumpStarted(sess)
            val deadline = System.currentTimeMillis() + 6_000L
            while (!sess.stopped) {
                if (sess.mode != Mode.RAW_TS) {
                    when (sess.mode) {
                        Mode.UPSTREAM_HLS -> {
                            serveUpstreamPlaylist(sess, null, host, out)
                            return
                        }
                        Mode.UNKNOWN -> {
                            writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                            return
                        }
                        Mode.RAW_TS -> {}
                    }
                }
                val snap = synchronized(sess.ringLock) { sess.segments.toList() }
                if (snap.isNotEmpty()) {
                    val firstSeq = snap[0].seq
                    val targetDur = snap.maxOf { kotlin.math.ceil(it.durationSec.toDouble()).toInt().coerceAtLeast(2) }.coerceAtLeast(3)
                    val m3u8 = buildString {
                        append("#EXTM3U\n")
                        append("#EXT-X-VERSION:3\n")
                        append("#EXT-X-ALLOW-CACHE:NO\n")
                        append("#EXT-X-TARGETDURATION:$targetDur\n")
                        append("#EXT-X-MEDIA-SEQUENCE:$firstSeq\n")
                        for (seg in snap) {
                            if (seg.discontinuity) {
                                append("#EXT-X-DISCONTINUITY\n")
                            }
                            append(String.format(Locale.US, "#EXTINF:%.3f,\n", seg.durationSec.coerceAtLeast(0.5f)))
                            append("http://$host/live/${sess.id}/seg/${seg.seq}.ts\n")
                        }
                    }
                    writeResponse(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", m3u8.toByteArray(Charsets.UTF_8))
                    return
                }
                if (System.currentTimeMillis() >= deadline) {
                    writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                    return
                }
                Thread.sleep(100)
            }
            writeSimpleStatus(out, 410)
        }

        private fun serveUpstreamPlaylist(
            sess: SessionState,
            explicitUrl: String?,
            host: String,
            out: OutputStream
        ) {
            if (explicitUrl == null) {
                val cachedProbe = synchronized(sess.ringLock) {
                    sess.initialProbedPlaylist.also { sess.initialProbedPlaylist = null }
                }
                if (cachedProbe != null) {
                    val (rawText, finalUrl) = cachedProbe
                    val rewritten = rewritePlaylistContinuous(sess, rawText, finalUrl, host)
                    writeResponse(
                        out,
                        200,
                        "application/vnd.apple.mpegurl; charset=utf-8",
                        rewritten.toByteArray(Charsets.UTF_8)
                    )
                    return
                }
            }
            var target = explicitUrl ?: sess.currentUrl
            for (attempt in 0..2) {
                if (sess.stopped) {
                    writeSimpleStatus(out, 410)
                    return
                }
                val opened = runCatching { openUpstreamWithRedirects(sess, target) }.getOrNull()
                if (opened == null) {
                    if (refreshStalkerUpstream(sess, attempt >= 1) && explicitUrl == null) {
                        target = sess.currentUrl
                    }
                    Thread.sleep(120)
                    continue
                }
                val (resp, finalUrl) = opened
                resp.use { r ->
                    if (r.isSuccessful) {
                        val bytes = runCatching { r.body?.bytes() }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val text = String(bytes, Charsets.UTF_8)
                            if (text.contains("#EXTM3U")) {
                                if (explicitUrl == null) {
                                    sess.currentUrl = finalUrl
                                }
                                val rewritten = if (explicitUrl == null) {
                                    rewritePlaylistContinuous(sess, text, finalUrl, host)
                                } else {
                                    rewritePlaylistRaw(text, finalUrl, sess.id, host, false, null)
                                }
                                writeResponse(
                                    out,
                                    200,
                                    "application/vnd.apple.mpegurl; charset=utf-8",
                                    rewritten.toByteArray(Charsets.UTF_8)
                                )
                                return
                            }
                            if (bytes[0] == 0x47.toByte()) {
                                sess.currentUrl = finalUrl
                                sess.mode = Mode.RAW_TS
                                serveTsPlaylist(sess, host, out)
                                return
                            }
                        }
                    }
                    if (r.code in setOf(401, 403, 404, 410, 458) || r.code >= 500) {
                        if (refreshStalkerUpstream(sess, r.code in setOf(401, 403, 458) || attempt >= 1) && explicitUrl == null) {
                            target = sess.currentUrl
                        }
                        Thread.sleep(120)
                    }
                }
            }
            // Cap cached stale fallback to at most 1 replay so ExoPlayer never hits PlaylistStuckException
            val cached = synchronized(sess.ringLock) {
                if (explicitUrl == null && sess.staleReplayCount == 0 && sess.lastValidPlaylist != null) {
                    sess.staleReplayCount = 1
                    sess.lastValidPlaylist
                } else {
                    sess.lastValidPlaylist = null
                    sess.staleReplayCount = 0
                    null
                }
            }
            if (cached != null) {
                writeResponse(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", cached.toByteArray(Charsets.UTF_8))
            } else {
                executor.execute {
                    if (!sess.stopped) {
                        refreshStalkerUpstream(sess, forceRefresh = true)
                    }
                }
                writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
            }
        }

        private fun rewritePlaylistContinuous(
            sess: SessionState,
            content: String,
            baseUrl: String,
            host: String
        ): String {
            if (content.contains("#EXT-X-STREAM-INF")) {
                return rewritePlaylistRaw(content, baseUrl, sess.id, host, false, null)
            }
            val upstreamSeq = content.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }
                ?.removePrefix("#EXT-X-MEDIA-SEQUENCE:")
                ?.trim()
                ?.toIntOrNull() ?: 0
            val (adjSeq, disc) = synchronized(sess.ringLock) {
                var eff = upstreamSeq + sess.seqOffset
                if (sess.lastEmittedSeq > 0 && eff < sess.lastEmittedSeq) {
                    val minNext = sess.lastEmittedSeq + 1
                    sess.seqOffset = minNext - upstreamSeq
                    eff = upstreamSeq + sess.seqOffset
                    sess.injectDiscontinuityOnce = true
                }
                val d = sess.injectDiscontinuityOnce
                sess.injectDiscontinuityOnce = false
                sess.lastEmittedSeq = eff
                sess.staleReplayCount = 0
                eff to d
            }
            val rewritten = rewritePlaylistRaw(content, baseUrl, sess.id, host, disc, adjSeq)
            synchronized(sess.ringLock) {
                sess.lastValidPlaylist = rewritten
            }
            return rewritten
        }

        private fun openUpstreamWithRedirects(
            sess: SessionState,
            startUrl: String,
            trackAsPumpCall: Boolean = false
        ): Pair<Response, String> {
            val ctx = sess.playbackCtx
            val portalHost = runCatching {
                URI(ctx.endpointUrl ?: ctx.portalUrl).host?.lowercase(Locale.US)
            }.getOrNull()
            val startHost = runCatching { URI(startUrl).host?.lowercase(Locale.US) }.getOrNull()

            var current = startUrl
            for (hop in 0..15) {
                val curHost = runCatching { URI(current).host?.lowercase(Locale.US) }.getOrNull()
                val sameOrigin = curHost != null && (
                    (startHost != null && (curHost == startHost || StalkerPortalClient.sameRootDomain(curHost, startHost))) ||
                        (portalHost != null && (curHost == portalHost || StalkerPortalClient.sameRootDomain(curHost, portalHost)))
                    )
                val reqBuilder = Request.Builder().url(current).get()
                if (sameOrigin) {
                    for ((k, v) in sess.headers) {
                        if (!k.equals("Host", true) && !k.equals("Connection", true)) {
                            reqBuilder.header(k, v)
                        }
                    }
                } else {
                    reqBuilder.header("User-Agent", sess.headers["User-Agent"] ?: "Lavf/58.76.100")
                    reqBuilder.header("Accept", "*/*")
                }
                val call = httpClient.newCall(reqBuilder.build())
                if (trackAsPumpCall) {
                    sess.activePumpCall.set(call)
                    if (sess.stopped) {
                        call.cancel()
                        sess.activePumpCall.compareAndSet(call, null)
                        throw IllegalStateException("Session stopped")
                    }
                }
                val resp = try {
                    call.execute()
                } catch (t: Throwable) {
                    if (trackAsPumpCall) sess.activePumpCall.compareAndSet(call, null)
                    throw t
                }
                if (resp.isRedirect) {
                    val loc = resp.header("Location")
                    resp.close()
                    if (trackAsPumpCall) sess.activePumpCall.compareAndSet(call, null)
                    if (!loc.isNullOrBlank()) {
                        current = runCatching { URI(current).resolve(loc).toString() }.getOrDefault(loc)
                        continue
                    }
                }
                return resp to current
            }
            throw IllegalStateException("Too many redirects")
        }

        private fun refreshStalkerUpstream(sess: SessionState, forceRefresh: Boolean): Boolean {
            synchronized(sess.refreshLock) {
                val ctx = sess.playbackCtx
                val portal = ctx.toPortal()
                val item = ctx.toMediaItem()
                val (updatedPortal, freshUrl) = runCatching {
                    sess.portalClient.resolvePlaybackUrl(
                        portal = portal,
                        item = item,
                        forceSessionRefresh = forceRefresh,
                        preferLiveM3u8 = true
                    )
                }.getOrNull() ?: return false
                if (freshUrl.isNullOrBlank() || !StalkerPortalClient.isValidPlayableUrl(freshUrl)) {
                    return false
                }
                val freshHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                    portal = updatedPortal,
                    streamUrl = freshUrl,
                    includeLiveSessionAuth = true
                )
                sess.playbackCtx = ctx.copy(
                    endpointUrl = updatedPortal.endpointUrl,
                    lastToken = updatedPortal.lastToken,
                    stbModel = updatedPortal.stbModel
                )
                sess.headers = freshHeaders
                sess.currentUrl = freshUrl
                return true
            }
        }

        private class TsAssembler {
            private var carryBuf = ByteArray(32 * 1024)
            private var carryLen = 0
            private val pktScratch = ByteArray(188)
            private val currentSeg = ByteArrayOutputStream(256 * 1024)
            private var segStartedMs = System.currentTimeMillis()
            private var waitKeyStartedMs = System.currentTimeMillis()
            private var nextDiscontinuity = false
            private var hasStartedKeyframe = false
            private var lastPat: ByteArray? = null
            private var lastPmt: ByteArray? = null
            private var pmtPid: Int = -1
            private var videoPid: Int = -1
            private var videoStreamType: Int = 0
            private var hasPatInCurrent = false
            private var hasPmtInCurrent = false

            fun markDiscontinuity() {
                nextDiscontinuity = true
                hasStartedKeyframe = false
                waitKeyStartedMs = System.currentTimeMillis()
                carryLen = 0
                currentSeg.reset()
                hasPatInCurrent = false
                hasPmtInCurrent = false
            }

            fun push(bytes: ByteArray, len: Int): List<TsSegment> {
                val out = ArrayList<TsSegment>(2)
                if (len <= 0) return out
                val needed = carryLen + len
                if (needed > carryBuf.size) {
                    carryBuf = carryBuf.copyOf(maxOf(needed, carryBuf.size * 2))
                }
                System.arraycopy(bytes, 0, carryBuf, carryLen, len)
                carryLen = needed

                val data = carryBuf
                val total = carryLen
                var offset = 0
                while (total - offset >= 188) {
                    if (data[offset] != 0x47.toByte()) {
                        val sync = findSync(data, offset, total)
                        if (sync < 0) {
                            offset = total
                            break
                        }
                        offset = sync
                        if (total - offset < 188) break
                    }
                    if (total - offset >= 189 && data[offset + 188] != 0x47.toByte()) {
                        offset++
                        continue
                    }
                    System.arraycopy(data, offset, pktScratch, 0, 188)
                    offset += 188
                    processPacket(pktScratch, out)
                }
                val remaining = total - offset
                if (remaining > 0 && offset > 0) {
                    System.arraycopy(data, offset, data, 0, remaining)
                }
                carryLen = remaining.coerceAtLeast(0)
                return out
            }

            private fun processPacket(pkt: ByteArray, out: MutableList<TsSegment>) {
                val pusi = (pkt[1].toInt() and 0x40) != 0
                val pid = ((pkt[1].toInt() and 0x1F) shl 8) or (pkt[2].toInt() and 0xFF)
                val afc = (pkt[3].toInt() shr 4) and 0x03
                val hasPayload = (afc == 1 || afc == 3)
                var isRai = false
                var payloadOffset = 4
                if (afc == 2 || afc == 3) {
                    val afLen = pkt[4].toInt() and 0xFF
                    if (afLen > 0) {
                        isRai = (pkt[5].toInt() and 0x40) != 0
                    }
                    payloadOffset = (5 + afLen).coerceAtMost(188)
                }

                if (pid == 0x0000) {
                    val pat = lastPat ?: ByteArray(188).also { lastPat = it }
                    System.arraycopy(pkt, 0, pat, 0, 188)
                    parsePatPmtPid(pkt, pusi, payloadOffset)?.let { pmtPid = it }
                } else if (pid == pmtPid) {
                    val pmt = lastPmt ?: ByteArray(188).also { lastPmt = it }
                    System.arraycopy(pkt, 0, pmt, 0, 188)
                    parsePmtVideoStream(pkt, pusi, payloadOffset)?.let { (vPid, vType) ->
                        videoPid = vPid
                        videoStreamType = vType
                    }
                }

                val nowMs = System.currentTimeMillis()
                val isVideoPkt = videoPid >= 0 && pid == videoPid
                val isVideoKeyframe = hasPayload && pusi && isVideoKeyframePacket(pkt, payloadOffset, isVideoPkt)
                val isSyncBoundary = isRai || isVideoKeyframe

                // Drop orphaned mid-GOP P/B packets on channel open or reconnect until the first keyframe
                // arrives so decoders never datamosh during the first 1-3 seconds.
                if (!hasStartedKeyframe) {
                    if (pid == 0x0000 || pid == pmtPid) {
                        return
                    }
                    if (isSyncBoundary || (nowMs - waitKeyStartedMs >= 2_500L)) {
                        hasStartedKeyframe = true
                        segStartedMs = nowMs
                    } else {
                        return
                    }
                }

                val elapsed = nowMs - segStartedMs
                val curSize = currentSeg.size()
                val shouldCut = when {
                    curSize >= 1_400_000 -> true
                    elapsed >= 1_400L && curSize >= 188 * 20 && isSyncBoundary -> true
                    elapsed >= 4_500L && curSize >= 188 * 20 && pusi -> true
                    elapsed >= 5_500L && curSize >= 188 * 20 -> true
                    else -> false
                }
                if (shouldCut) {
                    finalizeSegment()?.let { out.add(it) }
                }

                if (currentSeg.size() == 0) {
                    segStartedMs = nowMs
                    hasPatInCurrent = false
                    hasPmtInCurrent = false
                    if (pid != 0) {
                        lastPat?.let {
                            currentSeg.write(it)
                            hasPatInCurrent = true
                        }
                        lastPmt?.let {
                            currentSeg.write(it)
                            hasPmtInCurrent = true
                        }
                    }
                }
                if (pid == 0) hasPatInCurrent = true else if (pid == pmtPid) hasPmtInCurrent = true
                currentSeg.write(pkt)
            }

            fun flushReady(): TsSegment? {
                return if (currentSeg.size() >= 188 * 10) {
                    finalizeSegment()
                } else {
                    currentSeg.reset()
                    null
                }
            }

            private fun finalizeSegment(): TsSegment? {
                val curSize = currentSeg.size()
                if (curSize == 0) return null
                val dur = ((System.currentTimeMillis() - segStartedMs).coerceAtLeast(500L) / 1000f).coerceIn(0.5f, 6.0f)
                val disc = nextDiscontinuity
                nextDiscontinuity = false
                val payload = if (hasPatInCurrent && hasPmtInCurrent) {
                    currentSeg.toByteArray()
                } else {
                    val prefixPat = if (!hasPatInCurrent) lastPat else null
                    val prefixPmt = if (!hasPmtInCurrent) lastPmt else null
                    val prefixSize = (if (prefixPat != null) 188 else 0) + (if (prefixPmt != null) 188 else 0)
                    val raw = currentSeg.toByteArray()
                    val combined = ByteArray(prefixSize + raw.size)
                    var pos = 0
                    if (prefixPat != null) {
                        System.arraycopy(prefixPat, 0, combined, pos, 188)
                        pos += 188
                    }
                    if (prefixPmt != null) {
                        System.arraycopy(prefixPmt, 0, combined, pos, 188)
                        pos += 188
                    }
                    System.arraycopy(raw, 0, combined, pos, raw.size)
                    combined
                }
                currentSeg.reset()
                hasPatInCurrent = false
                hasPmtInCurrent = false
                segStartedMs = System.currentTimeMillis()
                return TsSegment(0, dur, disc, payload)
            }

            private fun findSync(data: ByteArray, start: Int, end: Int): Int {
                for (i in start until end) {
                    if (data[i] == 0x47.toByte()) {
                        if (i + 188 >= end || data[i + 188] == 0x47.toByte()) return i
                    }
                }
                return -1
            }

            private fun parsePatPmtPid(pkt: ByteArray, pusi: Boolean, payloadOffset: Int): Int? {
                if (!pusi || payloadOffset >= 188) return null
                val ptr = pkt[payloadOffset].toInt() and 0xFF
                val tbl = payloadOffset + 1 + ptr
                if (tbl + 12 >= 188 || pkt[tbl] != 0x00.toByte()) return null
                val secLen = ((pkt[tbl + 1].toInt() and 0x0F) shl 8) or (pkt[tbl + 2].toInt() and 0xFF)
                val secEnd = (tbl + 3 + secLen - 4).coerceAtMost(188)
                var pos = tbl + 8
                while (pos + 4 <= secEnd) {
                    val prog = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
                    val pid = ((pkt[pos + 2].toInt() and 0x1F) shl 8) or (pkt[pos + 3].toInt() and 0xFF)
                    if (prog != 0 && pid >= 0x10) return pid
                    pos += 4
                }
                return null
            }

            private fun parsePmtVideoStream(pkt: ByteArray, pusi: Boolean, payloadOffset: Int): Pair<Int, Int>? {
                if (!pusi || payloadOffset >= 188) return null
                val ptr = pkt[payloadOffset].toInt() and 0xFF
                val tbl = payloadOffset + 1 + ptr
                if (tbl + 12 >= 188 || pkt[tbl] != 0x02.toByte()) return null
                val secLen = ((pkt[tbl + 1].toInt() and 0x0F) shl 8) or (pkt[tbl + 2].toInt() and 0xFF)
                val secEnd = (tbl + 3 + secLen - 4).coerceAtMost(188)
                val progInfoLen = ((pkt[tbl + 10].toInt() and 0x0F) shl 8) or (pkt[tbl + 11].toInt() and 0xFF)
                var pos = tbl + 12 + progInfoLen
                while (pos + 5 <= secEnd) {
                    val streamType = pkt[pos].toInt() and 0xFF
                    val elemPid = ((pkt[pos + 1].toInt() and 0x1F) shl 8) or (pkt[pos + 2].toInt() and 0xFF)
                    val esInfoLen = ((pkt[pos + 3].toInt() and 0x0F) shl 8) or (pkt[pos + 4].toInt() and 0xFF)
                    if (streamType == 0x1B || streamType == 0x24 || streamType == 0x02 || streamType == 0x01) {
                        return elemPid to streamType
                    }
                    pos += 5 + esInfoLen
                }
                return null
            }

            private fun isVideoKeyframePacket(pkt: ByteArray, payloadOffset: Int, isKnownVideoPid: Boolean): Boolean {
                if (payloadOffset + 12 >= 188) return false
                // PES start code 00 00 01 + video stream_id (0xE0..0xEF)
                if (pkt[payloadOffset] != 0x00.toByte() ||
                    pkt[payloadOffset + 1] != 0x00.toByte() ||
                    pkt[payloadOffset + 2] != 0x01.toByte()
                ) {
                    return false
                }
                val streamId = pkt[payloadOffset + 3].toInt() and 0xFF
                if (streamId !in 0xE0..0xEF) return false
                if (videoPid >= 0 && !isKnownVideoPid) return false

                val pesHeaderLen = pkt[payloadOffset + 8].toInt() and 0xFF
                val esStart = payloadOffset + 9 + pesHeaderLen
                if (esStart + 4 >= 188) return false

                val effectiveType = when {
                    videoStreamType != 0 -> videoStreamType
                    else -> 0
                }
                var i = esStart
                while (i + 3 < 188) {
                    if (pkt[i] == 0x00.toByte() && pkt[i + 1] == 0x00.toByte() && pkt[i + 2] == 0x01.toByte()) {
                        val nalHdr = pkt[i + 3].toInt() and 0xFF
                        when (effectiveType) {
                            0x1B -> {
                                val avcType = nalHdr and 0x1F
                                if (avcType == 5 || avcType == 7) return true
                            }
                            0x24 -> {
                                val hevcType = (nalHdr ushr 1) and 0x3F
                                if (hevcType in 16..21 || hevcType == 32 || hevcType == 33) return true
                            }
                            0 -> {
                                val avcType = nalHdr and 0x1F
                                val hevcType = (nalHdr ushr 1) and 0x3F
                                if (avcType == 5 || avcType == 7 || hevcType in 16..21 || hevcType == 32 || hevcType == 33) {
                                    return true
                                }
                            }
                        }
                        i += 3
                    } else {
                        i++
                    }
                }
                return false
            }
        }

        private fun readAsciiLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (out.size() == 0) null else out.toString("US-ASCII")
                }
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
            }
            return out.toString("US-ASCII")
        }

        private fun writeSimpleStatus(out: OutputStream, code: Int, extraHeaders: String = "") {
            val reason = when (code) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                410 -> "Gone"
                502 -> "Bad Gateway"
                503 -> "Service Unavailable"
                else -> "Error"
            }
            val hdr = "HTTP/1.1 $code $reason\r\n${extraHeaders}Content-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            out.flush()
        }

        private fun writeResponse(out: OutputStream, code: Int, contentType: String, body: ByteArray) {
            val hdr = "HTTP/1.1 $code OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()
        }

        private fun extractQueryParam(query: String, key: String): String? {
            if (query.isBlank()) return null
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq) == key) {
                    return pair.substring(eq + 1)
                }
            }
            return null
        }

        companion object {
            fun rewritePlaylistRaw(
                content: String,
                baseUrl: String,
                sessionId: String,
                host: String,
                injectDiscontinuity: Boolean,
                overrideMediaSeq: Int?
            ): String {
                val baseUri = runCatching { URI(baseUrl) }.getOrNull()
                val prefix = "http://$host/live/$sessionId"
                val out = StringBuilder(content.length + 256)
                var expectVariantUri = false
                var insertedDisc = !injectDiscontinuity
                var sawSeq = false

                for (raw in content.lineSequence()) {
                    val line = raw.trim()
                    if (line.isEmpty()) continue
                    if (line.startsWith("#EXT-X-ENDLIST") || line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                        continue
                    }
                    if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                        sawSeq = true
                        if (overrideMediaSeq != null) {
                            out.append("#EXT-X-MEDIA-SEQUENCE:").append(overrideMediaSeq).append('\n')
                        } else {
                            out.append(line).append('\n')
                        }
                        continue
                    }
                    if (line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                        val rewrittenAttr = rewriteTagUri(line, baseUri, prefix, asPlaylist = true)
                        if (rewrittenAttr != null) {
                            out.append(rewrittenAttr).append('\n')
                            expectVariantUri = false
                        } else {
                            out.append(line).append('\n')
                            expectVariantUri = true
                        }
                        continue
                    }
                    if (line.startsWith("#EXT-X-MEDIA:")) {
                        val rewrittenAttr = rewriteTagUri(line, baseUri, prefix, asPlaylist = true)
                        out.append(rewrittenAttr ?: line).append('\n')
                        continue
                    }
                    if (line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-MAP:")) {
                        val rewrittenAttr = rewriteTagUri(line, baseUri, prefix, asPlaylist = false)
                        out.append(rewrittenAttr ?: line).append('\n')
                        continue
                    }
                    if (line.startsWith("#")) {
                        if (!insertedDisc && line.startsWith("#EXTINF:")) {
                            out.append("#EXT-X-DISCONTINUITY\n")
                            insertedDisc = true
                        }
                        out.append(line).append('\n')
                        continue
                    }
                    if (!insertedDisc && !expectVariantUri) {
                        out.append("#EXT-X-DISCONTINUITY\n")
                        insertedDisc = true
                    }
                    val abs = resolveAbsUrl(baseUri, line)
                    val enc = encodeBase64Url(abs.toByteArray(Charsets.UTF_8))
                    val isSub = expectVariantUri || abs.lowercase(Locale.US).contains(".m3u8")
                    expectVariantUri = false
                    if (isSub) {
                        out.append(prefix).append("/sub.m3u8?u=").append(enc).append('\n')
                    } else {
                        out.append(prefix).append("/res?u=").append(enc).append('\n')
                    }
                }

                val result = out.toString()
                if (!sawSeq && overrideMediaSeq != null) {
                    val nl = result.indexOf('\n')
                    if (nl >= 0) {
                        return result.substring(0, nl + 1) +
                            "#EXT-X-MEDIA-SEQUENCE:$overrideMediaSeq\n" +
                            result.substring(nl + 1)
                    }
                }
                return result
            }

            private fun rewriteTagUri(
                line: String,
                baseUri: URI?,
                prefix: String,
                asPlaylist: Boolean
            ): String? {
                val start = line.indexOf("URI=\"")
                if (start < 0) return null
                val end = line.indexOf('"', start + 5)
                if (end < 0) return null
                val rawUri = line.substring(start + 5, end)
                if (rawUri.isBlank()) return null
                val abs = resolveAbsUrl(baseUri, rawUri)
                val enc = encodeBase64Url(abs.toByteArray(Charsets.UTF_8))
                val target = if (asPlaylist) "$prefix/sub.m3u8?u=$enc" else "$prefix/res?u=$enc"
                return line.substring(0, start) + "URI=\"$target\"" + line.substring(end + 1)
            }

            private fun resolveAbsUrl(baseUri: URI?, raw: String): String {
                val trimmed = raw.trim()
                if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                    return trimmed
                }
                return runCatching { baseUri?.resolve(trimmed)?.toString() }.getOrNull() ?: trimmed
            }

            private const val B64_ALPHABET =
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

            fun encodeBase64Url(input: ByteArray): String {
                val out = StringBuilder((input.size * 4 + 2) / 3)
                var i = 0
                while (i < input.size) {
                    val b0 = input[i].toInt() and 0xFF
                    val b1 = if (i + 1 < input.size) input[i + 1].toInt() and 0xFF else 0
                    val b2 = if (i + 2 < input.size) input[i + 2].toInt() and 0xFF else 0
                    out.append(B64_ALPHABET[b0 ushr 2])
                    out.append(B64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
                    if (i + 1 < input.size) {
                        out.append(B64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
                    }
                    if (i + 2 < input.size) {
                        out.append(B64_ALPHABET[b2 and 0x3F])
                    }
                    i += 3
                }
                return out.toString()
            }

            fun decodeBase64Url(encoded: String): String? {
                val clean = encoded.trimEnd('=')
                if (clean.isEmpty()) return null
                val out = ByteArrayOutputStream((clean.length * 3) / 4)
                var buf = 0
                var bits = 0
                for (ch in clean) {
                    val idx = when (ch) {
                        in 'A'..'Z' -> ch - 'A'
                        in 'a'..'z' -> ch - 'a' + 26
                        in '0'..'9' -> ch - '0' + 52
                        '-', '+' -> 62
                        '_', '/' -> 63
                        else -> return null
                    }
                    buf = (buf shl 6) or idx
                    bits += 6
                    if (bits >= 8) {
                        bits -= 8
                        out.write((buf ushr bits) and 0xFF)
                    }
                }
                return String(out.toByteArray(), Charsets.UTF_8)
            }
        }
    }
}
