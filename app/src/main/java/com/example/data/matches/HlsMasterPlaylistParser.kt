package com.example.data.matches

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.Locale

/**
 * Lightweight RFC 8216 HLS master playlist parser for low-RAM Android TV devices.
 * Reads only the text header (bounded at 64 KB, never video segments) to pair each
 * adaptive master stream ("Server 1") with its highest-quality fixed rendition ("Server 1 HD").
 */
object HlsMasterPlaylistParser {
    const val MAX_PLAYLIST_BYTES = 64 * 1024
    const val PROBE_TIMEOUT_MS = 2_500L
    private const val MAX_CONCURRENT_PROBES = 4

    private val BANDWIDTH_REGEX = Regex("""(?<![A-Z-])BANDWIDTH=(\d+)""")
    private val AVG_BANDWIDTH_REGEX = Regex("""AVERAGE-BANDWIDTH=(\d+)""")
    private val RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""")
    private val CODECS_REGEX = Regex("""CODECS="([^"]+)"""")
    private val HD_SUFFIX_REGEX = Regex("""\b(HD|FHD|UHD|4K)\b\s*$""", RegexOption.IGNORE_CASE)
    private val VIDEO_CODEC_HINT_REGEX = Regex("""(avc1|hvc1|hev1|vp09|vp9|av01)""", RegexOption.IGNORE_CASE)

    data class HlsVariant(
        val resolvedUrl: String,
        val rawUri: String,
        val bandwidth: Long,
        val width: Int,
        val height: Int
    )

    /**
     * Parses an HLS master playlist and returns its highest-quality video variant,
     * or null when the text is a single-rendition media playlist or has no distinct variant URL.
     */
    fun parseHighestQualityVariant(masterUrl: String, playlistText: String): HlsVariant? {
        if (masterUrl.isBlank() || playlistText.isBlank()) return null
        if (!playlistText.contains("#EXTM3U") || !playlistText.contains("#EXT-X-STREAM-INF:")) {
            return null
        }

        val baseUri = runCatching { URI(masterUrl) }.getOrNull() ?: return null
        val lines = playlistText.lineSequence()
        var pendingStreamInf: String? = null
        var bestVideo: HlsVariant? = null
        var bestAny: HlsVariant? = null

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingStreamInf = line
                continue
            }
            if (line.startsWith("#")) continue

            val inf = pendingStreamInf ?: continue
            pendingStreamInf = null

            val resolvedUrl = resolveVariantUrl(baseUri, line) ?: continue
            val resMatch = RESOLUTION_REGEX.find(inf)
            val width = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
            val bw = BANDWIDTH_REGEX.find(inf)?.groupValues?.get(1)?.toLongOrNull()
                ?: AVG_BANDWIDTH_REGEX.find(inf)?.groupValues?.get(1)?.toLongOrNull()
                ?: 0L
            val codecs = CODECS_REGEX.find(inf)?.groupValues?.get(1).orEmpty()
            val isAudioOnly = height == 0 && width == 0 &&
                codecs.isNotEmpty() &&
                codecs.contains("mp4a", ignoreCase = true) &&
                !VIDEO_CODEC_HINT_REGEX.containsMatchIn(codecs)

            val candidate = HlsVariant(
                resolvedUrl = resolvedUrl,
                rawUri = line,
                bandwidth = bw,
                width = width,
                height = height
            )

            if (!isAudioOnly && isBetterVariant(candidate, bestVideo)) {
                bestVideo = candidate
            }
            if (isBetterVariant(candidate, bestAny)) {
                bestAny = candidate
            }
        }

        val winner = bestVideo ?: bestAny ?: return null
        return winner.takeIf { it.resolvedUrl != masterUrl }
    }

    /**
     * Resolves a relative variant URI against a fallback CDN master URL so the fixed HD entry
     * keeps working failover mirrors. Returns null for absolute variant URIs.
     */
    fun resolveVariantAgainstFallback(fallbackMasterUrl: String, rawVariantUri: String): String? {
        val trimmed = rawVariantUri.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        return runCatching {
            val resolved = URI(fallbackMasterUrl).resolve(trimmed).toString()
            resolved.takeIf {
                it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true)
            }
        }.getOrNull()
    }

    fun formatHdLabel(adaptiveName: String): String {
        val clean = adaptiveName.trim().ifBlank { "Server" }
        return if (HD_SUFFIX_REGEX.containsMatchIn(clean)) {
            "$clean (Max)"
        } else {
            "$clean HD"
        }
    }

    /**
     * Probes HLS servers with bounded concurrency and timeout, returning:
     * `[Server 1, Server 1 HD, Server 2, Server 2 HD, ...]`.
     * Servers whose playlists are already single-quality or unreachable remain unchanged.
     */
    suspend fun expandServersWithHdVariants(
        servers: List<MatchServer>,
        playlistFetcher: suspend (url: String, referer: String, origin: String) -> String?
    ): List<MatchServer> {
        if (servers.isEmpty()) return servers
        val semaphore = Semaphore(MAX_CONCURRENT_PROBES)

        val variants: List<HlsVariant?> = coroutineScope {
            servers.map { server ->
                async {
                    if (!server.isHls || server.streamUrl.isBlank()) return@async null
                    semaphore.withPermit {
                        withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                            val playlistText = runCatching {
                                playlistFetcher(server.streamUrl, server.referer, server.origin)
                            }.getOrNull() ?: return@withTimeoutOrNull null
                            parseHighestQualityVariant(server.streamUrl, playlistText)
                        }
                    }
                }
            }.awaitAll()
        }

        val expanded = ArrayList<MatchServer>(servers.size * 2)
        val seenUrls = HashSet<String>(servers.size * 2)

        for (i in servers.indices) {
            val server = servers[i]
            expanded.add(server)
            seenUrls.add(server.streamUrl)

            val best = variants[i] ?: continue
            if (!seenUrls.add(best.resolvedUrl)) continue

            val hdFallbacks = if (server.fallbackUrls.isEmpty()) {
                emptyList()
            } else {
                server.fallbackUrls.mapNotNull { fb ->
                    resolveVariantAgainstFallback(fb, best.rawUri)?.takeIf { it != best.resolvedUrl }
                }.distinct()
            }

            expanded.add(
                MatchServer(
                    name = formatHdLabel(server.name),
                    streamUrl = best.resolvedUrl,
                    fallbackUrls = hdFallbacks,
                    referer = server.referer,
                    origin = server.origin,
                    isHls = true
                )
            )
        }
        return expanded
    }

    private fun resolveVariantUrl(baseUri: URI, rawTarget: String): String? {
        val clean = rawTarget.trim()
        if (clean.isEmpty() || clean.startsWith("javascript:", ignoreCase = true)) return null
        return runCatching {
            val resolved = if (clean.startsWith("//")) {
                "${baseUri.scheme ?: "https"}:$clean"
            } else {
                baseUri.resolve(clean).toString()
            }
            val lower = resolved.lowercase(Locale.US)
            resolved.takeIf { lower.startsWith("http://") || lower.startsWith("https://") }
        }.getOrNull()
    }

    private fun isBetterVariant(candidate: HlsVariant, current: HlsVariant?): Boolean {
        if (current == null) return true
        if (candidate.height != current.height) return candidate.height > current.height
        if (candidate.width != current.width) return candidate.width > current.width
        return candidate.bandwidth > current.bandwidth
    }
}
