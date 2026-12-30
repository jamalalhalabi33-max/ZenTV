package com.example

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.matches.BeinChannelResolver
import com.example.data.model.Channel
import com.example.data.model.Playlist
import com.example.data.settings.SettingsManager
import com.example.player.MatchServerOverlayController
import com.example.player.MatchServerSpec
import com.example.player.PlayerActivity
import com.example.ui.util.ArabicTypography
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MatchServerPlayerUiTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        context.getSharedPreferences("zentv_settings", Context.MODE_PRIVATE).edit().clear().commit()
        BeinChannelResolver.clearCache()
    }

    @Test
    fun `BeinChannelResolver removes English En FR France French and TR servers without false positives`() {
        val mixed = listOf(
            "AR| BEIN SPORTS 1 4K S1",
            "AR| BEIN SPORTS 1 HEVC",
            "beIN Sports 1 Free",
            "beIN Sports 1 English",
            "beIN Sports 1 EN",
            "BEIN1_EN",
            "beIN Sports 1 [ENG]",
            "beIN Sports 1 EN2",
            "beIN Sports 1 FR",
            "beIN Sports 1.FR",
            "beIN Sports France 1",
            "beIN Sports 1 French",
            "beIN Sports 1 (FR)",
            "beIN Sports FR1",
            "beIN Sports 1 TR",
            "beIN Sports 1 TURK",
            "AR| BEIN SPORTS 1 8K S2"
        )
        val picked = BeinChannelResolver.pickAllChannelsForNumber(mixed, 1) { it }
        assertEquals(
            listOf(
                "AR| BEIN SPORTS 1 4K S1",
                "AR| BEIN SPORTS 1 HEVC",
                "beIN Sports 1 Free",
                "AR| BEIN SPORTS 1 8K S2"
            ),
            picked
        )
        assertFalse(BeinChannelResolver.isExcludedLanguage("Center Sports 1"))
        assertFalse(BeinChannelResolver.isExcludedLanguage("Africa Sports 1"))
        assertFalse(BeinChannelResolver.isExcludedLanguage("Friend Sports 1"))
        assertTrue(BeinChannelResolver.isExcludedLanguage("beIN France"))
        assertTrue(BeinChannelResolver.isExcludedLanguage("beIN English"))
    }

    @Test
    fun `resolveChannelsForMatch excludes entire English or France categories`() = runBlocking {
        val db = ZenDatabaseHelper.getInstance(context)
        val playlist = Playlist(
            id = "pl_lang_filter",
            name = "TestLang",
            sourceType = "URL",
            sourcePath = "http://test",
            channelCount = 4,
            createdAt = 1L
        )
        val channels = listOf(
            Channel("c_fr_1", playlist.id, playlist.name, "beIN Sports 1 HD", null, "beIN France", "http://x/fr1.m3u8", sortOrder = 0L),
            Channel("c_en_1", playlist.id, playlist.name, "beIN Sports 1 HD", null, "beIN English", "http://x/en1.m3u8", sortOrder = 1L),
            Channel("c_ar_1", playlist.id, playlist.name, "AR| BEIN SPORTS 1 S1", null, "beIN AR", "http://x/ar1.m3u8", sortOrder = 2L),
            Channel("c_ar_en", playlist.id, playlist.name, "beIN Sports 1 EN", null, "beIN AR", "http://x/aren1.m3u8", sortOrder = 3L)
        )
        db.insertPlaylist(playlist, channels)
        db.toggleFavoriteCategory(playlist.id, playlist.name, "beIN France", false, 1)
        db.toggleFavoriteCategory(playlist.id, playlist.name, "beIN English", false, 1)
        db.toggleFavoriteCategory(playlist.id, playlist.name, "beIN AR", false, 2)

        val resolved = BeinChannelResolver.resolveChannelsForMatch(
            db = db,
            selectedCategoryIds = listOf(
                "m3u:${db.buildFavoriteCategoryId(playlist.id, "beIN France", false)}",
                "m3u:${db.buildFavoriteCategoryId(playlist.id, "beIN English", false)}",
                "m3u:${db.buildFavoriteCategoryId(playlist.id, "beIN AR", false)}"
            ),
            channelNumber = 1
        )
        assertEquals(listOf("AR| BEIN SPORTS 1 S1"), resolved.map { it.displayName })
    }

    @Test
    fun `MatchServerSpec round trips JSON and handles random plus saved server selection`() {
        val specs = listOf(
            MatchServerSpec("m3u:1", "AR| BEIN SPORTS 1 4K S1", "beIN 4K", isM3u = true, streamUrl = "http://a/1.m3u8"),
            MatchServerSpec("stk:p1:9:ffmpeg cmd", "AR| BEIN SPORTS 1 8K S2", "beIN 8K", isM3u = false, portalId = "p1", itemId = "9", itemCmd = "ffmpeg cmd", itemName = "beIN 1 8K")
        )
        val restored = MatchServerSpec.fromJson(MatchServerSpec.specsToJson(specs))
        assertEquals(specs, restored)

        val first = MatchServerSpec.selectInitialServer(specs, null, { it.stableKey }, Random(42))
        assertNotNull(first)
        assertTrue(first!!.shouldPersist)

        val second = MatchServerSpec.selectInitialServer(specs, "stk:p1:9:ffmpeg cmd", { it.stableKey }, Random(1))
        assertEquals("stk:p1:9:ffmpeg cmd", second!!.item.stableKey)
        assertFalse(second.shouldPersist)

        val fallback = MatchServerSpec.selectInitialServer(specs, "m3u:deleted", { it.stableKey }, Random(7))
        assertNotNull(fallback)
        assertTrue(fallback!!.shouldPersist)

        val settings = SettingsManager(context)
        assertNull(settings.getSavedMatchServerKey(1))
        settings.setSavedMatchServerKey(1, "m3u:1")
        settings.setSavedMatchServerKey(2, "stk:p1:9:ffmpeg cmd")
        assertEquals("m3u:1", settings.getSavedMatchServerKey(1))
        assertEquals("stk:p1:9:ffmpeg cmd", settings.getSavedMatchServerKey(2))
        assertNull(settings.getSavedMatchServerKey(3))
    }

    @Test
    fun `collapsed overlay is pure circle with only server icon and clean headerless dot rows`() {
        val servers = (1..10).map { i ->
            MatchServerSpec("m3u:$i", "AR| BEIN SPORTS 1 4K S$i", "beIN 4K", isM3u = true, streamUrl = "http://s/$i.m3u8")
        }
        val controller = MatchServerOverlayController(
            context = context,
            isTv = true,
            channelNumber = 1,
            servers = servers,
            initialActiveKey = "m3u:1",
            onServerSelected = {}
        )
        val host = FrameLayout(context)
        controller.attachTo(host)

        val card = controller.getMorphCardForTest()
        assertEquals(0f, card.elevation, 0.01f)

        // Collapsed state is strictly a square circle containing only the server icon
        val circleGroup = controller.getCircleContentForTest() as ViewGroup
        assertEquals(1, circleGroup.childCount)
        assertEquals(controller.getCircleIconForTest(), circleGroup.getChildAt(0))
        assertEquals(View.GONE, controller.getMenuContentForTest().visibility)

        val w = controller.getMorphWidthPxForTest()
        val h = controller.getMorphHeightPxForTest()
        val r = controller.getMorphCornerRadiusPxForTest()
        assertEquals(w, h, 1f)
        assertEquals(w * 0.5f, r, 1f)

        // Expand and bind rows cleanly -> no header, no category subtitle, tiny dot + channel name, unselected bg == null
        controller.expandMenu(focusActiveRow = false)
        shadowOf(Looper.getMainLooper()).idleFor(600L, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, controller.getMenuContentForTest().visibility)

        val rv = controller.getRecyclerViewForTest()
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 300, 300)
        assertTrue(rv.childCount >= 3)

        val row0 = rv.getChildAt(0) as LinearLayout
        val row1 = rv.getChildAt(1) as LinearLayout
        assertEquals(2, row0.childCount) // dot + single title TextView
        assertEquals("BEIN SPORTS 1 4K S1", (row0.getChildAt(1) as TextView).text.toString())
        assertEquals(View.TEXT_ALIGNMENT_GRAVITY, (row0.getChildAt(1) as TextView).textAlignment)
        assertEquals(View.GONE, controller.getCircleContentForTest().visibility)
        assertEquals(0f, controller.getCircleContentForTest().alpha, 0.01f)
        assertNotNull("Active row uses subtle tinted background", row0.background)
        assertNull("Unselected row must have null background to prevent hairline line artifacts", row1.background)

        controller.collapseMenu(requestButtonFocus = false)
        shadowOf(Looper.getMainLooper()).idleFor(450L, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, controller.getCircleContentForTest().visibility)
        assertEquals(1f, controller.getCircleContentForTest().alpha, 0.02f)
    }

    @Test
    fun `arabic locale keeps overlay anchored LTR bottom-left and formats numbers as Western Latin digits`() {
        val prevLocale = Locale.getDefault()
        try {
            val arLocale = Locale("ar", "EG")
            Locale.setDefault(arLocale)
            val arConfig = Configuration(context.resources.configuration).apply {
                setLocale(arLocale)
                setLayoutDirection(arLocale)
            }
            val arContext = context.createConfigurationContext(arConfig)

            val formatted = ArabicTypography.formatLatin(arContext, R.string.player_server_menu_title, 1)
            assertEquals("beIN SPORTS 1", formatted)

            val servers = listOf(
                MatchServerSpec("m3u:1", "AR| BEIN SPORTS 1 S1", "CAT", isM3u = true, streamUrl = "http://s/1.m3u8")
            )
            val controller = MatchServerOverlayController(
                context = arContext,
                isTv = true,
                channelNumber = 1,
                servers = servers,
                initialActiveKey = "m3u:1",
                onServerSelected = {}
            )
            val host = FrameLayout(arContext).apply {
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            controller.attachTo(host)

            assertEquals(View.LAYOUT_DIRECTION_LTR, controller.rootOverlay.layoutDirection)
            assertEquals(View.LAYOUT_DIRECTION_LTR, controller.getMorphCardForTest().layoutDirection)
            val cardLp = controller.getMorphCardForTest().layoutParams as FrameLayout.LayoutParams
            assertEquals(Gravity.BOTTOM or Gravity.LEFT, cardLp.gravity)
            assertTrue(cardLp.leftMargin > 0)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun `mobile overlay toggles on outside tap morphs shape and shifts right for cutout`() {
        val servers = (1..12).map { i ->
            MatchServerSpec("m3u:$i", "AR| BEIN SPORTS 1 4K S$i", "beIN 4K", isM3u = true, streamUrl = "http://s/$i.m3u8")
        }
        var pickedKey: String? = null
        val controller = MatchServerOverlayController(
            context = context,
            isTv = false,
            channelNumber = 1,
            servers = servers,
            initialActiveKey = "m3u:1",
            onServerSelected = { pickedKey = it.stableKey }
        )
        val host = FrameLayout(context)
        controller.attachTo(host)

        val cardLp = controller.getMorphCardForTest().layoutParams as FrameLayout.LayoutParams
        val baseLeft = cardLp.leftMargin
        assertTrue(baseLeft >= (28f * context.resources.displayMetrics.density).toInt() - 1)
        assertEquals(Gravity.BOTTOM or Gravity.LEFT, cardLp.gravity)
        assertFalse(controller.isVisible())
        assertFalse(controller.isExpanded())

        controller.handleOutsideTap()
        assertTrue(controller.isVisible())
        val collapsedW = controller.getMorphWidthPxForTest()
        val collapsedH = controller.getMorphHeightPxForTest()
        val collapsedR = controller.getMorphCornerRadiusPxForTest()

        controller.expandMenu(focusActiveRow = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.isExpanded())
        val maxReasonablePx = (context.resources.displayMetrics.heightPixels * 0.65f).toInt()
        assertTrue("Menu must be capped & scrollable", controller.getExpandedHeightCapPxForTest() <= maxReasonablePx)
        shadowOf(Looper.getMainLooper()).idleFor(600L, TimeUnit.MILLISECONDS)
        assertTrue(controller.getMorphWidthPxForTest() > collapsedW)
        assertTrue(controller.getMorphHeightPxForTest() > collapsedH)
        assertTrue(collapsedR >= controller.getMorphCornerRadiusPxForTest())

        controller.handleOutsideTap()
        assertFalse(controller.isExpanded())
        assertTrue(controller.isVisible())

        controller.handleOutsideTap()
        assertFalse(controller.isVisible())

        controller.expandMenu(focusActiveRow = false)
        assertTrue(controller.onBackPressed())
        assertFalse(controller.isExpanded())
        assertFalse(controller.onBackPressed())
        assertNull(pickedKey)
    }

    @Test
    fun `tv overlay auto-hides after 2500ms closing menu to circle before shrinking away`() {
        val servers = listOf(
            MatchServerSpec("m3u:1", "AR| BEIN SPORTS 1 4K S1", "beIN 4K", isM3u = true, streamUrl = "http://s/1.m3u8"),
            MatchServerSpec("m3u:2", "AR| BEIN SPORTS 1 8K S2", "beIN 8K", isM3u = true, streamUrl = "http://s/2.m3u8")
        )
        val controller = MatchServerOverlayController(
            context = context,
            isTv = true,
            channelNumber = 1,
            servers = servers,
            initialActiveKey = "m3u:1",
            onServerSelected = {}
        )
        val host = FrameLayout(context)
        controller.attachTo(host)

        assertEquals(2_500L, controller.getAutoHideDelayMsForTest())

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(controller.isVisible())

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(controller.isExpanded())

        // Interacting at 1.5s keeps it alive past 2.5s from initial open
        shadowOf(Looper.getMainLooper()).idleFor(1_500L, TimeUnit.MILLISECONDS)
        controller.noteUserInteraction()
        shadowOf(Looper.getMainLooper()).idleFor(1_500L, TimeUnit.MILLISECONDS)
        assertTrue(controller.isExpanded())
        assertTrue(controller.isVisible())

        // Idle for full 2.5s -> collapses expanded menu back to circle first, then shrinks circle away
        shadowOf(Looper.getMainLooper()).idleFor(2_600L, TimeUnit.MILLISECONDS)
        shadowOf(Looper.getMainLooper()).runToEndOfTasks()
        assertFalse(controller.isExpanded())
        assertFalse(controller.isVisible())
    }

    @Test
    fun `warmup helper exercises opening and closing morph cleanly`() {
        MatchServerOverlayController.warmUp(context)
    }

    @Test
    fun `mobile live PlayerActivity holds black startup shutter and lays out 16_9 surface immediately without stretch`() {
        val intent = Intent(context, PlayerActivity::class.java).apply {
            data = Uri.parse("http://127.0.0.1:9/live.m3u8")
            putExtra(PlayerActivity.EXTRA_IS_VOD, false)
        }
        val actController = org.robolectric.Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = actController.get()
        try {
            val container = activity.getRootContainer()!!
            container.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, 1080, 2400)

            val shutter = activity.getLiveStartupShutterForTest()
            assertNotNull("Live startup shutter must cover surface until scaled first frame", shutter)
            assertEquals(View.VISIBLE, shutter!!.visibility)

            activity.triggerTestVideoSize(1280, 720, 1f)
            val surface = activity.getRawSurfaceView()!!
            assertEquals(1080, surface.width)
            assertEquals(607, surface.height)
        } finally {
            actController.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
