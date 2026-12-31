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
    fun `formatDisplayNameForUi strips separators ISO codes TV and UCL without emptying labels`() {
        assertEquals("BEIN SPORTS 1 4K S1", BeinChannelResolver.formatDisplayNameForUi("AR| BEIN SPORTS 1 4K S1"))
        assertEquals("beIN Sports", BeinChannelResolver.formatDisplayNameForUi("TR — beIN Sports TR TV"))
        assertEquals("Canal+", BeinChannelResolver.formatDisplayNameForUi("FR · UCL TV | Canal+"))
        assertEquals("beIN SPORTS 1 HD", BeinChannelResolver.formatDisplayNameForUi("EN_beIN_SPORTS_1_HD"))
        assertEquals("Sky Sport 1", BeinChannelResolver.formatDisplayNameForUi("DE – Sky Sport 1"))
        assertEquals("بي إن سبورت 1", BeinChannelResolver.formatDisplayNameForUi("AR| بي إن سبورت 1"))
        assertEquals("Sports", BeinChannelResolver.formatDisplayNameForUi("MA | Sports TV"))
        assertEquals("Alwan Sports", BeinChannelResolver.formatDisplayNameForUi("Alwan Sports"))
        assertEquals("Türkiye", BeinChannelResolver.formatDisplayNameForUi("Türkiye"))
        assertEquals("TV", BeinChannelResolver.formatDisplayNameForUi("TV"))
        assertEquals("Best of Live", BeinChannelResolver.formatDisplayNameForUi("Best of Live"))
        assertEquals("TNT Sports", BeinChannelResolver.formatDisplayNameForUi("NO | TNT Sports"))
    }

    @Test
    fun `matches source dialog hides portal subtitles cleans names left-aligns Arabic and starts at top`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        val dialog = MatchesSourceDialog(
            context = activity,
            currentBeinCategoryIds = listOf("m3u:2"),
            favoriteCategories = listOf(
                BeinFavoriteCategoryOption("m3u:1", "AR| بي إن سبورت 1 TV", "http://bad.url:8080/c/", 12),
                BeinFavoriteCategoryOption("m3u:2", "TR — beIN_FHD | UCL", "Living Room", 8)
            ),
            onCategoriesSaved = {}
        )
        dialog.show(focusCategoriesImmediately = false)
        shadowOf(Looper.getMainLooper()).idle()

        val rv = dialog.getDialogForTest().findViewById<RecyclerView>(R.id.rv_bein_categories)
        val lm = rv.layoutManager as LinearLayoutManager
        assertEquals(0, lm.findFirstVisibleItemPosition().coerceAtLeast(0))
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST)
        )
        rv.layout(0, 0, 1000, 600)

        val row0 = rv.findViewHolderForAdapterPosition(0)!!.itemView
        val tv0 = row0.findViewById<TextView>(R.id.tv_bein_cat_name)
        assertEquals(View.GONE, row0.findViewById<ImageView>(R.id.iv_bein_cat_star).visibility)
        assertEquals(View.GONE, row0.findViewById<TextView>(R.id.tv_bein_cat_sub).visibility)
        assertEquals("بي إن سبورت 1", tv0.text.toString())
        assertEquals(android.view.Gravity.LEFT or android.view.Gravity.CENTER_VERTICAL, tv0.gravity)
        assertEquals(View.TEXT_ALIGNMENT_GRAVITY, tv0.textAlignment)

        val row1 = rv.findViewHolderForAdapterPosition(1)!!.itemView
        val tv1 = row1.findViewById<TextView>(R.id.tv_bein_cat_name)
        assertEquals(View.GONE, row1.findViewById<ImageView>(R.id.iv_bein_cat_star).visibility)
        assertEquals(View.GONE, row1.findViewById<TextView>(R.id.tv_bein_cat_sub).visibility)
        assertEquals("beIN FHD", tv1.text.toString())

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

    @Test
    fun `patient player return focus lock blocks all containers swallows dpad and restores cleanly`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        val navRail = activity.findViewById<android.view.ViewGroup>(R.id.nav_rail)
        val contentTopBar = activity.findViewById<android.view.ViewGroup>(R.id.content_top_bar)
        val contentFlipper = activity.findViewById<android.view.ViewGroup>(R.id.content_flipper)
        val etSearchQuery = activity.findViewById<View>(R.id.et_search_query)

        val beginMethod = MainActivity::class.java.getDeclaredMethod(
            "beginContentFocusLock",
            View::class.java,
            Boolean::class.javaPrimitiveType
        )
        beginMethod.isAccessible = true
        beginMethod.invoke(activity, contentFlipper, true)

        assertEquals(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS, navRail.descendantFocusability)
        assertEquals(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS, contentTopBar.descendantFocusability)
        assertEquals(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS, contentFlipper.descendantFocusability)
        assertFalse(etSearchQuery.isFocusable)
        assertTrue(getField(activity, "patientReturnFocusLockActive") as Boolean)
        assertTrue(getField(activity, "contentFocusLockActive") as Boolean)

        // Buffered DPAD_LEFT and DPAD_UP must be consumed without unlocking prematurely.
        assertTrue(activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP)))
        assertTrue(getField(activity, "patientReturnFocusLockActive") as Boolean)
        assertEquals(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS, contentFlipper.descendantFocusability)

        // Unlocking restores all containers and search focusability.
        val endMethod = MainActivity::class.java.getDeclaredMethod("endContentFocusLock", Long::class.javaObjectType)
        endMethod.isAccessible = true
        endMethod.invoke(activity, null)

        assertFalse(getField(activity, "patientReturnFocusLockActive") as Boolean)
        assertFalse(getField(activity, "contentFocusLockActive") as Boolean)
        assertEquals(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS, navRail.descendantFocusability)
        assertEquals(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS, contentTopBar.descendantFocusability)
        assertEquals(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS, contentFlipper.descendantFocusability)
        assertTrue(etSearchQuery.isFocusable)
    }

    @Test
    fun `scrollToPositionAndFocus waits past 1s during patient return and lands on target item when ready`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .visible()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        val contentFlipper = activity.findViewById<android.view.ViewGroup>(R.id.content_flipper)
        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val v = View(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            60
                        )
                        isFocusable = true
                        isFocusableInTouchMode = true
                    }
                    return object : RecyclerView.ViewHolder(v) {}
                }
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
                override fun getItemCount(): Int = 10
            }
        }
        // Attach without laying out so findViewHolderForAdapterPosition returns null initially.
        contentFlipper.addView(rv, 100, 100)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(rv.isAttachedToWindow)

        val beginMethod = MainActivity::class.java.getDeclaredMethod(
            "beginContentFocusLock",
            View::class.java,
            Boolean::class.javaPrimitiveType
        )
        beginMethod.isAccessible = true
        beginMethod.invoke(activity, contentFlipper, true)

        val scrollMethod = MainActivity::class.java.getDeclaredMethod(
            "scrollToPositionAndFocus",
            RecyclerView::class.java,
            Int::class.javaPrimitiveType
        )
        scrollMethod.isAccessible = true
        scrollMethod.invoke(activity, rv, 5)

        // At 1500ms (past the old premature 1s surrender), focus lock must still patiently wait.
        shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)
        assertTrue("Expected patient focus lock to stay active at 1500ms", getField(activity, "patientReturnFocusLockActive") as Boolean)
        assertEquals(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS, contentFlipper.descendantFocusability)

        // Once the list actually lays out and item 5 exists, focus must land on item 5 and unlock.
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 400, 400)
        shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
        assertFalse("Expected patient focus lock to unlock once target landed", getField(activity, "patientReturnFocusLockActive") as Boolean)
        assertEquals(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS, contentFlipper.descendantFocusability)
        assertTrue("Focus must never remain stranded on contentFlipper", activity.currentFocus !== contentFlipper)
        val targetView = rv.findViewHolderForAdapterPosition(5)?.itemView
        assertTrue("Expected focus to land directly on item 5", targetView != null && targetView.hasFocus())
    }

    @Test
    fun `stalker restoreFocus waits past 1s and unlocks only after target arrives or safety ceiling`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .visible()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        val rv = activity.findViewById<RecyclerView>(R.id.rv_stalker)
        rv.visibility = View.VISIBLE
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(rv.isAttachedToWindow)
        val stalker = getField(activity, "stalkerController") as com.example.ui.stalker.StalkerController
        var readyCalls = 0
        var beforeFocusCalls = 0
        setField(stalker, "onContentFocusReady", { readyCalls++ })
        setField(stalker, "onBeforeTargetFocusRequest", { beforeFocusCalls++ })

        stalker.restoreFocus(fallbackPos = 7, itemId = "missing_yet")

        // At 1500ms (past the old premature 1s surrender), it must still patiently wait.
        shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)
        assertEquals("Stalker restoreFocus should wait patiently at 1500ms", 0, readyCalls)

        // After the 8s safety ceiling elapses, it gracefully unlocks once without hanging forever.
        shadowOf(Looper.getMainLooper()).idleFor(7000, TimeUnit.MILLISECONDS)
        assertEquals("Stalker restoreFocus should unlock after safety ceiling", 1, readyCalls)
        assertTrue("onBeforeTargetFocusRequest must run before unlocking", beforeFocusCalls >= 1)
    }

    @Test
    fun `content_flipper uses ZenTopClipViewFlipper that clips top edge only`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
        assertTrue(
            "content_flipper must be ZenTopClipViewFlipper",
            flipper is com.example.ui.view.ZenTopClipViewFlipper
        )
        assertFalse("content_flipper keeps clipChildren=false for horizontal tab glides", flipper.clipChildren)
    }

    private fun getField(target: Any, name: String): Any? {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }
}
