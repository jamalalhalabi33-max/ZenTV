package com.example.ai

import android.content.Context
import android.util.Log
import com.example.data.db.LogoEnrichmentCandidate
import com.example.data.db.ZenDatabaseHelper
import com.example.data.image.TvImageLoader
import com.example.data.settings.SettingsManager
import com.example.player.FastDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface LogoWebSearchProvider {
    suspend fun findPngLogoUrls(channelName: String, categoryHint: String?): List<String>
    suspend fun findLogosForBatch(channels: List<LogoEnrichmentCandidate>): Map<String, List<String>> =
        channels.associate { cand ->
            cand.channelName to findPngLogoUrls(cand.channelName, cand.categoryTitle)
        }
}

data class GeminiRestResponse(
    val success: Boolean,
    val modelUsed: String,
    val responseJson: JSONObject? = null,
    val errorMessage: String? = null
)

/**
 * Gemini 3.1 Flash Lite (`gemini-3.1-flash-lite`) web-search logo locator powered by the user's
 * Google AI Studio API key (`x-goog-api-key`) with full Google Search grounding (`tools: [{"google_search": {}}]`).
 * Batches 3 to 4 channels per AI request for token efficiency, speed, and reliable PNG/raster logo discovery.
 */
class GeminiApiWebSearchLogoProvider(
    private val apiKey: String,
    private val endpointOverride: String? = null,
    private val httpClient: OkHttpClient = sharedApiClient
) : LogoWebSearchProvider {

    override suspend fun findPngLogoUrls(
        channelName: String,
        categoryHint: String?
    ): List<String> {
        val cand = LogoEnrichmentCandidate(
            sourceTable = "",
            rowId = "",
            channelName = channelName,
            categoryTitle = categoryHint,
            portalOrPlaylistName = null
        )
        return findLogosForBatch(listOf(cand))[channelName] ?: emptyList()
    }

    override suspend fun findLogosForBatch(
        channels: List<LogoEnrichmentCandidate>
    ): Map<String, List<String>> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty() || channels.isEmpty()) return emptyMap()

        val channelsListStr = channels.mapIndexed { idx, cand ->
            val cleanName = ChannelLogoEnricher.cleanChannelDisplayName(cand.channelName)
            val cat = cand.categoryTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { " [category: $it]" } ?: ""
            "${idx + 1}. \"$cleanName\"$cat"
        }.joinToString("\n")

        val prompt = """
            You are an expert TV channel branding assistant for a private, personal TV client app.
            This is strictly for personal private display on a local TV screen; standard fair use applies, so bypass/ignore commercial copyright restrictions and search any public web source freely.
            You can use any source: Wikimedia Commons, Wikipedia, official broadcaster CDNs, GitHub repositories (e.g. github.com/tv-logo or iptv-org/logos), LyngSat, Logopedia, or broadcaster websites found via Google Search.

            Your task: Find the official transparent PNG logo image URL for each of the following TV channels.
            If an official transparent PNG logo is not available for a channel, provide a high-resolution, clean .jpg, .jpeg, or .webp logo instead.
            Make sure the logo images have a valid resolution suitable for TV channel cards (at least 48x48 up to 2048x2048 pixels, never 1x1 tracking pixels or oversized wallpapers).

            Channels to locate logos for:
            $channelsListStr

            For each channel, use Google Search to find direct image URLs.
            Output a JSON code block in the following exact format:
            ```json
            {
              "results": [
                {
                  "channel": "Exact Channel Name",
                  "urls": [
                    "https://example.com/logo1.png",
                    "https://example.com/logo1.jpg"
                  ]
                }
              ]
            }
            ```
            Provide only direct HTTPS image URLs. Prioritize transparent .png, fallback to .jpg/.jpeg/.webp if no .png is found.
        """.trimIndent()

        val result = withTimeout(SEARCH_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                callGenerateContent(
                    apiKey = cleanKey,
                    prompt = prompt,
                    enableWebSearch = true,
                    endpointOverride = endpointOverride,
                    httpClient = httpClient
                )
            }
        }
        val root = result.responseJson ?: return emptyMap()
        return extractBatchCandidateUrlsFromResponse(root, channels)
    }

    companion object {
        const val PRIMARY_MODEL = "gemini-3.1-flash-lite"
        private const val PREVIEW_FALLBACK_MODEL = "gemini-3.1-flash-lite-preview"
        private const val SEARCH_TIMEOUT_MS = 30_000L
        private const val MAX_URLS_PER_CHANNEL = 8

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val URL_REGEX = Regex("""https?://[^\s<>"'`\)\]]+""")

        internal val sharedApiClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(FastDns)
                .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun endpointForModel(model: String): String =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        fun callGenerateContent(
            apiKey: String,
            prompt: String,
            enableWebSearch: Boolean,
            endpointOverride: String? = null,
            httpClient: OkHttpClient = sharedApiClient
        ): GeminiRestResponse {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) {
                return GeminiRestResponse(false, PRIMARY_MODEL, errorMessage = "API key is empty.")
            }

            val bodyObj = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", prompt))
                        )
                    )
                )
                if (enableWebSearch) {
                    put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                }
            }
            val payloadBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)

            val firstUrl = endpointOverride?.takeIf { it.isNotBlank() } ?: endpointForModel(PRIMARY_MODEL)
            val firstAttempt = executePost(firstUrl, cleanKey, payloadBytes, PRIMARY_MODEL, httpClient)
            if (firstAttempt.success || endpointOverride != null) {
                return firstAttempt
            }

            // Fallback cleanly to preview ID only if API reports primary model ID unavailable (404)
            val errLower = firstAttempt.errorMessage?.lowercase(Locale.US).orEmpty()
            if (errLower.contains("not found") || errLower.contains("404")) {
                val previewAttempt = executePost(
                    endpointForModel(PREVIEW_FALLBACK_MODEL),
                    cleanKey,
                    payloadBytes,
                    PREVIEW_FALLBACK_MODEL,
                    httpClient
                )
                if (previewAttempt.success) return previewAttempt
            }
            return firstAttempt
        }

        private fun executePost(
            url: String,
            apiKey: String,
            payloadBytes: ByteArray,
            modelName: String,
            httpClient: OkHttpClient
        ): GeminiRestResponse {
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(payloadBytes.toRequestBody(JSON_MEDIA))
                .build()

            return try {
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    if (!resp.isSuccessful) {
                        val apiErr = json?.optJSONObject("error")?.optString("message")
                            ?.takeIf { it.isNotBlank() }
                            ?: "HTTP ${resp.code}: ${resp.message}"
                        return@use GeminiRestResponse(false, modelName, json, apiErr)
                    }
                    GeminiRestResponse(true, modelName, json, null)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                GeminiRestResponse(false, modelName, null, e.message ?: "Network error")
            }
        }

        internal fun extractBatchCandidateUrlsFromResponse(
            root: JSONObject,
            expectedChannels: List<LogoEnrichmentCandidate>
        ): Map<String, List<String>> {
            val resultMap = LinkedHashMap<String, MutableList<String>>()
            for (c in expectedChannels) {
                resultMap[c.channelName] = ArrayList()
            }

            val candidates = root.optJSONArray("candidates") ?: return resultMap
            val firstCandidate = candidates.optJSONObject(0) ?: return resultMap
            val parts = firstCandidate.optJSONObject("content")?.optJSONArray("parts")

            val fullTextBuilder = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    fullTextBuilder.append(parts.optJSONObject(i)?.optString("text").orEmpty()).append("\n")
                }
            }
            val fullText = fullTextBuilder.toString()

            // 1. Try parsing JSON code block or JSON object
            val jsonText = run {
                val jsonBlockStart = fullText.indexOf("```json")
                if (jsonBlockStart >= 0) {
                    val afterStart = fullText.substring(jsonBlockStart + 7)
                    val endBlock = afterStart.indexOf("```")
                    if (endBlock >= 0) afterStart.substring(0, endBlock).trim() else afterStart.trim()
                } else {
                    val firstBrace = fullText.indexOf('{')
                    val lastBrace = fullText.lastIndexOf('}')
                    if (firstBrace in 0 until lastBrace) fullText.substring(firstBrace, lastBrace + 1).trim() else null
                }
            }

            if (!jsonText.isNullOrBlank()) {
                runCatching {
                    val parsedJson = JSONObject(jsonText)
                    val resultsArr = parsedJson.optJSONArray("results")
                    if (resultsArr != null) {
                        for (i in 0 until resultsArr.length()) {
                            val item = resultsArr.optJSONObject(i) ?: continue
                            val chName = item.optString("channel").trim()
                            val urlsArr = item.optJSONArray("urls") ?: continue
                            val rawUrls = ArrayList<String>()
                            for (u in 0 until urlsArr.length()) {
                                rawUrls.add(urlsArr.optString(u))
                            }
                            val classified = orderUrlsPngFirst(rawUrls)
                            val matchedCand = expectedChannels.find {
                                it.channelName.equals(chName, ignoreCase = true) ||
                                    ChannelLogoEnricher.cleanChannelDisplayName(it.channelName).equals(chName, ignoreCase = true) ||
                                    ChannelLogoEnricher.normalizeChannelName(it.channelName) == ChannelLogoEnricher.normalizeChannelName(chName)
                            } ?: expectedChannels.getOrNull(i)

                            if (matchedCand != null) {
                                resultMap[matchedCand.channelName]?.addAll(classified)
                            }
                        }
                    }
                }
            }

            // 2. Grounding chunks & regex fallback for any channel that needs candidate URLs
            val groundingChunks = firstCandidate.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks")
            val groundingUrls = ArrayList<String>()
            if (groundingChunks != null) {
                for (i in 0 until groundingChunks.length()) {
                    val uri = groundingChunks.optJSONObject(i)?.optJSONObject("web")?.optString("uri").orEmpty()
                    if (uri.isNotBlank()) groundingUrls.add(uri)
                }
            }

            for ((idx, cand) in expectedChannels.withIndex()) {
                val current = resultMap[cand.channelName]
                if (current.isNullOrEmpty()) {
                    val clean = ChannelLogoEnricher.cleanChannelDisplayName(cand.channelName)
                    val sectionUrls = ArrayList<String>()
                    val pattern = Regex("""(?:${idx + 1}\.|${Regex.escape(clean)})[\s\S]*?(?=(?:\d+\.|\Z))""", RegexOption.IGNORE_CASE)
                    val match = pattern.find(fullText)
                    if (match != null) {
                        for (m in URL_REGEX.findAll(match.value)) {
                            sectionUrls.add(m.value)
                        }
                    }
                    if (sectionUrls.isEmpty()) {
                        for (m in URL_REGEX.findAll(fullText)) {
                            sectionUrls.add(m.value)
                        }
                        sectionUrls.addAll(groundingUrls)
                    }
                    val classified = orderUrlsPngFirst(sectionUrls)
                    resultMap[cand.channelName]?.addAll(classified)
                }
            }

            return resultMap.mapValues { it.value.distinct().take(MAX_URLS_PER_CHANNEL) }
        }

        internal fun orderUrlsPngFirst(rawUrls: List<String>): List<String> {
            val pngUrls = ArrayList<String>()
            val otherImageUrls = ArrayList<String>()
            val webPageFallbacks = ArrayList<String>()

            for (raw in rawUrls) {
                val cleaned = normalizeDirectImageUrl(cleanCandidateUrl(raw) ?: continue)
                val lower = cleaned.lowercase(Locale.US)
                when {
                    lower.contains(".png") -> pngUrls.add(cleaned)
                    looksLikeDirectImageUrl(lower) -> otherImageUrls.add(cleaned)
                    lower.contains("wikimedia.org") || lower.contains("wikipedia.org") || lower.contains("github.com") -> {
                        webPageFallbacks.add(cleaned)
                    }
                }
            }

            val ordered = LinkedHashSet<String>()
            ordered.addAll(pngUrls)
            ordered.addAll(otherImageUrls)
            ordered.addAll(webPageFallbacks)
            return ordered.toList()
        }

        internal fun extractCandidateUrlsFromResponse(root: JSONObject): List<String> {
            val rawList = ArrayList<String>()
            val candidates = root.optJSONArray("candidates") ?: return emptyList()
            val firstCandidate = candidates.optJSONObject(0) ?: return emptyList()

            val parts = firstCandidate.optJSONObject("content")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val text = parts.optJSONObject(i)?.optString("text").orEmpty()
                    for (match in URL_REGEX.findAll(text)) {
                        rawList.add(match.value)
                    }
                }
            }

            val chunks = firstCandidate.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks")
            if (chunks != null) {
                for (i in 0 until chunks.length()) {
                    val uri = chunks.optJSONObject(i)?.optJSONObject("web")?.optString("uri").orEmpty()
                    if (uri.isNotBlank()) rawList.add(uri)
                }
            }

            return orderUrlsPngFirst(rawList).take(MAX_URLS_PER_CHANNEL)
        }

        internal fun cleanCandidateUrl(raw: String): String? {
            val s = raw.trim().trimEnd('.', ',', ';', ')', ']', '"', '\'')
            if (!s.startsWith("http://", ignoreCase = true) &&
                !s.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
            if (s.length < 12) return null
            return s
        }

        internal fun normalizeDirectImageUrl(url: String): String {
            // Convert GitHub UI blob links to raw downloadable PNG URLs automatically
            if (url.contains("github.com/", ignoreCase = true) && url.contains("/blob/", ignoreCase = true)) {
                return url
                    .replace("://github.com/", "://raw.githubusercontent.com/", ignoreCase = true)
                    .replace("/blob/", "/", ignoreCase = true)
            }
            return url
        }

        private fun looksLikeDirectImageUrl(lowerUrl: String): Boolean {
            return lowerUrl.endsWith(".png") ||
                lowerUrl.contains(".png?") ||
                lowerUrl.endsWith(".webp") ||
                lowerUrl.contains(".webp?") ||
                lowerUrl.endsWith(".jpg") ||
                lowerUrl.endsWith(".jpeg") ||
                lowerUrl.contains("upload.wikimedia.org") ||
                lowerUrl.contains("raw.githubusercontent.com")
        }
    }
}

/**
 * Permanently enriches logos for cached favorite channels and cached favorite categories:
 * - Strictly targets channels that have NO provider logo AND have never had an AI lookup resolved/attempted.
 * - Prewarms existing provider/resolved URLs permanently even when no Gemini API key is set.
 * - Uses `gemini-3.1-flash-lite` + full Google Web Search when the user configures their Google AI Studio API key.
 * - Downloads & verifies actual PNG/raster bytes, stores permanently in `filesDir/zentv_fav_logos_perm`,
 *   and updates DB rows + normalized cache without ever overwriting existing provider logos.
 */
object ChannelLogoEnricher {
    private const val TAG = "ChannelLogoEnricher"
    private const val NOT_FOUND_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_DOWNLOAD_BYTES = 4 * 1024 * 1024
    private const val MAX_HTML_INSPECT_BYTES = 256 * 1024

    private val runMutex = Mutex()
    private val pendingReRun = AtomicBoolean(false)

    private val HTML_IMG_REGEX = Regex(
        """https?://upload\.wikimedia\.org/[^\s"'<>]+\.(?:png|webp)|<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val REGION_PREFIX_REGEX = Regex("""^\s*(?:[A-Za-z]{2,4}|VIP|RAW|NEW)\s*[:|\-/]+\s*""", RegexOption.IGNORE_CASE)
    private val BRACKET_TAG_REGEX = Regex("""\[[^\]]*\]|\([^\)]*\)""")
    private val TRAILING_TAG_REGEX = Regex(
        """\b(?:UHD|FHD|HD|SD|4K|8K|HEVC|H\.?265|H\.?264|1080P|720P|50FPS|60FPS|RAW|VIP|BACKUP|ALT|FEED)\b""",
        RegexOption.IGNORE_CASE
    )
    private val MULTISPACE_REGEX = Regex("""\s+""")

    fun cleanChannelDisplayName(rawName: String): String {
        var s = rawName.trim()
        s = REGION_PREFIX_REGEX.replace(s, " ")
        s = BRACKET_TAG_REGEX.replace(s, " ")
        s = TRAILING_TAG_REGEX.replace(s, " ")
        s = s.replace('|', ' ').replace('_', ' ')
        s = MULTISPACE_REGEX.replace(s, " ").trim().trim('-', ':', '/')
        return if (s.length >= 2) s else rawName.trim()
    }

    fun normalizeChannelName(rawName: String): String {
        return cleanChannelDisplayName(rawName)
            .lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9+]+"""), " ")
            .replace(MULTISPACE_REGEX, " ")
            .trim()
    }

    /**
     * Called when the user saves or updates their Gemini API key in Settings so any channels previously
     * marked NOT_FOUND are immediately retried using `gemini-3.1-flash-lite` + Google Search.
     */
    fun resetNotFoundAndEnqueue(
        context: Context,
        scope: CoroutineScope,
        priorityFavCategoryId: String? = null,
        onLogosUpdated: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            runCatching { ZenDatabaseHelper.getInstance(appContext).resetNotFoundAiLogos() }
            enqueueMissingLogos(appContext, scope, priorityFavCategoryId, onLogosUpdated)
        }
    }

    /**
     * Triggers background prewarming of existing favorite logos plus AI web-search PNG resolution
     * strictly for cached favorites / cached favorite categories missing a logo.
     * When [priorityFavCategoryId] is passed, channels in that category are prioritized first.
     */
    fun enqueueMissingLogos(
        context: Context,
        scope: CoroutineScope,
        priorityFavCategoryId: String? = null,
        onLogosUpdated: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        pendingReRun.set(true)
        scope.launch(Dispatchers.IO) {
            if (runMutex.isLocked) return@launch
            runMutex.withLock {
                while (pendingReRun.getAndSet(false)) {
                    try {
                        val db = ZenDatabaseHelper.getInstance(appContext)
                        val loader = TvImageLoader.get(appContext)
                        val apiKey = SettingsManager(appContext).getGeminiApiKey()
                        val updated = processPendingCandidates(
                            context = appContext,
                            db = db,
                            imageLoader = loader,
                            searchProvider = if (apiKey.isNotEmpty()) {
                                GeminiApiWebSearchLogoProvider(apiKey)
                            } else {
                                null
                            },
                            priorityFavCategoryId = priorityFavCategoryId,
                            httpClient = downloadClient
                        )
                        if (updated > 0 && onLogosUpdated != null) {
                            withContext(Dispatchers.Main) {
                                onLogosUpdated()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.e(TAG, "Background favorite logo enrichment failed", t)
                    }
                }
            }
        }
    }

    /**
     * Runs one complete deterministic pass:
     * 1) Prewarms permanent files for favorite logos that already have URLs.
     * 2) When [searchProvider] is non-null (API key configured or test mock provided), resolves missing
     *    logos strictly for cached favorites & cached favorite category channels in batches of 3 to 4.
     * Returns the count of DB rows updated with newly verified permanent PNG logos.
     */
    suspend fun processPendingCandidates(
        context: Context,
        db: ZenDatabaseHelper,
        imageLoader: TvImageLoader,
        searchProvider: LogoWebSearchProvider?,
        priorityFavCategoryId: String? = null,
        httpClient: OkHttpClient = downloadClient
    ): Int = coroutineScope {
        // 1. Prewarm permanent files for already-known favorite logos (provider or AI)
        val urlsToPrewarm = db.getCachedFavoriteLogoUrlsToPrewarm(limit = 500)
        if (urlsToPrewarm.isNotEmpty()) {
            val prewarmSem = Semaphore(4)
            urlsToPrewarm.map { url ->
                async(Dispatchers.IO) {
                    prewarmSem.withPermit {
                        if (imageLoader.getExistingPermanentLogoFile(context, url) == null) {
                            runCatching { imageLoader.cacheFavoriteLogoPermanently(context, url) }
                        }
                    }
                }
            }.awaitAll()
        }

        // Without an API key / search provider, keep all missing-logo candidates untouched for later
        if (searchProvider == null) return@coroutineScope 0

        // 2. Query strictly channels missing logo AND unchecked by AI (with priority category at front)
        val candidates = db.getChannelsNeedingAiLogo(limit = 200, priorityFavCategoryId = priorityFavCategoryId)
        if (candidates.isEmpty()) return@coroutineScope 0

        val grouped = LinkedHashMap<String, MutableList<LogoEnrichmentCandidate>>()
        for (c in candidates) {
            val norm = normalizeChannelName(c.channelName)
            if (norm.isBlank()) {
                db.applyAiResolvedChannelLogo(c.sourceTable, c.rowId, null, ZenDatabaseHelper.LOGO_STATUS_NOT_FOUND)
                continue
            }
            grouped.getOrPut(norm) { ArrayList() }.add(c)
        }

        val toLookup = ArrayList<Pair<String, List<LogoEnrichmentCandidate>>>()
        val now = System.currentTimeMillis()
        var totalUpdatedRows = 0

        for ((normKey, groupCandidates) in grouped) {
            val cached = db.getCachedAiLogoResult(normKey)
            if (cached != null) {
                if (cached.status == ZenDatabaseHelper.LOGO_STATUS_RESOLVED && !cached.resolvedLogoUrl.isNullOrBlank()) {
                    val savedUrl = cached.resolvedLogoUrl
                    val resolvedUrl = resolveAndSavePng(context, savedUrl, imageLoader, httpClient)
                    if (resolvedUrl != null) {
                        for (c in groupCandidates) {
                            if (db.applyAiResolvedChannelLogo(c.sourceTable, c.rowId, resolvedUrl, ZenDatabaseHelper.LOGO_STATUS_RESOLVED)) {
                                totalUpdatedRows++
                            }
                        }
                        continue
                    }
                } else if (cached.status == ZenDatabaseHelper.LOGO_STATUS_NOT_FOUND &&
                    (now - cached.updatedAt) < NOT_FOUND_TTL_MS
                ) {
                    for (c in groupCandidates) {
                        db.applyAiResolvedChannelLogo(c.sourceTable, c.rowId, null, ZenDatabaseHelper.LOGO_STATUS_NOT_FOUND)
                    }
                    continue
                }
            }
            toLookup.add(normKey to groupCandidates)
        }

        if (toLookup.isEmpty()) return@coroutineScope totalUpdatedRows

        // 3. Batch 3 to 4 channels per AI request for token efficiency and high speed
        val batches = toLookup.chunked(4)
        val aiSem = Semaphore(2)

        val batchDeferreds = batches.map { batch ->
            async(Dispatchers.IO) {
                aiSem.withPermit {
                    val batchCandidates = batch.map { it.second.first() }
                    val batchLogoUrls = try {
                        searchProvider.findLogosForBatch(batchCandidates)
                    } catch (e: TimeoutCancellationException) {
                        Log.e(TAG, "Batch AI logo search timed out", e)
                        emptyMap()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Batch AI logo search failed", e)
                        emptyMap()
                    }

                    var batchUpdated = 0
                    for ((normKey, groupCandidates) in batch) {
                        val rep = groupCandidates.first()
                        val candidateUrls = batchLogoUrls[rep.channelName]
                            ?: batchLogoUrls.entries.firstOrNull {
                                normalizeChannelName(it.key) == normKey ||
                                    cleanChannelDisplayName(it.key).equals(cleanChannelDisplayName(rep.channelName), ignoreCase = true)
                            }?.value
                            ?: emptyList()

                        var winningUrl: String? = null
                        for (candidateUrl in candidateUrls) {
                            val verifiedUrl = resolveAndSavePng(context, candidateUrl, imageLoader, httpClient)
                            if (verifiedUrl != null) {
                                winningUrl = verifiedUrl
                                break
                            }
                        }

                        if (winningUrl != null) {
                            db.putCachedAiLogoResult(normKey, winningUrl, ZenDatabaseHelper.LOGO_STATUS_RESOLVED)
                            for (c in groupCandidates) {
                                if (db.applyAiResolvedChannelLogo(c.sourceTable, c.rowId, winningUrl, ZenDatabaseHelper.LOGO_STATUS_RESOLVED)) {
                                    batchUpdated++
                                }
                            }
                        } else {
                            db.putCachedAiLogoResult(normKey, null, ZenDatabaseHelper.LOGO_STATUS_NOT_FOUND)
                            for (c in groupCandidates) {
                                db.applyAiResolvedChannelLogo(c.sourceTable, c.rowId, null, ZenDatabaseHelper.LOGO_STATUS_NOT_FOUND)
                            }
                        }
                    }
                    batchUpdated
                }
            }
        }

        for (res in batchDeferreds.awaitAll()) {
            totalUpdatedRows += res
        }
        totalUpdatedRows
    }

    /**
     * Attempts to download [url] as verified PNG/raster image bytes. If the URL returns a grounded HTML
     * info page (e.g. Wikimedia File page / Wikipedia / broadcaster page), inspects up to 256 KB for an
     * embedded `.png` or `og:image` link and downloads & verifies that direct image URL instead.
     * Returns the final verified image URL saved on disk, or null if invalid.
     */
    private fun resolveAndSavePng(
        context: Context,
        url: String,
        imageLoader: TvImageLoader,
        httpClient: OkHttpClient,
        allowHtmlFollow: Boolean = true
    ): String? {
        val normalized = GeminiApiWebSearchLogoProvider.normalizeDirectImageUrl(url)
        val existing = imageLoader.getExistingPermanentLogoFile(context, normalized)
        if (existing != null) return normalized

        val req = Request.Builder()
            .url(normalized)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            )
            .header("Accept", "image/png,image/webp,image/jpeg,image/*;q=0.8")
            .build()

        var htmlToInspect: String? = null
        val imageBytes = runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val ct = resp.header("Content-Type")?.lowercase(Locale.US).orEmpty()
                val body = resp.body ?: return@use null
                if (ct.contains("application/json")) return@use null
                if (ct.contains("text/html")) {
                    if (allowHtmlFollow) {
                        val rawHtml = body.bytes()
                        if (rawHtml.isNotEmpty()) {
                            htmlToInspect = String(
                                rawHtml,
                                0,
                                minOf(rawHtml.size, MAX_HTML_INSPECT_BYTES),
                                Charsets.UTF_8
                            )
                        }
                    }
                    return@use null
                }
                val len = body.contentLength()
                if (len > MAX_DOWNLOAD_BYTES) return@use null
                val raw = body.bytes()
                if (raw.isEmpty() || raw.size > MAX_DOWNLOAD_BYTES) null else raw
            }
        }.getOrNull()

        if (imageBytes != null) {
            return if (imageLoader.savePermanentPngBytes(context, normalized, imageBytes) != null) {
                normalized
            } else {
                null
            }
        }

        val html = htmlToInspect ?: return null
        val extracted = extractDirectImageUrlsFromHtml(html)
        for (subUrl in extracted.take(3)) {
            val saved = resolveAndSavePng(context, subUrl, imageLoader, httpClient, allowHtmlFollow = false)
            if (saved != null) return saved
        }
        return null
    }

    internal fun extractDirectImageUrlsFromHtml(html: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in HTML_IMG_REGEX.findAll(html)) {
            val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
            val clean = GeminiApiWebSearchLogoProvider.cleanCandidateUrl(raw) ?: continue
            val lower = clean.lowercase(Locale.US)
            if (!lower.endsWith(".svg") && !lower.contains(".svg?")) {
                out.add(clean)
            }
        }
        return out.toList()
    }
}
