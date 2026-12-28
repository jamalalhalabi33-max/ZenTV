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
}
