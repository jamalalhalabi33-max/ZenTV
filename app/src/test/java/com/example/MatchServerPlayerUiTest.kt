package com.example

import android.content.Context
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.matches.BeinChannelResolver
import com.example.data.model.Channel
import com.example.data.model.Playlist
import com.example.data.settings.SettingsManager
import com.example.player.MatchServerOverlayController
import com.example.player.MatchServerSpec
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

        // First open with no saved key -> random pick & shouldPersist = true
        val first = MatchServerSpec.selectInitialServer(specs, null, { it.stableKey }, Random(42))
        assertNotNull(first)
        assertTrue(first!!.shouldPersist)

        // Subsequent open with saved key -> deterministic reuse & shouldPersist = false
        val second = MatchServerSpec.selectInitialServer(specs, "stk:p1:9:ffmpeg cmd", { it.stableKey }, Random(1))
        assertEquals("stk:p1:9:ffmpeg cmd", second!!.item.stableKey)
        assertFalse(second.shouldPersist)

        // Saved key missing -> falls back to random pick & shouldPersist = true
        val fallback = MatchServerSpec.selectInitialServer(specs, "m3u:deleted", { it.stableKey }, Random(7))
        assertNotNull(fallback)
        assertTrue(fallback!!.shouldPersist)

        // SettingsManager persists independently per channel number
        val settings = SettingsManager(context)
        assertNull(settings.getSavedMatchServerKey(1))
        settings.setSavedMatchServerKey(1, "m3u:1")
        settings.setSavedMatchServerKey(2, "stk:p1:9:ffmpeg cmd")
        assertEquals("m3u:1", settings.getSavedMatchServerKey(1))
        assertEquals("stk:p1:9:ffmpeg cmd", settings.getSavedMatchServerKey(2))
        assertNull(settings.getSavedMatchServerKey(3))
    }

    @Test
    fun `mobile overlay toggles on outside tap morphs shape and collapses before exit`() {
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
        assertEquals(Gravity.BOTTOM or Gravity.START, cardLp.gravity)
        assertFalse(controller.isVisible())
        assertFalse(controller.isExpanded())

        // Tap anywhere outside -> shows button
        controller.handleOutsideTap()
        assertTrue(controller.isVisible())
        val collapsedW = controller.getMorphWidthPxForTest()
        val collapsedH = controller.getMorphHeightPxForTest()
        val collapsedR = controller.getMorphCornerRadiusPxForTest()

        // Expand morphs into compact scrollable menu (not as tall as 12 * 48dp = 576dp)
        controller.expandMenu(focusActiveRow = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.isExpanded())
        val maxReasonablePx = (context.resources.displayMetrics.heightPixels * 0.65f).toInt()
        assertTrue("Menu must be capped & scrollable", controller.getExpandedHeightCapPxForTest() <= maxReasonablePx)
        // Drive animation frame to settled state (Robolectric clock)
        controller.getMorphCardForTest().let {
            shadowOf(Looper.getMainLooper()).runToEndOfTasks()
        }
        assertTrue(controller.getMorphWidthPxForTest() >= collapsedW)
        assertTrue(controller.getMorphHeightPxForTest() >= collapsedH)
        assertTrue(collapsedR >= controller.getMorphCornerRadiusPxForTest())

        // Outside tap while expanded collapses menu first, keeps button visible
        controller.handleOutsideTap()
        assertFalse(controller.isExpanded())
        assertTrue(controller.isVisible())

        // Outside tap while collapsed hides button
        controller.handleOutsideTap()
        assertFalse(controller.isVisible())

        // Back closes expanded menu before closing player
        controller.expandMenu(focusActiveRow = false)
        assertTrue(controller.onBackPressed())
        assertFalse(controller.isExpanded())
        assertFalse(controller.onBackPressed())
        assertNull(pickedKey)
    }

    @Test
    fun `tv overlay reveals on any dpad press and focuses server button`() {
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

        assertFalse(controller.isVisible())
        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(controller.isVisible())

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(controller.isExpanded())

        assertTrue(controller.handleKeyDown(KeyEvent.KEYCODE_BACK))
        assertFalse(controller.isExpanded())
        assertTrue(controller.isVisible())
    }
}
