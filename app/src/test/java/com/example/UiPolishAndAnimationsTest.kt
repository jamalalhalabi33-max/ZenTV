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
import com.example.ui.util.AdaptiveSquircleLogoLayout
import com.example.ui.util.CenteredCategoryBarLayout
import com.example.ui.util.ZenLightweightMoveItemAnimator
import com.example.ui.util.ZenMotion
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
        assertNotNull(root.findViewById<View>(R.id.fl_home_container))
        assertNotNull(root.findViewById<View>(R.id.btn_add_playlist))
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

    @Test
    fun `liquid pill scale executes 4 phase soft liquid curve and settles to identity`() {
        val out = FloatArray(3)

        // Rest at t = 0
        ZenMotion.evaluateLiquidPillScale(0f, 0.25f, 0.10f, out, reboundAmt = 0.04f)
        assertEquals(1f, out[0], 0.0001f)
        assertEquals(1f, out[1], 0.0001f)
        assertEquals(0f, out[2], 0.0001f)

        // Acceleration / fast glide peak around t = 0.34: elongates, squashes cross axis, trailing edge lags (< 0)
        ZenMotion.evaluateLiquidPillScale(0.34f, 0.25f, 0.10f, out, reboundAmt = 0.04f)
        assertTrue("Expected fast glide stretch > 1.20f, got ${out[0]}", out[0] > 1.20f)
        assertTrue("Expected vertical squash < 0.90f, got ${out[1]}", out[1] < 0.90f)
        assertTrue("Expected trailing-edge lag bias < 0f, got ${out[2]}", out[2] < 0f)

        // Arrival compression around t = 0.67: compresses, swells cross axis, leads into wall (> 0)
        ZenMotion.evaluateLiquidPillScale(0.67f, 0.25f, 0.10f, out, reboundAmt = 0.04f)
        assertTrue("Expected arrival compression < 0.93f, got ${out[0]}", out[0] < 0.93f)
        assertTrue("Expected perpendicular swell > 1.03f, got ${out[1]}", out[1] > 1.03f)
        assertTrue("Expected arrival lag bias > 0f, got ${out[2]}", out[2] > 0f)

        // Rebound around t = 0.86: subtle overshoot > 1.01f before rest
        ZenMotion.evaluateLiquidPillScale(0.86f, 0.25f, 0.10f, out, reboundAmt = 0.04f)
        assertTrue("Expected surface-tension rebound > 1.01f, got ${out[0]}", out[0] > 1.01f)

        // Rest at t = 1: exact identity
        ZenMotion.evaluateLiquidPillScale(1f, 0.25f, 0.10f, out, reboundAmt = 0.04f)
        assertEquals(1f, out[0], 0.0001f)
        assertEquals(1f, out[1], 0.0001f)
        assertEquals(0f, out[2], 0.0001f)
    }

    @Test
    fun `player adapter only inflates ZenRiveSwitchView for toggle rows`() {
        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        val parent = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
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
            beinCategoryName = ""
        )

        val playerPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_PLAYER_DEFAULT)
        assertTrue(playerPos >= 0)
        val playerVh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(playerPos))
        assertEquals(
            null,
            playerVh.itemView.findViewById<View>(R.id.sw_setting_toggle)
        )

        val hlsPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_FULL_HLS_MODE)
        assertTrue(hlsPos >= 0)
        val hlsVh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(hlsPos))
        val toggle = hlsVh.itemView.findViewById<View>(R.id.sw_setting_toggle)
        assertNotNull(toggle)
        assertTrue(toggle is com.example.ui.view.ZenRiveSwitchView)
        assertTrue(toggle.isClickable)
        assertFalse(toggle.isFocusable)
        assertTrue(ctx.resources.getResourceEntryName(R.raw.squash_toggle) == "squash_toggle")
    }

    @Test
    fun `adaptive squircle rasterizes non bitmap drawables through direct bitmap fit inside path`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val container = AdaptiveSquircleLogoLayout(ctx)
        val iv = ImageView(ctx).apply { id = R.id.iv_channel_logo }
        container.addView(iv, ViewGroup.LayoutParams(108, 108))

        val wideSvgLike = object : ColorDrawable(0xFFD4AF37.toInt()) {
            override fun getIntrinsicWidth(): Int = 400
            override fun getIntrinsicHeight(): Int = 200
        }
        iv.setImageDrawable(wideSvgLike)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(108, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(108, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 108, 108)
        container.draw(Canvas())

        assertTrue("Expected rasterized non-BitmapDrawable to use direct bitmap fit-inside path", container.isUsingDirectBitmapDraw())
        val bounds = container.getComputedSquircleBounds()
        assertTrue("Expected wider adaptive squircle for 2:1 drawable, got $bounds", bounds.width() > bounds.height())

        // Also ensure intrinsicWidth == -1 drawables rasterize cleanly through the direct bitmap path
        val unknownSizeDrawable: Drawable = ColorDrawable(0xFF336699.toInt())
        iv.setImageDrawable(unknownSizeDrawable)
        container.draw(Canvas())
        assertTrue(container.isUsingDirectBitmapDraw())
    }

    @Test
    fun `stalkerhek rust core bridge and CI release workflow are properly configured`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").exists() }
            ?: File("..")

        val requiredFiles = listOf(
            "rust-core/Cargo.toml",
            "rust-core/src/jni_bridge.rs",
            "rust-core/src/live_hls/mod.rs",
            "app/src/main/java/com/stalkerhek/tv/engine/RustEngineBridge.kt",
            ".github/workflows/sign.yml"
        )
        requiredFiles.forEach { rel ->
            assertTrue("Expected Stalkerhek file to exist: $rel", File(root, rel).exists())
        }

        val workflow = File(root, ".github/workflows/sign.yml").readText()
        assertTrue("Expected workflow to build rust-core via cargo ndk", workflow.contains("cargo ndk"))
        assertTrue("Expected workflow to decode debug.keystore fallback", workflow.contains("debug.keystore.base64"))
        assertTrue("Expected workflow to build signed release APK", workflow.contains("assembleRelease"))
        assertTrue("Expected workflow to use parallel Rust cache transfer", workflow.contains("actions/cache/save@v4"))
        assertTrue("Expected workflow to restore cached native libs", workflow.contains("actions/cache/restore@v4"))
        assertFalse("Expected workflow not to use Actions artifact uploads", workflow.contains("upload-artifact"))
        assertFalse("Expected workflow not to use Actions artifact downloads", workflow.contains("download-artifact"))
        assertFalse("Expected workflow not to run unit tests", workflow.contains("testDebugUnitTest"))
        assertTrue("Expected workflow to verify APK signature", workflow.contains("apksigner"))
        assertTrue("Expected workflow to pass version override", workflow.contains("versionNameOverride"))
        assertTrue("Expected workflow to delete previous releases", workflow.contains("gh release delete"))

        val proguard = File(root, "app/proguard-rules.pro").readText()
        assertTrue("Expected ProGuard keep rule for RustEngineBridge", proguard.contains("com.stalkerhek.tv.engine.**"))
    }

    @Test
    fun `file picker always places m3u and m3u8 files above folders and other files`() {
        val tempDir = kotlin.io.path.createTempDirectory("zentv_picker_test").toFile()
        try {
            val folderA = File(tempDir, "AAA_Folder").apply { mkdirs() }
            val folderDotM3u = File(tempDir, "000_fake.m3u").apply { mkdirs() }
            val txtFile = File(tempDir, "001_notes.txt").apply { writeText("hello") }
            val apkFile = File(tempDir, "app.apk").apply { writeText("bin") }
            val m3uLower = File(tempDir, "zebra.m3u").apply { writeText("#EXTM3U") }
            val m3u8Upper = File(tempDir, "Alpha.M3U8").apply { writeText("#EXTM3U") }
            val m3u8Lower = File(tempDir, "beta.m3u8").apply { writeText("#EXTM3U") }

            val sorted = com.example.ui.dialog.FilePickerDialog.sortEntries(
                listOf(folderA, folderDotM3u, txtFile, apkFile, m3uLower, m3u8Upper, m3u8Lower)
            )
            val names = sorted.map { it.name }
            assertEquals(
                listOf(
                    "Alpha.M3U8",
                    "beta.m3u8",
                    "zebra.m3u",
                    "000_fake.m3u",
                    "AAA_Folder",
                    "001_notes.txt",
                    "app.apk"
                ),
                names
            )
            assertFalse(com.example.ui.dialog.FilePickerDialog.isPlaylistFile(folderDotM3u))
            assertTrue(com.example.ui.dialog.FilePickerDialog.isPlaylistFile(m3u8Upper))
            assertTrue(com.example.ui.dialog.FilePickerDialog.isPlaylistFile(m3uLower))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `add source dialog reuses single window without dismissing dim layer on step transition`() {
        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        var capturedDialog: android.app.Dialog? = null
        var capturedContainer: ViewGroup? = null
        var sourceCancelled = false

        val src = com.example.ui.dialog.AddSourceTypeDialog(
            context = ctx,
            onSelectM3u = { d, c ->
                capturedDialog = d
                capturedContainer = c
                com.example.ui.dialog.AddPlaylistDialog(
                    context = ctx,
                    hostDialog = d,
                    hostContainer = c,
                    onAddUrl = { _, _ -> },
                    onAddFile = { _, _ -> }
                ).show()
            },
            onSelectStalker = { _, _ -> },
            onCancelled = { sourceCancelled = true }
        )
        src.show()
        val srcView = capturedContainer
        assertEquals(null, srcView)

        val field = com.example.ui.dialog.AddSourceTypeDialog::class.java.getDeclaredField("dialog")
        field.isAccessible = true
        val dialog = field.get(src) as android.app.Dialog
        assertTrue(dialog.isShowing)

        dialog.findViewById<View>(R.id.btn_source_type_m3u).performClick()
        assertSame("Expected AddSourceTypeDialog to hand off its SAME live Dialog window", dialog, capturedDialog)
        assertNotNull(capturedContainer)
        assertTrue("Dialog window must stay open (dim continuous) during step swap", dialog.isShowing)
        assertFalse("onCancelled must not fire on forward step selection", sourceCancelled)

        // Advance Robolectric animations/looper so swap completes cleanly
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(dialog.isShowing)
        dialog.dismiss()
    }

    @Test
    @Config(qualifiers = "w840dp-h390dp-land")
    fun `landscape mobile places home add button at bottom trailing with safe margins and scroll clearance`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val addBtn = activity.findViewById<View>(R.id.btn_add_playlist)
            val rvPlaylists = activity.findViewById<View>(R.id.rv_playlists)
            val flHome = activity.findViewById<View>(R.id.fl_home_container)
            val density = activity.resources.displayMetrics.density

            assertSame(flHome, addBtn.parent)
            val lp = addBtn.layoutParams as android.widget.FrameLayout.LayoutParams
            assertEquals(Gravity.BOTTOM or Gravity.END, lp.gravity)
            assertTrue("Expected safe bottom margin >= 16dp, got ${lp.bottomMargin / density}dp", lp.bottomMargin >= (15.5f * density).toInt())
            assertTrue("Expected touch target >= 48dp, got ${lp.width / density}dp", lp.width >= (47.5f * density).toInt())
            assertEquals(lp.width, lp.height)
            assertTrue(
                "Expected bottom scroll padding >= 80dp on rv_playlists, got ${rvPlaylists.paddingBottom / density}dp",
                rvPlaylists.paddingBottom >= (79.5f * density).toInt()
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `compensateTvDurationMs compensates 0_5x on TV without changing 1_0x or mobile or 0_0x`() {
        assertEquals(430L, com.example.ui.util.ZenMotion.compensateTvDurationMs(215L, 0.5f, isTv = true))
        assertEquals(190L, com.example.ui.util.ZenMotion.compensateTvDurationMs(95L, 0.5f, isTv = true))
        assertEquals(430L, com.example.ui.util.ZenMotion.compensateTvDurationMs(215L, 0.25f, isTv = true))
        assertEquals(215L, com.example.ui.util.ZenMotion.compensateTvDurationMs(215L, 1.0f, isTv = true))
        assertEquals(215L, com.example.ui.util.ZenMotion.compensateTvDurationMs(215L, 0.0f, isTv = true))
        assertEquals(215L, com.example.ui.util.ZenMotion.compensateTvDurationMs(215L, 0.5f, isTv = false))
    }

    @Test
    fun `evictLogo deletes permanent svg png img and tmp files`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val url = "https://example.com/old-logo.svg"
        val dir = java.io.File(ctx.filesDir, "zentv_fav_logos_perm").apply { mkdirs() }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.trim().toByteArray(Charsets.UTF_8))
        val key = buildString(digest.size * 2) {
            for (b in digest) append(String.format("%02x", b))
        }
        val files = listOf(
            java.io.File(dir, "$key.svg"),
            java.io.File(dir, "$key.png"),
            java.io.File(dir, "$key.img"),
            java.io.File(dir, "$key.svg.tmp"),
            java.io.File(dir, "$key.png.tmp"),
            java.io.File(dir, "$key.img.tmp")
        )
        files.forEach { it.writeText("dummy") }
        assertTrue(files.all { it.exists() })

        com.example.data.image.TvImageLoader.get(ctx).evictLogo(url, deletePermanent = true, context = ctx)

        files.forEach { f ->
            assertFalse("Expected ${f.name} to be deleted on permanent logo eviction", f.exists())
        }
    }

    @Test
    fun `tv nav pill drawables use InsetDrawable to prevent edge stroke slivers`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val focusDrawable = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.bg_nav_focus_pill)
        val slidingDrawable = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.bg_nav_sliding_pill)
        assertTrue(focusDrawable is android.graphics.drawable.InsetDrawable)
        assertTrue(slidingDrawable is android.graphics.drawable.InsetDrawable)
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-television")
    fun `content flipper is focusable on TV to hold focus during transitions`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val flipper = activity.findViewById<View>(R.id.content_flipper)
            assertTrue("content_flipper must be focusable to anchor TV transitions", flipper.isFocusable)
            assertFalse("content_flipper must not trap touch focus", flipper.isFocusableInTouchMode)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-television")
    fun `isTelevisionDevice detects television qualifier`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(ctx))
    }

    @Test
    @Config(qualifiers = "w411dp-h915dp-port")
    fun `isTelevisionDevice returns false on phone qualifier`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(ctx))
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-television")
    fun `tv drill open and close animations settle cleanly with LAYER_TYPE_NONE`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val target = View(ctx)
        ZenMotion.animateDrillOpen(target, isTv = true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(View.LAYER_TYPE_NONE, target.layerType)
        assertEquals(0f, target.translationX, 0.001f)
        assertEquals(1f, target.scaleX, 0.001f)
        assertEquals(1f, target.alpha, 0.001f)

        ZenMotion.animateDrillClose(target, isTv = true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(View.LAYER_TYPE_NONE, target.layerType)
        assertEquals(0f, target.translationX, 0.001f)
        assertEquals(1f, target.alpha, 0.001f)
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-television")
    fun `tv focus highlight caps elevation shadow cost at 2dp while keeping positive Z`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val card = View(ctx).apply { isFocusable = true }
        val density = ctx.resources.displayMetrics.density
        com.example.ui.util.FocusUtils.applyFocusHighlight(card, scale = 1.03f, elevationDp = 6f)

        card.onFocusChangeListener?.onFocusChange(card, true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Expected positive translationZ on TV focus", card.translationZ > 0f)
        assertTrue(
            "Expected TV focus translationZ capped at <= 2dp (${2f * density}), got ${card.translationZ}",
            card.translationZ <= 2f * density + 0.05f
        )

        card.onFocusChangeListener?.onFocusChange(card, false)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0f, card.translationZ, 0.05f)
    }

    @Test
    fun `ZenRiveSwitchView uses Obsidian Gold dark colors, thicker shorter pill, and smooth spring settlement`() {
        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        // Dark OFF track (not light cream) and high-contrast OFF/ON knobs
        val offRgb = com.example.ui.view.ZenRiveSwitchView.COLOR_TRACK_OFF
        val onRgb = com.example.ui.view.ZenRiveSwitchView.COLOR_TRACK_ON
        val knobOffRgb = com.example.ui.view.ZenRiveSwitchView.COLOR_KNOB_OFF
        val knobOnRgb = com.example.ui.view.ZenRiveSwitchView.COLOR_KNOB_ON
        val baseGold = androidx.core.content.ContextCompat.getColor(ctx, R.color.zen_gold)

        assertTrue(
            "OFF track must be dark obsidian matching dark theme",
            androidx.core.graphics.ColorUtils.calculateLuminance(offRgb) < 0.05
        )
        val hsvBase = FloatArray(3)
        val hsvSwitch = FloatArray(3)
        android.graphics.Color.colorToHSV(baseGold, hsvBase)
        android.graphics.Color.colorToHSV(onRgb, hsvSwitch)
        assertTrue(
            "Switch gold must be slightly more saturated than base zen_gold (${hsvSwitch[1]} vs ${hsvBase[1]})",
            hsvSwitch[1] > hsvBase[1] && kotlin.math.abs(hsvSwitch[0] - hsvBase[0]) < 10f
        )
        assertTrue(
            "OFF knob contrast on dark track must be >= 4.5:1",
            androidx.core.graphics.ColorUtils.calculateContrast(knobOffRgb, offRgb) >= 4.5
        )
        assertTrue(
            "ON knob contrast on saturated gold track must be >= 4.5:1",
            androidx.core.graphics.ColorUtils.calculateContrast(knobOnRgb, onRgb) >= 4.5
        )

        // Shorter & thicker 54dp x 36dp measured box with DEFAULT_TRACK_SCALE == 2.3f preserved
        val sw = com.example.ui.view.ZenRiveSwitchView(ctx)
        assertEquals(2.3f, com.example.ui.view.ZenRiveSwitchView.DEFAULT_TRACK_SCALE, 0.001f)
        val density = ctx.resources.displayMetrics.density
        sw.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        assertEquals((54f * density + 0.5f).toInt(), sw.measuredWidth)
        assertEquals((36f * density + 0.5f).toInt(), sw.measuredHeight)

        // Attach to window container, animate ON -> interrupt mid-flight OFF -> pauseIfRunning settles cleanly
        val container = LinearLayout(ctx)
        container.addView(sw)
        val window = android.view.WindowManager.LayoutParams()
        val decor = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).create().start().get()
        decor.setContentView(container)

        sw.setChecked(true, animate = true)
        assertTrue(sw.isChecked)
        sw.setChecked(false, animate = true)
        assertFalse(sw.isChecked)
        sw.pauseIfRunning()
        sw.draw(Canvas(android.graphics.Bitmap.createBitmap(120, 80, android.graphics.Bitmap.Config.ARGB_8888)))
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-port")
    fun `mobile settings rows shrink very slightly on press and bar click never toggles switch`() {
        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        var toggledCount = 0
        var lastToggledValue: Boolean? = null
        val parent = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onFullHlsModeToggle = { enabled ->
                toggledCount++
                lastToggledValue = enabled
            }
        )
        adapter.submitData(
            newList = emptyList(),
            currentPrefPackage = null,
            starterTab = StarterTab.HOME,
            matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
            beinCategoryName = "",
            fullHlsModeEnabled = false
        )
        val hlsPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_FULL_HLS_MODE)
        assertTrue(hlsPos >= 0)
        val vh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(hlsPos))
        adapter.onBindViewHolder(vh, hlsPos)
        val row = vh.itemView
        val sw = row.findViewById<com.example.ui.view.ZenRiveSwitchView>(R.id.sw_setting_toggle)
        assertFalse(sw.isChecked)

        // Pressing the bar itself shrinks very slightly (~0.993f) and NEVER toggles the switch
        val down = android.view.MotionEvent.obtain(0L, 0L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
        row.dispatchTouchEvent(down)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Expected subtle shrink >= 0.99f and < 1.0f, got ${row.scaleX}", row.scaleX in 0.99f..0.999f)
        assertTrue("Expected subtle shrink >= 0.99f and < 1.0f, got ${row.scaleY}", row.scaleY in 0.99f..0.999f)
        down.recycle()

        row.performClick()
        assertEquals(0, toggledCount)
        assertFalse("Pressing the bar on mobile must not change switch", sw.isChecked)

        // Clicking directly on the switch toggles cleanly and supports rapid spamming
        sw.performClick()
        assertEquals(1, toggledCount)
        assertEquals(true, lastToggledValue)
        assertTrue(sw.isChecked)

        sw.performClick()
        sw.performClick()
        sw.performClick()
        assertEquals(4, toggledCount)
        assertFalse(sw.isChecked)
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-television")
    fun `tv settings rows keep subtle imperceptible dpad press scale and toggle on row click`() {
        val baseCtx = ApplicationProvider.getApplicationContext<Context>()
        val uiMode = org.robolectric.Shadows.shadowOf(
            baseCtx.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager
        )
        uiMode.currentModeType = android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
        val ctx = androidx.appcompat.view.ContextThemeWrapper(baseCtx, R.style.Theme_ZenTV)
        var toggled: Boolean? = null
        val parent = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onFullHlsModeToggle = { toggled = it }
        )
        adapter.submitData(
            newList = emptyList(),
            currentPrefPackage = null,
            starterTab = StarterTab.HOME,
            matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
            beinCategoryName = "",
            fullHlsModeEnabled = false
        )
        val hlsPos = adapter.findPositionByRowTag(PlayerAdapter.TAG_FULL_HLS_MODE)
        assertTrue(hlsPos >= 0)
        val vh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(hlsPos))
        adapter.onBindViewHolder(vh, hlsPos)
        val row = vh.itemView
        val sw = row.findViewById<com.example.ui.view.ZenRiveSwitchView>(R.id.sw_setting_toggle)
        assertFalse(sw.isClickable)

        val downKey = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER)
        row.dispatchKeyEvent(downKey)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(
            "Expected TV settings row press scale >= 0.99f (imperceptible nudge), got ${row.scaleX}",
            row.scaleX >= 0.99f && row.scaleY >= 0.99f
        )

        row.performClick()
        assertEquals(true, toggled)
        assertTrue(sw.isChecked)
    }

    @Test
    fun `ZenRiveSwitchView click pulse is 1_03x at 75 percent of switch duration and spam resistant`() {
        assertEquals(
            (com.example.ui.view.ZenRiveSwitchView.SWITCH_ANIMATION_DURATION_MS * 3L) / 4L,
            com.example.ui.view.ZenRiveSwitchView.CLICK_PULSE_DURATION_MS
        )
        assertEquals(1.03f, com.example.ui.view.ZenRiveSwitchView.CLICK_PULSE_SCALE, 0.0001f)

        val ctx = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_ZenTV
        )
        val sw = com.example.ui.view.ZenRiveSwitchView(ctx)
        val container = LinearLayout(ctx).apply { addView(sw) }
        val decor = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).create().start().get()
        decor.setContentView(container)

        // Rapidly spam pulse + state reversals and verify scale never exceeds 1.03f and settles at 1.0f
        repeat(12) { idx ->
            sw.triggerClickPulse()
            sw.setChecked(idx % 2 == 0, animate = true)
            assertTrue("Pulse scale must never exceed 1.03f, was ${sw.scaleX}", sw.scaleX in 1.0f..1.0301f)
            assertTrue("Pulse scaleY must never exceed 1.03f, was ${sw.scaleY}", sw.scaleY in 1.0f..1.0301f)
        }
        sw.pauseIfRunning()
        assertEquals(1.0f, sw.scaleX, 0.0001f)
        assertEquals(1.0f, sw.scaleY, 0.0001f)
    }
}
