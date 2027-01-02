package com.example.data.model

import java.net.URI
import java.util.Locale

/**
 * Guarantees unique display names across all playlists and Stalker portals (case-insensitive)
 * by appending `" 2"`, `" 3"`, etc. whenever a collision occurs — both for manual names and
 * automatically derived names from URLs or `.zen` bulk imports.
 */
object SourceNameResolver {

    private val GENERIC_PATH_NAMES = setOf(
        "get.php",
        "get",
        "player_api.php",
        "xmltv.php",
        "panel_api.php",
        "playlist.m3u",
        "playlist.m3u8",
        "index.m3u",
        "index.m3u8",
        "list.m3u",
        "list.m3u8",
        "channels.m3u",
        "channels.m3u8",
        "tv.m3u",
        "tv.m3u8",
        "live.m3u8",
        "playlist",
        "live",
        "index",
        "c",
        "portal.php",
        "load.php"
    )

    private val EXTENSION_REGEX = Regex("""\.(m3u8|m3u|pls|zen|txt)$""", RegexOption.IGNORE_CASE)

    fun normalizeKey(name: String): String = name.trim().lowercase(Locale.ROOT)

    fun resolveUniqueName(
        desiredName: String,
        existingNamesLower: Set<String>,
        fallback: String = "Source"
    ): String {
        val base = desiredName.trim().ifEmpty { fallback.trim().ifEmpty { "Source" } }
        val baseKey = normalizeKey(base)
        if (baseKey !in existingNamesLower) return base
        var suffix = 2
        while (true) {
            val candidate = "$base $suffix"
            if (normalizeKey(candidate) !in existingNamesLower) return candidate
            suffix++
        }
    }

    /**
     * Resolves and immediately reserves the chosen name in [usedNamesLower] for O(1) bulk imports.
     */
    fun reserveUniqueName(
        desiredName: String,
        usedNamesLower: MutableSet<String>,
        fallback: String = "Source"
    ): String {
        val chosen = resolveUniqueName(desiredName, usedNamesLower, fallback)
        usedNamesLower.add(normalizeKey(chosen))
        return chosen
    }

    /**
     * Derives a clean default name from an M3U URL or local file name.
     * Generic endpoints like `get.php` or `playlist.m3u8` resolve to the server hostname
     * (e.g. `dule.host`) instead of repeating `"get.php"` for every Xtream link.
     */
    fun deriveDefaultPlaylistName(urlOrPath: String?, fallback: String = "Playlist"): String {
        val raw = urlOrPath?.trim().orEmpty()
        if (raw.isEmpty()) return fallback

        val isHttpLike = raw.startsWith("http://", ignoreCase = true) ||
            raw.startsWith("https://", ignoreCase = true)
        if (isHttpLike) {
            val parsed = runCatching { URI(raw.replace(" ", "%20")) }.getOrNull()
            val path = parsed?.path.orEmpty()
            val lastSegment = path.substringAfterLast('/').trim()
            val lowerSegment = lastSegment.lowercase(Locale.ROOT)
            if (lastSegment.isNotEmpty() && lowerSegment !in GENERIC_PATH_NAMES) {
                val stripped = lastSegment.replace(EXTENSION_REGEX, "").trim()
                if (stripped.isNotEmpty() && stripped.lowercase(Locale.ROOT) !in GENERIC_PATH_NAMES) {
                    return stripped
                }
            }
            val host = parsed?.host
                ?.trim()
                ?.removePrefix("www.")
                ?.removePrefix("WWW.")
                ?.takeIf { it.isNotBlank() }
            if (host != null) return host
        }

        val lastLocal = raw.substringBefore('?').substringAfterLast('/').substringAfterLast('\\').trim()
        val strippedLocal = lastLocal.replace(EXTENSION_REGEX, "").trim()
        return strippedLocal.ifEmpty { fallback }
    }
}
