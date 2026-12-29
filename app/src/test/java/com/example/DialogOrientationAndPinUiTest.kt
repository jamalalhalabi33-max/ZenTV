package com.example

import android.app.Activity
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.example.data.stalker.StalkerPortal
import com.example.data.settings.StarterTab
import com.example.ui.FavoriteMenuDialogs
import com.example.ui.dialog.AddPlaylistDialog
import com.example.ui.dialog.AddSourceTypeDialog
import com.example.ui.dialog.CategoryPinDialog
import com.example.ui.dialog.SourceMenuDialogs
import com.example.ui.dialog.StarterTabPickerDialog
import com.example.ui.dialog.ZenDialogSpec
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DialogOrientationAndPinUiTest {

    private lateinit var activity: Activity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java)
            .create()
            .start()
            .resume()
            .get()
        activity.setTheme(R.style.Theme_ZenTV)
        // Start each test in a deterministic mobile portrait configuration
        applyConfig(Configuration.ORIENTATION_PORTRAIT, widthDp = 390, heightDp = 844, isTv = false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun makeConfig(
        orientation: Int,
        widthDp: Int,
        heightDp: Int,
        isTv: Boolean
    ): Configuration {
        return Configuration(activity.resources.configuration).apply {
            this.orientation = orientation
            this.screenWidthDp = widthDp
            this.screenHeightDp = heightDp
            this.uiMode = if (isTv) {
                (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
            } else {
                (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_NORMAL
            }
        }
    }

    private fun applyConfig(
        orientation: Int,
        widthDp: Int,
        heightDp: Int,
        isTv: Boolean
    ): Configuration {
        val cfg = makeConfig(orientation, widthDp, heightDp, isTv)
        val dm = activity.resources.displayMetrics
        val density = dm.density.takeIf { it > 0f } ?: 1f
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(cfg, dm)
        dm.widthPixels = (widthDp * density + 0.5f).toInt()
        dm.heightPixels = (heightDp * density + 0.5f).toInt()
        return cfg
    }

    private fun px(dp: Float): Int = ZenDialogSpec.dp(activity, dp)

    private fun measureAndLayoutRoot(root: View, widthPx: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    @Test
    fun categoryPinDialog_mobileLandscape_hasFullHeightLeftPaneCompactBackAndCenteredCluster() {
        applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)

        val pinDialog = CategoryPinDialog(
            context = activity,
            mode = CategoryPinDialog.Mode.SET_NEW,
            categoryTitle = "BeIN Sports"
        )
        pinDialog.show()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(pinDialog.isSideBySideForTest())
        val root = pinDialog.getRootContainerForTest()
        val infoPane = pinDialog.getInfoPaneForTest()
        val backBtn = pinDialog.getBackButtonForTest()
        val backPill = pinDialog.getBackVisualPillForTest()
        val keypad = root.findViewWithTag<View>("pin_keypad")
        val cluster = infoPane.findViewWithTag<View>("pin_left_center_cluster")

        assertTrue(infoPane is FrameLayout)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, infoPane.layoutParams.height)
        assertNotNull(keypad)
        assertNotNull(cluster)

        val targetW = ZenDialogSpec.computeDialogWidthPx(activity, 496f)
        measureAndLayoutRoot(root, targetW)

        // Left pane matches right keypad height cleanly
        assertEquals(keypad.measuredHeight, infoPane.measuredHeight)

        // Compact sleek visual pill (32dp) inside accessible >=48dp touch wrapper
        assertEquals(px(32f), backPill.height)
        assertTrue(backBtn.minimumHeight >= px(48f))
        assertTrue(backBtn.minimumWidth >= px(48f))

        // Back visual pill top aligns with keypad top (top-start anchor, not floating low)
        val backPillTopInInfo = backBtn.top + backPill.top
        assertTrue("Expected back pill near top (got $backPillTopInInfo)", backPillTopInInfo <= px(2f))

        // Centered cluster sits below back pill without overlap
        val backPillBottomInInfo = backBtn.top + backPill.bottom
        assertTrue(
            "Expected cluster (${cluster.top}) below back pill bottom ($backPillBottomInInfo)",
            cluster.top > backPillBottomInInfo
        )

        pinDialog.getDialogForTest().dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun categoryPinDialog_tv_hasFullHeightLeftPaneCompactBackAndNoOverlap() {
        applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 960, heightDp = 540, isTv = true)

        val pinDialog = CategoryPinDialog(
            context = activity,
            mode = CategoryPinDialog.Mode.SET_NEW,
            categoryTitle = "BeIN Sports"
        )
        pinDialog.show()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(pinDialog.isSideBySideForTest())
        val root = pinDialog.getRootContainerForTest()
        val infoPane = pinDialog.getInfoPaneForTest()
        val backBtn = pinDialog.getBackButtonForTest()
        val backPill = pinDialog.getBackVisualPillForTest()
        val keypad = root.findViewWithTag<View>("pin_keypad")
        val cluster = infoPane.findViewWithTag<View>("pin_left_center_cluster")

        val targetW = ZenDialogSpec.computeDialogWidthPx(activity, 520f)
        measureAndLayoutRoot(root, targetW)

        assertEquals(keypad.measuredHeight, infoPane.measuredHeight)
        assertEquals(px(34f), backPill.height)
        assertTrue(backBtn.minimumHeight >= px(48f))
        val backPillBottomInInfo = backBtn.top + backPill.bottom
        assertTrue(cluster.top > backPillBottomInInfo)

        pinDialog.getDialogForTest().dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun categoryPinDialog_liveRotationPreservesEnteredDigits() {
        val pinDialog = CategoryPinDialog(
            context = activity,
            mode = CategoryPinDialog.Mode.VERIFY_OPEN,
            categoryTitle = "Sports"
        )
        pinDialog.show()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(pinDialog.isSideBySideForTest())
        pinDialog.appendDigit(4)
        pinDialog.appendDigit(2)
        assertEquals(2, pinDialog.getEnteredLengthForTest())

        // Rotate Portrait -> Landscape live
        val landCfg = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(pinDialog.isShowing())
        assertTrue(pinDialog.isSideBySideForTest())
        assertEquals(2, pinDialog.getEnteredLengthForTest())

        // Rotate Landscape -> Portrait live
        val portCfg = applyConfig(Configuration.ORIENTATION_PORTRAIT, widthDp = 390, heightDp = 844, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(portCfg)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(pinDialog.isShowing())
        assertFalse(pinDialog.isSideBySideForTest())
        assertEquals(2, pinDialog.getEnteredLengthForTest())

        pinDialog.getDialogForTest().dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun sourcePortalOptionsMenu_switchesBetweenOneAndTwoColumnsLive() {
        val portal = StalkerPortal(
            id = "p1",
            name = "Demo Portal",
            portalUrl = "http://example.com/c/",
            endpointUrl = "http://example.com/stalker_portal/server/load.php",
            macAddress = "00:1A:79:00:00:01",
            serialNumber = "SERIAL123",
            deviceId = "DEVICE123",
            lastToken = null
        )
        val dialog = SourceMenuDialogs.showStalkerPortalOptionsMenu(
            activity = activity,
            portal = portal,
            onRename = {},
            onChangeUrl = {},
            onChangeMac = {},
            onDelete = {}
        )
        shadowOf(Looper.getMainLooper()).idle()

        val listScroll = findFirstScrollView(dialog.window!!.decorView)!!
        val listHost = listScroll.getChildAt(0) as LinearLayout
        // Portrait: 4 stacked rows
        assertEquals(4, listHost.childCount)

        // Rotate live -> Landscape: 2 horizontal pairs
        val landCfg = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(dialog.isShowing)
        assertEquals(2, listHost.childCount)
        assertEquals(LinearLayout.HORIZONTAL, (listHost.getChildAt(0) as LinearLayout).orientation)

        // Rotate back -> Portrait: 4 stacked rows
        val portCfg = applyConfig(Configuration.ORIENTATION_PORTRAIT, widthDp = 390, heightDp = 844, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(portCfg)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(4, listHost.childCount)

        dialog.dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun favoriteOptionsMenu_switchesBetweenOneAndTwoColumnsLive() {
        FavoriteMenuDialogs.showOptionsMenu(
            activity = activity,
            title = "BeIN Sports",
            subtitle = "4 channels",
            isCategory = true,
            onRename = {},
            onColor = {},
            onToggleLock = {},
            onRemove = {}
        )
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val rowsHost = dialog.findViewById<LinearLayout>(R.id.ll_fav_options_rows)!!
        assertEquals(4, rowsHost.childCount)

        val landCfg = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(dialog.isShowing)
        assertEquals(2, rowsHost.childCount)
        assertEquals(LinearLayout.HORIZONTAL, (rowsHost.getChildAt(0) as LinearLayout).orientation)

        dialog.dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun favoriteColorDialog_switchesBetweenTwoAndFourSwatchColumnsLive() {
        FavoriteMenuDialogs.showCategoryColorDialog(
            activity = activity,
            categoryName = "Movies",
            currentColorKey = null,
            onColorSelected = {}
        )
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val scroll = findFirstScrollView(dialog.window!!.decorView)!!
        val body = scroll.getChildAt(0) as LinearLayout
        // Child 0 is topActionsRow; child 1 is first swatch row
        val portraitSwatchRow = body.getChildAt(1) as LinearLayout
        assertEquals(2, portraitSwatchRow.childCount)

        val landCfg = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg)
        shadowOf(Looper.getMainLooper()).idle()

        val landScroll = findFirstScrollView(dialog.window!!.decorView)!!
        val landBody = landScroll.getChildAt(0) as LinearLayout
        val landSwatchRow = landBody.getChildAt(1) as LinearLayout
        assertEquals(4, landSwatchRow.childCount)

        dialog.dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun favoriteRenameDialog_preservesTypedTextAndResizesLive() {
        FavoriteMenuDialogs.showRenameDialog(
            activity = activity,
            dialogTitle = "Rename",
            inputLabel = "Name",
            currentName = "Old Name",
            onSave = {}
        )
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val et = dialog.findViewById<EditText>(R.id.et_rename_value)!!
        val portraitWidth = dialog.window!!.attributes.width
        et.setText("BeIN Custom")

        val landCfg = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(dialog.isShowing)
        assertEquals("BeIN Custom", et.text.toString())
        assertTrue(dialog.window!!.attributes.width > portraitWidth)

        dialog.dismiss()
        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    @Test
    fun starterTabPickerAndAddSourceAndPlaylist_switchOrientationLiveAndCleanUp() {
        // StarterTabPickerDialog
        val picker = StarterTabPickerDialog(
            context = activity,
            currentTab = StarterTab.HOME,
            onTabSelected = {}
        )
        picker.show()
        shadowOf(Looper.getMainLooper()).idle()
        val pickerDialog = ShadowDialog.getLatestDialog()!!
        val pickerGrid = pickerDialog.findViewById<LinearLayout>(R.id.ll_starter_tab_grid)
        assertEquals(LinearLayout.VERTICAL, pickerGrid.orientation)

        val landCfg = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LinearLayout.HORIZONTAL, pickerGrid.orientation)
        pickerDialog.dismiss()

        // AddSourceTypeDialog
        val portCfg = applyConfig(Configuration.ORIENTATION_PORTRAIT, widthDp = 390, heightDp = 844, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(portCfg)
        AddSourceTypeDialog(
            context = activity,
            onSelectM3u = { _, _ -> },
            onSelectStalker = { _, _ -> }
        ).show()
        shadowOf(Looper.getMainLooper()).idle()
        val srcDialog = ShadowDialog.getLatestDialog()!!
        val srcRow = srcDialog.findViewById<LinearLayout>(R.id.ll_source_type_options)
        assertEquals(LinearLayout.VERTICAL, srcRow.orientation)

        val landCfg2 = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LinearLayout.HORIZONTAL, srcRow.orientation)
        srcDialog.dismiss()

        // AddPlaylistDialog standalone
        val portCfg2 = applyConfig(Configuration.ORIENTATION_PORTRAIT, widthDp = 390, heightDp = 844, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(portCfg2)
        AddPlaylistDialog(
            context = activity,
            onAddUrl = { _, _ -> },
            onAddFile = { _, _ -> }
        ).show()
        shadowOf(Looper.getMainLooper()).idle()
        val plDialog = ShadowDialog.getLatestDialog()!!
        val pairRow = plDialog.findViewById<LinearLayout>(R.id.ll_dialog_playlist_pair_row)
        assertEquals(LinearLayout.VERTICAL, pairRow.orientation)

        val landCfg3 = applyConfig(Configuration.ORIENTATION_LANDSCAPE, widthDp = 844, heightDp = 390, isTv = false)
        ZenDialogSpec.notifyConfigurationChanged(landCfg3)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LinearLayout.HORIZONTAL, pairRow.orientation)
        plDialog.dismiss()

        assertEquals(0, ZenDialogSpec.activeDialogCountForTest())
    }

    private fun findFirstScrollView(view: View): ScrollView? {
        if (view is ScrollView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findFirstScrollView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }
}
