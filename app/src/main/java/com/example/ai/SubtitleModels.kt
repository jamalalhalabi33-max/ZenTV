package com.example.ai

import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import java.util.TreeMap

enum class SubtitleLanguage(
    val displayName: String,
    val shortBadge: String,
    val isoCode: String
) {
    ENGLISH("English", "EN", "en"),
    TURKISH("Turkish", "TR", "tr"),
    ARABIC("Arabic", "AR", "ar"),
    SPANISH("Spanish", "ES", "es"),
    FRENCH("French", "FR", "fr"),
    GERMAN("German", "DE", "de"),
    PORTUGUESE("Portuguese", "PT", "pt"),
    ITALIAN("Italian", "IT", "it"),
    RUSSIAN("Russian", "RU", "ru")
}

data class TimedSubtitleCue(
    val index: Int,
    val startUs: Long,
    val endUs: Long,
    val text: String
)

object SubtitleCueNormalizer {
    private val ASS_TAG_REGEX = Regex("""\{[^}]*\}""")
    private val HTML_TAG_REGEX = Regex("""</?(?:b|i|u|font|c|v|lang)[^>]*>""", RegexOption.IGNORE_CASE)
    private val LINE_WS_REGEX = Regex("""[ \t]+""")

    fun cleanText(raw: String): String {
        if (raw.isBlank()) return ""
        val cleaned = raw
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace(ASS_TAG_REGEX, "")
            .replace(HTML_TAG_REGEX, "")
        return cleaned.lines()
            .map { line -> LINE_WS_REGEX.replace(line.trim(), " ").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
            .trim()
    }

    /**
     * Enforces strict non-overlapping subtitle intervals:
     * - Cleans ASS positioning / duplicate lines
     * - Merges cues sharing virtually identical start times (< 60ms apart) into one clean block
     * - Caps every earlier cue's `endUs` to `min(endUs, next.startUs)` so a newly appearing subtitle
     *   immediately replaces the previous subtitle with zero on-screen overlap.
     */
    fun normalizeNonOverlapping(cues: List<TimedSubtitleCue>): List<TimedSubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val sorted = cues.mapNotNull { cue ->
            val txt = cleanText(cue.text)
            if (txt.isEmpty() || cue.startUs < 0L) null
            else {
                val safeEnd = if (cue.endUs > cue.startUs) cue.endUs else cue.startUs + 3_500_000L
                cue.copy(endUs = safeEnd, text = txt)
            }
        }.sortedWith(compareBy<TimedSubtitleCue> { it.startUs }.thenBy { it.endUs })

        if (sorted.isEmpty()) return emptyList()

        // 1. Merge cues starting at virtually the same instant (< 60ms) into a single cue
        val merged = ArrayList<TimedSubtitleCue>(sorted.size)
        for (cue in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && kotlin.math.abs(cue.startUs - prev.startUs) < 60_000L) {
                val combinedText = if (prev.text == cue.text) {
                    prev.text
                } else {
                    (prev.text.lines() + cue.text.lines())
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .joinToString("\n")
                }
                merged[merged.lastIndex] = prev.copy(
                    endUs = maxOf(prev.endUs, cue.endUs),
                    text = combinedText
                )
            } else {
                merged.add(cue)
            }
        }

        // 2. Clamp each cue's endUs to the next cue's startUs so previous subtitles disappear on new cue arrival
        val out = ArrayList<TimedSubtitleCue>(merged.size)
        for (i in merged.indices) {
            val cur = merged[i]
            val next = merged.getOrNull(i + 1)
            val clampedEnd = if (next != null) {
                minOf(cur.endUs, next.startUs)
            } else {
                cur.endUs
            }
            if (clampedEnd > cur.startUs) {
                out.add(cur.copy(index = out.size, endUs = clampedEnd))
            }
        }
        return out
    }
}

/**
 * Thread-safe capture store for Media3 CuesWithTiming parsed directly during stream demuxing.
 * Preserves exact start/end microsecond timestamps and enforces zero overlap across consecutive cues.
 */
class LiveCueCaptureBuffer {
    private val lock = Any()
    private val cueMap = TreeMap<Long, TimedSubtitleCue>()
    private var openCueStartUs: Long = -1L
    private var openCueText: String? = null
    @Volatile
    var version: Int = 0
        private set

    fun clear() {
        synchronized(lock) {
            cueMap.clear()
            openCueStartUs = -1L
            openCueText = null
            version++
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun onCuesParsed(cuesWithTiming: CuesWithTiming) {
        val startUs = cuesWithTiming.startTimeUs
        if (startUs < 0L) return
        val combinedText = cuesWithTiming.cues
            .mapNotNull { cue: Cue -> cue.text?.toString()?.let { SubtitleCueNormalizer.cleanText(it) } }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
            .trim()

        synchronized(lock) {
            val pendingText = openCueText
            if (openCueStartUs in 0L until startUs && !pendingText.isNullOrEmpty()) {
                val cappedEnd = minOf(startUs, openCueStartUs + 5_000_000L)
                putCueLocked(openCueStartUs, cappedEnd, pendingText)
                openCueStartUs = -1L
                openCueText = null
            }

            if (combinedText.isEmpty()) {
                // Explicit empty cue clears/closes any earlier extending cue at startUs
                closeOverlappingBeforeLocked(startUs)
                openCueStartUs = -1L
                openCueText = null
                return
            }

            val durUs = cuesWithTiming.durationUs
            if (durUs > 0L && durUs != Long.MIN_VALUE + 1L) {
                putCueLocked(startUs, startUs + durUs, combinedText)
            } else {
                closeOverlappingBeforeLocked(startUs)
                openCueStartUs = startUs
                openCueText = combinedText
            }
        }
    }

    fun onSimpleCue(startUs: Long, text: String) {
        val clean = SubtitleCueNormalizer.cleanText(text)
        if (startUs < 0L || clean.isEmpty()) return
        synchronized(lock) {
            val pendingText = openCueText
            if (openCueStartUs in 0L until startUs && !pendingText.isNullOrEmpty() && pendingText != clean) {
                val cappedEnd = minOf(startUs, openCueStartUs + 5_000_000L)
                putCueLocked(openCueStartUs, cappedEnd, pendingText)
            }
            putCueLocked(startUs, startUs + 4_500_000L, clean)
            openCueStartUs = -1L
            openCueText = null
        }
    }

    private fun closeOverlappingBeforeLocked(startUs: Long) {
        val lower = cueMap.lowerEntry(startUs) ?: return
        val prev = lower.value
        if (prev.endUs > startUs) {
            cueMap[lower.key] = prev.copy(endUs = startUs)
            version++
        }
    }

    private fun putCueLocked(startUs: Long, endUs: Long, text: String) {
        if (endUs <= startUs || text.isBlank()) return
        closeOverlappingBeforeLocked(startUs)
        val existing = cueMap[startUs]
        val finalText = if (existing == null || existing.text == text) {
            text
        } else {
            (existing.text.lines() + text.lines()).distinct().joinToString("\n")
        }
        val nextKey = cueMap.higherKey(startUs)
        val clampedEnd = if (nextKey != null) minOf(endUs, nextKey) else endUs
        if (clampedEnd > startUs) {
            cueMap[startUs] = TimedSubtitleCue(index = 0, startUs = startUs, endUs = clampedEnd, text = finalText)
            version++
        }
    }

    fun snapshotAll(): List<TimedSubtitleCue> {
        synchronized(lock) {
            val out = ArrayList<TimedSubtitleCue>(cueMap.size + 1)
            var idx = 0
            for ((_, cue) in cueMap) {
                out.add(cue.copy(index = idx++))
            }
            val openText = openCueText
            if (openCueStartUs >= 0L && !openText.isNullOrEmpty()) {
                out.add(
                    TimedSubtitleCue(
                        index = idx,
                        startUs = openCueStartUs,
                        endUs = openCueStartUs + 4_000_000L,
                        text = openText
                    )
                )
            }
            return SubtitleCueNormalizer.normalizeNonOverlapping(out)
        }
    }

    fun count(): Int {
        synchronized(lock) {
            var total = cueMap.size
            if (openCueStartUs >= 0L && !openCueText.isNullOrEmpty()) total++
            return total
        }
    }
}
