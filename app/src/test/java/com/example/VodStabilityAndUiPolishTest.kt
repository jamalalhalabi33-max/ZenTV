package com.example

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.model.Channel
import com.example.data.model.Playlist
import com.example.player.PlayerActivity
import com.example.player.VodStreamProxy
import com.example.ui.util.ZenToast
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VodStabilityAndUiPolishTest {

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath("zentv.db")
        if (dbFile.exists()) {
            context.deleteDatabase("zentv.db")
        }
        ZenToast.dismissActiveImmediately()
        ZenToast.lastShownMessage = null
    }

    @Test
    fun `VodStreamProxy caches redirect URL across Range requests and recovers from HTTP 462 via refresh`() {
        val server = ServerSocket(0)
        val port = server.localPort
        val initialEndpointHits = AtomicInteger(0)
        val cdnV1Hits = AtomicInteger(0)
        val cdnV2Hits = AtomicInteger(0)
        val refreshed = AtomicInteger(0)
        val lastCdnV2Range = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val payload = ByteArray(100) { idx -> idx.toByte() }

        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            val parts = reqLine.split(" ")
                            val path = parts.getOrNull(1).orEmpty()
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
                            val startByte = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                            val endByte = (payload.size - 1).coerceAtLeast(startByte)
                            val out = s.getOutputStream()

                            when {
                                path.startsWith("/play/movie.php") -> {
                                    initialEndpointHits.incrementAndGet()
                                    val resp = "HTTP/1.1 302 Found\r\n" +
                                        "Location: http://127.0.0.1:$port/cdn/v1.mp4\r\n" +
                                        "Set-Cookie: sid=tok_v1; Path=/\r\n" +
                                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                    out.write(resp.toByteArray())
                                    out.flush()
                                }
                                path.startsWith("/cdn/v1.mp4") -> {
                                    val hit = cdnV1Hits.incrementAndGet()
                                    if (hit == 1) {
                                        val body = payload.copyOfRange(startByte, endByte + 1)
                                        val resp = "HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Type: video/mp4\r\n" +
                                            "Content-Range: bytes $startByte-$endByte/${payload.size}\r\n" +
                                            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                        out.write(resp.toByteArray())
                                        out.write(body)
                                        out.flush()
                                    } else {
                                        val resp = "HTTP/1.1 462 Unprocessable\r\n" +
                                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                        out.write(resp.toByteArray())
                                        out.flush()
                                    }
                                }
                                path.startsWith("/cdn/v2.mp4") -> {
                                    cdnV2Hits.incrementAndGet()
                                    lastCdnV2Range.set(range)
                                    val body = payload.copyOfRange(startByte, endByte + 1)
                                    val resp = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Type: video/mp4\r\n" +
                                        "Content-Range: bytes $startByte-$endByte/${payload.size}\r\n" +
                                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                    out.write(resp.toByteArray())
                                    out.write(body)
                                    out.flush()
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val proxy = VodStreamProxy(
            initialUrl = "http://127.0.0.1:$port/play/movie.php?token=once",
            initialHeaders = mapOf("User-Agent" to "MAG254"),
            preferOriginalHeaders = false,
            onRefreshSource = {
                refreshed.incrementAndGet()
                "http://127.0.0.1:$port/cdn/v2.mp4" to mapOf("User-Agent" to "MAG254")
            }
        )
        val client = OkHttpClient.Builder()
            .readTimeout(5, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()

        try {
            val proxyUri = proxy.start()
            assertNotNull(proxyUri)

            // First request hits play/movie.php -> 302 -> /cdn/v1.mp4
            val r1 = client.newCall(
                Request.Builder().url(proxyUri.toString()).header("Range", "bytes=0-99").build()
            ).execute()
            assertEquals(206, r1.code)
            assertEquals(100, r1.body?.bytes()?.size)
            r1.close()
            assertEquals(1, initialEndpointHits.get())
            assertEquals(1, cdnV1Hits.get())

            // Second Range request MUST NOT re-hit /play/movie.php; /cdn/v1.mp4 returns 462,
            // so proxy should transparently recover via onRefreshSource -> /cdn/v2.mp4 with bytes=40-
            val r2 = client.newCall(
                Request.Builder().url(proxyUri.toString()).header("Range", "bytes=40-99").build()
            ).execute()
            assertEquals(206, r2.code)
            val bytes2 = r2.body!!.bytes()
            assertEquals(60, bytes2.size)
            assertEquals(40.toByte(), bytes2[0])
            r2.close()

            assertEquals("Single-use play/movie.php must only be hit once", 1, initialEndpointHits.get())
            assertTrue("Expected refresh after HTTP 462", refreshed.get() >= 1)
            assertEquals(1, cdnV2Hits.get())
            assertEquals("bytes=40-99", lastCdnV2Range.get())
        } finally {
            running.set(false)
            proxy.stop()
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `PlayerActivity VOD recovers TV D-pad focus into HUD when visible and focus was lost`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uiMode = Shadows.shadowOf(ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
        uiMode.currentModeType = Configuration.UI_MODE_TYPE_TELEVISION

        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            data = Uri.parse("http://127.0.0.1:9/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Test Movie")
        }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            ShadowLooper.idleMainLooper()
            val playerView = activity.findViewById<View>(R.id.vod_player_view)
            assertNotNull(playerView)
            assertFalse("PlayerView must not steal TV D-pad focus from VOD HUD", playerView.isFocusable)

            val hudGroup = activity.findViewById<View>(R.id.vod_hud_group)
            assertNotNull(hudGroup)
            assertFalse("HUD container must not be focusable itself", hudGroup.isFocusable)

            val btnPlayPause = activity.findViewById<View>(R.id.btn_vod_play_pause)
            assertNotNull(btnPlayPause)
            // First simulate stranded/lost focus while HUD is visible -> DPAD_CENTER must recover it
            btnPlayPause.clearFocus()
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            ShadowLooper.idleMainLooper()
            assertEquals(View.VISIBLE, hudGroup.visibility)
            val focused = activity.currentFocus ?: activity.window.decorView.findFocus()
            assertNotNull("Expected a VOD HUD button to hold TV focus", focused)
            assertTrue(
                "Focused view $focused must sit inside vod_hud_group",
                focused == hudGroup || isDescendantOf(focused!!, hudGroup)
            )
            // Once focus is inside HUD, DPAD_LEFT must NOT be swallowed by focus-recovery logic
            val handledLeft = activity.getVodUiController()?.handleKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
            ) ?: true
            assertFalse("DPAD_LEFT inside visible focused HUD must pass through to Android focus search", handledLeft)
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var cur = view.parent
        while (cur is View) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    @Test
    fun `Rewind and forward 10s icons use clean single monochrome color`() {
        val rewXml = File("src/main/res/drawable/ic_rew_10.xml").readText()
        val ffwdXml = File("src/main/res/drawable/ic_ffwd_10.xml").readText()
        val colorRegex = Regex("""android:fillColor="(#[0-9A-Fa-f]{6,8})"""")
        val rewColors = colorRegex.findAll(rewXml).map { it.groupValues[1].uppercase() }.toSet()
        val ffwdColors = colorRegex.findAll(ffwdXml).map { it.groupValues[1].uppercase() }.toSet()
        assertEquals(setOf("#F4F1EA"), rewColors)
        assertEquals(setOf("#F4F1EA"), ffwdColors)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `ZenToast displays zero in-app alerts or native Android Toasts`() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        try {
            org.robolectric.shadows.ShadowToast.reset()
            ZenToast.show(activity, "Channel didn't respond", ZenToast.LENGTH_SHORT)
            ShadowLooper.idleMainLooper()
            assertNull("All in-app alerts must be suppressed", ZenToast.lastShownMessage)

            val decor = activity.window.decorView as ViewGroup
            val toastView = (0 until decor.childCount)
                .map { decor.getChildAt(it) }
                .firstOrNull { it.tag == "zen_toast_overlay" }
            assertNull("No ZenToast overlay view should be attached to decorView", toastView)
            assertNull("No native Android Toast should be shown", org.robolectric.shadows.ShadowToast.getLatestToast())
        } finally {
            ZenToast.dismissActiveImmediately()
            activity.finish()
        }
    }

    @Test
    fun `M3U hybrid search finds prefix, mid-word substring, and Arabic variants accurately`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val plId = "pl_search_fast"
        val channels = listOf(
            Channel("c1", plId, "Mix", "beIN Sports 1 HD", null, "Sports", "http://s/1"),
            Channel("c2", plId, "Mix", "Sky Premier League", null, "Sports", "http://s/2"),
            Channel("c3", plId, "Mix", "Discovery UltraScience", null, "Docs", "http://s/3"),
            Channel("c4", plId, "Mix", "الجزيرة الإخبارية", null, "News", "http://s/4")
        )
        db.insertPlaylist(Playlist(plId, "Mix", "URL", "http://x/m3u", channels.size), channels)

        // FTS4 prefix match
        val prefix = db.getChannels(plId, null, "bein")
        assertEquals(listOf("beIN Sports 1 HD"), prefix.map { it.name })

        // Mid-word substring via SQL LIKE fallback
        val midWord = db.getChannels(plId, null, "trasci")
        assertEquals(listOf("Discovery UltraScience"), midWord.map { it.name })

        // Arabic normalization (hamza-less search)
        val arabic = db.getChannels(plId, null, "الاخباريه")
        assertEquals(listOf("الجزيرة الإخبارية"), arabic.map { it.name })
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Phone portrait VOD subtitles use compact fixed sp size, borderless shadow, and side padding`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            data = Uri.parse("http://127.0.0.1:9/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Portrait Movie")
        }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            ShadowLooper.idleMainLooper()
            val pv = activity.findViewById<androidx.media3.ui.PlayerView>(R.id.vod_player_view)
            val subView = pv.subtitleView!!
            assertTrue("Portrait subtitles must use horizontal padding", subView.paddingLeft > 0 && subView.paddingRight > 0)

            val fieldType = androidx.media3.ui.SubtitleView::class.java.getDeclaredField("defaultTextSizeType").apply { isAccessible = true }
            val fieldSize = androidx.media3.ui.SubtitleView::class.java.getDeclaredField("defaultTextSize").apply { isAccessible = true }
            val fieldStyle = androidx.media3.ui.SubtitleView::class.java.getDeclaredField("style").apply { isAccessible = true }
            val sizeType = fieldType.getInt(subView)
            val sizeVal = fieldSize.getFloat(subView)
            val style = fieldStyle.get(subView) as androidx.media3.ui.CaptionStyleCompat

            assertEquals(androidx.media3.common.text.Cue.TEXT_SIZE_TYPE_ABSOLUTE, sizeType)
            assertTrue("Portrait subtitle px size should be compact (~15sp), got $sizeVal", sizeVal in 13f..20f)
            assertEquals(android.graphics.Color.TRANSPARENT, style.backgroundColor)
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w891dp-h411dp-land")
    fun `Phone landscape VOD subtitles remain untouched with fractional sizing and dark box`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            data = Uri.parse("http://127.0.0.1:9/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Landscape Movie")
        }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            ShadowLooper.idleMainLooper()
            val pv = activity.findViewById<androidx.media3.ui.PlayerView>(R.id.vod_player_view)
            val subView = pv.subtitleView!!
            assertEquals(0, subView.paddingLeft)
            assertEquals(0, subView.paddingRight)

            val fieldStyle = androidx.media3.ui.SubtitleView::class.java.getDeclaredField("style").apply { isAccessible = true }
            val style = fieldStyle.get(subView) as androidx.media3.ui.CaptionStyleCompat
            assertEquals(android.graphics.Color.argb(170, 12, 12, 12), style.backgroundColor)
            assertEquals(1_000, com.example.player.VodExoPlayerEngine.VOD_PLAYBACK_START_BUFFER_MS)
            assertEquals(1_500, com.example.player.VodExoPlayerEngine.VOD_PLAYBACK_REBUFFER_MS)
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }
}
