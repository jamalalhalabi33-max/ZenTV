package com.example.data.parser

import com.example.data.model.SourceNameResolver
import com.example.data.stalker.StalkerPortalClient
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.util.Locale

sealed class ZenAccountEntry {
    abstract val suggestedName: String

    data class M3u(
        val url: String,
        override val suggestedName: String
    ) : ZenAccountEntry()

    data class Stalker(
        val portalUrl: String,
        val macAddress: String,
        override val suggestedName: String
    ) : ZenAccountEntry()
}

data class ZenParseResult(
    val entries: List<ZenAccountEntry>,
    val duplicateCount: Int,
    val invalidLineCount: Int
) {
    val m3uCount: Int get() = entries.count { it is ZenAccountEntry.M3u }
    val stalkerCount: Int get() = entries.count { it is ZenAccountEntry.Stalker }
}

/**
 * High-speed streaming parser for `.zen` bulk-account files.
 *
 * Supported paragraph-separated layout:
 * - Single URL line                                  -> M3U playlist
 * - URL line followed by one MAC line                -> Stalker portal account
 * - URL line followed by multiple MAC lines          -> Multiple Stalker accounts sharing that portal
 *
 * Also tolerates blank lines, CRLF/LF/BOM, comments starting with `#`, double slashes (`//get.php`),
 * and deduplicates repeated M3U URLs or `(portal, mac)` pairs within the same file.
 */
object ZenFileParser {

    private val SCHEME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.\-]*://""")
    private val HOST_LIKE_REGEX = Regex("""^[a-zA-Z0-9.\-]+\.[a-zA-Z]{2,}(?::\d{1,5})?(?:/.*)?$""")

    fun isZenFileName(nameOrPath: String?): Boolean {
        val raw = nameOrPath?.substringBefore('#')?.substringBefore('?')?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return raw.endsWith(".zen", ignoreCase = true)
    }

    fun looksLikeZenContent(headText: String): Boolean {
        val clean = headText.removePrefix("\uFEFF").trimStart()
        if (clean.isEmpty()) return false
        if (clean.startsWith("#EXTM3U", ignoreCase = true) ||
            clean.startsWith("#EXTINF:", ignoreCase = true)
        ) {
            return false
        }
        val parsed = parseText(clean)
        return parsed.entries.isNotEmpty()
    }

    fun parseText(text: String): ZenParseResult {
        val lines = ArrayList<String>(128)
        val clean = text.removePrefix("\uFEFF")
        clean.lineSequence().forEach { lines.add(it) }
        return parseLines(lines)
    }

    fun parseStream(inputStream: InputStream): ZenParseResult {
        val lines = ArrayList<String>(256)
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 64 * 1024).use { br ->
            var first = true
            while (true) {
                val raw = br.readLine() ?: break
                val line = if (first && raw.isNotEmpty() && raw[0] == '\uFEFF') {
                    raw.substring(1)
                } else {
                    raw
                }
                first = false
                lines.add(line)
            }
        }
        return parseLines(lines)
    }

    private fun parseLines(rawLines: List<String>): ZenParseResult {
        val entries = ArrayList<ZenAccountEntry>(rawLines.size / 2 + 4)
        val seenM3uKeys = HashSet<String>(rawLines.size)
        val seenStalkerKeys = HashSet<String>(64)
        var duplicateCount = 0
        var invalidLineCount = 0

        val block = ArrayList<String>(8)

        fun flushBlock() {
            if (block.isEmpty()) return
            var i = 0
            while (i < block.size) {
                val firstLine = block[i]
                val maybeUrl = normalizeCandidateUrl(firstLine)
                if (maybeUrl == null) {
                    invalidLineCount++
                    i++
                    continue
                }

                // Collect any immediately following MAC lines that belong to this portal URL
                val macs = ArrayList<String>(4)
                var j = i + 1
                while (j < block.size) {
                    val mac = extractMacFromLine(block[j])
                    if (mac != null) {
                        macs.add(mac)
                        j++
                    } else {
                        break
                    }
                }

                if (macs.isEmpty()) {
                    val canonicalKey = canonicalizeM3uKey(maybeUrl)
                    if (seenM3uKeys.add(canonicalKey)) {
                        entries.add(
                            ZenAccountEntry.M3u(
                                url = sanitizeUrl(maybeUrl),
                                suggestedName = SourceNameResolver.deriveDefaultPlaylistName(maybeUrl)
                            )
                        )
                    } else {
                        duplicateCount++
                    }
                } else {
                    val portalUrl = sanitizeUrl(maybeUrl)
                    val portalKeyBase = canonicalizePortalKey(portalUrl)
                    val suggestedPortalName = StalkerPortalClient.deriveDefaultPortalName(portalUrl)
                    for (mac in macs) {
                        val stalkerKey = "$portalKeyBase|$mac"
                        if (seenStalkerKeys.add(stalkerKey)) {
                            entries.add(
                                ZenAccountEntry.Stalker(
                                    portalUrl = portalUrl,
                                    macAddress = mac,
                                    suggestedName = suggestedPortalName
                                )
                            )
                        } else {
                            duplicateCount++
                        }
                    }
                }
                i = j
            }
            block.clear()
        }

        for (raw in rawLines) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                flushBlock()
                continue
            }
            if (trimmed[0] == '#') continue
            block.add(trimmed)
        }
        flushBlock()

        return ZenParseResult(
            entries = entries,
            duplicateCount = duplicateCount,
            invalidLineCount = invalidLineCount
        )
    }

    /**
     * Accepts standard `http://`/`https://` URLs or bare portal hostnames (`portal.example.com:8080/c`),
     * rejecting raw MAC lines or arbitrary prose.
     */
    private fun normalizeCandidateUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (extractMacFromLine(trimmed) != null) return null
        // Strip accidental inline whitespace inside URLs only if there are no spaces
        if (trimmed.indexOf(' ') >= 0 || trimmed.indexOf('\t') >= 0) return null

        if (SCHEME_REGEX.containsMatchIn(trimmed)) {
            val lower = trimmed.lowercase(Locale.ROOT)
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (uri.host.isNullOrBlank()) return null
            return trimmed
        }
        if (HOST_LIKE_REGEX.matches(trimmed)) {
            val candidate = "http://$trimmed"
            val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
            if (uri.host.isNullOrBlank()) return null
            return candidate
        }
        return null
    }

    /**
     * Extracts a normalized 12-hex MAC address from either a bare MAC line (`00:1A:79:XX:XX:XX`)
     * or a labeled line (`MAC: 00:1A:79:XX:XX:XX`).
     */
    fun extractMacFromLine(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        StalkerPortalClient.normalizeMac(trimmed)?.let { return it }
        if (trimmed.startsWith("mac", ignoreCase = true)) {
            val after = trimmed.substring(3).trimStart(' ', ':', '=', '-', '\t')
            if (after.length in 12..20) {
                StalkerPortalClient.normalizeMac(after)?.let { return it }
            }
        }
        return null
    }

    /**
     * Cleans accidental double slashes in the path (e.g. `:25461//get.php`) while keeping
     * the query string completely untouched so percent-encoded credentials remain intact.
     */
    fun sanitizeUrl(rawUrl: String): String {
        val schemeIdx = rawUrl.indexOf("://")
        if (schemeIdx < 0) return rawUrl.trim()
        val afterScheme = schemeIdx + 3
        val queryIdx = rawUrl.indexOf('?', afterScheme).let { if (it < 0) rawUrl.length else it }
        val authorityEnd = rawUrl.indexOf('/', afterScheme).let {
            if (it < 0 || it > queryIdx) queryIdx else it
        }
        if (authorityEnd >= queryIdx) return rawUrl.trim()
        val prefix = rawUrl.substring(0, authorityEnd)
        val path = rawUrl.substring(authorityEnd, queryIdx)
        val suffix = rawUrl.substring(queryIdx)
        val collapsedPath = if (path.contains("//")) path.replace(Regex("/{2,}"), "/") else path
        return prefix + collapsedPath + suffix
    }

    /**
     * Builds a canonical key for deduplicating M3U URLs (normalizes scheme/host case, default ports
     * `:80` / `:443`, and double slashes in the path while keeping query parameters exact).
     */
    private fun canonicalizeM3uKey(rawUrl: String): String {
        val clean = sanitizeUrl(rawUrl)
        val uri = runCatching { URI(clean) }.getOrNull() ?: return clean
        val scheme = (uri.scheme ?: "http").lowercase(Locale.ROOT)
        val host = (uri.host ?: "").lowercase(Locale.ROOT)
        val port = when {
            uri.port == -1 -> ""
            scheme == "http" && uri.port == 80 -> ""
            scheme == "https" && uri.port == 443 -> ""
            else -> ":${uri.port}"
        }
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$host$port$path$query"
    }

    private fun canonicalizePortalKey(rawUrl: String): String {
        val clean = sanitizeUrl(rawUrl).trimEnd('/')
        val uri = runCatching { URI(clean) }.getOrNull() ?: return clean.lowercase(Locale.ROOT)
        val scheme = (uri.scheme ?: "http").lowercase(Locale.ROOT)
        val host = (uri.host ?: "").lowercase(Locale.ROOT)
        val port = when {
            uri.port == -1 -> ""
            scheme == "http" && uri.port == 80 -> ""
            scheme == "https" && uri.port == 443 -> ""
            else -> ":${uri.port}"
        }
        val path = uri.rawPath.orEmpty().trimEnd('/').lowercase(Locale.ROOT)
        return "$scheme://$host$port$path"
    }
}
