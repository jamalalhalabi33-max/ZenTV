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
 * popup windows, and telemetry bloat), ensures automatic playback + fullscreen viewport framing, and
 * suppresses intrusive Telegram/betting DOM overlays without inspecting or altering player scripts.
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
                val destHost = uri.host?.lowercase(Locale.US).orEmpty()
                if (isBlockedPromoHost(destHost)) {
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
                // Prevent user taps on overlay ad wrappers from hijacking the main frame away from the player
                return request.hasGesture() && !sameFamily && !looksLikePlayer
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                view?.let { injectUiEnhancements(it) }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) {
                    injectUiEnhancements(view)
                    if (!view.hasFocus() && customView == null) {
                        view.requestFocus()
                    }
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
                if (view != null && newProgress >= 25) {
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
                onFullscreenChanged(true)
            }

            override fun onHideCustomView() {
                exitCustomFullscreen()
            }
        }

        return wv
    }

    private fun injectUiEnhancements(view: WebView) {
        runCatching {
            view.evaluateJavascript(EMBED_UI_ENHANCER_JS, null)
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
        private val BLOCKED_PROMO_HOSTS = setOf(
            "t.me",
            "telegram.me",
            "telegram.org",
            "api.telegram.org",
            "wa.me",
            "whatsapp.com"
        )

        internal fun isBlockedPromoHost(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            val h = host.trim().lowercase(Locale.US)
            return BLOCKED_PROMO_HOSTS.any { h == it || h.endsWith(".$it") }
        }

        internal fun extractRegistrableDomain(host: String?): String? {
            if (host.isNullOrBlank()) return null
            val parts = host.trim().lowercase(Locale.US).split('.').filter { it.isNotEmpty() }
            if (parts.size <= 2) return parts.joinToString(".")
            return "${parts[parts.lastIndex - 1]}.${parts[parts.lastIndex]}"
        }

        /**
         * Pure UI-presentation script executed after the page loads:
         * 1. Suppresses Telegram / betting popup overlay cards permanently via CSS + MutationObserver.
         * 2. Expands the video player container cleanly to full 100vw x 100vh viewport on start
         *    while letting the player's own Fullscreen button toggle back to the Server 1/2 bar.
         * 3. Automatically starts video playback without touching or inspecting player tokens/scripts.
         */
        internal val EMBED_UI_ENHANCER_JS: String = """
            (function() {
              try {
                if (window.__zenUiEnhanced) {
                  if (typeof window.__zenSweepTick === 'function') window.__zenSweepTick();
                  return;
                }
                window.__zenUiEnhanced = true;
                window.__zenUserPaused = false;
                window.__zenUserExitedFs = false;
                window.__zenHasPlayedOnce = false;
                window.__zenLastAutoPlayMs = 0;
                window.__zenLastPlayClickMs = 0;

                function ensureStyle() {
                  if (document.getElementById('zen-embed-ui-style')) return;
                  var st = document.createElement('style');
                  st.id = 'zen-embed-ui-style';
                  st.textContent = [
                    'html.zen-fs-active, html.zen-fs-active body { margin:0!important; padding:0!important; overflow:hidden!important; background:#000!important; width:100vw!important; height:100vh!important; }',
                    '.zen-fs-player { position:fixed!important; top:0!important; left:0!important; right:0!important; bottom:0!important; width:100vw!important; height:100vh!important; max-width:100vw!important; max-height:100vh!important; min-width:100vw!important; min-height:100vh!important; margin:0!important; padding:0!important; border:0!important; border-radius:0!important; z-index:2147483000!important; background:#000!important; transform:none!important; }',
                    '.zen-fs-player video { width:100%!important; height:100%!important; max-width:100%!important; max-height:100%!important; object-fit:contain!important; }',
                    'a[href*="t.me/"], a[href*="telegram.me/"], a[href*="telegram.org"], [class*="telegram" i], [id*="telegram" i], [class*="tg-promo" i], [id*="tg-promo" i], [class*="betting" i], [id*="betting" i] { display:none!important; visibility:hidden!important; opacity:0!important; pointer-events:none!important; }'
                  ].join('\n');
                  (document.head || document.documentElement).appendChild(st);
                }

                var PROMO_TEXT_RE = /top betting channel|football betting predictions|subscribers earning|free predictions|95% success rate/i;
                var PROMO_ATTR_RE = /telegram|tg[-_]?promo|tg[-_]?modal|betting[-_]?ad|promo[-_]?popup/i;

                function hasMediaPlayer(el) {
                  if (!el || !el.querySelector) return false;
                  if (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') return true;
                  return !!el.querySelector('video, [data-plyr], .plyr, .video-js');
                }

                function looksLikePromo(el) {
                  if (!el || el.nodeType !== 1) return false;
                  var tag = el.tagName;
                  if (tag === 'HTML' || tag === 'BODY' || tag === 'HEAD' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'VIDEO') return false;
                  if (hasMediaPlayer(el)) return false;
                  var href = el.getAttribute && (el.getAttribute('href') || '');
                  if (href && /t\.me\/|telegram\.me|telegram\.org|tg:\/\//i.test(href)) return true;
                  if (el.querySelector && el.querySelector('a[href*="t.me/"], a[href*="telegram.me/"], a[href*="telegram.org"]')) return true;
                  var idCls = ((el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : ''));
                  if (idCls && PROMO_ATTR_RE.test(idCls)) return true;
                  var txt = (el.textContent || '');
                  if (txt.length >= 16 && txt.length <= 900 && PROMO_TEXT_RE.test(txt)) return true;
                  return false;
                }

                function hideOutermostPromoOverlay(el) {
                  var target = el;
                  var cur = el;
                  for (var i = 0; i < 6 && cur && cur.parentElement; i++) {
                    var p = cur.parentElement;
                    if (!p || p === document.body || p === document.documentElement) break;
                    if (hasMediaPlayer(p)) break;
                    var pTxt = (p.textContent || '');
                    if (/server\s*1|server\s*2/i.test(pTxt)) break;
                    var cs = window.getComputedStyle ? window.getComputedStyle(p) : null;
                    var pos = cs ? cs.position : '';
                    var z = cs ? parseInt(cs.zIndex || '0', 10) : 0;
                    if (pos === 'fixed' || pos === 'absolute' || z >= 5 || pTxt.length <= 900) {
                      target = p;
                    }
                    cur = p;
                  }
                  try {
                    target.style.setProperty('display', 'none', 'important');
                    target.style.setProperty('visibility', 'hidden', 'important');
                    target.style.setProperty('pointer-events', 'none', 'important');
                    if (target.parentNode) target.parentNode.removeChild(target);
                  } catch (_) {}
                }

                function sweepTelegramAds(root) {
                  var scope = (root && root.querySelectorAll) ? root : document;
                  if (looksLikePromo(root)) {
                    hideOutermostPromoOverlay(root);
                    return;
                  }
                  var nodes = scope.querySelectorAll('a[href*="t.me/"], a[href*="telegram.me/"], a[href*="telegram.org"], div, section, aside');
                  for (var i = 0; i < nodes.length; i++) {
                    var n = nodes[i];
                    if (n && n.isConnected && looksLikePromo(n)) {
                      hideOutermostPromoOverlay(n);
                    }
                  }
                }

                function hasServerSwitcher(el) {
                  if (!el) return false;
                  var btns = el.querySelectorAll ? el.querySelectorAll('button, a, [role="button"]') : [];
                  var serverBtnCount = 0;
                  for (var i = 0; i < btns.length; i++) {
                    var t = (btns[i].textContent || '').trim();
                    if (/^server\s*\d/i.test(t) || /سيرفر\s*\d/.test(t)) serverBtnCount++;
                  }
                  return serverBtnCount >= 2;
                }

                function findPlayerContainer() {
                  var known = document.querySelector('.plyr, .video-js, .dplayer, .jwplayer, .clappr-player, [data-player-container]');
                  if (known && !hasServerSwitcher(known)) return known;
                  var video = document.querySelector('video');
                  if (video) {
                    var best = video.parentElement || video;
                    var cur = video.parentElement;
                    while (cur && cur !== document.body && cur !== document.documentElement) {
                      if (hasServerSwitcher(cur)) break;
                      best = cur;
                      cur = cur.parentElement;
                    }
                    return best;
                  }
                  var iframes = document.querySelectorAll('iframe');
                  for (var i = 0; i < iframes.length; i++) {
                    var f = iframes[i];
                    var src = (f.getAttribute('src') || '').toLowerCase();
                    if (src && !/doubleclick|googlesyndication|adservice|telegram/.test(src)) {
                      return f;
                    }
                  }
                  return null;
                }

                function enterCssFullscreen() {
                  if (window.__zenUserExitedFs) return;
                  var target = findPlayerContainer();
                  if (!target) return;
                  if (!target.classList.contains('zen-fs-player')) {
                    var old = document.querySelectorAll('.zen-fs-player');
                    for (var i = 0; i < old.length; i++) old[i].classList.remove('zen-fs-player');
                    target.classList.add('zen-fs-player');
                  }
                  document.documentElement.classList.add('zen-fs-active');
                }

                function exitCssFullscreen() {
                  window.__zenUserExitedFs = true;
                  document.documentElement.classList.remove('zen-fs-active');
                  var old = document.querySelectorAll('.zen-fs-player');
                  for (var i = 0; i < old.length; i++) old[i].classList.remove('zen-fs-player');
                }

                function hookVideo(v) {
                  if (!v || v.__zenHookedVideo) return;
                  v.__zenHookedVideo = true;
                  v.playsInline = true;
                  v.autoplay = true;
                  v.addEventListener('playing', function() {
                    window.__zenHasPlayedOnce = true;
                    window.__zenUserPaused = false;
                    if (window.__zenMutedFallback && v.muted) {
                      window.__zenMutedFallback = false;
                      try { v.muted = false; } catch (_) {}
                    }
                  });
                  v.addEventListener('pause', function() {
                    if (window.__zenHasPlayedOnce && (Date.now() - window.__zenLastAutoPlayMs > 900)) {
                      window.__zenUserPaused = true;
                    }
                  });
                }

                function tryAutoPlay() {
                  if (window.__zenUserPaused) return;
                  var videos = document.querySelectorAll('video');
                  if (!videos || videos.length === 0) return;
                  var v = videos[0];
                  hookVideo(v);
                  if (!v.paused && v.readyState >= 2) return;

                  var now = Date.now();
                  if (now - window.__zenLastPlayClickMs > 900) {
                    var fsRoot = document.querySelector('.zen-fs-player') || v.parentElement || document;
                    var playBtns = fsRoot.querySelectorAll('button.plyr__control--overlaid, .vjs-big-play-button, [data-plyr="play"], button[aria-label*="play" i], button[title*="play" i], [class*="play-btn" i], [class*="playBtn" i], [class*="play-overlay" i]');
                    for (var i = 0; i < playBtns.length; i++) {
                      var b = playBtns[i];
                      if (!b || b === v) continue;
                      var r = b.getBoundingClientRect ? b.getBoundingClientRect() : null;
                      var cs = window.getComputedStyle ? window.getComputedStyle(b) : null;
                      if (r && r.width > 8 && r.height > 8 && (!cs || (cs.display !== 'none' && cs.visibility !== 'hidden'))) {
                        window.__zenLastPlayClickMs = now;
                        try { b.click(); } catch (_) {}
                        break;
                      }
                    }
                  }

                  window.__zenLastAutoPlayMs = now;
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

                document.addEventListener('click', function(e) {
                  var t = e.target;
                  if (!t || !t.closest) return;
                  var btn = t.closest('button, [role="button"], [data-plyr], a');
                  if (!btn) return;
                  var lbl = ((btn.getAttribute('data-plyr') || '') + ' ' + (btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '') + ' ' + (typeof btn.className === 'string' ? btn.className : '')).toLowerCase();
                  var isServerBtn = /server\s*\d|سيرفر/.test((btn.textContent || '').toLowerCase());
                  if (isServerBtn) {
                    window.__zenUserExitedFs = false;
                    window.__zenUserPaused = false;
                    setTimeout(function() {
                      enterCssFullscreen();
                      tryAutoPlay();
                    }, 120);
                    return;
                  }
                  var isFsBtn = /full|tam ekran|ekran|expand/.test(lbl);
                  if (!isFsBtn && document.documentElement.classList.contains('zen-fs-active')) {
                    var r = btn.getBoundingClientRect ? btn.getBoundingClientRect() : null;
                    var vw = window.innerWidth || 0;
                    var vh = window.innerHeight || 0;
                    if (r && vw > 0 && vh > 0 && r.bottom >= vh - 90 && (r.right >= vw - 90 || r.left <= 90) && !/setting|gear|quality|volume|mute|play|pause/.test(lbl)) {
                      isFsBtn = true;
                    }
                  }
                  if (isFsBtn) {
                    if (document.documentElement.classList.contains('zen-fs-active') && !document.fullscreenElement) {
                      exitCssFullscreen();
                      e.preventDefault();
                      e.stopImmediatePropagation();
                    } else if (window.__zenUserExitedFs) {
                      window.__zenUserExitedFs = false;
                      enterCssFullscreen();
                      e.preventDefault();
                      e.stopImmediatePropagation();
                    }
                  }
                }, true);

                window.__zenSweepTick = function() {
                  ensureStyle();
                  sweepTelegramAds(document);
                  enterCssFullscreen();
                  tryAutoPlay();
                };

                ensureStyle();
                sweepTelegramAds(document);
                enterCssFullscreen();
                tryAutoPlay();

                var obs = new MutationObserver(function(mutations) {
                  for (var i = 0; i < mutations.length; i++) {
                    var added = mutations[i].addedNodes;
                    for (var j = 0; j < added.length; j++) {
                      if (added[j] && added[j].nodeType === 1) {
                        sweepTelegramAds(added[j]);
                      }
                    }
                  }
                  enterCssFullscreen();
                  if (!window.__zenHasPlayedOnce) tryAutoPlay();
                });
                obs.observe(document.documentElement || document.body, { childList: true, subtree: true });

                var tries = 0;
                var timer = setInterval(function() {
                  tries++;
                  sweepTelegramAds(document);
                  enterCssFullscreen();
                  tryAutoPlay();
                  var v = document.querySelector('video');
                  if (tries >= 60 || (v && !v.paused && v.readyState >= 2 && document.documentElement.classList.contains('zen-fs-active'))) {
                    clearInterval(timer);
                  }
                }, 200);
              } catch (_) {}
            })();
        """.trimIndent()
    }
}
