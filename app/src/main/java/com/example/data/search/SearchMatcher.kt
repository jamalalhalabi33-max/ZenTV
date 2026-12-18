package com.example.data.search

import com.stalkerhek.tv.engine.RustEngineBridge
import java.text.Normalizer
import kotlin.math.abs

/**
 * High-speed fuzzy, substring, case- and letter-variant-insensitive search engine.
 *
 * Supported guarantees:
 * - Case-insensitive across Latin, Turkish (`I/ı`, `İ/i`, `ş`, `ç`, `ğ`, `ü`, `ö`), Arabic diacritics
 *   and letter forms (`أ/إ/آ/ٱ -> ا`, `ى/ی -> ي`, `ة -> ه`, `ؤ -> و`, `ئ -> ي`, `ک -> ك`),
 *   and decomposed Unicode accents (`é -> e`, `ñ -> n`, `ß -> ss`, `ø -> o`, `ł -> l`, `æ -> ae`, `œ -> oe`).
 * - Arbitrary mid-word substring match (`"yzw"` finds `"xyzw abcd"`).
 * - Multi-token + per-token Damerau-Levenshtein typo tolerance (`"xyzw abco"` & `"hyzw"` find `"xyzw abcd"`).
 * - Adjacent transposition tolerance (`"beni"` finds `"bein"`).
 * - Sound 64-bit character-set pre-filter with zero false negatives for multi-100k channel scans.
 */
object SearchMatcher {

    data class QueryToken(
        val text: String,
        val maxDist: Int,
        val mask: Long,
        val minRequiredBits: Int
    )

    class PreparedQuery internal constructor(
        val rawQuery: String,
        val normQuery: String,
        val compactQuery: String,
        val tokens: List<QueryToken>
    ) {
        fun matches(target: String?): Boolean = score(target) > 0

        fun score(target: String?): Int {
            if (target.isNullOrEmpty()) return 0
            if (RustEngineBridge.isFullRustBackendActive) {
                RustEngineBridge.safeSearchScore(rawQuery, target)?.let { return it }
            }

            val normBuf = normScratch.get()!!
            normBuf.setLength(0)
            val mask = normalizeInto(target, normBuf)
            val normLen = normBuf.length
            if (normLen == 0) return 0

            // Zero-allocation fast exact / prefix / literal substring match (covers "yzw" in "xyzw abcd")
            val qLen = normQuery.length
            if (normLen == qLen && sbRegionMatches(normBuf, 0, normQuery)) return 1000
            if (normLen > qLen && sbRegionMatches(normBuf, 0, normQuery)) return 950
            val subIdx = sbIndexOf(normBuf, normQuery)
            if (subIdx >= 0) {
                return if (subIdx == 0 || normBuf[subIdx - 1] == ' ') 900 else 840
            }

            // Sound O(1) bitmask pre-filter BEFORE any String or token allocations:
            // rejects 95%+ of non-matching rows in nanoseconds with zero GC pressure.
            for (i in tokens.indices) {
                val qt = tokens[i]
                if (java.lang.Long.bitCount(mask and qt.mask) < qt.minRequiredBits) {
                    return 0
                }
            }

            // Zero-allocation space-collapsed compact substring check
            val compactBuf = buildCompactInto(normBuf)
            if (sbIndexOf(compactBuf, compactQuery) >= 0) {
                return 780
            }

            val normTarget = normBuf.toString()
            val compactTarget = compactBuf.toString()
            return scorePreNormalizedTail(normTarget, compactTarget)
        }

        /**
         * Ultra-fast scorer when [normTarget] and [targetMask] have already been precomputed once
         * at ingestion time. Rejects 99%+ of non-matches in nanoseconds with zero allocations.
         */
        fun scorePreNormalized(normTarget: String, targetMask: Long): Int {
            val normLen = normTarget.length
            if (normLen == 0) return 0

            val qLen = normQuery.length
            if (normLen == qLen && normTarget == normQuery) return 1000
            if (normLen > qLen && normTarget.startsWith(normQuery)) return 950
            val subIdx = normTarget.indexOf(normQuery)
            if (subIdx >= 0) {
                return if (subIdx == 0 || normTarget[subIdx - 1] == ' ') 900 else 840
            }

            for (i in tokens.indices) {
                val qt = tokens[i]
                if (java.lang.Long.bitCount(targetMask and qt.mask) < qt.minRequiredBits) {
                    return 0
                }
            }

            val compactBuf = buildCompactInto(normTarget)
            if (sbIndexOf(compactBuf, compactQuery) >= 0) {
                return 780
            }
            return scorePreNormalizedTail(normTarget, compactBuf.toString())
        }

        private fun scorePreNormalizedTail(normTarget: String, compactTarget: String): Int {
            val targetTokens = splitNormTokens(normTarget)
            val targetMasks = LongArray(targetTokens.size) { idx ->
                computeMask(targetTokens[idx])
            }

            var totalEditDist = 0
            for (qi in tokens.indices) {
                val qt = tokens[qi]
                val qText = qt.text

                // Literal substring match for this token anywhere in normTarget or compactTarget
                if (normTarget.contains(qText) || compactTarget.contains(qText)) {
                    continue
                }

                if (qt.maxDist <= 0) {
                    return 0
                }

                var bestTokenDist = Int.MAX_VALUE

                for (ti in targetTokens.indices) {
                    val tt = targetTokens[ti]
                    if (java.lang.Long.bitCount(targetMasks[ti] and qt.mask) < qt.minRequiredBits) {
                        continue
                    }

                    if (abs(tt.length - qText.length) <= qt.maxDist) {
                        val d = boundedDamerauLevenshtein(qText, tt, qt.maxDist)
                        if (d < bestTokenDist) {
                            bestTokenDist = d
                            if (bestTokenDist == 0) break
                        }
                    }

                    if (tt.length > qText.length && bestTokenDist > 1) {
                        val sd = semiGlobalDamerauLevenshtein(qText, tt, qt.maxDist)
                        if (sd < bestTokenDist) {
                            bestTokenDist = sd
                            if (bestTokenDist == 0) break
                        }
                    }
                }

                // Fallback against space-collapsed target (handles hyphenated / split-word channel names)
                if (bestTokenDist > qt.maxDist && compactTarget.isNotEmpty() && targetTokens.size > 1) {
                    val sdCompact = semiGlobalDamerauLevenshtein(qText, compactTarget, qt.maxDist)
                    if (sdCompact < bestTokenDist) {
                        bestTokenDist = sdCompact
                    }
                }

                if (bestTokenDist > qt.maxDist) {
                    // Whole compact-query fallback when single query omitted spaces (e.g. "xyzwabco" vs "xyzw abcd")
                    if (tokens.size == 1 && compactTarget.isNotEmpty()) {
                        val compactMaxDist = qt.maxDist
                        if (abs(compactTarget.length - compactQuery.length) <= compactMaxDist) {
                            val d = boundedDamerauLevenshtein(compactQuery, compactTarget, compactMaxDist)
                            if (d <= compactMaxDist) {
                                return (680 - d * 70).coerceAtLeast(1)
                            }
                        }
                    }
                    return 0
                }
                totalEditDist += bestTokenDist
            }

            val multiWordPenalty = if (tokens.size == 1 && targetTokens.size > 1) 10 else 0
            return (720 - totalEditDist * 70 - multiWordPenalty).coerceAtLeast(1)
        }
    }

    fun prepare(rawQuery: String?): PreparedQuery? {
        if (rawQuery.isNullOrBlank()) return null
        val normBuf = StringBuilder(rawQuery.length)
        normalizeInto(rawQuery, normBuf)
        val normQuery = normBuf.toString()
        if (normQuery.isEmpty()) return null

        val compactQuery = buildCompact(normQuery)
        if (compactQuery.isEmpty()) return null

        val rawTokens = splitNormTokens(normQuery)
        if (rawTokens.isEmpty()) return null

        val queryTokens = rawTokens.map { t ->
            val maxDist = maxAllowedEdits(t.length)
            val mask = computeMask(t)
            val bitCount = java.lang.Long.bitCount(mask)
            val minReq = (bitCount - maxDist).coerceAtLeast(0)
            QueryToken(
                text = t,
                maxDist = maxDist,
                mask = mask,
                minRequiredBits = minReq
            )
        }

        return PreparedQuery(
            rawQuery = rawQuery.trim(),
            normQuery = normQuery,
            compactQuery = compactQuery,
            tokens = queryTokens
        )
    }

    fun matches(query: String?, target: String?): Boolean {
        val prepared = prepare(query) ?: return true
        return prepared.matches(target)
    }

    /**
     * Filters [items] using [SearchMatcher] and ranks higher-relevance matches first while preserving
     * relative order among equal scores. Returns [items] unchanged when [query] has no searchable text.
     */
    inline fun <T> filterAndRank(
        items: List<T>,
        query: String?,
        crossinline nameSelector: (T) -> String?
    ): List<T> {
        val prepared = prepare(query) ?: return items
        if (items.isEmpty()) return emptyList()
        if (RustEngineBridge.isFullRustBackendActive && !query.isNullOrBlank()) {
            val packed = RustEngineBridge.buildPackedUtf8Names(items, nameSelector)
            val indices = RustEngineBridge.safeSearchFilterIndices(query, packed)
            if (indices != null) {
                val out = ArrayList<T>(indices.size)
                for (idx in indices) {
                    if (idx in items.indices) {
                        out.add(items[idx])
                    }
                }
                return out
            }
        }
        val matched = ArrayList<T>(items.size.coerceAtMost(64))
        var scores = IntArray(items.size.coerceAtMost(64))
        var count = 0
        for (i in items.indices) {
            val item = items[i]
            val s = prepared.score(nameSelector(item))
            if (s > 0) {
                if (count == scores.size) {
                    scores = scores.copyOf(scores.size * 2)
                }
                scores[count++] = s
                matched.add(item)
            }
        }
        if (count <= 1) {
            return matched
        }
        val order = Array<Int>(count) { it }
        java.util.Arrays.sort(order) { a, b -> scores[b].compareTo(scores[a]) }
        val ranked = ArrayList<T>(count)
        for (idx in order) {
            ranked.add(matched[idx])
        }
        return ranked
    }

    fun normalize(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        RustEngineBridge.safeSearchNormalize(raw)?.let { return it }
        val sb = StringBuilder(raw.length)
        normalizeInto(raw, sb)
        return sb.toString()
    }

    /**
     * Normalizes [raw] using the pure Kotlin normalizer into a reusable scratch buffer and writes its
     * 64-bit bitmask into [maskOut] at [maskOutIndex], returning the normalized [String].
     */
    fun normalizeAndMask(raw: String?, maskOut: LongArray, maskOutIndex: Int): String {
        if (raw.isNullOrEmpty()) {
            maskOut[maskOutIndex] = 0L
            return ""
        }
        val sb = normScratch.get()!!
        sb.setLength(0)
        val mask = normalizeInto(raw, sb)
        maskOut[maskOutIndex] = mask
        return if (sb.isEmpty()) "" else sb.toString()
    }

    private fun maxAllowedEdits(tokenLen: Int): Int = when {
        tokenLen <= 2 -> 0
        tokenLen <= 5 -> 1
        tokenLen <= 9 -> 2
        else -> 3
    }

    private class DpScratch {
        var row0 = IntArray(64)
        var row1 = IntArray(64)
        var row2 = IntArray(64)

        fun ensureCapacity(needed: Int) {
            if (row0.size < needed) {
                val cap = needed.coerceAtLeast(64)
                row0 = IntArray(cap)
                row1 = IntArray(cap)
                row2 = IntArray(cap)
            }
        }
    }

    private val normScratch = ThreadLocal.withInitial { StringBuilder(64) }
    private val compactScratch = ThreadLocal.withInitial { StringBuilder(64) }
    private val dpScratch = ThreadLocal.withInitial { DpScratch() }

    private fun buildCompactInto(normText: CharSequence): StringBuilder {
        val sb = compactScratch.get()!!
        sb.setLength(0)
        for (i in 0 until normText.length) {
            val c = normText[i]
            if (c != ' ') sb.append(c)
        }
        return sb
    }

    private fun buildCompact(normText: String): String = buildCompactInto(normText).toString()

    private fun sbRegionMatches(sb: StringBuilder, offset: Int, needle: String): Boolean {
        val len = needle.length
        if (offset < 0 || offset + len > sb.length) return false
        for (i in 0 until len) {
            if (sb[offset + i] != needle[i]) return false
        }
        return true
    }

    private fun sbIndexOf(sb: StringBuilder, needle: String): Int {
        val nLen = needle.length
        if (nLen == 0) return 0
        val limit = sb.length - nLen
        if (limit < 0) return -1
        val first = needle[0]
        var i = 0
        while (i <= limit) {
            if (sb[i] == first) {
                var j = 1
                while (j < nLen && sb[i + j] == needle[j]) {
                    j++
                }
                if (j == nLen) return i
            }
            i++
        }
        return -1
    }

    private fun splitNormTokens(normText: String): List<String> {
        val out = ArrayList<String>(4)
        var start = 0
        val len = normText.length
        while (start < len) {
            while (start < len && normText[start] == ' ') start++
            if (start >= len) break
            var end = start
            while (end < len && normText[end] != ' ') end++
            out.add(normText.substring(start, end))
            start = end + 1
        }
        return out
    }

    private fun charBit(c: Char): Int = when {
        c in 'a'..'z' -> c - 'a'
        c in '0'..'9' -> 26 + (c - '0')
        else -> 36 + ((c.code and 0x7FFF) % 28)
    }

    private fun computeMask(token: String): Long {
        var mask = 0L
        for (i in token.indices) {
            val c = token[i]
            if (c != ' ') {
                mask = mask or (1L shl charBit(c))
            }
        }
        return mask
    }

    /**
     * Normalizes [raw] into [out] (lowercased, variant-folded, single-space collapsed) and returns
     * the 64-bit distinct character bitmask.
     *
     * Uses a zero-allocation ASCII fast-path for ~90%+ of channel names and falls back to NFKD
     * Unicode decomposition + Turkish/Arabic/Latin variant folding only when non-ASCII chars appear.
     */
    private fun normalizeInto(raw: String, out: StringBuilder): Long {
        val len = raw.length
        var isAsciiOnly = true
        for (i in 0 until len) {
            if (raw[i].code >= 128) {
                isAsciiOnly = false
                break
            }
        }

        var mask = 0L
        var lastWasSpace = true // trims leading spaces cleanly

        if (isAsciiOnly) {
            for (i in 0 until len) {
                var c = raw[i]
                if (c in 'A'..'Z') {
                    c = (c.code + 32).toChar()
                }
                if (c in 'a'..'z' || c in '0'..'9') {
                    out.append(c)
                    mask = mask or (1L shl charBit(c))
                    lastWasSpace = false
                } else if (!lastWasSpace) {
                    out.append(' ')
                    lastWasSpace = true
                }
            }
        } else {
            val nfkd = Normalizer.normalize(raw, Normalizer.Form.NFKD)
            for (i in nfkd.indices) {
                val ch = nfkd[i]
                val code = ch.code

                // Skip Unicode combining marks, Arabic Tashkeel/Harakat, and Arabic tatweel
                if (code in 0x0300..0x036F ||
                    code in 0x064B..0x065F ||
                    code == 0x0670 ||
                    code in 0x06D6..0x06ED ||
                    code == 0x0640
                ) {
                    continue
                }
                val cat = Character.getType(ch)
                if (cat == Character.NON_SPACING_MARK.toInt() ||
                    cat == Character.COMBINING_SPACING_MARK.toInt() ||
                    cat == Character.ENCLOSING_MARK.toInt()
                ) {
                    continue
                }

                when (ch) {
                    // Turkish & special Latin foldings not decomposed by NFKD
                    '\u0131', '\u0130' -> { // ı, İ
                        out.append('i')
                        mask = mask or (1L shl charBit('i'))
                        lastWasSpace = false
                    }
                    '\u00DF' -> { // ß -> ss
                        out.append("ss")
                        mask = mask or (1L shl charBit('s'))
                        lastWasSpace = false
                    }
                    '\u00E6', '\u00C6' -> { // æ, Æ -> ae
                        out.append("ae")
                        mask = mask or (1L shl charBit('a')) or (1L shl charBit('e'))
                        lastWasSpace = false
                    }
                    '\u0153', '\u0152' -> { // œ, Œ -> oe
                        out.append("oe")
                        mask = mask or (1L shl charBit('o')) or (1L shl charBit('e'))
                        lastWasSpace = false
                    }
                    '\u00F8', '\u00D8' -> { // ø, Ø -> o
                        out.append('o')
                        mask = mask or (1L shl charBit('o'))
                        lastWasSpace = false
                    }
                    '\u0142', '\u0141' -> { // ł, Ł -> l
                        out.append('l')
                        mask = mask or (1L shl charBit('l'))
                        lastWasSpace = false
                    }
                    '\u0111', '\u0110' -> { // đ, Đ -> d
                        out.append('d')
                        mask = mask or (1L shl charBit('d'))
                        lastWasSpace = false
                    }
                    // Arabic & Persian letter variant unification
                    '\u0623', '\u0625', '\u0622', '\u0671' -> { // أ إ آ ٱ -> ا
                        out.append('\u0627')
                        mask = mask or (1L shl charBit('\u0627'))
                        lastWasSpace = false
                    }
                    '\u0649', '\u06CC' -> { // ى ی -> ي
                        out.append('\u064A')
                        mask = mask or (1L shl charBit('\u064A'))
                        lastWasSpace = false
                    }
                    '\u0629', '\u06BE', '\u06C0' -> { // ة ھ ۀ -> ه
                        out.append('\u0647')
                        mask = mask or (1L shl charBit('\u0647'))
                        lastWasSpace = false
                    }
                    '\u0624' -> { // ؤ -> و
                        out.append('\u0648')
                        mask = mask or (1L shl charBit('\u0648'))
                        lastWasSpace = false
                    }
                    '\u0626' -> { // ئ -> ي
                        out.append('\u064A')
                        mask = mask or (1L shl charBit('\u064A'))
                        lastWasSpace = false
                    }
                    '\u06A9' -> { // ک -> ك
                        out.append('\u0643')
                        mask = mask or (1L shl charBit('\u0643'))
                        lastWasSpace = false
                    }
                    // Eastern Arabic & Persian digits -> ASCII '0'..'9'
                    in '\u0660'..'\u0669' -> {
                        val d = ('0'.code + (ch.code - 0x0660)).toChar()
                        out.append(d)
                        mask = mask or (1L shl charBit(d))
                        lastWasSpace = false
                    }
                    in '\u06F0'..'\u06F9' -> {
                        val d = ('0'.code + (ch.code - 0x06F0)).toChar()
                        out.append(d)
                        mask = mask or (1L shl charBit(d))
                        lastWasSpace = false
                    }
                    else -> {
                        if (Character.isLetterOrDigit(ch)) {
                            val lower = Character.toLowerCase(ch)
                            out.append(lower)
                            mask = mask or (1L shl charBit(lower))
                            lastWasSpace = false
                        } else if (!lastWasSpace) {
                            out.append(' ')
                            lastWasSpace = true
                        }
                    }
                }
            }
        }

        if (out.isNotEmpty() && out[out.length - 1] == ' ') {
            out.setLength(out.length - 1)
        }
        return mask
    }

    /**
     * Exact Optimal String Alignment (restricted Damerau-Levenshtein) edit distance bounded by [maxDist].
     * Returns any integer > [maxDist] immediately if [maxDist] is exceeded.
     */
    internal fun boundedDamerauLevenshtein(a: String, b: String, maxDist: Int): Int {
        val m = a.length
        val n = b.length
        if (abs(m - n) > maxDist) return maxDist + 1
        if (m == 0) return n
        if (n == 0) return m

        val scratch = dpScratch.get()!!
        scratch.ensureCapacity(n + 1)
        var prev2 = scratch.row0
        var prev1 = scratch.row1
        var curr = scratch.row2
        for (j in 0..n) {
            prev1[j] = j
        }

        for (i in 1..m) {
            curr[0] = i
            var rowMin = curr[0]
            val ai = a[i - 1]
            for (j in 1..n) {
                val cost = if (ai == b[j - 1]) 0 else 1
                var v = minOf(
                    prev1[j] + 1,
                    curr[j - 1] + 1,
                    prev1[j - 1] + cost
                )
                if (i >= 2 && j >= 2 && ai == b[j - 2] && a[i - 2] == b[j - 1]) {
                    val trans = prev2[j - 2] + 1
                    if (trans < v) v = trans
                }
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev2
            prev2 = prev1
            prev1 = curr
            curr = tmp
        }
        return prev1[n]
    }

    /**
     * Semi-global Damerau-Levenshtein (Seller's algorithm): finds minimum edit distance to match
     * [pattern] as an approximate substring anywhere inside [text], bounded by [maxDist].
     */
    internal fun semiGlobalDamerauLevenshtein(pattern: String, text: String, maxDist: Int): Int {
        val m = pattern.length
        val n = text.length
        if (m == 0) return 0
        if (n == 0) return m

        val scratch = dpScratch.get()!!
        scratch.ensureCapacity(n + 1)
        var prev2 = scratch.row0
        var prev1 = scratch.row1 // initialized to 0: free start position anywhere in text
        var curr = scratch.row2
        java.util.Arrays.fill(prev1, 0, n + 1, 0)

        for (i in 1..m) {
            curr[0] = i
            var rowMin = curr[0]
            val pi = pattern[i - 1]
            for (j in 1..n) {
                val cost = if (pi == text[j - 1]) 0 else 1
                var v = minOf(
                    prev1[j] + 1,
                    curr[j - 1] + 1,
                    prev1[j - 1] + cost
                )
                if (i >= 2 && j >= 2 && pi == text[j - 2] && pattern[i - 2] == text[j - 1]) {
                    val trans = prev2[j - 2] + 1
                    if (trans < v) v = trans
                }
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev2
            prev2 = prev1
            prev1 = curr
            curr = tmp
        }

        var best = prev1[0]
        for (j in 1..n) {
            if (prev1[j] < best) best = prev1[j]
        }
        return best
    }
}
