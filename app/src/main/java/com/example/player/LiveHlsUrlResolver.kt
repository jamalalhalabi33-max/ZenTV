package com.example.player

import android.net.Uri
import android.util.Log
import com.example.data.network.NetworkClients
import com.example.data.stalker.StalkerPortalClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Resolves Live TV streams into HLS (`.m3u8` / `.m3u` / `hls`) playlists when Full HLS Mode
 * is enabled, and automatically falls back to the original `.ts` URL if HLS is unsupported.
 *
 * Designed to stay 100% compatible with [StalkerHlsProxyManager]:
 * - Never mutates `127.0.0.1` / `localhost` proxy URIs.
 * - Probes HLS candidate variants upstream BEFORE proxy registration or direct player launch.
 * - Never wastes a probe request on an untouched `.ts` fallback URL so single-use tokens stay intact.
 */
object LiveHlsUrlResolver {
    private const val TAG = "LiveHlsUrlResolver"

    data class ResolvedLiveTarget(
        val url: String,
        val isHls: Boolean,
        val usedFallbackTs: Boolean,
        val originalUrl: String
    )

    private enum class UrlShape {
        EXPLICIT_PARAM,
        TS_SUFFIX,
        HLS_ALREADY,
        EXTENSIONLESS
    }

    private data class StrategyKey(
        val hostPort: String,
        val shape: UrlShape
    )

    private sealed class HlsStrategy {
        data class ReplaceParam(val paramKeyLower: String, val value: String) : HlsStrategy()
        data class AppendParam(val paramKey: String, val value: String) : HlsStrategy()
        data class PathExtension(val ext: String) : HlsStrategy()
        data object KeepOriginal : HlsStrategy()
    }

    private data class CandidateEntry(
        val url: String,
        val strategy: HlsStrategy
    )

    private data class CachedStrategy(
        val strategy: HlsStrategy,
        val savedAtMs: Long
    )

    private const val CACHE_TTL_MS = 15 * 60_000L
    private const val MAX_CACHE_ENTRIES = 128
    private const val PROBE_CONNECT_TIMEOUT_MS = 1_800L
    private const val PROBE_READ_TIMEOUT_MS = 2_000L
    private const val TOTAL_PROBE_BUDGET_MS = 3_200L
    private const val PROBE_BATCH_SIZE = 4
    private const val MAX_PROBE_CANDIDATES = 30
    private const val MAX_READ_BYTES = 2_048

    private val strategyCache = ConcurrentHashMap<StrategyKey, CachedStrategy>()

    @Volatile
    private var testProbeOverride: ((url: String, headers: Map<String, String>) -> Boolean)? = null

    internal fun setProbeOverrideForTest(
        probe: ((url: String, headers: Map<String, String>) -> Boolean)?
    ) {
        testProbeOverride = probe
        strategyCache.clear()
    }

    internal fun clearStrategyCacheForTest() {
        strategyCache.clear()
    }

    private val probeHttpClient: OkHttpClient
        get() = NetworkClients.liveProbeClient

    private val blockingProbePool by lazy {
        Executors.newFixedThreadPool(PROBE_BATCH_SIZE) { r ->
            Thread(r, "ZenHlsProbeWorker").apply { isDaemon = true }
        }
    }

    // Core parameter keys explicitly requested + additional IPTV server variants
    private val FORMAT_PARAM_KEYS_ORDERED = listOf(
        "extension",
        "output",
        "format",
        "type",
        "container",
        "stream_type",
        "streamtype",
        "mode",
        "protocol",
        "codec",
        "mux",
        "muxer",
        "playlist",
        "profile",
        "fmt",
        "ext"
    )

    private val FORMAT_PARAM_KEY_SET = FORMAT_PARAM_KEYS_ORDERED.toHashSet()

    private val REPLACEABLE_NON_HLS_VALUES = setOf(
        "ts", "mpegts", "mpeg_ts", "m2ts", "mpeg", "mpg", "flv", "mp4", "mkv", "avi",
        "raw", "stream", "live", "default", "auto", "bin", "octet"
    )

    private val HLS_PARAM_VALUES = setOf("m3u8", "m3u", "hls", "mpegurl")

    private val TS_PATH_SUFFIX_REGEX =
        Regex("""^(.*)\.(ts|mpegts|m2ts|mpeg|flv)$""", RegexOption.IGNORE_CASE)

    private val HLS_PATH_SUFFIX_REGEX =
        Regex("""^.*\.(m3u8|m3u)$""", RegexOption.IGNORE_CASE)

    private val SYNC_PARAM_TS_REGEX = Regex(
        """([?&])(extension|output|format|type|container|stream_type|streamtype|mode|protocol|codec|mux|muxer|playlist|fmt|ext)=(ts|mpegts|mpeg_ts|m2ts|mpeg|flv)(?=&|$|#)""",
        RegexOption.IGNORE_CASE
    )
    private val SYNC_TS_PATH_REGEX =
        Regex("""^([^?#]+)\.(ts|mpegts|m2ts)(\?.*|#.*)?$""", RegexOption.IGNORE_CASE)

    /**
     * Synchronous best-effort rewrite used in intent construction and compatibility helpers
     * when callers cannot suspend. Preserves local proxy URIs and VOD URLs untouched.
     */
    fun rewriteUrlImmediate(url: String, isVod: Boolean, forceM3u8: Boolean): String {
        if (isVod || !forceM3u8) return url
        val clean = url.trim()
        if (clean.isEmpty() || !isHttpOrHttps(clean)) return url
        if (isLocalProxyUrl(clean)) return url

        var updated = SYNC_PARAM_TS_REGEX.replace(clean) { match ->
            val key = match.groupValues[2]
            val targetVal = if (key.equals("type", ignoreCase = true) ||
                key.equals("mode", ignoreCase = true) ||
                key.equals("protocol", ignoreCase = true) ||
                key.equals("codec", ignoreCase = true) ||
                key.equals("mux", ignoreCase = true) ||
                key.equals("muxer", ignoreCase = true)
            ) {
                "hls"
            } else {
                "m3u8"
            }
            "${match.groupValues[1]}$key=$targetVal"
        }
        updated = SYNC_TS_PATH_REGEX.replace(updated) { match ->
            "${match.groupValues[1]}.m3u8${match.groupValues[3]}"
        }
        return updated
    }

    fun isLocalProxyUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        if (StalkerHlsProxyManager.isLocalProxyUri(uri)) return true
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host == "127.0.0.1" || host == "localhost"
    }

    fun isProbablyHlsUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val noFrag = raw.substringBefore('#')
        val pathPart = noFrag.substringBefore('?')
        if (HLS_PATH_SUFFIX_REGEX.matches(pathPart)) return true
        val query = noFrag.substringAfter('?', "")
        if (query.isEmpty()) return false
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).lowercase(Locale.US)
            val v = pair.substring(eq + 1).lowercase(Locale.US)
            if (k in FORMAT_PARAM_KEY_SET && v in HLS_PARAM_VALUES) {
                return true
            }
        }
        return false
    }

    /**
     * Generates ordered unique HLS candidate URLs for a Live TV stream URL.
     *
     * Rules:
     * 1. Replaces parameter values in-place when those format parameters already exist in the link.
     * 2. Converts `.ts`/`.mpegts`/`.m2ts`/`.mpeg`/`.flv` path extensions to `.m3u8` / `.m3u`.
     * 3. For extensionless links or links omitting format parameters, appends HLS path/query
     *    variants including `extension`, `output`, `format`, `type`, `container`, `stream_type`,
     *    `mode`, `protocol`, `codec`, `mux`, `playlist`, etc.
     */
    fun buildHlsCandidateUrls(rawUrl: String): List<String> {
        return buildCandidateEntries(rawUrl).map { it.url }
    }

    private fun buildCandidateEntries(rawUrl: String): List<CandidateEntry> {
        val clean = rawUrl.trim()
        if (clean.isEmpty() || !isHttpOrHttps(clean) || isLocalProxyUrl(clean)) {
            return emptyList()
        }

        val parts = splitUrl(clean)
        val queryPairs = parseQueryPairs(parts.query)
        val existingFormatParams = queryPairs.filter { it.first.lowercase(Locale.US) in FORMAT_PARAM_KEY_SET }
        val tsPathMatch = TS_PATH_SUFFIX_REGEX.matchEntire(parts.path)
        val alreadyHlsPath = HLS_PATH_SUFFIX_REGEX.matches(parts.path)

        val seen = LinkedHashSet<String>(32)
        val result = ArrayList<CandidateEntry>(32)

        fun addCandidate(url: String, strategy: HlsStrategy) {
            if (seen.add(url)) {
                result.add(CandidateEntry(url, strategy))
            }
        }

        if (alreadyHlsPath || existingFormatParams.any { it.second.lowercase(Locale.US) in HLS_PARAM_VALUES }) {
            addCandidate(clean, HlsStrategy.KeepOriginal)
        }

        // Priority 1: Replace existing format query parameter values in-place ONLY where present
        if (existingFormatParams.isNotEmpty()) {
            // Put keys currently holding non-HLS container values (e.g. ts/mpegts) before others (e.g. type=m3u_plus)
            val orderedExistingKeys = existingFormatParams
                .sortedBy { (_, value) ->
                    val lowerVal = value.lowercase(Locale.US)
                    when {
                        lowerVal in REPLACEABLE_NON_HLS_VALUES -> 0
                        lowerVal in HLS_PARAM_VALUES -> 2
                        else -> 1
                    }
                }
                .map { it.first.lowercase(Locale.US) }
                .distinct()

            for (keyLower in orderedExistingKeys) {
                for (targetVal in preferredValuesForKey(keyLower)) {
                    val replacedQuery = replaceQueryParam(queryPairs, keyLower, targetVal)
                    val rebuilt = parts.rebuild(queryOverride = replacedQuery)
                    addCandidate(rebuilt, HlsStrategy.ReplaceParam(keyLower, targetVal))
                }
            }
        }

        // Priority 2: Replace `.ts` / `.mpegts` / etc. path suffix with `.m3u8` / `.m3u`
        if (tsPathMatch != null) {
            val basePath = tsPathMatch.groupValues[1]
            addCandidate(parts.rebuild(pathOverride = "$basePath.m3u8"), HlsStrategy.PathExtension(".m3u8"))
            addCandidate(parts.rebuild(pathOverride = "$basePath.m3u"), HlsStrategy.PathExtension(".m3u"))
        }

        // Priority 3: Extensionless path -> append `.m3u8` and `.m3u` when safe
        val lastSeg = parts.path.substringAfterLast('/', "")
        val hasAnyFileExt = lastSeg.contains('.')
        if (!alreadyHlsPath && tsPathMatch == null && parts.path.isNotEmpty() && !parts.path.endsWith('/') && !hasAnyFileExt) {
            addCandidate(parts.rebuild(pathOverride = "${parts.path}.m3u8"), HlsStrategy.PathExtension(".m3u8"))
            addCandidate(parts.rebuild(pathOverride = "${parts.path}.m3u"), HlsStrategy.PathExtension(".m3u"))
        }

        // Priority 4: Parameters omitted or additional server-supported parameters
        for ((k, v) in fullAppendParamPairs()) {
            val hasKeyAlready = existingFormatParams.any { it.first.equals(k, ignoreCase = true) }
            if (!hasKeyAlready) {
                val nextQuery = appendOrSetQueryParam(queryPairs, k, v)
                addCandidate(parts.rebuild(queryOverride = nextQuery), HlsStrategy.AppendParam(k, v))
            }
        }

        return result
    }

    /**
     * Probes HLS variants asynchronously when [fullHlsEnabled] is true, returning the first
     * working `#EXTM3U` stream URL or automatically falling back to [originalUrl] (`.ts`).
     */
    suspend fun resolveWithTsFallback(
        originalUrl: String,
        headers: Map<String, String> = emptyMap(),
        fullHlsEnabled: Boolean,
        totalBudgetMs: Long = TOTAL_PROBE_BUDGET_MS
    ): ResolvedLiveTarget {
        val clean = originalUrl.trim()
        if (!fullHlsEnabled || clean.isEmpty() || !isHttpOrHttps(clean) || isLocalProxyUrl(clean) || totalBudgetMs <= 0L) {
            return ResolvedLiveTarget(
                url = clean,
                isHls = isProbablyHlsUrl(clean),
                usedFallbackTs = false,
                originalUrl = clean
            )
        }

        val candidates = buildCandidateEntries(clean)
        if (candidates.isEmpty()) {
            return ResolvedLiveTarget(
                url = clean,
                isHls = isProbablyHlsUrl(clean),
                usedFallbackTs = false,
                originalUrl = clean
            )
        }

        val startMs = System.currentTimeMillis()
        val strategyKey = buildStrategyKey(clean)
        val cached = strategyKey?.let { key ->
            strategyCache[key]?.takeIf { startMs - it.savedAtMs < CACHE_TTL_MS }
        }

        // Fast-path: check cached winning strategy for this host + URL shape first (single request)
        if (cached != null) {
            val quickEntry = applyStrategy(clean, cached.strategy)
            if (quickEntry != null) {
                val quickActiveCalls = ConcurrentHashMap.newKeySet<Call>()
                val quickCancelled = AtomicBoolean(false)
                val quickBudget = minOf(PROBE_READ_TIMEOUT_MS + 400L, totalBudgetMs)
                val ok = try {
                    withTimeoutOrNull(quickBudget) {
                        coroutineScope {
                            val d = async(Dispatchers.IO) {
                                probeSingleCandidate(quickEntry, headers, quickActiveCalls, quickCancelled)
                            }
                            d.await()
                        }
                    } == true
                } finally {
                    quickCancelled.set(true)
                    quickActiveCalls.forEach { call -> runCatching { call.cancel() } }
                }
                if (ok) {
                    return ResolvedLiveTarget(
                        url = quickEntry.url,
                        isHls = true,
                        usedFallbackTs = false,
                        originalUrl = clean
                    )
                } else {
                    strategyCache.remove(strategyKey, cached)
                }
            }
        }

        val remainingBudget = totalBudgetMs - (System.currentTimeMillis() - startMs)
        if (remainingBudget <= 80L) {
            return ResolvedLiveTarget(
                url = clean,
                isHls = isProbablyHlsUrl(clean),
                usedFallbackTs = !isProbablyHlsUrl(clean),
                originalUrl = clean
            )
        }

        // Filter out already-tested quick strategy if it failed, and cap total probes
        val toProbe = candidates
            .filter { cached == null || it.strategy != cached.strategy }
            .take(MAX_PROBE_CANDIDATES)

        val winner = withTimeoutOrNull(remainingBudget) {
            probeCandidatesInBatches(toProbe, headers)
        }

        if (winner != null) {
            if (strategyKey != null) {
                if (strategyCache.size >= MAX_CACHE_ENTRIES) {
                    strategyCache.clear()
                }
                strategyCache[strategyKey] = CachedStrategy(winner.strategy, System.currentTimeMillis())
            }
            return ResolvedLiveTarget(
                url = winner.url,
                isHls = true,
                usedFallbackTs = false,
                originalUrl = clean
            )
        }

        // Automatic fallback to original (.ts) URL when no HLS manifest endpoint responded
        Log.d(TAG, "No HLS variant verified for ${Uri.parse(clean).host}; falling back to original stream.")
        return ResolvedLiveTarget(
            url = clean,
            isHls = isProbablyHlsUrl(clean),
            usedFallbackTs = !isProbablyHlsUrl(clean),
            originalUrl = clean
        )
    }

    /**
     * Blocking variant for proxy worker threads to avoid creating coroutine `runBlocking` event loops.
     */
    fun resolveWithTsFallbackBlocking(
        originalUrl: String,
        headers: Map<String, String> = emptyMap(),
        fullHlsEnabled: Boolean,
        totalBudgetMs: Long = TOTAL_PROBE_BUDGET_MS
    ): ResolvedLiveTarget {
        val clean = originalUrl.trim()
        if (!fullHlsEnabled || clean.isEmpty() || !isHttpOrHttps(clean) || isLocalProxyUrl(clean)) {
            return ResolvedLiveTarget(
                url = clean,
                isHls = isProbablyHlsUrl(clean),
                usedFallbackTs = false,
                originalUrl = clean
            )
        }

        val candidates = buildCandidateEntries(clean)
        if (candidates.isEmpty()) {
            return ResolvedLiveTarget(
                url = clean,
                isHls = isProbablyHlsUrl(clean),
                usedFallbackTs = false,
                originalUrl = clean
            )
        }

        val strategyKey = buildStrategyKey(clean)
        val cached = strategyKey?.let { key ->
            strategyCache[key]?.takeIf { System.currentTimeMillis() - it.savedAtMs < CACHE_TTL_MS }
        }

        if (cached != null) {
            val quickEntry = applyStrategy(clean, cached.strategy)
            if (quickEntry != null) {
                val ok = probeSingleCandidate(quickEntry, headers)
                if (ok) {
                    return ResolvedLiveTarget(
                        url = quickEntry.url,
                        isHls = true,
                        usedFallbackTs = false,
                        originalUrl = clean
                    )
                } else {
                    strategyCache.remove(strategyKey, cached)
                }
            }
        }

        val toProbe = candidates
            .filter { cached == null || it.strategy != cached.strategy }
            .take(MAX_PROBE_CANDIDATES)

        val deadlineMs = System.currentTimeMillis() + totalBudgetMs.coerceAtLeast(100L)
        val cancelled = AtomicBoolean(false)
        val activeCalls = ConcurrentHashMap.newKeySet<Call>()
        var winner: CandidateEntry? = null
        try {
            for (chunk in toProbe.chunked(PROBE_BATCH_SIZE)) {
                val remainingMs = deadlineMs - System.currentTimeMillis()
                if (remainingMs <= 0L || cancelled.get()) break
                val futures = chunk.map { entry ->
                    blockingProbePool.submit(Callable {
                        if (cancelled.get()) false else probeSingleCandidate(entry, headers, activeCalls, cancelled)
                    })
                }
                for (i in chunk.indices) {
                    val left = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
                    val matched = runCatching {
                        futures[i].get(left, TimeUnit.MILLISECONDS)
                    }.getOrDefault(false)
                    if (matched) {
                        cancelled.set(true)
                        winner = chunk[i]
                        for (j in i + 1 until futures.size) {
                            futures[j].cancel(true)
                        }
                        break
                    }
                }
                if (winner != null) break
            }
        } finally {
            cancelled.set(true)
            activeCalls.forEach { call -> runCatching { call.cancel() } }
        }

        if (winner != null) {
            if (strategyKey != null) {
                if (strategyCache.size >= MAX_CACHE_ENTRIES) {
                    strategyCache.clear()
                }
                strategyCache[strategyKey] = CachedStrategy(winner.strategy, System.currentTimeMillis())
            }
            return ResolvedLiveTarget(
                url = winner.url,
                isHls = true,
                usedFallbackTs = false,
                originalUrl = clean
            )
        }

        return ResolvedLiveTarget(
            url = clean,
            isHls = isProbablyHlsUrl(clean),
            usedFallbackTs = !isProbablyHlsUrl(clean),
            originalUrl = clean
        )
    }

    /**
     * Marks a previously cached host strategy invalid if ExoPlayer later rejects the HLS stream.
     */
    fun invalidateCachedStrategyForUrl(url: String?) {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty()) return
        val uri = runCatching { URI(clean) }.getOrNull() ?: return
        val hostPort = buildHostPort(uri) ?: return
        strategyCache.keys.removeAll { it.hostPort == hostPort }
    }

    private suspend fun probeCandidatesInBatches(
        entries: List<CandidateEntry>,
        headers: Map<String, String>
    ): CandidateEntry? {
        if (entries.isEmpty()) return null
        val cancelled = AtomicBoolean(false)
        val activeCalls = ConcurrentHashMap.newKeySet<Call>()
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion {
            cancelled.set(true)
            activeCalls.forEach { call -> runCatching { call.cancel() } }
        }
        try {
            for (chunk in entries.chunked(PROBE_BATCH_SIZE)) {
                if (cancelled.get()) break
                val results = coroutineScope {
                    chunk.map { entry ->
                        async(Dispatchers.IO) {
                            if (cancelled.get()) {
                                false
                            } else {
                                probeSingleCandidate(entry, headers, activeCalls, cancelled)
                            }
                        }
                    }.awaitAll()
                }
                val hitIdx = results.indexOfFirst { it }
                if (hitIdx >= 0) {
                    cancelled.set(true)
                    activeCalls.forEach { call -> runCatching { call.cancel() } }
                    return chunk[hitIdx]
                }
            }
            return null
        } finally {
            cancelled.set(true)
            activeCalls.forEach { call -> runCatching { call.cancel() } }
            cancelHook?.dispose()
        }
    }

    private fun probeSingleCandidate(
        entry: CandidateEntry,
        headers: Map<String, String>,
        activeCalls: MutableSet<Call>? = null,
        cancelledFlag: AtomicBoolean? = null
    ): Boolean {
        if (cancelledFlag?.get() == true) return false
        val override = testProbeOverride
        if (override != null) {
            return override(entry.url, headers)
        }
        return executeHlsManifestProbe(entry.url, headers, activeCalls, cancelledFlag)
    }

    private fun executeHlsManifestProbe(
        candidateUrl: String,
        headers: Map<String, String>,
        activeCalls: MutableSet<Call>? = null,
        cancelledFlag: AtomicBoolean? = null
    ): Boolean {
        var current = candidateUrl
        val startOrigin = runCatching { URI(candidateUrl) }.getOrNull()
        val startHost = startOrigin?.host?.lowercase(Locale.US)
        try {
            for (hop in 0 until 4) {
                if (cancelledFlag?.get() == true) return false
                val parsed = runCatching { URI(current) }.getOrNull() ?: return false
                val reqBuilder = Request.Builder()
                    .url(current)
                    .get()
                    .header("Accept-Encoding", "identity")
                    .header("Accept", "application/vnd.apple.mpegurl, application/x-mpegURL, */*")
                val sameHost = startHost == null || parsed.host?.lowercase(Locale.US) == startHost
                var hasUserAgent = false
                for ((k, v) in headers) {
                    val cleanKey = k.trim()
                    val cleanVal = v.trim()
                    if (cleanKey.isEmpty() || cleanVal.isEmpty()) continue
                    if (cleanKey.equals("Host", ignoreCase = true) ||
                        cleanKey.equals("Accept-Encoding", ignoreCase = true) ||
                        cleanKey.equals("Connection", ignoreCase = true)
                    ) {
                        continue
                    }
                    if (!sameHost && (cleanKey.equals("Authorization", ignoreCase = true) ||
                            cleanKey.equals("Cookie", ignoreCase = true) ||
                            cleanKey.equals("Referer", ignoreCase = true) ||
                            cleanKey.equals("Origin", ignoreCase = true) ||
                            cleanKey.equals("X-User-Agent", ignoreCase = true))
                    ) {
                        continue
                    }
                    if (cleanKey.equals("User-Agent", ignoreCase = true)) {
                        hasUserAgent = true
                    }
                    reqBuilder.header(cleanKey, cleanVal)
                }
                if (!hasUserAgent) {
                    reqBuilder.header("User-Agent", "Lavf/58.76.100")
                }

                val call = probeHttpClient.newCall(reqBuilder.build())
                activeCalls?.add(call)
                if (cancelledFlag?.get() == true) {
                    call.cancel()
                    activeCalls?.remove(call)
                    return false
                }
                try {
                    call.execute().use { resp ->
                        if (resp.isRedirect) {
                            val loc = resp.header("Location")?.trim()
                            if (loc.isNullOrBlank()) return false
                            current = runCatching { parsed.resolve(loc).toString() }.getOrDefault(loc)
                            return@use
                        }
                        return inspectHlsResponse(resp)
                    }
                } finally {
                    activeCalls?.remove(call)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return false
        }
        return false
    }

    private fun inspectHlsResponse(resp: Response): Boolean {
        if (!resp.isSuccessful) return false
        val body = resp.body ?: return false
        val contentType = resp.header("Content-Type")?.lowercase(Locale.US).orEmpty()
        if (contentType.contains("video/mp2t") || contentType.contains("text/html")) {
            return false
        }
        val stream = body.byteStream()
        val buf = ByteArray(MAX_READ_BYTES)
        var total = 0
        while (total < buf.size) {
            val n = stream.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
            // Early exit once we've read enough to spot either raw TS or #EXTM3U
            if (total >= 64) {
                val quickCheck = looksLikeValidM3u8Prefix(buf, total)
                if (quickCheck != null) return quickCheck
            }
        }
        if (total <= 0) return false
        return looksLikeValidM3u8Prefix(buf, total) ?: false
    }

    private fun looksLikeValidM3u8Prefix(buf: ByteArray, len: Int): Boolean? {
        // Raw MPEG-TS starts with sync byte 0x47 (71) cleanly separated by 188 bytes
        if (buf[0].toInt() and 0xFF == 0x47) {
            if (len < 189 || (buf[188].toInt() and 0xFF == 0x47)) {
                return false
            }
        }
        val text = String(buf, 0, len, Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (text.isEmpty()) return false
        if (text.startsWith("#EXTM3U", ignoreCase = true)) {
            return true
        }
        if (text.contains("#EXT-X-STREAM-INF", ignoreCase = true) ||
            text.contains("#EXT-X-TARGETDURATION", ignoreCase = true) ||
            text.contains("#EXTINF:", ignoreCase = true)
        ) {
            return true
        }
        if (text.startsWith("<html", ignoreCase = true) ||
            text.startsWith("<!doctype", ignoreCase = true) ||
            text.startsWith("{")
        ) {
            return false
        }
        return null
    }

    private fun preferredValuesForKey(keyLower: String): List<String> = when (keyLower) {
        "type", "mode", "protocol", "codec", "mux", "muxer", "profile" -> listOf("hls", "m3u8", "m3u")
        else -> listOf("m3u8", "hls", "m3u")
    }

    private fun primaryAppendParamPairs(): List<Pair<String, String>> = listOf(
        "extension" to "m3u8",
        "output" to "m3u8",
        "format" to "m3u8",
        "type" to "hls",
        "container" to "m3u8"
    )

    private fun fullAppendParamPairs(): List<Pair<String, String>> = listOf(
        "extension" to "m3u8",
        "extension" to "m3u",
        "extension" to "hls",
        "output" to "m3u8",
        "output" to "hls",
        "output" to "m3u",
        "format" to "m3u8",
        "format" to "hls",
        "type" to "hls",
        "container" to "m3u8",
        "container" to "hls",
        "format" to "m3u",
        "type" to "m3u8",
        "type" to "m3u",
        "container" to "m3u",
        "stream_type" to "hls",
        "stream_type" to "m3u8",
        "streamtype" to "hls",
        "mode" to "hls",
        "protocol" to "hls",
        "codec" to "hls",
        "mux" to "hls",
        "muxer" to "hls",
        "playlist" to "m3u8",
        "playlist" to "m3u",
        "fmt" to "m3u8",
        "ext" to "m3u8"
    )

    private fun applyStrategy(originalUrl: String, strategy: HlsStrategy): CandidateEntry? {
        val parts = splitUrl(originalUrl)
        val queryPairs = parseQueryPairs(parts.query)
        val candidateUrl = when (strategy) {
            is HlsStrategy.KeepOriginal -> originalUrl
            is HlsStrategy.ReplaceParam -> {
                if (queryPairs.none { it.first.equals(strategy.paramKeyLower, ignoreCase = true) }) {
                    return null
                }
                parts.rebuild(queryOverride = replaceQueryParam(queryPairs, strategy.paramKeyLower, strategy.value))
            }
            is HlsStrategy.AppendParam -> {
                parts.rebuild(queryOverride = appendOrSetQueryParam(queryPairs, strategy.paramKey, strategy.value))
            }
            is HlsStrategy.PathExtension -> {
                val tsMatch = TS_PATH_SUFFIX_REGEX.matchEntire(parts.path)
                when {
                    tsMatch != null -> parts.rebuild(pathOverride = "${tsMatch.groupValues[1]}${strategy.ext}")
                    !HLS_PATH_SUFFIX_REGEX.matches(parts.path) &&
                        parts.path.isNotEmpty() &&
                        !parts.path.endsWith('/') -> parts.rebuild(pathOverride = "${parts.path}${strategy.ext}")
                    else -> return null
                }
            }
        }
        return CandidateEntry(candidateUrl, strategy)
    }

    private fun buildStrategyKey(url: String): StrategyKey? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val hostPort = buildHostPort(uri) ?: return null
        val parts = splitUrl(url)
        val queryPairs = parseQueryPairs(parts.query)
        val shape = when {
            HLS_PATH_SUFFIX_REGEX.matches(parts.path) -> UrlShape.HLS_ALREADY
            queryPairs.any { it.first.lowercase(Locale.US) in FORMAT_PARAM_KEY_SET } -> UrlShape.EXPLICIT_PARAM
            TS_PATH_SUFFIX_REGEX.matches(parts.path) -> UrlShape.TS_SUFFIX
            else -> UrlShape.EXTENSIONLESS
        }
        return StrategyKey(hostPort, shape)
    }

    private fun buildHostPort(uri: URI): String? {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        val port = uri.port
        return "$scheme://$host:${if (port > 0) port else -1}"
    }

    private fun isHttpOrHttps(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    private data class UrlParts(
        val prefixAndPath: String,
        val baseBeforePath: String,
        val path: String,
        val query: String?,
        val fragment: String?
    ) {
        fun rebuild(pathOverride: String = path, queryOverride: String? = query): String {
            val sb = StringBuilder(baseBeforePath.length + pathOverride.length + (queryOverride?.length ?: 0) + 16)
            sb.append(baseBeforePath).append(pathOverride)
            if (!queryOverride.isNullOrEmpty()) {
                sb.append('?').append(queryOverride)
            }
            if (fragment != null) {
                sb.append('#').append(fragment)
            }
            return sb.toString()
        }
    }

    private fun splitUrl(url: String): UrlParts {
        val hashIdx = url.indexOf('#')
        val withoutFrag = if (hashIdx >= 0) url.substring(0, hashIdx) else url
        val fragment = if (hashIdx >= 0) url.substring(hashIdx + 1) else null

        val qIdx = withoutFrag.indexOf('?')
        val prefixAndPath = if (qIdx >= 0) withoutFrag.substring(0, qIdx) else withoutFrag
        val query = if (qIdx >= 0) withoutFrag.substring(qIdx + 1) else null

        val schemeIdx = prefixAndPath.indexOf("://")
        val pathStart = if (schemeIdx >= 0) {
            prefixAndPath.indexOf('/', schemeIdx + 3)
        } else {
            prefixAndPath.indexOf('/')
        }
        val baseBeforePath = if (pathStart >= 0) prefixAndPath.substring(0, pathStart) else prefixAndPath
        val path = if (pathStart >= 0) prefixAndPath.substring(pathStart) else ""

        return UrlParts(prefixAndPath, baseBeforePath, path, query, fragment)
    }

    private fun parseQueryPairs(query: String?): List<Pair<String, String>> {
        if (query.isNullOrEmpty()) return emptyList()
        val pairs = ArrayList<Pair<String, String>>(6)
        for (segment in query.split('&')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            if (eq >= 0) {
                pairs.add(segment.substring(0, eq) to segment.substring(eq + 1))
            } else {
                pairs.add(segment to "")
            }
        }
        return pairs
    }

    private fun replaceQueryParam(
        pairs: List<Pair<String, String>>,
        keyLower: String,
        newValue: String
    ): String {
        var replaced = false
        val out = pairs.map { (k, v) ->
            if (!replaced && k.equals(keyLower, ignoreCase = true)) {
                replaced = true
                k to newValue
            } else {
                k to v
            }
        }
        return out.joinToString("&") { (k, v) -> if (v.isEmpty() && !k.equals(keyLower, ignoreCase = true)) k else "$k=$v" }
    }

    private fun appendOrSetQueryParam(
        pairs: List<Pair<String, String>>,
        key: String,
        value: String
    ): String {
        var replaced = false
        val mapped = pairs.map { (k, v) ->
            if (k.equals(key, ignoreCase = true)) {
                replaced = true
                k to value
            } else {
                k to v
            }
        }.toMutableList()
        if (!replaced) {
            mapped.add(key to value)
        }
        return mapped.joinToString("&") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
    }
}
