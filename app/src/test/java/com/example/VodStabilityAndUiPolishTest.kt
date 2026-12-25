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
import com.example.ui.util.ZenToast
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
import java.io.File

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
    fun `Phone landscape VOD subtitles use sharp black outline border and transparent background`() {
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
            assertEquals(android.graphics.Color.TRANSPARENT, style.backgroundColor)
            assertEquals(androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, style.edgeType)
            assertEquals(android.graphics.Color.BLACK, style.edgeColor)
            assertNotNull(style.typeface)
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `Portrait subtitle placement positions cues just below centered video frame`() {
        // 1080x2400 portrait screen (density 2.75), 16:9 video -> videoH = 607.5, bottom = 1503.75, +12dp (33px) = ~1536px
        val topPx = com.example.player.VodPlayerUiController.computePortraitSubtitleTopPx(
            containerWidth = 1080,
            containerHeight = 2400,
            videoWidth = 1920,
            videoHeight = 1080,
            pixelRatio = 1f,
            density = 2.75f
        )
        assertNotNull(topPx)
        assertTrue("Expected subtitles just below centered video (~1536px), got $topPx", topPx!! in 1525..1550)

        // Very tall video leaving almost no space below falls back to null (inside bottom of video)
        val fallback = com.example.player.VodPlayerUiController.computePortraitSubtitleTopPx(
            containerWidth = 1080,
            containerHeight = 1920,
            videoWidth = 1080,
            videoHeight = 1920,
            pixelRatio = 1f,
            density = 2.75f
        )
        assertNull(fallback)
    }

    @Test
    fun `Soundtrack language priority orders Turkish, Arabic, English, then others`() {
        assertEquals(0, com.example.player.VodPlayerUiController.audioLanguagePriority("tr", "Turkish"))
        assertEquals(0, com.example.player.VodPlayerUiController.audioLanguagePriority("tur", null))
        assertEquals(0, com.example.player.VodPlayerUiController.audioLanguagePriority(null, "Türkçe"))
        assertEquals(1, com.example.player.VodPlayerUiController.audioLanguagePriority("ar", "Arabic"))
        assertEquals(1, com.example.player.VodPlayerUiController.audioLanguagePriority("ara", null))
        assertEquals(1, com.example.player.VodPlayerUiController.audioLanguagePriority(null, "العربية"))
        assertEquals(2, com.example.player.VodPlayerUiController.audioLanguagePriority("en", "English"))
        assertEquals(2, com.example.player.VodPlayerUiController.audioLanguagePriority("eng", null))
        assertEquals(3, com.example.player.VodPlayerUiController.audioLanguagePriority("fr", "French"))
        assertEquals(3, com.example.player.VodPlayerUiController.audioLanguagePriority("deu", "German"))
    }

    @Test
    fun `TV progressive seek step starts at 30s and caps smoothly at 120s`() {
        assertEquals(30_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(0L))
        assertEquals(30_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(899L))
        assertEquals(45_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(900L))
        assertEquals(45_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(1_500L))
        assertEquals(60_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(2_500L))
        assertEquals(90_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(4_000L))
        assertEquals(120_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(6_000L))
        assertEquals(120_000L, com.example.player.VodPlayerUiController.computeProgressiveSeekStepMs(60_000L))

        assertEquals("+30s", com.example.player.VodPlayerUiController.formatSeekDeltaLabel(30, isForward = true))
        assertEquals("−1:30", com.example.player.VodPlayerUiController.formatSeekDeltaLabel(90, isForward = false))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Mobile VOD player hides 10s rewind and forward buttons`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            data = Uri.parse("http://127.0.0.1:9/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "Mobile Movie")
        }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            ShadowLooper.idleMainLooper()
            val btnRew = activity.findViewById<View>(R.id.btn_vod_rew)
            val btnFfwd = activity.findViewById<View>(R.id.btn_vod_ffwd)
            val btnPlayPause = activity.findViewById<View>(R.id.btn_vod_play_pause)
            assertEquals(View.GONE, btnRew.visibility)
            assertEquals(View.GONE, btnFfwd.visibility)
            assertEquals(View.VISIBLE, btnPlayPause.visibility)
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `TV VOD player keeps 10s rewind and forward buttons visible`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uiMode = Shadows.shadowOf(ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
        uiMode.currentModeType = Configuration.UI_MODE_TYPE_TELEVISION

        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            data = Uri.parse("http://127.0.0.1:9/movie.mp4")
            putExtra(PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(PlayerActivity.EXTRA_TITLE, "TV Movie")
        }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            ShadowLooper.idleMainLooper()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btn_vod_rew).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btn_vod_ffwd).visibility)
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `FocusUtils wireVisualHorizontalRow prevents D-pad inversion in LTR and RTL`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val a = View(ctx).apply { id = View.generateViewId(); isFocusable = true; visibility = View.VISIBLE; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        val b = View(ctx).apply { id = View.generateViewId(); isFocusable = true; visibility = View.VISIBLE; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        com.example.ui.util.FocusUtils.wireVisualHorizontalRow(listOf(a, b), clampEdges = true)
        assertEquals(a.id, a.nextFocusLeftId)
        assertEquals(b.id, a.nextFocusRightId)
        assertEquals(a.id, b.nextFocusLeftId)
        assertEquals(b.id, b.nextFocusRightId)

        // In RTL with unmeasured layout, first logical view sits visually on the right
        a.layoutDirection = View.LAYOUT_DIRECTION_RTL
        b.layoutDirection = View.LAYOUT_DIRECTION_RTL
        com.example.ui.util.FocusUtils.wireVisualHorizontalRow(listOf(a, b), clampEdges = true)
        assertEquals(b.id, a.nextFocusLeftId)
        assertEquals(a.id, a.nextFocusRightId)
        assertEquals(b.id, b.nextFocusLeftId)
        assertEquals(a.id, b.nextFocusRightId)
    }

    @Test
    fun `Dialog and menu layouts disable scrollbars`() {
        val layouts = listOf(
            "src/main/res/layout/dialog_vod_track_picker.xml",
            "src/main/res/layout/dialog_add_stalker_portal.xml",
            "src/main/res/layout/dialog_add_playlist.xml",
            "src/main/res/layout/dialog_favorite_options.xml",
            "src/main/res/layout/dialog_file_picker.xml",
            "src/main/res/layout/dialog_matches_source.xml",
            "src/main/res/layout/activity_main.xml"
        )
        for (path in layouts) {
            val content = File(path).readText()
            assertTrue("Expected android:scrollbars=\"none\" in $path", content.contains("""android:scrollbars="none""""))
        }
    }

    @Test
    fun `Space Grotesk font family maps regular and bold weights with full Turkish glyphs`() {
        val xml = File("src/main/res/font/space_grotesk.xml").readText()
        assertTrue(xml.contains("""@font/space_grotesk_regular"""))
        assertTrue(xml.contains("""@font/space_grotesk_bold"""))
        assertTrue(xml.contains("""fontWeight="400""""))
        assertTrue(xml.contains("""fontWeight="700""""))

        for (ttfPath in listOf(
            "src/main/res/font/space_grotesk_regular.ttf",
            "src/main/res/font/space_grotesk_bold.ttf"
        )) {
            val bytes = File(ttfPath).readBytes()
            val numTables = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
            var cmapOff = -1
            for (i in 0 until numTables) {
                val off = 12 + i * 16
                val tag = String(bytes, off, 4, Charsets.US_ASCII)
                if (tag == "cmap") {
                    cmapOff = ((bytes[off + 8].toInt() and 0xFF) shl 24) or
                        ((bytes[off + 9].toInt() and 0xFF) shl 16) or
                        ((bytes[off + 10].toInt() and 0xFF) shl 8) or
                        (bytes[off + 11].toInt() and 0xFF)
                    break
                }
            }
            assertTrue("Expected cmap table in $ttfPath", cmapOff > 0)
            fun u16(pos: Int) = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            fun s16(pos: Int) = u16(pos).toShort().toInt()
            fun u32(pos: Int) = ((bytes[pos].toInt() and 0xFF) shl 24) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val numSub = u16(cmapOff + 2)
            var subOff = -1
            for (i in 0 until numSub) {
                val pid = u16(cmapOff + 4 + i * 8)
                val eid = u16(cmapOff + 6 + i * 8)
                val rel = u32(cmapOff + 8 + i * 8)
                if (pid == 3 && eid == 1 && u16(cmapOff + rel) == 4) {
                    subOff = cmapOff + rel
                    break
                }
            }
            assertTrue("Expected Windows Unicode BMP format-4 cmap in $ttfPath", subOff > 0)
            val segCnt = u16(subOff + 6) / 2
            val endsBase = subOff + 14
            val startsBase = endsBase + segCnt * 2 + 2
            val deltasBase = startsBase + segCnt * 2
            val rangesBase = deltasBase + segCnt * 2
            for (ch in "ğĞşŞıİöÖüÜçÇ") {
                val cp = ch.code
                var gid = 0
                for (i in 0 until segCnt) {
                    val start = u16(startsBase + i * 2)
                    val end = u16(endsBase + i * 2)
                    if (cp in start..end) {
                        val rangeOff = u16(rangesBase + i * 2)
                        val delta = s16(deltasBase + i * 2)
                        gid = if (rangeOff == 0) {
                            (cp + delta) and 0xFFFF
                        } else {
                            val g = u16(rangesBase + i * 2 + rangeOff + (cp - start) * 2)
                            if (g != 0) (g + delta) and 0xFFFF else 0
                        }
                        break
                    }
                }
                assertTrue("Expected glyph for '$ch' in $ttfPath", gid > 0)
            }
        }

        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        assertNotNull(androidx.core.content.res.ResourcesCompat.getFont(ctx, R.font.space_grotesk))
        assertNotNull(androidx.core.content.res.ResourcesCompat.getFont(ctx, R.font.unbounded))
        val row = android.view.LayoutInflater.from(ctx).inflate(R.layout.item_player_row, null)
        val tvName = row.findViewById<android.widget.TextView>(R.id.tv_player_name)
        assertNotNull(tvName)
        assertNotNull(tvName.typeface)
    }

    @Test
    fun `Unbounded font family maps regular, bold, and extrabold weights with full Turkish glyphs`() {
        val xml = File("src/main/res/font/unbounded.xml").readText()
        assertTrue(xml.contains("""@font/unbounded_regular"""))
        assertTrue(xml.contains("""@font/unbounded_bold"""))
        assertTrue(xml.contains("""@font/unbounded_extrabold"""))
        assertTrue(xml.contains("""fontWeight="400""""))
        assertTrue(xml.contains("""fontWeight="700""""))
        assertTrue(xml.contains("""fontWeight="800""""))

        for (ttfPath in listOf(
            "src/main/res/font/unbounded_regular.ttf",
            "src/main/res/font/unbounded_bold.ttf",
            "src/main/res/font/unbounded_extrabold.ttf"
        )) {
            val bytes = File(ttfPath).readBytes()
            val numTables = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
            var cmapOff = -1
            for (i in 0 until numTables) {
                val off = 12 + i * 16
                val tag = String(bytes, off, 4, Charsets.US_ASCII)
                if (tag == "cmap") {
                    cmapOff = ((bytes[off + 8].toInt() and 0xFF) shl 24) or
                        ((bytes[off + 9].toInt() and 0xFF) shl 16) or
                        ((bytes[off + 10].toInt() and 0xFF) shl 8) or
                        (bytes[off + 11].toInt() and 0xFF)
                    break
                }
            }
            assertTrue("Expected cmap table in $ttfPath", cmapOff > 0)
            fun u16(pos: Int) = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            fun s16(pos: Int) = u16(pos).toShort().toInt()
            fun u32(pos: Int) = ((bytes[pos].toInt() and 0xFF) shl 24) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val numSub = u16(cmapOff + 2)
            var subOff = -1
            for (i in 0 until numSub) {
                val pid = u16(cmapOff + 4 + i * 8)
                val eid = u16(cmapOff + 6 + i * 8)
                val rel = u32(cmapOff + 8 + i * 8)
                if (pid == 3 && eid == 1 && u16(cmapOff + rel) == 4) {
                    subOff = cmapOff + rel
                    break
                }
            }
            assertTrue("Expected Windows Unicode BMP format-4 cmap in $ttfPath", subOff > 0)
            val segCnt = u16(subOff + 6) / 2
            val endsBase = subOff + 14
            val startsBase = endsBase + segCnt * 2 + 2
            val deltasBase = startsBase + segCnt * 2
            val rangesBase = deltasBase + segCnt * 2
            for (ch in "ğĞşŞıİöÖüÜçÇ") {
                val cp = ch.code
                var gid = 0
                for (i in 0 until segCnt) {
                    val start = u16(startsBase + i * 2)
                    val end = u16(endsBase + i * 2)
                    if (cp in start..end) {
                        val rangeOff = u16(rangesBase + i * 2)
                        val delta = s16(deltasBase + i * 2)
                        gid = if (rangeOff == 0) {
                            (cp + delta) and 0xFFFF
                        } else {
                            val g = u16(rangesBase + i * 2 + rangeOff + (cp - start) * 2)
                            if (g != 0) (g + delta) and 0xFFFF else 0
                        }
                        break
                    }
                }
                assertTrue("Expected glyph for '$ch' in $ttfPath", gid > 0)
            }
        }
    }
}



