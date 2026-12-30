package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.matches.ResolvedBeinServer
import com.example.ui.util.ArabicTypography
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import com.example.ui.util.ZenMotion

/**
 * Obsidian Gold dialog listing all resolved servers for a beIN SPORTS channel
 * (e.g. S1, S2, S3 across multiple selected favorite categories).
 */
class MatchServerPickerDialog(
    private val context: Context,
    private val channelNumber: Int,
    private val servers: List<ResolvedBeinServer>,
    private val onServerPicked: (ResolvedBeinServer) -> Unit,
    private val onCancelled: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)
    private val rootView: View
    private val tvTitle: TextView
    private val tvHeader: TextView
    private val rvServers: RecyclerView
    private val btnCancel: Button
    private val btnSave: Button
    private var picked = false
    private var unregisterOrientation: (() -> Unit)? = null

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_matches_source, null)
        rootView = view
        dialog.setContentView(view)

        tvTitle = view.findViewById(R.id.tv_matches_source_dialog_title)
        tvHeader = view.findViewById(R.id.tv_bein_category_header)
        view.findViewById<View>(R.id.tv_bein_selected_count).visibility = View.GONE
        view.findViewById<View>(R.id.tv_bein_categories_empty).visibility = View.GONE
        rvServers = view.findViewById(R.id.rv_bein_categories)
        btnCancel = view.findViewById(R.id.btn_matches_source_cancel)
        btnSave = view.findViewById(R.id.btn_matches_source_save)
        btnSave.visibility = View.GONE

        tvTitle.text = ArabicTypography.formatLatin(context, R.string.match_server_picker_title, channelNumber)
        tvHeader.text = ArabicTypography.formatLatin(context, R.string.match_server_picker_subtitle, servers.size)

        applySpec(null)

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnCancel.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    focusServerAt(servers.lastIndex)
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }

        rvServers.isFocusable = false
        rvServers.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        rvServers.layoutManager = LinearLayoutManager(context)
        rvServers.itemAnimator = null
        ZenMotion.attachSmoothScrollPhysics(rvServers)
        rvServers.adapter = ServerAdapter()

        dialog.setOnDismissListener {
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            if (!picked) onCancelled()
        }
    }

    private fun applySpec(config: android.content.res.Configuration?) {
        val spec = ZenDialogSpec.of(context, config)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val pad = px(spec.paddingDp)
        rootView.setPadding(pad, pad, pad, pad)
        tvTitle.textSize = spec.formTitleSizeSp
        tvHeader.textSize = spec.labelSizeSp
        (btnCancel.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
            height = px(spec.controlHeightDp).coerceAtLeast(px(40f))
            marginEnd = 0
        }
        btnCancel.textSize = spec.buttonTextSizeSp
    }

    internal fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!dialog.isShowing) return
        applySpec(newConfig)
        updateWindowBounds(newConfig)
    }

    private fun focusServerAt(index: Int): Boolean {
        if (servers.isEmpty()) return false
        val safeIdx = index.coerceIn(0, servers.lastIndex)
        val vh = rvServers.findViewHolderForAdapterPosition(safeIdx)
        if (vh != null) return vh.itemView.requestFocus()
        rvServers.scrollToPosition(safeIdx)
        rvServers.post {
            rvServers.findViewHolderForAdapterPosition(safeIdx)?.itemView?.requestFocus()
        }
        return true
    }

    private fun updateWindowBounds(config: android.content.res.Configuration? = null) {
        val window = dialog.window ?: return
        val spec = ZenDialogSpec.of(context, config)
        val (_, screenH) = ZenDialogSpec.effectiveDisplaySizePx(context, config)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, spec.maxWidthDp, config)
        val bottomMarginPx = ZenDialogSpec.dp(context, 16f)
        val maxHeight = ((screenH * 0.88f).toInt() - bottomMarginPx).coerceAtLeast(1)

        rvServers.visibility = View.GONE
        rootView.measure(
            View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val chromeHeight = rootView.measuredHeight
        rvServers.visibility = View.VISIBLE

        val rowApproxPx = ZenDialogSpec.dp(context, 52f)
        val naturalCap = minOf(
            rowApproxPx * servers.size.coerceAtLeast(1),
            ZenDialogSpec.dp(context, if (spec.isMobileLandscape) 190f else 320f)
        )
        val avail = (maxHeight - chromeHeight).coerceAtLeast(ZenDialogSpec.dp(context, 48f))
        val desiredH = if (servers.size <= 3 && rowApproxPx * servers.size <= avail) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            minOf(naturalCap, avail)
        }
        val lp = rvServers.layoutParams
        if (lp.height != desiredH) {
            lp.height = desiredH
            rvServers.layoutParams = lp
        }

        val attrs = window.attributes
        val targetGravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        if (attrs.gravity != targetGravity || attrs.y != bottomMarginPx) {
            window.setGravity(targetGravity)
            window.attributes = attrs.apply { y = bottomMarginPx }
        }
        ZenDialogSpec.applyWindowBounds(
            context = context,
            window = window,
            maxWidthDp = spec.maxWidthDp,
            forFormInput = false,
            contentView = rootView,
            config = config
        )
    }

    fun show() {
        dialog.create()
        updateWindowBounds(null)
        dialog.show()
        dialog.window?.let { MobileScreenHelper.applyImmersiveFullscreen(it, context) }
        unregisterOrientation?.invoke()
        unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
            onConfigurationChanged(newConfig)
        }
        rvServers.post { focusServerAt(0) }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    private inner class ServerAdapter : RecyclerView.Adapter<ServerAdapter.VH>() {
        inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val ivLead: ImageView = itemView.findViewById(R.id.iv_bein_cat_star)
            private val tvName: TextView = itemView.findViewById(R.id.tv_bein_cat_name)
            private val tvSub: TextView = itemView.findViewById(R.id.tv_bein_cat_sub)
            private val ivTrail: ImageView = itemView.findViewById(R.id.iv_bein_cat_check)
            private var bound: ResolvedBeinServer? = null

            init {
                if (itemView.id == View.NO_ID) itemView.id = View.generateViewId()
                FocusUtils.applyFocusHighlight(itemView, scale = 1.0f, elevationDp = 0f)
                FocusUtils.applyPressFeedback(itemView, pressScale = 0.98f)
                FocusUtils.applyDpadPressFeedback(itemView, pressFactor = 0.98f)
                ivLead.setImageResource(R.drawable.ic_stalker_live)
                ivLead.visibility = View.VISIBLE
                ivTrail.setImageResource(R.drawable.ic_play)
                ivTrail.visibility = View.VISIBLE
                itemView.nextFocusLeftId = itemView.id
                itemView.nextFocusRightId = itemView.id
                itemView.setOnClickListener {
                    if (picked) return@setOnClickListener
                    val s = bound ?: return@setOnClickListener
                    picked = true
                    dialog.dismiss()
                    onServerPicked(s)
                }
                itemView.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (pos > 0) focusServerAt(pos - 1)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (pos >= servers.lastIndex) btnCancel.requestFocus() else focusServerAt(pos + 1)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                        else -> false
                    }
                }
            }

            fun bind(server: ResolvedBeinServer, position: Int) {
                bound = server
                ArabicTypography.setText(tvName, server.displayName, bold = true)
                val sub = server.categoryTitle.ifBlank { context.getString(R.string.match_source_bein_name) }
                tvSub.text = sub
                tvSub.visibility = View.VISIBLE
                itemView.nextFocusUpId = if (position == 0) itemView.id else View.NO_ID
                itemView.nextFocusDownId = if (position == servers.lastIndex) R.id.btn_matches_source_cancel else View.NO_ID
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_bein_category_option, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(servers[position], position)
        }

        override fun getItemCount(): Int = servers.size
    }
}
