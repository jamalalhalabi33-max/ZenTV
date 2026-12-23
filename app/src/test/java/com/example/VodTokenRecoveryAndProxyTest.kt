package com.example

import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPlaybackContext
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.player.VodStreamProxy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VodTokenRecoveryAndProxyTest {

    @Test
    fun `VodStreamProxy seamlessly recovers across 6 mid-stream drops and HTTP 462 expiries on a single Range GET`() {
        val totalSize = 2 * 1024 * 1024 // 2 MiB
        val chunkLimit = 350 * 1024 // Kill upstream connection every ~350 KiB (simulating 30s drop + token expiry)
        val payload = ByteArray(totalSize) { i -> ((i * 31 + (i ushr 8)) and 0xFF).toByte() }

        val server = ServerSocket(0)
        val port = server.localPort
        val currentTokenId = AtomicInteger(0)
        val refreshCount = AtomicInteger(0)
        val midStreamDrops = AtomicInteger(0)
        val running = AtomicBoolean(true)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            val path = reqLine.split(" ").getOrNull(1).orEmpty()
                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }
                            val range = headers["range"]
                            val startByte = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                            val endByte = totalSize - 1
                            val out = s.getOutputStream()

                            val activeTok = "tok_${currentTokenId.get()}"
                            when {
                                path.startsWith("/play/movie.php") -> {
                                    val reqTok = path.substringAfter("play_token=", "").substringBefore('&')
                                    if (reqTok != activeTok) {
                                        out.write(
                                            ("HTTP/1.1 462 Token Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                                        )
                                        out.flush()
                                    } else {
                                        out.write(
                                            ("HTTP/1.1 302 Found\r\n" +
                                                "Location: http://127.0.0.1:$port/live/cdn/249093?t=$reqTok\r\n" +
                                                "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                                        )
                                        out.flush()
                                    }
                                }
                                path.startsWith("/live/cdn/249093") -> {
                                    val reqTok = path.substringAfter("t=", "").substringBefore('&')
                                    if (reqTok != activeTok) {
                                        out.write(
                                            ("HTTP/1.1 462 Token Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                                        )
                                        out.flush()
                                        return@use
                                    }
                                    val remaining = totalSize - startByte
                                    val respHeader = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Type: video/mp4\r\n" +
                                        "Accept-Ranges: bytes\r\n" +
                                        "Content-Range: bytes $startByte-$endByte/$totalSize\r\n" +
                                        "Content-Length: $remaining\r\n" +
                                        "Connection: keep-alive\r\n\r\n"
                                    out.write(respHeader.toByteArray())
                                    val bytesToSendBeforeKill = minOf(chunkLimit, remaining)
                                    out.write(payload, startByte, bytesToSendBeforeKill)
                                    out.flush()
                                    if (bytesToSendBeforeKill < remaining) {
                                        // Kill stream mid-transfer AND expire current token to force 462 refresh
                                        midStreamDrops.incrementAndGet()
                                        currentTokenId.compareAndSet(
                                            reqTok.removePrefix("tok_").toIntOrNull() ?: -1,
                                            (reqTok.removePrefix("tok_").toIntOrNull() ?: 0) + 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val proxy = VodStreamProxy(
            initialUrl = "http://127.0.0.1:$port/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=tok_0&type=movie",
            initialHeaders = mapOf("User-Agent" to "MAG420"),
            preferOriginalHeaders = false,
            onRefreshSource = {
                refreshCount.incrementAndGet()
                val cur = currentTokenId.get()
                "http://127.0.0.1:$port/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=tok_$cur&type=movie" to
                    mapOf("User-Agent" to "MAG420")
            }
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        try {
            val proxyUri = proxy.start()
            assertNotNull(proxyUri)

            val resp = client.newCall(
                Request.Builder().url(proxyUri.toString()).header("Range", "bytes=0-").build()
            ).execute()
            resp.use { r ->
                assertEquals(206, r.code)
                assertTrue(
                    "Proxy must add Cache-Control no-cache header",
                    r.header("Cache-Control")?.contains("no-cache", ignoreCase = true) == true
                )
                assertEquals("no-cache", r.header("Pragma"))
                val received = r.body!!.bytes()
                assertEquals(totalSize, received.size)
                assertArrayEquals("Byte-exact full payload must survive mid-stream 462 drops", payload, received)
            }
            assertTrue("Expected at least 5 mid-stream drops/refreshes, got ${midStreamDrops.get()}", midStreamDrops.get() >= 5)
            assertTrue("Expected proxy to invoke onRefreshSource >= 5 times, got ${refreshCount.get()}", refreshCount.get() >= 5)
        } finally {
            running.set(false)
            proxy.stop()
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `VodStreamProxy skips header toggle before refreshing HTTP 462 and does not cache unredirected play_php URL`() {
        val server = ServerSocket(0)
        val port = server.localPort
        val deadHits = AtomicInteger(0)
        val freshHits = AtomicInteger(0)
        val payload = ByteArray(128) { it.toByte() }
        val running = AtomicBoolean(true)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            val path = reqLine.split(" ").getOrNull(1).orEmpty()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = s.getOutputStream()
                            if (path.contains("play_token=EXPIRED")) {
                                deadHits.incrementAndGet()
                                out.write("HTTP/1.1 462 Token Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            } else {
                                freshHits.incrementAndGet()
                                out.write(
                                    ("HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Type: video/mp4\r\n" +
                                        "Content-Range: bytes 0-127/128\r\n" +
                                        "Content-Length: 128\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(payload)
                                out.flush()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val proxy = VodStreamProxy(
            initialUrl = "http://127.0.0.1:$port/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=EXPIRED&type=movie",
            initialHeaders = mapOf("User-Agent" to "MAG254", "X-User-Agent" to "Model: MAG254; Link: WiFi"),
            preferOriginalHeaders = false,
            onRefreshSource = {
                "http://127.0.0.1:$port/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=FRESH_1&type=movie" to
                    mapOf("User-Agent" to "MAG254")
            }
        )
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

        try {
            val uri = proxy.start()!!
            val resp = client.newCall(Request.Builder().url(uri.toString()).header("Range", "bytes=0-127").build()).execute()
            resp.use { r ->
                assertEquals(206, r.code)
                assertEquals(128, r.body!!.bytes().size)
            }
            assertEquals("HTTP 462 must refresh token immediately on first failure without hitting dead token twice", 1, deadHits.get())
            assertEquals(1, freshHits.get())
            assertNull("Direct /play/movie.php without 302 redirect must not be cached as resolved CDN URL", proxy.getResolvedUpstreamUrl())
        } finally {
            running.set(false)
            proxy.stop()
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `StalkerPlaybackContext preserves episode fields and resolvePlaybackUrl refreshes stale VOD play_token`() {
        val portal = StalkerPortal(
            id = "p_vod",
            name = "Test Portal",
            portalUrl = "http://127.0.0.1:9",
            endpointUrl = "http://127.0.0.1:9/portal.php",
            macAddress = "00:1A:79:C1:AC:0F",
            serialNumber = "SN123",
            deviceId = "DEV123",
            lastToken = "OLD_SESS"
        )
        val ep = StalkerMediaItem(
            id = "991_ep_7",
            portalId = portal.id,
            mediaType = StalkerMediaType.SERIES,
            kind = StalkerItemKind.EPISODE,
            name = "Episode 7",
            cmd = "eyJ0eXBlIjoic2VyaWVzIiwic3RyZWFtX2lkIjoiOTkxIn0=",
            parentCmd = "series_cmd",
            categoryId = "cat_42",
            movieId = "991",
            seasonId = "12",
            seriesNumber = 7,
            streamId = "991",
            containerExtension = "mp4"
        )

        val ctx = StalkerPlaybackContext.from(
            portal = portal,
            item = ep,
            watchdogTimeoutSec = 25
        )
        val roundTripped = StalkerPlaybackContext.fromJsonString(ctx.toJsonString())!!
        val restoredItem = roundTripped.toMediaItem()
        assertEquals(StalkerMediaType.SERIES, restoredItem.mediaType)
        assertEquals(StalkerItemKind.EPISODE, restoredItem.kind)
        assertEquals(7, restoredItem.seriesNumber)
        assertEquals("991", restoredItem.movieId)
        assertEquals("12", restoredItem.seasonId)
        assertEquals("cat_42", restoredItem.categoryId)

        // Now test live-protocol mock handshake + create_link token refresh avoiding stale URL
        val server = ServerSocket(0)
        val port = server.localPort
        val handshakeCount = AtomicInteger(0)
        val running = AtomicBoolean(true)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            val path = reqLine.split(" ").getOrNull(1).orEmpty()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val body = when {
                                path.contains("action=handshake") -> {
                                    val n = handshakeCount.incrementAndGet()
                                    """{"js":{"token":"SESS_$n"}}"""
                                }
                                path.contains("action=get_profile") -> {
                                    """{"js":{"id":"1","watchdog_timeout":20}}"""
                                }
                                path.contains("action=create_link") -> {
                                    val n = handshakeCount.get()
                                    val playTok = if (n == 0) "OLD_PLAY_TOK" else "FRESH_PLAY_TOK_$n"
                                    """{"js":{"id":"249093","cmd":"ffmpeg http://127.0.0.1:$port/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=$playTok&type=movie"}}"""
                                }
                                else -> """{"js":false}"""
                            }
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                            s.getOutputStream().write(resp.toByteArray())
                            s.getOutputStream().flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = StalkerPortalClient()
            val mockPortal = portal.copy(
                portalUrl = "http://127.0.0.1:$port",
                endpointUrl = "http://127.0.0.1:$port/portal.php"
            )
            val staleUrl = "http://127.0.0.1:$port/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=OLD_PLAY_TOK&type=movie"
            val movie = StalkerMediaItem(
                id = "249093",
                portalId = mockPortal.id,
                mediaType = StalkerMediaType.VOD,
                kind = StalkerItemKind.MOVIE,
                name = "Test Movie",
                cmd = "/media/file_249093.mpg",
                movieId = "249093",
                streamId = "249093",
                containerExtension = "mp4"
            )
            val (_, freshUrl) = client.resolvePlaybackUrl(
                portal = mockPortal,
                item = movie,
                forceSessionRefresh = false,
                avoidStaleUrl = staleUrl,
                preferLiveM3u8 = false
            )
            assertNotNull(freshUrl)
            assertNotEquals(staleUrl, freshUrl)
            assertTrue("Expected refreshed play_token in $freshUrl", freshUrl!!.contains("FRESH_PLAY_TOK_"))
            assertTrue("Expected handshake to have run to escape stale play_token", handshakeCount.get() >= 1)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `Live xp1_tv expired play_token URL refreshes cleanly through VodStreamProxy and streams valid video bytes`() {
        val xp1Reachable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("xp1.tv", 80), 2500)
                true
            }
        }.getOrDefault(false)
        Assume.assumeTrue("xp1.tv:80 is unreachable from this test environment; skipping live probe", xp1Reachable)

        val expiredUrl = "http://xp1.tv:80/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=OGrYqenEtR&type=movie"
        val portalClient = StalkerPortalClient()
        val refreshes = AtomicInteger(0)

        val proxy = VodStreamProxy(
            initialUrl = expiredUrl,
            initialHeaders = mapOf("User-Agent" to "MAG420"),
            preferOriginalHeaders = false,
            onRefreshSource = {
                refreshes.incrementAndGet()
                val res = portalClient.refreshPlayUrlDirectly(expiredUrl)
                val freshPortal = res?.first
                val freshUrl = res?.second
                if (freshPortal != null && !freshUrl.isNullOrBlank()) {
                    freshUrl to StalkerPortalClient.buildStreamPlaybackHeaders(
                        portal = freshPortal,
                        streamUrl = freshUrl,
                        includeLiveSessionAuth = true
                    )
                } else {
                    null
                }
            }
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        try {
            val proxyUri = proxy.start()!!
            // 1. Fetch initial container header through VodStreamProxy using the expired URL -> must auto-detect 462, refresh token, and return 206 video bytes!
            val r1 = client.newCall(
                Request.Builder().url(proxyUri.toString()).header("Range", "bytes=0-65535").build()
            ).execute()
            r1.use { resp ->
                assertEquals(206, resp.code)
                val bytes = resp.body!!.bytes()
                assertEquals(65536, bytes.size)
                val isMp4 = bytes.size >= 8 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
                val isMkv = bytes.size >= 4 &&
                    (bytes[0].toInt() and 0xFF) == 0x1A &&
                    (bytes[1].toInt() and 0xFF) == 0x45 &&
                    (bytes[2].toInt() and 0xFF) == 0xDF &&
                    (bytes[3].toInt() and 0xFF) == 0xA3
                val isTs = bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == 0x47
                assertTrue(
                    "Expected valid MP4/MKV/TS container magic header, got %02X %02X %02X %02X %02X %02X %02X %02X".format(
                        bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7]
                    ),
                    isMp4 || isMkv || isTs
                )
            }
            assertEquals("Expired OGrYqenEtR token must trigger exactly one live refresh", 1, refreshes.get())
            val cachedCdn = proxy.getResolvedUpstreamUrl()
            assertNotNull("Redirected edge CDN URL should now be cached", cachedCdn)
            assertTrue("Cached URL should point to edge stream, not play/movie.php", !cachedCdn!!.contains("play/movie.php"))

            // 2. Forward-seek simulation (1 MiB in): must hit cached CDN URL directly without extra token refresh
            val r2 = client.newCall(
                Request.Builder().url(proxyUri.toString()).header("Range", "bytes=1048576-1114111").build()
            ).execute()
            r2.use { resp ->
                assertEquals(206, resp.code)
                val seekBytes = resp.body!!.bytes()
                assertEquals(65536, seekBytes.size)
            }
            assertEquals("Forward seek must reuse cached CDN without extra refresh", 1, refreshes.get())
        } finally {
            proxy.stop()
        }
    }
}
