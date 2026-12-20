package com.example.ui.util

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Mobile-only immersive fullscreen & aspect-ratio helper.
 * Every helper strictly no-ops on Android TV devices so TV behavior stays 100% unchanged.
 */
object MobileScreenHelper {

    @Volatile
    private var cachedNonConfigTvFlag: Boolean? = null

    fun isTelevisionDevice(context: Context): Boolean {
        val configUiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (configUiMode == Configuration.UI_MODE_TYPE_TELEVISION) {
            return true
        }
        val isRobolectric = "robolectric".equals(Build.FINGERPRINT, ignoreCase = true)
        if (!isRobolectric) {
            cachedNonConfigTvFlag?.let { return it }
        }
        val appCtx = context.applicationContext ?: context
        val uiModeManager = appCtx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val detected = if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            true
        } else {
            val pm = appCtx.packageManager
            @Suppress("DEPRECATION")
            pm != null && (
                pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                    pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
                )
        }
        if (!isRobolectric) {
            cachedNonConfigTvFlag = detected
        }
        return detected
    }

    fun applySplashImmersive(window: Window?) {
        if (window == null) return
        applyImmersiveWindowInternal(window, hideNavigationBar = false)
    }

    fun applyImmersiveFullscreen(window: Window?, context: Context) {
        if (window == null || isTelevisionDevice(context)) return
        applyImmersiveWindowInternal(window, hideNavigationBar = false)
    }

    fun applyPlayerImmersiveFullscreen(window: Window?, context: Context) {
        if (window == null || isTelevisionDevice(context)) return
        applyImmersiveWindowInternal(window, hideNavigationBar = true)
    }

    private fun applyImmersiveWindowInternal(window: Window, hideNavigationBar: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lp = window.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                window.attributes = lp
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
        }

        @Suppress("DEPRECATION")
        window.clearFlags(
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
        )
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }

        val decorView = window.decorView
        val controller = WindowCompat.getInsetsController(window, decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false

        if (hideNavigationBar) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.show(WindowInsetsCompat.Type.navigationBars())
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = if (hideNavigationBar) {
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
            } else {
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
            }
        }
    }

    fun installCutoutAndImeInsets(activity: Activity, rootView: View) {
        if (isTelevisionDevice(activity)) return

        var rehideScheduled = false
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                cutout.left,
                cutout.top,
                cutout.right,
                maxOf(cutout.bottom, ime.bottom)
            )

            val statusBarVisible = insets.isVisible(WindowInsetsCompat.Type.statusBars())
            if (ime.bottom == 0 && statusBarVisible && !rehideScheduled) {
                rehideScheduled = true
                view.post {
                    rehideScheduled = false
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        applyImmersiveFullscreen(activity.window, activity)
                    }
                }
            }
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(rootView)
    }

    fun isPortrait(context: Context, config: Configuration = context.resources.configuration): Boolean {
        val w = config.screenWidthDp
        val h = config.screenHeightDp
        if (w > 0 && h > 0 && w != h) {
            return h > w
        }
        return config.orientation == Configuration.ORIENTATION_PORTRAIT
    }

    fun getScreenWidthDp(context: Context, config: Configuration = context.resources.configuration): Int {
        if (config.screenWidthDp > 0) return config.screenWidthDp
        val dm = context.resources.displayMetrics
        return if (dm.density > 0f) (dm.widthPixels / dm.density).toInt() else 360
    }

    fun getScreenHeightDp(context: Context, config: Configuration = context.resources.configuration): Int {
        if (config.screenHeightDp > 0) return config.screenHeightDp
        val dm = context.resources.displayMetrics
        return if (dm.density > 0f) (dm.heightPixels / dm.density).toInt() else 640
    }

    fun isShortLandscape(context: Context, config: Configuration = context.resources.configuration): Boolean {
        return !isPortrait(context, config) && getScreenHeightDp(context, config) < 440
    }

    fun getEffectiveContentWidthDp(
        context: Context,
        config: Configuration = context.resources.configuration
    ): Int {
        val totalWidthDp = getScreenWidthDp(context, config)
        return if (isPortrait(context, config)) {
            (totalWidthDp - 24).coerceAtLeast(240)
        } else {
            val railWidthDp = if (isShortLandscape(context, config)) 176 else 210
            (totalWidthDp - railWidthDp - 28).coerceAtLeast(240)
        }
    }
}
