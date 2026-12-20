package com.example

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.stalker.StalkerFavorite
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPortal
import com.example.ui.adapter.FavoritesAdapter
import com.example.ui.stalker.StalkerController
import com.example.ui.util.ZenMotion
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NavigationFixesTest {

    @Before
    fun resetState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("zentv_nav_state", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun awaitCondition(timeoutMs: Long = 2000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun testPortal(id: String, name: String) = StalkerPortal(
        id = id,
        name = name,
        portalUrl = "http://portal.example.com/c/",
        endpointUrl = null,
        macAddress = "00:1A:79:11:22:33",
        serialNumber = "SN123",
        deviceId = "DEV123",
        lastToken = null
    )

    @Test
    fun stalkerFavoriteCategory_preservesCachedFavIdAndPassesFromFavoritesOnPlayback() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val portal = testPortal("p_nav_test", "Test Portal")
        db.insertStalkerPortal(portal)
        val favId = db.buildStalkerFavoriteId(portal.id, StalkerMediaType.ITV, StalkerItemKind.CATEGORY, "cat_sports")
        db.toggleStalkerFavorite(
            portal = portal,
            mediaType = StalkerMediaType.ITV,
            itemKind = StalkerItemKind.CATEGORY,
            itemId = "cat_sports",
            categoryId = "cat_sports",
            parentId = "",
            name = "Sports",
            cmd = "",
            parentCmd = "",
            seriesNumber = 0,
            logoUrl = null
        )
        val fav = StalkerFavorite(
            id = favId,
            portalId = portal.id,
            portalName = portal.name,
            mediaType = StalkerMediaType.ITV,
            itemKind = StalkerItemKind.CATEGORY,
            itemId = "cat_sports",
            categoryId = "cat_sports",
            parentId = "",
            name = "Sports",
            cmd = "",
            parentCmd = "",
            seriesNumber = 0,
            logoUrl = null,
            createdAt = 1L
        )
        val sampleChannel = StalkerMediaItem(
            id = "ch_1",
            portalId = portal.id,
            mediaType = StalkerMediaType.ITV,
            kind = StalkerItemKind.CHANNEL,
            name = "Sports 1",
            cmd = "http://stream.example.com/ch1.m3u8",
            categoryId = "cat_sports"
        )
        db.saveCachedFavoriteCategoryStalkerItems(favId, portal, listOf(sampleChannel), overwriteExisting = true)

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        val controllerField = MainActivity::class.java.getDeclaredField("stalkerController").apply { isAccessible = true }
        val controller = controllerField.get(activity) as StalkerController

        // Simulate entering the cached Stalker favorite category from Favorites
        controller.openFavorite(fav, position = 0)
        awaitCondition { controller.level == 3 && controller.returnToFavoritesOnBack }

        val exported = JSONObject(controller.exportStateJson())
        assertTrue(exported.optBoolean("returnToFavoritesOnBack", false))
        assertEquals(favId, exported.optString("showingCachedFavCategoryId", ""))

        // Verify restoreStateFromJson restores showingCachedFavCategoryId & returnToFavoritesOnBack synchronously
        val cachedField = StalkerController::class.java.getDeclaredField("showingCachedFavCategoryId").apply { isAccessible = true }
        controller.resetToRoot()
        assertFalse(controller.returnToFavoritesOnBack)
        assertEquals(null, cachedField.get(controller))

        controller.restoreStateFromJson(exported.toString(), focusGrid = true, fallbackPos = 0, fallbackId = "ch_1")
        assertTrue(controller.returnToFavoritesOnBack)
        assertEquals(favId, cachedField.get(controller))
        assertTrue(controller.adapter.hideFavoriteStars)
        awaitCondition { controller.level == 3 }

        // Verify onMediaItemActivated forwards fromFavorites=true when inside favorite category
        val activateMethod = StalkerController::class.java.getDeclaredMethod(
            "onMediaItemActivated",
            StalkerMediaItem::class.java,
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val m3uFavChannel = sampleChannel.copy(portalId = ZenDatabaseHelper.ENC_M3U_PORTAL_PREFIX + "test")
        val prefs = context.getSharedPreferences("zentv_nav_state", Context.MODE_PRIVATE)
        val lastFavField = MainActivity::class.java.getDeclaredField("lastPlayedInFavorites").apply { isAccessible = true }
        lastFavField.setBoolean(activity, false)
        activateMethod.invoke(controller, m3uFavChannel, 0)
        shadowOf(Looper.getMainLooper()).idle()
        val lastFromFav = lastFavField.getBoolean(activity) || prefs.getBoolean("nav_in_fav_tab", false)
        assertTrue("Channel played inside favorite category must keep fromFavorites=true", lastFromFav)
    }

    @Test
    fun exitingSectionToPortal_preparesReverseDrillTransitionAndWaitsForLayout() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        val controllerField = MainActivity::class.java.getDeclaredField("stalkerController").apply { isAccessible = true }
        val controller = controllerField.get(activity) as StalkerController
        val rvStalker = activity.findViewById<RecyclerView>(R.id.rv_stalker)
        val portal = testPortal("p_anim_test", "Anim Portal")

        // Open portal with restoreSectionType (simulates exiting Live TV / Movies / Shows)
        controller.openPortal(portal, restoreSectionType = StalkerMediaType.VOD)
        val pendingField = StalkerController::class.java.getDeclaredField("pendingDrillForward").apply { isAccessible = true }
        assertEquals(
            "openPortal back from section must prepare reverse drill transition",
            false,
            pendingField.get(controller)
        )
        assertEquals("rvStalker should hide stale items before DiffUtil commits", 0f, rvStalker.alpha, 0.001f)

        // Verify ZenMotion.animateDrillWhenReady defers motion while layout is requested
        rvStalker.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        )
        rvStalker.layout(0, 0, 1280, 720)
        rvStalker.requestLayout()
        assertTrue(rvStalker.isLayoutRequested)
        ZenMotion.animateDrillWhenReady(rvStalker, isTv = true, forward = false)
        assertNotNull(
            "animateDrillWhenReady must wait for pre-draw when isLayoutRequested is true",
            rvStalker.getTag(R.id.tag_pending_predraw_anim)
        )
        ZenMotion.cancelPendingPreDrawAnim(rvStalker)
    }

    @Test
    fun exitingFavoriteCategory_restoresLastOpenedCategorySelectionAndFocusTarget() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val portal = testPortal("p_fav_focus", "Focus Portal")
        db.insertStalkerPortal(portal)
        val fav1Id = db.buildStalkerFavoriteId(portal.id, StalkerMediaType.ITV, StalkerItemKind.CATEGORY, "cat_1")
        val fav2Id = db.buildStalkerFavoriteId(portal.id, StalkerMediaType.ITV, StalkerItemKind.CATEGORY, "cat_2")
        db.toggleStalkerFavorite(portal, StalkerMediaType.ITV, StalkerItemKind.CATEGORY, "cat_1", "cat_1", "", "News", "", "", 0, null)
        db.toggleStalkerFavorite(portal, StalkerMediaType.ITV, StalkerItemKind.CATEGORY, "cat_2", "cat_2", "", "Movies", "", "", 0, null)
        val fav2 = StalkerFavorite(
            id = fav2Id,
            portalId = portal.id,
            portalName = portal.name,
            mediaType = StalkerMediaType.ITV,
            itemKind = StalkerItemKind.CATEGORY,
            itemId = "cat_2",
            categoryId = "cat_2",
            parentId = "",
            name = "Movies",
            cmd = "",
            parentCmd = "",
            seriesNumber = 0,
            logoUrl = null,
            createdAt = 2L
        )

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        val resolveMethod = MainActivity::class.java.getDeclaredMethod(
            "resolveFavoriteRestorePosition",
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val rvFav = activity.findViewById<RecyclerView>(R.id.rv_favorites)
        val adapter = rvFav.adapter as FavoritesAdapter
        val expectedFav2Pos = adapter.findPositionByStalkerFavoriteId(fav2Id)
        assertTrue("Favorite category 2 should be present in FavoritesAdapter (got $expectedFav2Pos, fav1=${adapter.findPositionByStalkerFavoriteId(fav1Id)})", expectedFav2Pos >= 0)

        val resolved = resolveMethod.invoke(activity, "", fav2Id, -1) as Int
        assertEquals("Should resolve exact adapter position for last opened favorite category", expectedFav2Pos, resolved)
        assertEquals(
            "Search mode must not force an unfiltered restore position",
            RecyclerView.NO_POSITION,
            resolveMethod.invoke(activity, "query", fav2Id, expectedFav2Pos) as Int
        )

        // Simulate setting last selected fav category and triggering onReturnToFavorites via handleBack()
        val lastPosField = MainActivity::class.java.getDeclaredField("lastSelectedFavPos").apply { isAccessible = true }
        val lastIdField = MainActivity::class.java.getDeclaredField("lastSelectedFavId").apply { isAccessible = true }
        lastPosField.setInt(activity, expectedFav2Pos)
        lastIdField.set(activity, fav2Id)

        val controllerField = MainActivity::class.java.getDeclaredField("stalkerController").apply { isAccessible = true }
        val controller = controllerField.get(activity) as StalkerController
        controller.openFavorite(fav2, expectedFav2Pos)
        awaitCondition { controller.level == 3 && controller.returnToFavoritesOnBack }

        assertTrue(controller.handleBack())
        awaitCondition { activity.findViewById<View>(R.id.nav_tab_favorites).isSelected }

        val navFav = activity.findViewById<View>(R.id.nav_tab_favorites)
        assertTrue("Exiting favorite category must return to Favorites tab", navFav.isSelected)
        assertEquals(expectedFav2Pos, lastPosField.getInt(activity))
        assertEquals(fav2Id, lastIdField.get(activity))
    }

    @Test
    fun coldRestart_ignoresSavedNavigationAndOpensStarterTab() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("zentv_nav_state", Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("nav_tab", MainActivity.TAB_SETTINGS)
            .putString("nav_home_mode", "STALKER")
            .putString("nav_session_scope", "FAVORITES")
            .putBoolean("nav_awaiting_player", false)
            .commit()

        val settings = com.example.data.settings.SettingsManager(context)
        val expectedTab = settings.getStarterTab().tabIndex

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        val currentTabField = MainActivity::class.java.getDeclaredField("currentTab").apply { isAccessible = true }
        assertEquals("Cold restart must open default starter tab", expectedTab, currentTabField.getInt(activity))
        assertFalse("Stale nav_session_scope must be cleared on cold start", prefs.contains("nav_session_scope"))
        assertTrue("Animation engine should be warmed on startup", ZenMotion.isWarmedUp)
    }

    @Test
    fun favoritesSessionRestore_neverFallsBackToHomeOrStalkerPortal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("zentv_nav_state", Context.MODE_PRIVATE)
        val badStalkerState = JSONObject()
            .put("level", 3)
            .put("portalId", "missing_portal")
            .put("returnToFavoritesOnBack", true)
            .put("showingCachedFavCategoryId", "")
            .toString()
        prefs.edit()
            .putInt("nav_tab", MainActivity.TAB_HOME)
            .putString("nav_home_mode", "STALKER")
            .putString("nav_session_scope", "FAVORITES")
            .putString("nav_stalker_state", badStalkerState)
            .putBoolean("nav_awaiting_player", true)
            .commit()

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        awaitCondition { activity.findViewById<View>(R.id.nav_tab_favorites).isSelected }

        val currentTabField = MainActivity::class.java.getDeclaredField("currentTab").apply { isAccessible = true }
        assertEquals(
            "Broken Favorites session must fall back strictly to Favorites tab",
            MainActivity.TAB_FAVORITES,
            currentTabField.getInt(activity)
        )
        assertTrue(activity.findViewById<View>(R.id.nav_tab_favorites).isSelected)
        assertFalse(activity.findViewById<View>(R.id.nav_tab_home).isSelected)
    }

    @Test
    fun favoritesCacheRoundTrip_preservesSeriesNumbersFast() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val portal = testPortal("p_cache_fast", "Fast Portal")
        db.insertStalkerPortal(portal)
        val favId = "fav_fast_series"
        val items = listOf(
            StalkerMediaItem(
                id = "show_1",
                portalId = portal.id,
                mediaType = StalkerMediaType.SERIES,
                kind = StalkerItemKind.SHOW,
                name = "Fast Show",
                cmd = "/series/1",
                categoryId = "cat_s",
                seriesNumbers = listOf(1, 2, 10, 12)
            ),
            StalkerMediaItem(
                id = "ch_2",
                portalId = portal.id,
                mediaType = StalkerMediaType.ITV,
                kind = StalkerItemKind.CHANNEL,
                name = "Fast Live",
                cmd = "http://stream.example.com/live.ts",
                categoryId = "cat_l"
            )
        )
        db.saveCachedFavoriteCategoryStalkerItems(favId, portal, items, overwriteExisting = true)
        val loaded = db.getCachedFavoriteCategoryStalkerItems(favId, null)
        assertEquals(2, loaded.size)
        assertEquals(listOf(1, 2, 10, 12), loaded[0].seriesNumbers)
        assertEquals(StalkerItemKind.SHOW, loaded[0].kind)
        assertEquals(emptyList<Int>(), loaded[1].seriesNumbers)
        assertEquals(StalkerMediaType.ITV, loaded[1].mediaType)
    }
}
