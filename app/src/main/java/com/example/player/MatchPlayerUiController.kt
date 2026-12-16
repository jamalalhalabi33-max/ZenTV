package com.example.player

import android.animation.ValueAnimator
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.data.matches.MatchServer
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion

/**
 * Minimal Obsidian Gold HUD for Live Matches:
 * - Top-left row ONLY: Back button + available server pills directly beside it.
 * - Zero stream title, zero "LIVE NOW" indicator, zero connecting popup, zero buffer icon.
 * - Zero pause, rewind, fast-forward, or timeline seek controls.
 * - Clean, trapped horizontal D-pad navigation between Back and all available server pills.
 */
@OptIn(UnstableApi::class)
class MatchPlayerUiController(
    private val activity: PlayerActivity,
    private var playerView: PlayerView,
    private val controllerRoot: View,
    private val onServerSelected: (index: Int, server: MatchServer) -> Unit,
    private val onClosePlayer: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())

    private val hudGroup: View = controllerRoot.findViewById(R.id.match_hud_group)
    private val btnBack: View = controllerRoot.findViewById(R.id.btn_match_back)
    private val hsvServers: HorizontalScrollView = controllerRoot.findViewById(R.id.hsv_match_servers)
    private val serversContainer: LinearLayout = controllerRoot.findViewById(R.id.ll_match_servers_container)

    private val serverButtons = ArrayList<TextView>(8)
    private var servers: List<MatchServer> = emptyList()
    private var activeServerIndex: Int = 0
    private var isHudVisible = true
    private var isBuffering = false
    private var isDialogOpen = false
    private var activeErrorDialog: AlertDialog? = null

    private val hideHudRunnable = Runnable {
        if (!isDialogOpen && servers.isNotEmpty()) {
            hideController()
        }
    }

    init {
        FocusUtils.applyFocusHighlight(btnBack, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnBack)
        btnBack.setOnClickListener { onClosePlayer() }
        btnBack.nextFocusLeftId = R.id.btn_match_back
        btnBack.nextFocusUpId = R.id.btn_match_back
        btnBack.nextFocusDownId = R.id.btn_match_back
        btnBack.nextFocusRightId = R.id.btn_match_back

        playerView.setOnClickListener {
            if (isHudVisible) hideController() else showController(focusActiveServer = false)
        }
        controllerRoot.setOnClickListener {
            if (isHudVisible) hideController() else showController(focusActiveServer = false)
        }

        showController(focusActiveServer = false)
    }

    fun updatePlayerView(newPlayerView: PlayerView) {
        this.playerView = newPlayerView
        newPlayerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        newPlayerView.setOnClickListener {
            if (isHudVisible) hideController() else showController(focusActiveServer = false)
        }
    }

    fun setConnecting(connecting: Boolean) {
        isBuffering = connecting
        if (!connecting) {
            resetHideTimer()
        }
    }

    fun setServers(newServers: List<MatchServer>, selectedIndex: Int = 0) {
        servers = newServers
        activeServerIndex = selectedIndex.coerceIn(0, (newServers.size - 1).coerceAtLeast(0))
        serversContainer.removeAllViews()
        serverButtons.clear()

        if (newServers.isEmpty()) {
            btnBack.nextFocusRightId = R.id.btn_match_back
            return
        }

        val density = activity.resources.displayMetrics.density
        val minHeightPx = (48 * density).toInt()
        val hPadPx = (16 * density).toInt()
        val gapPx = (8 * density).toInt()
        val goldColor = ContextCompat.getColor(activity, R.color.zen_gold)
        val primaryColor = ContextCompat.getColor(activity, R.color.zen_text_primary)

        newServers.forEachIndexed { index, server ->
            val pill = TextView(activity).apply {
                id = View.generateViewId()
                text = server.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = minHeightPx
                minWidth = minHeightPx
                setPadding(hPadPx, 0, hPadPx, 0)
                setBackgroundResource(R.drawable.bg_vod_pill)
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = false
                isSelected = (index == activeServerIndex)
                setTextColor(if (index == activeServerIndex) goldColor else primaryColor)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    minHeightPx
                ).apply {
                    marginEnd = if (index < newServers.lastIndex) gapPx else 0
                }
                FocusUtils.applyFocusHighlight(this, scale = 1.0f, elevationDp = 0f)
                FocusUtils.applyPressFeedback(this)
                setOnFocusChangeListener { v, hasFocus ->
                    if (hasFocus) {
                        resetHideTimer()
                        hsvServers.post {
                            hsvServers.smoothScrollTo((v.left - 32).coerceAtLeast(0), 0)
                        }
                    }
                }
                setOnClickListener {
                    selectServerIndex(index, triggerCallback = true)
                }
            }
            serverButtons.add(pill)
            serversContainer.addView(pill)
        }

        // Clean single-row horizontal D-pad wiring: [Back] <-> [Server 1] <-> [Server 2] ...
        btnBack.nextFocusRightId = serverButtons.first().id
        btnBack.nextFocusLeftId = R.id.btn_match_back
        btnBack.nextFocusUpId = R.id.btn_match_back
        btnBack.nextFocusDownId = R.id.btn_match_back

        for (i in serverButtons.indices) {
            val pill = serverButtons[i]
            pill.nextFocusLeftId = if (i == 0) R.id.btn_match_back else serverButtons[i - 1].id
            pill.nextFocusRightId = if (i < serverButtons.lastIndex) serverButtons[i + 1].id else pill.id
            pill.nextFocusUpId = pill.id
            pill.nextFocusDownId = pill.id
        }

        showController(focusActiveServer = !MobileScreenHelper.isPortrait(activity) || MobileScreenHelper.isTelevisionDevice(activity))
    }

    fun selectServerIndex(index: Int, triggerCallback: Boolean) {
        if (index !in servers.indices) return
        activeServerIndex = index
        val goldColor = ContextCompat.getColor(activity, R.color.zen_gold)
        val primaryColor = ContextCompat.getColor(activity, R.color.zen_text_primary)
        serverButtons.forEachIndexed { idx, pill ->
            val selected = idx == index
            pill.isSelected = selected
            pill.setTextColor(if (selected) goldColor else primaryColor)
        }
        resetHideTimer()
        if (triggerCallback) {
            onServerSelected(index, servers[index])
        }
    }

    fun getServerCount(): Int = servers.size
    fun getActiveServerIndex(): Int = activeServerIndex
    fun getCurrentErrorDialog(): AlertDialog? = activeErrorDialog

    fun isControllerVisible(): Boolean = isHudVisible && hudGroup.visibility == View.VISIBLE

    fun showController(focusActiveServer: Boolean = true) {
        isHudVisible = true
        hudGroup.animate().cancel()
        val shouldFocus = focusActiveServer &&
            (!MobileScreenHelper.isPortrait(activity) || MobileScreenHelper.isTelevisionDevice(activity))
        val focusAction = {
            if (shouldFocus && isHudVisible) {
                val targetPill = serverButtons.getOrNull(activeServerIndex)
                if (targetPill != null) {
                    targetPill.requestFocus()
                    hsvServers.post {
                        hsvServers.smoothScrollTo((targetPill.left - 32).coerceAtLeast(0), 0)
                    }
                } else {
                    btnBack.requestFocus()
                }
            }
        }
        ZenMotion.cancelViewZeroScale(hudGroup)
        if (hudGroup.isLaidOut) {
            if (hudGroup.visibility != View.VISIBLE) {
                hudGroup.alpha = 0f
                hudGroup.visibility = View.VISIBLE
            }
            if (ValueAnimator.areAnimatorsEnabled()) {
                hudGroup.animate()
                    .alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                    .withEndAction {
                        hudGroup.alpha = 1f
                        focusAction()
                    }
                    .start()
            } else {
                val startAlpha = hudGroup.alpha
                val anim = ZenMotion.animateZeroScale(
                    durationMs = 200L,
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                    onUpdate = { _, p ->
                        hudGroup.alpha = startAlpha + (1f - startAlpha) * p
                    },
                    onEnd = {
                        hudGroup.alpha = 1f
                        focusAction()
                    }
                )
                ZenMotion.trackViewZeroScale(hudGroup, anim)
            }
        } else {
            hudGroup.alpha = 1f
            hudGroup.visibility = View.VISIBLE
            focusAction()
        }
        resetHideTimer()
    }

    fun hideController() {
        if (isDialogOpen) return
        isHudVisible = false
        ZenMotion.cancelViewZeroScale(hudGroup)
        hudGroup.animate().cancel()
        if (hudGroup.isLaidOut && hudGroup.visibility == View.VISIBLE) {
            if (ValueAnimator.areAnimatorsEnabled()) {
                hudGroup.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .setInterpolator(ZenMotion.EASE_OUT_INTERPOLATOR)
                    .withEndAction {
                        if (!isHudVisible) {
                            hudGroup.visibility = View.GONE
                            hudGroup.alpha = 1f
                        }
                    }
                    .start()
            } else {
                val startAlpha = hudGroup.alpha
                val anim = ZenMotion.animateZeroScale(
                    durationMs = 180L,
                    interpolator = ZenMotion.EASE_OUT_INTERPOLATOR,
                    onUpdate = { _, p ->
                        hudGroup.alpha = startAlpha * (1f - p)
                    },
                    onEnd = {
                        if (!isHudVisible) {
                            hudGroup.visibility = View.GONE
                            hudGroup.alpha = 1f
                        }
                    }
                )
                ZenMotion.trackViewZeroScale(hudGroup, anim)
            }
        } else {
            hudGroup.visibility = View.GONE
            hudGroup.alpha = 1f
        }
        handler.removeCallbacks(hideHudRunnable)
    }

    private fun resetHideTimer() {
        handler.removeCallbacks(hideHudRunnable)
        if (isHudVisible && !isDialogOpen && !isBuffering && servers.isNotEmpty()) {
            handler.postDelayed(hideHudRunnable, HUD_TIMEOUT_MS)
        }
    }

    /**
     * Handles TV D-pad & media keys:
     * - Pressing Back immediately exits and kills the match player.
     * - Strictly blocks/consumes Pause, Play/Pause, Rewind, Fast-Forward, Next, Previous, Space.
     * - Reveals top-left HUD and focuses active server pill when hidden.
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) {
                onClosePlayer()
            }
            return true
        }

        // Strictly forbid pause, rewind, or fast-forward in Live Match player
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MENU -> {
                    if (!isControllerVisible()) {
                        showController(focusActiveServer = true)
                        return true
                    }
                    resetHideTimer()
                    return false
                }
            }
        }
        return false
    }

    fun showErrorDialog(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        setConnecting(false)
        showController(focusActiveServer = false)
        handler.removeCallbacks(hideHudRunnable)
        isDialogOpen = true
        runCatching { activeErrorDialog?.dismiss() }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_ZenTV_Dialog)
            .setTitle(activity.getString(R.string.match_live_title))
            .setMessage(message.ifBlank { activity.getString(R.string.vod_error_playback) })
            .setPositiveButton(activity.getString(R.string.vod_dismiss)) { d, _ ->
                d.dismiss()
            }
            .setOnDismissListener {
                isDialogOpen = false
                activeErrorDialog = null
                MobileScreenHelper.applyImmersiveFullscreen(activity.window, activity)
                showController(focusActiveServer = true)
            }
            .create()

        activeErrorDialog = dialog
        dialog.show()
        ZenMotion.applyDialogEntrance(dialog)
        dialog.window?.let { win ->
            win.setBackgroundDrawableResource(R.drawable.bg_dialog)
            MobileScreenHelper.applyImmersiveFullscreen(win, activity)
            val dm = activity.resources.displayMetrics
            val targetW = minOf((440 * dm.density).toInt(), (dm.widthPixels * 0.88f).toInt())
            win.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
            ContextCompat.getColor(activity, R.color.zen_gold)
        )
    }

    fun release() {
        hudGroup.animate().cancel()
        runCatching { activeErrorDialog?.dismiss() }
        activeErrorDialog = null
        handler.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val HUD_TIMEOUT_MS = 4500L
    }
}
