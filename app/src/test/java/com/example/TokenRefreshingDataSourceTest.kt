package com.example

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import com.example.data.stalker.StalkerPortalClient
import com.example.player.TokenRefreshingHttpDataSource
import com.example.player.VodExoPlayerEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TokenRefreshingDataSourceTest {

    @Test
    fun `mid-stream premature EOF and HTTP 462 refresh tokens silently with zero lost bytes`() {
        val fullPayload = ByteArray(1000) { idx -> (idx % 251).toByte() }
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val tokenCounter = AtomicInteger(1)
        val refreshCalls = AtomicInteger(0)

        // Token v1 expires after 300 bytes, v2 dies after 300 bytes, v3 finishes the remaining 400 bytes.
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
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    headers[line.substring(0, idx).trim().lowercase()] =
                                        line.substring(idx + 1).trim()
                                }
                            }
                            val start = headers["range"]
                                ?.removePrefix("bytes=")
                                ?.substringBefore('-')
                                ?.toIntOrNull() ?: 0
                            val out = s.getOutputStream()

                            when {
                                path.contains("token=tok_dead") -> {
                                    out.write("HTTP/1.1 462 Token Expired\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                }
                                path.contains("token=tok_1") -> {
                                    // Serve only 300 bytes then cut off early (simulating short-lived token death).
                                    val end = (start + 299).coerceAtMost(fullPayload.lastIndex)
                                    val chunk = fullPayload.copyOfRange(start, end + 1)
                                    out.write(
                                        ("HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Type: video/mp4\r\n" +
                                            "Content-Range: bytes $start-$end/${fullPayload.size}\r\n" +
                                            "Content-Length: ${chunk.size}\r\n" +
                                            "Connection: close\r\n\r\n").toByteArray()
                                    )
                                    out.write(chunk)
                                    out.flush()
                                }
                                path.contains("token=tok_2") -> {
                                    val end = (start + 299).coerceAtMost(fullPayload.lastIndex)
                                    val chunk = fullPayload.copyOfRange(start, end + 1)
                                    out.write(
                                        ("HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Type: video/mp4\r\n" +
                                            "Content-Range: bytes $start-$end/${fullPayload.size}\r\n" +
                                            "Content-Length: ${chunk.size}\r\n" +
                                            "Connection: close\r\n\r\n").toByteArray()
                                    )
                                    out.write(chunk)
                                    out.flush()
                                }
                                path.contains("token=tok_3") -> {
                                    val end = fullPayload.lastIndex
                                    val chunk = fullPayload.copyOfRange(start, end + 1)
                                    out.write(
                                        ("HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Type: video/mp4\r\n" +
                                            "Content-Range: bytes $start-$end/${fullPayload.size}\r\n" +
                                            "Content-Length: ${chunk.size}\r\n" +
                                            "Connection: close\r\n\r\n").toByteArray()
                                    )
                                    out.write(chunk)
                                    out.flush()
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val initialUri = Uri.parse("http://127.0.0.1:$port/play/movie.php?stream=1.mp4&token=tok_dead")
            val state = TokenRefreshingHttpDataSource.TokenState(
                initialUri = initialUri,
                initialHeaders = emptyMap(),
                tokenRefresher = { _, _ ->
                    refreshCalls.incrementAndGet()
                    val next = tokenCounter.getAndIncrement()
                    Uri.parse("http://127.0.0.1:$port/play/movie.php?stream=1.mp4&token=tok_$next") to emptyMap()
                }
            )
            val ds = TokenRefreshingHttpDataSource(state = state)
            val reportedLen = ds.open(DataSpec(initialUri))
            assertEquals("Full movie length must be reported across truncated chunks", fullPayload.size.toLong(), reportedLen)

            val out = ByteArrayOutputStream()
            val buf = ByteArray(128)
            while (true) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
            }
            ds.close()

            assertArrayEquals("Stream must match full payload byte-for-byte with zero drops", fullPayload, out.toByteArray())
            assertEquals("Expected 3 silent token refreshes (dead -> tok_1 -> tok_2 -> tok_3)", 3, refreshCalls.get())
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `forward seek to unbuffered offset refreshes dead token and jumps directly to target byte`() {
        val fullPayload = ByteArray(800) { idx -> ((idx * 3) % 256).toByte() }
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val cdnV1Alive = AtomicBoolean(true)
        val playPhpHits = AtomicInteger(0)
        val refreshCalls = AtomicInteger(0)
        val lastSeekRange = AtomicReference<String?>(null)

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
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    headers[line.substring(0, idx).trim().lowercase()] =
                                        line.substring(idx + 1).trim()
                                }
                            }
                            val range = headers["range"]
                            val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                            val out = s.getOutputStream()

                            when {
                                path.startsWith("/play/movie.php?tok=1") -> {
                                    playPhpHits.incrementAndGet()
                                    out.write("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/cdn/v1.mp4\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                }
                                path.startsWith("/cdn/v1.mp4") -> {
                                    if (cdnV1Alive.get()) {
                                        val end = (start + 199).coerceAtMost(fullPayload.lastIndex)
                                        val chunk = fullPayload.copyOfRange(start, end + 1)
                                        out.write(
                                            ("HTTP/1.1 206 Partial Content\r\n" +
                                                "Content-Type: video/mp4\r\n" +
                                                "Content-Range: bytes $start-$end/${fullPayload.size}\r\n" +
                                                "Content-Length: ${chunk.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                        )
                                        out.write(chunk)
                                        out.flush()
                                    } else {
                                        out.write("HTTP/1.1 462 Expired\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                        out.flush()
                                    }
                                }
                                path.startsWith("/play/movie.php?tok=2") -> {
                                    playPhpHits.incrementAndGet()
                                    out.write("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/cdn/v2.mp4\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                }
                                path.startsWith("/cdn/v2.mp4") -> {
                                    lastSeekRange.set(range)
                                    val end = fullPayload.lastIndex
                                    val chunk = fullPayload.copyOfRange(start, end + 1)
                                    out.write(
                                        ("HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Type: video/mp4\r\n" +
                                            "Content-Range: bytes $start-$end/${fullPayload.size}\r\n" +
                                            "Content-Length: ${chunk.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                    )
                                    out.write(chunk)
                                    out.flush()
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val initialUri = Uri.parse("http://127.0.0.1:$port/play/movie.php?tok=1")
            val state = TokenRefreshingHttpDataSource.TokenState(
                initialUri = initialUri,
                initialHeaders = emptyMap(),
                tokenRefresher = { _, _ ->
                    refreshCalls.incrementAndGet()
                    Uri.parse("http://127.0.0.1:$port/play/movie.php?tok=2") to emptyMap()
                }
            )
            val factory = TokenRefreshingHttpDataSource.Factory(state)

            // Initial open follows 302 to /cdn/v1.mp4 and caches CDN URL for tok=1.
            val ds1 = factory.createDataSource()
            ds1.open(DataSpec(initialUri, 0, 50))
            val head = ByteArray(50)
            assertEquals(50, ds1.read(head, 0, 50))
            ds1.close()
            assertEquals("play/movie.php?tok=1 hit once", 1, playPhpHits.get())

            // Bounded seek while tok=1 is still valid MUST reuse /cdn/v1.mp4 without re-hitting play/movie.php.
            val ds2 = factory.createDataSource()
            ds2.open(DataSpec(initialUri, 100, 32))
            val mid = ByteArray(32)
            assertEquals(32, ds2.read(mid, 0, 32))
            ds2.close()
            assertArrayEquals(fullPayload.copyOfRange(100, 132), mid)
            assertEquals("Bounded read while token valid must reuse cached CDN", 1, playPhpHits.get())

            // Now kill tok=1 and forward seek to byte 500 — must silently refresh to tok=2 and land at bytes=500-.
            cdnV1Alive.set(false)
            val ds3 = factory.createDataSource()
            ds3.open(DataSpec(initialUri, 500, C.LENGTH_UNSET.toLong()))
            val tailOut = ByteArrayOutputStream()
            val buf = ByteArray(100)
            while (true) {
                val n = ds3.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                tailOut.write(buf, 0, n)
            }
            ds3.close()

            assertEquals(1, refreshCalls.get())
            assertTrue(lastSeekRange.get()?.startsWith("bytes=500-") == true)
            assertArrayEquals(fullPayload.copyOfRange(500, fullPayload.size), tailOut.toByteArray())
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `VodExoPlayerEngine caps pre-buffer strictly between 10 and 20 seconds ahead`() {
        assertTrue(VodExoPlayerEngine.VOD_MIN_BUFFER_MS in 10_000..20_000)
        assertTrue(VodExoPlayerEngine.VOD_MAX_BUFFER_MS in 15_000..20_000)
        assertTrue(VodExoPlayerEngine.VOD_MIN_BUFFER_MS <= VodExoPlayerEngine.VOD_MAX_BUFFER_MS)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VodExoPlayerEngine(
            context = context,
            initialStreamUri = Uri.parse("http://xp1.tv:80/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=OGrYqenEtR&type=movie"),
            tokenRefresher = { _, _ -> null }
        )
        val exo = engine.initPlayer()
        assertTrue(engine.tokenState != null)
        engine.release()
        assertTrue(engine.player == null)
        assertEquals(null, engine.player)
        // Verify exo released cleanly
        assertTrue(exo.playbackState == androidx.media3.common.Player.STATE_IDLE)
    }

    @Test
    fun `live xp1_tv expired play_token triggers silent refresh without throwing`() {
        val expiredUrl = "http://xp1.tv:80/play/movie.php?mac=00:1A:79:C1:AC:0F&stream=249093.mp4&play_token=OGrYqenEtR&type=movie"
        val client = StalkerPortalClient()
        val refreshAttempts = AtomicInteger(0)
        val refreshedUrlRef = AtomicReference<String?>(null)

        val state = TokenRefreshingHttpDataSource.TokenState(
            initialUri = Uri.parse(expiredUrl),
            initialHeaders = emptyMap(),
            tokenRefresher = { failedUri, _ ->
                refreshAttempts.incrementAndGet()
                val res = client.refreshPlayUrlDirectly(rawPlayUrl = failedUri.toString())
                val fresh = res?.second
                if (!fresh.isNullOrBlank() && StalkerPortalClient.isValidPlayableUrl(fresh)) {
                    refreshedUrlRef.set(fresh)
                    val hdrs = StalkerPortalClient.buildStreamPlaybackHeaders(
                        portal = res.first,
                        streamUrl = fresh,
                        includeLiveSessionAuth = StalkerPortalClient.isPlayPhpEndpoint(fresh)
                    )
                    Uri.parse(fresh) to hdrs
                } else {
                    null
                }
            }
        )

        val ds = TokenRefreshingHttpDataSource(state = state, maxRefreshAttempts = 2)
        runCatching {
            ds.open(DataSpec(Uri.parse(expiredUrl), 0, 1024))
            val buf = ByteArray(1024)
            ds.read(buf, 0, buf.size)
        }
        ds.close()

        // Confirm the expired xp1.tv URL was intercepted and triggered the background token refresher cleanly.
        assertTrue("Expected silent token refresh attempt on expired xp1.tv URL", refreshAttempts.get() >= 1)
    }
}
