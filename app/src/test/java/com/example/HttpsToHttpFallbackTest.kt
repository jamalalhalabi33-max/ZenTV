package com.example

import com.example.data.network.HttpsToHttpFallbackInterceptor
import com.example.data.parser.M3uParser
import com.example.player.LiveHlsUrlResolver
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException

class HttpsToHttpFallbackTest {

    @Before
    fun setUp() {
        HttpsToHttpFallbackInterceptor.clearCacheForTest()
    }

    @After
    fun tearDown() {
        HttpsToHttpFallbackInterceptor.clearCacheForTest()
    }

    @Test
    fun fallsBackToHttpOnConnectionRefusedAndCachesHostForSubsequentHlsRequests() {
        val httpHits = AtomicInteger(0)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val httpPort = server.localPort
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        val serverThread = Thread {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    val reqLine = socket.getInputStream().bufferedReader().readLine().orEmpty()
                    val body = when {
                        reqLine.contains("index.m3u8") -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4220000\ntracks-v1a1/mono.ts.m3u8\n"
                        else -> "#EXTM3U\n#EXT-X-TARGETDURATION:10\n"
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    socket.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                    socket.close()
                    httpHits.incrementAndGet()
                } catch (_: IOException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val nowMs = AtomicLong(System.currentTimeMillis())
            val httpsAttempts = AtomicInteger(0)
            val interceptor = HttpsToHttpFallbackInterceptor(
                clockMs = { nowMs.get() },
                triggerPort = closedPort,
                fallbackPort = httpPort,
                cacheTtlMs = 60_000L,
                allowLoopbackForTest = true
            )
            val client = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .addInterceptor(interceptor)
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.isHttps) {
                        httpsAttempts.incrementAndGet()
                    }
                    chain.proceed(req)
                }
                .build()

            val masterReq = Request.Builder()
                .url("https://127.0.0.1:$closedPort/live/ar/qa/bein/bein_sport_1_fhd/index.m3u8")
                .build()
            client.newCall(masterReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("http", resp.request.url.scheme)
                assertTrue(resp.body!!.string().contains("tracks-v1a1/mono.ts.m3u8"))
            }

            // Second request (variant playlist) should skip dead HTTPS port via sticky TTL cache
            val variantReq = Request.Builder()
                .url("https://127.0.0.1:$closedPort/live/ar/qa/bein/bein_sport_1_fhd/tracks-v1a1/mono.ts.m3u8")
                .build()
            client.newCall(variantReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("http", resp.request.url.scheme)
                assertTrue(resp.body!!.string().contains("#EXT-X-TARGETDURATION:10"))
            }

            assertEquals("HTTPS port must only be tried once before caching", 1, httpsAttempts.get())
            assertEquals(2, httpHits.get())
            assertTrue(HttpsToHttpFallbackInterceptor.isHostDowngraded("127.0.0.1"))

            // After TTL expires, HTTPS is probed again
            nowMs.addAndGet(61_000L)
            client.newCall(masterReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("http", resp.request.url.scheme)
            }
            assertEquals("HTTPS port should be re-probed after TTL expiry", 2, httpsAttempts.get())
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun classifiesFallbackEligibleErrorsAccurately() {
        assertTrue(HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(ConnectException("Failed to connect: Connection refused")))
        assertTrue(HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(SSLHandshakeException("Handshake failed")))
        assertTrue(HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(SocketTimeoutException("failed to connect to host/1.2.3.4 (port 443)")))
        assertTrue(HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(IOException("wrap", ConnectException("refused"))))
        // OkHttp withConnectTimeout() throws bare SocketTimeoutException("timeout") within connect window
        assertTrue(
            HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(
                SocketTimeoutException("timeout"),
                elapsedMs = 1_820L,
                connectWindowMs = 3_000L
            )
        )
        assertTrue(
            HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(
                SocketTimeoutException(""),
                elapsedMs = 1_500L,
                connectWindowMs = 3_000L
            )
        )

        assertFalse(HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(SocketTimeoutException("Read timed out")))
        assertFalse(
            HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(
                SocketTimeoutException("timeout"),
                elapsedMs = 15_000L,
                connectWindowMs = 3_000L
            )
        )
        assertFalse(HttpsToHttpFallbackInterceptor.shouldFallbackToHttp(IOException("stream reset")))
    }

    @Test
    fun fallsBackToHttpOnFastHttpsConnectTimeoutWindow() {
        val nowMs = AtomicLong(1_000_000L)
        val httpsCalls = AtomicInteger(0)
        val httpCalls = AtomicInteger(0)
        val interceptor = HttpsToHttpFallbackInterceptor(
            clockMs = { nowMs.get() },
            triggerPort = 443,
            fallbackPort = 80,
            fastHttpsConnectTimeoutMs = 1_800,
            cacheTtlMs = 60_000L
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(interceptor)
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.isHttps) {
                    httpsCalls.incrementAndGet()
                    assertEquals(1_800, chain.connectTimeoutMillis())
                    nowMs.addAndGet(1_810L)
                    throw SocketTimeoutException("timeout")
                } else {
                    httpCalls.incrementAndGet()
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(okhttp3.ResponseBody.create(null, "#EXTM3U\n"))
                        .build()
                }
            }
            .build()

        val req = Request.Builder()
            .url("https://edge02.cdn.omxx.net/live/ar/qa/bein/bein_sport_1_fhd/index.m3u8")
            .build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("http", resp.request.url.scheme)
        }
        // Second call uses cached HTTP downgrade without touching dead HTTPS port 443
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("http", resp.request.url.scheme)
        }
        assertEquals(1, httpsCalls.get())
        assertEquals(2, httpCalls.get())
    }

    @Test
    fun doesNotFallbackOnSlowReadTimeoutOutsideConnectWindow() {
        val nowMs = AtomicLong(2_000_000L)
        val httpCalls = AtomicInteger(0)
        val interceptor = HttpsToHttpFallbackInterceptor(
            clockMs = { nowMs.get() },
            triggerPort = 443,
            fallbackPort = 80,
            fastHttpsConnectTimeoutMs = 1_800
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(interceptor)
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.isHttps) {
                    nowMs.addAndGet(15_000L)
                    throw SocketTimeoutException("timeout")
                } else {
                    httpCalls.incrementAndGet()
                    throw IOException("should not fallback on read timeout")
                }
            }
            .build()

        val req = Request.Builder()
            .url("https://healthy-tls.example.com/live/stream/index.m3u8")
            .build()
        var threw = false
        try {
            client.newCall(req).execute().close()
        } catch (_: SocketTimeoutException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, httpCalls.get())
        assertFalse(HttpsToHttpFallbackInterceptor.isHostDowngraded("healthy-tls.example.com"))
    }

    @Test
    fun m3uParserAndHlsDetectorHandleBeinSportsPlaylistEntries() {
        val m3u = buildString {
            appendLine("#EXTM3U")
            for (i in 1..9) {
                appendLine("#EXTINF:-1 tvg-name=\"beIN Sports $i\" group-title=\"beIN Sports\",beIN Sports $i")
                appendLine("https://edge02.cdn.omxx.net/live/ar/qa/bein/bein_sport_${i}_fhd/index.m3u8")
            }
        }
        val channels = M3uParser.parse(
            ByteArrayInputStream(m3u.toByteArray(Charsets.UTF_8)),
            playlistId = "bein_test",
            playlistName = "beIN"
        )
        assertEquals(9, channels.size)
        for (i in 1..9) {
            val ch = channels[i - 1]
            assertEquals("beIN Sports $i", ch.name)
            assertEquals("beIN Sports", ch.groupTitle)
            assertEquals(
                "https://edge02.cdn.omxx.net/live/ar/qa/bein/bein_sport_${i}_fhd/index.m3u8",
                ch.streamUrl
            )
            assertTrue(LiveHlsUrlResolver.isProbablyHlsUrl(ch.streamUrl))
        }
    }
}
