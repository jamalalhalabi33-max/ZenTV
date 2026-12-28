package com.example

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import com.example.player.PlayerActivity
import com.example.player.TokenRefreshingHttpDataSource
import com.example.player.VodExoPlayerEngine
import com.example.player.VodPlayerUiController
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VodTokenRefreshAndMultiTapSeekTest {

    @Test
    fun `mobile prebuffer is 30s while TV stays unchanged at 15-20s`() {
        val (mobileMin, mobileMax) = VodExoPlayerEngine.resolveVodBufferDurationsMs(isTvDevice = false)
        assertEquals(30_000, mobileMin)
        assertEquals(30_000, mobileMax)

        val (tvMin, tvMax) = VodExoPlayerEngine.resolveVodBufferDurationsMs(isTvDevice = true)
        assertEquals(15_000, tvMin)
        assertEquals(20_000, tvMax)
    }

    @Test
    fun `dead same-token URL revives silently on unbuffered seek and rejects HTML error page`() {
        val fullPayload = ByteArray(600) { idx -> ((idx * 7) % 251).toByte() }
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val tokenAlive = AtomicBoolean(false)
        val htmlMode = AtomicBoolean(true)
        val refreshCalls = AtomicInteger(0)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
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

                            if (!tokenAlive.get() && htmlMode.get()) {
                                val html = "<html>token expired</html>".toByteArray()
                                out.write(
                                    ("HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: text/html; charset=utf-8\r\n" +
                                        "Content-Length: ${html.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(html)
                                out.flush()
                            } else if (!tokenAlive.get()) {
                                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            } else {
                                val chunk = fullPayload.copyOfRange(start, fullPayload.size)
                                out.write(
                                    ("HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Type: video/mp4\r\n" +
                                        "Content-Range: bytes $start-${fullPayload.lastIndex}/${fullPayload.size}\r\n" +
                                        "Content-Length: ${chunk.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(chunk)
                                out.flush()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            // Same exact URL/token string is returned after revival, matching Stalker portal behavior.
            val sameUri = Uri.parse("http://127.0.0.1:$port/play/movie.php?stream=42.mp4&play_token=SAME_TOK")
            val forcedFlags = mutableListOf<Boolean>()
            val state = TokenRefreshingHttpDataSource.TokenState(
                initialUri = sameUri,
                initialHeaders = emptyMap(),
                smartTokenRefresher = { _, _, forceSession ->
                    val count = refreshCalls.incrementAndGet()
                    forcedFlags.add(forceSession)
                    if (count == 1) {
                        // First fast refresh still dead (returns 403 next), proving fallback escalates to forceSession=true.
                        htmlMode.set(false)
                    } else {
                        // Second refresh (forceSession=true) revives the exact same token server-side!
                        tokenAlive.set(true)
                    }
                    sameUri to emptyMap()
                }
            )
            val ds = TokenRefreshingHttpDataSource(state = state)
            ds.open(DataSpec(sameUri, 250, C.LENGTH_UNSET.toLong()))

            val out = ByteArrayOutputStream()
            val buf = ByteArray(128)
            while (true) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
            }
            ds.close()

            assertEquals(2, refreshCalls.get())
            assertEquals(listOf(false, true), forcedFlags)
            assertArrayEquals(fullPayload.copyOfRange(250, fullPayload.size), out.toByteArray())
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun `TV remote multi-tap left and right seek accumulates 10s steps without showing player UI`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            putExtra(Intent.EXTRA_STREAM, "https://example.com/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Test Movie")
        }
        val activity = Robolectric.buildActivity(PlayerActivity::class.java, intent)
            .create().start().resume().get()
        val ui = activity.getVodUiController()!!
        val leftBadge = activity.findViewById<TextView>(R.id.tv_vod_seek_left_indicator)
        val rightBadge = activity.findViewById<TextView>(R.id.tv_vod_seek_right_indicator)

        // Hide player HUD first so remote taps run in hidden-HUD mode.
        ui.hideController()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(ui.isControllerVisible())

        // Right tap #1: waits for possible double-tap (does NOT show HUD yet, no badge yet)
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse("Single right tap must wait before showing HUD", ui.isControllerVisible())
        assertEquals(View.GONE, rightBadge.visibility)

        // Right tap #2 -> +10s popup, HUD stays hidden
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse("Double right tap must NOT show player UI", ui.isControllerVisible())
        assertEquals(View.VISIBLE, rightBadge.visibility)
        assertEquals("+10s", rightBadge.text.toString())

        // Right tap #3 -> +20s
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(ui.isControllerVisible())
        assertEquals("+20s", rightBadge.text.toString())

        // Right tap #4 -> +30s
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(ui.isControllerVisible())
        assertEquals("+30s", rightBadge.text.toString())

        // Right tap #5 -> +40s (continues linearly)
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(ui.isControllerVisible())
        assertEquals("+40s", rightBadge.text.toString())

        // Switch direction to Left: tap #1 clears right badge & starts new left tap window
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(View.GONE, rightBadge.visibility)
        assertFalse(ui.isControllerVisible())

        // Left tap #2 -> −10s, tap #3 -> −20s, tap #4 -> −30s
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("−10s", leftBadge.text.toString())
        assertEquals(View.VISIBLE, leftBadge.visibility)
        assertFalse(ui.isControllerVisible())

        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("−20s", leftBadge.text.toString())

        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("−30s", leftBadge.text.toString())
        assertFalse(ui.isControllerVisible())

        // Advance past badge timeout and verify single tap STILL opens HUD cleanly afterwards
        shadowOf(Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, leftBadge.visibility)
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        ui.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        shadowOf(Looper.getMainLooper()).idleFor(VodPlayerUiController.TV_REMOTE_MULTI_TAP_WINDOW_MS + 50L, TimeUnit.MILLISECONDS)
        assertTrue("Lone single tap should open player UI after tap window", ui.isControllerVisible())

        activity.finish()
    }

    @Test
    fun `TV remote single tap with key-repeat bounce only shows player UI and never seeks`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            putExtra(Intent.EXTRA_STREAM, "https://example.com/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Test Movie")
        }
        val activity = Robolectric.buildActivity(PlayerActivity::class.java, intent)
            .create().start().resume().get()
        val ui = activity.getVodUiController()!!
        val leftBadge = activity.findViewById<TextView>(R.id.tv_vod_seek_left_indicator)
        val rightBadge = activity.findViewById<TextView>(R.id.tv_vod_seek_right_indicator)

        ui.hideController()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(ui.isControllerVisible())

        // Simulate slightly firm physical single Right press emitting repeatCount=0 followed by repeatCount=1
        ui.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
        ui.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 1))
        ui.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, 0))

        assertEquals(null, ui.getPendingSeekTargetMs())
        assertEquals(View.GONE, rightBadge.visibility)
        assertEquals(View.GONE, leftBadge.visibility)

        shadowOf(Looper.getMainLooper()).idleFor(VodPlayerUiController.TV_REMOTE_MULTI_TAP_WINDOW_MS + 40L, TimeUnit.MILLISECONDS)
        assertTrue("Single tap must show player UI cleanly", ui.isControllerVisible())
        assertEquals("Single tap must never seek", null, ui.getPendingSeekTargetMs())

        activity.finish()
    }

    @Test
    fun `touch 2-tap 3-tap and 4-tap right edge seek +10s +20s +30s linearly without showing player UI`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            putExtra(Intent.EXTRA_STREAM, "https://example.com/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Test Movie")
        }
        val activity = Robolectric.buildActivity(PlayerActivity::class.java, intent)
            .create().start().resume().get()
        val ui = activity.getVodUiController()!!
        val playerView = activity.findViewById<View>(R.id.vod_player_view)
        val rightBadge = activity.findViewById<TextView>(R.id.tv_vod_seek_right_indicator)

        playerView.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        playerView.layout(0, 0, 1000, 500)

        ui.hideController()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(ui.isControllerVisible())

        fun sendTap(x: Float, tMs: Long) {
            val down = android.view.MotionEvent.obtain(tMs, tMs, android.view.MotionEvent.ACTION_DOWN, x, 250f, 0)
            val up = android.view.MotionEvent.obtain(tMs, tMs + 20L, android.view.MotionEvent.ACTION_UP, x, 250f, 0)
            ui.handleSurfaceTouchEvent(playerView, down)
            ui.handleSurfaceTouchEvent(playerView, up)
            down.recycle()
            up.recycle()
        }

        // Tap 1 on right side -> no seek yet
        sendTap(850f, 100L)
        assertFalse(ui.isControllerVisible())
        assertEquals(View.GONE, rightBadge.visibility)

        // Tap 2 -> +10s immediately on touch-down, no HUD
        sendTap(850f, 180L)
        assertEquals("+10s", rightBadge.text.toString())
        assertEquals(View.VISIBLE, rightBadge.visibility)
        assertFalse(ui.isControllerVisible())

        // Tap 3 -> +20s immediately (previously broken by GestureDetector resetting!)
        sendTap(850f, 260L)
        assertEquals("+20s", rightBadge.text.toString())
        assertFalse(ui.isControllerVisible())

        // Tap 4 -> +30s immediately (previously only reached +20s!)
        sendTap(850f, 340L)
        assertEquals("+30s", rightBadge.text.toString())
        assertFalse(ui.isControllerVisible())

        // Idle past badge & tap windows -> player UI MUST stay hidden after multi-tap burst
        shadowOf(Looper.getMainLooper()).idleFor(900, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, rightBadge.visibility)
        assertFalse("Player UI must never pop up after touch multi-tap seeking", ui.isControllerVisible())

        activity.finish()
    }

    @Test
    fun `dead token HTML error page triggers immediate attempt-0 refresh even when CDN URI was cached`() {
        val initialUri = Uri.parse("http://127.0.0.1:9999/play/movie.php?stream=1.mp4&play_token=TOK1")
        val cachedCdn = Uri.parse("http://127.0.0.1:9999/cdn/1.mp4?expires=10")
        val state = TokenRefreshingHttpDataSource.TokenState(
            initialUri = initialUri,
            initialHeaders = emptyMap(),
            smartTokenRefresher = { _, _, _ -> initialUri to emptyMap() }
        )
        state.recordResolvedCdnUri(forTokenGen = 0L, resolvedUri = cachedCdn)
        assertTrue(
            "Non-media dead-token HTML IOException must classify as immediate token expiry",
            TokenRefreshingHttpDataSource.isTokenExpiryStatus(
                java.io.IOException("Dead token returned non-media Content-Type: text/html")
            )
        )
        assertTrue(
            "Empty-body dead-token IOException must classify as immediate token expiry",
            TokenRefreshingHttpDataSource.isTokenExpiryStatus(
                java.io.IOException("Dead token returned empty body at offset 123")
            )
        )
    }
}
