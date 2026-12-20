package com.example.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.util.Locale

/**
 * Ultra-lightweight hardware-accelerated WebView embed host tailored for low-end 1 GB RAM Android TVs
 * and mobile devices. Loads only the clean embed player URL directly (skipping ~200KB wrapper pages,
 * popup windows, and telemetry bloat) without inspecting or modifying the player's own scripts.
 */
class MatchWebEmbedViewManager(
    private val context: Context,
    private val container: FrameLayout,
    private val onPageReady: () -> Unit = {},
    private val onFullscreenChanged: (Boolean) -> Unit = {},
    private val onRendererDied: () -> Unit = {}
) {
    private var webView: WebView? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var allowedRegistrableDomain: String? = null
    private var didNotifyPageReady = false
    private var posterBitmap: Bitmap? = null

    fun attachAndLoad(embedUrl: String, referer: String = "") {
        release()
        didNotifyPageReady = false

        val parsedEmbed = runCatching { Uri.parse(embedUrl) }.getOrNull()
        parsedEmbed?.host?.takeIf { it.isNotBlank() }?.let { host ->
            FastDns.prewarm(host)
            allowedRegistrableDomain = extractRegistrableDomain(host)
        }
        if (referer.isNotBlank()) {
            runCatching { Uri.parse(referer).host }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { FastDns.prewarm(it) }
        }

        val wv = createConfiguredWebView()
        webView = wv
        // Keep WebView at index 0 behind the minimal Top-Left Back HUD overlay
        container.addView(
            wv,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val headers = if (referer.isNotBlank()) {
            mapOf("Referer" to referer)
        } else {
            emptyMap()
        }
        if (headers.isNotEmpty()) {
            wv.loadUrl(embedUrl, headers)
        } else {
            wv.loadUrl(embedUrl)
        }
        wv.requestFocus()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        val wv = WebView(context).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            keepScreenOn = true
            isFocusable = true
            isFocusableInTouchMode = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isScrollbarFadingEnabled = true
            isHapticFeedbackEnabled = false
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            databaseEnabled = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                offscreenPreRaster = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = false
            }
            @Suppress("DEPRECATION")
            setRenderPriority(WebSettings.RenderPriority.HIGH)
        }

        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(wv, true)
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.US)
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                if (!request.isForMainFrame || request.isRedirect) {
                    return false
                }
                val destHost = uri.host?.lowercase(Locale.US).orEmpty()
                val baseDomain = allowedRegistrableDomain
                val sameFamily = baseDomain != null &&
                    (destHost == baseDomain || destHost.endsWith(".$baseDomain"))
                val looksLikePlayer = uri.toString().lowercase(Locale.US).let {
                    it.contains("player") || it.contains("embed")
                }
                // Prevent user taps on overlay ad wrappers from hijacking the main frame away from the player
                return request.hasGesture() && !sameFamily && !looksLikePlayer
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null && !view.hasFocus() && customView == null) {
                    view.requestFocus()
                }
                if (!didNotifyPageReady) {
                    didNotifyPageReady = true
                    onPageReady()
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (view === webView) {
                    release()
                    onRendererDied()
                    return true
                }
                return super.onRenderProcessGone(view, detail)
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                val existing = posterBitmap
                if (existing != null && !existing.isRecycled) return existing
                return Bitmap.createBitmap(1, 1, Bitmap.Config.RGB_565).apply {
                    eraseColor(Color.BLACK)
                    posterBitmap = this
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean = false

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val drmOnly = request.resources.filter {
                    it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                }.toTypedArray()
                if (drmOnly.isNotEmpty()) {
                    request.grant(drmOnly)
                } else {
                    request.deny()
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                val wvRef = webView
                val insertIndex = if (wvRef != null) {
                    container.indexOfChild(wvRef).coerceAtLeast(0)
                } else {
                    0
                }
                wvRef?.visibility = View.GONE
                container.addView(
                    view,
                    insertIndex,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                view.requestFocus()
                onFullscreenChanged(true)
            }

            override fun onHideCustomView() {
                exitCustomFullscreen()
            }
        }

        return wv
    }

    fun isInCustomFullscreen(): Boolean = customView != null

    fun exitCustomFullscreen(): Boolean {
        val cv = customView ?: return false
        customView = null
        val cb = customViewCallback
        customViewCallback = null
        runCatching { container.removeView(cv) }
        runCatching { cb?.onCustomViewHidden() }
        webView?.let { wv ->
            wv.visibility = View.VISIBLE
            wv.requestFocus()
        }
        onFullscreenChanged(false)
        return true
    }

    fun getFocusableView(): View? = customView ?: webView

    fun getWebView(): WebView? = webView

    fun onPause() {
        runCatching { webView?.onPause() }
    }

    fun onResume() {
        runCatching { webView?.onResume() }
    }

    fun release() {
        exitCustomFullscreen()
        val wv = webView ?: return
        webView = null
        runCatching { wv.stopLoading() }
        runCatching { wv.onPause() }
        runCatching { container.removeView(wv) }
        runCatching { wv.loadUrl("about:blank") }
        runCatching { wv.clearHistory() }
        runCatching { wv.removeAllViews() }
        runCatching { wv.destroy() }
        posterBitmap?.let { bmp ->
            posterBitmap = null
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
    }

    companion object {
        internal fun extractRegistrableDomain(host: String?): String? {
            if (host.isNullOrBlank()) return null
            val parts = host.trim().lowercase(Locale.US).split('.').filter { it.isNotEmpty() }
            if (parts.size <= 2) return parts.joinToString(".")
            return "${parts[parts.lastIndex - 1]}.${parts[parts.lastIndex]}"
        }
    }
}
