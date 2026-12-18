package com.example

import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.VideoPlayerApp
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.StarterTab
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.adapter.PlayerListRow
import com.example.ui.adapter.SettingsGroupPosition
import com.example.ui.util.CenteredCategoryBarLayout
import com.example.ui.util.ZenLightweightMoveItemAnimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiPolishAndAnimationsTest {

    @Test
    fun `arabic main title stays left aligned and top bar does not clip`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null)
        val title = root.findViewById<TextView>(R.id.tv_main_title)
        val topBar = root.findViewById<ViewGroup>(R.id.content_top_bar)

        assertEquals(Gravity.LEFT or Gravity.CENTER_VERTICAL, title.gravity)
        assertEquals(View.TEXT_ALIGNMENT_GRAVITY, title.textAlignment)
        assertFalse(topBar.clipChildren)
        assertFalse(topBar.clipToPadding)
    }

    @Test
    fun `settings icons and labeled value layout keep title intact`() {
        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        val parent = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onStarterTabClick = {},
            onMatchSourceClick = {}
        )
        val sysApp = VideoPlayerApp(
            packageName = "system_default",
            label = "System Default",
            activityName = "",
            icon = null,
            isSystemDefault = true
        )
        adapter.applyFilter(ctx, "")
        adapter.submitData(
            newList = listOf(sysApp),
            currentPrefPackage = null,
            starterTab = StarterTab.HOME,
            matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
            beinCategoryName = "BEIN SPORTS"
        )

        val sysPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_PLAYER_DEFAULT)
        assertTrue(sysPos >= 0)
        val sysVh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(sysPos))
        adapter.onBindViewHolder(sysVh, sysPos)
        val sysIcon = sysVh.itemView.findViewById<android.widget.ImageView>(R.id.iv_player_icon)
        assertEquals(
            R.drawable.ic_settings_video_camera,
            shadowOf(sysIcon.drawable).createdFromResId
        )

        val starterPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_STARTER_TAB)
        assertTrue(starterPos >= 0)
        val starterVh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(starterPos))
        adapter.onBindViewHolder(starterVh, starterPos)
        val starterIcon = starterVh.itemView.findViewById<android.widget.ImageView>(R.id.iv_player_icon)
        assertEquals(
            R.drawable.ic_fit_screen,
            shadowOf(starterIcon.drawable).createdFromResId
        )

        adapter.submitData(
            newList = listOf(sysApp),
            currentPrefPackage = null,
            starterTab = StarterTab.SETTINGS,
            matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
            beinCategoryName = "BEIN SPORTS"
        )
        val starterPos2 = adapter.findPositionByRowTag(PlayerAdapter.TAG_STARTER_TAB)
        adapter.onBindViewHolder(starterVh, starterPos2)
        assertEquals(
            R.drawable.ic_fit_screen,
            shadowOf(starterIcon.drawable).createdFromResId
        )

        val matchPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_MATCH_SOURCE)
        assertTrue(matchPos >= 0)
        val matchVh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(matchPos))
        adapter.onBindViewHolder(matchVh, matchPos)
        val matchTitle = matchVh.itemView.findViewById<TextView>(R.id.tv_player_name)
        val matchValue = matchVh.itemView.findViewById<TextView>(R.id.tv_player_selected)
        val titleLp = matchTitle.layoutParams as LinearLayout.LayoutParams
        val valueLp = matchValue.layoutParams as LinearLayout.LayoutParams

        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, titleLp.width)
        assertEquals(0f, titleLp.weight, 0.001f)
        assertEquals(1, matchTitle.maxLines)
        assertEquals(0, valueLp.width)
        assertEquals(1f, valueLp.weight, 0.001f)
        assertEquals(1, matchValue.maxLines)
        assertEquals(Gravity.END or Gravity.CENTER_VERTICAL, matchValue.gravity)
    }

    @Test
    fun `favorite category bars measure uniform width even under AT_MOST`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val parent = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val shortCard = LayoutInflater.from(ctx)
            .inflate(R.layout.item_favorite_category_card, parent, false) as CenteredCategoryBarLayout
        val longCard = LayoutInflater.from(ctx)
            .inflate(R.layout.item_favorite_category_card, parent, false) as CenteredCategoryBarLayout

        shortCard.findViewById<TextView>(R.id.tv_category_name).text = "S+"
        longCard.findViewById<TextView>(R.id.tv_category_name).text = "Exxen & Tabii Spor Championship"

        val wSpec = View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.AT_MOST)
        val hSpec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST)
        shortCard.measure(wSpec, hSpec)
        longCard.measure(wSpec, hSpec)

        assertEquals(900, shortCard.measuredWidth)
        assertEquals(900, longCard.measuredWidth)
    }

    @Test
    fun `move animator uses smoother unhurried timings and add source dialogs meet 48dp`() {
        val animator = ZenLightweightMoveItemAnimator()
        assertEquals(240L, animator.removeDuration)
        assertEquals(340L, animator.moveDuration)
        assertTrue(animator.moveDuration > animator.removeDuration)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sourceTypeView = LayoutInflater.from(ctx).inflate(R.layout.dialog_add_source_type, null)
        val addPlaylistView = LayoutInflater.from(ctx).inflate(R.layout.dialog_add_playlist, null)
        assertNotNull(sourceTypeView.findViewById<View>(R.id.btn_source_type_m3u))
        assertNotNull(sourceTypeView.findViewById<View>(R.id.btn_source_type_stalker))
        assertEquals(
            (48 * ctx.resources.displayMetrics.density).toInt(),
            sourceTypeView.findViewById<View>(R.id.btn_source_type_cancel).layoutParams.height
        )
        assertEquals(
            (48 * ctx.resources.displayMetrics.density).toInt(),
            addPlaylistView.findViewById<View>(R.id.et_dialog_playlist_url).layoutParams.height
        )
        assertEquals(
            (48 * ctx.resources.displayMetrics.density).toInt(),
            addPlaylistView.findViewById<View>(R.id.btn_dialog_browse_file).layoutParams.height
        )
        assertEquals(
            (48 * ctx.resources.displayMetrics.density).toInt(),
            addPlaylistView.findViewById<View>(R.id.btn_dialog_add_url).layoutParams.height
        )
    }
}
