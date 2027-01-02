package com.example.data.parser

import com.example.data.model.Channel
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

object M3uParser {

    /**
     * Parses M3U into a list (used for small playlists and unit tests).
     * For 40k–1M channel imports on low-RAM TV sticks, prefer [parseStreamingRaw].
     */
    fun parse(inputStream: InputStream, playlistId: String, playlistName: String): List<Channel> {
        val all = ArrayList<Channel>(512)
        parseStreamingRaw(inputStream, playlistId) { id, name, logoUrl, groupTitle, streamUrl ->
            all.add(
                Channel(
                    id = id,
                    playlistId = playlistId,
                    playlistName = playlistName,
                    name = name,
                    logoUrl = logoUrl,
                    groupTitle = groupTitle,
                    streamUrl = streamUrl,
                    isFavorite = false
                )
            )
        }
        return all
    }

    class ExtInfScratch {
        var title: String = ""
        var tvgName: String? = null
        var logoUrl: String? = null
        var groupTitle: String? = null

        fun reset() {
            title = ""
            tvgName = null
            logoUrl = null
            groupTitle = null
        }
    }

    data class ExtInfData(
        val title: String,
        val tvgName: String?,
        val logoUrl: String?,
        val groupTitle: String?
    )

    fun parseExtInfSinglePass(extInf: String): ExtInfData {
        val scratch = ExtInfScratch()
        parseExtInfInto(extInf, scratch)
        return ExtInfData(scratch.title, scratch.tvgName, scratch.logoUrl, scratch.groupTitle)
    }

    /**
     * Zero-object-allocation single-pass streaming M3U / M3U8 parser in pure Kotlin.
     */
    inline fun parseStreamingRaw(
        inputStream: InputStream,
        playlistId: String,
        crossinline onChannel: (
            id: String,
            name: String,
            logoUrl: String?,
            groupTitle: String,
            streamUrl: String
        ) -> Unit
    ): Int {
        val groupPool = HashMap<String, String>(128)
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 512 * 1024)
        val scratch = ExtInfScratch()
        val idBuilder = StringBuilder(playlistId.length + 24)
        val idPrefix = "${playlistId}_"

        var currentExtInf: String? = null
        var currentGroupOverride: String? = null
        var sequentialIndex = 1
        var totalCount = 0

        reader.use { br ->
            var isFirstLine = true
            while (true) {
                val rawLine = br.readLine() ?: break
                val normalized = if (isFirstLine && rawLine.isNotEmpty() && rawLine[0] == '\uFEFF') {
                    rawLine.substring(1)
                } else {
                    rawLine
                }
                isFirstLine = false
                val line = trimFast(normalized)
                if (line.isEmpty()) continue

                if (line[0] == '#') {
                    if (line.length >= 8 && line.regionMatches(0, "#EXTINF:", 0, 8, ignoreCase = true)) {
                        currentExtInf = line
                    } else if (line.length >= 8 && line.regionMatches(0, "#EXTGRP:", 0, 8, ignoreCase = true)) {
                        val grp = trimFast(line.substring(8))
                        if (grp.isNotEmpty()) currentGroupOverride = grp
                    }
                } else {
                    if (!isLikelyPlayableLine(line)) {
                        continue
                    }
                    val streamUrl = line
                    val extInf = currentExtInf

                    var channelName = ""
                    var logoUrl: String? = null
                    var rawGroup = currentGroupOverride ?: ""

                    if (!extInf.isNullOrEmpty()) {
                        parseExtInfInto(extInf, scratch)
                        channelName = scratch.title
                        if (channelName.isEmpty()) {
                            channelName = scratch.tvgName ?: ""
                        }
                        logoUrl = scratch.logoUrl
                        val parsedGroup = scratch.groupTitle
                        if (!parsedGroup.isNullOrEmpty()) {
                            rawGroup = parsedGroup
                        }
                    }

                    if (channelName.isEmpty()) {
                        channelName = "Channel $sequentialIndex"
                    }

                    val groupTitle = if (rawGroup.isEmpty()) {
                        ""
                    } else {
                        groupPool.getOrPut(rawGroup) { rawGroup }
                    }

                    idBuilder.setLength(0)
                    idBuilder.append(idPrefix).append(sequentialIndex).append('_').append(streamUrl.hashCode())
                    onChannel(idBuilder.toString(), channelName, logoUrl, groupTitle, streamUrl)

                    currentExtInf = null
                    currentGroupOverride = null
                    sequentialIndex++
                    totalCount++
                }
            }
        }

        return totalCount
    }

    fun isLikelyPlayableLine(line: String): Boolean {
        if (line.length < 3) return false
        val first = line[0]
        if (first == '<' || first == '{' || first == '[' || first == '}' || first == ']') return false
        if (line.startsWith("//")) return true
        if (first == '/') return line.length > 3 && !line.contains(' ')
        val colonIdx = line.indexOf("://")
        if (colonIdx in 2..12) {
            val scheme = line.substring(0, colonIdx).lowercase()
            return scheme == "http" || scheme == "https" || scheme == "rtsp" ||
                scheme == "rtmp" || scheme == "rtmps" || scheme == "udp" ||
                scheme == "rtp" || scheme == "mms" || scheme == "mmsh" ||
                scheme == "mmst" || scheme == "file" || scheme == "content" ||
                scheme == "hls" || scheme == "dash"
        }
        return false
    }

    fun trimFast(s: String): String {
        val len = s.length
        if (len == 0) return s
        if (s[0] > ' ' && s[len - 1] > ' ') return s
        return s.trim()
    }

    fun parseExtInfInto(extInf: String, out: ExtInfScratch) {
        out.reset()
        val len = extInf.length
        var inDoubleQuotes = false
        var inSingleQuotes = false
        var lastComma = -1

        var logoPrimary: String? = null
        var logoSecondary: String? = null

        var i = if (extInf.startsWith("#EXTINF:", ignoreCase = true)) 8 else 0
        while (i < len) {
            val c = extInf[i]
            when (c) {
                '"' -> if (!inSingleQuotes) inDoubleQuotes = !inDoubleQuotes
                '\'' -> if (!inDoubleQuotes) inSingleQuotes = !inSingleQuotes
                ',' -> if (!inDoubleQuotes && !inSingleQuotes) lastComma = i
            }

            if (!inDoubleQuotes && !inSingleQuotes) {
                val prev = if (i > 0) extInf[i - 1] else ' '
                val prevValid = i == 0 || prev <= ' ' || prev == ',' || prev == ':' || prev == '"' || prev == '\''

                if (prevValid) {
                    val attrLen = when (c) {
                        't', 'T' -> when {
                            matchAttr(extInf, i, "tvg-logo") -> 8
                            matchAttr(extInf, i, "tvg_logo") -> 8
                            matchAttr(extInf, i, "tvg-name") -> 8
                            else -> 0
                        }
                        'l', 'L' -> if (matchAttr(extInf, i, "logo")) 4 else 0
                        'g', 'G' -> if (matchAttr(extInf, i, "group-title")) 11 else 0
                        else -> 0
                    }

                    if (attrLen > 0) {
                        var eqPos = i + attrLen
                        while (eqPos < len && extInf[eqPos] <= ' ') eqPos++
                        if (eqPos < len && extInf[eqPos] == '=') {
                            var valStart = eqPos + 1
                            while (valStart < len && extInf[valStart] <= ' ') valStart++
                            if (valStart < len) {
                                val quoteChar = extInf[valStart]
                                val rawValue: String?
                                val nextIndex: Int
                                if (quoteChar == '"' || quoteChar == '\'') {
                                    val closeIdx = extInf.indexOf(quoteChar, valStart + 1)
                                    if (closeIdx > valStart + 1) {
                                        rawValue = extInf.substring(valStart + 1, closeIdx)
                                        nextIndex = closeIdx + 1
                                    } else {
                                        rawValue = null
                                        nextIndex = valStart + 1
                                    }
                                } else {
                                    var valEnd = valStart
                                    while (valEnd < len && extInf[valEnd] > ' ' && extInf[valEnd] != ',') {
                                        valEnd++
                                    }
                                    rawValue = if (valEnd > valStart) extInf.substring(valStart, valEnd) else null
                                    nextIndex = valEnd
                                }

                                if (rawValue != null) {
                                    when (attrLen) {
                                        8 -> {
                                            val first = extInf[i]
                                            if (first == 't' || first == 'T') {
                                                val fifth = extInf[i + 4]
                                                if (fifth == 'l' || fifth == 'L') {
                                                    if (logoPrimary == null) logoPrimary = normalizeLogoUrl(rawValue)
                                                } else if (out.tvgName == null) {
                                                    out.tvgName = trimFast(rawValue)
                                                }
                                            }
                                        }
                                        4 -> if (logoSecondary == null) logoSecondary = normalizeLogoUrl(rawValue)
                                        11 -> if (out.groupTitle == null) out.groupTitle = trimFast(rawValue)
                                    }
                                }
                                i = nextIndex
                                continue
                            }
                        }
                    }
                }
            }
            i++
        }

        out.title = if (lastComma != -1 && lastComma < len - 1) {
            trimFast(extInf.substring(lastComma + 1))
        } else {
            ""
        }
        out.logoUrl = logoPrimary ?: logoSecondary
    }

    private fun matchAttr(text: String, offset: Int, attr: String): Boolean {
        return offset + attr.length < text.length &&
            text.regionMatches(offset, attr, 0, attr.length, ignoreCase = true)
    }

    private fun normalizeLogoUrl(raw: String?): String? {
        if (raw == null) return null
        val trimmed = trimFast(raw)
        if (trimmed.isEmpty()) return null
        val first = trimmed[0]
        return when {
            (first == 'h' || first == 'H') && (
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true)
                ) -> {
                if (trimmed.indexOf(' ') >= 0) trimmed.replace(" ", "%20") else trimmed
            }
            first == '/' && trimmed.startsWith("//") -> {
                val safe = if (trimmed.indexOf(' ') >= 0) trimmed.replace(" ", "%20") else trimmed
                "https:$safe"
            }
            (first == 'd' || first == 'D') && trimmed.startsWith("data:image/", ignoreCase = true) -> trimmed
            else -> null
        }
    }
}
