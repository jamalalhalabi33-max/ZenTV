package com.example

import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.os.SystemClock
import android.widget.ImageView
import android.widget.TextView
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.matches.BeinChannelResolver
import com.example.data.matches.BeinFavoriteCategoryOption
import com.example.ui.MatchCardDrawableFactory
import com.example.ui.adapter.MatchesAdapter
import com.example.ui.dialog.MatchesSourceDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackNavigationAndPredictiveBackTest {

    @Test
    fun `manifest disables predictive back on MainActivity and PlayerActivity`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val mainBlock = manifest.substringAfter("""android:name=".MainActivity"""").substringBefore("</activity>")
        assertTrue(mainBlock.contains("""android:enableOnBackInvokedCallback="false""""))
        val playerBlock = manifest.substringAfter("""android:name=".player.PlayerActivity"""").substringBefore("</activity>")
        assertTrue(playerBlock.contains("""android:enableOnBackInvokedCallback="false""""))
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val info = ctx.packageManager.getActivityInfo(
            android.content.ComponentName(ctx, MainActivity::class.java),
            PackageManager.GET_META_DATA
        )
        assertNotNull(info)
    }

    @Test
    fun `double back exits only on second press within window at root tab`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        setField(activity, "currentTab", 1)
        setField(activity, "browseLevel", 0)
        setField(activity, "returnedFromPlayerElapsedMs", -10_000L)

        // First back press at root shows toast and does NOT finish.
        activity.onBackPressedDispatcher.onBackPressed()
        assertFalse(activity.isFinishing)

        // Past the 2000ms window resets and does NOT finish.
        shadowOf(Looper.getMainLooper()).idleFor(2500, TimeUnit.MILLISECONDS)
        setField(activity, "lastBackExitPressMs", SystemClock.elapsedRealtime() - 2500L)
        activity.onBackPressedDispatcher.onBackPressed()
        assertFalse(activity.isFinishing)

        // Second back press within 2000ms finishes the activity.
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `sanitizeCategorySubtitle strips portal and playlist URLs while preserving friendly names`() {
        assertEquals("", BeinChannelResolver.sanitizeCategorySubtitle("http://line.example.com:8080/c/"))
        assertEquals("", BeinChannelResolver.sanitizeCategorySubtitle("https://portal.tv/stalker_portal"))
        assertEquals("", BeinChannelResolver.sanitizeCategorySubtitle("www.example.com"))
        assertEquals("", BeinChannelResolver.sanitizeCategorySubtitle("192.168.1.50:8080"))
        assertEquals("", BeinChannelResolver.sanitizeCategorySubtitle("line.server.net:8000/get.php"))
        assertEquals("Primary IPTV", BeinChannelResolver.sanitizeCategorySubtitle("Primary IPTV"))
        assertEquals("", BeinChannelResolver.sanitizeCategorySubtitle("   "))
    }

    @Test
    fun `matches source dialog hides star icon and URL subtitle`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        val dialog = MatchesSourceDialog(
            context = activity,
            currentBeinCategoryIds = listOf("m3u:1"),
            favoriteCategories = listOf(
                BeinFavoriteCategoryOption("m3u:1", "beIN 4K", "http://bad.url:8080/c/", 12),
                BeinFavoriteCategoryOption("m3u:2", "beIN FHD", "Living Room", 8)
            ),
            onCategoriesSaved = {}
        )
        dialog.show(focusCategoriesImmediately = false)
        shadowOf(Looper.getMainLooper()).idle()

        val rv = dialog.getDialogForTest().findViewById<RecyclerView>(R.id.rv_bein_categories)
        rv.layoutManager = LinearLayoutManager(activity)
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST)
        )
        rv.layout(0, 0, 1000, 600)

        val row0 = rv.findViewHolderForAdapterPosition(0)!!.itemView
        assertEquals(View.GONE, row0.findViewById<ImageView>(R.id.iv_bein_cat_star).visibility)
        assertEquals(View.GONE, row0.findViewById<TextView>(R.id.tv_bein_cat_sub).visibility)

        val row1 = rv.findViewHolderForAdapterPosition(1)!!.itemView
        assertEquals(View.GONE, row1.findViewById<ImageView>(R.id.iv_bein_cat_star).visibility)
        assertEquals(View.VISIBLE, row1.findViewById<TextView>(R.id.tv_bein_cat_sub).visibility)
        assertEquals("Living Room", row1.findViewById<TextView>(R.id.tv_bein_cat_sub).text.toString())

        dialog.getDialogForTest().dismiss()
    }

    @Test
    fun `match card geometry uses expected radii 20 percent smoothing and TV focus scale`() {
        assertEquals(15.5f, MatchCardDrawableFactory.radiusDpFor(isPortraitMobile = true), 0.001f)
        assertEquals(17.0f, MatchCardDrawableFactory.radiusDpFor(isPortraitMobile = false), 0.001f)
        assertEquals(0.20f, MatchCardDrawableFactory.CORNER_SMOOTHING, 0.001f)
        // 15% less enlargement than Favorites category bars (1.015f -> gain 0.015f * 0.85f = 0.01275f)
        assertEquals(1.01275f, MatchesAdapter.TV_FOCUS_SCALE, 0.0001f)

        val p = android.graphics.Path()
        com.example.ui.FavoriteCategoryPalette.buildContinuousRoundedRectPath(
            0f, 0f, 400f, 140f, 17f * 2f, MatchCardDrawableFactory.CORNER_SMOOTHING, p
        )
        assertFalse(p.isEmpty)
        assertTrue(p.isConvex)
    }

    @Test
    fun `centerAndTrimLogo recenters asymmetric crest inside square canvas without shrinking`() {
        val src = android.graphics.Bitmap.createBitmap(120, 100, android.graphics.Bitmap.Config.ARGB_8888)
        // Draw a 60x60 crest shifted heavily to the left (x: 4..63, y: 20..79)
        for (y in 20 until 80) {
            for (x in 4 until 64) {
                src.setPixel(x, y, 0xFFFFD700.toInt())
            }
        }
        val out = com.example.data.image.TvImageLoader.centerAndTrimLogo(src)
        assertEquals("Output canvas should be square", out.width, out.height)

        var minX = out.width
        var maxX = -1
        for (y in 0 until out.height) {
            for (x in 0 until out.width) {
                if ((out.getPixel(x, y) ushr 24) >= 24) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
            }
        }
        val leftMargin = minX
        val rightMargin = (out.width - 1) - maxX
        assertTrue("Expected symmetric horizontal margins, got left=$leftMargin right=$rightMargin", kotlin.math.abs(leftMargin - rightMargin) <= 2)
        val outContentW = maxX - minX + 1
        assertTrue("Crest should not shrink noticeably (was 60px, now ${outContentW}px)", outContentW >= 58)
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }
}
