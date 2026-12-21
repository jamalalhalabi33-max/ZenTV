package com.example.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Zero-UI, hardware-accelerated WebView embed host optimized for weak CPU/GPU Android TVs and mobile:
 * - Loads only the clean embed URL directly behind a zero-overdraw pure black layer.
 * - Eliminates all player UI chrome (play/pause overlays, control bars, buffering spinners,
 *   server/share/embed chrome, and Telegram/betting popups) before they can render on screen.
 * - Disables costly CSS animations/shadows/blurs, promotes `<video>` to a hardware layer, and blocks
 *   known ad/analytics hosts without ever touching or inspecting the player's own scripts or streams.
 */
class MatchWebEmbedViewManager(
    private val context: Context,
    private val container: FrameLayout,
    private val onPageReady: () -> Unit = {},
    private val onFullscreenChanged: (Boolean) -> Unit = {},
    private val onRendererDied: () -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var allowedRegistrableDomain: String? = null
    private var didNotifyPageReady = false
    private var isRevealed = false
    private var posterBitmap: Bitmap? = null

    private val revealFailsafeRunnable = Runnable {
        revealWebView()
    }

    fun attachAndLoad(embedUrl: String, referer: String = "") {
        release()
        didNotifyPageReady = false
        isRevealed = false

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

        val wv = createConfiguredWebView().apply {
            // Keep alpha at 0 until Zero-UI CSS & fullscreen expansion apply so controls/spinners never flash
            alpha = 0f
        }
        webView = wv
        container.addView(
            wv,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        mainHandler.postDelayed(revealFailsafeRunnable, REVEAL_FAILSAFE_MS)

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

    private fun revealWebView() {
        mainHandler.removeCallbacks(revealFailsafeRunnable)
        if (isRevealed) return
        isRevealed = true
        webView?.let { wv ->
            wv.alpha = 1f
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        val wv = WebView(context).apply {
            setBackgroundColor(Color.BLACK)
            // Keep LAYER_TYPE_NONE so Android ViewRootImpl does not allocate a redundant 1080p FBO blit
            // on top of Chromium's hardware compositor, allowing direct Video Surface/Overlay promotion.
            setLayerType(View.LAYER_TYPE_NONE, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
            keepScreenOn = true
            isFocusable = true
            isFocusableInTouchMode = true
            isLongClickable = false
            setOnLongClickListener { true }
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
            setNeedInitialFocus(false)
            @Suppress("DEPRECATION")
            saveFormData = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                offscreenPreRaster = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isAlgorithmicDarkeningAllowed = false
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
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url
                val host = uri?.host
                if (isBlockedAdOrPromoHost(host) || isNonEssentialStaticAsset(uri)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.US)
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                val destHost = uri.host?.lowercase(Locale.US).orEmpty()
                if (isBlockedAdOrPromoHost(destHost)) {
                    return true
                }
                if (!request.isForMainFrame || request.isRedirect) {
                    return false
                }
                val baseDomain = allowedRegistrableDomain
                val sameFamily = baseDomain != null &&
                    (destHost == baseDomain || destHost.endsWith(".$baseDomain"))
                val looksLikePlayer = uri.toString().lowercase(Locale.US).let {
                    it.contains("player") || it.contains("embed")
                }
                return request.hasGesture() && !sameFamily && !looksLikePlayer
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                view?.let { injectUiEnhancements(it) }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) {
                    injectUiEnhancements(view) {
                        revealWebView()
                    }
                    if (!view.hasFocus() && customView == null) {
                        view.requestFocus()
                    }
                } else {
                    revealWebView()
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
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (view != null && newProgress >= 20) {
                    injectUiEnhancements(view)
                }
            }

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
                revealWebView()
                onFullscreenChanged(true)
            }

            override fun onHideCustomView() {
                exitCustomFullscreen()
            }
        }

        return wv
    }

    private fun injectUiEnhancements(view: WebView, onDone: (() -> Unit)? = null) {
        runCatching {
            view.evaluateJavascript(EMBED_UI_ENHANCER_JS) {
                onDone?.invoke()
            }
        }.onFailure {
            onDone?.invoke()
        }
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
        mainHandler.removeCallbacks(revealFailsafeRunnable)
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
        private const val REVEAL_FAILSAFE_MS = 1000L

        private val BLOCKED_AD_AND_PROMO_HOSTS = setOf(
            "t.me",
            "telegram.me",
            "telegram.org",
            "api.telegram.org",
            "wa.me",
            "whatsapp.com",
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "googletagmanager.com",
            "mc.yandex.ru",
            "metrika.yandex.ru",
            "yandex.ru",
            "histats.com",
            "popads.net",
            "popcash.net",
            "propellerads.com",
            "adsterra.com",
            "exoclick.com",
            "facebook.net",
            "connect.facebook.net",
            "hotjar.com",
            "clarity.ms",
            "onesignal.com",
            "taboola.com",
            "outbrain.com",
            "mgid.com",
            "fonts.googleapis.com",
            "fonts.gstatic.com",
            "use.fontawesome.com",
            "kit.fontawesome.com"
        )

        internal fun isBlockedAdOrPromoHost(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            val h = host.trim().lowercase(Locale.US)
            return BLOCKED_AD_AND_PROMO_HOSTS.any { h == it || h.endsWith(".$it") }
        }

        internal fun isNonEssentialStaticAsset(uri: Uri?): Boolean {
            val path = uri?.path?.lowercase(Locale.US) ?: return false
            return path == "/favicon.ico" ||
                path.endsWith(".woff2") ||
                path.endsWith(".woff") ||
                path.endsWith(".ttf") ||
                path.endsWith(".otf")
        }

        internal fun extractRegistrableDomain(host: String?): String? {
            if (host.isNullOrBlank()) return null
            val parts = host.trim().lowercase(Locale.US).split('.').filter { it.isNotEmpty() }
            if (parts.size <= 2) return parts.joinToString(".")
            return "${parts[parts.lastIndex - 1]}.${parts[parts.lastIndex]}"
        }

        /**
         * Pure Zero-UI presentation + performance optimizer:
         * 1. Permanently eliminates every visible UI control (play/pause buttons, control bars,
         *    buffering spinners, progress bars, posters, server/share/embed buttons, Telegram promos)
         *    before rendering.
         * 2. Expands `<video>` (or fallback player iframe) edge-to-edge while letting Chromium
         *    promote `<video>` directly to Hardware Overlay (zero forced FBO/transform compositing)
         *    and stripping costly CSS animations, transitions, shadows, and backdrop blurs.
         * 3. Triggers playback immediately and tears down MutationObserver + timers completely once
         *    playback stabilizes so ZERO JS DOM overhead runs during live playback.
         */
        internal val EMBED_UI_ENHANCER_JS: String = """
            (function() {
              try {
                if (window.__zenUiEnhanced) {
                  if (typeof window.__zenSweepTick === 'function') window.__zenSweepTick();
                  return;
                }
                window.__zenUiEnhanced = true;
                window.__zenHasPlayedOnce = false;
                window.__zenLastPlayClickMs = 0;

                function ensureStyle() {
                  if (document.getElementById('zen-embed-ui-style')) return;
                  var st = document.createElement('style');
                  st.id = 'zen-embed-ui-style';
                  st.textContent = [
                    'html, body { margin:0!important; padding:0!important; overflow:hidden!important; background:#000!important; width:100vw!important; height:100vh!important; -webkit-tap-highlight-color:transparent!important; user-select:none!important; }',
                    '*, *::before, *::after { animation:none!important; transition:none!important; box-shadow:none!important; backdrop-filter:none!important; -webkit-backdrop-filter:none!important; text-shadow:none!important; outline:none!important; scroll-behavior:auto!important; }',
                    '.zen-fs-player { position:fixed!important; top:0!important; left:0!important; right:0!important; bottom:0!important; width:100vw!important; height:100vh!important; max-width:100vw!important; max-height:100vh!important; min-width:100vw!important; min-height:100vh!important; margin:0!important; padding:0!important; border:0!important; border-radius:0!important; z-index:2147483000!important; background:#000!important; pointer-events:none!important; visibility:visible!important; opacity:1!important; }',
                    '.zen-fs-player video { position:fixed!important; top:0!important; left:0!important; width:100vw!important; height:100vh!important; max-width:100vw!important; max-height:100vh!important; object-fit:contain!important; pointer-events:none!important; background:#000!important; visibility:visible!important; opacity:1!important; }',
                    '.zen-hidden-ui, .plyr__controls, .plyr__control, .plyr__control--overlaid, .plyr__poster, .plyr__progress, .plyr__tooltip, .vjs-control-bar, .vjs-big-play-button, .vjs-loading-spinner, .vjs-poster, .vjs-modal-dialog, .dplayer-controller, .dplayer-controller-mask, .dplayer-notice, .dplayer-bezel, .dplayer-loading-icon, .clappr-spinner, .media-control, [role="progressbar"], button, [role="button"], a[href*="t.me/"], a[href*="telegram.me/"], a[href*="telegram.org"], [class*="telegram" i], [id*="telegram" i], [class*="betting" i], [id*="betting" i] { display:none!important; visibility:hidden!important; opacity:0!important; pointer-events:none!important; width:0!important; height:0!important; }'
                  ].join('\n');
                  (document.head || document.documentElement).appendChild(st);
                }

                var PROMO_TEXT_RE = /top betting channel|football betting predictions|subscribers earning|free predictions|95% success rate/i;
                var PROMO_ATTR_RE = /telegram|tg[-_]?promo|tg[-_]?modal|betting[-_]?ad|promo[-_]?popup/i;

                function getActiveVideo() {
                  return document.querySelector('video');
                }

                function hideNonVideoSiblings(video) {
                  if (!video) return;
                  var cur = video;
                  while (cur && cur !== document.body && cur !== document.documentElement) {
                    var parent = cur.parentElement;
                    if (!parent) break;
                    var children = parent.children;
                    for (var i = 0; i < children.length; i++) {
                      var sib = children[i];
                      if (sib === cur || sib.tagName === 'SCRIPT' || sib.tagName === 'STYLE') continue;
                      if (!sib.classList.contains('zen-hidden-ui')) {
                        sib.classList.add('zen-hidden-ui');
                      }
                    }
                    cur = parent;
                  }
                }

                function sweepPromoNode(el) {
                  if (!el || el.nodeType !== 1) return;
                  var tag = el.tagName;
                  if (tag === 'HTML' || tag === 'BODY' || tag === 'HEAD' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'VIDEO') return;
                  if (el.querySelector && el.querySelector('video')) return;
                  var href = el.getAttribute && (el.getAttribute('href') || '');
                  var idCls = ((el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : ''));
                  var txt = (el.textContent || '');
                  var isPromo = (href && /t\.me\/|telegram\.me|telegram\.org|tg:\/\//i.test(href)) ||
                    (el.querySelector && !!el.querySelector('a[href*="t.me/"], a[href*="telegram.me/"], a[href*="telegram.org"]')) ||
                    (idCls && PROMO_ATTR_RE.test(idCls)) ||
                    (txt.length >= 16 && txt.length <= 900 && PROMO_TEXT_RE.test(txt));
                  if (isPromo) {
                    el.classList.add('zen-hidden-ui');
                    try { if (el.parentNode) el.parentNode.removeChild(el); } catch (_) {}
                  }
                }

                function applyFullscreenContainer() {
                  var v = getActiveVideo();
                  if (v) {
                    var target = v.parentElement || v;
                    if (!target.classList.contains('zen-fs-player')) {
                      target.classList.add('zen-fs-player');
                    }
                    hideNonVideoSiblings(v);
                    return;
                  }
                  var iframes = document.querySelectorAll('iframe');
                  for (var i = 0; i < iframes.length; i++) {
                    var f = iframes[i];
                    var src = (f.getAttribute('src') || '').toLowerCase();
                    if (src && !/doubleclick|googlesyndication|adservice|telegram/.test(src)) {
                      f.classList.add('zen-fs-player');
                      break;
                    }
                  }
                }

                var obs = null;
                var timer = 0;
                var teardownScheduled = false;

                function teardownWatchers() {
                  if (timer) {
                    clearInterval(timer);
                    timer = 0;
                  }
                  if (obs) {
                    try { obs.disconnect(); } catch (_) {}
                    obs = null;
                  }
                }

                function scheduleTeardownAfterPlay() {
                  if (teardownScheduled) return;
                  teardownScheduled = true;
                  setTimeout(function() {
                    applyFullscreenContainer();
                    teardownWatchers();
                  }, 2200);
                }

                function hookVideo(v) {
                  if (!v || v.__zenHookedVideo) return;
                  v.__zenHookedVideo = true;
                  v.controls = false;
                  v.removeAttribute('controls');
                  v.removeAttribute('poster');
                  v.playsInline = true;
                  v.autoplay = true;
                  v.addEventListener('playing', function() {
                    window.__zenHasPlayedOnce = true;
                    applyFullscreenContainer();
                    if (window.__zenMutedFallback && v.muted) {
                      window.__zenMutedFallback = false;
                      try { v.muted = false; } catch (_) {}
                    }
                    scheduleTeardownAfterPlay();
                  });
                }

                function tryAutoPlay() {
                  var v = getActiveVideo();
                  if (!v) return;
                  hookVideo(v);
                  if (!v.paused && v.readyState >= 2) {
                    if (window.__zenHasPlayedOnce) scheduleTeardownAfterPlay();
                    return;
                  }

                  var now = Date.now();
                  if (now - window.__zenLastPlayClickMs > 900) {
                    var playBtns = document.querySelectorAll('button.plyr__control--overlaid, .vjs-big-play-button, [data-plyr="play"], [class*="play-btn" i], [class*="playBtn" i], [class*="play-overlay" i]');
                    for (var i = 0; i < playBtns.length; i++) {
                      var b = playBtns[i];
                      if (b && b !== v) {
                        window.__zenLastPlayClickMs = now;
                        try { b.click(); } catch (_) {}
                        break;
                      }
                    }
                  }

                  try {
                    var p = v.play();
                    if (p && typeof p.catch === 'function') {
                      p.catch(function() {
                        if (!v.muted) {
                          window.__zenMutedFallback = true;
                          v.muted = true;
                          try { v.play().catch(function(){}); } catch (_) {}
                        }
                      });
                    }
                  } catch (_) {}
                }

                window.__zenSweepTick = function() {
                  ensureStyle();
                  applyFullscreenContainer();
                  tryAutoPlay();
                };

                ensureStyle();
                applyFullscreenContainer();
                tryAutoPlay();

                obs = new MutationObserver(function(mutations) {
                  var needSync = false;
                  for (var i = 0; i < mutations.length; i++) {
                    var added = mutations[i].addedNodes;
                    for (var j = 0; j < added.length; j++) {
                      var node = added[j];
                      if (node && node.nodeType === 1) {
                        sweepPromoNode(node);
                        needSync = true;
                      }
                    }
                  }
                  if (needSync) {
                    applyFullscreenContainer();
                    if (!window.__zenHasPlayedOnce) tryAutoPlay();
                  }
                });
                obs.observe(document.documentElement || document.body, { childList: true, subtree: true });

                var tries = 0;
                timer = setInterval(function() {
                  tries++;
                  applyFullscreenContainer();
                  tryAutoPlay();
                  var v = getActiveVideo();
                  if (tries >= 50 || (v && !v.paused && v.readyState >= 2)) {
                    clearInterval(timer);
                    timer = 0;
                    if (v && !v.paused && v.readyState >= 2) {
                      scheduleTeardownAfterPlay();
                    }
                  }
                }, 150);

                // Absolute cap so no observer ever lingers indefinitely during playback
                setTimeout(teardownWatchers, 15000);
              } catch (_) {}
            })();
        """.trimIndent()
    }
}
