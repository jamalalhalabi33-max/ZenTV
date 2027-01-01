package com.example

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.FavoriteCategoryDestination
import com.example.data.matches.BeinFavoriteCategoryOption
import com.example.player.MatchServerOverlayController
import com.example.player.MatchServerSpec
import com.example.ui.FavoriteMenuDialogs
import com.example.ui.dialog.CategoryPinDialog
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
import org.robolectric.shadows.ShadowDialog
import java.util.Locale
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UserReportedUiFixesTest {

    private fun makeArabicContext(base: Context): Context {
        val arLocale = Locale("ar", "EG")
        Locale.setDefault(arLocale)
        val cfg = Configuration(base.resources.configuration).apply {
            setLocale(arLocale)
            setLayoutDirection(arLocale)
        }
        return base.createConfigurationContext(cfg)
    }

    @Test
    fun `CategoryPinDialog forces LTR layout on Arabic RTL device so TV D-pad is never inverted`() {
        val prevLocale = Locale.getDefault()
        try {
            val base = ApplicationProvider.getApplicationContext<Context>()
            val arCtx = makeArabicContext(base)
            val dlg = CategoryPinDialog(
                context = arCtx,
                mode = CategoryPinDialog.Mode.VERIFY_OPEN,
                categoryTitle = "قنوات الرياضة"
            )
            dlg.show()
            shadowOf(Looper.getMainLooper()).idle()
            val decor = dlg.getDialogForTest().window!!.decorView
            val keypad = decor.findViewWithTag<LinearLayout>("pin_keypad")
            val dots = decor.findViewWithTag<LinearLayout>("pin_dots_row")
            val backPill = decor.findViewWithTag<LinearLayout>("pin_back_visual_pill")
            assertNotNull(keypad)
            assertNotNull(dots)
            assertNotNull(backPill)
            assertEquals(View.LAYOUT_DIRECTION_LTR, keypad.layoutDirection)
            assertEquals(View.LAYOUT_DIRECTION_LTR, dots.layoutDirection)
            assertEquals(View.LAYOUT_DIRECTION_LTR, backPill.layoutDirection)
            for (i in 0 until keypad.childCount) {
                val row = keypad.getChildAt(i) as LinearLayout
                assertEquals(View.LAYOUT_DIRECTION_LTR, row.layoutDirection)
            }
            val title = decor.findViewWithTag<TextView>("pin_title")
            assertEquals(View.TEXT_DIRECTION_FIRST_STRONG, title.textDirection)
            dlg.getDialogForTest().dismiss()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun `MatchServerOverlayController hides when only one server exists`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val single = listOf(
            MatchServerSpec("m3u:1", "AR| BEIN SPORTS 1", "CAT", isM3u = true, streamUrl = "http://s/1.m3u8")
        )
        val ctrl = MatchServerOverlayController(
            context = ctx,
            isTv = true,
            channelNumber = 1,
            servers = single,
            initialActiveKey = "m3u:1",
            onServerSelected = {}
        )
        val host = FrameLayout(ctx)
        ctrl.attachTo(host)
        ctrl.setOverlayVisible(true, focusOnShow = true)
        assertFalse(ctrl.isVisible())
        ctrl.expandMenu(focusActiveRow = true)
        assertFalse(ctrl.isExpanded())
        assertFalse(ctrl.handleKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT))
        ctrl.destroy()
    }

    @Test
    fun `MatchServerOverlayController is opaque, unclipped while collapsed, and focuses row 0 on open`() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val servers = (1..5).map { i ->
            MatchServerSpec("m3u:$i", "AR| BEIN SPORTS 1 S$i", "CAT", isM3u = true, streamUrl = "http://s/$i.m3u8")
        }
        val ctrl = MatchServerOverlayController(
            context = activity,
            isTv = true,
            channelNumber = 1,
            servers = servers,
            initialActiveKey = "m3u:4",
            onServerSelected = {}
        )
        val host = FrameLayout(activity)
        activity.setContentView(host)
        ctrl.attachTo(host)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        )
        host.layout(0, 0, 1280, 720)

        val card = ctrl.getMorphCardForTest()
        assertFalse("Collapsed circle must not be outline-clipped", card.clipToOutline)

        ctrl.expandMenu(focusActiveRow = true)
        shadowOf(Looper.getMainLooper()).idleFor(600L, TimeUnit.MILLISECONDS)
        val rv = ctrl.getRecyclerViewForTest()
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 300, 300)
        shadowOf(Looper.getMainLooper()).idle()

        // Active server row (index 3) background color must be 100% opaque (alpha == 0xFF)
        val row3 = rv.findViewHolderForAdapterPosition(3)?.itemView
        assertNotNull(row3)
        val selBg = row3!!.background as GradientDrawable
        assertEquals(0xFF, (selBg.color!!.defaultColor ushr 24) and 0xFF)

        // Expanded menu must start focused at top row (index 0), never active row (3) or collapsed card
        val row0 = rv.findViewHolderForAdapterPosition(0)?.itemView
        assertNotNull(row0)
        assertFalse("Collapsed morphCard must not be focusable while expanded", card.isFocusable)
        assertTrue("Row 0 must be focused when server menu opens", row0!!.hasFocus() || rv.focusedChild === row0)
        ctrl.destroy()
    }

    @Test
    fun `MatchesSourceDialog disables mobile touch physics on TV and preserves focus after layout`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tvConfig = Configuration(ctx.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
        }
        val tvCtx = ctx.createConfigurationContext(tvConfig)
        val options = (1..12).map { i ->
            BeinFavoriteCategoryOption("cat_$i", "beIN Sports $i", "PORTAL", i * 10)
        }
        val helper = MatchesSourceDialog(
            context = tvCtx,
            currentBeinCategoryIds = listOf("cat_1"),
            favoriteCategories = options,
            onCategoriesSaved = {}
        )
        helper.show(focusCategoriesImmediately = true)
        shadowOf(Looper.getMainLooper()).idle()
        val rv = helper.getDialogForTest().findViewById<RecyclerView>(R.id.rv_bein_categories)
        assertTrue(rv.preserveFocusAfterLayout)
        assertEquals(View.OVER_SCROLL_NEVER, rv.overScrollMode)
        helper.getDialogForTest().dismiss()
    }

    @Test
    fun `showChooseFavoriteCategoryDialog stacks long item name below header, left-aligns Arabic, and omits STALKER indicators`() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        FavoriteMenuDialogs.showChooseFavoriteCategoryDialog(
            activity = activity,
            channelName = "قناة رياضية عربية طويلة جداً لاختبار التفاف العنوان أسفل الرأس",
            destinations = listOf(
                FavoriteCategoryDestination(
                    favCategoryId = "1",
                    title = "قنوات الرياضة",
                    subtitle = "120 channels",
                    sourceType = "STALKER"
                )
            ),
            onSelect = {}
        )
        shadowOf(Looper.getMainLooper()).idle()
        val dlg = ShadowDialog.getLatestDialog()
        assertNotNull(dlg)
        val contentRoot = dlg!!.window!!.decorView.findViewById<ViewGroup>(android.R.id.content)

        fun collectTexts(v: View, out: MutableList<TextView>) {
            if (v is TextView) out.add(v)
            else if (v is ViewGroup) {
                for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
            }
        }
        val allTexts = mutableListOf<TextView>()
        collectTexts(contentRoot, allTexts)
        val titleTv = allTexts.first { it.text.toString() == activity.getString(R.string.fav_add_category_dialog_title) }
        val subTv = allTexts.first { it.text.toString().contains("قناة رياضية") }
        assertTrue("Title and item name must be stacked vertically in the same parent", titleTv.parent === subTv.parent)
        val headerParent = titleTv.parent as LinearLayout
        assertEquals(LinearLayout.VERTICAL, headerParent.orientation)
        assertEquals(0, headerParent.indexOfChild(titleTv))
        assertEquals(1, headerParent.indexOfChild(subTv))
        assertEquals(Gravity.LEFT or Gravity.CENTER_VERTICAL, subTv.gravity)
        assertEquals(View.TEXT_ALIGNMENT_GRAVITY, subTv.textAlignment)

        assertFalse("Category rows must not show STALKER indicator", allTexts.any { it.text.toString().contains("STALKER", ignoreCase = true) })
        assertFalse("Category rows must not show subtitle indicator", allTexts.any { it.text.toString().contains("120 channels", ignoreCase = true) })

        val rowTitle = allTexts.first { it.text.toString() == "قنوات الرياضة" }
        assertEquals(Gravity.LEFT or Gravity.CENTER_VERTICAL, rowTitle.gravity)
        assertEquals(View.TEXT_ALIGNMENT_GRAVITY, rowTitle.textAlignment)
        assertEquals(View.TEXT_DIRECTION_FIRST_STRONG, rowTitle.textDirection)
        dlg.dismiss()
    }
}
