package com.example

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.matches.BeinChannelResolver
import com.example.data.matches.BeinChannelTarget
import com.example.data.matches.ResolvedBeinServer
import com.example.data.model.Channel
import com.example.data.model.FavoriteCategory
import com.example.data.model.Playlist
import com.example.data.settings.CategoryLockManager
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.SavedBeinCategory
import com.example.data.settings.SettingsManager
import com.example.ui.FavoriteMenuDialogs
import com.example.ui.adapter.FavoriteListItem
import com.example.ui.adapter.FavoritesAdapter
import com.example.ui.dialog.CategoryPinDialog
import com.example.ui.dialog.MatchServerPickerDialog
import com.example.ui.dialog.MatchesSourceDialog
import kotlinx.coroutines.runBlocking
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
class MultiServerBeinAndCategoryPinTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        context.getSharedPreferences("zentv_settings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(CategoryLockManager.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        BeinChannelResolver.clearCache()
    }

    // Verbatim channel list from user attachment example_1_ea300360.txt
    private val example1Channels4k = listOf(
        "AR| BEIN SPORTS NEWS 4K S1",
        "AR| BEIN SPORTS NEWS 4K S2",
        "AR| BEIN SPORTS GLOBAL 4K S1",
        "AR| BEIN SPORTS GLOBAL 4K S2",
        "AR| BEIN SPORTS 1 4K S1",
        "AR| BEIN SPORTS 1 4K S2",
        "AR| BEIN SPORTS 1 4K S3",
        "AR| BEIN SPORTS 2 4K S1",
        "AR| BEIN SPORTS 2 4K S2",
        "AR| BEIN SPORTS 2 4K S3",
        "AR| BEIN SPORTS 3 4K S1",
        "AR| BEIN SPORTS 3 4K S2",
        "AR| BEIN SPORTS 3 4K S3",
        "AR| BEIN SPORTS 4 4K S1",
        "AR| BEIN SPORTS 4 4K S2",
        "AR| BEIN SPORTS 4 4K S3",
        "AR| BEIN SPORTS 5 4K S1",
        "AR| BEIN SPORTS 5 4K S2",
        "AR| BEIN SPORTS 5 4K S3",
        "AR| BEIN SPORTS 6 4K S1",
        "AR| BEIN SPORTS 6 4K S2",
        "AR| BEIN SPORTS 6 4K S3",
        "AR| BEIN SPORTS 7 4K S1",
        "AR| BEIN SPORTS 7 4K S2",
        "AR| BEIN SPORTS 7 4K S3",
        "AR| BEIN SPORTS 8 4K S1",
        "AR| BEIN SPORTS 8 4K S2",
        "AR| BEIN SPORTS 8 4K S3",
        "AR| BEIN SPORTS 9 4K S1",
        "AR| BEIN SPORTS 9 4K S2",
        "AR| BEIN SPORTS 9 4K S3"
    )

    // Verbatim channel list from user attachment example_2_bcf4976d.txt
    private val example2Channels8k = listOf(
        "AR| BEIN SPORTS NEWS 8K S1",
        "AR| BEIN SPORTS NEWS 8K S2",
        "AR| BEIN SPORTS GLOBAL 8K S1",
        "AR| BEIN SPORTS GLOBAL 8K S2",
        "AR| BEIN SPORTS 1 8K S1",
        "AR| BEIN SPORTS 1 8K S2",
        "AR| BEIN SPORTS 2 8K S1",
        "AR| BEIN SPORTS 2 8K S2",
        "AR| BEIN SPORTS 3 8K S1",
        "AR| BEIN SPORTS 3 8K S2",
        "AR| BEIN SPORTS 4 8K S1",
        "AR| BEIN SPORTS 4 8K S2",
        "AR| BEIN SPORTS 5 8K S1",
        "AR| BEIN SPORTS 5 8K S2",
        "AR| BEIN SPORTS 6 8K S1",
        "AR| BEIN SPORTS 6 8K S2",
        "AR| BEIN SPORTS 7 8K S1",
        "AR| BEIN SPORTS 7 8K S2",
        "AR| BEIN SPORTS 8 8K S1",
        "AR| BEIN SPORTS 8 8K S2",
        "AR| BEIN SPORTS 9 8K S1",
        "AR| BEIN SPORTS 9 8K S2"
    )

    @Test
    fun `pickAllChannelsForNumber maps example 1 4K and example 2 8K with 100 percent accuracy`() {
        for (n in 1..9) {
            val picks4k = BeinChannelResolver.pickAllChannelsForNumber(example1Channels4k, n) { it }
            assertEquals("Channel $n in 4K must return 3 servers", 3, picks4k.size)
            assertEquals(
                listOf(
                    "AR| BEIN SPORTS $n 4K S1",
                    "AR| BEIN SPORTS $n 4K S2",
                    "AR| BEIN SPORTS $n 4K S3"
                ),
                picks4k
            )
            assertTrue(picks4k.none { it.contains("NEWS") || it.contains("GLOBAL") })

            val picks8k = BeinChannelResolver.pickAllChannelsForNumber(example2Channels8k, n) { it }
            assertEquals("Channel $n in 8K must return 2 servers", 2, picks8k.size)
            assertEquals(
                listOf(
                    "AR| BEIN SPORTS $n 8K S1",
                    "AR| BEIN SPORTS $n 8K S2"
                ),
                picks8k
            )
            assertTrue(picks8k.none { it.contains("NEWS") || it.contains("GLOBAL") })
        }
    }

    @Test
    fun `resolveChannelsForMatch combines both example categories into 5 servers per channel`() = runBlocking {
        val db = ZenDatabaseHelper.getInstance(context)
        val p1 = Playlist(
            id = "pl_test_bein",
            name = "Test",
            sourceType = "URL",
            sourcePath = "http://test",
            channelCount = example1Channels4k.size + example2Channels8k.size,
            createdAt = 1L
        )
        val channels4k = example1Channels4k.mapIndexed { idx, name ->
            Channel(
                id = "c4k_$idx",
                playlistId = p1.id,
                playlistName = p1.name,
                name = name,
                logoUrl = null,
                groupTitle = "beIN 4K",
                streamUrl = "http://example.com/4k/$idx.m3u8",
                sortOrder = idx.toLong()
            )
        }
        val channels8k = example2Channels8k.mapIndexed { idx, name ->
            Channel(
                id = "c8k_$idx",
                playlistId = p1.id,
                playlistName = p1.name,
                name = name,
                logoUrl = null,
                groupTitle = "beIN 8K",
                streamUrl = "http://example.com/8k/$idx.m3u8",
                sortOrder = (100 + idx).toLong()
            )
        }
        db.insertPlaylist(p1, channels4k + channels8k)
        db.toggleFavoriteCategory(p1.id, p1.name, "beIN 4K", false, channels4k.size)
        db.toggleFavoriteCategory(p1.id, p1.name, "beIN 8K", false, channels8k.size)
        val fav4kId = db.buildFavoriteCategoryId(p1.id, "beIN 4K", false)
        val fav8kId = db.buildFavoriteCategoryId(p1.id, "beIN 8K", false)

        for (n in 1..9) {
            val servers = BeinChannelResolver.resolveChannelsForMatch(
                db = db,
                selectedCategoryIds = listOf("m3u:$fav4kId", "m3u:$fav8kId"),
                channelNumber = n
            )
            assertEquals("Combined servers for beIN SPORTS $n must be 5", 5, servers.size)
            assertEquals(
                listOf(
                    "AR| BEIN SPORTS $n 4K S1",
                    "AR| BEIN SPORTS $n 4K S2",
                    "AR| BEIN SPORTS $n 4K S3",
                    "AR| BEIN SPORTS $n 8K S1",
                    "AR| BEIN SPORTS $n 8K S2"
                ),
                servers.map { it.displayName }
            )
            assertTrue(servers.none { it.displayName.contains("NEWS") || it.displayName.contains("GLOBAL") })
        }
    }

    @Test
    fun `SettingsManager persists multiple beIN categories and migrates legacy single category`() {
        val prefs = context.getSharedPreferences("zentv_settings", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("bein_fav_category_id", "m3u:legacy_1")
            .putString("bein_fav_category_name", "beIN 4K")
            .commit()

        val settings = SettingsManager(context)
        assertEquals(MatchSourceMode.BEIN_SPORTS_AR, settings.getMatchSourceMode())
        assertEquals(listOf("m3u:legacy_1"), settings.getBeinFavoriteCategoryIds())
        assertEquals("beIN 4K", settings.getBeinFavoriteCategoryName())

        settings.setBeinFavoriteCategories(
            listOf(
                SavedBeinCategory("m3u:cat_a", "beIN 4K"),
                SavedBeinCategory("m3u:cat_b", "beIN 8K")
            )
        )
        assertEquals(listOf("m3u:cat_a", "m3u:cat_b"), settings.getBeinFavoriteCategoryIds())
        assertEquals("2 categories", settings.getBeinFavoriteCategoryName())

        settings.setBeinFavoriteCategories(emptyList())
        assertTrue(settings.getBeinFavoriteCategoryIds().isEmpty())
        assertEquals("", settings.getBeinFavoriteCategoryName())
    }

    @Test
    fun `CategoryLockManager stores salted SHA-256 hash never plaintext and handles unlock`() {
        val mgr = CategoryLockManager(context)
        val key = CategoryLockManager.m3uKey("fav_secret")
        assertFalse(mgr.isLocked(key))
        assertFalse(mgr.setPin(key, "12"))
        assertFalse(mgr.setPin(key, "abcd"))
        assertTrue(mgr.setPin(key, "4829"))
        assertTrue(mgr.isLocked(key))

        // Verify plaintext is NEVER persisted anywhere in SharedPreferences
        val rawMap = context.getSharedPreferences(CategoryLockManager.PREFS_NAME, Context.MODE_PRIVATE).all
        assertTrue(rawMap.values.none { it.toString().contains("4829") })

        assertFalse(mgr.verifyPin(key, "1111"))
        assertTrue(mgr.verifyPin(key, "4829"))
        assertFalse(mgr.unlock(key, "0000"))
        assertTrue(mgr.isLocked(key))
        assertTrue(mgr.unlock(key, "4829"))
        assertFalse(mgr.isLocked(key))
    }

    @Test
    fun `CategoryPinDialog handles set confirm mismatch shake verify and unlock`() {
        var savedPin: String? = null
        val setDialog = CategoryPinDialog(
            context = context,
            mode = CategoryPinDialog.Mode.SET_NEW,
            categoryTitle = "Movies",
            onPinConfirmed = { savedPin = it }
        )
        setDialog.show()
        shadowOf(Looper.getMainLooper()).idle()

        // First entry: 1234 -> transitions to confirm step
        listOf(1, 2, 3, 4).forEach { setDialog.appendDigit(it) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(context.getString(R.string.pin_title_confirm), setDialog.getTitleTextForTest())
        assertEquals(0, setDialog.getEnteredLengthForTest())

        // Wrong confirmation: 9999 -> mismatch error & stays showing
        listOf(9, 9, 9, 9).forEach { setDialog.appendDigit(it) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(setDialog.isShowing())
        assertEquals(null, savedPin)

        // Retry correct confirmation: 1234 -> confirms & dismisses
        listOf(1, 2, 3, 4).forEach { setDialog.appendDigit(it) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("1234", savedPin)
        assertFalse(setDialog.isShowing())

        // Hardware digit keys on VERIFY_OPEN
        var opened = false
        val verifyDialog = CategoryPinDialog(
            context = context,
            mode = CategoryPinDialog.Mode.VERIFY_OPEN,
            categoryTitle = "Movies",
            verifyPin = { it == "1234" },
            onSuccess = { opened = true }
        )
        verifyDialog.show()
        shadowOf(Looper.getMainLooper()).idle()
        val d = verifyDialog.getDialogForTest()
        listOf(
            KeyEvent.KEYCODE_1,
            KeyEvent.KEYCODE_2,
            KeyEvent.KEYCODE_3,
            KeyEvent.KEYCODE_4
        ).forEach { code ->
            d.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(opened)
        assertFalse(verifyDialog.isShowing())
    }

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-hdpi")
    fun `CategoryPinDialog and MatchServerPickerDialog fit cleanly in mobile landscape without overflow`() {
        val pinDlg = CategoryPinDialog(
            context = context,
            mode = CategoryPinDialog.Mode.VERIFY_OPEN,
            categoryTitle = "Sports 4K",
            verifyPin = { true }
        )
        pinDlg.show()
        val d = pinDlg.getDialogForTest()
        val dm = context.resources.displayMetrics
        val decor = d.window!!.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(d.window!!.attributes.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST)
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        assertTrue(
            "PIN dialog height (${decor.measuredHeight}) must fit mobile landscape height (${dm.heightPixels})",
            decor.measuredHeight <= dm.heightPixels
        )
        d.dismiss()

        val servers = (1..5).map { idx ->
            ResolvedBeinServer(
                target = BeinChannelTarget.M3uChannelTarget(
                    Channel(
                        id = "c$idx",
                        playlistId = "p1",
                        playlistName = "Test",
                        name = "AR| BEIN SPORTS 1 S$idx",
                        logoUrl = null,
                        groupTitle = "beIN",
                        streamUrl = "http://x/$idx.m3u8",
                        sortOrder = idx.toLong()
                    )
                ),
                displayName = "AR| BEIN SPORTS 1 S$idx",
                categoryTitle = "beIN 4K",
                stableKey = "k$idx"
            )
        }
        val picker = MatchServerPickerDialog(
            context = context,
            channelNumber = 1,
            servers = servers,
            onServerPicked = {}
        )
        picker.show()
        val pd = picker.getDialogForTest()
        val pDecor = pd.window!!.decorView
        pDecor.measure(
            View.MeasureSpec.makeMeasureSpec(pd.window!!.attributes.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((dm.heightPixels * 0.88f).toInt(), View.MeasureSpec.AT_MOST)
        )
        pDecor.layout(0, 0, pDecor.measuredWidth, pDecor.measuredHeight)
        val btnCancel = pd.findViewById<View>(R.id.btn_matches_source_cancel)
        assertTrue("Server picker Cancel must remain visible inside bounds", btnCancel.bottom <= pDecor.height)
        pd.dismiss()
    }

    @Test
    fun `Favorite category bar keeps identical fixed size for short and long two-line names`() {
        val adapter = FavoritesAdapter(
            onCategoryClick = {},
            onCategoryLongClick = {},
            onChannelClick = { _, _ -> },
            onChannelToggleFavorite = { _, _ -> }
        )
        val shortCat = FavoriteCategory(
            id = "c1",
            playlistId = "p1",
            playlistName = "Test",
            categoryName = "TV",
            isAllChannels = false,
            channelCount = 10,
            createdAt = 1L,
            displayName = "TV"
        )
        val longCat = FavoriteCategory(
            id = "c2",
            playlistId = "p1",
            playlistName = "Test",
            categoryName = "Very Long International Sports Championship Category Name",
            isAllChannels = false,
            channelCount = 10,
            createdAt = 2L,
            displayName = "Very Long International Sports Championship Category Name"
        )
        adapter.submitList(
            listOf(
                FavoriteListItem.CategoryItem(shortCat, shortCat.effectiveName("All")),
                FavoriteListItem.CategoryItem(longCat, longCat.effectiveName("All"))
            )
        )
        val rv = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, 4).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int = 4
                }
            }
            this.adapter = adapter
            measure(
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST)
            )
            layout(0, 0, 600, measuredHeight)
        }
        val vhShort = rv.findViewHolderForAdapterPosition(0)!!
        val vhLong = rv.findViewHolderForAdapterPosition(1)!!
        assertEquals(
            "Short and long favorite category bars must have identical width",
            vhShort.itemView.measuredWidth,
            vhLong.itemView.measuredWidth
        )
        assertEquals(
            "Short and long favorite category bars must have identical height",
            vhShort.itemView.measuredHeight,
            vhLong.itemView.measuredHeight
        )
        val expectedH = (76f * context.resources.displayMetrics.density).toInt()
        assertEquals(expectedH, vhShort.itemView.measuredHeight)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, vhShort.itemView.layoutParams.width)
    }

    @Test
    fun `Favorite options menu toggles Lock and Unlock category label accurately`() {
        val controller = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_ZenTV)

        FavoriteMenuDialogs.showOptionsMenu(
            activity = activity,
            title = "Movies",
            subtitle = "",
            isCategory = true,
            onRename = {},
            isCategoryLocked = false,
            onToggleLock = {},
            onRemove = {}
        )
        val d1 = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        assertNotNull(d1)
        assertEquals(
            activity.getString(R.string.fav_opt_lock_category),
            d1.findViewById<TextView>(R.id.tv_fav_opt_lock_label)!!.text.toString()
        )
        d1.dismiss()

        FavoriteMenuDialogs.showOptionsMenu(
            activity = activity,
            title = "Movies",
            subtitle = "",
            isCategory = true,
            onRename = {},
            isCategoryLocked = true,
            onToggleLock = {},
            onRemove = {}
        )
        val d2 = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        assertNotNull(d2)
        assertEquals(
            activity.getString(R.string.fav_opt_unlock_category),
            d2.findViewById<TextView>(R.id.tv_fav_opt_lock_label)!!.text.toString()
        )
        d2.dismiss()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `CategoryPinDialog uses wide two-pane layout and sleek 48dp Back button on Android TV`() {
        val pinDlg = CategoryPinDialog(
            context = context,
            mode = CategoryPinDialog.Mode.VERIFY_OPEN,
            categoryTitle = "Sports VIP",
            verifyPin = { true }
        )
        assertTrue("Android TV must use two-pane layout", pinDlg.isSideBySideForTest())
        pinDlg.show()
        val d = pinDlg.getDialogForTest()
        val dm = context.resources.displayMetrics
        val decor = d.window!!.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(d.window!!.attributes.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST)
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        assertTrue(
            "TV PIN dialog height (${decor.measuredHeight}) must fit comfortably within TV height (${dm.heightPixels})",
            decor.measuredHeight <= dm.heightPixels
        )
        val backBtn = pinDlg.getBackButtonForTest()
        assertTrue("Back button must maintain >=48dp touch height", backBtn.minimumHeight >= (48f * dm.density).toInt() - 1)
        assertTrue("Back button must maintain >=48dp touch width", backBtn.minimumWidth >= (48f * dm.density).toInt() - 1)
        d.dismiss()
    }
}
