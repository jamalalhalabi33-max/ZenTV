package com.example.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.MimeTypes
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

/**
 * Classifies and inspects external `ACTION_VIEW` intents so ZenTV acts cleanly as both:
 * - An external video / live stream player (MP4, MKV, WebM, AVI, MOV, FLV, TS, HLS, DASH, RTSP, etc.)
 * - An `.m3u` / `.m3u8` IPTV playlist importer from file managers.
 *
 * Distinguishes IPTV playlists (`#EXTINF` / `tvg-*` / `group-title=`) from HLS media/master
 * manifests (`#EXT-X-TARGETDURATION`, `#EXT-X-STREAM-INF`, `#EXT-X-MEDIA-SEQUENCE`, etc.)
 * so `.m3u8` files always open in the right flow.
 */
object ExternalMediaIntentHelper {

    const val EXTRA_FORCE_IMPORT_PLAYLIST = "extra_force_import_playlist"
    const val EXTRA_EXTERNAL_MIME_TYPE = "extra_external_mime_type"
    const val EXTRA_FROM_EXTERNAL_INTENT = "extra_from_external_intent"

    private val VOD_EXTENSIONS = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "qt", "flv", "f4v",
        "wmv", "asf", "3gp", "3g2", "mpg", "mpeg", "ogv", "ogg", "vob",
        "divx", "rmvb", "mts", "m2ts", "m2t", "mxf", "dv", "wtv",
        "mp3", "m4a", "aac", "flac", "wav", "opus", "amr", "ac3", "eac3", "dts"
    )

    private val PLAYLIST_EXTENSIONS = setOf("m3u", "m3u8")
    private val ZEN_EXTENSIONS = setOf("zen")

    private val PLAYLIST_MIME_TYPES = setOf(
        "audio/x-mpegurl",
        "audio/mpegurl",
        "application/mpegurl",
        "text/x-mpegurl"
    )

    private val HLS_MIME_TYPES = setOf(
        "application/vnd.apple.mpegurl",
        "application/vnd.apple.mpegurl.audio",
        "application/x-mpegurl",
        "audio/x-mpegurl",
        "audio/mpegurl",
        "application/mpegurl"
    )

    private val LIVE_SCHEMES = setOf("rtsp", "rtsps", "rtmp", "rtmps", "udp", "rtp", "mms", "mmsh")

    private val HLS_DEFINITE_TAGS = listOf(
        "#EXT-X-TARGETDURATION",
        "#EXT-X-STREAM-INF",
        "#EXT-X-MEDIA-SEQUENCE",
        "#EXT-X-PLAYLIST-TYPE",
        "#EXT-X-PART-INF",
        "#EXT-X-MAP:",
        "#EXT-X-I-FRAMES-ONLY"
    )

    private val IPTV_METADATA_HINTS = listOf(
        "tvg-name=",
        "tvg-id=",
        "tvg-logo=",
        "group-title="
    )

    fun isExternalViewIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.action == Intent.ACTION_VIEW &&
            (intent.data != null || !intent.dataString.isNullOrBlank())
    }

    fun isLocalUri(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase(Locale.US) ?: return false
        return scheme == "content" || scheme == "file"
    }

    fun extractExtension(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val noFragment = raw.substringBefore('#').substringBefore('?')
        val lastSegment = noFragment.substringAfterLast('/')
        val dot = lastSegment.lastIndexOf('.')
        if (dot < 0 || dot == lastSegment.lastIndex) return null
        return lastSegment.substring(dot + 1).lowercase(Locale.US).takeIf { it.isNotBlank() }
    }

    fun resolveDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)?.trim()
                            if (!name.isNullOrEmpty()) return name
                        }
                    }
                }
            }
        }
        return uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.substringBefore('?')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun stripPlaylistExtension(name: String?): String {
        val cleaned = name?.trim().orEmpty()
        if (cleaned.isEmpty()) return "Imported Playlist"
        val stripped = cleaned
            .replace(Regex("""\.(m3u8|m3u|pls|zen)$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return stripped.ifEmpty { "Imported Playlist" }
    }

    fun stripZenExtension(name: String?): String {
        val cleaned = name?.trim().orEmpty()
        if (cleaned.isEmpty()) return "Zen Import"
        val stripped = cleaned
            .replace(Regex("""\.zen$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return stripped.ifEmpty { "Zen Import" }
    }

    fun stripVideoTitle(name: String?): String {
        val cleaned = name?.trim().orEmpty()
        if (cleaned.isEmpty()) return ""
        return cleaned.substringBefore('?').trim()
    }

    fun isZenFileCandidate(
        uri: Uri,
        intentMimeType: String? = null,
        displayName: String? = null
    ): Boolean {
        val ext = extractExtension(displayName)
            ?: extractExtension(uri.lastPathSegment)
            ?: extractExtension(uri.toString())
        if (ext != null && ext in ZEN_EXTENSIONS) return true
        val mime = intentMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        return mime == "application/x-zen" || mime == "application/vnd.zentv.zen"
    }

    fun isLikelyPlaylistCandidate(
        uri: Uri,
        intentMimeType: String?,
        displayName: String? = null,
        forceImport: Boolean = false
    ): Boolean {
        if (forceImport) return true
        val mime = intentMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        val ext = extractExtension(displayName)
            ?: extractExtension(uri.lastPathSegment)
            ?: extractExtension(uri.toString())
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()

        if (ext == "m3u") return true
        if (mime in PLAYLIST_MIME_TYPES && (isLocalUri(uri) || ext == "m3u")) return true
        if (isLocalUri(uri) && (ext == "m3u8" || mime in HLS_MIME_TYPES)) return true
        if (scheme == "file" && ext in PLAYLIST_EXTENSIONS) return true
        return false
    }

    /**
     * Returns `true` when the text represents an actual HLS video manifest rather than an IPTV
     * channel playlist.
     */
    fun shouldPlayAsHlsManifest(headText: String): Boolean {
        val normalized = headText.removePrefix("\uFEFF").trimStart()
        if (normalized.isEmpty()) return false
        val upper = normalized.uppercase(Locale.US)
        val lower = normalized.lowercase(Locale.US)

        val hasIptvMetadata = IPTV_METADATA_HINTS.any { lower.contains(it) }
        if (hasIptvMetadata) return false

        return HLS_DEFINITE_TAGS.any { upper.contains(it) }
    }

    /**
     * Quick check that the content contains at least one playable entry (not an empty or garbage file).
     */
    fun hasPlayablePlaylistEntries(text: String): Boolean {
        val normalized = text.removePrefix("\uFEFF")
        var found = false
        for (rawLine in normalized.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.contains("://") || line.startsWith("/") || line.contains(".")) {
                found = true
                break
            }
        }
        return found
    }

    /**
     * Classifies whether an external stream/file should open in `VodExoPlayerEngine` (with seek,
     * pause, audio/subtitle pickers) vs `ZeroStreamEngine` (live low-latency mode).
     */
    fun shouldOpenAsVod(
        uri: Uri,
        intentMimeType: String?,
        displayName: String? = null
    ): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme in LIVE_SCHEMES) return false

        val mime = intentMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        val ext = extractExtension(displayName)
            ?: extractExtension(uri.lastPathSegment)
            ?: extractExtension(uri.toString())
        val lowerUrl = uri.toString().lowercase(Locale.US)

        if (mime == "application/dash+xml" ||
            ext == "mpd" ||
            lowerUrl.contains(".mpd?") ||
            lowerUrl.contains("extension=mpd") ||
            lowerUrl.contains("output=mpd")
        ) {
            return false
        }

        if (mime in HLS_MIME_TYPES ||
            ext == "m3u8" ||
            lowerUrl.contains(".m3u8?") ||
            lowerUrl.contains("extension=m3u8") ||
            lowerUrl.contains("output=m3u8") ||
            lowerUrl.contains("type=m3u8")
        ) {
            return false
        }

        if (isLocalUri(uri)) {
            return true
        }

        if (ext == "ts" ||
            lowerUrl.contains(".ts?") ||
            lowerUrl.contains("extension=ts") ||
            lowerUrl.contains("output=ts") ||
            mime == "video/mp2t"
        ) {
            return false
        }

        if (ext != null && ext in VOD_EXTENSIONS) {
            return true
        }

        if (mime.startsWith("video/") || mime.startsWith("audio/") || mime == "application/x-matroska") {
            return true
        }

        return false
    }

    /**
     * Provides an explicit Media3 MIME hint only for adaptive/live formats where URI paths or
     * opaque `content://` URIs might lack extensions; container formats (MP4, MKV, WebM, TS, AVI,
     * MOV, FLV, etc.) return `null` so ExoPlayer's extractors auto-detect reliably.
     */
    fun resolveMimeTypeHint(
        uri: Uri,
        intentMimeType: String?,
        displayName: String? = null
    ): String? {
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme == "rtsp" || scheme == "rtsps") return MimeTypes.APPLICATION_RTSP

        val mime = intentMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        val ext = extractExtension(displayName)
            ?: extractExtension(uri.lastPathSegment)
            ?: extractExtension(uri.toString())
        val lowerUrl = uri.toString().lowercase(Locale.US)

        return when {
            mime in HLS_MIME_TYPES ||
                ext == "m3u8" ||
                lowerUrl.contains(".m3u8?") ||
                lowerUrl.contains("/hls/") ||
                lowerUrl.contains("extension=m3u8") ||
                lowerUrl.contains("output=m3u8") ||
                lowerUrl.contains("type=m3u8") -> MimeTypes.APPLICATION_M3U8
            mime == "application/dash+xml" ||
                ext == "mpd" ||
                lowerUrl.contains(".mpd?") ||
                lowerUrl.contains("/dash/") ||
                lowerUrl.contains("extension=mpd") ||
                lowerUrl.contains("output=mpd") -> MimeTypes.APPLICATION_MPD
            else -> null
        }
    }

    fun openUriInputStream(context: Context, uri: Uri): InputStream? {
        return runCatching {
            when (uri.scheme?.lowercase(Locale.US)) {
                "content" -> context.contentResolver.openInputStream(uri)
                "file" -> {
                    val path = uri.path
                    if (!path.isNullOrBlank()) {
                        val file = File(path)
                        if (file.exists() && file.canRead()) {
                            FileInputStream(file)
                        } else {
                            context.contentResolver.openInputStream(uri)
                        }
                    } else {
                        context.contentResolver.openInputStream(uri)
                    }
                }
                else -> context.contentResolver.openInputStream(uri)
            }
        }.getOrNull()
    }

    fun peekHeadText(context: Context, uri: Uri, maxBytes: Int = 32 * 1024): String? {
        return runCatching {
            openUriInputStream(context, uri)?.use { input ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buf, total, maxBytes - total)
                    if (read <= 0) break
                    total += read
                }
                if (total <= 0) return null
                String(buf, 0, total, Charsets.UTF_8).removePrefix("\uFEFF")
            }
        }.getOrNull()
    }
}
