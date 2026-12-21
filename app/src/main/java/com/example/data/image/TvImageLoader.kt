package com.example.data.image

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import android.widget.ImageView
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import coil.dispose
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.load
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.Options
import coil.size.Precision
import coil.size.Scale
import com.example.R
import com.example.data.network.NetworkClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-RAM, high-speed Coil image loader tuned for both Android TV boxes and mobile:
 * - FastDns (0ms IPv4-first cached DNS) + HTTP/2 + generous ConnectionPool avoids slow poster stalls
 * - Preserves caller headers (e.g., MAG200 User-Agent) instead of overwriting them
 * - RGB_565 decoding (50% lower bitmap RAM & faster decode, with automatic ARGB upgrade for alpha PNGs)
 * - Bounded negative failed-URL cache (5-minute TTL) stops broken image URLs from re-stalling scrolling
 * - Fast-fling pause & bounded preload concurrency prevents progressive scroll delay
 * - Permanent `filesDir/zentv_fav_logos_perm` storage for favorited channels, cached category items, and AI PNG logos
 */
class TvImageLoader private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val imageLoader: ImageLoader
    private val okHttpClient: OkHttpClient
    private val isLowRamDevice: Boolean
    private val posterDecodeW: Int
    private val posterDecodeH: Int
    private val matchLogoDecodePx: Int

    // Bounded caches so dead/404 or repeated IPTV image hosts never re-stall fast scrolling
    private val failedUrlTimestamps: LruCache<String, Long>
    private val recentPreloadUrls: LruCache<String, Boolean>
    private val permanentFileCache: LruCache<String, File>
    private val activePreloads = AtomicInteger(0)
    private val maxConcurrentPreloads: Int
    private val preloadQueueLock = Any()
    private val pendingPosterPreloads = ArrayDeque<PendingPosterPreload>()

    private data class PendingPosterPreload(
        val url: String,
        val headers: Map<String, String>,
        val persistInStorage: Boolean
    )

    @Volatile
    private var preloadsPaused: Boolean = false

    fun arePreloadsPaused(): Boolean = preloadsPaused

    init {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(memInfo) }
        isLowRamDevice = am?.isLowRamDevice == true ||
            (am?.memoryClass ?: 128) <= 128 ||
            (memInfo.totalMem in 1L..(1536L * 1024L * 1024L))
        val metaCacheSize = if (isLowRamDevice) 256 else 512
        failedUrlTimestamps = LruCache(metaCacheSize)
        recentPreloadUrls = LruCache(metaCacheSize)
        permanentFileCache = LruCache(metaCacheSize)
        posterDecodeW = if (isLowRamDevice) LOW_RAM_POSTER_DECODE_W else POSTER_DECODE_W
        posterDecodeH = if (isLowRamDevice) LOW_RAM_POSTER_DECODE_H else POSTER_DECODE_H
        matchLogoDecodePx = if (isLowRamDevice) LOW_RAM_MATCH_LOGO_PX else MATCH_LOGO_DECODE_PX
        maxConcurrentPreloads = if (isLowRamDevice) 14 else 28
        val memoryPercent = if (isLowRamDevice) 0.075 else 0.14

        val dispatcher = Dispatcher().apply {
            maxRequests = if (isLowRamDevice) 16 else 36
            maxRequestsPerHost = if (isLowRamDevice) 8 else 18
        }

        okHttpClient = NetworkClients.baseClient.newBuilder()
            .dispatcher(dispatcher)
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(8000, TimeUnit.MILLISECONDS)
            .addInterceptor { chain ->
                val orig = chain.request()
                val reqBuilder = orig.newBuilder()
                val host = orig.url.host.lowercase()
                val isWikimedia = host.contains("wikimedia.org") || host.contains("wikipedia.org")
                if (orig.header("User-Agent") == null) {
                    reqBuilder.header(
                        "User-Agent",
                        if (isWikimedia) {
                            com.example.data.matches.FootballTeamLogoResolver.WIKIMEDIA_USER_AGENT
                        } else {
                            "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                        }
                    )
                }
                if (orig.header("Accept") == null) {
                    reqBuilder.header(
                        "Accept",
                        if (isWikimedia) {
                            "image/png,image/webp,image/*;q=0.8"
                        } else {
                            "image/avif,image/webp,image/apng,image/png,image/svg+xml,image/*,*/*;q=0.8"
                        }
                    )
                }
                val builtReq = reqBuilder.build()
                val response = chain.proceed(builtReq)
                if ((response.code == 403 || response.code == 406) &&
                    !isWikimedia &&
                    orig.header("Referer") == null
                ) {
                    response.close()
                    val originReferer = "${builtReq.url.scheme}://${builtReq.url.host}/"
                    chain.proceed(
                        builtReq.newBuilder()
                            .header("Referer", originReferer)
                            .build()
                    )
                } else {
                    response
                }
            }
            .build()

        val favCacheDir = File(appContext.cacheDir, "zentv_fav_logos_cache")
        val legacyCacheDir = File(appContext.cacheDir, "zentv_logo_cache")
        if (legacyCacheDir.exists()) {
            legacyCacheDir.deleteRecursively()
        }

        imageLoader = ImageLoader.Builder(appContext)
            .okHttpClient(okHttpClient)
            .bitmapFactoryMaxParallelism(if (isLowRamDevice) 2 else 4)
            .respectCacheHeaders(false)
            .components {
                add(DataUriFetcher.Factory())
                add(SvgDecoder.Factory(useViewBoundsAsIntrinsicSize = true))
            }
            .memoryCache {
                MemoryCache.Builder(appContext)
                    .maxSizePercent(memoryPercent)
                    .weakReferencesEnabled(false)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(favCacheDir)
                    .maxSizeBytes(48L * 1024 * 1024)
                    .build()
            }
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(CachePolicy.ENABLED)
            .allowHardware(false)
            .allowRgb565(false)
            .crossfade(false)
            .build()
    }

    companion object {
        private const val LOGO_DECODE_PX = 216
        private const val MATCH_LOGO_DECODE_PX = 256
        private const val LOW_RAM_MATCH_LOGO_PX = 192
        private const val POSTER_DECODE_W = 280
        private const val POSTER_DECODE_H = 380
        private const val LOW_RAM_POSTER_DECODE_W = 220
        private const val LOW_RAM_POSTER_DECODE_H = 300
        private const val FAILED_TTL_MS = 5 * 60 * 1000L
        private const val FAILED_MATCH_LOGO_TTL_MS = 45 * 1000L
        private const val MAX_CONCURRENT_PRELOADS = 20
        private const val MAX_PERM_LOGO_BYTES = 4 * 1024 * 1024
        private const val PRELOAD_TAG = "poster_preload"
        private const val PERM_LOGO_DIR_NAME = "zentv_fav_logos_perm"
        private const val MATCH_LOGO_CACHE_DIR_NAME = "zentv_match_logos_cache"
        private const val MATCH_LOGO_PURGE_PREFS = "zentv_match_logo_purge_v1"
        private const val KEY_NEXT_MATCH_LOGO_PURGE_MS = "next_purge_ms"
        private const val KEY_CACHED_MATCH_LOGO_URLS = "cached_urls"
        private val NO_PERM_FILE = File("/__zentv_no_perm_file__")
        private val WHITE_BOX_TRANSFORMATION = WhiteBoxTransparencyTransformation()

        internal fun computeNextLocal02AmMs(nowMs: Long): Long {
            val cal = java.util.Calendar.getInstance().apply {
                timeInMillis = nowMs
                set(java.util.Calendar.HOUR_OF_DAY, 2)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            if (cal.timeInMillis <= nowMs) {
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
            return cal.timeInMillis
        }

        internal fun isSvgSource(url: String?, permFile: File? = null): Boolean {
            if (permFile != null && permFile.name.endsWith(".svg", ignoreCase = true)) {
                return true
            }
            val clean = url?.trim()?.lowercase() ?: return false
            if (clean.startsWith("data:image/svg", ignoreCase = true)) return true
            val path = clean.substringBefore('?').substringBefore('#')
            return path.endsWith(".svg") || path.endsWith(".svgz")
        }

        internal fun isSafeForRgb565(url: String, permFile: File? = null): Boolean {
            if (permFile != null && (permFile.name.endsWith(".png", ignoreCase = true) ||
                    permFile.name.endsWith(".svg", ignoreCase = true))
            ) {
                return false
            }
            return isLikelyOpaqueJpeg(url)
        }

        internal fun buildDiskCachePolicy(persistInStorage: Boolean): CachePolicy =
            if (persistInStorage) CachePolicy.ENABLED else CachePolicy.DISABLED

        /**
         * Strips edge-connected opaque near-white rectangular backgrounds (commonly baked into
         * non-transparent crests) with smooth anti-aliased edge feathering while preserving all
         * interior white details (text, stripes, stars). Already-transparent bitmaps exit in O(1).
         */
        internal fun removeSolidWhiteBackground(src: Bitmap): Bitmap {
            val w = src.width
            val h = src.height
            if (w < 4 || h < 4) return src

            // Fast O(1) perimeter check: require >= 3 corners (and border sample) to be opaque near-white
            fun isOpaqueWhiteCorner(px: Int): Boolean {
                val a = (px ushr 24) and 0xFF
                if (a < 245) return false
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val minC = minOf(r, g, b)
                val maxC = maxOf(r, g, b)
                return minC >= 232 && (maxC - minC) <= 20
            }

            var whiteCorners = 0
            if (isOpaqueWhiteCorner(src.getPixel(0, 0))) whiteCorners++
            if (isOpaqueWhiteCorner(src.getPixel(w - 1, 0))) whiteCorners++
            if (isOpaqueWhiteCorner(src.getPixel(0, h - 1))) whiteCorners++
            if (isOpaqueWhiteCorner(src.getPixel(w - 1, h - 1))) whiteCorners++
            if (whiteCorners < 3) return src

            val total = w * h
            val pixels = IntArray(total)
            val argbSrc = if (src.config == Bitmap.Config.ARGB_8888) {
                src
            } else {
                src.copy(Bitmap.Config.ARGB_8888, false) ?: return src
            }
            argbSrc.getPixels(pixels, 0, w, 0, 0, w, h)
            if (argbSrc !== src) argbSrc.recycle()

            val visited = BooleanArray(total)
            val queue = IntArray(total)
            var head = 0
            var tail = 0

            fun isBgCandidate(idx: Int): Boolean {
                val px = pixels[idx]
                val a = (px ushr 24) and 0xFF
                if (a < 220) return true
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val minC = minOf(r, g, b)
                val maxC = maxOf(r, g, b)
                return minC >= 224 && (maxC - minC) <= 24
            }

            fun tryEnqueueBorder(idx: Int) {
                if (!visited[idx] && isBgCandidate(idx)) {
                    visited[idx] = true
                    queue[tail++] = idx
                }
            }

            for (x in 0 until w) {
                tryEnqueueBorder(x)
                tryEnqueueBorder((h - 1) * w + x)
            }
            for (y in 1 until h - 1) {
                tryEnqueueBorder(y * w)
                tryEnqueueBorder(y * w + (w - 1))
            }

            if (tail == 0) return src

            while (head < tail) {
                val idx = queue[head++]
                pixels[idx] = 0x00000000
                val x = idx % w
                val y = idx / w
                if (x > 0) {
                    val left = idx - 1
                    if (!visited[left] && isBgCandidate(left)) {
                        visited[left] = true
                        queue[tail++] = left
                    }
                }
                if (x + 1 < w) {
                    val right = idx + 1
                    if (!visited[right] && isBgCandidate(right)) {
                        visited[right] = true
                        queue[tail++] = right
                    }
                }
                if (y > 0) {
                    val up = idx - w
                    if (!visited[up] && isBgCandidate(up)) {
                        visited[up] = true
                        queue[tail++] = up
                    }
                }
                if (y + 1 < h) {
                    val down = idx + w
                    if (!visited[down] && isBgCandidate(down)) {
                        visited[down] = true
                        queue[tail++] = down
                    }
                }
            }

            // Soft 1px feathering on pixels adjacent to removed white background to avoid jagged edges
            for (i in 0 until tail) {
                val idx = queue[i]
                val x = idx % w
                val y = idx / w
                for (dir in 0..3) {
                    val nIdx = when (dir) {
                        0 -> if (x > 0) idx - 1 else -1
                        1 -> if (x + 1 < w) idx + 1 else -1
                        2 -> if (y > 0) idx - w else -1
                        else -> if (y + 1 < h) idx + w else -1
                    }
                    if (nIdx < 0 || visited[nIdx]) continue
                    val px = pixels[nIdx]
                    val a = (px ushr 24) and 0xFF
                    if (a == 0) continue
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    val minC = minOf(r, g, b)
                    val maxC = maxOf(r, g, b)
                    if (minC >= 190 && (maxC - minC) <= 30) {
                        val lum = (r + g + b) / 3
                        val newAlpha = ((240 - lum).coerceIn(0, 64) * a) / 64
                        pixels[nIdx] = (newAlpha shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }

            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        }

        @Volatile
        private var instance: TvImageLoader? = null

        fun get(context: Context): TvImageLoader {
            return instance ?: synchronized(this) {
                instance ?: TvImageLoader(context).also { instance = it }
            }
        }

        private val HTML_IMG_SRC_REGEX = Regex(
            """(?:src|data-src|data-original|data-url|data-lazy-src|data-echo)\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val HTML_SRCSET_REGEX = Regex(
            """srcset\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val CSS_URL_REGEX = Regex("""url\(\s*["']?([^"')]+)["']?\s*\)""", RegexOption.IGNORE_CASE)
        private val MD_IMG_REGEX = Regex("""!\[[^\]]*\]\(\s*([^)\s]+)[^)]*\)""")

        /**
         * Normalizes CDN image URLs, pasted HTML/Markdown/CSS image snippets, raw SVG, or raw base64:
         * - Converts raw or embedded SVG markup (<svg ... </svg> or <?xml ... <svg ...) to base64 data URIs
         * - Extracts URLs from `<img src="...">`, `data-src=`, `srcset=`, `url(...)`, or `![...](...)`
         * - Unescapes HTML entities (&amp;, &quot;, &#39;, &lt;, &gt;, &#x2F;)
         * - Detects and prepends data URI schemes for raw Base64 images
         * - Upgrades protocol-relative `//cdn...` and scheme-less domains to `https://...`
         */
        fun normalizeImageUrl(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            var cleaned = raw.trim()
                .removeSurrounding("\"")
                .removeSurrounding("'")
                .removeSurrounding("`")
                .trim()
            if (cleaned.isEmpty()) return null

            // 1. Unescape HTML entities if present so encoded HTML/SVG tags or URLs are restored
            if (cleaned.contains('&')) {
                cleaned = cleaned
                    .replace("&amp;", "&", ignoreCase = true)
                    .replace("&#38;", "&")
                    .replace("&#x26;", "&", ignoreCase = true)
                    .replace("&quot;", "\"", ignoreCase = true)
                    .replace("&#34;", "\"")
                    .replace("&apos;", "'", ignoreCase = true)
                    .replace("&#39;", "'")
                    .replace("&lt;", "<", ignoreCase = true)
                    .replace("&#60;", "<")
                    .replace("&gt;", ">", ignoreCase = true)
                    .replace("&#62;", ">")
                    .replace("&#x2F;", "/", ignoreCase = true)
                    .replace("&#47;", "/")
                    .trim()
            }
            cleaned = cleaned.replace("\\/", "/")

            // 2. Direct data URI
            if (cleaned.startsWith("data:image/", ignoreCase = true)) {
                return cleaned
            }

            // 3. Detect raw or embedded SVG markup (<svg ... </svg> or <?xml ... <svg ...)
            val svgStart = cleaned.indexOf("<svg", ignoreCase = true)
            val svgEnd = cleaned.lastIndexOf("</svg>", ignoreCase = true)
            if (svgStart != -1 && svgEnd != -1 && svgEnd > svgStart) {
                val svgMarkup = cleaned.substring(svgStart, svgEnd + 6).trim()
                val base64Svg = Base64.encodeToString(svgMarkup.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                return "data:image/svg+xml;base64,$base64Svg"
            } else if (cleaned.startsWith("<?xml", ignoreCase = true) && cleaned.contains("<svg", ignoreCase = true)) {
                val base64Svg = Base64.encodeToString(cleaned.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                return "data:image/svg+xml;base64,$base64Svg"
            }

            // 4. HTML img tag, markdown, or CSS url
            val imgSrcMatch = HTML_IMG_SRC_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.trim()
            if (!imgSrcMatch.isNullOrEmpty()) {
                cleaned = imgSrcMatch
            } else {
                val srcsetMatch = HTML_SRCSET_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.trim()
                if (!srcsetMatch.isNullOrEmpty()) {
                    val candidate = srcsetMatch.split(',').lastOrNull()?.trim()?.substringBefore(' ')?.trim()
                        ?: srcsetMatch.split(',').firstOrNull()?.trim()?.substringBefore(' ')?.trim()
                    if (!candidate.isNullOrEmpty()) cleaned = candidate
                } else {
                    CSS_URL_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { cleaned = it.trim() }
                        ?: MD_IMG_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { cleaned = it.trim() }
                }
            }

            // Clean any residual quotes after HTML attribute extraction
            cleaned = cleaned.removeSurrounding("\"").removeSurrounding("'").trim()

            // 5. Detect raw Base64 without data URI scheme
            if (!cleaned.contains("://") && !cleaned.startsWith("//") && cleaned.length >= 24 && !cleaned.contains(' ')) {
                when {
                    cleaned.startsWith("PHN2Zy") || cleaned.startsWith("PD94bW") -> {
                        return "data:image/svg+xml;base64,$cleaned"
                    }
                    cleaned.startsWith("iVBORw0KGgo") -> {
                        return "data:image/png;base64,$cleaned"
                    }
                    cleaned.startsWith("/9j/") -> {
                        return "data:image/jpeg;base64,$cleaned"
                    }
                    cleaned.startsWith("R0lGOD") -> {
                        return "data:image/gif;base64,$cleaned"
                    }
                    cleaned.startsWith("UklGR") -> {
                        return "data:image/webp;base64,$cleaned"
                    }
                }
            }

            // 6. Fix scheme-less or protocol-relative links
            if (cleaned.startsWith("//")) {
                cleaned = "https:$cleaned"
            } else if (!cleaned.contains("://") && !cleaned.startsWith("data:") && !cleaned.startsWith("file:")) {
                val cleanLower = cleaned.lowercase()
                if (cleanLower.startsWith("www.") ||
                    cleanLower.startsWith("cdn.") ||
                    cleanLower.startsWith("images.") ||
                    cleanLower.startsWith("img.") ||
                    cleanLower.startsWith("static.") ||
                    cleanLower.startsWith("upload.wikimedia.org") ||
                    cleanLower.startsWith("i.imgur.com") ||
                    cleanLower.matches(Regex("""^[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}(/.*)?$"""))
                ) {
                    cleaned = "https://$cleaned"
                }
            }

            return cleaned.takeIf { it.isNotEmpty() }
        }

        internal fun isLikelyOpaqueJpeg(url: String): Boolean {
            val lower = url.lowercase()
            if (lower.startsWith("data:image/jpeg;") || lower.startsWith("data:image/jpg;")) {
                return true
            }
            if (lower.startsWith("data:")) return false
            val path = lower.substringBefore('?').substringBefore('#')
            return path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".jfif")
        }

        internal fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val hex = (b.toInt() and 0xFF)
                if (hex < 16) sb.append('0')
                sb.append(hex.toString(16))
            }
            return sb.toString()
        }

        internal fun isPngBytes(bytes: ByteArray): Boolean {
            return bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte() &&
                bytes[4] == 0x0D.toByte() &&
                bytes[5] == 0x0A.toByte() &&
                bytes[6] == 0x1A.toByte() &&
                bytes[7] == 0x0A.toByte()
        }

        internal fun isSvgBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8).trimStart().lowercase()
            return head.startsWith("<svg") ||
                (head.startsWith("<?xml") && head.contains("<svg")) ||
                (head.startsWith("<!doctype") && head.contains("<svg")) ||
                head.contains("<svg")
        }

        internal fun isHtmlOrInvalidText(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return true
            val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8).trimStart().lowercase()
            if (head.contains("<svg")) return false
            return head.startsWith("<!doctype") ||
                head.startsWith("<html") ||
                head.startsWith("<head") ||
                head.startsWith("{")
        }
    }

    private fun isRecentlyFailed(url: String): Boolean {
        val failedAt = failedUrlTimestamps.get(url) ?: return false
        val ttl = if (isTransparentMatchLogoUrl(url)) FAILED_MATCH_LOGO_TTL_MS else FAILED_TTL_MS
        if (System.currentTimeMillis() - failedAt < ttl) {
            return true
        }
        failedUrlTimestamps.remove(url)
        return false
    }

    private fun isTransparentLogosCcUrl(url: String): Boolean {
        return url.contains("football-logos.cc", ignoreCase = true)
    }

    private fun isTvsiiirLogoUrl(url: String): Boolean {
        return url.contains("tvsiiir.co", ignoreCase = true) ||
            url.contains("tvsiir.co", ignoreCase = true)
    }

    private fun isTransparentMatchLogoUrl(url: String): Boolean {
        return isTransparentLogosCcUrl(url) ||
            isTvsiiirLogoUrl(url) ||
            url.contains("fabor-tv.to", ignoreCase = true)
    }

    fun getFavoriteLogoCacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, "zentv_fav_logos_cache")

    fun getPermanentLogoDir(context: Context): File =
        File(context.applicationContext.filesDir, PERM_LOGO_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    fun getExistingPermanentLogoFile(context: Context, url: String?): File? {
        val clean = url?.trim() ?: return null
        if (clean.isEmpty()) return null
        val cached = permanentFileCache.get(clean)
        if (cached != null) {
            return if (cached === NO_PERM_FILE) null else cached
        }
        val resolved: File? = if (clean.startsWith("file://", ignoreCase = true)) {
            val f = runCatching { Uri.parse(clean).path?.let { File(it) } }.getOrNull()
            if (f != null && f.exists() && f.length() > 16L) f else null
        } else {
            val dir = File(context.applicationContext.filesDir, PERM_LOGO_DIR_NAME)
            if (!dir.exists()) {
                null
            } else {
                val key = sha256Hex(clean)
                val pngFile = File(dir, "$key.png")
                if (pngFile.exists() && pngFile.length() > 16L) {
                    pngFile
                } else {
                    val svgFile = File(dir, "$key.svg")
                    if (svgFile.exists() && svgFile.length() > 16L) {
                        svgFile
                    } else {
                        val imgFile = File(dir, "$key.img")
                        if (imgFile.exists() && imgFile.length() > 16L) imgFile else null
                    }
                }
            }
        }
        permanentFileCache.put(clean, resolved ?: NO_PERM_FILE)
        return resolved
    }

    fun setPreloadsPaused(paused: Boolean) {
        preloadsPaused = paused
        if (paused) {
            synchronized(preloadQueueLock) {
                while (pendingPosterPreloads.isNotEmpty()) {
                    val dropped = pendingPosterPreloads.removeFirst()
                    recentPreloadUrls.remove(dropped.url)
                }
            }
            cancelPendingPreloads()
        }
    }

    fun cancelPendingPreloads() {
        runCatching {
            for (call in okHttpClient.dispatcher.queuedCalls()) {
                if (call.request().tag() == PRELOAD_TAG) {
                    call.cancel()
                }
            }
        }
    }

    fun isSupportedImageUrl(url: String?): Boolean {
        val trimmed = normalizeImageUrl(url) ?: return false
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("data:image/", ignoreCase = true) ||
            trimmed.startsWith("file://", ignoreCase = true)
    }

    private fun sanitizeHeaderKey(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            if (ch.code in 33..126 && ch != ':' && ch != '(' && ch != ')' && ch != '<' && ch != '>') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun sanitizeHeaderValue(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.code in 32..126) {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    private fun buildOkHttpHeaders(headers: Map<String, String>, validUrl: String): okhttp3.Headers? {
        if (headers.isEmpty() || validUrl.startsWith("data:", ignoreCase = true)) return null
        val hb = okhttp3.Headers.Builder()
        for ((k, v) in headers) {
            val cleanK = sanitizeHeaderKey(k)
            val cleanV = sanitizeHeaderValue(v)
            if (cleanK.isNotEmpty() && cleanV.isNotEmpty()) {
                try {
                    hb.addUnsafeNonAscii(cleanK, cleanV)
                } catch (_: Exception) {}
            }
        }
        val built = hb.build()
        return if (built.size > 0) built else null
    }

    fun load(imageView: ImageView, url: String?, persistInStorage: Boolean = false) {
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) {
            imageView.setTag(R.id.iv_channel_logo, null)
            imageView.dispose()
            imageView.setImageResource(R.drawable.ic_tv_placeholder)
            return
        }
        val validUrl = requireNotNull(cleanUrl)

        val permFile = if (persistInStorage) getExistingPermanentLogoFile(appContext, validUrl) else null
        val currentTag = imageView.getTag(R.id.iv_channel_logo) as? String
        if (currentTag == validUrl && imageView.drawable != null) {
            return
        }

        if (permFile == null && isRecentlyFailed(validUrl)) {
            imageView.setTag(R.id.iv_channel_logo, null)
            imageView.dispose()
            imageView.setImageResource(R.drawable.ic_tv_placeholder)
            return
        }

        imageView.setTag(R.id.iv_channel_logo, validUrl)
        imageView.setTag(R.id.fl_logo_container, isSvgSource(validUrl, permFile))
        val coilData: Any = permFile ?: validUrl

        try {
            imageView.load(coilData, imageLoader) {
                memoryCacheKey(validUrl)
                diskCachePolicy(buildDiskCachePolicy(persistInStorage))
                if (persistInStorage) {
                    diskCacheKey(validUrl)
                }
                placeholder(R.drawable.ic_tv_placeholder)
                error(R.drawable.ic_tv_placeholder)
                size(LOGO_DECODE_PX, LOGO_DECODE_PX)
                scale(Scale.FIT)
                precision(Precision.INEXACT)
                allowHardware(false)
                // Preserve full alpha transparency for PNG/WebP/SVG/extensionless CDN logos; allow RGB_565 only for opaque JPEGs
                allowRgb565(isSafeForRgb565(validUrl, permFile))
                crossfade(false)
                listener(
                    onError = { _, _ ->
                        if (permFile == null) {
                            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                        }
                    },
                    onSuccess = { _, _ ->
                        failedUrlTimestamps.remove(validUrl)
                    }
                )
            }
        } catch (_: Throwable) {
            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
            imageView.setImageResource(R.drawable.ic_tv_placeholder)
        }
    }

    /**
     * Lightweight PNG crest loader for Matches grid:
     * - Targets crisp 168px (low-RAM 32-bit TV) or 200px (standard) decode without ultra-HD bloat or pixelation
     * - Preserves full ARGB alpha anti-aliasing on transparent PNGs (no ragged edges)
     * - Uses clean Wikimedia User-Agent / conditional host referer + persistent Coil disk & memory caches
     */
    fun loadMatchTeamLogo(imageView: ImageView, url: String?) {
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) {
            imageView.setTag(R.id.iv_channel_logo, null)
            imageView.dispose()
            imageView.setImageResource(R.drawable.ic_nav_matches)
            return
        }
        val validUrl = requireNotNull(cleanUrl)

        val currentTag = imageView.getTag(R.id.iv_channel_logo) as? String
        if (currentTag == validUrl && imageView.drawable != null) {
            return
        }

        if (isRecentlyFailed(validUrl)) {
            imageView.setTag(R.id.iv_channel_logo, null)
            imageView.dispose()
            imageView.setImageResource(R.drawable.ic_nav_matches)
            return
        }

        val memCached = imageLoader.memoryCache?.get(MemoryCache.Key(validUrl))?.bitmap
        if (memCached != null && !memCached.isRecycled) {
            imageView.dispose()
            imageView.setTag(R.id.iv_channel_logo, validUrl)
            imageView.setImageBitmap(memCached)
            return
        }

        imageView.setTag(R.id.iv_channel_logo, validUrl)
        trackMatchLogoUrlForPurge(validUrl)
        try {
            imageView.load(validUrl, imageLoader) {
                memoryCacheKey(validUrl)
                diskCacheKey(validUrl)
                placeholder(R.drawable.ic_nav_matches)
                error(R.drawable.ic_nav_matches)
                size(matchLogoDecodePx, matchLogoDecodePx)
                scale(Scale.FIT)
                precision(Precision.INEXACT)
                allowHardware(false)
                allowRgb565(false)
                if (!isTransparentMatchLogoUrl(validUrl)) {
                    transformations(WHITE_BOX_TRANSFORMATION)
                }
                crossfade(false)
                when {
                    validUrl.contains("fabor-tv.to", ignoreCase = true) -> {
                        addHeader("Referer", "https://fabor-tv.to/")
                    }
                    validUrl.contains("tvsiiir.co", ignoreCase = true) -> {
                        addHeader("Referer", "https://tvsiiir.co/")
                    }
                    validUrl.contains("siretv.net", ignoreCase = true) -> {
                        addHeader("Referer", "https://siretv.net/")
                    }
                    validUrl.contains("tvsiir.co", ignoreCase = true) -> {
                        addHeader("Referer", "https://tvsiir.co/")
                    }
                }
                listener(
                    onError = { _, _ ->
                        failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                    },
                    onSuccess = { _, _ ->
                        failedUrlTimestamps.remove(validUrl)
                    }
                )
            }
        } catch (_: Throwable) {
            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
            imageView.setImageResource(R.drawable.ic_nav_matches)
        }
    }

    private fun buildMatchLogoRequest(
        appContext: Context,
        validUrl: String,
        tag: Any? = null
    ): ImageRequest.Builder {
        return ImageRequest.Builder(appContext)
            .data(validUrl)
            .apply { if (tag != null) tag(tag) }
            .memoryCacheKey(validUrl)
            .diskCacheKey(validUrl)
            .size(matchLogoDecodePx, matchLogoDecodePx)
            .scale(Scale.FIT)
            .precision(Precision.INEXACT)
            .allowHardware(false)
            .allowRgb565(false)
            .apply {
                if (!isTransparentMatchLogoUrl(validUrl)) {
                    transformations(WHITE_BOX_TRANSFORMATION)
                }
                when {
                    validUrl.contains("fabor-tv.to", ignoreCase = true) -> {
                        addHeader("Referer", "https://fabor-tv.to/")
                    }
                    validUrl.contains("tvsiiir.co", ignoreCase = true) -> {
                        addHeader("Referer", "https://tvsiiir.co/")
                    }
                    validUrl.contains("siretv.net", ignoreCase = true) -> {
                        addHeader("Referer", "https://siretv.net/")
                    }
                    validUrl.contains("tvsiir.co", ignoreCase = true) -> {
                        addHeader("Referer", "https://tvsiir.co/")
                    }
                }
            }
    }

    /**
     * Preloads and decodes ALL unique match team logos into both disk and memory caches
     * during splash warmup so every logo renders instantly with zero loading flash.
     */
    suspend fun preloadAllMatchTeamLogos(
        context: Context,
        urls: Collection<String?>,
        perLogoTimeoutMs: Long = 3_500L
    ) = withContext(Dispatchers.IO) {
        val uniqueUrls = LinkedHashSet<String>(urls.size)
        for (raw in urls) {
            val cleanUrl = normalizeImageUrl(raw) ?: continue
            if (!isSupportedImageUrl(cleanUrl)) continue
            if (isRecentlyFailed(cleanUrl)) continue
            if (imageLoader.memoryCache?.get(MemoryCache.Key(cleanUrl)) != null) continue
            uniqueUrls.add(cleanUrl)
        }
        if (uniqueUrls.isEmpty()) return@withContext

        val sem = Semaphore(if (isLowRamDevice) 4 else 8)
        val appCtx = context.applicationContext
        val jobs = uniqueUrls.map { validUrl ->
            async {
                sem.withPermit {
                    trackMatchLogoUrlForPurge(validUrl)
                    runCatching {
                        withTimeoutOrNull(perLogoTimeoutMs) {
                            val request = buildMatchLogoRequest(appCtx, validUrl).build()
                            val result = imageLoader.execute(request)
                            if (result is coil.request.SuccessResult) {
                                failedUrlTimestamps.remove(validUrl)
                            } else {
                                failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                            }
                        }
                    }
                }
            }
        }
        jobs.awaitAll()
    }

    fun preloadMatchTeamLogo(context: Context, url: String?) {
        if (preloadsPaused) return
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) return
        val validUrl = requireNotNull(cleanUrl)
        if (isRecentlyFailed(validUrl)) return
        if (imageLoader.memoryCache?.get(MemoryCache.Key(validUrl)) != null) return
        if (recentPreloadUrls.get(validUrl) != null) return
        if (activePreloads.get() >= MAX_CONCURRENT_PRELOADS) return
        recentPreloadUrls.put(validUrl, true)
        trackMatchLogoUrlForPurge(validUrl)

        try {
            activePreloads.incrementAndGet()
            val request = buildMatchLogoRequest(context.applicationContext, validUrl, PRELOAD_TAG)
                .listener(
                    onCancel = {
                        activePreloads.decrementAndGet().coerceAtLeast(0)
                    },
                    onError = { _, _ ->
                        activePreloads.decrementAndGet().coerceAtLeast(0)
                        failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                    },
                    onSuccess = { _, _ ->
                        activePreloads.decrementAndGet().coerceAtLeast(0)
                        failedUrlTimestamps.remove(validUrl)
                    }
                )
                .build()
            imageLoader.enqueue(request)
        } catch (_: Throwable) {
            activePreloads.decrementAndGet().coerceAtLeast(0)
            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
        }
    }

    fun clearMatchLogo(imageView: ImageView) {
        imageView.setTag(R.id.iv_channel_logo, null)
        imageView.setTag(R.id.fl_logo_container, null)
        imageView.dispose()
        imageView.setImageResource(R.drawable.ic_nav_matches)
    }

    private fun matchLogoPurgePrefs() =
        runCatching { appContext.getSharedPreferences(MATCH_LOGO_PURGE_PREFS, Context.MODE_PRIVATE) }.getOrNull()

    private val pendingTrackedMatchLogos = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun trackMatchLogoUrlForPurge(url: String) {
        if (!pendingTrackedMatchLogos.add(url)) return
        val prefs = matchLogoPurgePrefs() ?: return
        val nextPurge = prefs.getLong(KEY_NEXT_MATCH_LOGO_PURGE_MS, 0L)
        val editor = prefs.edit()
        if (nextPurge <= 0L) {
            editor.putLong(KEY_NEXT_MATCH_LOGO_PURGE_MS, computeNextLocal02AmMs(System.currentTimeMillis()))
        }
        val existing = prefs.getStringSet(KEY_CACHED_MATCH_LOGO_URLS, null)?.toMutableSet() ?: HashSet()
        if (existing.size < 400 && existing.add(url)) {
            editor.putStringSet(KEY_CACHED_MATCH_LOGO_URLS, existing)
        }
        editor.apply()
    }

    /**
     * Deletes cached match team logos on the next app open after 02:00 AM user local time
     * (never touches Favorites channel logos or permanent storage).
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun purgeMatchTeamLogosIfDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        val indexPurged = com.example.data.matches.TvsiiirLogoCache.purgeIfDue(nowMs)
        val prefs = matchLogoPurgePrefs() ?: return indexPurged
        val nextPurgeMs = prefs.getLong(KEY_NEXT_MATCH_LOGO_PURGE_MS, 0L)
        if (nextPurgeMs <= 0L) {
            prefs.edit().putLong(KEY_NEXT_MATCH_LOGO_PURGE_MS, computeNextLocal02AmMs(nowMs)).apply()
            return indexPurged
        }
        if (nowMs < nextPurgeMs) return indexPurged

        val trackedUrls = HashSet<String>()
        prefs.getStringSet(KEY_CACHED_MATCH_LOGO_URLS, null)?.let { trackedUrls.addAll(it) }
        trackedUrls.addAll(pendingTrackedMatchLogos)
        pendingTrackedMatchLogos.clear()

        for (url in trackedUrls) {
            recentPreloadUrls.remove(url)
            failedUrlTimestamps.remove(url)
            imageLoader.memoryCache?.remove(MemoryCache.Key(url))
            runCatching { imageLoader.diskCache?.remove(url) }
        }
        runCatching {
            val matchCacheDir = File(appContext.cacheDir, MATCH_LOGO_CACHE_DIR_NAME)
            if (matchCacheDir.exists()) matchCacheDir.deleteRecursively()
        }
        prefs.edit()
            .remove(KEY_CACHED_MATCH_LOGO_URLS)
            .putLong(KEY_NEXT_MATCH_LOGO_PURGE_MS, computeNextLocal02AmMs(nowMs))
            .apply()
        return true
    }

    fun loadPoster(
        imageView: ImageView,
        url: String?,
        headers: Map<String, String> = emptyMap(),
        persistInStorage: Boolean = false
    ) {
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) {
            imageView.setTag(R.id.iv_channel_logo, null)
            imageView.dispose()
            imageView.setImageResource(R.drawable.ic_tv_placeholder)
            return
        }
        val validUrl = requireNotNull(cleanUrl)

        val permFile = if (persistInStorage) getExistingPermanentLogoFile(appContext, validUrl) else null
        val currentTag = imageView.getTag(R.id.iv_channel_logo) as? String
        if (currentTag == validUrl && imageView.drawable != null) {
            return
        }

        if (permFile == null && isRecentlyFailed(validUrl)) {
            imageView.setTag(R.id.iv_channel_logo, null)
            imageView.dispose()
            imageView.setImageResource(R.drawable.ic_tv_placeholder)
            return
        }

        imageView.setTag(R.id.iv_channel_logo, validUrl)
        imageView.setTag(R.id.fl_logo_container, isSvgSource(validUrl, permFile))
        val coilData: Any = permFile ?: validUrl

        try {
            val builtHeaders = if (permFile == null) buildOkHttpHeaders(headers, validUrl) else null

            imageView.load(coilData, imageLoader) {
                memoryCacheKey(validUrl)
                diskCachePolicy(buildDiskCachePolicy(persistInStorage))
                if (persistInStorage) {
                    diskCacheKey(validUrl)
                }
                placeholder(R.drawable.ic_tv_placeholder)
                error(R.drawable.ic_tv_placeholder)
                size(posterDecodeW, posterDecodeH)
                scale(Scale.FIT)
                precision(Precision.INEXACT)
                allowHardware(false)
                allowRgb565(isSafeForRgb565(validUrl, permFile))
                crossfade(false)
                if (builtHeaders != null) {
                    headers(builtHeaders)
                }
                listener(
                    onError = { _, _ ->
                        if (permFile == null) {
                            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                        }
                    },
                    onSuccess = { _, _ ->
                        failedUrlTimestamps.remove(validUrl)
                    }
                )
            }
        } catch (_: Throwable) {
            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
            imageView.setImageResource(R.drawable.ic_tv_placeholder)
        }
    }

    fun preloadPoster(
        context: Context,
        url: String?,
        headers: Map<String, String> = emptyMap(),
        persistInStorage: Boolean = false
    ) {
        if (preloadsPaused) return
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) return
        val validUrl = requireNotNull(cleanUrl)
        if (isRecentlyFailed(validUrl)) return
        if (imageLoader.memoryCache?.get(MemoryCache.Key(validUrl)) != null) return
        if (recentPreloadUrls.get(validUrl) != null) return

        val appCtx = context.applicationContext
        if (activePreloads.get() >= maxConcurrentPreloads) {
            synchronized(preloadQueueLock) {
                if (pendingPosterPreloads.size < 96 && recentPreloadUrls.get(validUrl) == null) {
                    recentPreloadUrls.put(validUrl, true)
                    pendingPosterPreloads.addLast(
                        PendingPosterPreload(validUrl, headers, persistInStorage)
                    )
                }
            }
            return
        }
        dispatchPosterPreload(appCtx, validUrl, headers, persistInStorage)
    }

    private fun dispatchPosterPreload(
        appCtx: Context,
        validUrl: String,
        headers: Map<String, String>,
        persistInStorage: Boolean
    ) {
        if (preloadsPaused) return
        if (imageLoader.memoryCache?.get(MemoryCache.Key(validUrl)) != null) {
            drainPendingPosterPreloads(appCtx)
            return
        }
        recentPreloadUrls.put(validUrl, true)
        try {
            val permFile = if (persistInStorage) getExistingPermanentLogoFile(appCtx, validUrl) else null
            val builtHeaders = if (permFile == null) buildOkHttpHeaders(headers, validUrl) else null
            activePreloads.incrementAndGet()
            val request = ImageRequest.Builder(appCtx)
                .data(permFile ?: validUrl)
                .tag(PRELOAD_TAG)
                .memoryCacheKey(validUrl)
                .diskCachePolicy(buildDiskCachePolicy(persistInStorage))
                .apply {
                    if (persistInStorage) {
                        diskCacheKey(validUrl)
                    }
                    if (builtHeaders != null) {
                        headers(builtHeaders)
                    }
                }
                .size(posterDecodeW, posterDecodeH)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .allowHardware(false)
                .allowRgb565(isSafeForRgb565(validUrl, permFile))
                .listener(
                    onCancel = {
                        activePreloads.decrementAndGet().coerceAtLeast(0)
                        recentPreloadUrls.remove(validUrl)
                        drainPendingPosterPreloads(appCtx)
                    },
                    onError = { _, _ ->
                        activePreloads.decrementAndGet().coerceAtLeast(0)
                        failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                        drainPendingPosterPreloads(appCtx)
                    },
                    onSuccess = { _, _ ->
                        activePreloads.decrementAndGet().coerceAtLeast(0)
                        failedUrlTimestamps.remove(validUrl)
                        drainPendingPosterPreloads(appCtx)
                    }
                )
                .build()
            imageLoader.enqueue(request)
        } catch (_: Throwable) {
            activePreloads.decrementAndGet().coerceAtLeast(0)
            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
            drainPendingPosterPreloads(appCtx)
        }
    }

    private fun drainPendingPosterPreloads(appCtx: Context) {
        if (preloadsPaused) return
        while (activePreloads.get() < maxConcurrentPreloads && !preloadsPaused) {
            val next = synchronized(preloadQueueLock) {
                if (pendingPosterPreloads.isEmpty()) null else pendingPosterPreloads.removeFirst()
            } ?: break
            dispatchPosterPreload(appCtx, next.url, next.headers, next.persistInStorage)
        }
    }

    fun clear(imageView: ImageView) {
        imageView.setTag(R.id.iv_channel_logo, null)
        imageView.setTag(R.id.fl_logo_container, null)
        imageView.dispose()
        imageView.setImageResource(R.drawable.ic_tv_placeholder)
    }

    /**
     * Loads and caches a logo into app cache ONLY for favorited channels.
     */
    fun cacheFavoriteLogo(context: Context, url: String?) {
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) return
        val validUrl = requireNotNull(cleanUrl)
        val permFile = getExistingPermanentLogoFile(appContext, validUrl)
        if (permFile == null && isRecentlyFailed(validUrl)) return
        if (imageLoader.memoryCache?.get(MemoryCache.Key(validUrl)) != null) return
        if (recentPreloadUrls.get(validUrl) != null) return
        recentPreloadUrls.put(validUrl, true)

        try {
            val request = ImageRequest.Builder(context.applicationContext)
                .data(permFile ?: validUrl)
                .memoryCacheKey(validUrl)
                .diskCacheKey(validUrl)
                .size(LOGO_DECODE_PX, LOGO_DECODE_PX)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .allowHardware(false)
                .allowRgb565(isSafeForRgb565(validUrl, permFile))
                .listener(
                    onError = { _, _ ->
                        if (permFile == null) {
                            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
                        }
                    }
                )
                .build()
            imageLoader.enqueue(request)
        } catch (_: Throwable) {
            failedUrlTimestamps.put(validUrl, System.currentTimeMillis())
        }
    }

    /**
     * Downloads and saves a favorite channel or favorite-category channel's logo permanently
     * into `filesDir/zentv_fav_logos_perm` so OS cache eviction never removes it.
     */
    suspend fun cacheFavoriteLogoPermanently(
        context: Context,
        url: String?,
        headers: Map<String, String> = emptyMap()
    ): File? = withContext(Dispatchers.IO) {
        val cleanUrl = normalizeImageUrl(url)
        if (!isSupportedImageUrl(cleanUrl)) return@withContext null
        val validUrl = requireNotNull(cleanUrl)
        getExistingPermanentLogoFile(context, validUrl)?.let { return@withContext it }

        if (validUrl.startsWith("data:image/", ignoreCase = true)) {
            val bytes = decodeDataUriBytes(validUrl) ?: return@withContext null
            return@withContext writePermanentLogoBytes(context, validUrl, bytes, requirePng = false)
        }

        if (!validUrl.startsWith("http://", ignoreCase = true) &&
            !validUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext null
        }

        val reqBuilder = Request.Builder().url(validUrl)
        buildOkHttpHeaders(headers, validUrl)?.let { reqBuilder.headers(it) }
        val bytes = runCatching {
            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val len = body.contentLength()
                if (len > MAX_PERM_LOGO_BYTES) return@use null
                val raw = body.bytes()
                if (raw.isEmpty() || raw.size > MAX_PERM_LOGO_BYTES) null else raw
            }
        }.getOrNull() ?: return@withContext null

        writePermanentLogoBytes(context, validUrl, bytes, requirePng = false)
    }

    /**
     * Verifies and permanently saves downloaded PNG (or decodable raster logo converted to PNG) bytes
     * into `filesDir/zentv_fav_logos_perm/<sha256>.png`.
     */
    fun savePermanentPngBytes(context: Context, keyUrl: String, rawBytes: ByteArray): File? {
        return writePermanentLogoBytes(context, keyUrl.trim(), rawBytes, requirePng = true)
    }

    private fun writePermanentLogoBytes(
        context: Context,
        keyUrl: String,
        rawBytes: ByteArray,
        requirePng: Boolean
    ): File? {
        if (keyUrl.isEmpty() || rawBytes.size < 16 || rawBytes.size > MAX_PERM_LOGO_BYTES) return null
        if (isHtmlOrInvalidText(rawBytes)) return null

        val isPng = isPngBytes(rawBytes)
        val isSvg = isSvgBytes(rawBytes)

        val minDimension = if (requirePng) 48 else 1
        val maxDimension = if (requirePng) 2048 else 8192

        var bytesToWrite: ByteArray? = null
        var ext = "img"

        if (isPng) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (bounds.outWidth in minDimension..maxDimension && bounds.outHeight in minDimension..maxDimension) {
                bytesToWrite = rawBytes
                ext = "png"
            }
        } else if (!requirePng && isSvg) {
            bytesToWrite = rawBytes
            ext = "svg"
        } else if (!isSvg) {
            // Decode raster bytes safely (JPEG / WebP / GIF / BMP) and normalize to PNG when requirePng=true
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (bounds.outWidth in minDimension..maxDimension && bounds.outHeight in minDimension..maxDimension) {
                if (requirePng) {
                    val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                    if (bmp != null) {
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                        bmp.recycle()
                        bytesToWrite = baos.toByteArray()
                        ext = "png"
                    }
                } else {
                    bytesToWrite = rawBytes
                    ext = "img"
                }
            }
        }

        val finalBytes = bytesToWrite ?: return null
        if (finalBytes.size < 16) return null

        val dir = getPermanentLogoDir(context)
        val hash = sha256Hex(keyUrl)
        val targetFile = File(dir, "$hash.$ext")
        val tmpFile = File(dir, "$hash.$ext.tmp")

        return runCatching {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(finalBytes)
                fos.flush()
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            failedUrlTimestamps.remove(keyUrl)
            permanentFileCache.put(keyUrl, targetFile)
            targetFile
        }.getOrElse {
            runCatching { tmpFile.delete() }
            null
        }
    }

    private fun decodeDataUriBytes(dataUri: String): ByteArray? {
        return runCatching {
            val commaIdx = dataUri.indexOf(',')
            if (commaIdx <= 5 || commaIdx + 1 >= dataUri.length) return null
            val header = dataUri.substring(5, commaIdx)
            val isBase64 = header.contains(";base64", ignoreCase = true)
            val payload = dataUri.substring(commaIdx + 1)
            val bytes = if (isBase64) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                val decoded = if (payload.contains('%')) Uri.decode(payload) else payload
                decoded.toByteArray(Charsets.UTF_8)
            }
            bytes.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Evicts a channel logo from both memory and disk app cache when removed from Favorites.
     * When `deletePermanent = true` and `context != null`, also removes the permanent logo file.
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun evictLogo(url: String?, deletePermanent: Boolean = false, context: Context? = null) {
        if (url.isNullOrBlank()) return
        val clean = url.trim()
        recentPreloadUrls.remove(clean)
        failedUrlTimestamps.remove(clean)
        imageLoader.memoryCache?.remove(MemoryCache.Key(clean))
        try {
            imageLoader.diskCache?.remove(clean)
        } catch (_: Exception) {}
        if (deletePermanent && context != null) {
            permanentFileCache.put(clean, NO_PERM_FILE)
            runCatching {
                val dir = File(context.applicationContext.filesDir, PERM_LOGO_DIR_NAME)
                if (dir.exists()) {
                    val key = sha256Hex(clean)
                    File(dir, "$key.png").delete()
                    File(dir, "$key.img").delete()
                    File(dir, "$key.svg").delete()
                    File(dir, "$key.png.tmp").delete()
                    File(dir, "$key.img.tmp").delete()
                    File(dir, "$key.svg.tmp").delete()
                }
            }
        }
    }

    private fun evictNetworkIdleAsync(cancelPending: Boolean) {
        val t = Thread {
            runCatching {
                if (cancelPending) {
                    okHttpClient.dispatcher.cancelAll()
                }
                okHttpClient.connectionPool.evictAll()
            }
        }
        t.isDaemon = true
        t.start()
    }

    /**
     * Proactively frees bitmap memory cache & sockets right before/when switching to video player,
     * dramatically reducing LMK process kills on 1GB RAM TV sticks while keeping permanent Favorites logos intact.
     */
    fun releaseForPlayback() {
        recentPreloadUrls.evictAll()
        failedUrlTimestamps.trimToSize(64)
        imageLoader.memoryCache?.clear()
        evictNetworkIdleAsync(cancelPending = true)
    }

    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            (isLowRamDevice && level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        ) {
            recentPreloadUrls.evictAll()
            failedUrlTimestamps.trimToSize(64)
            permanentFileCache.trimToSize(if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) 64 else 128)
            imageLoader.memoryCache?.clear()
            evictNetworkIdleAsync(cancelPending = false)
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            recentPreloadUrls.trimToSize(64)
            imageLoader.memoryCache?.trimMemory(level)
            evictNetworkIdleAsync(cancelPending = false)
        }
    }

    private class DataUriFetcher(
        private val dataUri: String,
        private val options: Options
    ) : Fetcher {

        override suspend fun fetch(): FetchResult? {
            return try {
                val commaIdx = dataUri.indexOf(',')
                if (commaIdx <= 5 || commaIdx + 1 >= dataUri.length) return null

                val header = dataUri.substring(5, commaIdx)
                val mimeType = header.substringBefore(';').ifBlank { "image/png" }
                val isBase64 = header.contains(";base64", ignoreCase = true)
                val payload = dataUri.substring(commaIdx + 1)

                val bytes = if (isBase64) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    val decoded = if (payload.contains('%')) Uri.decode(payload) else payload
                    decoded.toByteArray(Charsets.UTF_8)
                }
                if (bytes.isEmpty()) return null
                val buffer = Buffer().write(bytes)
                SourceResult(
                    source = ImageSource(buffer, options.context),
                    mimeType = mimeType,
                    dataSource = DataSource.MEMORY
                )
            } catch (_: Throwable) {
                null
            }
        }

        class Factory : Fetcher.Factory<String> {
            override fun create(data: String, options: Options, imageLoader: ImageLoader): Fetcher? {
                return if (data.startsWith("data:image/", ignoreCase = true)) {
                    DataUriFetcher(data, options)
                } else {
                    null
                }
            }
        }
    }

    internal class WhiteBoxTransparencyTransformation : coil.transform.Transformation {
        override val cacheKey: String = "zentv_white_box_alpha_v2"

        override suspend fun transform(input: Bitmap, size: coil.size.Size): Bitmap {
            val capped = downscaleOversizedBitmap(input, maxEdgePx = MATCH_LOGO_DECODE_PX)
            return removeSolidWhiteBackground(capped)
        }

        private fun downscaleOversizedBitmap(src: Bitmap, maxEdgePx: Int): Bitmap {
            val w = src.width
            val h = src.height
            val maxEdge = maxOf(w, h)
            if (maxEdge <= 320 || maxEdgePx <= 0) return src
            val scale = maxEdgePx.toFloat() / maxEdge.toFloat()
            val targetW = (w * scale).toInt().coerceAtLeast(1)
            val targetH = (h * scale).toInt().coerceAtLeast(1)
            return runCatching {
                Bitmap.createScaledBitmap(src, targetW, targetH, true)
            }.getOrDefault(src)
        }
    }
}
