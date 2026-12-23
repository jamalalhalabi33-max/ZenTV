package com.example.ui.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.R
import java.lang.ref.WeakReference

/**
 * Minimal Obsidian Gold in-app notification banner replacing native Android Toasts.
 *
 * Non-focusable & non-clickable so it NEVER steals D-pad focus on Android TV or interrupts
 * video playback/gestures on mobile.
 */
object ZenToast {

    const val LENGTH_SHORT = 0
    const val LENGTH_LONG = 1

    private const val SHORT_DURATION_MS = 2_400L
    private const val LONG_DURATION_MS = 3_800L
    private const val TAG_ZEN_TOAST = "zen_toast_overlay"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeToastRef: WeakReference<View>? = null
    private var activeDismissRunnable: Runnable? = null

    @VisibleForTesting
    @Volatile
    var lastShownMessage: String? = null
        internal set

    fun show(context: Context?, @StringRes messageRes: Int, duration: Int = LENGTH_SHORT) {
        if (context == null) return
        val text = runCatching { context.getString(messageRes) }.getOrNull().orEmpty()
        if (text.isNotEmpty()) {
            show(context, text, duration)
        }
    }

    fun show(context: Context?, message: CharSequence?, duration: Int = LENGTH_SHORT) {
        val text = message?.toString()?.trim().orEmpty()
        if (context == null || text.isEmpty()) return
        lastShownMessage = text

        val showAction = Runnable {
            val activity = findActivity(context) ?: return@Runnable
            if (activity.isFinishing || activity.isDestroyed) return@Runnable
            val decor = activity.window?.decorView as? ViewGroup ?: return@Runnable
            showInDecor(activity, decor, text, duration)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showAction.run()
        } else {
            mainHandler.post(showAction)
        }
    }

    private fun showInDecor(activity: Activity, decor: ViewGroup, text: String, duration: Int) {
        dismissActiveImmediately()

        val density = activity.resources.displayMetrics.density
        val isTv = MobileScreenHelper.isTelevisionDevice(activity)
        val isPortrait = MobileScreenHelper.isPortrait(activity)
        val hPad = (18 * density).toInt()
        val vPad = (11 * density).toInt()
        val bottomMargin = when {
            isTv -> (44 * density).toInt()
            isPortrait -> (36 * density).toInt()
            else -> (24 * density).toInt()
        }

        val container = LinearLayout(activity).apply {
            tag = TAG_ZEN_TOAST
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setBackgroundResource(R.drawable.bg_zen_toast)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = 10f * density
        }

        // Subtle gold indicator dot matching ZenTV Obsidian Gold identity
        val dotSize = (6 * density).toInt().coerceAtLeast(1)
        val dot = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = (10 * density).toInt()
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ContextCompat.getColor(activity, R.color.zen_gold))
            }
        }
        container.addView(dot)

        val tv = TextView(activity).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(activity, R.color.zen_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 14f else 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            maxWidth = minOf(
                (440 * density).toInt(),
                (activity.resources.displayMetrics.widthPixels * 0.82f).toInt()
            )
            val font = runCatching { ResourcesCompat.getFont(activity, R.font.space_grotesk) }.getOrNull()
            typeface = font ?: Typeface.DEFAULT
            if (ArabicTypography.containsArabic(text)) {
                ArabicTypography.setText(this, text, bold = false)
            }
        }
        container.addView(tv)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            this.bottomMargin = bottomMargin
            marginStart = (16 * density).toInt()
            marginEnd = (16 * density).toInt()
        }

        container.alpha = 0f
        container.translationY = 12f * density
        decor.addView(container, lp)
        activeToastRef = WeakReference(container)

        container.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val delayMs = if (duration == LENGTH_LONG) LONG_DURATION_MS else SHORT_DURATION_MS
        val dismiss = Runnable {
            if (activeToastRef?.get() !== container) return@Runnable
            container.animate().cancel()
            container.animate()
                .alpha(0f)
                .translationY(8f * density)
                .setDuration(180L)
                .withEndAction {
                    runCatching { (container.parent as? ViewGroup)?.removeView(container) }
                    if (activeToastRef?.get() === container) {
                        activeToastRef = null
                    }
                }
                .start()
        }
        activeDismissRunnable = dismiss
        mainHandler.postDelayed(dismiss, delayMs)
    }

    fun dismissActiveImmediately() {
        activeDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        activeDismissRunnable = null
        activeToastRef?.get()?.let { old ->
            old.animate().cancel()
            runCatching { (old.parent as? ViewGroup)?.removeView(old) }
        }
        activeToastRef = null
    }

    private fun findActivity(context: Context): Activity? {
        var cur: Context? = context
        var depth = 0
        while (cur is ContextWrapper && depth < 10) {
            if (cur is Activity) return cur
            cur = cur.baseContext
            depth++
        }
        return null
    }
}
