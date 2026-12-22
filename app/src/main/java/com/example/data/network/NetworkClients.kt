package com.example.data.network

import com.example.player.FastDns
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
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
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
    }

    // Isolated Stalker API client matching upstream `StalkerPortalClient.defaultClient()`
    val portalClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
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
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(4, 45, TimeUnit.SECONDS))
            .build()
    }

    val matchClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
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
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    fun isPoolInitialized(): Boolean = poolInitialized

    /** Evicts only the shared background/UI pool; never tears down active portal, live, proxy, or VOD sockets. */
    fun evictAllIfInitialized() {
        if (poolInitialized) {
            runCatching { sharedConnectionPool.evictAll() }
        }
    }
}
