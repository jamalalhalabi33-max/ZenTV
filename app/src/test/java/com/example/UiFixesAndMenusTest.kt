package com.example

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.matches.BeinFavoriteCategoryOption
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.SettingsManager
import com.example.data.settings.StarterTab
import com.example.player.StalkerHlsProxyManager
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.dialog.AddPlaylistDialog
import com.example.ui.dialog.AddStalkerPortalDialog
import com.example.ui.dialog.MatchesSourceDialog
import com.example.ui.view.ZenRiveSwitchView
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UiFixesAndMenusTest {

    private fun themedContext(): Context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext(),
        R.style.Theme_ZenTV
    )

    @Test
    fun `launcher cold start always opens selected starter tab even when nav_awaiting_player is stale`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = SettingsManager(context)
        settings.setStarterTab(StarterTab.MATCHES)

        val navPrefs = context.getSharedPreferences("zentv_nav_state", Context.MODE_PRIVATE)
        navPrefs.edit()
            .putInt("nav_tab", MainActivity.TAB_HOME)
            .putString("nav_home_mode", "STALKER")
            .putBoolean("nav_awaiting_player", true)
            .putLong("nav_awaiting_player_ts", System.currentTimeMillis())
            .commit()

        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, launcherIntent).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val currentTabField = MainActivity::class.java.getDeclaredField("currentTab").apply { isAccessible = true }
        assertEquals(
            "Launcher cold start must always open selected starter tab (Matches)",
            MainActivity.TAB_MATCHES,
            currentTabField.getInt(activity)
        )
        assertFalse(
            "Stale awaiting-player flag must be cleared on cold start",
            navPrefs.getBoolean("nav_awaiting_player", false)
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun `bein Sports naming removes ALL CAPS and 1-9 and Settings row hides selected category name`() {
        val context = themedContext()
        assertEquals("beIN Sports", context.getString(R.string.match_source_bein_name))
        assertEquals("beIN Sports Schedule", context.getString(R.string.match_source_bein_subtitle))
        assertFalse(context.getString(R.string.bein_pick_category_header).contains("1–9"))
        assertFalse(context.getString(R.string.bein_pick_category_header).contains("1-9"))

        val settings = SettingsManager(context)
        val adapter = PlayerAdapter(onPlayerSelected = {})
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = SettingsManager.PACKAGE_BUILT_IN,
            starterTab = StarterTab.FAVORITES,
            matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
            beinCategoryName = "beIN Sports 2",
            fullHlsModeEnabled = true,
            stalkerhekEnabled = true,
            tokenlessPlaybackEnabled = false
        )

        val rv = RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(3000, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1080, 3000)
        }

        val matchRow = rv.findViewWithTag<View>(PlayerAdapter.TAG_MATCH_SOURCE)
        assertNotNull(matchRow)
        val tvValue = matchRow.findViewById<TextView>(R.id.tv_player_selected)
        assertEquals("beIN Sports", tvValue.text.toString())
    }

    @Test
    @Config(sdk = [36], qualifiers = "w800dp-h360dp-land-hdpi")
    fun `MatchesSourceDialog keeps Cancel button visible without overflow in mobile landscape with many categories`() {
        val context = themedContext()
        val categories = (1..12).map { i ->
            BeinFavoriteCategoryOption("cat_$i", "Sports Category $i", "main.light-ott.net", 10)
        }
        val helper = MatchesSourceDialog(
            context = context,
            currentMode = MatchSourceMode.BEIN_SPORTS_AR,
            currentBeinCategoryId = "cat_2",
            favoriteCategories = categories,
            onSourceSaved = { _, _ -> }
        )
        helper.show()
        val dialog = helper.getDialogForTest()
        val window = dialog.window!!
        val dm = context.resources.displayMetrics
        val decor = window.decorView
        val w = window.attributes.width
        val maxAllowedH = (dm.heightPixels * 0.88f).toInt()
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxAllowedH, View.MeasureSpec.AT_MOST)
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()

        val btnCancel = dialog.findViewById<Button>(R.id.btn_matches_source_cancel)
        val rvCats = dialog.findViewById<RecyclerView>(R.id.rv_bein_categories)
        assertNotNull(btnCancel)
        assertTrue("Cancel button must be visible", btnCancel.visibility == View.VISIBLE)
        assertTrue("Cancel button must have positive height", btnCancel.height > 0)
        assertTrue("Cancel button must fit inside capped dialog height", btnCancel.bottom <= decor.height)
        assertTrue("RecyclerView must have bounded height so footer never clips", rvCats.layoutParams.height > 0)
        assertEquals(
            "beIN Sports",
            dialog.findViewById<TextView>(R.id.tv_source_bein_label).text.toString()
        )
        assertEquals(
            "beIN Sports Schedule",
            dialog.findViewById<TextView>(R.id.tv_source_bein_subtitle).text.toString()
        )
        assertEquals(
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL,
            window.attributes.gravity
        )
        assertEquals(
            (16 * dm.density + 0.5f).toInt(),
            window.attributes.y
        )
        assertEquals(
            R.style.ZenTV_WindowAnimation_SheetSlide,
            window.attributes.windowAnimations
        )
        dialog.dismiss()
    }

    @Test
    fun `AddStalkerPortalDialog and AddPlaylistDialog keyboard Next walks every field strictly in order`() {
        val context = themedContext()

        val stalker = AddStalkerPortalDialog(context = context, onAddPortal = { _, _, _ -> })
        stalker.show()
        shadowOf(Looper.getMainLooper()).idle()
        val sDlg = stalker.getDialogForTest()
        val etUrl = sDlg.findViewById<EditText>(R.id.et_stalker_portal_url)
        val etMac = sDlg.findViewById<EditText>(R.id.et_stalker_mac)
        val etName = sDlg.findViewById<EditText>(R.id.et_stalker_name)
        val btnSave = sDlg.findViewById<Button>(R.id.btn_stalker_save)

        assertEquals(R.id.et_stalker_mac, etUrl.nextFocusForwardId)
        assertEquals(R.id.et_stalker_name, etMac.nextFocusForwardId)
        assertEquals(R.id.btn_stalker_save, etName.nextFocusForwardId)

        etUrl.requestFocus()
        etUrl.onEditorAction(EditorInfo.IME_ACTION_NEXT)
        assertTrue("URL Next/Enter must focus MAC", etMac.hasFocus())
        etMac.onEditorAction(EditorInfo.IME_ACTION_NEXT)
        assertTrue("MAC Next/Enter must focus Name", etName.hasFocus())
        etName.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertTrue("Name Done/Enter must focus Save", btnSave.hasFocus())

        etUrl.requestFocus()
        etUrl.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        etUrl.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        assertTrue("KEYCODE_ENTER down+up on URL must land on MAC without skipping", etMac.hasFocus())
        sDlg.dismiss()

        val playlist = AddPlaylistDialog(
            context = context,
            onAddUrl = { _, _ -> },
            onAddFile = { _, _ -> }
        )
        playlist.show()
        shadowOf(Looper.getMainLooper()).idle()
        val pDlgField = AddPlaylistDialog::class.java.getDeclaredField("dialog").apply { isAccessible = true }
        val pDlg = pDlgField.get(playlist) as android.app.Dialog
        val pUrl = pDlg.findViewById<EditText>(R.id.et_dialog_playlist_url)
        val pName = pDlg.findViewById<EditText>(R.id.et_dialog_playlist_name)
        val pAdd = pDlg.findViewById<Button>(R.id.btn_dialog_add_url)

        assertEquals(R.id.et_dialog_playlist_name, pUrl.nextFocusForwardId)
        assertEquals(R.id.btn_dialog_add_url, pName.nextFocusForwardId)

        pUrl.requestFocus()
        pUrl.onEditorAction(EditorInfo.IME_ACTION_NEXT)
        assertTrue("Playlist URL Next must focus Name", pName.hasFocus())
        pName.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertTrue("Playlist Name Done must focus Add Playlist button", pAdd.hasFocus())
        pDlg.dismiss()
    }

    @Test
    fun `all Settings toggles persist real state and change runtime behavior`() {
        val context = themedContext()
        val settings = SettingsManager(context)
        settings.setFullHlsModeEnabled(true)
        settings.setTokenlessPlaybackEnabled(false)
        settings.setStalkerhekEnabled(true)

        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onFullHlsModeToggle = { settings.setFullHlsModeEnabled(it) },
            onStalkerhekToggle = { settings.setStalkerhekEnabled(it) },
            onTokenlessPlaybackToggle = { settings.setTokenlessPlaybackEnabled(it) }
        )
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = SettingsManager.PACKAGE_BUILT_IN,
            starterTab = StarterTab.FAVORITES,
            matchSourceMode = MatchSourceMode.DEFAULT,
            fullHlsModeEnabled = settings.isFullHlsModeEnabled(),
            stalkerhekEnabled = settings.isStalkerhekEnabled(),
            tokenlessPlaybackEnabled = settings.isTokenlessPlaybackEnabled()
        )

        val rv = RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(3200, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1080, 3200)
        }
        fun relayout() {
            rv.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(3200, View.MeasureSpec.EXACTLY)
            )
            rv.layout(0, 0, 1080, 3200)
        }

        val hlsSw = rv.findViewWithTag<View>(PlayerAdapter.TAG_FULL_HLS_MODE)
            .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle)
        hlsSw.performClick()
        assertFalse("Full HLS toggle OFF must persist", SettingsManager(context).isFullHlsModeEnabled())

        val stalkerSw = rv.findViewWithTag<View>(PlayerAdapter.TAG_STALKERHEK)
            .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle)
        stalkerSw.performClick()
        assertFalse("Stalkerhek toggle OFF must persist", SettingsManager(context).isStalkerhekEnabled())
        assertFalse("Stalkerhek toggle OFF must disable proxy", StalkerHlsProxyManager.isEnabled(context))
        assertFalse("Stalkerhek toggle OFF must disable token handling", SettingsManager(context).isTokenHandlingEnabled())

        val tokenlessSw = rv.findViewWithTag<View>(PlayerAdapter.TAG_TOKENLESS_PLAYBACK)
            .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle)
        tokenlessSw.performClick()
        assertTrue("Tokenless toggle ON must persist", SettingsManager(context).isTokenlessPlaybackEnabled())
        assertFalse("Tokenless ON keeps Stalkerhek OFF", SettingsManager(context).isStalkerhekEnabled())

        relayout()
        rv.findViewWithTag<View>(PlayerAdapter.TAG_STALKERHEK)
            .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle).performClick()
        relayout()
        assertTrue("Stalkerhek toggle ON must persist", SettingsManager(context).isStalkerhekEnabled())
        assertFalse("Stalkerhek toggle ON must turn Tokenless OFF", SettingsManager(context).isTokenlessPlaybackEnabled())
        assertTrue("Stalkerhek ON must enable proxy", StalkerHlsProxyManager.isEnabled(context))
        assertFalse(
            "Tokenless switch visual state must sync OFF when Stalkerhek turns ON",
            rv.findViewWithTag<View>(PlayerAdapter.TAG_TOKENLESS_PLAYBACK)
                .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle).isChecked
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-mdpi")
    fun `change image and rename dialogs align titles left and fix DPAD order in LTR and RTL`() {
        val controller = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java)
            .setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_ZenTV)
        val primaryColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary)
        val goldColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold)

        // 1. Change channel image XML alignment & consistent styling
        val imgView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_change_fav_image, null)
        val imgTitle = imgView.findViewById<TextView>(R.id.tv_fav_img_dialog_title)
        val imgLabel = imgView.findViewById<TextView>(R.id.tv_fav_img_input_label)
        val imgCancel = imgView.findViewById<android.widget.Button>(R.id.btn_fav_img_cancel)
        val imgSave = imgView.findViewById<android.widget.Button>(R.id.btn_fav_img_save)
        assertEquals(
            "Change channel image title must span match_parent so it aligns start/left like other menus",
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            imgTitle.layoutParams.width
        )
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, imgLabel.layoutParams.width)
        assertEquals(primaryColor, imgCancel.currentTextColor)
        assertEquals(activity.getString(R.string.gemini_btn_cancel), imgCancel.text.toString())
        assertEquals(activity.getString(R.string.action_save), imgSave.text.toString())

        // 2. Rename XML alignment & consistent styling
        val renameView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_rename_source, null)
        val renameTitle = renameView.findViewById<TextView>(R.id.tv_rename_dialog_title)
        val renameLabel = renameView.findViewById<TextView>(R.id.tv_rename_input_label)
        val renameCancel = renameView.findViewById<android.widget.Button>(R.id.btn_rename_cancel)
        val renameSave = renameView.findViewById<android.widget.Button>(R.id.btn_rename_save)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, renameTitle.layoutParams.width)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, renameLabel.layoutParams.width)
        assertEquals(primaryColor, renameCancel.currentTextColor)
        assertEquals(activity.getString(R.string.gemini_btn_cancel), renameCancel.text.toString())
        assertEquals(activity.getString(R.string.action_save), renameSave.text.toString())

        // 3. OnLayoutChangeListener guarantees DPAD_RIGHT always moves visually right in both LTR & RTL
        val row = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
        }
        val bCancel = android.widget.Button(activity).apply { id = R.id.btn_fav_img_cancel; isFocusable = true }
        val bSave = android.widget.Button(activity).apply { id = R.id.btn_fav_img_save; isFocusable = true }
        row.addView(bCancel, android.widget.LinearLayout.LayoutParams(120, 40))
        row.addView(bSave, android.widget.LinearLayout.LayoutParams(120, 40))

        // Attach before layout (simulate AlertDialog before show)
        com.example.ui.util.FocusUtils.attachVisualHorizontalRow(bCancel, bSave)

        // LTR layout pass: Cancel (left=260) -> Save (left=380)
        row.layoutDirection = View.LAYOUT_DIRECTION_LTR
        row.measure(
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 500, 60)
        assertEquals("LTR: Right on Cancel must go to Save", bSave.id, bCancel.nextFocusRightId)
        assertEquals("LTR: Left on Save must go to Cancel", bCancel.id, bSave.nextFocusLeftId)
        assertEquals("LTR: Left on Cancel clamps", bCancel.id, bCancel.nextFocusLeftId)
        assertEquals("LTR: Right on Save clamps", bSave.id, bSave.nextFocusRightId)

        // RTL layout pass: Save (left=0) -> Cancel (left=120)
        row.layoutDirection = View.LAYOUT_DIRECTION_RTL
        row.measure(
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 500, 60)
        // Re-trigger layout change with changed positions explicitly (matches real Android RTL flip)
        bSave.layout(0, 0, 120, 40)
        bCancel.layout(120, 0, 240, 40)
        row.layout(0, 0, 500, 60)
        com.example.ui.util.FocusUtils.wireVisualHorizontalRow(listOf(bCancel, bSave))
        assertEquals("RTL: Right on Save (visually left) must go to Cancel (visually right)", bCancel.id, bSave.nextFocusRightId)
        assertEquals("RTL: Left on Cancel (visually right) must go to Save (visually left)", bSave.id, bCancel.nextFocusLeftId)
        assertEquals("RTL: Left on Save clamps", bSave.id, bSave.nextFocusLeftId)
        assertEquals("RTL: Right on Cancel clamps", bCancel.id, bCancel.nextFocusRightId)

        // 4. All dialog menus share consistent title alignment & Cancel/Close text color
        val starterView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_starter_tab_picker, null)
        assertEquals(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            starterView.findViewById<TextView>(R.id.tv_starter_dialog_title).layoutParams.width
        )
        assertEquals(primaryColor, starterView.findViewById<android.widget.Button>(R.id.btn_starter_cancel).currentTextColor)

        val favOptView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_favorite_options, null)
        assertEquals(primaryColor, favOptView.findViewById<android.widget.Button>(R.id.btn_fav_opt_cancel).currentTextColor)

        val fileView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_file_picker, null)
        assertEquals(goldColor, fileView.findViewById<TextView>(R.id.tv_file_picker_title).currentTextColor)
        assertEquals(primaryColor, fileView.findViewById<android.widget.Button>(R.id.btn_picker_cancel).currentTextColor)

        val vodTrackView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_vod_track_picker, null)
        assertEquals(primaryColor, vodTrackView.findViewById<TextView>(R.id.btn_vod_picker_close).currentTextColor)

        val portalView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_add_stalker_portal, null)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, portalView.findViewById<TextView>(R.id.tv_dialog_portal_url_label).layoutParams.width)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, portalView.findViewById<TextView>(R.id.tv_dialog_portal_mac_label).layoutParams.width)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, portalView.findViewById<TextView>(R.id.tv_dialog_portal_name_label).layoutParams.width)

        val playlistView = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_add_playlist, null)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, playlistView.findViewById<TextView>(R.id.tv_dialog_playlist_url_label).layoutParams.width)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, playlistView.findViewById<TextView>(R.id.tv_dialog_playlist_name_label).layoutParams.width)
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, playlistView.findViewById<TextView>(R.id.tv_dialog_playlist_file_label).layoutParams.width)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-mdpi")
    fun `SourceMenuDialogs single input dialog wires vertical and horizontal DPAD focus`() {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java)
            .setup()
            .get()
        activity.setTheme(R.style.Theme_ZenTV)
        val portal = com.example.data.stalker.StalkerPortal(
            id = "1",
            name = "Test",
            portalUrl = "http://example.com/c/",
            endpointUrl = null,
            macAddress = "00:1A:79:AA:BB:CC",
            serialNumber = "",
            deviceId = "",
            lastToken = null
        )
        val dialog = com.example.ui.dialog.SourceMenuDialogs.showChangePortalUrlDialog(
            activity = activity,
            portal = portal,
            onSaveUrl = {}
        )
        val et = dialog.findViewById<EditText>(R.id.et_portal_edit_value)!!
        val btnCancel = dialog.findViewById<android.widget.Button>(R.id.btn_portal_edit_cancel)!!
        val btnSave = dialog.findViewById<android.widget.Button>(R.id.btn_portal_edit_save)!!

        assertEquals(btnSave.id, et.nextFocusDownId)
        assertEquals(et.id, btnCancel.nextFocusUpId)
        assertEquals(et.id, btnSave.nextFocusUpId)
        assertEquals(btnSave.id, btnCancel.nextFocusRightId)
        assertEquals(btnCancel.id, btnSave.nextFocusLeftId)
        assertEquals(
            androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary),
            btnCancel.currentTextColor
        )
        dialog.dismiss()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-hdpi")
    fun `StarterTabPickerDialog uses horizontal icon-chip row, bottom gravity, and sheet animation in mobile landscape`() {
        val context = themedContext()
        val picker = com.example.ui.dialog.StarterTabPickerDialog(
            context = context,
            currentTab = com.example.data.settings.StarterTab.HOME,
            onTabSelected = {}
        )
        picker.show()
        val dialog = picker.getDialogForTest()
        val window = dialog.window!!
        val dm = context.resources.displayMetrics
        val grid = dialog.findViewById<android.widget.LinearLayout>(R.id.ll_starter_tab_grid)
        val cardHome = dialog.findViewById<android.widget.LinearLayout>(R.id.card_starter_home)
        val cardFav = dialog.findViewById<android.widget.LinearLayout>(R.id.card_starter_favorites)
        val cardMatches = dialog.findViewById<android.widget.LinearLayout>(R.id.card_starter_matches)

        assertEquals(android.widget.LinearLayout.HORIZONTAL, grid.orientation)
        assertEquals(android.widget.LinearLayout.HORIZONTAL, cardHome.orientation)
        assertEquals(android.widget.LinearLayout.HORIZONTAL, cardFav.orientation)
        assertEquals(android.widget.LinearLayout.HORIZONTAL, cardMatches.orientation)
        assertEquals(
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL,
            window.attributes.gravity
        )
        assertEquals((16 * dm.density + 0.5f).toInt(), window.attributes.y)
        assertEquals(R.style.ZenTV_WindowAnimation_SheetSlide, window.attributes.windowAnimations)
        assertEquals(
            com.example.ui.dialog.ZenDialogSpec.dp(context, com.example.ui.dialog.ZenDialogSpec.of(context).sourceCardHeightDp),
            cardHome.layoutParams.height
        )
        dialog.dismiss()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp-port-hdpi")
    fun `StarterTabPickerDialog stacks horizontal cards vertically with DPAD up-down navigation in mobile portrait`() {
        val context = themedContext()
        val picker = com.example.ui.dialog.StarterTabPickerDialog(
            context = context,
            currentTab = com.example.data.settings.StarterTab.FAVORITES,
            onTabSelected = {}
        )
        picker.show()
        val dialog = picker.getDialogForTest()
        val grid = dialog.findViewById<android.widget.LinearLayout>(R.id.ll_starter_tab_grid)
        val cardHome = dialog.findViewById<android.widget.LinearLayout>(R.id.card_starter_home)
        val cardFav = dialog.findViewById<android.widget.LinearLayout>(R.id.card_starter_favorites)
        val cardMatches = dialog.findViewById<android.widget.LinearLayout>(R.id.card_starter_matches)

        assertEquals(android.widget.LinearLayout.VERTICAL, grid.orientation)
        assertEquals(android.widget.LinearLayout.HORIZONTAL, cardHome.orientation)
        assertEquals(R.id.card_starter_favorites, cardHome.nextFocusDownId)
        assertEquals(R.id.card_starter_matches, cardFav.nextFocusDownId)
        assertEquals(R.id.btn_starter_cancel, cardMatches.nextFocusDownId)
        dialog.dismiss()
    }
}
