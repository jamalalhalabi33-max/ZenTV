package com.example

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.FavoriteCategory
import com.example.data.model.VideoPlayerApp
import com.example.data.settings.SettingsManager as DataSettingsManager
import com.example.player.MatchExoPlayerEngine
import com.example.player.PlayerActivity
import com.example.player.VodExoPlayerEngine
import com.example.player.ZeroStreamEngine
import com.example.settings.PlayerSettings
import com.example.settings.SettingsManager as PlayerSettingsManager
import com.example.ui.adapter.FavoriteListItem
import com.example.ui.adapter.FavoritesAdapter
import com.example.ui.util.CenteredCategoryBarLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPackageManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AfrExternalChooserAndFavBarsTest {

    @Test
    @OptIn(UnstableApi::class)
    fun `afr is completely disabled across settings and all exoplayer engines`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val playerSettingsMgr = PlayerSettingsManager(ctx)
        assertFalse(playerSettingsMgr.getSettings().autoFrameRate)
        playerSettingsMgr.setAutoFrameRate(true)
        assertFalse("AFR must stay disabled even if toggled true", playerSettingsMgr.getSettings().autoFrameRate)

        val enabledInput = PlayerSettings(
            amlogicFix = true,
            autoFrameRate = true,
            useSurfaceView = true,
            hardwareVideoDecoding = true,
            hardwareAudioDecoding = true,
            zeroRefreshEngine = true,
            testStreamUrl = "http://127.0.0.1/live.ts"
        )

        val zeroEngine = ZeroStreamEngine(context = ctx, settings = enabledInput, isVodContent = false)
        try {
            val exo = zeroEngine.initPlayer()
            assertEquals(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF, exo.videoChangeFrameRateStrategy)
        } finally {
            zeroEngine.release()
        }

        val matchEngine = MatchExoPlayerEngine(context = ctx)
        try {
            val exo = matchEngine.initPlayer()
            assertEquals(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF, exo.videoChangeFrameRateStrategy)
        } finally {
            matchEngine.release()
        }

        val vodEngine = VodExoPlayerEngine(context = ctx)
        try {
            val exo = vodEngine.initPlayer()
            assertEquals(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF, exo.videoChangeFrameRateStrategy)
        } finally {
            vodEngine.release()
        }
    }

    @Test
    fun `external player list and chooser exclude zentv itself`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val shadowPm = shadowOf(ctx.packageManager)

        val selfResolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = ctx.packageName
                name = PlayerActivity::class.java.name
                exported = true
            }
        }
        val selfComponent = ComponentName(ctx.packageName, PlayerActivity::class.java.name)
        shadowPm.addActivityIfNotPresent(selfComponent)
        shadowPm.addIntentFilterForActivity(
            selfComponent,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("http")
                addDataType("video/*")
            }
        )

        val settings = DataSettingsManager(ctx)
        settings.setPreferredPlayer(
            VideoPlayerApp(
                packageName = "",
                activityName = null,
                label = "System Default",
                icon = null,
                isSystemDefault = true
            )
        )
        // Only ZenTV installed -> chooser must return null instead of showing ZenTV
        assertNull(settings.buildStreamIntent("http://example.com/live.m3u8"))
        assertTrue(settings.getInstalledVideoPlayers().none { it.packageName == ctx.packageName })

        // Install a real external player (e.g. VLC) -> chooser must exclude ZenTV components
        val vlcComponent = ComponentName("org.videolan.vlc", "org.videolan.vlc.gui.video.VideoPlayerActivity")
        shadowPm.addActivityIfNotPresent(vlcComponent)
        shadowPm.addIntentFilterForActivity(
            vlcComponent,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("http")
                addDataType("video/*")
            }
        )
        assertTrue(settings.getInstalledVideoPlayers().any { it.packageName == "org.videolan.vlc" })
        assertTrue(settings.getInstalledVideoPlayers().none { it.packageName == ctx.packageName })

        // Even if prefPkg somehow matched ZenTV, it must be ignored
        settings.setPreferredPlayer(
            VideoPlayerApp(
                packageName = ctx.packageName,
                activityName = PlayerActivity::class.java.name,
                label = "ZenTV",
                icon = null
            )
        )
        val chooser = settings.buildStreamIntent("http://example.com/live.m3u8")
        assertNotNull(chooser)
        assertEquals(Intent.ACTION_CHOOSER, chooser!!.action)
        val excluded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, ComponentName::class.java)
        } else {
            @Suppress("DEPRECATION")
            chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS)?.filterIsInstance<ComponentName>()?.toTypedArray()
        }
        assertNotNull(excluded)
        val excludedList = excluded!!.toList()
        assertTrue(excludedList.contains(ComponentName(ctx, PlayerActivity::class.java)))
        assertTrue(excludedList.contains(ComponentName(ctx, MainActivity::class.java)))
    }

    @Test
    fun `favorite category bars stay uniform size, clip text, preserve 19_5sp, and reset non_match_parent width`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val parent = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val shortCard = LayoutInflater.from(ctx)
            .inflate(R.layout.item_favorite_category_card, parent, false) as CenteredCategoryBarLayout
        val longCard = LayoutInflater.from(ctx)
            .inflate(R.layout.item_favorite_category_card, parent, false) as CenteredCategoryBarLayout

        val shortTv = shortCard.findViewById<TextView>(R.id.tv_category_name)
        val longTv = longCard.findViewById<TextView>(R.id.tv_category_name)
        shortTv.text = "A"
        longTv.text = "Ultra Long International Sports & Movies Category Title That Wraps"

        assertTrue(shortCard.clipChildren)
        assertTrue(shortCard.clipToPadding)
        assertEquals(19.5f, shortTv.textSize / ctx.resources.displayMetrics.scaledDensity, 0.5f)

        val wSpec = View.MeasureSpec.makeMeasureSpec(420, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        shortCard.measure(wSpec, hSpec)
        shortCard.layout(0, 0, shortCard.measuredWidth, shortCard.measuredHeight)
        longCard.measure(wSpec, hSpec)
        longCard.layout(0, 0, longCard.measuredWidth, longCard.measuredHeight)

        assertEquals(420, shortCard.measuredWidth)
        assertEquals(420, longCard.measuredWidth)
        assertEquals(
            "Short 1-line and long 2-line favorite bars must stay uniform height",
            shortCard.measuredHeight,
            longCard.measuredHeight
        )
        assertTrue(
            "Title right (${longTv.right}) must never exceed inner right bound (${longCard.width - longCard.paddingRight})",
            longTv.right <= longCard.width - longCard.paddingRight
        )
        assertTrue(
            "Title left (${longTv.left}) must never be less than inner left bound (${longCard.paddingLeft})",
            longTv.left >= longCard.paddingLeft
        )

        // Verify FavoritesAdapter enforces MATCH_PARENT width even if mutated before bind
        val adapter = FavoritesAdapter({}, {}, { _, _ -> }, { _, _ -> })
        val vh = adapter.onCreateViewHolder(parent, FavoritesAdapter.VIEW_TYPE_CATEGORY) as FavoritesAdapter.FavCategoryViewHolder
        vh.itemView.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val cat = FavoriteCategory(
            id = "fav_1",
            playlistId = "pl_1",
            playlistName = "Test",
            categoryName = "Sports",
            isAllChannels = false,
            channelCount = 10,
            createdAt = 1L
        )
        vh.bind(FavoriteListItem.CategoryItem(cat, "Sports"))
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, vh.itemView.layoutParams.width)
        assertEquals(1.0f, vh.itemView.findViewById<TextView>(R.id.tv_category_name).scaleX, 0.001f)
    }
}
