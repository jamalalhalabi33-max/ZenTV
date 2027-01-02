package com.example.data.network

import com.example.BuildConfig
import com.example.diagnostics.ZenLogRecorder
import com.example.player.FastDns
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Centralized OkHttp network clients for ZenTV.
 *
 * Background/UI clients (matches, EPG, translator, downloads, subtitles, images) share one
 * bounded [sharedConnectionPool] that [evictAllIfInitialized] can safely trim on backgrounding.
 *
 * Stalker portal, live playback, live HLS probing, local HLS proxy, and VOD playback each keep
 * isolated connection pools and dispatchers (matching upstream ZenTV contracts) so background
 * traffic or `MainActivity.onStop()` pool eviction never interrupts or starves active streams,
 * and portal/proxy clients use `Dns.SYSTEM` so Stalker DDNS/load-balancers never serve stale IPs.
 */
object NetworkClients {

    @Volatile
    private var poolInitialized = false

    private val sharedConnectionPool: ConnectionPool by lazy {
        poolInitialized = true
        ConnectionPool(8, 45, TimeUnit.SECONDS)
    }

    private val sharedDispatcher: Dispatcher by lazy {
        Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        }
    }

    private val vodCookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isNotEmpty()) {
                store[url.host] = cookies
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> = store[url.host] ?: emptyList()
    }

    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .dispatcher(sharedDispatcher)
            .connectionPool(sharedConnectionPool)
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.SERVER, "OkHttp/Base")) }
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
    }

    // Isolated Stalker API client with higher concurrency for fast category/search/page fetches
    val portalClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 12
            })
            .connectionPool(ConnectionPool(8, 60, TimeUnit.SECONDS))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.SERVER, "OkHttp/Portal")) }
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Dedicated Stalker playback/account client so create_link never queues behind catalog indexing
    val portalPlaybackClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .dispatcher(Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 8
            })
            .connectionPool(ConnectionPool(4, 60, TimeUnit.SECONDS))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.PLAYBACK_LIVE, "OkHttp/PortalPlay")) }
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Isolated VOD client: HTTP/1.1 avoids HTTP/2 single-stream WINDOW_UPDATE throttling on IPTV/Stalker VOD CDNs
    val vodClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .cookieJar(vodCookieJar)
            .dispatcher(Dispatcher().apply {
                maxRequests = 24
                maxRequestsPerHost = 12
            })
            .connectionPool(ConnectionPool(4, 15, TimeUnit.SECONDS))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.PLAYBACK_VOD, "OkHttp/VOD")) }
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    val subtitleClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .cookieJar(vodCookieJar)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val liveConnectionPool: ConnectionPool by lazy {
        ConnectionPool(8, 15, TimeUnit.SECONDS)
    }

    private val liveDispatcher: Dispatcher by lazy {
        Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
    }

    // Isolated live streaming client matching upstream `ZeroStreamEngine.liveSharedBaseClient`
    val liveBaseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .dispatcher(liveDispatcher)
            .connectionPool(liveConnectionPool)
            .addInterceptor(HttpsToHttpFallbackInterceptor())
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.PLAYBACK_LIVE, "OkHttp/Live")) }
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
    }

    // Isolated HLS probe client matching upstream `LiveHlsUrlResolver.probeHttpClient`
    val liveProbeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .addInterceptor(HttpsToHttpFallbackInterceptor())
            .connectTimeout(1_800L, TimeUnit.MILLISECONDS)
            .readTimeout(2_000L, TimeUnit.MILLISECONDS)
            .writeTimeout(1_800L, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    // Isolated Stalkerhek playlist client matching upstream `LocalFallbackHlsServer.playlistHttpClient`
    val proxyPlaylistClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1))
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.PROXY, "OkHttp/ProxyPlaylist")) }
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(8, 45, TimeUnit.SECONDS))
            .build()
    }

    // Isolated Stalkerhek raw TS pump client matching upstream `LocalFallbackHlsServer.streamPumpClient`
    val proxyStreamPumpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1))
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.PROXY, "OkHttp/ProxyPump")) }
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(4, 45, TimeUnit.SECONDS))
            .build()
    }


    val epgClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    val epgXmltvClient: OkHttpClient by lazy {
        epgClient.newBuilder()
            .readTimeout(14, TimeUnit.SECONDS)
            .build()
    }

    val translatorClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    val downloadClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    // Dedicated high-throughput client for bulk .zen imports (parallel across hosts, polite per-host cap)
    val bulkImportClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .dispatcher(Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 4
            })
            .connectionPool(ConnectionPool(32, 30, TimeUnit.SECONDS))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .apply { if (BuildConfig.LOG_EDITION) addInterceptor(logErrorInterceptor(ZenLogRecorder.LogCategory.SERVER, "OkHttp/Bulk")) }
            .build()
    }

    fun isPoolInitialized(): Boolean = poolInitialized

    private fun logErrorInterceptor(
        category: ZenLogRecorder.LogCategory,
        source: String
    ): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val urlSummary = "${req.method} ${req.url.host}${req.url.encodedPath}"
        try {
            val resp = chain.proceed(req)
            if (resp.code >= 400 && ZenLogRecorder.isLogging()) {
                val msg = "HTTP ${resp.code} ${resp.message} ($urlSummary)"
                if (resp.code >= 500 || resp.code == 401 || resp.code == 403 || resp.code == 404 || resp.code == 410 ||
                    resp.code == 456 || resp.code == 458 || resp.code == 461 || resp.code == 462
                ) {
                    ZenLogRecorder.error(category, source, msg)
                } else {
                    ZenLogRecorder.warn(category, source, msg)
                }
            }
            resp
        } catch (io: IOException) {
            val canceled = chain.call().isCanceled() || isIntentionalCancelException(io)
            if (!canceled && ZenLogRecorder.isLogging()) {
                ZenLogRecorder.error(category, source, "Network IO failure ($urlSummary): ${io.message}", io)
            }
            throw io
        }
    }

    internal fun isIntentionalCancelException(io: IOException): Boolean {
        val msg = io.message?.trim().orEmpty()
        return msg.equals("Canceled", ignoreCase = true) ||
            msg.equals("Socket closed", ignoreCase = true) ||
            msg.contains("Stream was reset: CANCEL", ignoreCase = true)
    }

    /** Evicts only the shared background/UI pool; never tears down active portal, live, proxy, or VOD sockets. */
    fun evictAllIfInitialized() {
        if (poolInitialized) {
            runCatching { sharedConnectionPool.evictAll() }
        }
    }
}
