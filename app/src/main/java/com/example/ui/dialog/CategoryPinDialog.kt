package com.example.ui.dialog

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.data.settings.CategoryLockManager
import com.example.ui.util.MobileScreenHelper
import kotlin.math.exp
import kotlin.math.sin

/**
 * Custom built-in 4-digit PIN keypad dialog styled in ZenTV's solid Obsidian Gold menu language
 * (no blur/glass, no device soft keyboard).
 *
 * Uses a balanced two-pane layout on both Android TV and Mobile Landscape (left header/dots/Back
 * + hairline divider + right circular keypad), and a spacious vertical layout on Mobile Portrait.
 */
class CategoryPinDialog(
    private val context: Context,
    private val mode: Mode,
    private val categoryTitle: String = "",
    private val verifyPin: ((String) -> Boolean)? = null,
    private val onPinConfirmed: ((String) -> Unit)? = null,
    private val onSuccess: (() -> Unit)? = null,
    private val onCancelled: () -> Unit = {}
) {
    enum class Mode {
        VERIFY_OPEN,
        SET_NEW,
        VERIFY_UNLOCK
    }

    private val dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val spec = ZenDialogSpec.of(context)
    private val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }

    private val useSideBySide: Boolean = spec.isTv || spec.isMobileLandscape

    private val grotesk: Typeface? = ResourcesCompat.getFont(context, R.font.space_grotesk)
    private val unbounded: Typeface? = ResourcesCompat.getFont(context, R.font.unbounded)
    private val goldColor = ContextCompat.getColor(context, R.color.zen_gold)
    private val textPrimary = ContextCompat.getColor(context, R.color.zen_text_primary)
    private val textSecondary = ContextCompat.getColor(context, R.color.zen_text_secondary)
    private val dividerColor = ContextCompat.getColor(context, R.color.zen_border_subtle)
    private val dangerColor = ContextCompat.getColor(context, R.color.zen_danger)

    private val rootContainer: LinearLayout
    private val backButton: LinearLayout
    private val backIcon: ImageView
    private val backLabel: TextView
    private val lockBadge: FrameLayout
    private val tvTitle: TextView
    private val tvSubtitle: TextView
    private val dotsRow: LinearLayout
    private val dotViews = ArrayList<View>(CategoryLockManager.PIN_LENGTH)
    private val keypadGrid: LinearLayout
    private val digitButtons = HashMap<Int, View>(10)
    private val backspaceButton: View

    private val enteredDigits = StringBuilder(CategoryLockManager.PIN_LENGTH)
    private var firstSetPin: String? = null
    private var completed = false
    private var isErrorShowing = false
    private var shakeAnimator: ValueAnimator? = null
    private val pendingRunnables = ArrayList<Runnable>()

    init {
        val keySizeDp = when {
            spec.isMobileLandscape -> 50f
            spec.isTv -> 54f
            else -> 64f
        }
        val keyGapDp = when {
            spec.isMobileLandscape -> 10f
            spec.isTv -> 12f
            else -> 14f
        }
        val dotSizeDp = when {
            spec.isMobileLandscape -> 12f
            spec.isTv -> 13f
            else -> 13f
        }
        val dotGapDp = when {
            spec.isMobileLandscape -> 14f
            spec.isTv -> 16f
            else -> 18f
        }
        val padH = px(if (useSideBySide) 22f else 24f)
        val padV = px(if (spec.isMobileLandscape) 16f else 22f)

        rootContainer = LinearLayout(context).apply {
            orientation = if (useSideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(padH, padV, padH, padV)
            clipChildren = false
            clipToPadding = false
        }

        backIcon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(px(16f), px(16f))
            setImageResource(R.drawable.ic_back)
            setColorFilter(textPrimary)
            contentDescription = null
        }
        backLabel = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = px(6f) }
            text = context.getString(R.string.pin_btn_back)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (spec.isMobileLandscape) 12.5f else 13.5f)
            typeface = grotesk
            setTypeface(typeface, Typeface.BOLD)
        }

        // Sleek Obsidian Gold pill Back button (48dp touch target, zero permanent white pill)
        backButton = LinearLayout(context).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            minimumHeight = px(48f)
            minimumWidth = px(48f)
            setPadding(px(14f), px(10f), px(16f), px(10f))
            contentDescription = context.getString(R.string.pin_btn_back)
            tag = "pin_back_button"
            setBackgroundResource(R.drawable.bg_pin_back_btn)
            addView(backIcon)
            addView(backLabel)
            setOnClickListener { dialog.dismiss() }
            attachTapScale(this, pressScale = 0.94f)
            setOnFocusChangeListener { v, hasFocus ->
                val tint = if (hasFocus) goldColor else textPrimary
                backIcon.setColorFilter(tint)
                backLabel.setTextColor(tint)
                animateFocusScale(v, if (hasFocus && spec.isTv) 1.04f else 1.0f)
            }
        }

        val badgeSize = px(if (spec.isMobileLandscape) 34f else 38f)
        val badgeIconSize = px(if (spec.isMobileLandscape) 17f else 19f)
        lockBadge = FrameLayout(context).apply {
            setBackgroundResource(R.drawable.bg_settings_icon_box)
            addView(
                ImageView(context).apply {
                    setImageResource(
                        if (mode == Mode.VERIFY_UNLOCK) R.drawable.ic_lock_open else R.drawable.ic_lock
                    )
                    setColorFilter(goldColor)
                    contentDescription = null
                },
                FrameLayout.LayoutParams(badgeIconSize, badgeIconSize, Gravity.CENTER)
            )
        }

        tvTitle = TextView(context).apply {
            text = initialTitle()
            setTextColor(textPrimary)
            setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                when {
                    spec.isMobileLandscape -> 17.5f
                    spec.isTv -> 19.5f
                    else -> 19f
                }
            )
            typeface = unbounded
            letterSpacing = -0.02f
            gravity = if (useSideBySide) Gravity.START else Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            tag = "pin_title"
        }

        tvSubtitle = TextView(context).apply {
            text = categoryTitle
            visibility = if (categoryTitle.isNotBlank()) View.VISIBLE else View.INVISIBLE
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (spec.isMobileLandscape) 12f else 13f)
            typeface = grotesk
            gravity = if (useSideBySide) Gravity.START else Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            tag = "pin_subtitle"
        }

        dotsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (useSideBySide) Gravity.START else Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            tag = "pin_dots_row"
            for (i in 0 until CategoryLockManager.PIN_LENGTH) {
                val dot = View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(px(dotSizeDp), px(dotSizeDp)).apply {
                        if (i > 0) marginStart = px(dotGapDp)
                    }
                    setBackgroundResource(R.drawable.bg_pin_dot_empty)
                    tag = "pin_dot_$i"
                }
                dotViews.add(dot)
                addView(dot)
            }
        }

        val infoColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            if (useSideBySide) {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(backButton, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.START
                    bottomMargin = px(if (spec.isTv) 18f else 14f)
                })
                addView(lockBadge, LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                    gravity = Gravity.START
                    bottomMargin = px(if (spec.isTv) 10f else 8f)
                })
                addView(tvTitle, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                addView(tvSubtitle, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(4f) })
                addView(dotsRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(if (spec.isTv) 20f else 16f) })
            } else {
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                addView(backButton, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.START
                    bottomMargin = px(10f)
                })
                addView(lockBadge, LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = px(10f)
                })
                addView(tvTitle, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                addView(tvSubtitle, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(4f) })
                addView(dotsRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = px(18f)
                    bottomMargin = px(22f)
                })
            }
        }

        // Build 3x4 circular keypad
        keypadGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            tag = "pin_keypad"
        }

        val keySizePx = px(keySizeDp)
        val keyGapPx = px(keyGapDp)

        val rows = listOf(
            listOf(1, 2, 3),
            listOf(4, 5, 6),
            listOf(7, 8, 9)
        )
        rows.forEachIndexed { rowIdx, digits ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIdx > 0) topMargin = keyGapPx
                }
            }
            digits.forEachIndexed { colIdx, digit ->
                val btn = buildDigitButton(digit, spec.isMobileLandscape)
                digitButtons[digit] = btn
                row.addView(btn, LinearLayout.LayoutParams(keySizePx, keySizePx).apply {
                    if (colIdx > 0) marginStart = keyGapPx
                })
            }
            keypadGrid.addView(row)
        }

        // Bottom row: empty spacer | 0 | backspace
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = keyGapPx }
        }
        val spacer = View(context).apply {
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val zeroBtn = buildDigitButton(0, spec.isMobileLandscape)
        digitButtons[0] = zeroBtn
        backspaceButton = buildBackspaceButton(spec.isMobileLandscape)

        bottomRow.addView(spacer, LinearLayout.LayoutParams(keySizePx, keySizePx))
        bottomRow.addView(zeroBtn, LinearLayout.LayoutParams(keySizePx, keySizePx).apply {
            marginStart = keyGapPx
        })
        bottomRow.addView(backspaceButton, LinearLayout.LayoutParams(keySizePx, keySizePx).apply {
            marginStart = keyGapPx
        })
        keypadGrid.addView(bottomRow)

        rootContainer.addView(infoColumn)
        if (useSideBySide) {
            val divider = View(context).apply {
                setBackgroundColor(dividerColor)
            }
            rootContainer.addView(
                divider,
                LinearLayout.LayoutParams(px(1f), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginStart = px(18f)
                    marginEnd = px(20f)
                }
            )
        }
        rootContainer.addView(keypadGrid)

        wireDpadNavigation()

        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(rootContainer)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    appendDigit(keyCode - KeyEvent.KEYCODE_0)
                    true
                }
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                    appendDigit(keyCode - KeyEvent.KEYCODE_NUMPAD_0)
                    true
                }
                KeyEvent.KEYCODE_DEL -> {
                    deleteDigit()
                    true
                }
                else -> false
            }
        }

        dialog.setOnDismissListener {
            cleanupAnimations()
            if (!completed) onCancelled()
        }
    }

    private fun initialTitle(): String = when (mode) {
        Mode.VERIFY_OPEN -> context.getString(R.string.pin_title_enter)
        Mode.SET_NEW -> context.getString(R.string.pin_title_set)
        Mode.VERIFY_UNLOCK -> context.getString(R.string.pin_title_unlock)
    }

    private fun buildDigitButton(digit: Int, compact: Boolean): View {
        return FrameLayout(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            contentDescription = digit.toString()
            tag = "pin_key_$digit"
            setBackgroundResource(R.drawable.bg_pin_key)

            val label = TextView(context).apply {
                text = digit.toString()
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 19f else 21f)
                typeface = grotesk
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            addView(label, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                appendDigit(digit)
            }
            attachTapScale(this, pressScale = 0.90f)
            setOnFocusChangeListener { v, hasFocus ->
                label.setTextColor(if (hasFocus) goldColor else textPrimary)
                animateFocusScale(v, if (hasFocus && spec.isTv) 1.07f else 1.0f)
            }
        }
    }

    private fun buildBackspaceButton(compact: Boolean): View {
        val iconSize = px(if (compact) 20f else 22f)
        return FrameLayout(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            contentDescription = context.getString(R.string.pin_cd_backspace)
            tag = "pin_key_backspace"
            setBackgroundResource(R.drawable.bg_pin_key)

            val icon = ImageView(context).apply {
                setImageResource(R.drawable.ic_backspace)
                setColorFilter(textSecondary)
                contentDescription = null
            }
            addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                deleteDigit()
            }
            attachTapScale(this, pressScale = 0.90f)
            setOnFocusChangeListener { v, hasFocus ->
                icon.setColorFilter(if (hasFocus) goldColor else textSecondary)
                animateFocusScale(v, if (hasFocus && spec.isTv) 1.07f else 1.0f)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTapScale(view: View, pressScale: Float) {
        view.setOnTouchListener { v, event ->
            if (!ValueAnimator.areAnimatorsEnabled()) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(pressScale)
                        .scaleY(pressScale)
                        .setDuration(70L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val rest = if (v.hasFocus() && spec.isTv) 1.07f else 1.0f
                    v.animate().cancel()
                    v.animate()
                        .scaleX(rest)
                        .scaleY(rest)
                        .setDuration(140L)
                        .setInterpolator(OvershootInterpolator(1.2f))
                        .start()
                }
            }
            false
        }
    }

    private fun animateFocusScale(view: View, target: Float) {
        view.animate().cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.scaleX = target
            view.scaleY = target
            return
        }
        view.animate()
            .scaleX(target)
            .scaleY(target)
            .setDuration(120L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun wireDpadNavigation() {
        val d = digitButtons
        val b = backspaceButton.id
        val back = backButton.id
        val topUp = if (useSideBySide) -1 else back
        val leftColLeft = if (useSideBySide) back else -1

        // Row 1: 1 2 3
        d[1]?.apply {
            nextFocusUpId = if (topUp == -1) id else topUp
            nextFocusLeftId = if (leftColLeft == -1) id else leftColLeft
            nextFocusRightId = d[2]!!.id
            nextFocusDownId = d[4]!!.id
        }
        d[2]?.apply {
            nextFocusUpId = if (topUp == -1) id else topUp
            nextFocusLeftId = d[1]!!.id
            nextFocusRightId = d[3]!!.id
            nextFocusDownId = d[5]!!.id
        }
        d[3]?.apply {
            nextFocusUpId = if (topUp == -1) id else topUp
            nextFocusLeftId = d[2]!!.id
            nextFocusRightId = id
            nextFocusDownId = d[6]!!.id
        }
        // Row 2: 4 5 6
        d[4]?.apply {
            nextFocusUpId = d[1]!!.id
            nextFocusLeftId = if (leftColLeft == -1) id else leftColLeft
            nextFocusRightId = d[5]!!.id
            nextFocusDownId = d[7]!!.id
        }
        d[5]?.apply {
            nextFocusUpId = d[2]!!.id
            nextFocusLeftId = d[4]!!.id
            nextFocusRightId = d[6]!!.id
            nextFocusDownId = d[8]!!.id
        }
        d[6]?.apply {
            nextFocusUpId = d[3]!!.id
            nextFocusLeftId = d[5]!!.id
            nextFocusRightId = id
            nextFocusDownId = d[9]!!.id
        }
        // Row 3: 7 8 9
        d[7]?.apply {
            nextFocusUpId = d[4]!!.id
            nextFocusLeftId = if (leftColLeft == -1) id else leftColLeft
            nextFocusRightId = d[8]!!.id
            nextFocusDownId = d[0]!!.id
        }
        d[8]?.apply {
            nextFocusUpId = d[5]!!.id
            nextFocusLeftId = d[7]!!.id
            nextFocusRightId = d[9]!!.id
            nextFocusDownId = d[0]!!.id
        }
        d[9]?.apply {
            nextFocusUpId = d[6]!!.id
            nextFocusLeftId = d[8]!!.id
            nextFocusRightId = id
            nextFocusDownId = b
        }
        // Row 4: [empty] 0 [backspace]
        d[0]?.apply {
            nextFocusUpId = d[8]!!.id
            nextFocusLeftId = if (leftColLeft == -1) id else leftColLeft
            nextFocusRightId = b
            nextFocusDownId = id
        }
        backspaceButton.apply {
            nextFocusUpId = d[9]!!.id
            nextFocusLeftId = d[0]!!.id
            nextFocusRightId = id
            nextFocusDownId = id
        }
        // Back button
        backButton.apply {
            nextFocusUpId = id
            nextFocusLeftId = id
            nextFocusRightId = if (useSideBySide) d[1]!!.id else id
            nextFocusDownId = if (useSideBySide) id else d[1]!!.id
        }
    }

    fun appendDigit(digit: Int) {
        if (completed || digit !in 0..9) return
        if (isErrorShowing) {
            clearErrorStateImmediate()
        }
        if (enteredDigits.length >= CategoryLockManager.PIN_LENGTH) return
        enteredDigits.append(digit)
        updateDots(animateIndex = enteredDigits.length - 1, isError = false)
        if (enteredDigits.length == CategoryLockManager.PIN_LENGTH) {
            val candidate = enteredDigits.toString()
            postDelayedClean(90L) { handleCompletedEntry(candidate) }
        }
    }

    fun deleteDigit() {
        if (completed) return
        if (isErrorShowing) {
            clearErrorStateImmediate()
            return
        }
        if (enteredDigits.isEmpty()) return
        enteredDigits.deleteCharAt(enteredDigits.length - 1)
        updateDots(animateIndex = -1, isError = false)
    }

    private fun handleCompletedEntry(pin: String) {
        if (completed) return
        when (mode) {
            Mode.SET_NEW -> {
                val first = firstSetPin
                if (first == null) {
                    firstSetPin = pin
                    enteredDigits.clear()
                    tvTitle.text = context.getString(R.string.pin_title_confirm)
                    tvSubtitle.text = categoryTitle
                    tvSubtitle.setTextColor(textSecondary)
                    tvSubtitle.visibility = if (categoryTitle.isNotBlank()) View.VISIBLE else View.INVISIBLE
                    updateDots(animateIndex = -1, isError = false)
                } else if (first == pin) {
                    completed = true
                    dialog.dismiss()
                    onPinConfirmed?.invoke(pin)
                } else {
                    triggerWrongPinFeedback(R.string.pin_subtitle_mismatch)
                }
            }
            Mode.VERIFY_OPEN, Mode.VERIFY_UNLOCK -> {
                val ok = verifyPin?.invoke(pin) == true
                if (ok) {
                    completed = true
                    dialog.dismiss()
                    onSuccess?.invoke()
                } else {
                    triggerWrongPinFeedback(R.string.pin_subtitle_wrong)
                }
            }
        }
    }

    private fun triggerWrongPinFeedback(errorTextRes: Int) {
        isErrorShowing = true
        rootContainer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        tvSubtitle.text = context.getString(errorTextRes)
        tvSubtitle.setTextColor(dangerColor)
        tvSubtitle.visibility = View.VISIBLE
        updateDots(animateIndex = -1, isError = true)

        shakeAnimator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            dotsRow.translationX = 0f
            postDelayedClean(360L) {
                if (isErrorShowing && !completed) {
                    clearErrorStateImmediate()
                }
            }
            return
        }
        val maxShiftPx = px(12f).toFloat()
        shakeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380L
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val offset = (sin(t * Math.PI * 6.0) * exp(-t * 3.8) * maxShiftPx).toFloat()
                dotsRow.translationX = offset
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    dotsRow.translationX = 0f
                    if (isErrorShowing && !completed) {
                        postDelayedClean(120L) {
                            if (isErrorShowing && !completed) {
                                clearErrorStateImmediate()
                            }
                        }
                    }
                }

                override fun onAnimationCancel(animation: Animator) {
                    dotsRow.translationX = 0f
                }
            })
            start()
        }
    }

    private fun clearErrorStateImmediate() {
        shakeAnimator?.cancel()
        shakeAnimator = null
        dotsRow.translationX = 0f
        isErrorShowing = false
        enteredDigits.clear()
        updateDots(animateIndex = -1, isError = false)
        tvSubtitle.text = categoryTitle
        tvSubtitle.setTextColor(textSecondary)
        tvSubtitle.visibility = if (categoryTitle.isNotBlank()) View.VISIBLE else View.INVISIBLE
    }

    private fun updateDots(animateIndex: Int, isError: Boolean) {
        val filledCount = enteredDigits.length
        for (i in dotViews.indices) {
            val dot = dotViews[i]
            dot.animate().cancel()
            val bgRes = when {
                isError -> R.drawable.bg_pin_dot_error
                i < filledCount -> R.drawable.bg_pin_dot_filled
                else -> R.drawable.bg_pin_dot_empty
            }
            dot.setBackgroundResource(bgRes)
            if (i == animateIndex && !isError && ValueAnimator.areAnimatorsEnabled()) {
                dot.scaleX = 0.65f
                dot.scaleY = 0.65f
                dot.animate()
                    .scaleX(1.18f)
                    .scaleY(1.18f)
                    .setDuration(90L)
                    .withEndAction {
                        dot.animate()
                            .scaleX(1.0f)
                            .scaleY(1.0f)
                            .setDuration(110L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    .start()
            } else {
                dot.scaleX = 1.0f
                dot.scaleY = 1.0f
            }
        }
    }

    private fun postDelayedClean(delayMs: Long, action: () -> Unit) {
        val runnable = object : Runnable {
            override fun run() {
                pendingRunnables.remove(this)
                if (!completed) action()
            }
        }
        pendingRunnables.add(runnable)
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cleanupAnimations() {
        for (r in pendingRunnables) {
            mainHandler.removeCallbacks(r)
        }
        pendingRunnables.clear()
        shakeAnimator?.cancel()
        shakeAnimator = null
        dotsRow.translationX = 0f
        for (dot in dotViews) {
            dot.animate().cancel()
            dot.scaleX = 1.0f
            dot.scaleY = 1.0f
        }
    }

    fun show() {
        dialog.create()
        val window = dialog.window
        if (window != null) {
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setDimAmount(0.68f)
            val dm = context.resources.displayMetrics
            val maxW = when {
                spec.isTv -> 520f
                spec.isMobileLandscape -> 480f
                else -> 340f
            }
            val targetW = minOf(px(maxW), (dm.widthPixels * 0.92f).toInt())
            val maxH = (dm.heightPixels * 0.90f).toInt().coerceAtLeast(1)
            rootContainer.measure(
                View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val targetH = if (rootContainer.measuredHeight > maxH) maxH else WindowManager.LayoutParams.WRAP_CONTENT
            window.setLayout(targetW, targetH)
            window.setGravity(Gravity.CENTER)
        }
        dialog.show()
        dialog.window?.let { MobileScreenHelper.applyImmersiveFullscreen(it, context) }
        digitButtons[1]?.post {
            if (spec.isTv) digitButtons[1]?.requestFocus()
        }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun getEnteredLengthForTest(): Int = enteredDigits.length

    fun getTitleTextForTest(): String = tvTitle.text.toString()

    fun getSubtitleTextForTest(): String = tvSubtitle.text.toString()

    fun getDotsRowForTest(): LinearLayout = dotsRow

    fun getBackButtonForTest(): View = backButton

    fun isSideBySideForTest(): Boolean = useSideBySide
}
