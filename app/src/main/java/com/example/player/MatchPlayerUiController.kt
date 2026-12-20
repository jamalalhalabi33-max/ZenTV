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
    private val topBar: View = controllerRoot.findViewById(R.id.match_top_bar)
    private val btnBack: View = controllerRoot.findViewById(R.id.btn_match_back)
    private val hsvServers: HorizontalScrollView = controllerRoot.findViewById(R.id.hsv_match_servers)
    private val serversContainer: LinearLayout = controllerRoot.findViewById(R.id.ll_match_servers_container)

    private val serverButtons = ArrayList<TextView>(8)
    private var servers: List<MatchServer> = emptyList()
    private var activeServerIndex: Int = 0
    private var isHudVisible = true
    private var isBuffering = false
    private var isDialogOpen = false
    private var isEmbedMode = false
    private var activeErrorDialog: AlertDialog? = null
    var onEmbedFocusReturnRequested: (() -> Unit)? = null

    private val controllerRootClickListener = View.OnClickListener {
        if (!isEmbedMode) {
            if (isHudVisible) hideController() else showController(focusActiveServer = false)
        }
    }

    private val hideHudRunnable = Runnable {
        if (!isDialogOpen && (servers.isNotEmpty() || isEmbedMode)) {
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
        controllerRoot.setOnClickListener(controllerRootClickListener)

        showController(focusActiveServer = false)
    }

    fun setEmbedMode(enabled: Boolean) {
        isEmbedMode = enabled
        if (enabled) {
            controllerRoot.setOnClickListener(null)
            controllerRoot.isClickable = false
            topBar.layoutParams = (topBar.layoutParams as ViewGroup.LayoutParams).apply {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            topBar.background = null
            hsvServers.visibility = View.GONE
            showController(focusActiveServer = false)
        } else {
            controllerRoot.setOnClickListener(controllerRootClickListener)
            controllerRoot.isClickable = true
            topBar.layoutParams = (topBar.layoutParams as ViewGroup.LayoutParams).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
            }
            topBar.setBackgroundResource(R.drawable.bg_vod_top_scrim)
            hsvServers.visibility = View.VISIBLE
        }
    }

    fun isEmbedMode(): Boolean = isEmbedMode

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
        buildServerPills(newServers, selectedIndex)
        if (newServers.isNotEmpty()) {
            showController(focusActiveServer = !MobileScreenHelper.isPortrait(activity) || MobileScreenHelper.isTelevisionDevice(activity))
        }
    }

    /**
     * Updates the top-bar server pills (e.g. adding "Server 1 HD" after adaptive "Server 1")
     * without interrupting playback, stealing focus from an already hidden HUD, or resetting hide timer.
     */
    fun updateServersPreservingState(newServers: List<MatchServer>, activeStreamUrl: String) {
        if (newServers.isEmpty()) return
        val matchedIndex = newServers.indexOfFirst { it.streamUrl == activeStreamUrl }
            .takeIf { it >= 0 } ?: activeServerIndex.coerceIn(0, newServers.lastIndex)
        val hadFocusInBar = serverButtons.any { it.hasFocus() }
        val wasVisible = isHudVisible

        buildServerPills(newServers, matchedIndex)
        if (wasVisible && hadFocusInBar) {
            serverButtons.getOrNull(activeServerIndex)?.requestFocus()
        }
    }

    private fun buildServerPills(newServers: List<MatchServer>, selectedIndex: Int) {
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
                maxLines = 1
                isSingleLine = true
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

        // Clean single-row horizontal D-pad wiring: [Back] <-> [Server 1] <-> [Server 1 HD] <-> [Server 2] ...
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
        val shouldRestoreEmbedFocus = isEmbedMode && btnBack.hasFocus()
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
        if (shouldRestoreEmbedFocus) {
            onEmbedFocusReturnRequested?.invoke()
        }
        handler.removeCallbacks(hideHudRunnable)
    }

    private fun resetHideTimer() {
        handler.removeCallbacks(hideHudRunnable)
        if (isHudVisible && !isDialogOpen && !isBuffering && (servers.isNotEmpty() || isEmbedMode)) {
            val delayMs = if (isEmbedMode) EMBED_HUD_TIMEOUT_MS else HUD_TIMEOUT_MS
            handler.postDelayed(hideHudRunnable, delayMs)
        }
    }

    /**
     * Handles TV D-pad & media keys:
     * - Pressing Back immediately exits and kills the match player.
     * - In WebView embed mode, routes D-pad/Enter keys directly to WebView and uses MENU to toggle Back pill.
     * - In ExoPlayer mode, blocks Pause/Rewind/Fast-Forward and reveals top-left HUD when hidden.
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) {
                onClosePlayer()
            }
            return true
        }

        if (isEmbedMode) {
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (isControllerVisible()) {
                        hideController()
                        onEmbedFocusReturnRequested?.invoke()
                    } else {
                        showController(focusActiveServer = false)
                        btnBack.requestFocus()
                    }
                }
                return true
            }
            return false
        }

        // Strictly forbid pause, rewind, or fast-forward in Live Match ExoPlayer mode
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

    @Suppress("UNUSED_PARAMETER")
    fun showErrorDialog(message: String) {
        setConnecting(false)
        runCatching { activeErrorDialog?.dismiss() }
        activeErrorDialog = null
        isDialogOpen = false
    }

    fun release() {
        hudGroup.animate().cancel()
        runCatching { activeErrorDialog?.dismiss() }
        activeErrorDialog = null
        handler.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val HUD_TIMEOUT_MS = 4500L
        private const val EMBED_HUD_TIMEOUT_MS = 3500L
    }
}
