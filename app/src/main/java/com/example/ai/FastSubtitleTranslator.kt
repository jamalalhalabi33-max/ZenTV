package com.example.ai

import android.util.LruCache
import com.example.player.FastDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Extremely lightweight (<1 MB RAM, 0 KB model bloat), free, zero-delay real-time subtitle translation engine
 * for Movies & Shows:
 * - Translates using kept-alive HTTP/2 Google Translate free endpoints (no API key required)
 * - Bounded in-memory LruCache(800) keyed by (targetLang, normalizedCueText) for 0ms hits on repeated/seeked cues
 * - Dual-lane pipeline: translates urgent current+upcoming cues immediately (<100ms), then prefetches lookahead micro-batches
 * - Preserves exact cue start/end timings and falls back seamlessly per cue if any batch marker shifts
 */
object FastSubtitleTranslator {
    private const val PRIMARY_ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    private const val FALLBACK_ENDPOINT = "https://clients5.google.com/translate_a/t"
    private const val BATCH_MAX_CUES = 10
    private const val BATCH_MAX_CHARS = 850
    private const val MAX_CONCURRENT_REQUESTS = 4

    private val MARKER_REGEX = Regex("""\[\[\s*ZT\s*(\d+)\s*\]\]""", RegexOption.IGNORE_CASE)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(FastDns)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val translationCache = LruCache<String, String>(800)
    private val requestSemaphore = Semaphore(MAX_CONCURRENT_REQUESTS)

    fun clearCache() {
        translationCache.evictAll()
    }

    private fun cacheKey(targetLanguage: SubtitleLanguage, rawText: String): String =
        "${targetLanguage.isoCode}|$rawText"

    fun getCachedLine(rawText: String, targetLanguage: SubtitleLanguage): String? {
        val clean = rawText.trim()
        if (clean.isEmpty()) return null
        return translationCache.get(cacheKey(targetLanguage, clean))
    }

    fun putCachedLine(rawText: String, targetLanguage: SubtitleLanguage, translated: String) {
        val cleanOrig = rawText.trim()
        val cleanTrans = translated.trim()
        if (cleanOrig.isNotEmpty() && cleanTrans.isNotEmpty()) {
            translationCache.put(cacheKey(targetLanguage, cleanOrig), cleanTrans)
        }
    }

    /**
     * Applies all already-cached translations synchronously to [cues] so zero-delay lines
     * show instantaneously without waiting for network I/O.
     */
    fun applyCachedOnly(
        cues: List<TimedSubtitleCue>,
        targetLanguage: SubtitleLanguage
    ): List<TimedSubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        return cues.map { cue ->
            val cached = getCachedLine(cue.text, targetLanguage)
            if (cached != null) cue.copy(text = cached) else cue
        }
    }

    /**
     * Translates a small list of subtitle lines (e.g. current + fast consecutive upcoming cues)
     * in a single micro-batch with strict marker mapping and automatic single-line fallback.
     */
    suspend fun translateBatch(
        texts: List<String>,
        targetLanguage: SubtitleLanguage,
        endpointOverride: String? = null
    ): Map<String, String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyMap()

        val result = LinkedHashMap<String, String>(texts.size)
        val uncachedDistinct = ArrayList<String>(texts.size)
        val seen = HashSet<String>(texts.size)

        for (raw in texts) {
            val clean = raw.trim()
            if (clean.isEmpty() || !seen.add(clean)) continue
            val cached = getCachedLine(clean, targetLanguage)
            if (cached != null) {
                result[clean] = cached
            } else {
                uncachedDistinct.add(clean)
            }
        }

        if (uncachedDistinct.isEmpty()) return@withContext result

        // Partition uncached cues into tight micro-batches for low latency & clean delimiter separation
        val chunks = partitionMicroBatches(uncachedDistinct)
        coroutineScope {
            chunks.map { chunk ->
                async(Dispatchers.IO) {
                    val mapped = requestSemaphore.withPermit {
                        translateChunkWithFallback(chunk, targetLanguage, endpointOverride)
                    }
                    synchronized(result) {
                        for ((orig, trans) in mapped) {
                            putCachedLine(orig, targetLanguage, trans)
                            result[orig] = trans
                        }
                    }
                }
            }.awaitAll()
        }
        result
    }

    /**
     * Streams translations in priority order for [cues] starting from [anchorPositionUs]:
     * 1) Urgent window ([anchor - 1 .. anchor + 5]) translates first (~50-100ms) & emits immediately.
     * 2) Forward lookahead micro-batches ([anchor + 6 .. end]) emit progressively while playback runs.
     * 3) Earlier uncached cues ([0 .. anchor - 2]) fill in silently at the end.
     */
    suspend fun streamTranslateFromPosition(
        cues: List<TimedSubtitleCue>,
        anchorPositionUs: Long,
        targetLanguage: SubtitleLanguage,
        endpointOverride: String? = null,
        onBatchReady: suspend () -> Unit
    ) {
        if (cues.isEmpty()) return

        val anchorIdx = findNearestCueIndex(cues, anchorPositionUs)
        val urgentEnd = minOf(cues.lastIndex, anchorIdx + 5)
        val urgentStart = maxOf(0, anchorIdx - 1)

        // Lane 1: Urgent immediate + consecutive upcoming cues
        val urgentTexts = (urgentStart..urgentEnd)
            .map { cues[it].text.trim() }
            .filter { it.isNotEmpty() && getCachedLine(it, targetLanguage) == null }
        if (urgentTexts.isNotEmpty()) {
            translateBatch(urgentTexts, targetLanguage, endpointOverride)
            onBatchReady()
        }

        // Lane 2: Forward lookahead batches ahead of playhead
        if (urgentEnd + 1 <= cues.lastIndex) {
            val forwardDistinct = (urgentEnd + 1..cues.lastIndex)
                .map { cues[it].text.trim() }
                .filter { it.isNotEmpty() && getCachedLine(it, targetLanguage) == null }
                .distinct()
            val forwardBatches = partitionMicroBatches(forwardDistinct)
            for (batch in forwardBatches) {
                translateBatch(batch, targetLanguage, endpointOverride)
                onBatchReady()
            }
        }

        // Lane 3: Earlier cues before playhead (in case user seeks backward)
        if (urgentStart > 0) {
            val backwardDistinct = (0 until urgentStart)
                .map { cues[it].text.trim() }
                .filter { it.isNotEmpty() && getCachedLine(it, targetLanguage) == null }
                .distinct()
            val backwardBatches = partitionMicroBatches(backwardDistinct)
            for (batch in backwardBatches) {
                translateBatch(batch, targetLanguage, endpointOverride)
                onBatchReady()
            }
        }
    }

    internal fun partitionMicroBatches(lines: List<String>): List<List<String>> {
        if (lines.isEmpty()) return emptyList()
        val batches = ArrayList<List<String>>()
        var current = ArrayList<String>(BATCH_MAX_CUES)
        var currentChars = 0

        for (line in lines) {
            if (current.isNotEmpty() &&
                (current.size >= BATCH_MAX_CUES || currentChars + line.length > BATCH_MAX_CHARS)
            ) {
                batches.add(current)
                current = ArrayList(BATCH_MAX_CUES)
                currentChars = 0
            }
            current.add(line)
            currentChars += line.length + 12
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    private suspend fun translateChunkWithFallback(
        chunk: List<String>,
        targetLanguage: SubtitleLanguage,
        endpointOverride: String?
    ): Map<String, String> {
        if (chunk.size == 1) {
            val orig = chunk[0]
            val single = translateSingleText(orig, targetLanguage, endpointOverride)
            return if (!single.isNullOrBlank()) mapOf(orig to single) else emptyMap()
        }

        val joinedPayload = buildString {
            for (i in chunk.indices) {
                if (i > 0) append('\n')
                append("[[ZT").append(i).append("]]\n")
                append(chunk[i])
            }
        }

        val joinedTranslated = translateSingleText(joinedPayload, targetLanguage, endpointOverride)
        val parsed = if (!joinedTranslated.isNullOrBlank()) {
            parseMarkedBatchResponse(joinedTranslated, chunk)
        } else {
            emptyMap()
        }

        if (parsed.size == chunk.size) {
            return parsed
        }

        // Seamless recovery for any item whose marker was altered by upstream engine
        val out = LinkedHashMap<String, String>(chunk.size)
        out.putAll(parsed)
        val missed = chunk.filter { !out.containsKey(it) }
        if (missed.isNotEmpty()) {
            coroutineScope {
                missed.map { orig ->
                    async(Dispatchers.IO) {
                        val single = translateSingleText(orig, targetLanguage, endpointOverride)
                        if (!single.isNullOrBlank()) {
                            synchronized(out) { out[orig] = single }
                        }
                    }
                }.awaitAll()
            }
        }
        return out
    }

    internal fun parseMarkedBatchResponse(
        translatedJoined: String,
        originals: List<String>
    ): Map<String, String> {
        val matches = MARKER_REGEX.findAll(translatedJoined).toList()
        if (matches.isEmpty()) return emptyMap()

        val out = LinkedHashMap<String, String>(originals.size)
        for (i in matches.indices) {
            val idx = matches[i].groupValues[1].toIntOrNull() ?: continue
            if (idx !in originals.indices) continue
            val contentStart = matches[i].range.last + 1
            val contentEnd = if (i + 1 < matches.size) matches[i + 1].range.first else translatedJoined.length
            if (contentStart <= contentEnd) {
                val piece = translatedJoined.substring(contentStart, contentEnd).trim()
                if (piece.isNotEmpty()) {
                    out[originals[idx]] = piece
                }
            }
        }
        return out
    }

    private fun translateSingleText(
        text: String,
        targetLanguage: SubtitleLanguage,
        endpointOverride: String?
    ): String? {
        if (text.isBlank()) return null
        val targetIso = targetLanguage.isoCode
        val primaryUrl = if (!endpointOverride.isNullOrBlank()) {
            endpointOverride
        } else {
            "$PRIMARY_ENDPOINT?client=gtx&sl=auto&tl=$targetIso&dt=t"
        }

        val primaryResult = executePostTranslate(primaryUrl, text)
        if (!primaryResult.isNullOrBlank()) return primaryResult

        if (!endpointOverride.isNullOrBlank()) return null

        val encoded = runCatching { URLEncoder.encode(text, "UTF-8") }.getOrNull() ?: return null
        val fallbackUrl = "$FALLBACK_ENDPOINT?client=dict-chrome-ex&sl=auto&tl=$targetIso&q=$encoded"
        return executeGetFallbackTranslate(fallbackUrl)
    }

    private fun executePostTranslate(url: String, text: String): String? {
        return try {
            val body = FormBody.Builder()
                .add("q", text)
                .build()
            val req = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                )
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty()
                parseTranslateResponsePayload(raw)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun executeGetFallbackTranslate(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                )
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty()
                parseTranslateResponsePayload(raw)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Parses responses from both `translate_a/single` (`[[["trans","orig",...],...]]`)
     * and `clients5.google.com/translate_a/t` (`[["trans"]]` or `["trans"]`).
     */
    internal fun parseTranslateResponsePayload(rawJson: String): String? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val arr = JSONArray(trimmed)
            val first = arr.opt(0)
            when (first) {
                is JSONArray -> {
                    // Check `[[["part", "orig"], ...]]` vs `[["part"]]`
                    val innerFirst = first.opt(0)
                    if (innerFirst is JSONArray) {
                        val sb = StringBuilder()
                        for (i in 0 until first.length()) {
                            val seg = first.optJSONArray(i)?.optString(0, "").orEmpty()
                            sb.append(seg)
                        }
                        sb.toString().trim().takeIf { it.isNotEmpty() }
                    } else {
                        first.optString(0, "").trim().takeIf { it.isNotEmpty() }
                    }
                }
                is String -> first.trim().takeIf { it.isNotEmpty() }
                else -> null
            }
        }.getOrNull()
    }

    private fun findNearestCueIndex(cues: List<TimedSubtitleCue>, posUs: Long): Int {
        var lo = 0
        var hi = cues.lastIndex
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startUs <= posUs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
