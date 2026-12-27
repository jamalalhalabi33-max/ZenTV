package com.example.player

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.network.NetworkClients
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerPlaybackContext
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.data.stalker.StbDeviceProfile
import com.stalkerhek.tv.engine.RustEngineBridge
import okhttp3.Call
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
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the local continuous HLS proxy for Stalker Live TV streams.
 *
 * Ports `https://github.com/kidpoleon/stalkerhek` (`hls/`, `proxy/`, `stalker/`):
 * - Separates response-header/playlist timeouts (35s) from long-lived streaming reads
 *   with HTTP/1.1 keep-alive (45s), Compression disabled (`Accept-Encoding: identity`),
 *   and manual cross-origin redirect handling (never leaking portal Referer/Cookie/Auth to CDNs).
 * - Maintains per-channel link TTL validation (`180s` HLS / `45s` media) + active portal
 *   watchdog heartbeats so portals do not invalidate tokens mid-stream.
 * - Uses the Rust `libstalkerhek_engine.so` core when loaded, with a faithful pure-Kotlin
 *   localhost HLS proxy + PAT/PMT/IDR-aligned MPEG-TS segmenter fallback.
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
    private var enabledState: Boolean? = null

    @Volatile
    private var activeSessionId: String? = null

    private val sessionSeq = AtomicInteger(0)

    private val kotlinFallbackServer by lazy { LocalFallbackHlsServer() }

    fun isNativeEngineInitialized(): Boolean = nativeInitialized

    fun isEnabled(context: Context): Boolean {
        val tokenless = runCatching {
            com.example.data.settings.SettingsManager(context.applicationContext).isTokenlessPlaybackEnabled()
        }.getOrDefault(false)
        if (tokenless) return false
        val cached = enabledState
        if (cached != null) return cached
        return runCatching {
            com.example.data.settings.SettingsManager(context.applicationContext).isStalkerhekEnabled()
        }.getOrDefault(true).also { enabledState = it }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        enabledState = enabled
        if (!enabled) {
            stopAllSessions()
        } else {
            val appCtx = context.applicationContext
            if (RustEngineBridge.isNativeLoaded && !nativeInitialized) {
                Thread {
                    runCatching { ensureInitialized(appCtx) }
                }.apply {
                    name = "ZenHlsProxyReinit"
                    isDaemon = true
                    start()
                }
            }
        }
    }

    fun ensureInitialized(context: Context) {
        if (!isEnabled(context)) return
        if (RustEngineBridge.isNativeLoaded && !nativeInitialized) {
            synchronized(this) {
                if (!nativeInitialized && isEnabled(context)) {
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
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) return null
        if (isLocalProxyUri(Uri.parse(cleanUrl))) {
            return ProxiedStream(
                sessionId = playbackCtx.proxySessionId ?: "existing",
                proxyUrl = cleanUrl,
                upstreamUrl = playbackCtx.upstreamUrl ?: cleanUrl,
                usingNativeRust = RustEngineBridge.isNativeLoaded
            )
        }

        ensureInitialized(appCtx)

        val prev = activeSessionId
        val nextSessionId = "ch_${System.currentTimeMillis().toString(36)}_${sessionSeq.incrementAndGet()}"
        val preferHls = runCatching {
            com.example.data.settings.SettingsManager(appCtx).isFullHlsModeEnabled()
        }.getOrDefault(false)

        // Try native Rust Stalkerhek engine first
        if (RustEngineBridge.isNativeLoaded) {
            val cfgJson = buildConfigJson(nextSessionId, playbackCtx, cleanUrl, headers, preferHls)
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
                    com.example.diagnostics.ZenLogRecorder.warn(
                        com.example.diagnostics.ZenLogRecorder.LogCategory.PROXY,
                        TAG,
                        "Failed parsing native register response: ${e.message}",
                        e
                    )
                }
            }
        }

        // Stop previous session BEFORE starting the new probe so single-connection portals don't emit HTTP 509
        if (prev != null && prev != nextSessionId) {
            stopSession(prev)
        }

        // Pure-Kotlin localhost Stalkerhek HLS proxy fallback
        val pUrl = kotlinFallbackServer.registerSession(
            sessionId = nextSessionId,
            playbackCtx = playbackCtx,
            resolvedUrl = cleanUrl,
            headers = headers,
            preferHls = preferHls
        ) ?: return null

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
        val appCtx = context.applicationContext
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: activeSessionId ?: return null
        if (!isEnabled(appCtx)) {
            stopSession(sid)
            return null
        }

        ensureInitialized(appCtx)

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
            val statusRaw = RustEngineBridge.safeGetLiveProxyStatus()
            try {
                val upOk = !raw.isNullOrBlank() && JSONObject(raw).optBoolean("ok", false)
                val port = if (!statusRaw.isNullOrBlank()) JSONObject(statusRaw).optInt("port", 0) else 0
                if (upOk && port > 0) {
                    return "http://127.0.0.1:$port/live/$sid/index.m3u8"
                }
            } catch (_: Throwable) {
            }
        }

        return kotlinFallbackServer.updateSessionTarget(sid, cleanUrl, token, headers)
    }

    fun restartLiveStreamUpstream(context: Context, sessionId: String? = null): Boolean {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) return false
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: activeSessionId ?: return false
        ensureInitialized(appCtx)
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
        if (nativeInitialized) {
            RustEngineBridge.safeShutdown()
        }
        kotlinFallbackServer.stopAll()
    }

    @androidx.annotation.VisibleForTesting
    internal fun hasActiveFallbackSessionForTest(sessionId: String?): Boolean {
        if (sessionId.isNullOrBlank()) return false
        return kotlinFallbackServer.hasActiveSessionForTest(sessionId)
    }

    @androidx.annotation.VisibleForTesting
    internal fun prepareFallbackOnlyForTest(
        playbackCtx: StalkerPlaybackContext,
        resolvedUrl: String,
        headers: Map<String, String> = emptyMap(),
        preferHls: Boolean = false
    ): ProxiedStream? {
        val nextSessionId = "test_${System.currentTimeMillis().toString(36)}_${sessionSeq.incrementAndGet()}"
        val pUrl = kotlinFallbackServer.registerSession(
            sessionId = nextSessionId,
            playbackCtx = playbackCtx,
            resolvedUrl = resolvedUrl,
            headers = headers,
            preferHls = preferHls
        ) ?: return null
        return ProxiedStream(
            sessionId = nextSessionId,
            proxyUrl = pUrl,
            upstreamUrl = resolvedUrl,
            usingNativeRust = false
        )
    }

    private fun buildConfigJson(
        sessionId: String,
        ctx: StalkerPlaybackContext,
        resolvedUrl: String,
        headers: Map<String, String>,
        preferHls: Boolean = false
    ): String {
        val profile = StbDeviceProfile.resolve(ctx.stbModel)
        val hdrObj = JSONObject()
        headers.forEach { (k, v) -> hdrObj.put(k, v) }
        val devId = ctx.deviceId.ifBlank { StalkerPortalClient.deriveDeviceId(ctx.macAddress, "DEV1") }
        val devId2 = StalkerPortalClient.deriveDeviceId(ctx.macAddress, "DEV2")
        val sig = StalkerPortalClient.deriveDeviceId(ctx.macAddress, "SIG")
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("resolvedUrl", resolvedUrl)
            put("cmd", ctx.cmd)
            put("streamId", ctx.streamId)
            put("portalUrl", ctx.portalUrl)
            put("endpointUrl", ctx.endpointUrl ?: "")
            put("mac", ctx.macAddress)
            put("serialNumber", ctx.serialNumber)
            put("deviceId", devId)
            put("deviceId2", devId2)
            put("signature", sig)
            put("token", ctx.lastToken ?: "")
            put("stbModel", profile.model)
            put("timezone", TimeZone.getDefault().id.ifBlank { "UTC" })
            put("userAgent", headers["User-Agent"] ?: profile.userAgent)
            put("xUserAgent", headers["X-User-Agent"] ?: profile.xUserAgent)
            put("headers", hdrObj)
            put("preferEuDns", false)
            put("preferHls", preferHls)
            put("watchdogTimeoutSec", ctx.watchdogTimeoutSec)
        }.toString()
    }

    // -------------------------------------------------------------------------
    // Pure-Kotlin Stalkerhek HLS Proxy & Live MPEG-TS -> HLS Segmenter
    // -------------------------------------------------------------------------
    internal class LocalFallbackHlsServer {
        private enum class LinkType { UNKNOWN, UPSTREAM_HLS, RAW_TS }

        private data class TsSegment(
            val seq: Int,
            val durationSec: Float,
            val discontinuity: Boolean,
            val data: ByteArray
        )

        private class SessionState(
            val id: String,
            @Volatile var playbackCtx: StalkerPlaybackContext,
            @Volatile var currentUrl: String,
            @Volatile var headers: Map<String, String>,
            val preferHls: Boolean = false
        ) {
            val createdAtMs: Long = System.currentTimeMillis()
            val hasServedFirstMedia = AtomicBoolean(false)
            @Volatile var linkType: LinkType = LinkType.UNKNOWN
            @Volatile var stopped: Boolean = false
            @Volatile var lastAccessMs: Long = System.currentTimeMillis()
            @Volatile var lastLinkResolvedMs: Long = System.currentTimeMillis()
            @Volatile var pumpRunning: Boolean = false
            @Volatile var lastPushWasFlush: Boolean = false
            val upstreamGeneration = AtomicInteger(0)
            val activePumpCall = AtomicReference<Call?>(null)
            val activeCalls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
            val portalCancelHandle = StalkerPortalClient.CancellationHandle()
            val probeLock = Any()
            val ringLock = Any()
            val segments = ArrayDeque<TsSegment>()
            var ringBytes: Long = 0L
            var nextSeq = 0
            var seqOffset = 0
            var lastEmittedSeq = 0
            var injectDiscontinuityOnce = false
            var lastValidPlaylist: String? = null
            var staleReplayCount = 0
            var initialProbedPlaylist: Pair<String, String>? = null
            val refreshLock = Any()
            @Volatile var lastRefreshAttemptMs: Long = 0L
            @Volatile var authOrThrottleCooldownUntilMs: Long = 0L
            val consecutiveThrottleHits = AtomicInteger(0)
            @Volatile var watchdogFuture: ScheduledFuture<*>? = null

            fun touch() {
                lastAccessMs = System.currentTimeMillis()
            }

            fun isLinkExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
                val ttl = when (linkType) {
                    LinkType.UPSTREAM_HLS -> HLS_LINK_TTL_MS
                    LinkType.RAW_TS, LinkType.UNKNOWN -> MEDIA_LINK_TTL_MS
                }
                return nowMs - lastLinkResolvedMs >= ttl
            }

            fun cancelActiveUpstreamCall() {
                activePumpCall.getAndSet(null)?.let { call ->
                    runCatching { call.cancel() }
                }
                if (activeCalls.isNotEmpty()) {
                    val snapshot = activeCalls.toList()
                    activeCalls.clear()
                    snapshot.forEach { call -> runCatching { call.cancel() } }
                }
            }

            fun stopAllTimersAndCalls() {
                stopped = true
                watchdogFuture?.cancel(false)
                watchdogFuture = null
                portalCancelHandle.cancel()
                cancelActiveUpstreamCall()
                synchronized(ringLock) {
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (ringLock as java.lang.Object).notifyAll()
                    Unit
                }
            }
        }

        private data class OpenedUpstream(
            val response: Response,
            val finalUrl: String,
            val call: Call
        )

        private class PreOpenedTsConnection(
            val generation: Int,
            val response: Response,
            val finalUrl: String,
            val call: Call,
            val stream: InputStream,
            val initialBuf: ByteArray,
            val initialRead: Int
        )

        private val sessions = ConcurrentHashMap<String, SessionState>()
        private val sharedPortalClient by lazy { StalkerPortalClient() }
        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "StalkerhekHlsWorker").apply { isDaemon = true }
        }
        private val watchdogScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "StalkerhekWatchdog").apply { isDaemon = true }
        }
        private var serverSocket: ServerSocket? = null
        @Volatile
        private var boundPort: Int = 0
        private val serverLock = Any()
        @Volatile
        private var lastStoppedSessionHost: String? = null
        @Volatile
        private var lastStoppedSessionAtMs: Long = 0L

        /**
         * Matches stalkerhek `hls/utils.go` (`ResponseHeaderTimeout: 35s`, `ForceAttemptHTTP2: false`,
         * `DisableCompression` via `Accept-Encoding: identity`) for M3U8 playlists & probes.
         */
        private val playlistHttpClient: OkHttpClient
            get() = NetworkClients.proxyPlaylistClient

        /**
         * Matches stalkerhek `hls/utils.go` + `proxy/utils.go`:
         * NO short whole-body timeout on continuous MPEG-TS/segment streams so transient CDN pauses
         * or encoder keyframe gaps never tear down healthy sockets (`KeepAlive: 45s`).
         */
        private val streamPumpClient: OkHttpClient
            get() = NetworkClients.proxyStreamPumpClient

        private val startupPlaylistHttpClient: OkHttpClient by lazy {
            playlistHttpClient.newBuilder()
                .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
                .readTimeout(4_000L, TimeUnit.MILLISECONDS)
                .writeTimeout(4_000L, TimeUnit.MILLISECONDS)
                .build()
        }

        private val startupStreamPumpClient: OkHttpClient by lazy {
            streamPumpClient.newBuilder()
                .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
                .readTimeout(4_000L, TimeUnit.MILLISECONDS)
                .writeTimeout(4_000L, TimeUnit.MILLISECONDS)
                .build()
        }

        fun currentPort(): Int = boundPort

        fun hasActiveSessionForTest(sessionId: String): Boolean =
            sessions[sessionId]?.let { !it.stopped } == true

        private inline fun executeSafely(crossinline task: () -> Unit): Boolean {
            return runCatching {
                executor.execute {
                    try {
                        task()
                    } catch (_: Throwable) {
                        // Silently ignore socket disconnects (Broken pipe / Connection reset) and background worker errors
                    }
                }
                true
            }.getOrDefault(false)
        }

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
                            executeSafely { handleClientSocket(client) }
                        } catch (_: Throwable) {
                            if (ss.isClosed) break
                        }
                    }
                }, "StalkerhekHlsAccept")
                acceptThread.isDaemon = true
                acceptThread.start()
                return boundPort
            }
        }

        fun registerSession(
            sessionId: String,
            playbackCtx: StalkerPlaybackContext,
            resolvedUrl: String,
            headers: Map<String, String>,
            preferHls: Boolean = false
        ): String? {
            val port = runCatching { ensureStarted() }.getOrNull() ?: return null
            if (sessions.size >= 4) {
                val now = System.currentTimeMillis()
                sessions.entries.removeIf { (k, s) ->
                    k != sessionId && (s.stopped || now - s.lastAccessMs > IDLE_SESSION_TIMEOUT_MS).also { remove ->
                        if (remove) {
                            s.stopAllTimersAndCalls()
                        }
                    }
                }
            }
            val session = SessionState(
                id = sessionId,
                playbackCtx = playbackCtx,
                currentUrl = resolvedUrl,
                headers = headers,
                preferHls = preferHls
            )
            sessions.put(sessionId, session)?.stopAllTimersAndCalls()
            scheduleSessionWatchdog(session)
            executeSafely {
                if (!session.stopped && session.linkType == LinkType.UNKNOWN) {
                    ensureProbed(session)
                }
            }
            return "http://127.0.0.1:$port/live/$sessionId/index.m3u8"
        }

        private fun scheduleSessionWatchdog(sess: SessionState) {
            val endpoint = (sess.playbackCtx.endpointUrl ?: sess.playbackCtx.portalUrl).trim()
            if (!endpoint.startsWith("http://", ignoreCase = true) &&
                !endpoint.startsWith("https://", ignoreCase = true)
            ) {
                return
            }
            val intervalMs = (sess.playbackCtx.watchdogTimeoutSec.coerceIn(15, 30)) * 1000L
            sess.watchdogFuture?.cancel(false)
            sess.watchdogFuture = watchdogScheduler.scheduleWithFixedDelay({
                if (sess.stopped || System.currentTimeMillis() - sess.lastAccessMs > IDLE_SESSION_TIMEOUT_MS) {
                    sess.watchdogFuture?.cancel(false)
                    return@scheduleWithFixedDelay
                }
                runCatching {
                    StalkerPortalClient.withCancellationHandle(sess.portalCancelHandle) {
                        if (sess.stopped) return@withCancellationHandle
                        val ctx = sess.playbackCtx
                        val portal = ctx.toPortal()
                        val item = ctx.toMediaItem()
                        val afterWd = sharedPortalClient.sendWatchdogHeartbeat(
                            portal = portal,
                            curPlayType = 1,
                            init = 0
                        )
                        if (sess.stopped) return@withCancellationHandle
                        val afterTelemetry = sharedPortalClient.sendLiveTelemetryPing(
                            portal = afterWd,
                            item = item,
                            curPlayType = 1
                        )
                        if (afterTelemetry.lastToken != ctx.lastToken ||
                            afterTelemetry.endpointUrl != ctx.endpointUrl
                        ) {
                            sess.playbackCtx = ctx.copy(
                                endpointUrl = afterTelemetry.endpointUrl,
                                lastToken = afterTelemetry.lastToken,
                                stbModel = afterTelemetry.stbModel
                            )
                        }
                    }
                }
            }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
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
            sess.lastLinkResolvedMs = System.currentTimeMillis()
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

        /**
         * Restarts upstream cleanly without wiping already-assembled segments in `sess.segments`
         * so ExoPlayer never hits 503 gaps mid-playback during link handoff.
         */
        private fun resetSessionUpstreamState(sess: SessionState) {
            sess.upstreamGeneration.incrementAndGet()
            sess.cancelActiveUpstreamCall()
            sess.linkType = LinkType.UNKNOWN
            synchronized(sess.ringLock) {
                sess.injectDiscontinuityOnce = true
                sess.initialProbedPlaylist = null
                sess.lastValidPlaylist = null
                sess.staleReplayCount = 0
                sess.lastPushWasFlush = false
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (sess.ringLock as java.lang.Object).notifyAll()
                Unit
            }
            executeSafely {
                if (!sess.stopped && sess.linkType == LinkType.UNKNOWN) {
                    ensureProbed(sess)
                }
            }
        }

        fun stopSession(sessionId: String) {
            sessions.remove(sessionId)?.let { removed ->
                val host = runCatching { URI(removed.currentUrl).host?.lowercase(Locale.US) }.getOrNull()
                if (!host.isNullOrBlank()) {
                    lastStoppedSessionHost = host
                    lastStoppedSessionAtMs = System.currentTimeMillis()
                }
                removed.stopAllTimersAndCalls()
            }
        }

        fun stopAll() {
            sessions.values.forEach { it.stopAllTimersAndCalls() }
            sessions.clear()
            synchronized(serverLock) {
                runCatching { serverSocket?.close() }
                serverSocket = null
                boundPort = 0
            }
        }

        private fun handleClientSocket(socket: Socket) {
            try {
                socket.use { sock ->
                    runCatching {
                        sock.soTimeout = 35_000
                        sock.tcpNoDelay = true
                    }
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
                    writeResponse(
                        out,
                        200,
                        "application/json",
                        """{"ok":true,"port":$boundPort,"fallback":true}""".toByteArray()
                    )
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
            } catch (_: Throwable) {
                // Absorb client disconnects (Broken pipe / Connection reset) and malformed socket reads silently
            }
        }

        private fun ensureProbed(sess: SessionState) {
            if (sess.linkType != LinkType.UNKNOWN || sess.stopped) return
            synchronized(sess.probeLock) {
                if (sess.linkType == LinkType.UNKNOWN && !sess.stopped) {
                    probeSessionLocked(sess)
                }
            }
        }

        private fun handleIndexPlaylist(sess: SessionState, host: String, out: OutputStream) {
            if (sess.linkType == LinkType.UNKNOWN) {
                ensureProbed(sess)
            }
            when (sess.linkType) {
                LinkType.RAW_TS -> serveTsPlaylist(sess, host, out)
                LinkType.UPSTREAM_HLS -> serveUpstreamPlaylist(sess, null, host, out)
                LinkType.UNKNOWN -> {
                    val nowStart = System.currentTimeMillis()
                    val waitDeadline = if (sess.hasServedFirstMedia.get()) {
                        nowStart + 3_500L
                    } else {
                        minOf(nowStart + 3_500L, sess.createdAtMs + OPEN_BUDGET_MS)
                    }
                    while (!sess.stopped &&
                        sess.linkType == LinkType.UNKNOWN &&
                        System.currentTimeMillis() < sess.authOrThrottleCooldownUntilMs &&
                        System.currentTimeMillis() < waitDeadline
                    ) {
                        val rem = (sess.authOrThrottleCooldownUntilMs - System.currentTimeMillis())
                            .coerceAtMost(waitDeadline - System.currentTimeMillis())
                        if (rem <= 0L) break
                        try {
                            Thread.sleep(rem.coerceAtMost(150L))
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    if (sess.stopped) {
                        writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                        return
                    }
                    when (sess.linkType) {
                        LinkType.RAW_TS -> {
                            serveTsPlaylist(sess, host, out)
                            return
                        }
                        LinkType.UPSTREAM_HLS -> {
                            serveUpstreamPlaylist(sess, null, host, out)
                            return
                        }
                        LinkType.UNKNOWN -> Unit
                    }
                    val now = System.currentTimeMillis()
                    if (now < sess.authOrThrottleCooldownUntilMs) {
                        val retrySec = ((sess.authOrThrottleCooldownUntilMs - now + 999L) / 1000L).coerceIn(1L, 10L)
                        writeSimpleStatus(out, 503, "Retry-After: $retrySec\r\n")
                        return
                    }
                    if (!sess.hasServedFirstMedia.get() && now - sess.createdAtMs >= OPEN_REFRESH_CUTOFF_MS) {
                        writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                        return
                    }
                    refreshStalkerUpstream(sess, forceRefresh = true)
                    ensureProbed(sess)
                    when (sess.linkType) {
                        LinkType.RAW_TS -> serveTsPlaylist(sess, host, out)
                        LinkType.UPSTREAM_HLS -> serveUpstreamPlaylist(sess, null, host, out)
                        LinkType.UNKNOWN -> {
                            val afterNow = System.currentTimeMillis()
                            val retrySec = if (afterNow < sess.authOrThrottleCooldownUntilMs) {
                                ((sess.authOrThrottleCooldownUntilMs - afterNow + 999L) / 1000L).coerceIn(2L, 10L)
                            } else {
                                2L
                            }
                            writeSimpleStatus(out, 503, "Retry-After: $retrySec\r\n")
                        }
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
            sess.hasServedFirstMedia.set(true)
            writeResponse(out, 200, "video/mp2t", data)
        }

        private fun handleResourceProxy(sess: SessionState, query: String, out: OutputStream) {
            val encoded = extractQueryParam(query, "u") ?: return writeSimpleStatus(out, 400)
            val targetUrl = decodeBase64Url(encoded) ?: return writeSimpleStatus(out, 400)
            val maxAttempts = if (sess.hasServedFirstMedia.get()) 2 else 1
            for (attempt in 0 until maxAttempts) {
                if (sess.stopped) {
                    writeSimpleStatus(out, 410)
                    return
                }
                val opened = try {
                    openUpstreamWithRedirects(sess, targetUrl, client = streamPumpClient, trackAsPumpCall = false)
                } catch (t: Throwable) {
                    if (isProxyAuth407(t)) {
                        val waitMs = markThrottleOrAuthHit(sess, 407)
                        if (sess.hasServedFirstMedia.get() && sess.consecutiveThrottleHits.get() <= 1 && !sess.stopped) {
                            executeSafely { refreshStalkerUpstream(sess, forceRefresh = true) }
                        }
                        writeSimpleStatus(out, 503, "Retry-After: ${((waitMs + 999L) / 1000L).coerceIn(2L, 10L)}\r\n")
                        return
                    }
                    null
                }
                if (opened == null) {
                    if (attempt + 1 < maxAttempts && !sess.stopped) Thread.sleep(100)
                    continue
                }
                val resp = opened.response
                val trackedCall = opened.call
                try {
                    resp.use { r ->
                        if (!r.isSuccessful) {
                            if (isHardThrottleOrAuthStatus(r.code)) {
                                val waitMs = markThrottleOrAuthHit(sess, r.code)
                                if (sess.hasServedFirstMedia.get() && sess.consecutiveThrottleHits.get() <= 1 && !sess.stopped) {
                                    executeSafely { refreshStalkerUpstream(sess, forceRefresh = true) }
                                }
                                writeSimpleStatus(out, 503, "Retry-After: ${((waitMs + 999L) / 1000L).coerceIn(2L, 10L)}\r\n")
                                return
                            }
                            if (r.code in setOf(401, 403, 410, 458)) {
                                if (sess.hasServedFirstMedia.get() && !sess.stopped) {
                                    executeSafely { refreshStalkerUpstream(sess, forceRefresh = true) }
                                }
                                writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                                return
                            }
                            if (attempt + 1 < maxAttempts && r.code >= 500 && !sess.stopped) {
                                Thread.sleep(100)
                                return@use
                            }
                            writeSimpleStatus(out, r.code)
                            return
                        }
                        clearThrottleState(sess)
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
                        sess.hasServedFirstMedia.set(true)
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        val buf = ByteArray(16 * 1024)
                        while (!sess.stopped) {
                            val read = bodyStream.read(buf)
                            if (read <= 0) break
                            sess.touch()
                            out.write(buf, 0, read)
                        }
                        out.flush()
                        return
                    }
                } finally {
                    sess.activeCalls.remove(trackedCall)
                }
            }
            writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
        }

        private fun probeSessionLocked(sess: SessionState) {
            val url = sess.currentUrl
            if (url.isBlank() || sess.stopped) return
            if (System.currentTimeMillis() < sess.authOrThrottleCooldownUntilMs) return
            // Brief TCP FIN grace yield when rapidly zapping channels on the same single-connection host
            val targetHost = runCatching { URI(url).host?.lowercase(Locale.US) }.getOrNull()
            if (!targetHost.isNullOrBlank() && targetHost == lastStoppedSessionHost) {
                val elapsed = System.currentTimeMillis() - lastStoppedSessionAtMs
                val graceRemaining = RAPID_ZAP_SAME_HOST_GRACE_MS - elapsed
                if (graceRemaining in 1L..RAPID_ZAP_SAME_HOST_GRACE_MS) {
                    runCatching { Thread.sleep(graceRemaining) }
                    if (sess.stopped) return
                }
            }
            val myGen = sess.upstreamGeneration.get()
            // Open with streamPumpClient so raw TS can hand off directly on the single socket
            val opened = try {
                openUpstreamWithRedirects(sess, url, client = streamPumpClient, trackAsPumpCall = true)
            } catch (t: Throwable) {
                if (isProxyAuth407(t)) {
                    val waitMs = markThrottleOrAuthHit(sess, 407)
                    com.example.diagnostics.ZenLogRecorder.warn(
                        com.example.diagnostics.ZenLogRecorder.LogCategory.PROXY,
                        TAG,
                        "Proxy probe received HTTP 407 (cooling down ${waitMs}ms before retry)"
                    )
                    if (sess.lastRefreshAttemptMs == 0L && !sess.stopped) {
                        refreshStalkerUpstream(sess, forceRefresh = true)
                    }
                }
                return
            }
            val resp = opened.response
            val finalUrl = opened.finalUrl
            val trackedCall = opened.call
            var handoffTaken = false
            try {
                if (!resp.isSuccessful || sess.stopped || myGen != sess.upstreamGeneration.get()) {
                    if (!resp.isSuccessful && isHardThrottleOrAuthStatus(resp.code)) {
                        markThrottleOrAuthHit(sess, resp.code)
                        if (sess.lastRefreshAttemptMs == 0L && !sess.stopped) {
                            refreshStalkerUpstream(sess, forceRefresh = true)
                        }
                    }
                    return
                }
                clearThrottleState(sess)
                val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                val body = resp.body ?: return
                val stream = body.byteStream()
                val buf = ByteArray(1024)
                val read = stream.read(buf)
                if (read <= 0 || sess.stopped || myGen != sess.upstreamGeneration.get()) {
                    return
                }
                val head = String(buf, 0, minOf(read, 64), Charsets.UTF_8).trimStart('\uFEFF').trimStart()
                val looksHls = head.startsWith("#EXTM3U") ||
                    ((ct.contains("mpegurl") || ct.contains("x-mpegurl")) && buf[0] != 0x47.toByte())
                sess.currentUrl = finalUrl
                if (looksHls) {
                    val full = ByteArrayOutputStream(8192)
                    full.write(buf, 0, read)
                    val tmp = ByteArray(8192)
                    while (!sess.stopped && full.size() < 2 * 1024 * 1024) {
                        val n = stream.read(tmp)
                        if (n <= 0) break
                        full.write(tmp, 0, n)
                    }
                    if (sess.stopped) return
                    val fullText = String(full.toByteArray(), Charsets.UTF_8)
                    if (fullText.contains("#EXTM3U")) {
                        synchronized(sess.ringLock) {
                            sess.initialProbedPlaylist = fullText to finalUrl
                        }
                    }
                    sess.linkType = LinkType.UPSTREAM_HLS
                } else {
                    sess.linkType = LinkType.RAW_TS
                    handoffTaken = startTsPumpWithInitial(
                        sess = sess,
                        myGen = myGen,
                        resp = resp,
                        finalUrl = finalUrl,
                        call = trackedCall,
                        stream = stream,
                        initialBuf = buf,
                        initialRead = read
                    )
                    if (!handoffTaken) {
                        ensureTsPumpStarted(sess)
                    }
                }
            } finally {
                if (!handoffTaken) {
                    runCatching { resp.close() }
                    sess.activeCalls.remove(trackedCall)
                    sess.activePumpCall.compareAndSet(trackedCall, null)
                }
            }
        }

        private fun startTsPumpWithInitial(
            sess: SessionState,
            myGen: Int,
            resp: Response,
            finalUrl: String,
            call: Call,
            stream: InputStream,
            initialBuf: ByteArray,
            initialRead: Int
        ): Boolean {
            synchronized(sess.ringLock) {
                if (sess.pumpRunning || sess.stopped || myGen != sess.upstreamGeneration.get()) {
                    return false
                }
                sess.pumpRunning = true
            }
            val started = executeSafely {
                runTsPumpLoop(
                    sess = sess,
                    preOpened = PreOpenedTsConnection(
                        generation = myGen,
                        response = resp,
                        finalUrl = finalUrl,
                        call = call,
                        stream = stream,
                        initialBuf = initialBuf,
                        initialRead = initialRead
                    )
                )
            }
            if (!started) {
                synchronized(sess.ringLock) {
                    sess.pumpRunning = false
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (sess.ringLock as java.lang.Object).notifyAll()
                    Unit
                }
            }
            return started
        }

        private fun ensureTsPumpStarted(sess: SessionState) {
            synchronized(sess.ringLock) {
                if (sess.pumpRunning) return
                sess.pumpRunning = true
            }
            val started = executeSafely {
                runTsPumpLoop(sess, preOpened = null)
            }
            if (!started) {
                synchronized(sess.ringLock) {
                    sess.pumpRunning = false
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (sess.ringLock as java.lang.Object).notifyAll()
                    Unit
                }
            }
        }

        private fun pushSegmentsLocked(sess: SessionState, ready: List<TsSegment>, fromFlush: Boolean) {
            val constrainedMem = Runtime.getRuntime().maxMemory() <= 384L * 1024L * 1024L
            val maxSegments = if (constrainedMem) 5 else 6
            val maxRingBytes = if (constrainedMem) 8L * 1024L * 1024L else 14L * 1024L * 1024L
            synchronized(sess.ringLock) {
                sess.lastPushWasFlush = fromFlush
                val discOnce = sess.injectDiscontinuityOnce
                if (discOnce) sess.injectDiscontinuityOnce = false
                for (idx in ready.indices) {
                    val seg = ready[idx]
                    val seq = sess.nextSeq++
                    val markDisc = seg.discontinuity || (idx == 0 && discOnce)
                    val stored = if (markDisc == seg.discontinuity) {
                        seg.copy(seq = seq)
                    } else {
                        TsSegment(seq, seg.durationSec, true, seg.data)
                    }
                    sess.segments.addLast(stored)
                    sess.ringBytes += stored.data.size.toLong()
                    while (sess.segments.size > maxSegments ||
                        (sess.segments.size > 3 && sess.ringBytes > maxRingBytes)
                    ) {
                        val dropped = sess.segments.removeFirst()
                        sess.ringBytes = (sess.ringBytes - dropped.data.size.toLong()).coerceAtLeast(0L)
                    }
                }
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (sess.ringLock as java.lang.Object).notifyAll()
                Unit
            }
        }

        private fun runTsPumpLoop(sess: SessionState, preOpened: PreOpenedTsConnection?) {
            val assembler = TsAssembler()
            var failures = 0
            val buf = ByteArray(16 * 1024)
            var pendingPreOpened = preOpened
            try {
                while (!sess.stopped &&
                    sess.linkType == LinkType.RAW_TS &&
                    System.currentTimeMillis() - sess.lastAccessMs <= IDLE_SESSION_TIMEOUT_MS
                ) {
                    val handed = pendingPreOpened
                    pendingPreOpened = null

                    val myGen: Int
                    val resp: Response
                    val finalUrl: String
                    val activeCall: Call
                    if (handed != null) {
                        if (sess.stopped ||
                            handed.generation != sess.upstreamGeneration.get() ||
                            sess.linkType != LinkType.RAW_TS
                        ) {
                            runCatching { handed.response.close() }
                            sess.activeCalls.remove(handed.call)
                            sess.activePumpCall.compareAndSet(handed.call, null)
                            assembler.markDiscontinuity()
                            continue
                        }
                        myGen = handed.generation
                        resp = handed.response
                        finalUrl = handed.finalUrl
                        activeCall = handed.call
                        sess.activePumpCall.set(handed.call)
                    } else {
                        myGen = sess.upstreamGeneration.get()
                        if (!sleepForCooldown(sess, myGen)) continue
                        if (!sess.hasServedFirstMedia.get() &&
                            System.currentTimeMillis() - sess.createdAtMs >= OPEN_BUDGET_MS
                        ) {
                            break
                        }
                        if (sess.isLinkExpired()) {
                            refreshStalkerUpstream(sess, forceRefresh = false)
                        }
                        var hit407 = false
                        val opened = try {
                            openUpstreamWithRedirects(sess, sess.currentUrl, client = streamPumpClient, trackAsPumpCall = true)
                        } catch (t: Throwable) {
                            hit407 = isProxyAuth407(t)
                            null
                        }
                        if (sess.stopped || myGen != sess.upstreamGeneration.get() || sess.linkType != LinkType.RAW_TS) {
                            opened?.let { o ->
                                runCatching { o.response.close() }
                                sess.activeCalls.remove(o.call)
                                sess.activePumpCall.compareAndSet(o.call, null)
                            }
                            assembler.markDiscontinuity()
                            continue
                        }
                        if (opened == null) {
                            failures++
                            if (!sess.hasServedFirstMedia.get() &&
                                System.currentTimeMillis() - sess.createdAtMs >= OPEN_REFRESH_CUTOFF_MS
                            ) {
                                break
                            }
                            if (hit407) {
                                markThrottleOrAuthHit(sess, 407)
                                refreshStalkerUpstream(sess, forceRefresh = true)
                                sleepForCooldown(sess, myGen)
                            } else {
                                refreshStalkerUpstream(sess, forceRefresh = failures >= 2)
                                Thread.sleep((200L * failures.coerceAtMost(5)))
                            }
                            continue
                        }
                        resp = opened.response
                        finalUrl = opened.finalUrl
                        activeCall = opened.call
                    }

                    var switchedToHls = false
                    var bytesReadConn = 0L
                    try {
                        resp.use { r ->
                            if (!r.isSuccessful) {
                                failures++
                                if (isHardThrottleOrAuthStatus(r.code)) {
                                    markThrottleOrAuthHit(sess, r.code)
                                    refreshStalkerUpstream(sess, forceRefresh = true)
                                    return@use
                                }
                                refreshStalkerUpstream(sess, r.code in setOf(401, 403, 410, 458) || failures >= 2)
                                if (!sess.stopped) Thread.sleep((200L * failures.coerceAtMost(5)))
                                return@use
                            }
                            clearThrottleState(sess)
                            val ct = r.header("Content-Type").orEmpty().lowercase(Locale.US)
                            if (handed == null && (ct.contains("mpegurl") || ct.contains("x-mpegurl"))) {
                                sess.currentUrl = finalUrl
                                sess.linkType = LinkType.UPSTREAM_HLS
                                switchedToHls = true
                                return@use
                            }
                            failures = 0
                            val stream = handed?.stream ?: r.body?.byteStream() ?: return@use

                            if (handed != null && handed.initialRead > 0) {
                                bytesReadConn += handed.initialRead
                                val readyInit = assembler.push(handed.initialBuf, handed.initialRead)
                                if (readyInit.isNotEmpty()) {
                                    sess.touch()
                                    pushSegmentsLocked(sess, readyInit, fromFlush = false)
                                }
                            }

                            while (!sess.stopped &&
                                myGen == sess.upstreamGeneration.get() &&
                                sess.linkType == LinkType.RAW_TS &&
                                System.currentTimeMillis() - sess.lastAccessMs <= IDLE_SESSION_TIMEOUT_MS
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
                                        sess.linkType = LinkType.UPSTREAM_HLS
                                        switchedToHls = true
                                        break
                                    }
                                }
                                bytesReadConn += n
                                val ready = assembler.push(buf, n)
                                if (ready.isNotEmpty()) {
                                    sess.touch()
                                    pushSegmentsLocked(sess, ready, fromFlush = false)
                                }
                            }
                        }
                    } finally {
                        sess.activeCalls.remove(activeCall)
                        sess.activePumpCall.compareAndSet(activeCall, null)
                    }
                    if (myGen == sess.upstreamGeneration.get()) {
                        assembler.flushReady()?.let { flushed ->
                            pushSegmentsLocked(sess, listOf(flushed), fromFlush = true)
                        }
                    }
                    assembler.markDiscontinuity()
                    if (switchedToHls || sess.stopped || sess.linkType != LinkType.RAW_TS) break
                    if (myGen != sess.upstreamGeneration.get()) {
                        failures = 0
                        continue
                    }
                    if (bytesReadConn < 32 * 1024) {
                        failures++
                    }
                    if (!sess.hasServedFirstMedia.get() &&
                        System.currentTimeMillis() - sess.createdAtMs >= OPEN_REFRESH_CUTOFF_MS
                    ) {
                        break
                    }
                    refreshStalkerUpstream(sess, forceRefresh = failures >= 2)
                    if (!sess.stopped) Thread.sleep(120L)
                }
            } finally {
                pendingPreOpened?.let {
                    runCatching { it.response.close() }
                    sess.activeCalls.remove(it.call)
                }
                sess.activePumpCall.set(null)
                synchronized(sess.ringLock) {
                    sess.pumpRunning = false
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (sess.ringLock as java.lang.Object).notifyAll()
                    Unit
                }
            }
        }

        private fun serveTsPlaylist(sess: SessionState, host: String, out: OutputStream) {
            ensureTsPumpStarted(sess)
            val nowStart = System.currentTimeMillis()
            val deadline = if (sess.hasServedFirstMedia.get()) {
                nowStart + 6_000L
            } else {
                minOf(nowStart + OPEN_BUDGET_MS, sess.createdAtMs + OPEN_BUDGET_MS)
            }
            var initialSingleSegDeadline = 0L
            while (!sess.stopped) {
                if (sess.linkType != LinkType.RAW_TS) {
                    when (sess.linkType) {
                        LinkType.UPSTREAM_HLS -> {
                            serveUpstreamPlaylist(sess, null, host, out)
                            return
                        }
                        LinkType.UNKNOWN -> {
                            writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                            return
                        }
                        LinkType.RAW_TS -> {}
                    }
                }
                val (snap, wasFlush, pumpActive, nextSeqVal) = synchronized(sess.ringLock) {
                    Quad(
                        sess.segments.toList(),
                        sess.lastPushWasFlush,
                        sess.pumpRunning,
                        sess.nextSeq
                    )
                }
                if (snap.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    if (snap.size == 1 && nextSeqVal == 1 && !wasFlush && pumpActive && snap[0].durationSec < 2.2f) {
                        if (initialSingleSegDeadline == 0L) {
                            initialSingleSegDeadline = now + 300L
                        }
                        if (now < initialSingleSegDeadline) {
                            val waitMs = (initialSingleSegDeadline - now).coerceIn(10L, 80L)
                            synchronized(sess.ringLock) {
                                if (!sess.stopped && sess.segments.size == 1 && !sess.lastPushWasFlush && sess.pumpRunning) {
                                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                                    (sess.ringLock as java.lang.Object).wait(waitMs)
                                }
                            }
                            continue
                        }
                    }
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
                    sess.hasServedFirstMedia.set(true)
                    writeResponse(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", m3u8.toByteArray(Charsets.UTF_8))
                    return
                }
                val remainingMs = deadline - System.currentTimeMillis()
                if (remainingMs <= 0L) {
                    writeSimpleStatus(out, 503, "Retry-After: 1\r\n")
                    return
                }
                synchronized(sess.ringLock) {
                    if (!sess.stopped && sess.segments.isEmpty() && sess.linkType == LinkType.RAW_TS) {
                        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                        (sess.ringLock as java.lang.Object).wait(remainingMs.coerceAtMost(200L))
                    }
                }
            }
            writeSimpleStatus(out, 410)
        }

        private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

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
                    sess.hasServedFirstMedia.set(true)
                    writeResponse(
                        out,
                        200,
                        "application/vnd.apple.mpegurl; charset=utf-8",
                        rewritten.toByteArray(Charsets.UTF_8)
                    )
                    return
                }
                // Proactive Stalkerhek 180s HLS link TTL check
                if (sess.isLinkExpired()) {
                    refreshStalkerUpstream(sess, forceRefresh = false)
                }
            }
            var target = explicitUrl ?: sess.currentUrl
            val maxAttempts = if (sess.hasServedFirstMedia.get()) 3 else 1
            for (attempt in 0 until maxAttempts) {
                if (sess.stopped) {
                    writeSimpleStatus(out, 410)
                    return
                }
                if (!sess.hasServedFirstMedia.get() &&
                    System.currentTimeMillis() - sess.createdAtMs >= OPEN_BUDGET_MS
                ) {
                    break
                }
                var hit407 = false
                val opened = try {
                    openUpstreamWithRedirects(sess, target, client = playlistHttpClient, trackAsPumpCall = false)
                } catch (t: Throwable) {
                    hit407 = isProxyAuth407(t)
                    null
                }
                if (opened == null) {
                    if (hit407) {
                        markThrottleOrAuthHit(sess, 407)
                        if (attempt + 1 < maxAttempts && refreshStalkerUpstream(sess, forceRefresh = true) && explicitUrl == null) {
                            target = sess.currentUrl
                            continue
                        }
                        break
                    }
                    if (attempt + 1 < maxAttempts && refreshStalkerUpstream(sess, attempt >= 1) && explicitUrl == null) {
                        target = sess.currentUrl
                    }
                    if (attempt + 1 < maxAttempts && !sess.stopped) Thread.sleep(120)
                    continue
                }
                val resp = opened.response
                val finalUrl = opened.finalUrl
                val trackedCall = opened.call
                var stopLoop = false
                try {
                    resp.use { r ->
                        if (r.isSuccessful) {
                            clearThrottleState(sess)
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
                                    sess.hasServedFirstMedia.set(true)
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
                                    sess.linkType = LinkType.RAW_TS
                                    serveTsPlaylist(sess, host, out)
                                    return
                                }
                            }
                        }
                        if (isHardThrottleOrAuthStatus(r.code)) {
                            markThrottleOrAuthHit(sess, r.code)
                            if (attempt + 1 < maxAttempts && refreshStalkerUpstream(sess, forceRefresh = true) && explicitUrl == null) {
                                target = sess.currentUrl
                            } else {
                                stopLoop = true
                            }
                        } else if (r.code in setOf(401, 403, 404, 410, 458) || r.code >= 500) {
                            if (attempt + 1 < maxAttempts &&
                                refreshStalkerUpstream(sess, r.code in setOf(401, 403, 458) || attempt >= 1) &&
                                explicitUrl == null
                            ) {
                                target = sess.currentUrl
                            }
                            if (attempt + 1 < maxAttempts && !sess.stopped) Thread.sleep(120)
                        }
                    }
                } finally {
                    sess.activeCalls.remove(trackedCall)
                }
                if (stopLoop) break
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
                sess.hasServedFirstMedia.set(true)
                writeResponse(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", cached.toByteArray(Charsets.UTF_8))
            } else {
                if (sess.hasServedFirstMedia.get() && !sess.stopped) {
                    executeSafely {
                        if (!sess.stopped) {
                            refreshStalkerUpstream(sess, forceRefresh = true)
                        }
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
            client: OkHttpClient = playlistHttpClient,
            trackAsPumpCall: Boolean = false
        ): OpenedUpstream {
            val ctx = sess.playbackCtx
            val portalHost = runCatching {
                URI(ctx.endpointUrl ?: ctx.portalUrl).host?.lowercase(Locale.US)
            }.getOrNull()
            val startHost = runCatching { URI(startUrl).host?.lowercase(Locale.US) }.getOrNull()
            val effectiveClient = if (!sess.hasServedFirstMedia.get()) {
                when {
                    client === streamPumpClient -> startupStreamPumpClient
                    client === playlistHttpClient -> startupPlaylistHttpClient
                    else -> client
                }
            } else {
                client
            }

            var current = startUrl
            for (hop in 0..15) {
                if (sess.stopped) {
                    throw IllegalStateException("Session stopped")
                }
                val parsedCur = runCatching { URI(current) }.getOrNull()
                val curHost = parsedCur?.host?.lowercase(Locale.US)
                val sameOrigin = curHost != null && (
                    (startHost != null && (curHost == startHost || StalkerPortalClient.sameRootDomain(curHost, startHost))) ||
                        (portalHost != null && (curHost == portalHost || StalkerPortalClient.sameRootDomain(curHost, portalHost)))
                    )
                val reqBuilder = Request.Builder().url(current).get()
                reqBuilder.header("Accept-Encoding", "identity")
                if (sameOrigin) {
                    var hasReferer = false
                    var hasOrigin = false
                    for ((k, v) in sess.headers) {
                        if (!k.equals("Host", true) &&
                            !k.equals("Connection", true) &&
                            !k.equals("Accept-Encoding", true)
                        ) {
                            if (k.equals("Referer", true)) hasReferer = true
                            if (k.equals("Origin", true)) hasOrigin = true
                            reqBuilder.header(k, v)
                        }
                    }
                    if (parsedCur != null && !parsedCur.scheme.isNullOrBlank() && !curHost.isNullOrBlank()) {
                        val originBase = buildString {
                            append(parsedCur.scheme).append("://").append(curHost)
                            if (parsedCur.port > 0) append(':').append(parsedCur.port)
                        }
                        if (!hasReferer) reqBuilder.header("Referer", "$originBase/")
                        if (!hasOrigin) reqBuilder.header("Origin", originBase)
                    }
                } else {
                    reqBuilder.header("User-Agent", sess.headers["User-Agent"] ?: "Lavf/58.76.100")
                    reqBuilder.header("Accept", "*/*")
                }
                val call = effectiveClient.newCall(reqBuilder.build())
                sess.activeCalls.add(call)
                if (trackAsPumpCall) {
                    sess.activePumpCall.set(call)
                }
                if (sess.stopped) {
                    call.cancel()
                    sess.activeCalls.remove(call)
                    if (trackAsPumpCall) sess.activePumpCall.compareAndSet(call, null)
                    throw IllegalStateException("Session stopped")
                }
                val resp = try {
                    call.execute()
                } catch (t: Throwable) {
                    sess.activeCalls.remove(call)
                    if (trackAsPumpCall) sess.activePumpCall.compareAndSet(call, null)
                    throw t
                }
                if (sess.stopped) {
                    runCatching { resp.close() }
                    call.cancel()
                    sess.activeCalls.remove(call)
                    if (trackAsPumpCall) sess.activePumpCall.compareAndSet(call, null)
                    throw IllegalStateException("Session stopped")
                }
                if (resp.isRedirect) {
                    val loc = resp.header("Location")
                    resp.close()
                    sess.activeCalls.remove(call)
                    if (trackAsPumpCall) sess.activePumpCall.compareAndSet(call, null)
                    if (!loc.isNullOrBlank()) {
                        current = runCatching { URI(current).resolve(loc).toString() }.getOrDefault(loc)
                        continue
                    }
                }
                return OpenedUpstream(resp, current, call)
            }
            throw IllegalStateException("Too many redirects")
        }

        private fun markThrottleOrAuthHit(sess: SessionState, codeOr407: Int): Long {
            val hits = sess.consecutiveThrottleHits.incrementAndGet()
            val waitMs = computeThrottleBackoffMs(codeOr407, hits)
            val until = System.currentTimeMillis() + waitMs
            if (until > sess.authOrThrottleCooldownUntilMs) {
                sess.authOrThrottleCooldownUntilMs = until
            }
            return waitMs
        }

        private fun clearThrottleState(sess: SessionState) {
            if (sess.consecutiveThrottleHits.get() != 0) {
                sess.consecutiveThrottleHits.set(0)
            }
            if (sess.authOrThrottleCooldownUntilMs != 0L) {
                sess.authOrThrottleCooldownUntilMs = 0L
            }
        }

        private fun sleepForCooldown(sess: SessionState, myGen: Int): Boolean {
            while (!sess.stopped && myGen == sess.upstreamGeneration.get() && sess.linkType == LinkType.RAW_TS) {
                val remaining = sess.authOrThrottleCooldownUntilMs - System.currentTimeMillis()
                if (remaining <= 0L) return true
                Thread.sleep(remaining.coerceAtMost(200L))
            }
            return false
        }

        private fun refreshStalkerUpstream(sess: SessionState, forceRefresh: Boolean): Boolean {
            synchronized(sess.refreshLock) {
                if (sess.stopped) return false
                val now = System.currentTimeMillis()
                if (!sess.hasServedFirstMedia.get() && now - sess.createdAtMs >= OPEN_REFRESH_CUTOFF_MS) {
                    return false
                }
                if (sess.lastRefreshAttemptMs > 0L && now - sess.lastRefreshAttemptMs < REFRESH_COOLDOWN_MS) {
                    return false
                }
                sess.lastRefreshAttemptMs = now
                val ctx = sess.playbackCtx
                val portal = ctx.toPortal()
                val item = ctx.toMediaItem()
                val preferM3u8 = sess.preferHls ||
                    sess.linkType == LinkType.UPSTREAM_HLS ||
                    LiveHlsUrlResolver.isProbablyHlsUrl(sess.currentUrl)
                val (updatedPortal, freshUrl) = StalkerPortalClient.withCancellationHandle(sess.portalCancelHandle) {
                    runCatching {
                        sharedPortalClient.resolvePlaybackUrl(
                            portal = portal,
                            item = item,
                            forceSessionRefresh = forceRefresh,
                            preferLiveM3u8 = preferM3u8
                        )
                    }.getOrNull()
                } ?: return false
                if (sess.stopped) return false
                if (freshUrl.isNullOrBlank() || !StalkerPortalClient.isValidPlayableUrl(freshUrl)) {
                    return false
                }
                val seedHeaders = StalkerPortalClient.buildStreamPlaybackHeaders(
                    portal = updatedPortal,
                    streamUrl = freshUrl,
                    includeLiveSessionAuth = true
                )
                val effectiveUrl = if (preferM3u8 && !LiveHlsUrlResolver.isProbablyHlsUrl(freshUrl)) {
                    val hlsBudget = if (sess.hasServedFirstMedia.get()) {
                        2_500L
                    } else {
                        (OPEN_BUDGET_MS - (System.currentTimeMillis() - sess.createdAtMs)).coerceIn(200L, 1_800L)
                    }
                    runCatching {
                        LiveHlsUrlResolver.resolveWithTsFallbackBlocking(
                            originalUrl = freshUrl,
                            headers = seedHeaders,
                            fullHlsEnabled = true,
                            totalBudgetMs = hlsBudget
                        ).url
                    }.getOrDefault(freshUrl)
                } else {
                    freshUrl
                }
                if (sess.stopped) return false
                val freshHeaders = if (effectiveUrl == freshUrl) {
                    seedHeaders
                } else {
                    StalkerPortalClient.buildStreamPlaybackHeaders(
                        portal = updatedPortal,
                        streamUrl = effectiveUrl,
                        includeLiveSessionAuth = true
                    )
                }
                val prevUrl = sess.currentUrl
                sess.playbackCtx = ctx.copy(
                    endpointUrl = updatedPortal.endpointUrl,
                    lastToken = updatedPortal.lastToken,
                    stbModel = updatedPortal.stbModel
                )
                sess.headers = freshHeaders
                sess.currentUrl = effectiveUrl
                sess.lastLinkResolvedMs = System.currentTimeMillis()
                if (effectiveUrl != prevUrl) {
                    clearThrottleState(sess)
                }
                return true
            }
        }

        private class TsAssembler {
            private enum class PesNalStatus { NONE, PENDING_AUD_SEI, KEYFRAME, NON_KEYFRAME }

            private var carryBuf = ByteArray(32 * 1024)
            private var carryLen = 0
            private val pktScratch = ByteArray(188)
            private val currentSeg = ByteArrayOutputStream(256 * 1024)
            private var segStartedMs = System.currentTimeMillis()
            private var waitKeyStartedMs = System.currentTimeMillis()
            private var segStartPts90k: Long = -1L
            private var lastVideoPts90k: Long = -1L
            private var nextDiscontinuity = false
            private var hasStartedKeyframe = false
            private var lastPat: ByteArray? = null
            private var lastPmt: ByteArray? = null
            private var pmtPid: Int = -1
            private var videoPid: Int = -1
            private var videoStreamType: Int = 0
            private var hasPatInCurrent = false
            private var hasPmtInCurrent = false

            // Stateful cross-packet NAL / staging state scoped strictly to video PES
            // so interleaved audio PUSI/RAI packets NEVER break multi-packet AUD/SEI -> SPS/IDR detection.
            private var stagingMode = 0 // 0 = idle, 1 = staging startup candidate, 2 = staging segment cut candidate
            private val stagedPackets = ArrayList<ByteArray>(32)
            private var stagedVideoPacketCount = 0
            private var stagedFirstPts90k: Long = -1L
            private var activePesPid: Int = -1
            private var inVideoPes = false
            private var nalZeroCount = 0
            private var sawStartCodePrefix = false

            fun markDiscontinuity() {
                nextDiscontinuity = true
                hasStartedKeyframe = false
                waitKeyStartedMs = System.currentTimeMillis()
                segStartPts90k = -1L
                lastVideoPts90k = -1L
                carryLen = 0
                currentSeg.reset()
                hasPatInCurrent = false
                hasPmtInCurrent = false
                clearStaging()
                activePesPid = -1
                inVideoPes = false
                nalZeroCount = 0
                sawStartCodePrefix = false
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

            private fun clearStaging() {
                stagingMode = 0
                stagedPackets.clear()
                stagedVideoPacketCount = 0
                stagedFirstPts90k = -1L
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
                val isKnownVideoPid = videoPid >= 0 && pid == videoPid
                val isVideoPidEligible = videoPid < 0 || isKnownVideoPid
                val isVideoPesStart = hasPayload && pusi && isVideoPesHeader(pkt, payloadOffset, isKnownVideoPid)
                val packetPts90k = if (isVideoPesStart) extractPesPts90k(pkt, payloadOffset) else -1L
                if (packetPts90k >= 0L) {
                    lastVideoPts90k = packetPts90k
                }

                // Update cross-packet ES / NAL classification strictly on the active video PID
                var nalStatus = PesNalStatus.NONE
                if (isVideoPesStart) {
                    inVideoPes = true
                    activePesPid = pid
                    nalZeroCount = 0
                    sawStartCodePrefix = false
                    val pesHeaderLen = if (payloadOffset + 8 < 188) (pkt[payloadOffset + 8].toInt() and 0xFF) else 0
                    val esStart = payloadOffset + 9 + pesHeaderLen
                    nalStatus = if (esStart < 188) {
                        scanEsBytesForNal(pkt, esStart, 188)
                    } else {
                        PesNalStatus.PENDING_AUD_SEI
                    }
                    if (isRai) {
                        nalStatus = PesNalStatus.KEYFRAME
                    }
                } else if (hasPayload && isKnownVideoPid && pusi) {
                    inVideoPes = false
                    activePesPid = -1
                    nalZeroCount = 0
                    sawStartCodePrefix = false
                } else if (hasPayload && inVideoPes && !pusi && pid == activePesPid) {
                    if (stagingMode != 0) {
                        nalStatus = scanEsBytesForNal(pkt, payloadOffset, 188)
                        if (isRai) nalStatus = PesNalStatus.KEYFRAME
                    }
                }

                // -----------------------------------------------------------------
                // Phase 1: Waiting for the first clean video keyframe (or 2.5s cap)
                // -----------------------------------------------------------------
                if (!hasStartedKeyframe) {
                    if (pid == 0x0000 || pid == pmtPid) {
                        return
                    }
                    if (isRai && isVideoPidEligible) {
                        val combined = mutableListOf<ByteArray>()
                        if (stagingMode == 1 && stagedPackets.isNotEmpty()) {
                            combined.addAll(stagedPackets)
                        }
                        combined.add(pkt.copyOf())
                        clearStaging()
                        unlockOnKeyframe(combined, stagedFirstPts90k.takeIf { it >= 0L } ?: packetPts90k, nowMs)
                        return
                    }
                    if (isVideoPesStart) {
                        clearStaging()
                        when (nalStatus) {
                            PesNalStatus.KEYFRAME -> {
                                unlockOnKeyframe(listOf(pkt.copyOf()), packetPts90k, nowMs)
                                return
                            }
                            PesNalStatus.PENDING_AUD_SEI -> {
                                stagingMode = 1
                                stagedFirstPts90k = packetPts90k
                                stagedPackets.add(pkt.copyOf())
                                stagedVideoPacketCount = 1
                                return
                            }
                            else -> {
                                if ((nowMs - waitKeyStartedMs >= 2_500L) && isVideoPidEligible) {
                                    unlockOnKeyframe(listOf(pkt.copyOf()), packetPts90k, nowMs)
                                }
                                return
                            }
                        }
                    }
                    if (stagingMode == 1) {
                        stagedPackets.add(pkt.copyOf())
                        if (pid == activePesPid) {
                            stagedVideoPacketCount++
                        }
                        if (nalStatus == PesNalStatus.KEYFRAME) {
                            val packets = stagedPackets.toList()
                            val startPts = stagedFirstPts90k
                            clearStaging()
                            unlockOnKeyframe(packets, startPts, nowMs)
                            return
                        } else if (nalStatus == PesNalStatus.NON_KEYFRAME ||
                            stagedVideoPacketCount >= MAX_STAGED_VIDEO_PACKETS ||
                            stagedPackets.size >= MAX_TOTAL_STAGED_PACKETS
                        ) {
                            clearStaging()
                        }
                    }
                    return
                }

                // -----------------------------------------------------------------
                // Phase 2: Segmenting active stream on clean ~2s IDR + PAT/PMT boundaries
                // -----------------------------------------------------------------
                val mediaElapsedMs = computeCurrentMediaElapsedMs(nowMs, packetPts90k)
                val patPmtReady = (lastPat != null && lastPmt != null) || mediaElapsedMs >= 2_000L

                if (stagingMode == 2) {
                    if (isVideoPesStart || (isVideoPidEligible && pusi && isRai && pid != 0 && pid != pmtPid)) {
                        // A brand-new video PES arrived before the staged AUD/SEI resolved -> flush cleanly
                        flushStagedIntoCurrent(nowMs, stagedFirstPts90k)
                    } else {
                        stagedPackets.add(pkt.copyOf())
                        if (pid == activePesPid) {
                            stagedVideoPacketCount++
                        }
                        when {
                            nalStatus == PesNalStatus.KEYFRAME -> {
                                val cutPts = stagedFirstPts90k.takeIf { it >= 0L } ?: packetPts90k
                                val packets = stagedPackets.toList()
                                clearStaging()
                                finalizeSegment(cutPts)?.let { out.add(it) }
                                beginSegmentWithPackets(packets, cutPts, nowMs)
                                return
                            }
                            nalStatus == PesNalStatus.NON_KEYFRAME ||
                                stagedVideoPacketCount >= MAX_STAGED_VIDEO_PACKETS ||
                                stagedPackets.size >= MAX_TOTAL_STAGED_PACKETS -> {
                                flushStagedIntoCurrent(nowMs, stagedFirstPts90k)
                                return
                            }
                            else -> return
                        }
                    }
                }

                val curSize = currentSeg.size()
                val minPtsElapsed = 1_600L
                val isCleanKeyBoundary = (isRai && isVideoPidEligible) ||
                    (isVideoPesStart && nalStatus == PesNalStatus.KEYFRAME)
                val isCutCandidate = isVideoPesStart && nalStatus == PesNalStatus.PENDING_AUD_SEI

                val canTryCut = patPmtReady && curSize >= 188 * 20
                val forceCutSizeCap = curSize >= 3_500_000 && isVideoPidEligible && pusi
                val hardOomCut = curSize >= 6_000_000
                val emergencyCut = mediaElapsedMs >= 4_500L && isVideoPidEligible && pusi

                if (canTryCut && isCutCandidate && mediaElapsedMs >= minPtsElapsed) {
                    stagingMode = 2
                    stagedFirstPts90k = packetPts90k
                    stagedPackets.clear()
                    stagedPackets.add(pkt.copyOf())
                    stagedVideoPacketCount = 1
                    return
                }

                val shouldCutImmediate = when {
                    hardOomCut -> true
                    canTryCut && forceCutSizeCap -> true
                    canTryCut && mediaElapsedMs >= minPtsElapsed && isCleanKeyBoundary -> true
                    canTryCut && emergencyCut -> true
                    else -> false
                }
                if (shouldCutImmediate) {
                    finalizeSegment(packetPts90k)?.let { out.add(it) }
                }

                appendPacketToCurrent(pkt, pid, packetPts90k, nowMs)
            }

            private fun unlockOnKeyframe(packets: List<ByteArray>, startPts90k: Long, nowMs: Long) {
                hasStartedKeyframe = true
                segStartedMs = nowMs
                segStartPts90k = startPts90k
                if (startPts90k >= 0L) lastVideoPts90k = startPts90k
                for (p in packets) {
                    val pPid = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
                    appendPacketToCurrent(p, pPid, startPts90k, nowMs)
                }
            }

            private fun beginSegmentWithPackets(packets: List<ByteArray>, startPts90k: Long, nowMs: Long) {
                segStartedMs = nowMs
                segStartPts90k = startPts90k
                if (startPts90k >= 0L) lastVideoPts90k = startPts90k
                for (p in packets) {
                    val pPid = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
                    appendPacketToCurrent(p, pPid, startPts90k, nowMs)
                }
            }

            private fun flushStagedIntoCurrent(nowMs: Long, firstPts90k: Long) {
                if (stagedPackets.isEmpty()) {
                    clearStaging()
                    return
                }
                val packets = stagedPackets.toList()
                clearStaging()
                for (p in packets) {
                    val pPid = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
                    appendPacketToCurrent(p, pPid, firstPts90k, nowMs)
                }
            }

            private fun appendPacketToCurrent(pkt: ByteArray, pid: Int, packetPts90k: Long, nowMs: Long) {
                if (currentSeg.size() == 0) {
                    segStartedMs = nowMs
                    segStartPts90k = packetPts90k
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
                } else if (segStartPts90k < 0L && packetPts90k >= 0L) {
                    segStartPts90k = packetPts90k
                }
                if (pid == 0) hasPatInCurrent = true else if (pid == pmtPid) hasPmtInCurrent = true
                currentSeg.write(pkt)
            }

            private fun computeCurrentMediaElapsedMs(nowMs: Long, currentPts90k: Long): Long {
                val refPts = if (currentPts90k >= 0L) currentPts90k else lastVideoPts90k
                val ptsElapsed = ptsDeltaMs(segStartPts90k, refPts)
                if (ptsElapsed >= 0L) {
                    return ptsElapsed
                }
                return (nowMs - segStartedMs).coerceAtLeast(0L)
            }

            private fun ptsDeltaMs(startPts90k: Long, endPts90k: Long): Long {
                if (startPts90k < 0L || endPts90k < 0L) return -1L
                val mod = 1L shl 33
                val diff = (endPts90k - startPts90k + mod) % mod
                if (diff > 90_000L * 30L) return -1L
                return diff / 90L
            }

            fun flushReady(): TsSegment? {
                if (stagingMode == 2 && stagedPackets.isNotEmpty()) {
                    flushStagedIntoCurrent(System.currentTimeMillis(), stagedFirstPts90k)
                } else {
                    clearStaging()
                }
                return if (currentSeg.size() >= 188 * 10) {
                    finalizeSegment(lastVideoPts90k)
                } else {
                    currentSeg.reset()
                    null
                }
            }

            private fun finalizeSegment(endPts90k: Long = -1L): TsSegment? {
                val curSize = currentSeg.size()
                if (curSize == 0) return null
                val ptsDurMs = ptsDeltaMs(segStartPts90k, if (endPts90k >= 0L) endPts90k else lastVideoPts90k)
                val durMs = if (ptsDurMs in 500L..10_000L) {
                    ptsDurMs
                } else {
                    (System.currentTimeMillis() - segStartedMs).coerceAtLeast(500L)
                }
                val dur = (durMs / 1000f).coerceIn(0.5f, 10.0f)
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
                segStartPts90k = -1L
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

            private fun isVideoPesHeader(pkt: ByteArray, payloadOffset: Int, isKnownVideoPid: Boolean): Boolean {
                if (payloadOffset + 9 >= 188) return false
                if (pkt[payloadOffset] != 0x00.toByte() ||
                    pkt[payloadOffset + 1] != 0x00.toByte() ||
                    pkt[payloadOffset + 2] != 0x01.toByte()
                ) {
                    return false
                }
                val streamId = pkt[payloadOffset + 3].toInt() and 0xFF
                if (streamId !in 0xE0..0xEF) return false
                if (videoPid >= 0 && !isKnownVideoPid) return false
                return true
            }

            private fun extractPesPts90k(pkt: ByteArray, payloadOffset: Int): Long {
                if (payloadOffset + 14 > 188) return -1L
                val ptsDtsFlags = pkt[payloadOffset + 7].toInt() and 0xC0
                if ((ptsDtsFlags and 0x80) == 0) return -1L
                val b9 = pkt[payloadOffset + 9].toLong() and 0x0EL
                val b10 = pkt[payloadOffset + 10].toLong() and 0xFFL
                val b11 = pkt[payloadOffset + 11].toLong() and 0xFEL
                val b12 = pkt[payloadOffset + 12].toLong() and 0xFFL
                val b13 = (pkt[payloadOffset + 13].toLong() and 0xFEL) ushr 1
                return (b9 shl 29) or (b10 shl 22) or (b11 shl 14) or (b12 shl 7) or b13
            }

            private fun scanEsBytesForNal(pkt: ByteArray, start: Int, end: Int): PesNalStatus {
                var result = PesNalStatus.PENDING_AUD_SEI
                var i = start
                while (i < end) {
                    val b = pkt[i].toInt() and 0xFF
                    if (sawStartCodePrefix) {
                        sawStartCodePrefix = false
                        nalZeroCount = 0
                        val classified = classifyNalUnit(b)
                        if (classified == PesNalStatus.KEYFRAME) return PesNalStatus.KEYFRAME
                        if (classified == PesNalStatus.NON_KEYFRAME) return PesNalStatus.NON_KEYFRAME
                        result = PesNalStatus.PENDING_AUD_SEI
                        i++
                        continue
                    }
                    when (b) {
                        0 -> nalZeroCount = (nalZeroCount + 1).coerceAtMost(3)
                        1 -> {
                            if (nalZeroCount >= 2) {
                                sawStartCodePrefix = true
                            }
                            nalZeroCount = 0
                        }
                        else -> nalZeroCount = 0
                    }
                    i++
                }
                return result
            }

            private fun classifyNalUnit(nalHdr: Int): PesNalStatus {
                return when (videoStreamType) {
                    0x1B -> {
                        val avcType = nalHdr and 0x1F
                        when {
                            avcType == 5 || avcType == 7 || avcType == 8 -> PesNalStatus.KEYFRAME
                            avcType in 1..4 -> PesNalStatus.NON_KEYFRAME
                            else -> PesNalStatus.PENDING_AUD_SEI
                        }
                    }
                    0x24 -> {
                        val hevcType = (nalHdr ushr 1) and 0x3F
                        when {
                            hevcType in 16..21 || hevcType == 32 || hevcType == 33 || hevcType == 34 -> PesNalStatus.KEYFRAME
                            hevcType in 0..15 -> PesNalStatus.NON_KEYFRAME
                            else -> PesNalStatus.PENDING_AUD_SEI
                        }
                    }
                    0x01, 0x02 -> {
                        when (nalHdr) {
                            0xB3, 0xB8 -> PesNalStatus.KEYFRAME
                            else -> PesNalStatus.PENDING_AUD_SEI
                        }
                    }
                    else -> {
                        val avcType = nalHdr and 0x1F
                        val hevcType = (nalHdr ushr 1) and 0x3F
                        when {
                            avcType == 5 || avcType == 7 || hevcType in 16..21 || hevcType == 32 || hevcType == 33 -> PesNalStatus.KEYFRAME
                            else -> PesNalStatus.PENDING_AUD_SEI
                        }
                    }
                }
            }

            private companion object {
                private const val MAX_STAGED_VIDEO_PACKETS = 16
                private const val MAX_TOTAL_STAGED_PACKETS = 64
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
            try {
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                out.flush()
            } catch (_: Throwable) {
                // Ignore client disconnect (Broken pipe / Connection reset)
            }
        }

        private fun writeResponse(out: OutputStream, code: Int, contentType: String, body: ByteArray) {
            val hdr = "HTTP/1.1 $code OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            try {
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                out.write(body)
                out.flush()
            } catch (_: Throwable) {
                // Ignore client disconnect (Broken pipe / Connection reset)
            }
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
            // Matching github.com/kidpoleon/stalkerhek/hls/channel.go
            private const val OPEN_BUDGET_MS = 10_000L
            private const val OPEN_REFRESH_CUTOFF_MS = 8_500L
            private const val HLS_LINK_TTL_MS = 180_000L
            private const val MEDIA_LINK_TTL_MS = 45_000L
            private const val IDLE_SESSION_TIMEOUT_MS = 120_000L
            private const val REFRESH_COOLDOWN_MS = 2_500L
            private const val AUTH_407_COOLDOWN_MS = 3_000L
            private const val AUTH_407_MAX_COOLDOWN_MS = 24_000L
            private const val THROTTLE_509_BASE_MS = 1_500L
            private const val RAPID_ZAP_SAME_HOST_GRACE_MS = 150L

            internal fun isProxyAuth407(t: Throwable?): Boolean {
                var cur = t
                var depth = 0
                while (cur != null && depth < 8) {
                    val msg = cur.message.orEmpty()
                    if (cur is java.net.ProtocolException &&
                        (msg.contains("HTTP_PROXY_AUTH", ignoreCase = true) || msg.contains("407"))
                    ) {
                        return true
                    }
                    if (msg.contains("HTTP_PROXY_AUTH", ignoreCase = true)) {
                        return true
                    }
                    cur = cur.cause
                    depth++
                }
                return false
            }

            internal fun isHardThrottleOrAuthStatus(code: Int): Boolean =
                code == 407 || code == 429 || code == 509

            internal fun computeThrottleBackoffMs(codeOr407: Int, consecutiveHits: Int): Long {
                return if (codeOr407 == 407) {
                    val shift = (consecutiveHits - 1).coerceIn(0, 3)
                    (AUTH_407_COOLDOWN_MS * (1L shl shift)).coerceAtMost(AUTH_407_MAX_COOLDOWN_MS)
                } else {
                    THROTTLE_509_BASE_MS * consecutiveHits.coerceIn(1, 3)
                }
            }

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
