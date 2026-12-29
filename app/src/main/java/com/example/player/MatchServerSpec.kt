package com.example.player

import com.example.data.matches.BeinChannelTarget
import com.example.data.matches.ResolvedBeinServer
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Lightweight, process-safe descriptor of a single live match server passed to [PlayerActivity].
 * Avoids passing large object graphs across intents while preserving everything required to
 * resolve and switch directly between M3U and Stalker servers inside the player.
 */
data class MatchServerSpec(
    val stableKey: String,
    val displayName: String,
    val categoryTitle: String,
    val isM3u: Boolean,
    val streamUrl: String = "",
    val portalId: String = "",
    val itemId: String = "",
    val itemCmd: String = "",
    val itemName: String = "",
    val itemLogoUrl: String = "",
    val itemCategoryId: String = "",
    val mediaTypeName: String = StalkerMediaType.ITV.name
) {
    fun toStalkerMediaItem(): StalkerMediaItem {
        val mediaType = runCatching { StalkerMediaType.valueOf(mediaTypeName) }
            .getOrDefault(StalkerMediaType.ITV)
        return StalkerMediaItem(
            portalId = portalId,
            mediaType = mediaType,
            kind = StalkerItemKind.CHANNEL,
            id = itemId,
            name = itemName.ifBlank { displayName },
            logoUrl = itemLogoUrl.takeIf { it.isNotBlank() },
            cmd = itemCmd,
            categoryId = itemCategoryId
        )
    }

    /**
     * Compact label for the collapsed pill button (keeps pill crisp and readable on mobile & TV).
     */
    fun compactLabel(indexOneBased: Int): String {
        val serverTag = Regex("""\b(server\s*[-#:]?\s*\d+|s\d+|backup\s*\d+|bkp\s*\d+|link\s*\d+)\b""", RegexOption.IGNORE_CASE)
            .find(displayName)?.value?.trim()
        val qualityTag = Regex("""\b(8k|4k|uhd|fhd|hd|sd|hevc)\b""", RegexOption.IGNORE_CASE)
            .find(displayName)?.value?.uppercase()
        return when {
            serverTag != null && qualityTag != null -> "$qualityTag ${normalizeServerTag(serverTag)}"
            serverTag != null -> normalizeServerTag(serverTag)
            qualityTag != null -> "S$indexOneBased $qualityTag"
            else -> "Server $indexOneBased"
        }
    }

    private fun normalizeServerTag(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.isNotEmpty()) "S$digits" else raw.uppercase()
    }

    data class InitialSelection<T>(
        val item: T,
        val shouldPersist: Boolean
    )

    companion object {
        fun fromResolved(server: ResolvedBeinServer): MatchServerSpec {
            return when (val target = server.target) {
                is BeinChannelTarget.M3uChannelTarget -> MatchServerSpec(
                    stableKey = server.stableKey,
                    displayName = server.displayName,
                    categoryTitle = server.categoryTitle,
                    isM3u = true,
                    streamUrl = target.channel.streamUrl,
                    itemId = target.channel.id,
                    itemName = target.channel.name,
                    itemLogoUrl = target.channel.logoUrl.orEmpty(),
                    itemCategoryId = target.channel.groupTitle
                )
                is BeinChannelTarget.StalkerChannelTarget -> MatchServerSpec(
                    stableKey = server.stableKey,
                    displayName = server.displayName,
                    categoryTitle = server.categoryTitle,
                    isM3u = false,
                    portalId = target.portal.id,
                    itemId = target.item.id,
                    itemCmd = target.item.cmd,
                    itemName = target.item.name,
                    itemLogoUrl = target.item.logoUrl.orEmpty(),
                    itemCategoryId = target.item.categoryId,
                    mediaTypeName = target.item.mediaType.name
                )
            }
        }

        fun toJson(servers: List<ResolvedBeinServer>): String {
            return specsToJson(servers.map { fromResolved(it) })
        }

        fun specsToJson(specs: List<MatchServerSpec>): String {
            val arr = JSONArray()
            for (s in specs) {
                arr.put(
                    JSONObject()
                        .put("k", s.stableKey)
                        .put("n", s.displayName)
                        .put("c", s.categoryTitle)
                        .put("m", s.isM3u)
                        .put("u", s.streamUrl)
                        .put("p", s.portalId)
                        .put("i", s.itemId)
                        .put("cmd", s.itemCmd)
                        .put("in", s.itemName)
                        .put("lg", s.itemLogoUrl)
                        .put("cat", s.itemCategoryId)
                        .put("mt", s.mediaTypeName)
                )
            }
            return arr.toString()
        }

        fun fromJson(json: String?): List<MatchServerSpec> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                val out = ArrayList<MatchServerSpec>(arr.length())
                for (idx in 0 until arr.length()) {
                    val obj = arr.optJSONObject(idx) ?: continue
                    val key = obj.optString("k").trim()
                    if (key.isEmpty()) continue
                    out.add(
                        MatchServerSpec(
                            stableKey = key,
                            displayName = obj.optString("n").ifBlank { "Server ${idx + 1}" },
                            categoryTitle = obj.optString("c"),
                            isM3u = obj.optBoolean("m", true),
                            streamUrl = obj.optString("u"),
                            portalId = obj.optString("p"),
                            itemId = obj.optString("i"),
                            itemCmd = obj.optString("cmd"),
                            itemName = obj.optString("in"),
                            itemLogoUrl = obj.optString("lg"),
                            itemCategoryId = obj.optString("cat"),
                            mediaTypeName = obj.optString("mt", StalkerMediaType.ITV.name)
                        )
                    )
                }
                out
            } catch (_: Throwable) {
                emptyList()
            }
        }

        /**
         * Reuses the saved server for this channel if it is still available; otherwise chooses
         * one randomly and signals that the caller should persist it for future matches.
         */
        fun <T> selectInitialServer(
            servers: List<T>,
            savedStableKey: String?,
            keyProvider: (T) -> String,
            random: Random = Random.Default
        ): InitialSelection<T>? {
            if (servers.isEmpty()) return null
            if (!savedStableKey.isNullOrBlank()) {
                val match = servers.firstOrNull { keyProvider(it) == savedStableKey }
                if (match != null) {
                    return InitialSelection(item = match, shouldPersist = false)
                }
            }
            val picked = if (servers.size == 1) servers.first() else servers[random.nextInt(servers.size)]
            return InitialSelection(item = picked, shouldPersist = true)
        }
    }
}
