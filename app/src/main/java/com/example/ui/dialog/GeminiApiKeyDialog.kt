package com.example.ui.dialog

import android.app.Dialog
import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.R
import com.example.ai.GeminiApiWebSearchLogoProvider
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GeminiApiKeyDialog(
    private val context: Context,
    initialKey: String,
    private val testEndpointOverride: String? = null,
    private val onCancelledOrDismissed: (() -> Unit)? = null,
    private val onSaveKey: (String) -> Unit
) {

    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_Dialog)
    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var testJob: Job? = null
    private var savedSubmitted = false

    val etApiKey: EditText
    val tvStatus: TextView
    val btnTest: Button
    val btnCancel: Button
    val btnSave: Button

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_gemini_api_key, null)
        dialog.setContentView(view)

        etApiKey = view.findViewById(R.id.et_gemini_api_key)
        tvStatus = view.findViewById(R.id.tv_gemini_status)
        btnTest = view.findViewById(R.id.btn_gemini_test)
        btnCancel = view.findViewById(R.id.btn_gemini_cancel)
        btnSave = view.findViewById(R.id.btn_gemini_save)

        if (initialKey.isNotBlank()) {
            etApiKey.setText(initialKey)
            etApiKey.setSelection(initialKey.length)
            tvStatus.text = "Key configured — ready for gemini-3.1-flash-lite Web Search."
            tvStatus.setTextColor(ContextCompat.getColor(context, R.color.zen_text_secondary))
        }

        FocusUtils.applyFocusHighlight(btnTest, scale = 1.0f, elevationDp = 2f)
        FocusUtils.applyPressFeedback(btnTest)
        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 2f)
        FocusUtils.applyPressFeedback(btnCancel)
        FocusUtils.applyFocusHighlight(btnSave, scale = 1.0f, elevationDp = 2f)
        FocusUtils.applyPressFeedback(btnSave)

        etApiKey.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isAction) {
                hideKeyboard(etApiKey)
                btnSave.requestFocus()
                true
            } else {
                false
            }
        }

        etApiKey.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    btnTest.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    btnSave.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(etApiKey, InputMethodManager.SHOW_IMPLICIT)
                    false
                }
                else -> false
            }
        }

        btnTest.setOnClickListener {
            hideKeyboard(it)
            runConnectionTest()
        }

        btnCancel.setOnClickListener {
            hideKeyboard(it)
            dialog.dismiss()
        }

        btnSave.setOnClickListener {
            val trimmed = etApiKey.text.toString().trim()
            savedSubmitted = true
            hideKeyboard(it)
            dialog.dismiss()
            onSaveKey(trimmed)
        }

        dialog.setOnDismissListener {
            testJob?.cancel()
            dialogScope.cancel()
            if (!savedSubmitted) {
                onCancelledOrDismissed?.invoke()
            }
        }
    }

    private fun runConnectionTest() {
        val candidateKey = etApiKey.text.toString().trim()
        if (candidateKey.isEmpty()) {
            tvStatus.text = "Please paste a Google AI Studio API key first."
            tvStatus.setTextColor(ContextCompat.getColor(context, R.color.zen_danger))
            etApiKey.requestFocus()
            return
        }

        testJob?.cancel()
        btnTest.isEnabled = false
        tvStatus.text = "Testing gemini-3.1-flash-lite & Google Search access…"
        tvStatus.setTextColor(ContextCompat.getColor(context, R.color.zen_gold))

        testJob = dialogScope.launch {
            val res = withContext(Dispatchers.IO) {
                GeminiApiWebSearchLogoProvider.callGenerateContent(
                    apiKey = candidateKey,
                    prompt = "Reply with OK.",
                    enableWebSearch = true,
                    endpointOverride = testEndpointOverride
                )
            }
            btnTest.isEnabled = true
            if (res.success) {
                tvStatus.text = "Connected (${res.modelUsed}) — Google Search & Channel Logo AI ready."
                tvStatus.setTextColor(ContextCompat.getColor(context, R.color.zen_gold))
            } else {
                tvStatus.text = "Failed: ${res.errorMessage ?: "Invalid API key or network error"}"
                tvStatus.setTextColor(ContextCompat.getColor(context, R.color.zen_danger))
            }
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun getDialogForTest(): Dialog = dialog

    fun show() {
        dialog.show()
        dialog.window?.let { window ->
            window.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            )
            MobileScreenHelper.applyImmersiveFullscreen(window, context)
            val dm = context.resources.displayMetrics
            val targetWidth = minOf((540 * dm.density).toInt(), (dm.widthPixels * 0.92f).toInt())
            val maxHeight = (dm.heightPixels * 0.90f).toInt()
            window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            window.decorView.post {
                if (window.decorView.height > maxHeight) {
                    window.setLayout(targetWidth, maxHeight)
                }
            }
        }
        etApiKey.post { etApiKey.requestFocus() }
    }
}
