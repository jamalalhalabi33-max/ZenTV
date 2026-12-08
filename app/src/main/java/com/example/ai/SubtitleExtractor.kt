package com.example.ai

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.example.player.VodStreamMetadata
import com.example.player.VodSubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class ExtractionSource {
    EXTERNAL_URL,
    HLS_PLAYLIST,
    DIRECT_SUBTITLE_URL,
    MP4_RANGE,
    MKV_RANGE,
    CONTAINER_DEMUX,
    LIVE_BUFFER
}

data class SubtitleExtractionResult(
    val cues: List<TimedSubtitleCue>,
    val source: ExtractionSource
)

/**
 * Extracts full subtitle tracks with exact microsecond timestamps WITHOUT requiring ExoPlayer to buffer
 * the entire video and WITHOUT issuing competing HEAD requests on single-token IPTV streams:
 * 1) Explicit external subtitle file (.srt / .vtt / .ass)
 * 2) HLS (.m3u8) subtitle renditions & parallel WebVTT segment fetches (best source language priority)
 * 3) Direct .srt / .vtt / .ass / .ssa URLs
 * 4) Full-movie HTTP Range MP4 (`moov` + `tx3g`/`wvtt`/`text` chunks) regardless of file size
 * 5) Full-movie HTTP Range MKV (`Tracks` + `Cues` + subtitle blocks) or fast bounded MKV header-skip scan
 * 6) Local URI or small progressive HTTP stream (<= 64MB) via Media3 Extractors
 * 7) Live demuxed CuesWithTiming buffer fallback
 */
@OptIn(UnstableApi::class)
object SubtitleExtractor {
    private const val TAG = "SubtitleExtractor"
    private const val MAX_DIRECT_DEMUX_BYTES = 64L * 1024L * 1024L
    private const val MAX_MKV_STREAM_SCAN_BYTES = 200L * 1024L * 1024L
    private const val PROBE_RANGE_BYTES = 65_536
    private const val MKV_HEADER_PROBE_BYTES = 262_144
    private const val MAX_MOOV_BYTES = 32L * 1024L * 1024L
    private const val MAX_MKV_METADATA_BYTES = 8L * 1024L * 1024L
    private const val MAX_CONCURRENT_RANGE_REQUESTS = 6
    private const val MAX_CONCURRENT_HLS_SEGMENTS = 4
    private const val MAX_MP4_RANGE_GROUPS = 2_400

    private val ASS_OVERRIDE_REGEX = Regex("""\{[^}]*\}""")
    private val HTML_TAG_REGEX = Regex("""</?(?:b|i|u|font|c|v|lang)[^>]*>""", RegexOption.IGNORE_CASE)
    private val VTT_TIMING_REGEX = Regex(
        """(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{3})"""
    )
    private val HLS_SUB_LINE_REGEX = Regex("""#EXT-X-MEDIA:.*TYPE=SUBTITLES.*""", RegexOption.IGNORE_CASE)
    private val HLS_ATTR_REGEX = Regex("""([A-Z0-9-]+)=("([^"]*)"|([^,]*))""")

    /**
     * Scores candidate source subtitle tracks so easier-to-translate, high-resource languages
     * (English > Spanish > French > German > Portuguese > Italian > Dutch > Turkish > Arabic > others)
     * are fetched first, while avoiding forced/SDH-only tracks when full tracks exist.
     */
    fun languagePriorityScore(langCode: String?, titleOrLabel: String? = null): Int {
        val codeClean = langCode?.trim()?.lowercase(Locale.US).orEmpty()
        val labelClean = titleOrLabel?.trim()?.lowercase(Locale.US).orEmpty()
        val baseSubtag = codeClean.substringBefore('-').substringBefore('_')

        val baseScore = when {
            baseSubtag in setOf("en", "eng", "enm") -> 100
            baseSubtag in setOf("es", "spa", "lat") -> 90
            baseSubtag in setOf("fr", "fra", "fre") -> 80
            baseSubtag in setOf("de", "deu", "ger") -> 75
            baseSubtag in setOf("pt", "por") -> 70
            baseSubtag in setOf("it", "ita") -> 65
            baseSubtag in setOf("nl", "nld", "dut") -> 60
            baseSubtag in setOf("tr", "tur") -> 55
            baseSubtag in setOf("ar", "ara") -> 50
            codeClean.isNotEmpty() && codeClean != "und" && codeClean != "unknown" && codeClean != "null" -> 30
            labelClean.contains("english") -> 100
            labelClean.contains("spanish") || labelClean.contains("español") || labelClean.contains("espanol") ||
                labelClean.contains("castellano") || labelClean.contains("latino") -> 90
            labelClean.contains("french") || labelClean.contains("français") || labelClean.contains("francais") -> 80
            labelClean.contains("german") || labelClean.contains("deutsch") -> 75
            labelClean.contains("portuguese") || labelClean.contains("português") || labelClean.contains("portugues") -> 70
            labelClean.contains("italian") || labelClean.contains("italiano") -> 65
            labelClean.contains("dutch") || labelClean.contains("nederlands") -> 60
            labelClean.contains("turkish") || labelClean.contains("türkçe") || labelClean.contains("turkce") -> 55
            labelClean.contains("arabic") || labelClean.contains("عربي") || labelClean.contains("العربية") -> 50
            else -> 10
        }

        val isForced = labelClean.contains("forced")
        return when {
            isForced -> baseScore - 3
            labelClean.isNotEmpty() -> baseScore + 1
            else -> baseScore
        }
    }

    fun selectBestSourceSubtitleTrack(tracks: List<VodSubtitleTrack>): VodSubtitleTrack? {
        val textTracks = tracks.filter { !it.isBitmapBased }
        if (textTracks.isEmpty()) return null
        return textTracks.sortedWith(
            compareByDescending<VodSubtitleTrack> {
                languagePriorityScore(it.languageCode, it.displayTitle)
            }
                .thenByDescending { it.isSelected }
                .thenBy { it.groupIndex }
                .thenBy { it.trackIndex }
        ).firstOrNull()
    }

    suspend fun extractAllSubtitles(
        context: Context,
        streamUri: Uri,
        headers: Map<String, String>,
        preferredLanguage: String?,
        externalSubtitleUrl: String?,
        liveBuffer: LiveCueCaptureBuffer,
        httpClient: OkHttpClient,
        streamMetadata: VodStreamMetadata? = null
    ): List<TimedSubtitleCue> {
        return extractAllSubtitlesDetailed(
            context = context,
            streamUri = streamUri,
            headers = headers,
            preferredLanguage = preferredLanguage,
            externalSubtitleUrl = externalSubtitleUrl,
            liveBuffer = liveBuffer,
            httpClient = httpClient,
            streamMetadata = streamMetadata
        ).cues
    }

    suspend fun extractAllSubtitlesDetailed(
        context: Context,
        streamUri: Uri,
        headers: Map<String, String>,
        preferredLanguage: String?,
        externalSubtitleUrl: String?,
        liveBuffer: LiveCueCaptureBuffer,
        httpClient: OkHttpClient,
        streamMetadata: VodStreamMetadata? = null
    ): SubtitleExtractionResult = withContext(Dispatchers.IO) {
        // 1. Explicit external subtitle file (.srt / .vtt / .ass)
        if (!externalSubtitleUrl.isNullOrBlank()) {
            val externalCues = runCatching {
                val raw = fetchTextUrl(httpClient, externalSubtitleUrl, headers)
                parseAnySubtitleText(raw)
            }.getOrDefault(emptyList())
            if (externalCues.isNotEmpty()) {
                return@withContext SubtitleExtractionResult(
                    cues = reindexCues(externalCues),
                    source = ExtractionSource.EXTERNAL_URL
                )
            }
        }

        // Reuse the post-redirect CDN URL passively captured by VodExoPlayerEngine (no competing HEAD!)
        val effectiveUri = streamMetadata?.resolvedUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: streamUri

        val urlLower = effectiveUri.toString().lowercase(Locale.US)
        val origUrlLower = streamUri.toString().lowercase(Locale.US)
        val ctypeLower = streamMetadata?.contentType?.lowercase(Locale.US).orEmpty()

        // 2. HLS master / media playlist WebVTT subtitle extraction (parallel fetch, full movie)
        if (urlLower.contains(".m3u8") ||
            urlLower.contains("extension=m3u8") ||
            urlLower.contains("output=m3u8") ||
            urlLower.contains("/hls/") ||
            origUrlLower.contains(".m3u8") ||
            ctypeLower.contains("mpegurl")
        ) {
            val hlsCues = runCatching {
                extractFromHlsPlaylist(httpClient, effectiveUri.toString(), headers, preferredLanguage)
            }.getOrDefault(emptyList())
            if (hlsCues.isNotEmpty()) {
                return@withContext SubtitleExtractionResult(
                    cues = reindexCues(hlsCues),
                    source = ExtractionSource.HLS_PLAYLIST
                )
            }
        }

        // 3. Direct subtitle URL
        if (urlLower.endsWith(".srt") || urlLower.endsWith(".vtt") ||
            urlLower.endsWith(".ass") || urlLower.endsWith(".ssa")
        ) {
            val directCues = runCatching {
                val raw = fetchTextUrl(httpClient, effectiveUri.toString(), headers)
                parseAnySubtitleText(raw)
            }.getOrDefault(emptyList())
            if (directCues.isNotEmpty()) {
                return@withContext SubtitleExtractionResult(
                    cues = reindexCues(directCues),
                    source = ExtractionSource.DIRECT_SUBTITLE_URL
                )
            }
        }

        // 4. Local URI full demux
        val scheme = effectiveUri.scheme?.lowercase(Locale.US)
        if (scheme == "file" || scheme == "content") {
            val demuxed = runCatching {
                demuxAllTextSubtitles(context, effectiveUri, headers, preferredLanguage, httpClient)
            }.getOrDefault(emptyList())
            if (demuxed.isNotEmpty()) {
                return@withContext SubtitleExtractionResult(
                    cues = reindexCues(demuxed),
                    source = ExtractionSource.CONTAINER_DEMUX
                )
            }
        }

        // 5. Remote HTTP/HTTPS container extraction using initial 64KB Range probe (NO competing HEAD!)
        if (scheme == "http" || scheme == "https") {
            val probe = runCatching {
                probeInitialRange(httpClient, effectiveUri.toString(), headers, streamMetadata)
            }.getOrNull()

            if (probe != null) {
                val headerBytes = probe.bytes
                val totalLength = probe.totalLength
                val isMp4 = isMp4Header(headerBytes) ||
                    urlLower.contains(".mp4") || urlLower.contains(".m4v") || urlLower.contains(".mov") ||
                    ctypeLower.contains("mp4") || ctypeLower.contains("quicktime")
                val isMkv = isMkvHeader(headerBytes) ||
                    urlLower.contains(".mkv") || urlLower.contains(".webm") ||
                    ctypeLower.contains("matroska") || ctypeLower.contains("webm")

                if (probe.supportsRange && isMp4) {
                    val mp4Cues = runCatching {
                        extractFromMp4OverRange(
                            client = httpClient,
                            url = effectiveUri.toString(),
                            headers = headers,
                            totalFileSize = totalLength,
                            preferredLanguage = preferredLanguage,
                            initialProbe = headerBytes
                        )
                    }.getOrElse {
                        Log.w(TAG, "MP4 range subtitle extraction failed: ${it.message}")
                        emptyList()
                    }
                    if (mp4Cues.isNotEmpty()) {
                        return@withContext SubtitleExtractionResult(
                            cues = reindexCues(mp4Cues),
                            source = ExtractionSource.MP4_RANGE
                        )
                    }
                }

                if (probe.supportsRange && isMkv) {
                    val mkvCues = runCatching {
                        extractFromMkvOverRange(
                            client = httpClient,
                            url = effectiveUri.toString(),
                            headers = headers,
                            totalFileSize = totalLength,
                            preferredLanguage = preferredLanguage,
                            initialProbe = headerBytes
                        )
                    }.getOrElse {
                        Log.w(TAG, "MKV range subtitle extraction failed: ${it.message}")
                        emptyList()
                    }
                    if (mkvCues.isNotEmpty()) {
                        return@withContext SubtitleExtractionResult(
                            cues = reindexCues(mkvCues),
                            source = ExtractionSource.MKV_RANGE
                        )
                    }
                }

                // Small remote container (<= 64MB) full demux fallback
                if (totalLength in 1L..MAX_DIRECT_DEMUX_BYTES) {
                    val demuxed = runCatching {
                        demuxAllTextSubtitles(context, effectiveUri, headers, preferredLanguage, httpClient)
                    }.getOrDefault(emptyList())
                    if (demuxed.isNotEmpty()) {
                        return@withContext SubtitleExtractionResult(
                            cues = reindexCues(demuxed),
                            source = ExtractionSource.CONTAINER_DEMUX
                        )
                    }
                }
            }
        }

        // 6. Final fallback: return all captured demuxed cues buffered so far without interrupting playback
        SubtitleExtractionResult(
            cues = reindexCues(liveBuffer.snapshotAll()),
            source = ExtractionSource.LIVE_BUFFER
        )
    }

    // ---------------------------------------------------------------------------------------------
    // HLS Playlist Subtitle Extraction (Prioritizes English > Spanish > etc., Parallel Segment Fetch)
    // ---------------------------------------------------------------------------------------------

    private data class HlsSubtitleRendition(
        val language: String,
        val name: String,
        val url: String
    )

    private suspend fun extractFromHlsPlaylist(
        client: OkHttpClient,
        masterUrl: String,
        headers: Map<String, String>,
        preferredLanguage: String?
    ): List<TimedSubtitleCue> {
        val masterBody = fetchTextUrl(client, masterUrl, headers)
        val candidates = ArrayList<HlsSubtitleRendition>()
        for (line in masterBody.lineSequence()) {
            val trimmed = line.trim()
            if (HLS_SUB_LINE_REGEX.matches(trimmed)) {
                val attrs = parseHlsAttributes(trimmed)
                val uriAttr = attrs["URI"]
                val langAttr = attrs["LANGUAGE"].orEmpty()
                val nameAttr = attrs["NAME"].orEmpty()
                if (!uriAttr.isNullOrBlank()) {
                    candidates.add(
                        HlsSubtitleRendition(
                            language = langAttr,
                            name = nameAttr,
                            url = resolveRelativeUrl(masterUrl, uriAttr)
                        )
                    )
                }
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val chosen = if (!preferredLanguage.isNullOrBlank()) {
            candidates.firstOrNull { it.language.equals(preferredLanguage, ignoreCase = true) }
                ?: candidates.maxByOrNull { languagePriorityScore(it.language, it.name) }
                ?: candidates.first()
        } else {
            candidates.maxByOrNull { languagePriorityScore(it.language, it.name) } ?: candidates.first()
        }

        val subPlaylistBody = fetchTextUrl(client, chosen.url, headers)
        val segmentUrls = ArrayList<String>()
        for (line in subPlaylistBody.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                segmentUrls.add(resolveRelativeUrl(chosen.url, trimmed))
            }
        }
        if (segmentUrls.isEmpty()) {
            return parseAnySubtitleText(subPlaylistBody)
        }

        val semaphore = Semaphore(MAX_CONCURRENT_HLS_SEGMENTS)
        val perSegmentCues = coroutineScope {
            segmentUrls.mapIndexed { idx, segUrl ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val body = runCatching { fetchTextUrl(client, segUrl, headers) }.getOrNull()
                        if (body.isNullOrBlank()) idx to emptyList() else idx to parseVttOrSrtText(body)
                    }
                }
            }.awaitAll()
        }

        val allCues = ArrayList<TimedSubtitleCue>(perSegmentCues.sumOf { it.second.size })
        for ((_, segCues) in perSegmentCues.sortedBy { it.first }) {
            allCues.addAll(segCues)
        }
        return deduplicateAdjacentCues(allCues)
    }

    private fun parseHlsAttributes(line: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (match in HLS_ATTR_REGEX.findAll(line)) {
            val key = match.groupValues[1].uppercase(Locale.US)
            val valQuoted = match.groupValues[3]
            val valRaw = match.groupValues[4]
            map[key] = valQuoted.ifEmpty { valRaw }
        }
        return map
    }

    private fun resolveRelativeUrl(baseUrl: String, rel: String): String {
        return try {
            URI(baseUrl).resolve(rel).toString()
        } catch (_: Exception) {
            rel
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Remote Byte-Range Helpers & Container Sniffing
    // ---------------------------------------------------------------------------------------------

    private data class ProbeResult(
        val bytes: ByteArray,
        val supportsRange: Boolean,
        val totalLength: Long
    )

    private fun probeInitialRange(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        streamMetadata: VodStreamMetadata?
    ): ProbeResult? {
        val req = buildRequest(url, headers).newBuilder()
            .header("Range", "bytes=0-${PROBE_RANGE_BYTES - 1}")
            .build()
        client.newCall(req).execute().use { resp ->
            val code = resp.code
            if (code !in 200..299) return null
            val body = resp.body ?: return null
            val total = parseContentRangeTotal(resp.header("Content-Range"))
                ?: (if (code == 200) resp.header("Content-Length")?.toLongOrNull() else null)
                ?: streamMetadata?.contentLength?.takeIf { it > 0L }
                ?: -1L
            val acceptRanges = code == 206 ||
                resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
            val firstBytes = readBoundedBytes(body.byteStream(), PROBE_RANGE_BYTES)
            return ProbeResult(bytes = firstBytes, supportsRange = acceptRanges, totalLength = total)
        }
    }

    private fun fetchByteRange(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        startInclusive: Long,
        endInclusive: Long
    ): ByteArray {
        require(endInclusive >= startInclusive)
        val expectedLen = (endInclusive - startInclusive + 1L).toInt()
        val req = buildRequest(url, headers).newBuilder()
            .header("Range", "bytes=$startInclusive-$endInclusive")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 206 && resp.code != 200) {
                throw IllegalStateException("Range HTTP ${resp.code}")
            }
            val stream = resp.body?.byteStream() ?: return ByteArray(0)
            if (resp.code == 200 && startInclusive > 0L) {
                skipFully(stream, startInclusive)
            }
            return readBoundedBytes(stream, expectedLen)
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val r = input.read(out, total, maxBytes - total)
            if (r <= 0) break
            total += r
        }
        return if (total == out.size) out else out.copyOf(total)
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val r = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (r <= 0) break
                remaining -= r
            }
        }
    }

    private fun parseContentRangeTotal(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val totalStr = contentRange.substringAfter('/', "").trim()
        return totalStr.toLongOrNull()?.takeIf { it > 0L }
    }

    private fun isMp4Header(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val type = String(bytes, 4, 4, StandardCharsets.US_ASCII)
        return type == "ftyp" || type == "moov" || type == "mdat" || type == "free" || type == "wide"
    }

    private fun isMkvHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x1A.toByte() &&
            bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() &&
            bytes[3] == 0xA3.toByte()
    }

    // ---------------------------------------------------------------------------------------------
    // MP4 Full-Movie HTTP Range Subtitle Extractor (`moov` + `tx3g`/`wvtt`/`text` chunks only)
    // ---------------------------------------------------------------------------------------------

    private data class Mp4Box(
        val type: String,
        val startOffset: Int,
        val payloadStart: Int,
        val endOffset: Int
    )

    private data class Mp4TextTrackInfo(
        val trackIndex: Int,
        val language: String?,
        val formatTag: String,
        val timescale: Long,
        val editOffsetUs: Long,
        val sampleDurations: LongArray,
        val sampleSizes: IntArray,
        val sampleChunks: List<Pair<Long, Int>> // Pair(fileOffset, size)
    )

    private data class Mp4SubtitleSample(
        val fileOffset: Long,
        val size: Int,
        val startUs: Long,
        val endUs: Long
    )

    private data class RangeBatch(
        val startOffset: Long,
        val endOffsetInclusive: Long,
        val samples: List<Mp4SubtitleSample>
    )

    private suspend fun extractFromMp4OverRange(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        totalFileSize: Long,
        preferredLanguage: String?,
        initialProbe: ByteArray
    ): List<TimedSubtitleCue> {
        var boxOffset = 0L
        var moovOffset = -1L
        var moovSize = -1L

        for (hop in 0 until 48) {
            val hdr: ByteArray = if (boxOffset + 16L <= initialProbe.size.toLong()) {
                initialProbe.copyOfRange(boxOffset.toInt(), boxOffset.toInt() + 16)
            } else {
                val endIdx = if (totalFileSize > 0L) minOf(boxOffset + 15L, totalFileSize - 1L) else boxOffset + 15L
                if (endIdx < boxOffset + 7L) break
                fetchByteRange(client, url, headers, boxOffset, endIdx)
            }
            if (hdr.size < 8) break

            val size32 = readUInt32(hdr, 0)
            val type = String(hdr, 4, 4, StandardCharsets.US_ASCII)
            val boxSize = when {
                size32 == 1L && hdr.size >= 16 -> readInt64(hdr, 8)
                size32 == 0L && totalFileSize > boxOffset -> totalFileSize - boxOffset
                else -> size32
            }
            if (boxSize < 8L) break

            if (type == "moov") {
                moovOffset = boxOffset
                moovSize = boxSize
                break
            }
            boxOffset += boxSize
            if (totalFileSize > 0L && boxOffset >= totalFileSize) break
        }

        if (moovOffset < 0L || moovSize !in 16L..MAX_MOOV_BYTES) return emptyList()

        val moovBytes = if (moovOffset + moovSize <= initialProbe.size.toLong()) {
            initialProbe.copyOfRange(moovOffset.toInt(), (moovOffset + moovSize).toInt())
        } else {
            fetchByteRange(client, url, headers, moovOffset, moovOffset + moovSize - 1L)
        }
        if (moovBytes.size < 16) return emptyList()

        val moovEnd = moovBytes.size
        val tracks = parseMp4SubtitleTracks(moovBytes, 8, moovEnd)
        if (tracks.isEmpty()) return emptyList()

        val chosenTrack = if (!preferredLanguage.isNullOrBlank()) {
            tracks.firstOrNull { it.language.equals(preferredLanguage, ignoreCase = true) }
                ?: tracks.maxByOrNull { languagePriorityScore(it.language, null) }
                ?: tracks.first()
        } else {
            tracks.maxByOrNull { languagePriorityScore(it.language, null) } ?: tracks.first()
        }

        val samples = buildMp4SubtitleSampleSchedule(chosenTrack)
        if (samples.isEmpty()) return emptyList()

        val batches = coalesceMp4SampleBatches(samples)
        if (batches.size > MAX_MP4_RANGE_GROUPS) {
            Log.w(TAG, "Skipping MP4 range batch extraction: too many fragmented chunks (${batches.size})")
            return emptyList()
        }

        val semaphore = Semaphore(MAX_CONCURRENT_RANGE_REQUESTS)
        val decodedPerBatch = coroutineScope {
            batches.map { batch ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val chunkBytes = runCatching {
                            fetchByteRange(client, url, headers, batch.startOffset, batch.endOffsetInclusive)
                        }.getOrNull() ?: return@withPermit emptyList()

                        val out = ArrayList<TimedSubtitleCue>(batch.samples.size)
                        for (sample in batch.samples) {
                            val relStart = (sample.fileOffset - batch.startOffset).toInt()
                            val relEnd = relStart + sample.size
                            if (relStart < 0 || relEnd > chunkBytes.size) continue
                            val text = decodeMp4SubtitlePayload(
                                formatTag = chosenTrack.formatTag,
                                payload = chunkBytes,
                                offset = relStart,
                                length = sample.size
                            )
                            if (text.isNotEmpty() && sample.endUs > sample.startUs) {
                                out.add(TimedSubtitleCue(0, sample.startUs, sample.endUs, text))
                            }
                        }
                        out
                    }
                }
            }.awaitAll()
        }

        val flat = ArrayList<TimedSubtitleCue>(samples.size)
        for (part in decodedPerBatch) flat.addAll(part)
        return deduplicateAdjacentCues(flat)
    }

    private fun parseMp4Boxes(data: ByteArray, start: Int, end: Int): List<Mp4Box> {
        val boxes = ArrayList<Mp4Box>()
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readUInt32(data, pos)
            val type = String(data, pos + 4, 4, StandardCharsets.US_ASCII)
            var headerSize = 8
            val boxSize: Long = when {
                size32 == 1L && pos + 16 <= end -> {
                    headerSize = 16
                    readInt64(data, pos + 8)
                }
                size32 == 0L -> (end - pos).toLong()
                else -> size32
            }
            if (boxSize < headerSize) break
            val boxEnd = minOf(end.toLong(), pos.toLong() + boxSize).toInt()
            boxes.add(Mp4Box(type = type, startOffset = pos, payloadStart = pos + headerSize, endOffset = boxEnd))
            if (boxEnd <= pos) break
            pos = boxEnd
        }
        return boxes
    }

    private fun parseMp4SubtitleTracks(moovData: ByteArray, start: Int, end: Int): List<Mp4TextTrackInfo> {
        val rootBoxes = parseMp4Boxes(moovData, start, end)
        val mvhdBox = rootBoxes.firstOrNull { it.type == "mvhd" }
        val movieTimescale = if (mvhdBox != null) parseMvhdTimescale(moovData, mvhdBox.payloadStart, mvhdBox.endOffset) else 1000L

        val result = ArrayList<Mp4TextTrackInfo>()
        var idx = 0
        for (trak in rootBoxes) {
            if (trak.type != "trak") continue
            val trakChildren = parseMp4Boxes(moovData, trak.payloadStart, trak.endOffset)
            val mdia = trakChildren.firstOrNull { it.type == "mdia" } ?: continue
            val mdiaChildren = parseMp4Boxes(moovData, mdia.payloadStart, mdia.endOffset)

            val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" } ?: continue
            val handler = parseHdlrType(moovData, hdlr.payloadStart, hdlr.endOffset)
            if (handler !in setOf("sbtl", "text", "subt")) continue

            val mdhd = mdiaChildren.firstOrNull { it.type == "mdhd" } ?: continue
            val (timescale, langCode) = parseMdhd(moovData, mdhd.payloadStart, mdhd.endOffset)
            if (timescale <= 0L) continue

            val editOffsetUs = trakChildren.firstOrNull { it.type == "edts" }?.let { edts ->
                val elst = parseMp4Boxes(moovData, edts.payloadStart, edts.endOffset).firstOrNull { it.type == "elst" }
                if (elst != null) parseElstInitialOffsetUs(moovData, elst.payloadStart, elst.endOffset, movieTimescale, timescale) else 0L
            } ?: 0L

            val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: continue
            val stbl = parseMp4Boxes(moovData, minf.payloadStart, minf.endOffset).firstOrNull { it.type == "stbl" } ?: continue
            val stblBoxes = parseMp4Boxes(moovData, stbl.payloadStart, stbl.endOffset)

            val stsd = stblBoxes.firstOrNull { it.type == "stsd" } ?: continue
            val formatTag = parseStsdFirstFormat(moovData, stsd.payloadStart, stsd.endOffset) ?: continue
            if (formatTag !in setOf("tx3g", "wvtt", "text")) continue

            val stts = stblBoxes.firstOrNull { it.type == "stts" } ?: continue
            val stsc = stblBoxes.firstOrNull { it.type == "stsc" } ?: continue
            val stsz = stblBoxes.firstOrNull { it.type == "stsz" } ?: continue
            val stco = stblBoxes.firstOrNull { it.type == "stco" }
            val co64 = stblBoxes.firstOrNull { it.type == "co64" }

            val chunkOffsets = when {
                co64 != null -> parseCo64(moovData, co64.payloadStart, co64.endOffset)
                stco != null -> parseStco(moovData, stco.payloadStart, stco.endOffset)
                else -> continue
            }
            val sampleSizes = parseStsz(moovData, stsz.payloadStart, stsz.endOffset)
            val sampleDurations = parseStts(moovData, stts.payloadStart, stts.endOffset, sampleSizes.size)
            val chunkSamplePairs = mapMp4SamplesToOffsets(
                moovData = moovData,
                stsc = stsc,
                chunkOffsets = chunkOffsets,
                sampleSizes = sampleSizes
            )

            if (chunkSamplePairs.isNotEmpty()) {
                result.add(
                    Mp4TextTrackInfo(
                        trackIndex = idx++,
                        language = langCode,
                        formatTag = formatTag,
                        timescale = timescale,
                        editOffsetUs = editOffsetUs,
                        sampleDurations = sampleDurations,
                        sampleSizes = sampleSizes,
                        sampleChunks = chunkSamplePairs
                    )
                )
            }
        }
        return result
    }

    private fun parseMvhdTimescale(data: ByteArray, start: Int, end: Int): Long {
        if (start + 16 > end) return 1000L
        val version = data[start].toInt() and 0xFF
        val tsOffset = if (version == 1) start + 20 else start + 12
        if (tsOffset + 4 > end) return 1000L
        return readUInt32(data, tsOffset).coerceAtLeast(1L)
    }

    private fun parseHdlrType(data: ByteArray, start: Int, end: Int): String? {
        if (start + 12 > end) return null
        return String(data, start + 8, 4, StandardCharsets.US_ASCII)
    }

    private fun parseMdhd(data: ByteArray, start: Int, end: Int): Pair<Long, String?> {
        if (start + 24 > end) return 0L to null
        val version = data[start].toInt() and 0xFF
        val tsOffset = if (version == 1) start + 20 else start + 12
        val langOffset = if (version == 1) start + 28 else start + 20
        if (langOffset + 2 > end) return 0L to null
        val timescale = readUInt32(data, tsOffset)
        val langBits = ((data[langOffset].toInt() and 0xFF) shl 8) or (data[langOffset + 1].toInt() and 0xFF)
        val c1 = ((langBits shr 10) and 0x1F) + 0x60
        val c2 = ((langBits shr 5) and 0x1F) + 0x60
        val c3 = (langBits and 0x1F) + 0x60
        val lang = if (c1 in 'a'.code..'z'.code && c2 in 'a'.code..'z'.code && c3 in 'a'.code..'z'.code) {
            String(charArrayOf(c1.toChar(), c2.toChar(), c3.toChar()))
        } else {
            null
        }
        return timescale to lang
    }

    private fun parseElstInitialOffsetUs(
        data: ByteArray,
        start: Int,
        end: Int,
        movieTimescale: Long,
        mediaTimescale: Long
    ): Long {
        if (start + 8 > end) return 0L
        val version = data[start].toInt() and 0xFF
        val count = readUInt32(data, start + 4).toInt()
        if (count <= 0) return 0L
        val entryStart = start + 8
        val entrySize = if (version == 1) 20 else 12
        if (entryStart + entrySize > end) return 0L

        val segDur: Long
        val mediaTime: Long
        if (version == 1) {
            segDur = readInt64(data, entryStart)
            mediaTime = readInt64(data, entryStart + 8)
        } else {
            segDur = readUInt32(data, entryStart)
            mediaTime = readInt32(data, entryStart + 4).toLong()
        }
        return when {
            mediaTime == -1L && movieTimescale > 0L -> (segDur * 1_000_000L) / movieTimescale
            mediaTime > 0L && mediaTimescale > 0L -> -((mediaTime * 1_000_000L) / mediaTimescale)
            else -> 0L
        }
    }

    private fun parseStsdFirstFormat(data: ByteArray, start: Int, end: Int): String? {
        if (start + 16 > end) return null
        return String(data, start + 12, 4, StandardCharsets.US_ASCII)
    }

    private fun parseStco(data: ByteArray, start: Int, end: Int): LongArray {
        if (start + 8 > end) return LongArray(0)
        val count = readUInt32(data, start + 4).toInt().coerceAtMost((end - start - 8) / 4)
        val offsets = LongArray(count)
        var p = start + 8
        for (i in 0 until count) {
            offsets[i] = readUInt32(data, p)
            p += 4
        }
        return offsets
    }

    private fun parseCo64(data: ByteArray, start: Int, end: Int): LongArray {
        if (start + 8 > end) return LongArray(0)
        val count = readUInt32(data, start + 4).toInt().coerceAtMost((end - start - 8) / 8)
        val offsets = LongArray(count)
        var p = start + 8
        for (i in 0 until count) {
            offsets[i] = readInt64(data, p)
            p += 8
        }
        return offsets
    }

    private fun parseStsz(data: ByteArray, start: Int, end: Int): IntArray {
        if (start + 12 > end) return IntArray(0)
        val constSize = readUInt32(data, start + 4).toInt()
        val count = readUInt32(data, start + 8).toInt().coerceIn(0, 100_000)
        if (constSize > 0) {
            return IntArray(count) { constSize }
        }
        val available = ((end - start - 12) / 4).coerceAtLeast(0)
        val actualCount = minOf(count, available)
        val sizes = IntArray(actualCount)
        var p = start + 12
        for (i in 0 until actualCount) {
            sizes[i] = readUInt32(data, p).toInt()
            p += 4
        }
        return sizes
    }

    private fun parseStts(data: ByteArray, start: Int, end: Int, totalSamples: Int): LongArray {
        val durations = LongArray(totalSamples)
        if (start + 8 > end) return durations
        val entryCount = readUInt32(data, start + 4).toInt().coerceAtMost((end - start - 8) / 8)
        var p = start + 8
        var idx = 0
        for (e in 0 until entryCount) {
            val sCount = readUInt32(data, p).toInt()
            val sDelta = readUInt32(data, p + 4)
            p += 8
            for (k in 0 until sCount) {
                if (idx >= totalSamples) return durations
                durations[idx++] = sDelta
            }
        }
        return durations
    }

    private fun mapMp4SamplesToOffsets(
        moovData: ByteArray,
        stsc: Mp4Box,
        chunkOffsets: LongArray,
        sampleSizes: IntArray
    ): List<Pair<Long, Int>> {
        if (chunkOffsets.isEmpty() || sampleSizes.isEmpty()) return emptyList()
        if (stsc.payloadStart + 8 > stsc.endOffset) return emptyList()
        val entryCount = readUInt32(moovData, stsc.payloadStart + 4)
            .toInt()
            .coerceAtMost((stsc.endOffset - stsc.payloadStart - 8) / 12)
        if (entryCount <= 0) return emptyList()

        val firstChunks = IntArray(entryCount)
        val samplesPerChunk = IntArray(entryCount)
        var p = stsc.payloadStart + 8
        for (i in 0 until entryCount) {
            firstChunks[i] = readUInt32(moovData, p).toInt()
            samplesPerChunk[i] = readUInt32(moovData, p + 4).toInt()
            p += 12
        }

        val out = ArrayList<Pair<Long, Int>>(sampleSizes.size)
        var sampleIdx = 0
        var runIdx = 0
        for (chunkIdx in chunkOffsets.indices) {
            val oneBasedChunk = chunkIdx + 1
            while (runIdx + 1 < entryCount && oneBasedChunk >= firstChunks[runIdx + 1]) {
                runIdx++
            }
            val countInChunk = samplesPerChunk[runIdx]
            var curOffset = chunkOffsets[chunkIdx]
            for (s in 0 until countInChunk) {
                if (sampleIdx >= sampleSizes.size) break
                val sz = sampleSizes[sampleIdx]
                out.add(curOffset to sz)
                curOffset += sz.toLong()
                sampleIdx++
            }
            if (sampleIdx >= sampleSizes.size) break
        }
        return out
    }

    private fun buildMp4SubtitleSampleSchedule(track: Mp4TextTrackInfo): List<Mp4SubtitleSample> {
        val out = ArrayList<Mp4SubtitleSample>(track.sampleChunks.size)
        var curTick = 0L
        val count = minOf(track.sampleChunks.size, track.sampleDurations.size)
        for (i in 0 until count) {
            val durTicks = track.sampleDurations[i].coerceAtLeast(0L)
            val (offset, size) = track.sampleChunks[i]
            val startUs = ((curTick * 1_000_000L) / track.timescale + track.editOffsetUs).coerceAtLeast(0L)
            val endUs = (((curTick + durTicks) * 1_000_000L) / track.timescale + track.editOffsetUs).coerceAtLeast(startUs)
            curTick += durTicks
            // Skip 2-byte keepalive empty samples for tx3g/text while preserving exact timeline progression
            val minMeaningfulBytes = if (track.formatTag == "tx3g" || track.formatTag == "text") 3 else 8
            if (size >= minMeaningfulBytes && durTicks > 0L) {
                out.add(Mp4SubtitleSample(fileOffset = offset, size = size, startUs = startUs, endUs = endUs))
            }
        }
        return out
    }

    private fun coalesceMp4SampleBatches(samples: List<Mp4SubtitleSample>): List<RangeBatch> {
        if (samples.isEmpty()) return emptyList()
        val sorted = samples.sortedBy { it.fileOffset }
        val maxGap = 32L * 1024L
        val maxBatchSpan = 1024L * 1024L

        val batches = ArrayList<RangeBatch>()
        var batchStart = sorted[0].fileOffset
        var batchEnd = sorted[0].fileOffset + sorted[0].size - 1L
        var currentList = ArrayList<Mp4SubtitleSample>()
        currentList.add(sorted[0])

        for (i in 1 until sorted.size) {
            val s = sorted[i]
            val sEnd = s.fileOffset + s.size - 1L
            val gap = s.fileOffset - batchEnd - 1L
            val span = sEnd - batchStart + 1L
            if (gap <= maxGap && span <= maxBatchSpan) {
                batchEnd = maxOf(batchEnd, sEnd)
                currentList.add(s)
            } else {
                batches.add(RangeBatch(batchStart, batchEnd, currentList))
                batchStart = s.fileOffset
                batchEnd = sEnd
                currentList = ArrayList()
                currentList.add(s)
            }
        }
        batches.add(RangeBatch(batchStart, batchEnd, currentList))
        return batches
    }

    private fun decodeMp4SubtitlePayload(
        formatTag: String,
        payload: ByteArray,
        offset: Int,
        length: Int
    ): String {
        if (length <= 0) return ""
        return when (formatTag) {
            "tx3g", "text" -> {
                if (length < 2) return ""
                val textLen = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
                if (textLen <= 0 || 2 + textLen > length) return ""
                val rawText = String(payload, offset + 2, textLen, StandardCharsets.UTF_8)
                cleanSubtitleLine(rawText)
            }
            "wvtt" -> {
                val subBoxes = parseMp4Boxes(payload, offset, offset + length)
                val vttc = subBoxes.firstOrNull { it.type == "vttc" } ?: return ""
                val vttcInner = parseMp4Boxes(payload, vttc.payloadStart, vttc.endOffset)
                val payl = vttcInner.firstOrNull { it.type == "payl" } ?: return ""
                val paylLen = payl.endOffset - payl.payloadStart
                if (paylLen <= 0) return ""
                cleanSubtitleLine(String(payload, payl.payloadStart, paylLen, StandardCharsets.UTF_8))
            }
            else -> ""
        }
    }

    // ---------------------------------------------------------------------------------------------
    // MKV / WebM Full-Movie Subtitle Extractor (Tracks + Cues + Block Payloads)
    // ---------------------------------------------------------------------------------------------

    private const val MKV_ID_EBML = 0x1A45DFA3L
    private const val MKV_ID_SEGMENT = 0x18538067L
    private const val MKV_ID_SEEK_HEAD = 0x114D9B74L
    private const val MKV_ID_SEEK = 0x4DBBL
    private const val MKV_ID_SEEK_ID = 0x53ABL
    private const val MKV_ID_SEEK_POSITION = 0x53ACL
    private const val MKV_ID_INFO = 0x1549A966L
    private const val MKV_ID_TIMESTAMP_SCALE = 0x2AD7B1L
    private const val MKV_ID_TRACKS = 0x1654AE6BL
    private const val MKV_ID_TRACK_ENTRY = 0xAEL
    private const val MKV_ID_TRACK_NUMBER = 0xD7L
    private const val MKV_ID_TRACK_TYPE = 0x83L
    private const val MKV_ID_TRACK_NAME = 0x536EL
    private const val MKV_ID_TRACK_LANG = 0x22B59CL
    private const val MKV_ID_TRACK_LANG_BCP47 = 0x22B59DL
    private const val MKV_ID_CODEC_ID = 0x86L
    private const val MKV_ID_DEFAULT_DURATION = 0x23E383L
    private const val MKV_ID_CUES = 0x1C53BB6BL
    private const val MKV_ID_CUE_POINT = 0xBBL
    private const val MKV_ID_CUE_TIME = 0xB3L
    private const val MKV_ID_CUE_TRACK_POSITIONS = 0xB7L
    private const val MKV_ID_CUE_TRACK = 0xF7L
    private const val MKV_ID_CUE_CLUSTER_POS = 0xF1L
    private const val MKV_ID_CUE_REL_POS = 0xF0L
    private const val MKV_ID_CLUSTER = 0x1F43B675L
    private const val MKV_ID_CLUSTER_TIMESTAMP = 0xE7L
    private const val MKV_ID_SIMPLE_BLOCK = 0xA3L
    private const val MKV_ID_BLOCK_GROUP = 0xA0L
    private const val MKV_ID_BLOCK = 0xA1L
    private const val MKV_ID_BLOCK_DURATION = 0x9BL

    private data class MkvSubTrack(
        val trackNumber: Long,
        val language: String?,
        val name: String,
        val codecId: String,
        val defaultDurationNs: Long
    )

    private data class MkvCueLocation(
        val timecodeTicks: Long,
        val clusterRelOffset: Long,
        val relativeOffsetInCluster: Long?
    )

    private suspend fun extractFromMkvOverRange(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        totalFileSize: Long,
        preferredLanguage: String?,
        initialProbe: ByteArray
    ): List<TimedSubtitleCue> {
        val probeLen = if (totalFileSize > 0L) minOf(MKV_HEADER_PROBE_BYTES.toLong(), totalFileSize).toInt() else MKV_HEADER_PROBE_BYTES
        val headBuf = if (initialProbe.size >= probeLen) {
            initialProbe
        } else {
            fetchByteRange(client, url, headers, 0L, probeLen.toLong() - 1L)
        }

        // 1. Parse EBML header & Segment start
        var pos = 0
        val ebmlId = readEbmlVintId(headBuf, pos) ?: return emptyList()
        pos += ebmlId.second
        val ebmlSize = readEbmlVintSize(headBuf, pos) ?: return emptyList()
        pos += ebmlSize.second + ebmlSize.first.toInt()
        if (ebmlId.first != MKV_ID_EBML || pos >= headBuf.size) return emptyList()

        val segId = readEbmlVintId(headBuf, pos) ?: return emptyList()
        if (segId.first != MKV_ID_SEGMENT) return emptyList()
        pos += segId.second
        val segSize = readEbmlVintSize(headBuf, pos) ?: return emptyList()
        val segmentDataOffset = (pos + segSize.second).toLong()
        val segmentEndOffset = if (segSize.first >= 0L) {
            segmentDataOffset + segSize.first
        } else if (totalFileSize > 0L) {
            totalFileSize
        } else {
            Long.MAX_VALUE
        }

        var timestampScaleNs = 1_000_000L
        val tracks = ArrayList<MkvSubTrack>()
        val seekOffsets = HashMap<Long, Long>() // elementId -> segment-relative offset
        var inlineCuesBytes: ByteArray? = null
        var firstClusterAbsOffset = -1L

        var scanPos = segmentDataOffset.toInt()
        while (scanPos + 4 < headBuf.size) {
            val elemId = readEbmlVintId(headBuf, scanPos) ?: break
            val elemSize = readEbmlVintSize(headBuf, scanPos + elemId.second) ?: break
            val payloadStart = scanPos + elemId.second + elemSize.second
            val elemLen = elemSize.first
            if (elemId.first == MKV_ID_CLUSTER) {
                firstClusterAbsOffset = scanPos.toLong()
                break
            }
            if (elemLen < 0L || payloadStart + elemLen > headBuf.size) break
            val payloadEnd = payloadStart + elemLen.toInt()
            when (elemId.first) {
                MKV_ID_SEEK_HEAD -> parseMkvSeekHead(headBuf, payloadStart, payloadEnd, seekOffsets)
                MKV_ID_INFO -> timestampScaleNs = parseMkvInfoTimestampScale(headBuf, payloadStart, payloadEnd)
                MKV_ID_TRACKS -> tracks.addAll(parseMkvSubtitleTracks(headBuf, payloadStart, payloadEnd))
                MKV_ID_CUES -> inlineCuesBytes = headBuf.copyOfRange(payloadStart, payloadEnd)
            }
            scanPos = payloadEnd
        }

        // Fetch Info or Tracks remotely via SeekHead if they weren't inside initial 256KB
        if (tracks.isEmpty()) {
            val tracksRel = seekOffsets[MKV_ID_TRACKS]
            if (tracksRel != null && tracksRel > 0L) {
                val absStart = segmentDataOffset + tracksRel
                val bytes = fetchMkvElementPayload(client, url, headers, absStart, MAX_MKV_METADATA_BYTES)
                if (bytes != null) {
                    tracks.addAll(parseMkvSubtitleTracks(bytes, 0, bytes.size))
                }
            }
        }
        if (tracks.isEmpty()) return emptyList()

        if (timestampScaleNs == 1_000_000L) {
            seekOffsets[MKV_ID_INFO]?.takeIf { it > 0L }?.let { infoRel ->
                val absStart = segmentDataOffset + infoRel
                fetchMkvElementPayload(client, url, headers, absStart, 1024L * 1024L)?.let { bytes ->
                    timestampScaleNs = parseMkvInfoTimestampScale(bytes, 0, bytes.size)
                }
            }
        }

        val chosenTrack = if (!preferredLanguage.isNullOrBlank()) {
            tracks.firstOrNull { it.language.equals(preferredLanguage, ignoreCase = true) }
                ?: tracks.maxByOrNull { languagePriorityScore(it.language, it.name) }
                ?: tracks.first()
        } else {
            tracks.maxByOrNull { languagePriorityScore(it.language, it.name) } ?: tracks.first()
        }

        // Look up Cues (inline or via SeekHead)
        val cuesPayload = inlineCuesBytes ?: seekOffsets[MKV_ID_CUES]?.takeIf { it > 0L }?.let { cueRel ->
            fetchMkvElementPayload(client, url, headers, segmentDataOffset + cueRel, MAX_MKV_METADATA_BYTES)
        }

        if (cuesPayload != null) {
            val cueLocations = parseMkvCuesForTrack(cuesPayload, chosenTrack.trackNumber)
            if (cueLocations.isNotEmpty()) {
                return extractMkvSubtitlesViaCueLocations(
                    client = client,
                    url = url,
                    headers = headers,
                    segmentDataOffset = segmentDataOffset,
                    segmentEndOffset = segmentEndOffset,
                    timestampScaleNs = timestampScaleNs,
                    track = chosenTrack,
                    locations = cueLocations
                )
            }
        }

        // Bounded fallback for MKVs without subtitle entries in Cues (<= 200MB):
        // Streams clusters while immediately skipping video/audio payloads with zero decoding!
        if (totalFileSize in 1L..MAX_MKV_STREAM_SCAN_BYTES && firstClusterAbsOffset > 0L) {
            return scanMkvClustersSequentialSkippingMedia(
                client = client,
                url = url,
                headers = headers,
                startOffset = firstClusterAbsOffset,
                endOffset = totalFileSize,
                timestampScaleNs = timestampScaleNs,
                track = chosenTrack
            )
        }

        return emptyList()
    }

    private fun fetchMkvElementPayload(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        elementStartAbs: Long,
        maxPayloadBytes: Long
    ): ByteArray? {
        val hdr = fetchByteRange(client, url, headers, elementStartAbs, elementStartAbs + 31L)
        val id = readEbmlVintId(hdr, 0) ?: return null
        val size = readEbmlVintSize(hdr, id.second) ?: return null
        val payloadLen = size.first
        if (payloadLen !in 1L..maxPayloadBytes) return null
        val payloadStart = elementStartAbs + id.second + size.second
        val alreadyRead = (hdr.size - (id.second + size.second)).coerceAtLeast(0)
        if (alreadyRead >= payloadLen.toInt()) {
            return hdr.copyOfRange(id.second + size.second, id.second + size.second + payloadLen.toInt())
        }
        return fetchByteRange(client, url, headers, payloadStart, payloadStart + payloadLen - 1L)
    }

    private suspend fun extractMkvSubtitlesViaCueLocations(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        segmentDataOffset: Long,
        segmentEndOffset: Long,
        timestampScaleNs: Long,
        track: MkvSubTrack,
        locations: List<MkvCueLocation>
    ): List<TimedSubtitleCue> {
        val uniqueClusterOffsets = locations.map { it.clusterRelOffset }.distinct().sorted()
        val semaphore = Semaphore(MAX_CONCURRENT_RANGE_REQUESTS)

        // First read the top header (~128 bytes) of every indexed cluster in parallel to get exact ClusterTimestamp,
        // and if CueRelativePosition is missing or clusters are small, fetch bounded 4KB slices around each subtitle block.
        val extractedParts = coroutineScope {
            uniqueClusterOffsets.map { clusterRel ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val clusterAbs = segmentDataOffset + clusterRel
                        val clusterHeaderProbe = runCatching {
                            val endPos = minOf(clusterAbs + 4095L, segmentEndOffset - 1L)
                            fetchByteRange(client, url, headers, clusterAbs, endPos)
                        }.getOrNull() ?: return@withPermit emptyList()

                        val cuesForCluster = locations.filter { it.clusterRelOffset == clusterRel }
                        val cuesOut = ArrayList<TimedSubtitleCue>(cuesForCluster.size)

                        val cId = readEbmlVintId(clusterHeaderProbe, 0)
                        val cSize = if (cId != null) readEbmlVintSize(clusterHeaderProbe, cId.second) else null
                        val clusterPayloadStartRel = if (cId != null && cSize != null) cId.second + cSize.second else 0

                        // Extract ClusterTimestamp (usually first child inside Cluster)
                        var clusterTsTicks = cuesForCluster.first().timecodeTicks
                        var p = clusterPayloadStartRel
                        while (p + 4 < minOf(clusterHeaderProbe.size, clusterPayloadStartRel + 64)) {
                            val childId = readEbmlVintId(clusterHeaderProbe, p) ?: break
                            val childSize = readEbmlVintSize(clusterHeaderProbe, p + childId.second) ?: break
                            val childPayload = p + childId.second + childSize.second
                            val len = childSize.first.toInt()
                            if (len < 0 || childPayload + len > clusterHeaderProbe.size) break
                            if (childId.first == MKV_ID_CLUSTER_TIMESTAMP) {
                                clusterTsTicks = readUnsignedIntBigEndian(clusterHeaderProbe, childPayload, len)
                                break
                            }
                            if (childId.first == MKV_ID_SIMPLE_BLOCK || childId.first == MKV_ID_BLOCK_GROUP) break
                            p = childPayload + len
                        }

                        // Parse subtitle blocks that lie inside clusterHeaderProbe OR fetch targeted relative offsets
                        val relOffsetsHandled = HashSet<Long>()
                        parseMkvBlocksInBuffer(
                            buf = clusterHeaderProbe,
                            start = clusterPayloadStartRel,
                            end = clusterHeaderProbe.size,
                            clusterTsTicks = clusterTsTicks,
                            timestampScaleNs = timestampScaleNs,
                            track = track,
                            out = cuesOut,
                            onVisitedAbs = { relInBuf -> relOffsetsHandled.add(relInBuf.toLong()) }
                        )

                        for (loc in cuesForCluster) {
                            val relPos = loc.relativeOffsetInCluster ?: continue
                            val absBlockPos = clusterAbs + clusterPayloadStartRel + relPos
                            if (absBlockPos < clusterAbs + clusterHeaderProbe.size - 32L) continue
                            val sliceEnd = minOf(absBlockPos + 4095L, segmentEndOffset - 1L)
                            val blockBuf = runCatching {
                                fetchByteRange(client, url, headers, absBlockPos, sliceEnd)
                            }.getOrNull() ?: continue
                            parseMkvBlocksInBuffer(
                                buf = blockBuf,
                                start = 0,
                                end = blockBuf.size,
                                clusterTsTicks = clusterTsTicks,
                                timestampScaleNs = timestampScaleNs,
                                track = track,
                                out = cuesOut
                            )
                        }
                        cuesOut
                    }
                }
            }.awaitAll()
        }

        val all = ArrayList<TimedSubtitleCue>()
        for (part in extractedParts) all.addAll(part)
        return deduplicateAdjacentCues(all)
    }

    private fun scanMkvClustersSequentialSkippingMedia(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        startOffset: Long,
        endOffset: Long,
        timestampScaleNs: Long,
        track: MkvSubTrack
    ): List<TimedSubtitleCue> {
        val req = buildRequest(url, headers).newBuilder()
            .header("Range", "bytes=$startOffset-${endOffset - 1L}")
            .build()
        val out = ArrayList<TimedSubtitleCue>()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 206 && resp.code != 200) return emptyList()
            val bis = BufferedInputStream(resp.body?.byteStream() ?: return emptyList(), 65_536)
            if (resp.code == 200 && startOffset > 0L) {
                skipFully(bis, startOffset)
            }
            var currentClusterTsTicks = 0L
            var curBlockDurationTicks = -1L
            var pendingCueStartUs = -1L
            var pendingCueEndUs = -1L
            var pendingCueText: String? = null

            while (true) {
                val id = readEbmlVintIdFromStream(bis) ?: break
                val size = readEbmlVintSizeFromStream(bis) ?: break
                when (id) {
                    MKV_ID_CLUSTER -> {
                        // Enter cluster children directly
                    }
                    MKV_ID_BLOCK_GROUP -> {
                        curBlockDurationTicks = -1L
                        pendingCueText = null
                        // Enter BlockGroup children directly
                    }
                    MKV_ID_CLUSTER_TIMESTAMP -> {
                        val len = size.toInt().coerceIn(0, 8)
                        val buf = readExactFromStream(bis, len) ?: break
                        currentClusterTsTicks = readUnsignedIntBigEndian(buf, 0, len)
                    }
                    MKV_ID_BLOCK_DURATION -> {
                        val len = size.toInt().coerceIn(0, 8)
                        val buf = readExactFromStream(bis, len) ?: break
                        curBlockDurationTicks = readUnsignedIntBigEndian(buf, 0, len)
                        if (pendingCueText != null && pendingCueStartUs >= 0L && curBlockDurationTicks > 0L) {
                            val endUs = pendingCueStartUs + (curBlockDurationTicks * timestampScaleNs) / 1000L
                            out.add(TimedSubtitleCue(0, pendingCueStartUs, endUs, pendingCueText!!))
                            pendingCueText = null
                        }
                    }
                    MKV_ID_BLOCK, MKV_ID_SIMPLE_BLOCK -> {
                        if (size in 4L..262_144L) {
                            val buf = readExactFromStream(bis, size.toInt()) ?: break
                            val parsed = parseMkvBlockPayload(
                                buf = buf,
                                offset = 0,
                                length = buf.size,
                                clusterTsTicks = currentClusterTsTicks,
                                timestampScaleNs = timestampScaleNs,
                                track = track,
                                blockDurationTicks = curBlockDurationTicks
                            )
                            if (parsed != null) {
                                if (id == MKV_ID_BLOCK && curBlockDurationTicks <= 0L) {
                                    // Wait briefly in case BlockDuration appears after Block inside BlockGroup
                                    pendingCueStartUs = parsed.startUs
                                    pendingCueEndUs = parsed.endUs
                                    pendingCueText = parsed.text
                                } else {
                                    out.add(parsed)
                                }
                            }
                        } else if (size > 0L) {
                            skipFully(bis, size)
                        }
                    }
                    else -> {
                        if (pendingCueText != null && pendingCueEndUs > pendingCueStartUs) {
                            out.add(TimedSubtitleCue(0, pendingCueStartUs, pendingCueEndUs, pendingCueText!!))
                            pendingCueText = null
                        }
                        if (size > 0L) skipFully(bis, size)
                    }
                }
            }
            if (pendingCueText != null && pendingCueEndUs > pendingCueStartUs) {
                out.add(TimedSubtitleCue(0, pendingCueStartUs, pendingCueEndUs, pendingCueText!!))
            }
        }
        return deduplicateAdjacentCues(out)
    }

    private fun parseMkvBlocksInBuffer(
        buf: ByteArray,
        start: Int,
        end: Int,
        clusterTsTicks: Long,
        timestampScaleNs: Long,
        track: MkvSubTrack,
        out: ArrayList<TimedSubtitleCue>,
        onVisitedAbs: ((Int) -> Unit)? = null
    ) {
        var p = start
        while (p + 4 < end) {
            val id = readEbmlVintId(buf, p) ?: break
            val sz = readEbmlVintSize(buf, p + id.second) ?: break
            val payloadStart = p + id.second + sz.second
            val elemLen = sz.first
            if (elemLen < 0L || payloadStart + elemLen > end) break
            val payloadEnd = payloadStart + elemLen.toInt()
            onVisitedAbs?.invoke(p)

            when (id.first) {
                MKV_ID_SIMPLE_BLOCK -> {
                    parseMkvBlockPayload(
                        buf = buf,
                        offset = payloadStart,
                        length = elemLen.toInt(),
                        clusterTsTicks = clusterTsTicks,
                        timestampScaleNs = timestampScaleNs,
                        track = track,
                        blockDurationTicks = -1L
                    )?.let { out.add(it) }
                }
                MKV_ID_BLOCK_GROUP -> {
                    var blockStart = -1
                    var blockLen = 0
                    var durTicks = -1L
                    var gp = payloadStart
                    while (gp + 3 < payloadEnd) {
                        val cid = readEbmlVintId(buf, gp) ?: break
                        val csz = readEbmlVintSize(buf, gp + cid.second) ?: break
                        val cp = gp + cid.second + csz.second
                        val clen = csz.first.toInt()
                        if (clen < 0 || cp + clen > payloadEnd) break
                        when (cid.first) {
                            MKV_ID_BLOCK -> {
                                blockStart = cp
                                blockLen = clen
                            }
                            MKV_ID_BLOCK_DURATION -> {
                                durTicks = readUnsignedIntBigEndian(buf, cp, clen)
                            }
                        }
                        gp = cp + clen
                    }
                    if (blockStart >= 0 && blockLen > 0) {
                        parseMkvBlockPayload(
                            buf = buf,
                            offset = blockStart,
                            length = blockLen,
                            clusterTsTicks = clusterTsTicks,
                            timestampScaleNs = timestampScaleNs,
                            track = track,
                            blockDurationTicks = durTicks
                        )?.let { out.add(it) }
                    }
                }
            }
            p = payloadEnd
        }
    }

    private fun parseMkvBlockPayload(
        buf: ByteArray,
        offset: Int,
        length: Int,
        clusterTsTicks: Long,
        timestampScaleNs: Long,
        track: MkvSubTrack,
        blockDurationTicks: Long
    ): TimedSubtitleCue? {
        if (length < 4) return null
        val trackVint = readEbmlVintSize(buf, offset) ?: return null
        val parsedTrackNum = trackVint.first
        if (parsedTrackNum != track.trackNumber) return null

        val headerAfterTrack = offset + trackVint.second
        if (headerAfterTrack + 3 > offset + length) return null
        val relTs = ((buf[headerAfterTrack].toInt() shl 8) or (buf[headerAfterTrack + 1].toInt() and 0xFF)).toShort().toLong()
        val dataStart = headerAfterTrack + 3
        val dataLen = (offset + length) - dataStart
        if (dataLen <= 0) return null

        val absTicks = (clusterTsTicks + relTs).coerceAtLeast(0L)
        val startUs = (absTicks * timestampScaleNs) / 1000L
        val durUs = when {
            blockDurationTicks > 0L -> (blockDurationTicks * timestampScaleNs) / 1000L
            track.defaultDurationNs > 0L -> track.defaultDurationNs / 1000L
            else -> 3_500_000L
        }
        val endUs = startUs + durUs.coerceAtLeast(500_000L)

        val rawText = String(buf, dataStart, dataLen, StandardCharsets.UTF_8)
        val cleanedText = when {
            track.codecId.contains("ASS", ignoreCase = true) || track.codecId.contains("SSA", ignoreCase = true) -> {
                // Matroska ASS block: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
                val parts = rawText.split(',', limit = 9)
                val body = if (parts.size >= 9) parts[8] else rawText
                cleanSubtitleLine(body.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "))
            }
            else -> cleanSubtitleLine(rawText)
        }
        if (cleanedText.isEmpty()) return null
        return TimedSubtitleCue(0, startUs, endUs, cleanedText)
    }

    private fun parseMkvSeekHead(data: ByteArray, start: Int, end: Int, out: MutableMap<Long, Long>) {
        var p = start
        while (p + 4 < end) {
            val id = readEbmlVintId(data, p) ?: break
            val sz = readEbmlVintSize(data, p + id.second) ?: break
            val cp = p + id.second + sz.second
            val cend = cp + sz.first.toInt()
            if (cend > end || sz.first < 0L) break
            if (id.first == MKV_ID_SEEK) {
                var seekId = -1L
                var seekPos = -1L
                var sp = cp
                while (sp + 2 < cend) {
                    val sid = readEbmlVintId(data, sp) ?: break
                    val ssz = readEbmlVintSize(data, sp + sid.second) ?: break
                    val scp = sp + sid.second + ssz.second
                    val sclen = ssz.first.toInt()
                    if (scp + sclen > cend || sclen < 0) break
                    when (sid.first) {
                        MKV_ID_SEEK_ID -> seekId = readUnsignedIntBigEndian(data, scp, sclen)
                        MKV_ID_SEEK_POSITION -> seekPos = readUnsignedIntBigEndian(data, scp, sclen)
                    }
                    sp = scp + sclen
                }
                if (seekId > 0L && seekPos >= 0L) {
                    out[seekId] = seekPos
                }
            }
            p = cend
        }
    }

    private fun parseMkvInfoTimestampScale(data: ByteArray, start: Int, end: Int): Long {
        var p = start
        while (p + 4 < end) {
            val id = readEbmlVintId(data, p) ?: break
            val sz = readEbmlVintSize(data, p + id.second) ?: break
            val cp = p + id.second + sz.second
            val clen = sz.first.toInt()
            if (cp + clen > end || clen < 0) break
            if (id.first == MKV_ID_TIMESTAMP_SCALE) {
                return readUnsignedIntBigEndian(data, cp, clen).coerceAtLeast(1L)
            }
            p = cp + clen
        }
        return 1_000_000L
    }

    private fun parseMkvSubtitleTracks(data: ByteArray, start: Int, end: Int): List<MkvSubTrack> {
        val out = ArrayList<MkvSubTrack>()
        var p = start
        while (p + 4 < end) {
            val id = readEbmlVintId(data, p) ?: break
            val sz = readEbmlVintSize(data, p + id.second) ?: break
            val cp = p + id.second + sz.second
            val cend = cp + sz.first.toInt()
            if (cend > end || sz.first < 0L) break
            if (id.first == MKV_ID_TRACK_ENTRY) {
                var trackNum = -1L
                var trackType = -1L
                var name = ""
                var lang: String? = null
                var bcp47: String? = null
                var codecId = ""
                var defDurNs = 0L

                var tp = cp
                while (tp + 2 < cend) {
                    val tid = readEbmlVintId(data, tp) ?: break
                    val tsz = readEbmlVintSize(data, tp + tid.second) ?: break
                    val tcp = tp + tid.second + tsz.second
                    val tclen = tsz.first.toInt()
                    if (tcp + tclen > cend || tclen < 0) break
                    when (tid.first) {
                        MKV_ID_TRACK_NUMBER -> trackNum = readUnsignedIntBigEndian(data, tcp, tclen)
                        MKV_ID_TRACK_TYPE -> trackType = readUnsignedIntBigEndian(data, tcp, tclen)
                        MKV_ID_TRACK_NAME -> name = String(data, tcp, tclen, StandardCharsets.UTF_8).trimEnd('\u0000')
                        MKV_ID_TRACK_LANG -> lang = String(data, tcp, tclen, StandardCharsets.UTF_8).trimEnd('\u0000')
                        MKV_ID_TRACK_LANG_BCP47 -> bcp47 = String(data, tcp, tclen, StandardCharsets.UTF_8).trimEnd('\u0000')
                        MKV_ID_CODEC_ID -> codecId = String(data, tcp, tclen, StandardCharsets.US_ASCII).trimEnd('\u0000')
                        MKV_ID_DEFAULT_DURATION -> defDurNs = readUnsignedIntBigEndian(data, tcp, tclen)
                    }
                    tp = tcp + tclen
                }

                if (trackType == 17L && trackNum > 0L && codecId.startsWith("S_TEXT/", ignoreCase = true)) {
                    out.add(
                        MkvSubTrack(
                            trackNumber = trackNum,
                            language = bcp47?.takeIf { it.isNotBlank() } ?: lang,
                            name = name,
                            codecId = codecId,
                            defaultDurationNs = defDurNs
                        )
                    )
                }
            }
            p = cend
        }
        return out
    }

    private fun parseMkvCuesForTrack(data: ByteArray, targetTrackNum: Long): List<MkvCueLocation> {
        val out = ArrayList<MkvCueLocation>()
        var p = 0
        val end = data.size
        while (p + 4 < end) {
            val id = readEbmlVintId(data, p) ?: break
            val sz = readEbmlVintSize(data, p + id.second) ?: break
            val cp = p + id.second + sz.second
            val cend = cp + sz.first.toInt()
            if (cend > end || sz.first < 0L) break
            if (id.first == MKV_ID_CUE_POINT) {
                var cueTime = 0L
                var tp = cp
                while (tp + 2 < cend) {
                    val cid = readEbmlVintId(data, tp) ?: break
                    val csz = readEbmlVintSize(data, tp + cid.second) ?: break
                    val ccp = tp + cid.second + csz.second
                    val ccend = ccp + csz.first.toInt()
                    if (ccend > cend || csz.first < 0L) break
                    when (cid.first) {
                        MKV_ID_CUE_TIME -> cueTime = readUnsignedIntBigEndian(data, ccp, csz.first.toInt())
                        MKV_ID_CUE_TRACK_POSITIONS -> {
                            var cTrack = -1L
                            var clusterPos = -1L
                            var relPos: Long? = null
                            var pp = ccp
                            while (pp + 2 < ccend) {
                                val pid = readEbmlVintId(data, pp) ?: break
                                val psz = readEbmlVintSize(data, pp + pid.second) ?: break
                                val pcp = pp + pid.second + psz.second
                                val pclen = psz.first.toInt()
                                if (pcp + pclen > ccend || pclen < 0) break
                                when (pid.first) {
                                    MKV_ID_CUE_TRACK -> cTrack = readUnsignedIntBigEndian(data, pcp, pclen)
                                    MKV_ID_CUE_CLUSTER_POS -> clusterPos = readUnsignedIntBigEndian(data, pcp, pclen)
                                    MKV_ID_CUE_REL_POS -> relPos = readUnsignedIntBigEndian(data, pcp, pclen)
                                }
                                pp = pcp + pclen
                            }
                            if (cTrack == targetTrackNum && clusterPos >= 0L) {
                                out.add(MkvCueLocation(cueTime, clusterPos, relPos))
                            }
                        }
                    }
                    tp = ccend
                }
            }
            p = cend
        }
        return out
    }

    // EBML VINT readers
    private fun readEbmlVintId(data: ByteArray, offset: Int): Pair<Long, Int>? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 24 + 1
        if (len !in 1..4 || offset + len > data.size) return null
        var value = first.toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
        }
        return value to len
    }

    private fun readEbmlVintSize(data: ByteArray, offset: Int): Pair<Long, Int>? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 24 + 1
        if (len !in 1..8 || offset + len > data.size) return null
        val mask = (1 shl (8 - len)) - 1
        var value = (first and mask).toLong()
        var allOnes = value == mask.toLong()
        for (i in 1 until len) {
            val b = data[offset + i].toLong() and 0xFFL
            if (b != 0xFFL) allOnes = false
            value = (value shl 8) or b
        }
        return (if (allOnes) -1L else value) to len
    }

    private fun readEbmlVintIdFromStream(input: InputStream): Long? {
        val first = input.read()
        if (first <= 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 24 + 1
        if (len !in 1..4) return null
        var value = first.toLong()
        for (i in 1 until len) {
            val b = input.read()
            if (b < 0) return null
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    private fun readEbmlVintSizeFromStream(input: InputStream): Long? {
        val first = input.read()
        if (first <= 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 24 + 1
        if (len !in 1..8) return null
        val mask = (1 shl (8 - len)) - 1
        var value = (first and mask).toLong()
        var allOnes = value == mask.toLong()
        for (i in 1 until len) {
            val b = input.read()
            if (b < 0) return null
            if (b != 0xFF) allOnes = false
            value = (value shl 8) or b.toLong()
        }
        return if (allOnes) -1L else value
    }

    private fun readExactFromStream(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val r = input.read(buf, off, count - off)
            if (r <= 0) return null
            off += r
        }
        return buf
    }

    private fun readUnsignedIntBigEndian(data: ByteArray, offset: Int, len: Int): Long {
        var v = 0L
        for (i in 0 until len.coerceAtMost(8)) {
            v = (v shl 8) or (data[offset + i].toLong() and 0xFFL)
        }
        return v
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
    }

    private fun readInt32(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readInt64(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFFL) shl 56) or
            ((data[offset + 1].toLong() and 0xFFL) shl 48) or
            ((data[offset + 2].toLong() and 0xFFL) shl 40) or
            ((data[offset + 3].toLong() and 0xFFL) shl 32) or
            ((data[offset + 4].toLong() and 0xFFL) shl 24) or
            ((data[offset + 5].toLong() and 0xFFL) shl 16) or
            ((data[offset + 6].toLong() and 0xFFL) shl 8) or
            (data[offset + 7].toLong() and 0xFFL)
    }

    // ---------------------------------------------------------------------------------------------
    // Small / Local Container Media3 Extractor Scan
    // ---------------------------------------------------------------------------------------------

    private fun demuxAllTextSubtitles(
        context: Context,
        uri: Uri,
        headers: Map<String, String>,
        preferredLanguage: String?,
        client: OkHttpClient
    ): List<TimedSubtitleCue> {
        val httpFactory = OkHttpDataSource.Factory(client)
        if (headers.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(headers)
        }
        val dsFactory = DefaultDataSource.Factory(context, httpFactory)
        val dataSource = dsFactory.createDataSource()
        val length = dataSource.open(DataSpec(uri))
        if (length > MAX_DIRECT_DEMUX_BYTES) {
            runCatching { dataSource.close() }
            return emptyList()
        }

        val parserFactory = DefaultSubtitleParserFactory()
        val perTrackBuffers = HashMap<Int, Pair<String?, LiveCueCaptureBuffer>>()
        val trackOutputs = HashMap<Int, SubtitleCapturingTrackOutput>()

        val extractorOutput = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                return if (type == C.TRACK_TYPE_TEXT) {
                    trackOutputs.getOrPut(id) {
                        val trackBuf = LiveCueCaptureBuffer()
                        SubtitleCapturingTrackOutput(
                            trackId = id,
                            parserFactory = parserFactory,
                            onFormatDiscovered = { lang ->
                                perTrackBuffers[id] = lang to trackBuf
                            },
                            onCue = { cuesWithTiming ->
                                trackBuf.onCuesParsed(cuesWithTiming)
                            }
                        )
                    }
                } else {
                    DiscardingTrackOutput()
                }
            }

            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }

        try {
            val extractorsFactory = DefaultExtractorsFactory()
            val candidates = extractorsFactory.createExtractors(uri, emptyMap())
            val input = DefaultExtractorInput(dataSource, 0L, length)
            val extractor: Extractor = candidates.firstOrNull { ex ->
                try {
                    ex.sniff(input)
                } finally {
                    input.resetPeekPosition()
                }
            } ?: return emptyList()

            extractor.init(extractorOutput)
            val posHolder = PositionHolder()
            var currentInput = input
            var loops = 0
            while (loops < 500_000) {
                loops++
                val res = try {
                    extractor.read(currentInput, posHolder)
                } catch (_: EOFException) {
                    Extractor.RESULT_END_OF_INPUT
                }
                if (res == Extractor.RESULT_END_OF_INPUT) break
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    val newLen = dataSource.open(DataSpec(uri, posHolder.position, C.LENGTH_UNSET.toLong()))
                    val effectiveLen = if (newLen > 0) posHolder.position + newLen else C.LENGTH_UNSET.toLong()
                    currentInput = DefaultExtractorInput(dataSource, posHolder.position, effectiveLen)
                }
            }
            extractor.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Container demux subtitle scan stopped: ${e.message}")
        } finally {
            runCatching { dataSource.close() }
        }

        val populated = perTrackBuffers.values.filter { it.second.count() > 0 }
        if (populated.isEmpty()) return emptyList()

        val bestBuffer = if (!preferredLanguage.isNullOrBlank()) {
            populated.firstOrNull { it.first.equals(preferredLanguage, ignoreCase = true) }?.second
                ?: populated.maxByOrNull { languagePriorityScore(it.first, null) }?.second
                ?: populated.first().second
        } else {
            populated.maxByOrNull { languagePriorityScore(it.first, null) }?.second ?: populated.first().second
        }
        return bestBuffer.snapshotAll()
    }

    // ---------------------------------------------------------------------------------------------
    // Text Parsers (SRT / VTT / ASS)
    // ---------------------------------------------------------------------------------------------

    fun parseAnySubtitleText(raw: String): List<TimedSubtitleCue> {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return if (trimmed.contains("[Script Info]", ignoreCase = true) ||
            trimmed.contains("Dialogue:", ignoreCase = true)
        ) {
            parseAssText(trimmed)
        } else {
            parseVttOrSrtText(trimmed)
        }
    }

    fun parseVttOrSrtText(raw: String): List<TimedSubtitleCue> {
        val normalized = raw.replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split("\n")
        val cues = ArrayList<TimedSubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val timingMatch = VTT_TIMING_REGEX.find(line)
            if (timingMatch != null) {
                val startUs = parseTimestampUs(
                    h = timingMatch.groupValues[1],
                    m = timingMatch.groupValues[2],
                    s = timingMatch.groupValues[3],
                    ms = timingMatch.groupValues[4]
                )
                val endUs = parseTimestampUs(
                    h = timingMatch.groupValues[5],
                    m = timingMatch.groupValues[6],
                    s = timingMatch.groupValues[7],
                    ms = timingMatch.groupValues[8]
                )
                i++
                val textSb = StringBuilder()
                while (i < lines.size && lines[i].isNotBlank()) {
                    if (textSb.isNotEmpty()) textSb.append('\n')
                    textSb.append(cleanSubtitleLine(lines[i]))
                    i++
                }
                val text = textSb.toString().trim()
                if (text.isNotEmpty() && endUs > startUs) {
                    cues.add(TimedSubtitleCue(cues.size, startUs, endUs, text))
                }
            } else {
                i++
            }
        }
        return deduplicateAdjacentCues(cues)
    }

    fun parseAssText(raw: String): List<TimedSubtitleCue> {
        val cues = ArrayList<TimedSubtitleCue>()
        for (rawLine in raw.replace("\r\n", "\n").split('\n')) {
            val line = rawLine.trim()
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val payload = line.substringAfter(':')
            val parts = payload.split(",", limit = 10)
            if (parts.size < 10) continue
            val startUs = parseAssTimestampUs(parts[1].trim()) ?: continue
            val endUs = parseAssTimestampUs(parts[2].trim()) ?: continue
            val text = cleanSubtitleLine(
                parts[9]
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " ")
            )
            if (text.isNotEmpty() && endUs > startUs) {
                cues.add(TimedSubtitleCue(cues.size, startUs, endUs, text))
            }
        }
        return deduplicateAdjacentCues(cues)
    }

    private fun parseTimestampUs(h: String, m: String, s: String, ms: String): Long {
        val hours = h.toLongOrNull() ?: 0L
        val mins = m.toLongOrNull() ?: 0L
        val secs = s.toLongOrNull() ?: 0L
        val millis = ms.toLongOrNull() ?: 0L
        return ((hours * 3600L + mins * 60L + secs) * 1000L + millis) * 1000L
    }

    private fun parseAssTimestampUs(ts: String): Long? {
        val parts = ts.split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val secParts = parts[2].split('.', ',')
        val s = secParts[0].toLongOrNull() ?: return null
        val cs = if (secParts.size > 1) secParts[1].take(2).padEnd(2, '0').toLongOrNull() ?: 0L else 0L
        return ((h * 3600L + m * 60L + s) * 1000L + cs * 10L) * 1000L
    }

    fun cleanSubtitleLine(line: String): String {
        return line
            .replace(ASS_OVERRIDE_REGEX, "")
            .replace(HTML_TAG_REGEX, "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()
    }

    private fun deduplicateAdjacentCues(input: List<TimedSubtitleCue>): List<TimedSubtitleCue> {
        if (input.isEmpty()) return emptyList()
        val sorted = input.sortedBy { it.startUs }
        val result = ArrayList<TimedSubtitleCue>(sorted.size)
        for (cue in sorted) {
            val prev = result.lastOrNull()
            if (prev != null &&
                prev.text == cue.text &&
                kotlin.math.abs(prev.endUs - cue.startUs) <= 50_000L
            ) {
                result[result.lastIndex] = prev.copy(endUs = maxOf(prev.endUs, cue.endUs))
            } else {
                result.add(cue)
            }
        }
        return reindexCues(result)
    }

    fun reindexCues(cues: List<TimedSubtitleCue>): List<TimedSubtitleCue> {
        return SubtitleCueNormalizer.normalizeNonOverlapping(cues)
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request {
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) {
            builder.header(k, v)
        }
        return builder.build()
    }

    private fun fetchTextUrl(client: OkHttpClient, url: String, headers: Map<String, String>): String {
        client.newCall(buildRequest(url, headers)).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            return resp.body?.string().orEmpty()
        }
    }

    private class SubtitleCapturingTrackOutput(
        private val trackId: Int,
        private val parserFactory: SubtitleParser.Factory,
        private val onFormatDiscovered: (String?) -> Unit,
        private val onCue: (CuesWithTiming) -> Unit
    ) : TrackOutput {
        private var parser: SubtitleParser? = null
        private val sampleBuffer = ByteArray(64 * 1024)
        private var bufferedBytes = 0
        private var isTextTrack = false

        override fun format(format: Format) {
            val mime = format.sampleMimeType
            isTextTrack = mime != null && (
                MimeTypes.isText(mime) ||
                    mime == MimeTypes.APPLICATION_SUBRIP ||
                    mime == MimeTypes.TEXT_VTT ||
                    mime == MimeTypes.TEXT_SSA ||
                    mime == MimeTypes.APPLICATION_TTML ||
                    mime == MimeTypes.APPLICATION_MP4VTT
                )
            if (isTextTrack && parserFactory.supportsFormat(format)) {
                parser = parserFactory.create(format)
                onFormatDiscovered(format.language)
            }
        }

        override fun sampleData(
            input: androidx.media3.common.DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            val toRead = minOf(length, sampleBuffer.size - bufferedBytes).coerceAtLeast(0)
            if (toRead == 0) {
                val tmp = ByteArray(minOf(length, 4096))
                return input.read(tmp, 0, tmp.size)
            }
            val read = input.read(sampleBuffer, bufferedBytes, toRead)
            if (read > 0) bufferedBytes += read
            return read
        }

        override fun sampleData(
            data: ParsableByteArray,
            length: Int,
            sampleDataPart: Int
        ) {
            val toCopy = minOf(length, sampleBuffer.size - bufferedBytes).coerceAtLeast(0)
            if (toCopy > 0) {
                data.readBytes(sampleBuffer, bufferedBytes, toCopy)
                bufferedBytes += toCopy
            }
            val remaining = length - toCopy
            if (remaining > 0) {
                data.skipBytes(remaining)
            }
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {
            val p = parser
            val count = bufferedBytes
            bufferedBytes = 0
            if (!isTextTrack || p == null || count <= 0) return
            try {
                p.parse(
                    sampleBuffer,
                    0,
                    count,
                    SubtitleParser.OutputOptions.allCues()
                ) { cuesWithTiming ->
                    val adjusted = if (cuesWithTiming.startTimeUs == C.TIME_UNSET && timeUs >= 0L) {
                        CuesWithTiming(cuesWithTiming.cues, timeUs, cuesWithTiming.durationUs)
                    } else {
                        cuesWithTiming
                    }
                    onCue(adjusted)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private class DiscardingTrackOutput : TrackOutput {
        private val sink = ByteArray(8192)
        override fun format(format: Format) {}
        override fun sampleData(
            input: androidx.media3.common.DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int = input.read(sink, 0, minOf(length, sink.size))

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {}
    }
}
