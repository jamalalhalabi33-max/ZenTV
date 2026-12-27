package com.example.data.stalker

import android.net.Uri
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class StalkerPortalClient(
    private val httpClient: OkHttpClient = defaultClient(),
    private val playbackHttpClient: OkHttpClient = defaultPlaybackClient()
) {

    data class HandshakeResult(
        val endpointUrl: String,
        val token: String,
        val stbModel: String = StbDeviceProfile.DEFAULT_MODEL,
        val expirationDate: String? = null
    )

    class CancellationHandle {
        @Volatile
        var isCancelled: Boolean = false
            private set
        private val activeCalls = ConcurrentHashMap.newKeySet<okhttp3.Call>()

        fun attach(call: okhttp3.Call) {
            if (isCancelled) {
                runCatching { call.cancel() }
                return
            }
            activeCalls.add(call)
            if (isCancelled) {
                activeCalls.remove(call)
                runCatching { call.cancel() }
            }
        }

        fun detach(call: okhttp3.Call) {
            activeCalls.remove(call)
        }

        fun cancel() {
            isCancelled = true
            val snapshot = activeCalls.toList()
            activeCalls.clear()
            for (call in snapshot) {
                runCatching { call.cancel() }
            }
        }
    }

    companion object {
        const val DEFAULT_WATCHDOG_TIMEOUT_SEC = 25
        private const val VERIFIED_SESSION_TTL_MS = 15 * 60 * 1000L

        private val STREAM_SCHEMES = listOf("http://", "https://", "rtsp://", "rtmp://", "rtmps://", "udp://", "rtp://", "mms://", "mmsh://")
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]")
        private val ERROR_LINK_TOKENS = setOf("false", "null", "undefined", "0", "nothing to play", "limit", "error", "access denied", "not found")
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        private data class ActiveSessionSnapshot(
            val endpointUrl: String,
            val token: String,
            val stbModel: String,
            val timestampMs: Long
        )

        // Per-host session cookies (e.g. PHPSESSID, portal cookies) shared between API & stream playback
        private val hostSessionCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
        // Per-portal watchdog interval (seconds) returned by get_profile / watchdog_timeout
        private val portalWatchdogTimeouts = ConcurrentHashMap<String, Int>()
        // Per-portal latest active event ID returned by watchdog/get_events
        private val portalEventActiveIds = ConcurrentHashMap<String, String>()
        // Per-portal timezone returned by get_profile
        private val portalTimezones = ConcurrentHashMap<String, String>()
        // Verified active handshake + get_profile session timestamps per portal/model/mac in current process
        private val verifiedSessionTimestamps = ConcurrentHashMap<String, Long>()
        // Latest coherent active session per portalId to prevent concurrent refresh threads clobbering new tokens
        private val latestActiveSessions = ConcurrentHashMap<String, ActiveSessionSnapshot>()
        // Monotonic playback session sequence per portal to prevent delayed onDestroy stop pings killing a new channel
        private val activePlaybackSeqByPortal = ConcurrentHashMap<String, AtomicLong>()
        // Per-portal lock serializing handshake/get_profile refreshes so watchdog & recovery never overwrite tokens concurrently
        private val sessionRefreshLocks = ConcurrentHashMap<String, Any>()
        // Adaptive per-host pacing for nginx limit_req (HTTP 429) portals: only populated after a host returns 429
        private val hostMinRequestIntervalMs = ConcurrentHashMap<String, Long>()
        private val hostNextRequestAtMs = ConcurrentHashMap<String, AtomicLong>()
        private val hostRequestPaceLocks = ConcurrentHashMap<String, Any>()
        // Regexes for StbEmu-style JS portal loader discovery (xpcom.common.js / global.js / portal.js)
        private val JS_BLOCK_COMMENT_REGEX = Regex("""/\*[\s\S]*?\*/""")
        private val JS_LINE_COMMENT_REGEX = Regex("""(^|[^:])//.*$""", RegexOption.MULTILINE)
        private val JS_SCRIPT_SRC_REGEX = Regex("""['"]([^'"\s>]*(?:xpcom\.common|global|portal|common)\.js(?:\?[^'"\s>]*)?)['"]""", RegexOption.IGNORE_CASE)
        private val JS_PORTAL_PATH_REGEX = Regex("""portal_path\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
        private val JS_AJAX_LOADER_REGEX = Regex("""ajax_loader\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE)
        private val JS_STRING_LITERAL_REGEX = Regex("""['"]([^'"]*)['"]""")
        private val LIVE_EXT_PARAM_REGEX = Regex("""([?&](?:extension|output|type)=)(?:ts|m3u8|hls)(?=&|$|#)""", RegexOption.IGNORE_CASE)
        private val CLI_FLAG_REGEX = Regex("""\s+-[a-zA-Z_]""")
        private val QUERY_EXT_REGEX = Regex("""(?:^|[?&])extension=([a-zA-Z0-9]{2,6})(?:&|$)""", RegexOption.IGNORE_CASE)
        private val PATH_EXT_REGEX = Regex("""\.([a-zA-Z0-9]{2,5})$""")
        private val TRAIL_UNDER_DIGITS_REGEX = Regex("""^(\d+)_+$""")
        private val QUERY_STREAM_ID_REGEX = Regex("""(?:^|[?&])stream=([a-zA-Z0-9._-]+)""")
        private val PATH_MEDIA_ID_REGEX = Regex("""/(?:ch|live|movie|series)/(\d+)_?(?:$|[.?/])""", RegexOption.IGNORE_CASE)
        private val FILE_ID_REGEX = Regex("""/file_(\d+)\.[a-zA-Z0-9]+""", RegexOption.IGNORE_CASE)
        private val EXT_DIGITS_ID_REGEX = Regex("""/(\d+)\.(?:mpg|mp4|mkv|avi|ts|m3u8)(?:$|[?])""", RegexOption.IGNORE_CASE)
        private val PLAY_TOKEN_PARAM_REGEX = Regex("""(?:^|[?&])(?:play_token|token)=([^&#]*)""", RegexOption.IGNORE_CASE)
        private val COMMAND_PREFIXES = arrayOf(
            "ffmpeg ", "auto ", "ffrt4 ", "ffrt3 ", "ffrt2 ", "ffrt ",
            "solution ", "gst ", "curl ", "vlc ", "ext "
        )
        private val INVALID_EXT_TOKENS = hashSetOf("null", "undefined", "false", "none", "auto")
        // Per-(portalId|mediaType) winning All-category query strategy ("all_channels", "*", "0", "", "*_omit")
        private val winningAllStrategyCache = ConcurrentHashMap<String, String>()
        private val threadCancelHandle = ThreadLocal<CancellationHandle?>()

        inline fun <T> withCancellationHandle(handle: CancellationHandle?, block: () -> T): T {
            if (handle == null) return block()
            val prev = getThreadCancelHandle()
            setThreadCancelHandle(handle)
            return try {
                block()
            } finally {
                setThreadCancelHandle(prev)
            }
        }

        @PublishedApi
        internal fun getThreadCancelHandle(): CancellationHandle? = threadCancelHandle.get()

        @PublishedApi
        internal fun setThreadCancelHandle(handle: CancellationHandle?) {
            if (handle == null) threadCancelHandle.remove() else threadCancelHandle.set(handle)
        }

        private fun isCurrentCallCancelled(): Boolean {
            return Thread.currentThread().isInterrupted || (threadCancelHandle.get()?.isCancelled == true)
        }

        fun clearPortalSessionCache(portalId: String, vararg urlsToClear: String?) {
            if (portalId.isBlank()) return
            val portalPrefix = "$portalId|"
            verifiedSessionTimestamps.keys.removeAll { it.startsWith(portalPrefix) }
            winningAllStrategyCache.keys.removeAll { it.startsWith(portalPrefix) }
            latestActiveSessions.remove(portalId)
            portalWatchdogTimeouts.remove(portalId)
            portalEventActiveIds.remove(portalId)
            portalTimezones.remove(portalId)
            for (rawUrl in urlsToClear) {
                val host = extractHostKey(rawUrl.orEmpty())
                if (host.isNotEmpty()) {
                    hostSessionCookies.remove(host)
                }
                val originKey = extractOriginKey(rawUrl.orEmpty())
                if (originKey.isNotEmpty()) {
                    hostMinRequestIntervalMs.remove(originKey)
                    hostNextRequestAtMs.remove(originKey)
                }
            }
        }

        internal class PortalHttpException(
            val code: Int,
            val retryAfterMs: Long = 0L,
            val responseBody: String = ""
        ) : IllegalStateException(
            when (code) {
                429 -> "HTTP 429 (Too Many Requests - portal rate limit)"
                503 -> "HTTP 503 (Service Unavailable)"
                else -> "HTTP $code"
            }
        )

        internal fun parseRetryAfterMs(headerValue: String?): Long {
            val raw = headerValue?.trim().orEmpty()
            if (raw.isEmpty()) return 0L
            raw.toLongOrNull()?.let { sec ->
                return (sec * 1000L).coerceIn(500L, 4_000L)
            }
            return 0L
        }

        internal fun extractAjaxLoaderFromJs(
            jsContent: String,
            pageUrl: String
        ): String? {
            if (jsContent.isBlank()) return null
            val origin = extractPortalOrigin(pageUrl)
            if (origin.isBlank()) return null
            val pageUri = try {
                Uri.parse(normalizePortalInput(pageUrl))
            } catch (_: Exception) {
                null
            }
            val scheme = pageUri?.scheme ?: "http"
            val host = pageUri?.host ?: return null
            val port = if (pageUri.port != -1) ":${pageUri.port}" else ""
            val portalIp = "$host$port"
            val pagePath = (pageUri.path ?: "").trim('/')
            val pageDir = if (pagePath.contains('.')) {
                pagePath.substringBeforeLast('/', "")
            } else {
                pagePath
            }
            val stripped = jsContent
                .replace(JS_BLOCK_COMMENT_REGEX, "")
                .replace(JS_LINE_COMMENT_REGEX, "$1")
            val portalPathHint = JS_PORTAL_PATH_REGEX.find(stripped)?.groupValues?.getOrNull(1)
                ?.trim()?.trim('/').orEmpty()

            for (match in JS_AJAX_LOADER_REGEX.findAll(stripped)) {
                val expr = match.groupValues.getOrNull(1)?.trim().orEmpty()
                if (expr.isEmpty() || expr == "''" || expr == "\"\"") continue
                val resolved = resolveAjaxLoaderExpression(
                    expr = expr,
                    scheme = scheme,
                    portalIp = portalIp,
                    origin = origin,
                    pageDir = pageDir,
                    portalPathHint = portalPathHint
                )
                if (!resolved.isNullOrBlank()) {
                    val lower = resolved.lowercase()
                    if ((lower.startsWith("http://") || lower.startsWith("https://")) &&
                        lower.contains(".php")
                    ) {
                        val resolvedHost = extractHostKey(resolved)
                        if (resolvedHost == host.lowercase() || sameRootDomain(resolvedHost, host)) {
                            return resolved
                        }
                    }
                }
            }
            return null
        }

        private fun resolveAjaxLoaderExpression(
            expr: String,
            scheme: String,
            portalIp: String,
            origin: String,
            pageDir: String,
            portalPathHint: String
        ): String? {
            val parts = expr.split('+').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            val sb = StringBuilder()
            for (part in parts) {
                val lower = part.lowercase()
                when {
                    lower.endsWith("portal_protocol") || lower == "protocol" -> sb.append(scheme)
                    lower.endsWith("portal_ip") || lower == "host" || lower == "window.location.host" -> sb.append(portalIp)
                    lower.endsWith("portal_path") -> {
                        if (portalPathHint.isNotBlank()) {
                            sb.append(portalPathHint)
                        } else if (pageDir.isNotBlank() && !pageDir.equals("c", ignoreCase = true)) {
                            sb.append(pageDir.removeSuffix("/c").removeSuffix("/C").trim('/'))
                        }
                    }
                    else -> {
                        val lit = JS_STRING_LITERAL_REGEX.find(part)?.groupValues?.getOrNull(1)
                            ?: return null
                        sb.append(lit)
                    }
                }
            }
            val raw = sb.toString().trim()
            if (raw.isEmpty() || !raw.contains(".php", ignoreCase = true)) return null
            val cleaned = raw.substringBefore('?').substringBefore('#').trim()
            return when {
                cleaned.startsWith("http://", ignoreCase = true) || cleaned.startsWith("https://", ignoreCase = true) -> {
                    cleaned.replace(Regex("(?<!:)//+"), "/")
                }
                cleaned.startsWith("/") -> "$origin$cleaned".replace(Regex("(?<!:)//+"), "/")
                else -> {
                    val baseDir = if (pageDir.isNotBlank()) "/$pageDir" else ""
                    "$origin$baseDir/$cleaned".replace(Regex("(?<!:)//+"), "/")
                }
            }
        }

        internal fun isSamePlayUrlIgnoringExtension(urlA: String?, urlB: String?): Boolean {
            if (urlA.isNullOrBlank() || urlB.isNullOrBlank()) return false
            if (urlA == urlB) return true
            val normA = LIVE_EXT_PARAM_REGEX.replace(urlA.trim()) { "${it.groupValues[1]}_LIVE_" }
            val normB = LIVE_EXT_PARAM_REGEX.replace(urlB.trim()) { "${it.groupValues[1]}_LIVE_" }
            if (normA == normB) return true
            val tokA = extractPlayTokenParam(urlA)
            val tokB = extractPlayTokenParam(urlB)
            return !tokA.isNullOrBlank() && tokA == tokB
        }

        internal fun extractPlayTokenParam(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val m = PLAY_TOKEN_PARAM_REGEX.find(url) ?: return null
            return m.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun markPlaybackSessionActive(portalId: String?): Long {
            if (portalId.isNullOrBlank()) return 0L
            return activePlaybackSeqByPortal.getOrPut(portalId) { AtomicLong(0L) }.incrementAndGet()
        }

        fun isPlaybackSessionCurrent(portalId: String?, sessionSeq: Long): Boolean {
            if (portalId.isNullOrBlank() || sessionSeq <= 0L) return true
            return activePlaybackSeqByPortal[portalId]?.get() == sessionSeq
        }

        fun getWatchdogTimeoutSec(portalId: String?): Int {
            if (portalId.isNullOrBlank()) return DEFAULT_WATCHDOG_TIMEOUT_SEC
            return (portalWatchdogTimeouts[portalId] ?: DEFAULT_WATCHDOG_TIMEOUT_SEC).coerceIn(10, 120)
        }

        fun normalizeWatchdogTimeoutSec(rawValue: Int): Int {
            if (rawValue <= 0) return 0
            val sec = if (rawValue > 300) (rawValue + 500) / 1000 else rawValue
            return sec.coerceIn(10, 120)
        }

        fun sameRootDomain(hostA: String, hostB: String): Boolean {
            val a = hostA.trim().lowercase().trimEnd('.')
            val b = hostB.trim().lowercase().trimEnd('.')
            if (a.isEmpty() || b.isEmpty()) return false
            if (a == b) return true
            if (IPV4_REGEX.matches(a) || IPV4_REGEX.matches(b) || a.contains(':') || b.contains(':')) {
                return false
            }
            val partsA = a.split('.').filter { it.isNotEmpty() }
            val partsB = b.split('.').filter { it.isNotEmpty() }
            if (partsA.size < 2 || partsB.size < 2) return false
            return partsA[partsA.lastIndex] == partsB[partsB.lastIndex] &&
                partsA[partsA.lastIndex - 1] == partsB[partsB.lastIndex - 1]
        }

        fun getSessionCookiesForHost(host: String?): Map<String, String> {
            val key = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
            val jar = hostSessionCookies[key] ?: return emptyMap()
            return LinkedHashMap(jar)
        }

        fun defaultClient(): OkHttpClient = com.example.data.network.NetworkClients.portalClient

        fun defaultPlaybackClient(): OkHttpClient = com.example.data.network.NetworkClients.portalPlaybackClient

        private val ENGLISH_MONTHS = mapOf(
            "jan" to 1, "january" to 1,
            "feb" to 2, "february" to 2,
            "mar" to 3, "march" to 3,
            "apr" to 4, "april" to 4,
            "may" to 5,
            "jun" to 6, "june" to 6,
            "jul" to 7, "july" to 7,
            "aug" to 8, "august" to 8,
            "sep" to 9, "sept" to 9, "september" to 9,
            "oct" to 10, "october" to 10,
            "nov" to 11, "november" to 11,
            "dec" to 12, "december" to 12
        )

        private val ISO_DATE_REGEX = Regex("""^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})(?:[T\s].*)?$""")
        private val DMY_DATE_REGEX = Regex("""^(\d{1,2})[-/.](\d{1,2})[-/.](\d{4})(?:[T\s].*)?$""")
        private val MONTH_NAME_FIRST_REGEX = Regex("""^([A-Za-z]{3,9})\.?\s+(\d{1,2})(?:st|nd|rd|th)?,?\s+(\d{4})(?:\b.*)?$""")
        private val DAY_FIRST_MONTH_NAME_REGEX = Regex("""^(\d{1,2})(?:st|nd|rd|th)?\s+([A-Za-z]{3,9})\.?,?\s+(\d{4})(?:\b.*)?$""")
        private val UNIX_DIGITS_REGEX = Regex("""^\d{9,13}$""")

        private fun isValidCalendarDate(day: Int, month: Int, year: Int): Boolean {
            if (year !in 2000..2100 || month !in 1..12 || day !in 1..31) return false
            val maxDay = when (month) {
                2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
                4, 6, 9, 11 -> 30
                else -> 31
            }
            return day <= maxDay
        }

        private fun formatDdMmYyyy(day: Int, month: Int, year: Int): String? {
            if (!isValidCalendarDate(day, month, year)) return null
            return String.format(java.util.Locale.US, "%02d/%02d/%04d", day, month, year)
        }

        fun formatExpirationDate(raw: String?): String? {
            val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val lower = s.lowercase(java.util.Locale.US)
            if (lower == "0" || lower == "null" || lower == "none" ||
                lower == "unlimited" || lower == "never" || lower == "n/a" ||
                lower.startsWith("0000-00-00") || lower.startsWith("1970-01-01") ||
                lower.startsWith("00/00/0000") || lower.startsWith("00.00.0000")
            ) {
                return null
            }

            if (UNIX_DIGITS_REGEX.matches(s)) {
                val value = s.toLongOrNull() ?: return null
                if (value <= 0L) return null
                val millis = if (s.length <= 10) value * 1000L else value
                val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
                cal.timeInMillis = millis
                val year = cal.get(java.util.Calendar.YEAR)
                val month = cal.get(java.util.Calendar.MONTH) + 1
                val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
                return formatDdMmYyyy(day, month, year)
            }

            ISO_DATE_REGEX.matchEntire(s)?.let { m ->
                val y = m.groupValues[1].toIntOrNull() ?: return@let
                val mo = m.groupValues[2].toIntOrNull() ?: return@let
                val d = m.groupValues[3].toIntOrNull() ?: return@let
                return formatDdMmYyyy(d, mo, y)
            }

            MONTH_NAME_FIRST_REGEX.matchEntire(s)?.let { m ->
                val mo = ENGLISH_MONTHS[m.groupValues[1].lowercase(java.util.Locale.US)] ?: return@let
                val d = m.groupValues[2].toIntOrNull() ?: return@let
                val y = m.groupValues[3].toIntOrNull() ?: return@let
                return formatDdMmYyyy(d, mo, y)
            }

            DAY_FIRST_MONTH_NAME_REGEX.matchEntire(s)?.let { m ->
                val d = m.groupValues[1].toIntOrNull() ?: return@let
                val mo = ENGLISH_MONTHS[m.groupValues[2].lowercase(java.util.Locale.US)] ?: return@let
                val y = m.groupValues[3].toIntOrNull() ?: return@let
                return formatDdMmYyyy(d, mo, y)
            }

            DMY_DATE_REGEX.matchEntire(s)?.let { m ->
                val p1 = m.groupValues[1].toIntOrNull() ?: return@let
                val p2 = m.groupValues[2].toIntOrNull() ?: return@let
                val y = m.groupValues[3].toIntOrNull() ?: return@let
                return if (p2 > 12 && p1 in 1..12) {
                    formatDdMmYyyy(p2, p1, y)
                } else {
                    formatDdMmYyyy(p1, p2, y)
                }
            }

            return null
        }

        fun extractExpirationFromJson(obj: JSONObject?): String? {
            if (obj == null) return null
            val keys = arrayOf(
                "expire_billing_date",
                "exp_date",
                "end_date",
                "tariff_expired_date",
                "expired_date",
                "expiry_date",
                "expiration_date",
                "expire_date",
                "account_expire",
                "expiry",
                "expiration",
                "phone"
            )
            for (k in keys) {
                if (!obj.has(k) || obj.isNull(k)) continue
                val formatted = formatExpirationDate(obj.optString(k, ""))
                if (formatted != null) return formatted
            }
            return null
        }

        fun isHostRateLimited(portal: StalkerPortal): Boolean {
            val originKey = extractOriginKey(portal.endpointUrl ?: portal.portalUrl)
            if (originKey.isEmpty()) return false
            return (hostMinRequestIntervalMs[originKey] ?: 0L) > 0L
        }

        fun normalizeMac(raw: String): String? {
            val hex = raw.trim().replace(":", "").replace("-", "").replace(".", "").replace(" ", "")
            if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return null
            }
            val upper = hex.uppercase()
            return (0 until 12 step 2).joinToString(":") { upper.substring(it, it + 2) }
        }

        fun deriveSerialNumber(mac: String): String {
            val digest = sha256Hex("SN:$mac")
            return digest.substring(0, 13).uppercase()
        }

        fun deriveDeviceId(mac: String, salt: String): String {
            return sha256Hex("$salt:$mac").uppercase()
        }

        private fun sha256Hex(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) sb.append('0')
                sb.append(hex)
            }
            return sb.toString()
        }

        private fun sha1Hex(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) sb.append('0')
                sb.append(hex)
            }
            return sb.toString()
        }

        private fun sessionCacheKey(portal: StalkerPortal): String {
            val profile = StbDeviceProfile.resolve(portal.stbModel)
            return "${portal.id}|${profile.model}|${portal.macAddress}"
        }

        private fun markSessionVerified(portal: StalkerPortal, model: String, token: String = portal.lastToken.orEmpty()) {
            val now = System.currentTimeMillis()
            verifiedSessionTimestamps["${portal.id}|$model|${portal.macAddress}"] = now
            val ep = portal.endpointUrl?.takeIf { it.isNotBlank() }
            if (ep != null && token.isNotBlank()) {
                latestActiveSessions[portal.id] = ActiveSessionSnapshot(
                    endpointUrl = ep,
                    token = token,
                    stbModel = model,
                    timestampMs = now
                )
            }
        }

        private fun hasFreshVerifiedSession(portal: StalkerPortal): Boolean {
            if (portal.endpointUrl.isNullOrBlank() || portal.lastToken.isNullOrBlank()) return false
            val ts = verifiedSessionTimestamps[sessionCacheKey(portal)] ?: return false
            return (System.currentTimeMillis() - ts) in 0L..VERIFIED_SESSION_TTL_MS
        }

        fun normalizePortalInput(rawUrl: String): String {
            var trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed = "http://$trimmed"
            }
            return trimmed
        }

        fun extractPortalOrigin(url: String): String {
            return try {
                val uri = Uri.parse(normalizePortalInput(url))
                val scheme = uri.scheme ?: "http"
                val host = uri.host ?: return ""
                val port = if (uri.port != -1) ":${uri.port}" else ""
                "$scheme://$host$port"
            } catch (_: Exception) {
                ""
            }
        }

        fun deriveDefaultPortalName(url: String): String {
            return try {
                val uri = Uri.parse(normalizePortalInput(url))
                uri.host?.takeIf { it.isNotBlank() } ?: "Stalker Portal"
            } catch (_: Exception) {
                "Stalker Portal"
            }
        }

        fun buildEndpointCandidates(rawPortalUrl: String, cachedEndpoint: String? = null): List<String> {
            val normalized = normalizePortalInput(rawPortalUrl)
            if (normalized.isBlank()) return emptyList()
            val candidates = LinkedHashSet<String>()

            if (!cachedEndpoint.isNullOrBlank()) {
                candidates.add(cachedEndpoint.trim())
            }

            val uri = try {
                Uri.parse(normalized)
            } catch (_: Exception) {
                null
            } ?: return candidates.toList()

            val origin = extractPortalOrigin(normalized)
            if (origin.isBlank()) return candidates.toList()

            var path = (uri.path ?: "").trimEnd('/')
            if (path.endsWith(".php", ignoreCase = true)) {
                candidates.add("$origin$path")
            }

            if (path.endsWith("/index.html", ignoreCase = true)) {
                path = path.removeSuffix("/index.html")
            }
            if (path.endsWith("/c", ignoreCase = true)) {
                path = path.substring(0, path.length - 2)
            } else if (path.endsWith("/server/load.php", ignoreCase = true)) {
                path = path.substring(0, path.length - "/server/load.php".length)
            } else if (path.endsWith("/portal.php", ignoreCase = true)) {
                path = path.substring(0, path.length - "/portal.php".length)
            }
            path = path.trimEnd('/')

            val rawLowerPath = (uri.path ?: "").trimEnd('/').lowercase()
            val explicitCPortalPath = rawLowerPath == "/c" || rawLowerPath == "/c/index.html"

            if (path.isNotEmpty()) {
                if (path.endsWith("/stalker_portal", ignoreCase = true)) {
                    candidates.add("$origin$path/server/load.php")
                    candidates.add("$origin$path/portal.php")
                } else {
                    candidates.add("$origin$path/portal.php")
                    candidates.add("$origin$path/server/load.php")
                    candidates.add("$origin$path/stalker_portal/server/load.php")
                }
            }

            if (explicitCPortalPath) {
                candidates.add("$origin/c/portal.php")
                candidates.add("$origin/c/server/load.php")
                candidates.add("$origin/portal.php")
                candidates.add("$origin/server/load.php")
                candidates.add("$origin/stalker_portal/server/load.php")
            } else {
                candidates.add("$origin/stalker_portal/server/load.php")
                candidates.add("$origin/portal.php")
                candidates.add("$origin/server/load.php")
                candidates.add("$origin/c/portal.php")
                candidates.add("$origin/c/server/load.php")
            }

            return candidates.toList()
        }

        fun buildRefererUrl(portalUrl: String, endpointUrl: String): String {
            val base = endpointUrl.substringBefore("?")
                .substringBefore("/server/load.php")
                .substringBefore("/portal.php")
                .trimEnd('/')
            if (base.isNotBlank()) {
                val cleanBase = if (base.endsWith("/c/index.html", ignoreCase = true)) {
                    base.removeSuffix("/index.html").removeSuffix("/INDEX.HTML")
                } else {
                    base
                }
                return if (cleanBase.endsWith("/c", ignoreCase = true)) {
                    sanitizeHeaderValue("$cleanBase/")
                } else {
                    sanitizeHeaderValue("$cleanBase/c/")
                }
            }
            val origin = extractPortalOrigin(portalUrl)
            return sanitizeHeaderValue(if (origin.isNotBlank()) "$origin/c/" else portalUrl)
        }

        private fun sanitizeHeaderValue(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                if (ch.code in 32..126) {
                    sb.append(ch)
                }
            }
            return sb.toString().trim()
        }

        private fun extractHostKey(url: String): String {
            return try {
                Uri.parse(normalizePortalInput(url)).host?.lowercase() ?: ""
            } catch (_: Exception) {
                ""
            }
        }

        private fun extractOriginKey(url: String): String {
            return try {
                val uri = Uri.parse(normalizePortalInput(url))
                val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return ""
                if (uri.port != -1) "$host:${uri.port}" else host
            } catch (_: Exception) {
                ""
            }
        }

        private fun encodeQueryComponent(value: String): String {
            return try {
                URLEncoder.encode(value, "UTF-8").replace("+", "%20")
            } catch (_: Exception) {
                value
            }
        }

        private fun buildCookieHeader(
            portal: StalkerPortal,
            includeSessionCookies: Boolean = true
        ): String {
            val cleanMac = sanitizeHeaderValue(portal.macAddress)
            val tz = sanitizeHeaderValue(portalTimezones[portal.id]?.takeIf { it.isNotBlank() } ?: "UTC")
            val sb = StringBuilder("mac=$cleanMac; stb_lang=en; timezone=$tz")
            if (includeSessionCookies) {
                val host = extractHostKey(portal.endpointUrl ?: portal.portalUrl)
                val cookies = if (host.isNotEmpty()) hostSessionCookies[host] else null
                if (!cookies.isNullOrEmpty()) {
                    for ((k, v) in cookies) {
                        if (k != "mac" && k != "stb_lang" && k != "timezone" && v.isNotBlank()) {
                            sb.append("; ").append(k).append('=').append(v)
                        }
                    }
                }
            }
            return sanitizeHeaderValue(sb.toString())
        }

        fun buildHeadersForPortal(portal: StalkerPortal, tokenOverride: String? = null): Map<String, String> {
            val profile = StbDeviceProfile.resolve(portal.stbModel)
            val token = (tokenOverride ?: portal.lastToken)?.trim()
            val map = LinkedHashMap<String, String>()
            map["User-Agent"] = profile.userAgent
            map["X-User-Agent"] = profile.xUserAgent
            map["Cookie"] = buildCookieHeader(portal, includeSessionCookies = true)
            val ep = portal.endpointUrl ?: portal.portalUrl
            val ref = buildRefererUrl(portal.portalUrl, ep)
            if (ref.isNotBlank()) map["Referer"] = ref
            map["Accept"] = "*/*"
            if (!token.isNullOrBlank()) {
                map["Authorization"] = "Bearer ${sanitizeHeaderValue(token)}"
            }
            return map
        }

        fun buildImageHeaders(portal: StalkerPortal): Map<String, String> = buildHeadersForPortal(portal)

        fun buildStreamPlaybackHeaders(
            portal: StalkerPortal,
            streamUrl: String? = null,
            includeLiveSessionAuth: Boolean = false
        ): Map<String, String> {
            val profile = StbDeviceProfile.resolve(portal.stbModel)
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = profile.userAgent
            headers["X-User-Agent"] = profile.xUserAgent
            headers["Accept"] = "*/*"
            val portalHost = extractHostKey(portal.endpointUrl ?: portal.portalUrl)
            val streamHost = if (!streamUrl.isNullOrBlank()) extractHostKey(streamUrl) else ""
            if (includeLiveSessionAuth) {
                val isPlayProxy = !streamUrl.isNullOrBlank() && isPlayPhpEndpoint(streamUrl)
                val isPortalOrSubdomain = streamHost.isEmpty() ||
                    portalHost.isEmpty() ||
                    streamHost == portalHost ||
                    sameRootDomain(streamHost, portalHost)
                if (isPortalOrSubdomain || isPlayProxy) {
                    headers["Cookie"] = buildCookieHeader(portal, includeSessionCookies = true)
                    val ref = buildRefererUrl(portal.portalUrl, portal.endpointUrl ?: portal.portalUrl)
                    if (ref.isNotBlank()) {
                        headers["Referer"] = ref
                    }
                    val token = portal.lastToken?.trim()
                    if (!token.isNullOrBlank()) {
                        headers["Authorization"] = "Bearer ${sanitizeHeaderValue(token)}"
                    }
                }
            } else {
                val isSameHost = streamHost.isEmpty() || portalHost.isEmpty() || streamHost == portalHost
                if (isSameHost) {
                    headers["Cookie"] = buildCookieHeader(portal, includeSessionCookies = false)
                }
            }
            return headers
        }

        private fun optClean(obj: JSONObject?, key: String): String {
            if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
            val raw = obj.opt(key) ?: return ""
            if (raw === JSONObject.NULL) return ""
            val s = raw.toString().trim()
            return if (s.equals("null", ignoreCase = true) || s.equals("undefined", ignoreCase = true)) {
                ""
            } else {
                s
            }
        }

        private fun optIntSafe(obj: JSONObject?, key: String): Int {
            if (obj == null || !obj.has(key) || obj.isNull(key)) return 0
            val raw = obj.opt(key) ?: return 0
            if (raw is Number) return raw.toInt()
            return raw.toString().trim().toIntOrNull() ?: 0
        }

        fun isValidPlayableUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val lower = url.trim().lowercase()
            if (lower in ERROR_LINK_TOKENS) return false
            return STREAM_SCHEMES.any { lower.startsWith(it) }
        }

        fun hasPlayableScheme(cmd: String): Boolean {
            val cleaned = cleanCommandPrefix(cmd)
            return isValidPlayableUrl(cleaned)
        }

        fun cleanCommandPrefix(rawCmd: String): String {
            var out = rawCmd.trim()
                .removeSurrounding("\"")
                .removeSurrounding("'")
                .replace("\\/", "/")
                .replace("&amp;", "&")
                .trim()
            if (out.isEmpty()) return ""

            var changed = true
            while (changed) {
                changed = false
                for (prefix in COMMAND_PREFIXES) {
                    if (out.startsWith(prefix, ignoreCase = true)) {
                        out = out.substring(prefix.length).trim()
                        changed = true
                        break
                    }
                }
            }
            out = out.removeSurrounding("\"").removeSurrounding("'").trim()

            // Strip trailing ffmpeg/VLC CLI options (e.g. "http://.../1.ts -probesize 500000")
            val schemeIdx = findStreamSchemeIndex(out)
            if (schemeIdx >= 0) {
                out = out.substring(schemeIdx)
                val flagMatch = CLI_FLAG_REGEX.find(out)
                if (flagMatch != null) {
                    out = out.substring(0, flagMatch.range.first).trim()
                }
                val newlineIdx = out.indexOfFirst { it == '\r' || it == '\n' }
                if (newlineIdx >= 0) {
                    out = out.substring(0, newlineIdx).trim()
                }
                out = out.trim('"', '\'', ' ')
                if (out.contains(' ')) {
                    out = out.replace(" ", "%20")
                }
            }
            return out
        }

        private fun findStreamSchemeIndex(text: String): Int {
            val lower = text.lowercase()
            var best = -1
            for (scheme in STREAM_SCHEMES) {
                val idx = lower.indexOf(scheme)
                if (idx >= 0 && (best == -1 || idx < best)) {
                    best = idx
                }
            }
            return best
        }

        fun tryDecodeBase64Command(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.length < 12 || trimmed.contains(' ') || trimmed.contains("://")) return null
            if (!trimmed.all {
                    it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                        it == '+' || it == '/' || it == '=' || it == '-' || it == '_'
                }
            ) {
                return null
            }
            return try {
                val flags = if (trimmed.contains('-') || trimmed.contains('_')) {
                    Base64.URL_SAFE or Base64.NO_WRAP
                } else {
                    Base64.DEFAULT
                }
                val decoded = String(Base64.decode(trimmed, flags), Charsets.UTF_8).trim()
                if (decoded.isEmpty()) return null
                if (decoded.startsWith("{")) {
                    val obj = JSONObject(decoded)
                    val inner = optClean(obj, "cmd")
                        .ifBlank { optClean(obj, "url") }
                        .ifBlank { optClean(obj, "stream_url") }
                        .ifBlank { optClean(obj, "src") }
                        .ifBlank { optClean(obj, "link") }
                        .ifBlank { optClean(obj, "file") }
                    inner.ifBlank { null }
                } else if (STREAM_SCHEMES.any { decoded.contains(it, ignoreCase = true) } || decoded.startsWith("/")) {
                    decoded
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

        fun resolveAssetUrl(portalOrigin: String, rawPath: String?, mediaType: StalkerMediaType? = null): String? {
            if (rawPath.isNullOrBlank()) return null
            val clean = rawPath.trim()
            if (clean.equals("null", ignoreCase = true) ||
                clean.equals("false", ignoreCase = true) ||
                clean.equals("undefined", ignoreCase = true)
            ) {
                return null
            }
            if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
                return clean
            }
            if (portalOrigin.isBlank()) return null
            if (clean.startsWith("//")) {
                val scheme = if (portalOrigin.startsWith("https://", ignoreCase = true)) "https:" else "http:"
                return "$scheme$clean"
            }
            if (clean.startsWith("/")) {
                return "$portalOrigin$clean"
            }
            return if (mediaType == StalkerMediaType.ITV && !clean.contains('/')) {
                "$portalOrigin/stalker_portal/misc/logos/320/$clean"
            } else {
                "$portalOrigin/$clean"
            }
        }

        fun isAllCategoryId(categoryId: String?): Boolean {
            val clean = categoryId?.trim().orEmpty()
            return clean.isEmpty() ||
                clean == "*" ||
                clean == "0" ||
                clean.equals("all", ignoreCase = true)
        }

        fun isAllCategoryEntry(id: String, title: String, alias: String = ""): Boolean {
            val cleanId = id.trim()
            val cleanTitle = title.trim()
            val cleanAlias = alias.trim()
            if (cleanId == "*" || cleanId.equals("all", ignoreCase = true)) return true
            if (cleanAlias.equals("all", ignoreCase = true)) return true
            if (cleanTitle.equals("All", ignoreCase = true) ||
                cleanTitle.equals("All Channels", ignoreCase = true) ||
                cleanTitle.equals("All Movies", ignoreCase = true) ||
                cleanTitle.equals("All Shows", ignoreCase = true) ||
                cleanTitle.equals("All Series", ignoreCase = true) ||
                cleanTitle.equals("All VOD", ignoreCase = true) ||
                cleanTitle.equals("الكل", ignoreCase = true) ||
                cleanTitle.equals("جميع القنوات", ignoreCase = true)
            ) {
                return true
            }
            return cleanId == "0" && (cleanTitle.isEmpty() || cleanTitle.contains("all", ignoreCase = true))
        }

        private fun readScalarString(reader: JsonReader): String {
            return when (reader.peek()) {
                JsonToken.NULL -> {
                    reader.nextNull()
                    ""
                }
                JsonToken.BOOLEAN -> reader.nextBoolean().toString()
                JsonToken.NUMBER, JsonToken.STRING -> {
                    val s = reader.nextString().trim()
                    if (s.equals("null", ignoreCase = true) || s.equals("undefined", ignoreCase = true)) "" else s
                }
                else -> {
                    reader.skipValue()
                    ""
                }
            }
        }

        private fun readScalarInt(reader: JsonReader): Int {
            return when (reader.peek()) {
                JsonToken.NULL -> {
                    reader.nextNull()
                    0
                }
                JsonToken.NUMBER -> runCatching { reader.nextInt() }.getOrElse {
                    runCatching { reader.nextDouble().toInt() }.getOrDefault(0)
                }
                JsonToken.STRING -> reader.nextString().trim().toIntOrNull() ?: 0
                JsonToken.BOOLEAN -> if (reader.nextBoolean()) 1 else 0
                else -> {
                    reader.skipValue()
                    0
                }
            }
        }

        private fun readScalarTruthy(reader: JsonReader): Boolean {
            return when (reader.peek()) {
                JsonToken.NULL -> {
                    reader.nextNull()
                    false
                }
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NUMBER -> runCatching { reader.nextInt() != 0 }.getOrDefault(false)
                JsonToken.STRING -> {
                    val s = reader.nextString().trim()
                    s == "1" || s.equals("true", ignoreCase = true)
                }
                else -> {
                    reader.skipValue()
                    false
                }
            }
        }

        private fun readNestedCmdContainer(reader: JsonReader): Triple<Boolean, String, String> {
            var hasNested = false
            var firstUrl = ""
            var firstFileId = ""

            fun readContainerObj() {
                reader.beginObject()
                var u = ""
                var c = ""
                var id = ""
                var fId = ""
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "url" -> u = readScalarString(reader)
                        "cmd" -> c = readScalarString(reader)
                        "id" -> id = readScalarString(reader)
                        "file_id" -> fId = readScalarString(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                hasNested = true
                val chosenUrl = u.ifBlank { c }
                val chosenId = id.ifBlank { fId }
                if (chosenId.isNotBlank() && firstFileId.isBlank()) firstFileId = chosenId
                if (chosenUrl.isNotBlank()) {
                    firstUrl = chosenUrl
                } else if (chosenId.isNotBlank()) {
                    firstUrl = "/media/file_$chosenId.mpg"
                }
            }

            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    var readFirst = false
                    while (reader.hasNext()) {
                        if (!readFirst) {
                            when (reader.peek()) {
                                JsonToken.STRING -> {
                                    val s = readScalarString(reader)
                                    if (s.isNotBlank()) {
                                        hasNested = true
                                        firstUrl = s
                                    }
                                    readFirst = true
                                }
                                JsonToken.BEGIN_OBJECT -> {
                                    readContainerObj()
                                    readFirst = true
                                }
                                else -> reader.skipValue()
                            }
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    var readFirst = false
                    while (reader.hasNext()) {
                        reader.nextName()
                        if (!readFirst && reader.peek() == JsonToken.BEGIN_OBJECT) {
                            readContainerObj()
                            readFirst = true
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
                else -> reader.skipValue()
            }
            return Triple(hasNested, firstUrl, firstFileId)
        }

        private fun readSeriesNumbersStreaming(reader: JsonReader): List<Int> {
            val out = ArrayList<Int>()
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        val n = readScalarInt(reader)
                        if (n > 0) out.add(n)
                    }
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val k = reader.nextName()
                        val v = readScalarInt(reader)
                        val n = if (v > 0) v else k.toIntOrNull() ?: -1
                        if (n > 0) out.add(n)
                    }
                    reader.endObject()
                    out.sort()
                }
                JsonToken.STRING -> {
                    val trimmed = reader.nextString().trim().removePrefix("[").removeSuffix("]")
                    if (trimmed.isNotEmpty()) {
                        for (part in trimmed.split(",")) {
                            part.trim().toIntOrNull()?.takeIf { it > 0 }?.let { out.add(it) }
                        }
                    }
                }
                else -> reader.skipValue()
            }
            return out
        }

        private fun readSubtitlesArrayStreaming(reader: JsonReader, portalOrigin: String): String? {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                return null
            }
            var fallbackUrl: String? = null
            var bestScore = Int.MAX_VALUE
            reader.beginArray()
            while (reader.hasNext()) {
                when (reader.peek()) {
                    JsonToken.STRING -> {
                        val resolved = resolveAssetUrl(portalOrigin, readScalarString(reader))
                        if (resolved != null && fallbackUrl == null) fallbackUrl = resolved
                    }
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        var url = ""
                        var file = ""
                        var src = ""
                        var link = ""
                        var lang = ""
                        var language = ""
                        var title = ""
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "url" -> url = readScalarString(reader)
                                "file" -> file = readScalarString(reader)
                                "src" -> src = readScalarString(reader)
                                "link" -> link = readScalarString(reader)
                                "lang" -> lang = readScalarString(reader)
                                "language" -> language = readScalarString(reader)
                                "title" -> title = readScalarString(reader)
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        val rawUrl = url.ifBlank { file }.ifBlank { src }.ifBlank { link }
                        val resolved = resolveAssetUrl(portalOrigin, rawUrl) ?: continue
                        val resolvedLang = lang.ifBlank { language }.ifBlank { title }
                        val score = com.example.ai.SubtitleExtractor.languagePriorityScore(resolvedLang, resolvedLang)
                        if (score < bestScore) {
                            bestScore = score
                            fallbackUrl = resolved
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endArray()
            return fallbackUrl
        }

        fun parseCategoriesJson(jsonText: String, mediaType: StalkerMediaType): List<StalkerCategory> {
            val out = ArrayList<StalkerCategory>()
            val trimmed = jsonText.trim()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return out

            fun readCategoriesArray(reader: JsonReader) {
                reader.beginArray()
                while (reader.hasNext()) {
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
                    }
                    var id = ""
                    var titleVal = ""
                    var nameVal = ""
                    var alias = ""
                    var censored = false
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "id" -> id = readScalarString(reader)
                            "title" -> titleVal = readScalarString(reader)
                            "name" -> nameVal = readScalarString(reader)
                            "alias" -> alias = readScalarString(reader)
                            "censored" -> censored = readScalarTruthy(reader)
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (id.isBlank()) continue
                    val title = titleVal.ifBlank { nameVal }.trim()
                    if (title.isEmpty()) continue
                    out.add(
                        StalkerCategory(
                            id = id,
                            title = title,
                            alias = alias,
                            censored = censored,
                            mediaType = mediaType,
                            isAllCategory = isAllCategoryEntry(id, title, alias)
                        )
                    )
                }
                reader.endArray()
            }

            return try {
                JsonReader(StringReader(trimmed)).apply { isLenient = true }.use { reader ->
                    when (reader.peek()) {
                        JsonToken.BEGIN_ARRAY -> readCategoriesArray(reader)
                        JsonToken.BEGIN_OBJECT -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (reader.nextName() == "js") {
                                    when (reader.peek()) {
                                        JsonToken.BEGIN_ARRAY -> readCategoriesArray(reader)
                                        JsonToken.BEGIN_OBJECT -> {
                                            reader.beginObject()
                                            while (reader.hasNext()) {
                                                if (reader.nextName() == "data" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                                                    readCategoriesArray(reader)
                                                } else {
                                                    reader.skipValue()
                                                }
                                            }
                                            reader.endObject()
                                        }
                                        else -> reader.skipValue()
                                    }
                                } else {
                                    reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        else -> {}
                    }
                }
                out
            } catch (_: Throwable) {
                emptyList()
            }
        }

        data class StreamOrderedResult(
            val portal: StalkerPortal,
            val portalOrigin: String,
            val totalItems: Int,
            val totalParsed: Int,
            val page: Int,
            val hasMore: Boolean,
            val strategyUsed: String
        )

        fun parseOrderedListJson(
            jsonText: String,
            portalId: String,
            portalOrigin: String,
            mediaType: StalkerMediaType,
            categoryId: String,
            fallbackParentCmd: String = "",
            movieIdContext: String = "",
            seasonIdContext: String = "",
            requestedPage: Int = 1
        ): StalkerPageResult {
            val trimmed = jsonText.trim()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                return StalkerPageResult(emptyList(), 0, requestedPage.coerceAtLeast(1), false)
            }
            return JsonReader(StringReader(trimmed)).apply { isLenient = true }.use { reader ->
                parseOrderedListFromReader(
                    reader = reader,
                    portalId = portalId,
                    portalOrigin = portalOrigin,
                    mediaType = mediaType,
                    categoryId = categoryId,
                    fallbackParentCmd = fallbackParentCmd,
                    movieIdContext = movieIdContext,
                    seasonIdContext = seasonIdContext,
                    requestedPage = requestedPage
                )
            }
        }

        fun parseOrderedListFromReader(
            reader: JsonReader,
            portalId: String,
            portalOrigin: String,
            mediaType: StalkerMediaType,
            categoryId: String,
            fallbackParentCmd: String = "",
            movieIdContext: String = "",
            seasonIdContext: String = "",
            requestedPage: Int = 1,
            firstBatchSize: Int = 0,
            chunkBatchSize: Int = Int.MAX_VALUE,
            onBatch: ((batch: List<StalkerMediaItem>, isFirst: Boolean) -> Unit)? = null
        ): StalkerPageResult {
            val cleanFallbackCmd = if (fallbackParentCmd.equals("null", ignoreCase = true)) "" else fallbackParentCmd
            val inSpecificSeason = seasonIdContext.isNotBlank() && seasonIdContext != "0"
            val skipSubtitles = (mediaType == StalkerMediaType.ITV)

            var rawTotalItems = 0
            var maxPageItems = 14
            var curPage = requestedPage.coerceAtLeast(1)
            var isUnpaginatedArray = false
            var arrLength = 0
            var totalParsedItems = 0
            var firstBatchEmitted = false
            val batchBufferSize = if (onBatch != null) {
                firstBatchSize.coerceAtLeast(64).coerceAtMost(1024)
            } else {
                64
            }
            val items = ArrayList<StalkerMediaItem>(batchBufferSize)

            fun flushBatchIfNeeded(force: Boolean) {
                val cb = onBatch ?: return
                if (items.isEmpty()) return
                val threshold = if (!firstBatchEmitted && firstBatchSize > 0) firstBatchSize else chunkBatchSize
                if (force || items.size >= threshold) {
                    val isFirst = !firstBatchEmitted
                    firstBatchEmitted = true
                    val out = ArrayList<StalkerMediaItem>(items)
                    items.clear()
                    cb(out, isFirst)
                }
            }

            fun readItemsArray(r: JsonReader) {
                r.beginArray()
                var rowIdx = 0
                while (r.hasNext()) {
                    val idx = rowIdx++
                    if (r.peek() != JsonToken.BEGIN_OBJECT) {
                        r.skipValue()
                        continue
                    }

                    var idPrimary = ""
                    var chId = ""
                    var streamIdAttr = ""
                    var fileIdAttr = ""
                    var nameAttr = ""
                    var oNameAttr = ""
                    var titleAttr = ""
                    var fileNameAttr = ""
                    var cmdAttr = ""
                    var urlAttr = ""
                    var cmdsTuple: Triple<Boolean, String, String>? = null
                    var filesTuple: Triple<Boolean, String, String>? = null
                    var isSeriesFlag = false
                    var isSeasonFlag = false
                    var isEpisodeFlag = false
                    var isFolderFlag = false
                    var typeAttr = ""
                    var hasFilesFlag = false
                    var contExt = ""
                    var targetCont = ""
                    var extAttr = ""
                    var extShort = ""
                    var seriesArr: List<Int> = emptyList()
                    var episodeNumPrimary = 0
                    var seriesNumFallback = 0
                    var seasonNum = 0
                    var screenshotUri = ""
                    var posterUrl = ""
                    var cover = ""
                    var pic = ""
                    var logo = ""
                    var year = ""
                    var ratingImdb = ""
                    var ratingKino = ""
                    var desc = ""
                    var videoId = ""
                    var movieIdAttr = ""
                    var seasonIdAttr = ""
                    var tvGenreId = ""
                    var categoryIdAttr = ""
                    var subUrlAttr = ""
                    var subsUrlAttr = ""
                    var subStrAttr = ""
                    var subArrUrl: String? = null
                    var srtAttr = ""
                    var subShortAttr = ""
                    var extSubAttr = ""
                    var subsArrayUrl: String? = null

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "id" -> idPrimary = readScalarString(reader)
                            "ch_id" -> chId = readScalarString(reader)
                            "stream_id" -> streamIdAttr = readScalarString(reader)
                            "file_id" -> fileIdAttr = readScalarString(reader)
                            "name" -> nameAttr = readScalarString(reader)
                            "o_name" -> oNameAttr = readScalarString(reader)
                            "title" -> titleAttr = readScalarString(reader)
                            "file_name" -> fileNameAttr = readScalarString(reader)
                            "cmd" -> cmdAttr = readScalarString(reader)
                            "url" -> urlAttr = readScalarString(reader)
                            "cmds" -> cmdsTuple = readNestedCmdContainer(reader)
                            "files" -> filesTuple = readNestedCmdContainer(reader)
                            "is_series" -> isSeriesFlag = readScalarTruthy(reader)
                            "is_season" -> isSeasonFlag = readScalarTruthy(reader)
                            "is_episode" -> isEpisodeFlag = readScalarTruthy(reader)
                            "is_folder" -> isFolderFlag = readScalarTruthy(reader)
                            "type" -> typeAttr = readScalarString(reader)
                            "has_files" -> hasFilesFlag = readScalarTruthy(reader)
                            "container_extension" -> contExt = readScalarString(reader)
                            "target_container" -> targetCont = readScalarString(reader)
                            "extension" -> extAttr = readScalarString(reader)
                            "ext" -> extShort = readScalarString(reader)
                            "series" -> seriesArr = readSeriesNumbersStreaming(reader)
                            "episode_number" -> episodeNumPrimary = readScalarInt(reader)
                            "series_number" -> seriesNumFallback = readScalarInt(reader)
                            "season_number" -> seasonNum = readScalarInt(reader)
                            "screenshot_uri" -> screenshotUri = readScalarString(reader)
                            "poster_url" -> posterUrl = readScalarString(reader)
                            "cover" -> cover = readScalarString(reader)
                            "pic" -> pic = readScalarString(reader)
                            "logo" -> logo = readScalarString(reader)
                            "year" -> year = readScalarString(reader)
                            "rating_imdb" -> ratingImdb = readScalarString(reader)
                            "rating_kinopoisk" -> ratingKino = readScalarString(reader)
                            "description" -> desc = if (skipSubtitles) {
                                reader.skipValue()
                                ""
                            } else {
                                readScalarString(reader)
                            }
                            "video_id" -> videoId = readScalarString(reader)
                            "movie_id" -> movieIdAttr = readScalarString(reader)
                            "season_id" -> seasonIdAttr = readScalarString(reader)
                            "tv_genre_id" -> tvGenreId = readScalarString(reader)
                            "category_id" -> categoryIdAttr = readScalarString(reader)
                            "subtitle_url" -> if (skipSubtitles) reader.skipValue() else subUrlAttr = readScalarString(reader)
                            "subtitles_url" -> if (skipSubtitles) reader.skipValue() else subsUrlAttr = readScalarString(reader)
                            "subtitle" -> if (skipSubtitles) {
                                reader.skipValue()
                            } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                subArrUrl = readSubtitlesArrayStreaming(reader, portalOrigin)
                            } else {
                                subStrAttr = readScalarString(reader)
                            }
                            "srt" -> if (skipSubtitles) reader.skipValue() else srtAttr = readScalarString(reader)
                            "sub" -> if (skipSubtitles) reader.skipValue() else subShortAttr = readScalarString(reader)
                            "ext_sub" -> if (skipSubtitles) reader.skipValue() else extSubAttr = readScalarString(reader)
                            "subtitles" -> if (skipSubtitles) {
                                reader.skipValue()
                            } else {
                                subsArrayUrl = readSubtitlesArrayStreaming(reader, portalOrigin)
                            }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    val id = idPrimary
                        .ifBlank { chId }
                        .ifBlank { streamIdAttr }
                        .ifBlank { fileIdAttr }
                        .ifBlank { "row_$idx" }
                    val name = nameAttr
                        .ifBlank { oNameAttr }
                        .ifBlank { titleAttr }
                        .ifBlank { fileNameAttr }
                        .trim()
                    if (name.isEmpty()) continue

                    var cmd = cmdAttr.ifBlank { urlAttr }
                    var nestedFileId = ""
                    var hasNestedCmds = false
                    if (cmdsTuple != null && cmd.isBlank()) {
                        if (cmdsTuple.first) hasNestedCmds = true
                        if (cmdsTuple.third.isNotBlank()) nestedFileId = cmdsTuple.third
                        cmd = cmdsTuple.second
                    }
                    if (filesTuple != null && cmd.isBlank()) {
                        if (filesTuple.first) hasNestedCmds = true
                        if (filesTuple.third.isNotBlank() && nestedFileId.isBlank()) nestedFileId = filesTuple.third
                        cmd = filesTuple.second
                    }

                    val finalIsFolder = isFolderFlag || typeAttr.equals("folder", ignoreCase = true)
                    val rawContainerExt = contExt
                        .ifBlank { targetCont }
                        .ifBlank { extAttr }
                        .ifBlank { extShort }
                        .ifBlank { extractExtensionFromText(cmd) }
                    val containerExtension = normalizeExtension(rawContainerExt)
                    val episodeNum = if (episodeNumPrimary > 0) episodeNumPrimary else seriesNumFallback

                    val kind = when (mediaType) {
                        StalkerMediaType.ITV -> StalkerItemKind.CHANNEL
                        StalkerMediaType.VOD -> when {
                            movieIdContext.isNotBlank() && isSeasonFlag -> StalkerItemKind.FOLDER
                            movieIdContext.isNotBlank() && (isEpisodeFlag || inSpecificSeason || episodeNum > 0) -> StalkerItemKind.EPISODE
                            finalIsFolder || isSeasonFlag -> StalkerItemKind.FOLDER
                            isSeriesFlag || seriesArr.isNotEmpty() -> StalkerItemKind.SHOW
                            else -> StalkerItemKind.MOVIE
                        }
                        StalkerMediaType.SERIES -> when {
                            isSeasonFlag || finalIsFolder -> StalkerItemKind.FOLDER
                            movieIdContext.isNotBlank() && !inSpecificSeason && (seriesArr.isNotEmpty() || seasonNum > 0) && !isEpisodeFlag ->
                                StalkerItemKind.FOLDER
                            isEpisodeFlag || inSpecificSeason -> StalkerItemKind.EPISODE
                            movieIdContext.isNotBlank() -> {
                                val looksPlayable = hasNestedCmds ||
                                    hasFilesFlag ||
                                    episodeNum > 0 ||
                                    cmd.contains("/media/", ignoreCase = true) ||
                                    hasPlayableScheme(cmd) ||
                                    (containerExtension.isNotBlank() && seriesArr.isEmpty() && seasonNum <= 0) ||
                                    (cmd.isNotBlank() && seriesArr.isEmpty() && seasonNum <= 0)
                                if (looksPlayable && !isSeasonFlag && seriesArr.isEmpty()) {
                                    StalkerItemKind.EPISODE
                                } else {
                                    StalkerItemKind.FOLDER
                                }
                            }
                            else -> StalkerItemKind.SHOW
                        }
                    }

                    val rawPoster = screenshotUri
                        .ifBlank { posterUrl }
                        .ifBlank { cover }
                        .ifBlank { pic }
                        .ifBlank { logo }
                        .ifBlank { null }

                    val resolvedPoster = resolveAssetUrl(portalOrigin, rawPoster, mediaType)
                    val cleanYear = if (year.isNotBlank() && year != "0") year else ""
                    val rawRating = ratingImdb.ifBlank { ratingKino }
                    val cleanRating = if (rawRating.isNotBlank() && rawRating != "0" && rawRating != "N/A") rawRating else ""

                    val resolvedMovieId = videoId
                        .ifBlank { movieIdAttr }
                        .ifBlank { movieIdContext.ifBlank { id } }
                    val resolvedSeasonId = seasonIdAttr
                        .ifBlank { if (kind == StalkerItemKind.FOLDER) id else seasonIdContext }
                    val resolvedStreamId = streamIdAttr
                        .ifBlank { chId }
                        .ifBlank { nestedFileId }
                        .ifBlank { extractStreamIdFromText(cmd) }
                        .ifBlank { extractStreamIdFromText(id) }
                        .ifBlank { if (!id.startsWith("row_")) id else "" }
                    val itemCatId = tvGenreId
                        .ifBlank { categoryIdAttr }
                        .ifBlank { categoryId }

                    val rawSubDirect = subUrlAttr
                        .ifBlank { subsUrlAttr }
                        .ifBlank { subStrAttr }
                        .ifBlank { srtAttr }
                        .ifBlank { subShortAttr }
                        .ifBlank { extSubAttr }
                    val rawSubUrl = if (rawSubDirect.isNotBlank() && !rawSubDirect.startsWith("{") && !rawSubDirect.startsWith("[")) {
                        resolveAssetUrl(portalOrigin, rawSubDirect)
                    } else {
                        subsArrayUrl ?: subArrUrl
                    }

                    totalParsedItems++
                    items.add(
                        StalkerMediaItem(
                            id = id,
                            portalId = portalId,
                            mediaType = mediaType,
                            kind = kind,
                            name = name,
                            cmd = cmd,
                            parentCmd = cleanFallbackCmd.ifBlank { cmd },
                            logoUrl = resolvedPoster,
                            categoryId = itemCatId,
                            year = cleanYear,
                            rating = cleanRating,
                            description = desc,
                            movieId = resolvedMovieId,
                            seasonId = resolvedSeasonId,
                            seriesNumbers = seriesArr,
                            seriesNumber = episodeNum,
                            hasFiles = hasFilesFlag,
                            streamId = resolvedStreamId,
                            containerExtension = containerExtension,
                            subtitleUrl = rawSubUrl
                        )
                    )
                    flushBatchIfNeeded(force = false)
                }
                r.endArray()
                arrLength = rowIdx
                flushBatchIfNeeded(force = true)
            }

            try {
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> {
                        readItemsArray(reader)
                        rawTotalItems = arrLength
                        maxPageItems = arrLength.coerceAtLeast(14)
                        isUnpaginatedArray = true
                    }
                    JsonToken.BEGIN_OBJECT -> {
                        var foundValidJs = false
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "js") {
                                when (reader.peek()) {
                                    JsonToken.BEGIN_OBJECT -> {
                                        foundValidJs = true
                                        reader.beginObject()
                                        while (reader.hasNext()) {
                                            when (reader.nextName()) {
                                                "data" -> if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                                    readItemsArray(reader)
                                                } else {
                                                    reader.skipValue()
                                                }
                                                "total_items" -> rawTotalItems = readScalarInt(reader)
                                                "max_page_items" -> {
                                                    val v = readScalarInt(reader)
                                                    if (v > 0) maxPageItems = v
                                                }
                                                "cur_page" -> {
                                                    val rp = readScalarInt(reader)
                                                    if (rp > 0) {
                                                        curPage = rp.coerceAtLeast(requestedPage.coerceAtLeast(1))
                                                    }
                                                }
                                                else -> reader.skipValue()
                                            }
                                        }
                                        reader.endObject()
                                    }
                                    JsonToken.BEGIN_ARRAY -> {
                                        foundValidJs = true
                                        readItemsArray(reader)
                                        rawTotalItems = arrLength
                                        maxPageItems = arrLength.coerceAtLeast(14)
                                        isUnpaginatedArray = true
                                    }
                                    else -> reader.skipValue()
                                }
                            } else {
                                reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (!foundValidJs) {
                            return StalkerPageResult(emptyList(), 0, requestedPage.coerceAtLeast(1), false)
                        }
                    }
                    else -> return StalkerPageResult(emptyList(), 0, requestedPage.coerceAtLeast(1), false)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return StalkerPageResult(emptyList(), 0, requestedPage.coerceAtLeast(1), false)
            }

            val loadedCountEstimate = if (curPage > 0 && maxPageItems > 0) {
                (curPage - 1) * maxPageItems + totalParsedItems
            } else {
                totalParsedItems
            }
            val hasMore = !isUnpaginatedArray && arrLength > 0 && (
                (rawTotalItems > loadedCountEstimate) ||
                    (rawTotalItems <= 0 && maxPageItems > 0 && arrLength >= maxPageItems)
                )
            val reportedTotal = if (rawTotalItems > 0) {
                rawTotalItems.coerceAtLeast(loadedCountEstimate)
            } else {
                loadedCountEstimate.coerceAtLeast(totalParsedItems)
            }
            return StalkerPageResult(
                items = if (onBatch != null) emptyList() else items,
                totalItems = reportedTotal,
                page = curPage,
                hasMore = hasMore
            )
        }

        fun expandSeriesEpisodesFromNumbers(
            parent: StalkerMediaItem,
            numbers: List<Int>
        ): List<StalkerMediaItem> {
            val usableCmd = parent.cmd.ifBlank { parent.parentCmd }
            return numbers.map { epNum ->
                StalkerMediaItem(
                    id = "${parent.id}_ep_$epNum",
                    portalId = parent.portalId,
                    mediaType = parent.mediaType,
                    kind = StalkerItemKind.EPISODE,
                    name = "Episode $epNum",
                    cmd = usableCmd,
                    parentCmd = parent.parentCmd.ifBlank { usableCmd },
                    logoUrl = parent.logoUrl,
                    categoryId = parent.categoryId,
                    year = parent.year,
                    rating = parent.rating,
                    description = parent.description,
                    movieId = parent.movieId.ifBlank { parent.id },
                    seasonId = parent.seasonId.ifBlank { if (parent.kind == StalkerItemKind.FOLDER) parent.id else "0" },
                    seriesNumbers = emptyList(),
                    seriesNumber = epNum,
                    hasFiles = parent.hasFiles,
                    streamId = parent.streamId,
                    containerExtension = parent.containerExtension
                )
            }
        }

        private fun normalizeExtension(raw: String): String {
            val first = raw.trim()
                .substringBefore(',')
                .substringBefore(';')
                .trim()
                .removePrefix(".")
                .lowercase()
            if (first in INVALID_EXT_TOKENS) return ""
            return if (first.length in 2..6 && first.all { it in 'a'..'z' || it in '0'..'9' }) first else ""
        }

        private fun extractExtensionFromText(text: String): String {
            if (text.isBlank()) return ""
            val hasDot = text.indexOf('.') >= 0
            val hasExtParam = text.contains("extension=", ignoreCase = true)
            if (!hasDot && !hasExtParam) return ""
            if (hasExtParam) {
                val queryMatch = QUERY_EXT_REGEX.find(text)
                if (queryMatch != null) return queryMatch.groupValues[1].lowercase()
            }
            if (!hasDot) return ""
            val pathPart = text.substringBefore('?').substringBefore(' ')
            val extMatch = PATH_EXT_REGEX.find(pathPart)
            return extMatch?.groupValues?.get(1)?.lowercase().orEmpty()
        }

        private fun extractStreamIdFromText(text: String): String {
            val clean = text.trim()
            if (clean.isBlank()) return ""
            if (clean.all { it in '0'..'9' }) return clean
            if (clean.endsWith('_')) {
                TRAIL_UNDER_DIGITS_REGEX.find(clean)?.let { return it.groupValues[1] }
            }
            if (clean.contains("stream=")) {
                QUERY_STREAM_ID_REGEX.find(clean)?.let { match ->
                    val v = match.groupValues[1].substringBefore('.')
                    if (v.isNotBlank()) return v
                }
            }
            if (clean.contains('/')) {
                PATH_MEDIA_ID_REGEX.find(clean)?.let { return it.groupValues[1] }
                if (clean.contains("/file_", ignoreCase = true)) {
                    FILE_ID_REGEX.find(clean)?.let { return it.groupValues[1] }
                }
                if (clean.indexOf('.') >= 0) {
                    EXT_DIGITS_ID_REGEX.find(clean)?.let { return it.groupValues[1] }
                }
            }
            return ""
        }

        internal fun isPlayPhpEndpoint(url: String): Boolean {
            val lower = url.lowercase()
            return lower.contains("/play/live.php") ||
                lower.contains("/play/movie.php") ||
                lower.contains("/play/series.php") ||
                (lower.contains("/play/") && lower.contains(".php"))
        }

        private fun needsPlayToken(url: String): Boolean {
            if (!isPlayPhpEndpoint(url)) return false
            val match = PLAY_TOKEN_PARAM_REGEX.find(url)
            return match == null || match.groupValues[1].trim().isBlank()
        }

        /**
         * Strips `play_token` and `token` query parameters from Stalker `/play/live.php`,
         * `/play/movie.php`, and `/play/series.php` URLs while preserving `mac`, `stream`,
         * `type` (`movie`/`series`), and all other non-token parameters untouched.
         * For live `/play/live.php` URLs with [preferLiveM3u8] = true, also switches
         * `extension=ts` (or missing/empty extension) to `extension=m3u8`.
         */
        fun toTokenlessPlayUrl(
            url: String,
            mediaType: StalkerMediaType? = null,
            preferLiveM3u8: Boolean = true
        ): String {
            val trimmed = url.trim()
            if (trimmed.isEmpty() || !isPlayPhpEndpoint(trimmed)) return trimmed
            val qIdx = trimmed.indexOf('?')
            if (qIdx < 0) return trimmed
            val base = trimmed.substring(0, qIdx)
            val rawQuery = trimmed.substring(qIdx + 1).substringBefore('#')
            val fragment = if (trimmed.contains('#')) "#" + trimmed.substringAfter('#') else ""

            val queryMap = LinkedHashMap<String, String>()
            if (rawQuery.isNotBlank()) {
                for (pair in rawQuery.split('&')) {
                    if (pair.isBlank()) continue
                    val eq = pair.indexOf('=')
                    val k = if (eq >= 0) pair.substring(0, eq).trim() else pair.trim()
                    val v = if (eq >= 0) pair.substring(eq + 1).trim() else ""
                    if (k.isEmpty()) continue
                    if (k.equals("play_token", ignoreCase = true) || k.equals("token", ignoreCase = true)) {
                        continue
                    }
                    queryMap[k] = v
                }
            }

            val lowerBase = base.lowercase()
            val isLivePlay = lowerBase.contains("/play/live.php") || mediaType == StalkerMediaType.ITV
            if (isLivePlay && preferLiveM3u8) {
                val curExt = queryMap["extension"]?.lowercase().orEmpty()
                if (curExt.isBlank() || curExt == "null" || curExt == "undefined" || curExt == "hls" || curExt == "ts") {
                    queryMap["extension"] = "m3u8"
                }
            }

            val rebuiltQuery = queryMap.entries.joinToString("&") { (k, v) ->
                if (k.equals("mac", ignoreCase = true)) {
                    "$k=$v"
                } else {
                    "$k=${v.replace(" ", "%20")}"
                }
            }
            return if (rebuiltQuery.isNotEmpty()) "$base?$rebuiltQuery$fragment" else "$base$fragment"
        }

        fun repairPlayEndpointUrl(
            url: String,
            macAddress: String,
            mediaType: StalkerMediaType,
            fallbackStreamId: String = "",
            fallbackExtension: String = "",
            tokenFromJson: String = "",
            preferLiveM3u8: Boolean = true
        ): String {
            if (!isPlayPhpEndpoint(url)) return url
            val qIdx = url.indexOf('?')
            val base = if (qIdx >= 0) url.substring(0, qIdx) else url
            val rawQuery = if (qIdx >= 0) url.substring(qIdx + 1).substringBefore('#') else ""
            val fragment = if (url.contains('#')) "#" + url.substringAfter('#') else ""

            val queryMap = LinkedHashMap<String, String>()
            if (rawQuery.isNotBlank()) {
                for (pair in rawQuery.split('&')) {
                    if (pair.isBlank()) continue
                    val eq = pair.indexOf('=')
                    if (eq >= 0) {
                        val k = pair.substring(0, eq).trim()
                        val v = pair.substring(eq + 1).trim()
                        if (k.isNotEmpty()) queryMap[k] = v
                    } else {
                        queryMap[pair.trim()] = ""
                    }
                }
            }

            if (macAddress.isNotBlank()) {
                val existingMac = queryMap["mac"].orEmpty()
                if (existingMac.isBlank() || existingMac.contains("%3A", ignoreCase = true)) {
                    queryMap["mac"] = macAddress
                }
            }

            if (queryMap["stream"].isNullOrBlank() && fallbackStreamId.isNotBlank()) {
                queryMap["stream"] = fallbackStreamId
            }

            val lowerBase = base.lowercase()
            val isLivePlay = lowerBase.contains("/play/live.php") || mediaType == StalkerMediaType.ITV
            if (isLivePlay) {
                val curExt = queryMap["extension"]?.lowercase().orEmpty()
                if (curExt.isBlank() || curExt == "null" || curExt == "undefined" || curExt == "hls" || (curExt == "m3u8" && !preferLiveM3u8)) {
                    queryMap["extension"] = if (preferLiveM3u8) "m3u8" else "ts"
                } else if (curExt == "ts" && preferLiveM3u8) {
                    queryMap["extension"] = "m3u8"
                }
            } else {
                val curStream = queryMap["stream"].orEmpty()
                val streamHasExt = PATH_EXT_REGEX.containsMatchIn(curStream)
                val curExtNorm = normalizeExtension(queryMap["extension"].orEmpty())
                if (queryMap.containsKey("extension") && curExtNorm.isBlank()) {
                    queryMap["extension"] = normalizeExtension(fallbackExtension).ifBlank { "mp4" }
                } else if (!queryMap.containsKey("extension") && !streamHasExt && normalizeExtension(fallbackExtension).isNotBlank()) {
                    queryMap["extension"] = normalizeExtension(fallbackExtension)
                }
            }

            if (queryMap["play_token"].isNullOrBlank() && tokenFromJson.isNotBlank()) {
                queryMap["play_token"] = tokenFromJson
            }

            val rebuiltQuery = queryMap.entries.joinToString("&") { (k, v) ->
                if (k.equals("mac", ignoreCase = true)) {
                    "$k=$v"
                } else {
                    "$k=${v.replace(" ", "%20")}"
                }
            }
            return if (rebuiltQuery.isNotEmpty()) "$base?$rebuiltQuery$fragment" else "$base$fragment"
        }

        fun parseCreateLinkUrl(
            jsonText: String,
            portalOrigin: String,
            fallbackCmd: String = "",
            macAddress: String = "",
            mediaType: StalkerMediaType = StalkerMediaType.ITV,
            fallbackStreamId: String = "",
            fallbackExtension: String = "",
            preferLiveM3u8: Boolean = true
        ): String? {
            try {
                val trimmed = jsonText.trim()
                if (trimmed.startsWith("{")) {
                    val root = JSONObject(trimmed)
                    val js = root.opt("js")
                    val rawCmd = when (js) {
                        is JSONObject -> optClean(js, "cmd")
                            .ifBlank { optClean(js, "url") }
                            .ifBlank { optClean(js, "stream_url") }
                            .ifBlank { optClean(js, "link") }
                        is String -> js.trim()
                        else -> optClean(root, "cmd").ifBlank { optClean(root, "url") }
                    }
                    val tokenFromJson = when (js) {
                        is JSONObject -> optClean(js, "play_token").ifBlank { optClean(js, "token") }
                        else -> ""
                    }.ifBlank { optClean(root, "play_token") }
                    val idFromJson = when (js) {
                        is JSONObject -> optClean(js, "stream_id").ifBlank { optClean(js, "id") }
                        else -> ""
                    }
                    val effectiveFallbackId = fallbackStreamId.ifBlank { extractStreamIdFromText(idFromJson) }

                    val decoded = tryDecodeBase64Command(rawCmd) ?: rawCmd
                    val cleaned = cleanCommandPrefix(decoded)
                    if (isAcceptableResolvedTarget(cleaned)) {
                        val resolved = resolveStreamUrl(portalOrigin, cleaned)
                        return repairPlayEndpointUrl(
                            url = resolved,
                            macAddress = macAddress,
                            mediaType = mediaType,
                            fallbackStreamId = effectiveFallbackId,
                            fallbackExtension = fallbackExtension,
                            tokenFromJson = tokenFromJson,
                            preferLiveM3u8 = preferLiveM3u8
                        )
                    }
                }
            } catch (_: Exception) {}

            val decodedFallback = tryDecodeBase64Command(fallbackCmd) ?: fallbackCmd
            val cleanedFallback = cleanCommandPrefix(decodedFallback)
            if (isValidPlayableUrl(cleanedFallback) && !isLoopbackUrl(cleanedFallback)) {
                return repairPlayEndpointUrl(
                    url = cleanedFallback,
                    macAddress = macAddress,
                    mediaType = mediaType,
                    fallbackStreamId = fallbackStreamId,
                    fallbackExtension = fallbackExtension,
                    preferLiveM3u8 = preferLiveM3u8
                )
            }
            return null
        }

        private fun isAcceptableResolvedTarget(cleaned: String): Boolean {
            if (cleaned.isBlank()) return false
            val lower = cleaned.lowercase()
            if (lower in ERROR_LINK_TOKENS) return false
            if (isValidPlayableUrl(cleaned)) return true
            // Accept genuine server-relative path (e.g. /play/123.ts), reject error strings with spaces
            return cleaned.startsWith("/") && !cleaned.contains(' ')
        }

        private fun isLoopbackUrl(url: String): Boolean {
            return try {
                val host = Uri.parse(url).host?.lowercase() ?: return false
                host in LOOPBACK_HOSTS
            } catch (_: Exception) {
                false
            }
        }

        private fun resolveStreamUrl(portalOrigin: String, url: String): String {
            if (isValidPlayableUrl(url)) {
                if (isLoopbackUrl(url) && portalOrigin.isNotBlank()) {
                    try {
                        val originUri = Uri.parse(portalOrigin)
                        val parsed = Uri.parse(url)
                        val host = originUri.host
                        if (!host.isNullOrBlank()) {
                            val scheme = originUri.scheme ?: parsed.scheme ?: "http"
                            val port = when {
                                parsed.port != -1 && parsed.port != 80 && parsed.port != 443 -> parsed.port
                                originUri.port != -1 -> originUri.port
                                else -> -1
                            }
                            val authority = if (port != -1) "$host:$port" else host
                            return parsed.buildUpon()
                                .scheme(scheme)
                                .encodedAuthority(authority)
                                .build()
                                .toString()
                        }
                    } catch (_: Exception) {}
                }
                return url
            }
            if (portalOrigin.isBlank()) return url
            if (url.startsWith("//")) {
                val scheme = if (portalOrigin.startsWith("https://", ignoreCase = true)) "https:" else "http:"
                return "$scheme$url"
            }
            return if (url.startsWith("/")) "$portalOrigin$url" else "$portalOrigin/$url"
        }

        private fun parseSeriesArray(raw: Any?): List<Int> {
            val out = ArrayList<Int>()
            when (raw) {
                is JSONArray -> {
                    for (i in 0 until raw.length()) {
                        val n = raw.optInt(i, -1)
                        if (n > 0) out.add(n)
                    }
                }
                is JSONObject -> {
                    val keys = raw.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = raw.optInt(k, -1)
                        val n = if (v > 0) v else k.toIntOrNull() ?: -1
                        if (n > 0) out.add(n)
                    }
                    out.sort()
                }
                is String -> {
                    val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
                    if (trimmed.isNotEmpty()) {
                        for (part in trimmed.split(",")) {
                            part.trim().toIntOrNull()?.takeIf { it > 0 }?.let { out.add(it) }
                        }
                    }
                }
            }
            return out
        }

        private fun isTruthy(v: Any?): Boolean {
            return v == 1 || v == true || v?.toString() == "1" || v?.toString()?.equals("true", ignoreCase = true) == true
        }

        internal fun isAuthErrorResponse(body: String, allowBooleanFalseJs: Boolean = false): Boolean {
            val trimmed = body.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return true
            if (trimmed.contains("Authorization failed", ignoreCase = true) ||
                trimmed.contains("token expired", ignoreCase = true) ||
                trimmed.contains("invalid token", ignoreCase = true) ||
                trimmed.contains("access denied", ignoreCase = true) ||
                trimmed.contains("\"status\":0", ignoreCase = true) ||
                trimmed.contains("\"status\":\"0\"", ignoreCase = true)
            ) {
                return true
            }
            return try {
                val root = JSONObject(trimmed)
                val js = root.opt("js")
                val isFalseJs = js == false || (js is String && js.equals("false", ignoreCase = true))
                (!allowBooleanFalseJs && isFalseJs) ||
                    (root.optString("error").isNotBlank() && (js == null || isFalseJs))
            } catch (_: Exception) {
                false
            }
        }

        private fun extractSubtitleUrlFromJson(obj: JSONObject?, portalOrigin: String): String? {
            if (obj == null) return null
            val directKeys = listOf("subtitle_url", "subtitles_url", "subtitle", "srt", "sub", "ext_sub")
            for (k in directKeys) {
                val raw = optClean(obj, k)
                if (raw.isNotBlank() && !raw.startsWith("{") && !raw.startsWith("[")) {
                    return resolveAssetUrl(portalOrigin, raw)
                }
            }
            val arr = obj.optJSONArray("subtitles") ?: obj.optJSONArray("subtitle")
            if (arr != null && arr.length() > 0) {
                var fallbackUrl: String? = null
                var bestScore = Int.MAX_VALUE
                for (i in 0 until arr.length()) {
                    when (val elem = arr.opt(i)) {
                        is String -> {
                            val resolved = resolveAssetUrl(portalOrigin, elem)
                            if (resolved != null && fallbackUrl == null) fallbackUrl = resolved
                        }
                        is JSONObject -> {
                            val rawUrl = optClean(elem, "url")
                                .ifBlank { optClean(elem, "file") }
                                .ifBlank { optClean(elem, "src") }
                                .ifBlank { optClean(elem, "link") }
                            val resolved = resolveAssetUrl(portalOrigin, rawUrl) ?: continue
                            val lang = optClean(elem, "lang")
                                .ifBlank { optClean(elem, "language") }
                                .ifBlank { optClean(elem, "title") }
                            val score = com.example.ai.SubtitleExtractor.languagePriorityScore(lang, lang)
                            if (score < bestScore) {
                                bestScore = score
                                fallbackUrl = resolved
                            }
                        }
                    }
                }
                return fallbackUrl
            }
            return null
        }

        private fun isEmptyJsResponse(body: String): Boolean {
            return try {
                val trimmed = body.trim()
                if (!trimmed.startsWith("{")) return true
                val root = JSONObject(trimmed)
                val js = root.opt("js")
                when (js) {
                    null, JSONObject.NULL -> true
                    is Boolean -> !js
                    is String -> js.isBlank() || js.equals("false", ignoreCase = true) || js.equals("null", ignoreCase = true)
                    is JSONArray -> js.length() == 0
                    is JSONObject -> optClean(js, "cmd").isBlank() && optClean(js, "url").isBlank() && !js.has("data")
                    else -> false
                }
            } catch (_: Exception) {
                true
            }
        }
        private fun isDeviceProfileRejected(body: String): Boolean {
            val lower = body.trim().lowercase()
            if (lower.isEmpty()) return false
            if (lower.contains("wrong device") ||
                lower.contains("unsupported stb") ||
                lower.contains("unsupported device") ||
                lower.contains("stb not supported") ||
                lower.contains("device not supported") ||
                lower.contains("incorrect stb") ||
                lower.contains("invalid stb_type") ||
                lower.contains("wrong stb_type") ||
                lower.contains("stb_type not allowed") ||
                lower.contains("stb_type mismatch")
            ) {
                return true
            }
            if (!lower.contains("stb_type")) return false
            // Valid Stalker get_profile responses echo the "stb_type" field inside "js": { ... }.
            // Only treat "stb_type" as a rejection when the server returned an error envelope instead of a profile object.
            return try {
                val root = JSONObject(body)
                val js = root.opt("js")
                val hasError = root.optString("error", "").isNotBlank() ||
                    (js is JSONObject && js.optString("error", "").isNotBlank())
                val jsRejected = js == null || js == false || (js is String && js.isBlank())
                hasError || jsRejected
            } catch (_: Exception) {
                true
            }
        }
        internal fun isHostUnreachableException(t: Throwable?): Boolean {
            var cur = t
            var depth = 0
            while (cur != null && depth < 6) {
                when (cur) {
                    is java.net.UnknownHostException,
                    is java.net.ConnectException,
                    is java.net.NoRouteToHostException -> return true
                    is java.net.SocketTimeoutException -> {
                        val msg = cur.message.orEmpty()
                        if (msg.contains("failed to connect", ignoreCase = true) ||
                            msg.contains("connect timed out", ignoreCase = true)
                        ) {
                            return true
                        }
                    }
                }
                cur = cur.cause
                depth++
            }
            return false
        }
    }

    private fun discoverEndpointFromWebPortal(portal: StalkerPortal): String? {
        val normalized = normalizePortalInput(portal.portalUrl)
        if (normalized.isBlank()) return null
        val uri = try {
            Uri.parse(normalized)
        } catch (_: Exception) {
            return null
        }
        val rawPath = (uri.path ?: "").trimEnd('/')
        if (rawPath.endsWith(".php", ignoreCase = true)) return null

        val origin = extractPortalOrigin(normalized)
        if (origin.isBlank()) return null
        val probeUrl = when {
            rawPath.isEmpty() -> "$origin/c/"
            rawPath.endsWith("/index.html", ignoreCase = true) -> normalized
            else -> "$origin$rawPath/"
        }

        val discoveryClient = httpClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
        val headers = buildHeadersForPortal(portal.copy(endpointUrl = probeUrl), null)

        fun fetchSmallText(url: String): Pair<String, String>? {
            if (isCurrentCallCancelled()) return null
            val reqBuilder = Request.Builder().url(url).get()
            for ((k, v) in headers) {
                if (k.equals("Authorization", ignoreCase = true)) continue
                val clean = sanitizeHeaderValue(v)
                if (k.isNotBlank() && clean.isNotEmpty()) reqBuilder.header(k, clean)
            }
            val call = discoveryClient.newCall(reqBuilder.build())
            val handle = threadCancelHandle.get()
            handle?.attach(call)
            return try {
                call.execute().use { resp ->
                    storeCookiesFromResponse(url, resp.headers)
                    storeCookiesFromResponse(resp.request.url.toString(), resp.headers)
                    if (!resp.isSuccessful) return null
                    val body = resp.body?.let { readBoundedUtf8(it, 512 * 1024) }.orEmpty()
                    if (body.isBlank()) null else (resp.request.url.toString() to body)
                }
            } catch (_: Exception) {
                null
            } finally {
                handle?.detach(call)
            }
        }

        val (resolvedPageUrl, html) = fetchSmallText(probeUrl) ?: return null
        extractAjaxLoaderFromJs(html, resolvedPageUrl)?.let { return it }

        val baseDir = resolvedPageUrl.substringBefore('?').substringBefore('#').let { u ->
            if (u.endsWith("/")) u else u.substringBeforeLast('/', u) + "/"
        }
        val scriptNames = LinkedHashSet<String>()
        for (m in JS_SCRIPT_SRC_REGEX.findAll(html)) {
            val s = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (s.isNotEmpty()) scriptNames.add(s)
        }
        // Always include xpcom.common.js as standard Stalker/Ministra portals load it dynamically via JS
        scriptNames.add("xpcom.common.js")

        for (script in scriptNames.take(3)) {
            if (isCurrentCallCancelled()) return null
            val scriptUrl = when {
                script.startsWith("http://", ignoreCase = true) || script.startsWith("https://", ignoreCase = true) -> script
                script.startsWith("/") -> "${extractPortalOrigin(resolvedPageUrl)}$script"
                else -> "$baseDir$script"
            }
            val (jsUrl, jsBody) = fetchSmallText(scriptUrl) ?: continue
            extractAjaxLoaderFromJs(jsBody, jsUrl)?.let { return it }
            extractAjaxLoaderFromJs(jsBody, resolvedPageUrl)?.let { return it }
        }
        return null
    }

    private fun sleepWithCancellation(delayMs: Long) {
        if (delayMs <= 0L) return
        val deadline = System.currentTimeMillis() + delayMs
        while (true) {
            if (isCurrentCallCancelled()) {
                throw java.io.InterruptedIOException("Stalker request cancelled")
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            try {
                Thread.sleep(remaining.coerceAtMost(50L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("Stalker request cancelled")
            }
        }
    }

    private fun waitForHostRateLimitPace(url: String) {
        val originKey = extractOriginKey(url)
        if (originKey.isEmpty()) return
        val minInterval = hostMinRequestIntervalMs[originKey] ?: return
        val lock = hostRequestPaceLocks.getOrPut(originKey) { Any() }
        val waitMs = synchronized(lock) {
            val now = System.currentTimeMillis()
            val slot = hostNextRequestAtMs.getOrPut(originKey) { AtomicLong(now) }
            val allowedAt = slot.get()
            if (now < allowedAt) {
                slot.set(allowedAt + minInterval)
                allowedAt - now
            } else {
                slot.set(now + minInterval)
                0L
            }
        }
        if (waitMs > 0L) {
            sleepWithCancellation(waitMs.coerceAtMost(3_500L))
        }
    }

    private fun recordHostRateLimited(url: String, retryAfterMs: Long) {
        val originKey = extractOriginKey(url)
        if (originKey.isEmpty()) return
        val targetInterval = retryAfterMs.coerceIn(1_150L, 3_000L)
        val prev = hostMinRequestIntervalMs[originKey] ?: 0L
        if (targetInterval > prev) {
            hostMinRequestIntervalMs[originKey] = targetInterval
        }
        val lock = hostRequestPaceLocks.getOrPut(originKey) { Any() }
        synchronized(lock) {
            val next = System.currentTimeMillis() + targetInterval
            val slot = hostNextRequestAtMs.getOrPut(originKey) { AtomicLong(next) }
            if (next > slot.get()) slot.set(next)
        }
    }

    private fun isBetterConnectionError(candidate: Exception, currentBest: Exception?): Boolean {
        if (currentBest == null) return true
        fun rank(e: Exception): Int = when {
            e is PortalHttpException && e.code == 429 -> 50
            e is PortalHttpException && (e.code == 401 || e.code == 403 || e.code == 407) -> 45
            e is PortalHttpException && e.code in 500..599 -> 40
            isHostUnreachableException(e) -> 35
            e is PortalHttpException && e.code == 404 -> 10
            else -> 25
        }
        return rank(candidate) >= rank(currentBest)
    }

    private fun buildBaseCandidates(portal: StalkerPortal): List<String> {
        val baseCandidates = buildEndpointCandidates(portal.portalUrl, portal.endpointUrl)
        val ordered = LinkedHashSet<String>()
        if (!portal.endpointUrl.isNullOrBlank()) {
            ordered.add(portal.endpointUrl.trim())
        }
        ordered.addAll(baseCandidates)
        return ordered.toList()
    }

    private fun performHandshakeAttempt(
        portal: StalkerPortal,
        endpoint: String,
        profile: StbDeviceProfile,
        usePost: Boolean = false
    ): String {
        val scopedPortal = portal.copy(endpointUrl = endpoint, stbModel = profile.model)
        val headers = buildHeadersForPortal(scopedPortal, null)

        fun call(params: Map<String, String>): String {
            return if (usePost) {
                executePost(endpoint, params, headers)
            } else {
                executeGet(endpoint, params, headers)
            }
        }

        val prehashZeroParams = linkedMapOf(
            "type" to "stb",
            "action" to "handshake",
            "token" to "",
            "mac" to portal.macAddress,
            "prehash" to "0",
            "JsHttpRequest" to "1-xml"
        )
        var hsBody = call(prehashZeroParams)
        if (!hsBody.trimStart().startsWith("{") || isAuthErrorResponse(hsBody)) {
            val computedPrehash = sha1Hex("${portal.macAddress}:${portal.serialNumber}").uppercase()
            val prehashParams = linkedMapOf(
                "type" to "stb",
                "action" to "handshake",
                "token" to "",
                "mac" to portal.macAddress,
                "prehash" to computedPrehash,
                "JsHttpRequest" to "1-xml"
            )
            val altBody = try {
                call(prehashParams)
            } catch (e: PortalHttpException) {
                if (e.code == 429 || e.code == 503) throw e
                null
            } catch (_: Exception) {
                null
            }
            if (!altBody.isNullOrBlank() && altBody.trimStart().startsWith("{")) {
                hsBody = altBody
            }
        }
        // Minimal StbEmu handshake fallback (some Ministra/XUI clones reject explicit mac or prehash params and read MAC from Cookie)
        if (!hsBody.trimStart().startsWith("{") || isAuthErrorResponse(hsBody)) {
            val minimalParams = linkedMapOf(
                "type" to "stb",
                "action" to "handshake",
                "token" to "",
                "JsHttpRequest" to "1-xml"
            )
            val minBody = try {
                call(minimalParams)
            } catch (e: PortalHttpException) {
                if (e.code == 429 || e.code == 503) throw e
                null
            } catch (_: Exception) {
                null
            }
            if (!minBody.isNullOrBlank() && minBody.trimStart().startsWith("{")) {
                hsBody = minBody
            }
        }
        return hsBody
    }

    fun connectAndHandshake(portal: StalkerPortal): HandshakeResult {
        val baseCandidates = buildBaseCandidates(portal)
        val profileCandidates = StbDeviceProfile.fallbackOrder(portal.stbModel)
        var bestError: Exception? = null

        fun tryConnectSingleEndpoint(endpoint: String, portalVariant: StalkerPortal): Pair<HandshakeResult?, Boolean> {
            var triedPostFallback = false
            var hostUnreachable = false
            profileLoop@ for ((profileIdx, profile) in profileCandidates.withIndex()) {
                try {
                    val scopedPortal = portalVariant.copy(endpointUrl = endpoint, stbModel = profile.model)
                    val hsBody = try {
                        performHandshakeAttempt(portalVariant, endpoint, profile, usePost = triedPostFallback)
                    } catch (e: PortalHttpException) {
                        if (e.code == 405 && !triedPostFallback) {
                            triedPostFallback = true
                            performHandshakeAttempt(portalVariant, endpoint, profile, usePost = true)
                        } else {
                            throw e
                        }
                    }

                    if (!hsBody.trimStart().startsWith("{")) break@profileLoop
                    if (isDeviceProfileRejected(hsBody) && profileIdx < profileCandidates.lastIndex) {
                        continue@profileLoop
                    }

                    val root = JSONObject(hsBody)
                    val jsObj = root.optJSONObject("js")
                    storeCookiesFromJson(endpoint, jsObj?.optJSONObject("cookies"))
                    var token = optClean(jsObj, "token")
                        .ifBlank { optClean(jsObj, "access_token") }
                        .ifBlank { optClean(root, "token") }

                    val headersWithToken = buildHeadersForPortal(
                        scopedPortal,
                        token.ifBlank { portalVariant.lastToken }
                    )

                    // Authenticate STB profile with matching model, vendor, firmware & hardware versions
                    val metricsJson = JSONObject().apply {
                        put("mac", portalVariant.macAddress)
                        put("sn", portalVariant.serialNumber)
                        put("model", profile.model)
                        put("vendor", profile.vendor)
                        put("firmware", profile.firmware)
                        put("type", "STB")
                        put("uid", portalVariant.deviceId)
                        put("random", optClean(jsObj, "random"))
                    }.toString()

                    val profileParams = linkedMapOf(
                        "type" to "stb",
                        "action" to "get_profile",
                        "hd" to "1",
                        "ver" to profile.imageDescription,
                        "num_banks" to "2",
                        "sn" to portalVariant.serialNumber,
                        "stb_type" to profile.model,
                        "image_version" to profile.imageVersion,
                        "video_out" to "hdmi",
                        "device_id" to portalVariant.deviceId,
                        "device_id2" to deriveDeviceId(portalVariant.macAddress, "DEV2"),
                        "signature" to deriveDeviceId(portalVariant.macAddress, "SIG"),
                        "auth_second_step" to "1",
                        "hw_version" to profile.hwVersion,
                        "not_valid_token" to "0",
                        "client_type" to "STB",
                        "hw_version_2" to deriveDeviceId(portalVariant.macAddress, "HW2").take(32),
                        "api_signature" to profile.apiSignature,
                        "metrics" to metricsJson,
                        "JsHttpRequest" to "1-xml"
                    )
                    var expDate: String? = null
                    try {
                        val profileBody = executeGet(endpoint, profileParams, headersWithToken)
                        if (isDeviceProfileRejected(profileBody) && profileIdx < profileCandidates.lastIndex) {
                            continue@profileLoop
                        }
                        if (profileBody.trimStart().startsWith("{")) {
                            val pRoot = JSONObject(profileBody)
                            val pJs = pRoot.optJSONObject("js")
                            storeCookiesFromJson(endpoint, pJs?.optJSONObject("cookies"))
                            val refreshed = optClean(pJs, "token").ifBlank { optClean(pRoot, "token") }
                            if (refreshed.isNotBlank()) token = refreshed
                            val wdTimeout = normalizeWatchdogTimeoutSec(optIntSafe(pJs, "watchdog_timeout"))
                            if (wdTimeout > 0) {
                                portalWatchdogTimeouts[portalVariant.id] = wdTimeout
                            }
                            val tz = optClean(pJs, "default_timezone").ifBlank { optClean(pJs, "timezone") }
                            if (tz.isNotBlank()) {
                                portalTimezones[portalVariant.id] = tz
                            }
                            expDate = extractExpirationFromJson(pJs) ?: extractExpirationFromJson(pRoot)
                        }
                    } catch (_: Exception) {
                        // Some lightweight or rate-limited Stalker clones skip get_profile after handshake
                    }

                    if (token.isNotBlank()) {
                        markSessionVerified(scopedPortal, profile.model, token)
                        return HandshakeResult(
                            endpointUrl = endpoint,
                            token = token,
                            stbModel = profile.model,
                            expirationDate = expDate
                        ) to false
                    }
                    break@profileLoop
                } catch (e: Exception) {
                    if (isBetterConnectionError(e, bestError)) {
                        bestError = e
                    }
                    if (isHostUnreachableException(e)) {
                        hostUnreachable = true
                        break@profileLoop
                    }
                    break@profileLoop
                }
            }
            return null to hostUnreachable
        }

        fun tryConnectWithFastFirstDiscovery(candidateList: List<String>, portalVariant: StalkerPortal): HandshakeResult? {
            if (candidateList.isEmpty()) return null
            val tried = HashSet<String>()

            // Fast path: probe the first direct candidate immediately without downloading /c/ + xpcom.common.js
            val firstEndpoint = candidateList.first()
            tried.add(firstEndpoint)
            val (firstResult, firstUnreachable) = tryConnectSingleEndpoint(firstEndpoint, portalVariant)
            if (firstResult != null) return firstResult
            if (firstUnreachable) return null

            // Fallback: when candidate 0 misses (e.g. 404/non-JSON), run StbEmu JS discovery BEFORE hitting guessed paths
            val discovered = if (portalVariant.endpointUrl.isNullOrBlank()) {
                runCatching { discoverEndpointFromWebPortal(portalVariant) }.getOrNull()
            } else {
                null
            }
            if (!discovered.isNullOrBlank() && tried.add(discovered)) {
                val (discResult, discUnreachable) = tryConnectSingleEndpoint(discovered, portalVariant)
                if (discResult != null) return discResult
                if (discUnreachable) return null
            }

            for (endpoint in candidateList.drop(1)) {
                if (!tried.add(endpoint)) continue
                val (res, unreachable) = tryConnectSingleEndpoint(endpoint, portalVariant)
                if (res != null) return res
                if (unreachable) return null
            }
            return null
        }

        tryConnectWithFastFirstDiscovery(baseCandidates, portal)?.let { return it }

        // If an HTTPS portal failed to connect (refused port 443 / TLS mismatch), retry cleanly over HTTP
        val normalizedUrl = normalizePortalInput(portal.portalUrl)
        if (normalizedUrl.startsWith("https://", ignoreCase = true) &&
            (bestError == null || isHostUnreachableException(bestError) || bestError is javax.net.ssl.SSLException)
        ) {
            val httpPortal = portal.copy(
                portalUrl = "http://" + normalizedUrl.removePrefix("https://").removePrefix("HTTPS://"),
                endpointUrl = portal.endpointUrl?.takeIf { it.isNotBlank() }?.let { ep ->
                    if (ep.startsWith("https://", ignoreCase = true)) {
                        "http://" + ep.removePrefix("https://").removePrefix("HTTPS://")
                    } else ep
                }
            )
            val httpErrorBefore = bestError
            bestError = null
            val httpCandidates = buildBaseCandidates(httpPortal)
            tryConnectWithFastFirstDiscovery(httpCandidates, httpPortal)?.let { return it }
            if (bestError == null) bestError = httpErrorBefore
        }

        throw IllegalStateException("Could not connect to Stalker portal: ${bestError?.message ?: "No matching endpoint"}")
    }

    private fun refreshSession(
        portal: StalkerPortal,
        onSessionUpdated: ((HandshakeResult) -> Unit)?,
        forceNewHandshake: Boolean = false
    ): StalkerPortal {
        val lock = sessionRefreshLocks.getOrPut(portal.id) { Any() }
        synchronized(lock) {
            if (!forceNewHandshake) {
                val snap = latestActiveSessions[portal.id]
                val ageMs = if (snap != null) System.currentTimeMillis() - snap.timestampMs else Long.MAX_VALUE
                if (snap != null &&
                    ageMs in 0L..12_000L &&
                    snap.token.isNotBlank() &&
                    (portal.lastToken.isNullOrBlank() || portal.lastToken != snap.token)
                ) {
                    val hs = HandshakeResult(snap.endpointUrl, snap.token, snap.stbModel)
                    onSessionUpdated?.invoke(hs)
                    return portal.copy(
                        endpointUrl = hs.endpointUrl,
                        lastToken = hs.token,
                        stbModel = hs.stbModel
                    )
                }
            }
            val hs = connectAndHandshake(portal.copy(lastToken = null))
            val updated = portal.copy(
                endpointUrl = hs.endpointUrl,
                lastToken = hs.token,
                stbModel = hs.stbModel
            )
            onSessionUpdated?.invoke(hs)
            return updated
        }
    }

    private fun ensureActiveSessionForPlayback(
        portal: StalkerPortal,
        forceRefresh: Boolean,
        onSessionUpdated: ((HandshakeResult) -> Unit)?
    ): StalkerPortal {
        if (!forceRefresh) {
            val snap = latestActiveSessions[portal.id]
            val ageMs = if (snap != null) System.currentTimeMillis() - snap.timestampMs else Long.MAX_VALUE
            if (snap != null && ageMs in 0L..VERIFIED_SESSION_TTL_MS && snap.token.isNotBlank()) {
                val synced = portal.copy(
                    endpointUrl = snap.endpointUrl,
                    lastToken = snap.token,
                    stbModel = snap.stbModel
                )
                if (hasFreshVerifiedSession(synced)) {
                    return synced
                }
            }
            if (hasFreshVerifiedSession(portal)) {
                return portal
            }
            // Fast path: reuse persisted endpoint + token directly for create_link;
            // only handshake if create_link returns an auth error or empty response.
            if (!portal.endpointUrl.isNullOrBlank() && !portal.lastToken.isNullOrBlank()) {
                return if (snap != null && snap.token.isNotBlank() && snap.endpointUrl.isNotBlank()) {
                    portal.copy(
                        endpointUrl = snap.endpointUrl,
                        lastToken = snap.token,
                        stbModel = snap.stbModel
                    )
                } else {
                    portal
                }
            }
        }
        return runCatching {
            refreshSession(portal, onSessionUpdated, forceNewHandshake = forceRefresh)
        }.getOrDefault(portal)
    }

    private fun executeAuthenticated(
        portal: StalkerPortal,
        params: Map<String, String>,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null,
        allowBooleanFalseJs: Boolean = false,
        client: OkHttpClient = httpClient
    ): Pair<StalkerPortal, String> {
        var current = portal
        if (current.endpointUrl.isNullOrBlank()) {
            current = refreshSession(current, onSessionUpdated)
        }

        val endpoint = requireNotNull(current.endpointUrl)
        val firstBody = try {
            executeGet(endpoint, params, buildHeadersForPortal(current), client)
        } catch (e: Exception) {
            if (isHostUnreachableException(e) ||
                (e is PortalHttpException && (e.code == 429 || e.code == 503))
            ) {
                throw e
            }
            ""
        }

        if (!isAuthErrorResponse(firstBody, allowBooleanFalseJs)) {
            return current to firstBody
        }

        // Token expired or portal rejected initial stale token -> refresh handshake + get_profile once
        current = refreshSession(current, onSessionUpdated)
        val retryBody = executeGet(requireNotNull(current.endpointUrl), params, buildHeadersForPortal(current), client)
        return current to retryBody
    }

    fun fetchPortalExpirationDate(
        portal: StalkerPortal,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): String? {
        val mainParams = linkedMapOf(
            "type" to "account_info",
            "action" to "get_main_info",
            "JsHttpRequest" to "1-xml"
        )
        val (_, mainBody) = try {
            executeAuthenticated(
                portal = portal,
                params = mainParams,
                onSessionUpdated = onSessionUpdated,
                client = playbackHttpClient
            )
        } catch (_: Exception) {
            return null
        }
        if (mainBody.trimStart().startsWith("{")) {
            runCatching {
                val root = JSONObject(mainBody)
                val parsed = extractExpirationFromJson(root.optJSONObject("js"))
                    ?: extractExpirationFromJson(root)
                if (parsed != null) return parsed
            }
        }
        // Fallback: check get_profile on portals without account_info/get_main_info
        val profile = StbDeviceProfile.resolve(portal.stbModel)
        val profileParams = linkedMapOf(
            "type" to "stb",
            "action" to "get_profile",
            "hd" to "1",
            "sn" to portal.serialNumber,
            "stb_type" to profile.model,
            "device_id" to portal.deviceId,
            "client_type" to "STB",
            "JsHttpRequest" to "1-xml"
        )
        return try {
            val (_, pBody) = executeAuthenticated(
                portal = portal,
                params = profileParams,
                onSessionUpdated = onSessionUpdated,
                client = playbackHttpClient
            )
            if (pBody.trimStart().startsWith("{")) {
                val root = JSONObject(pBody)
                extractExpirationFromJson(root.optJSONObject("js"))
                    ?: extractExpirationFromJson(root)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun fetchCategoriesRaw(
        portal: StalkerPortal,
        mediaType: StalkerMediaType,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): Pair<StalkerPortal, String> {
        val action = if (mediaType == StalkerMediaType.ITV) "get_genres" else "get_categories"
        val params = linkedMapOf(
            "type" to mediaType.apiType,
            "action" to action,
            "JsHttpRequest" to "1-xml"
        )
        val (updatedPortal, body) = executeAuthenticated(portal, params, onSessionUpdated)
        if (mediaType != StalkerMediaType.ITV) {
            val parsed = try {
                parseCategoriesJson(body, mediaType)
            } catch (_: Exception) {
                emptyList()
            }
            if (parsed.isEmpty()) {
                val fallbackParams = linkedMapOf(
                    "type" to mediaType.apiType,
                    "action" to "get_genres",
                    "JsHttpRequest" to "1-xml"
                )
                return executeAuthenticated(updatedPortal, fallbackParams, onSessionUpdated)
            }
        }
        return updatedPortal to body
    }

    fun fetchOrderedListRaw(
        portal: StalkerPortal,
        mediaType: StalkerMediaType,
        categoryId: String,
        page: Int,
        searchQuery: String = "",
        movieId: String = "",
        seasonId: String = "",
        episodeId: String = "0",
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): Pair<StalkerPortal, String> {
        val safePage = page.coerceAtLeast(1)
        val isAllRequest = movieId.isBlank() && isAllCategoryId(categoryId)
        val primaryId = when {
            categoryId.isBlank() -> "*"
            categoryId.equals("all", ignoreCase = true) -> "*"
            else -> categoryId
        }

        fun buildRequestParams(
            catOrGenreValue: String,
            typeOverride: String = mediaType.apiType,
            omitOptionalFilters: Boolean = false,
            sendCategory: Boolean = true,
            sendGenre: Boolean = true
        ): LinkedHashMap<String, String> {
            val params = LinkedHashMap<String, String>()
            params["type"] = typeOverride
            params["action"] = "get_ordered_list"
            if (mediaType == StalkerMediaType.ITV) {
                if (catOrGenreValue.isNotEmpty() || !omitOptionalFilters) {
                    if (sendCategory && !sendGenre) {
                        params["category"] = catOrGenreValue
                    } else if (sendCategory && sendGenre && omitOptionalFilters && isAllRequest) {
                        params["category"] = catOrGenreValue
                        params["genre"] = catOrGenreValue
                    } else {
                        params["genre"] = catOrGenreValue
                    }
                }
                if (!omitOptionalFilters) {
                    params["force_ch_link_check"] = ""
                    params["fav"] = "0"
                    params["sortby"] = "number"
                    params["hd"] = "0"
                }
            } else {
                if (movieId.isNotBlank()) {
                    params["movie_id"] = movieId
                    params["season_id"] = seasonId.ifBlank { "0" }
                    params["episode_id"] = episodeId.ifBlank { "0" }
                } else {
                    if (catOrGenreValue.isNotEmpty() || !omitOptionalFilters) {
                        if (sendCategory) {
                            params["category"] = catOrGenreValue
                        }
                        if (sendGenre) {
                            params["genre"] = catOrGenreValue.ifEmpty { "*" }
                        }
                    }
                    if (!omitOptionalFilters) {
                        params["sortby"] = "added"
                    }
                }
                if (!omitOptionalFilters) {
                    params["fav"] = "0"
                }
            }
            if (searchQuery.isNotBlank()) {
                params["search"] = searchQuery.trim()
            }
            params["p"] = safePage.toString()
            params["JsHttpRequest"] = "1-xml"
            return params
        }

        fun strategyFromToken(token: String?): AllOrderedStrategy {
            if (token.isNullOrBlank() || token == "all_channels") {
                return AllOrderedStrategy(primaryId, sendCategory = true, sendGenre = true, omitOptional = false)
            }
            val omit = token.endsWith("_omit")
            val withoutOmit = if (omit) token.removeSuffix("_omit") else token
            val (sendCat, sendGenre, paramVal) = when {
                withoutOmit.startsWith("ordered_co:") -> Triple(true, false, withoutOmit.removePrefix("ordered_co:"))
                withoutOmit.startsWith("ordered_go:") -> Triple(false, true, withoutOmit.removePrefix("ordered_go:"))
                else -> Triple(true, true, withoutOmit.removePrefix("ordered:"))
            }
            return AllOrderedStrategy(paramVal, sendCat, sendGenre, omit || paramVal.isEmpty())
        }

        fun tokenForStrategy(s: AllOrderedStrategy): String {
            val prefix = when {
                s.sendCategory && !s.sendGenre -> "ordered_co:"
                !s.sendCategory && s.sendGenre -> "ordered_go:"
                else -> "ordered:"
            }
            return if (s.omitOptional) "$prefix${s.param}_omit" else "$prefix${s.param}"
        }

        fun fallbackStrategies(initial: AllOrderedStrategy): List<AllOrderedStrategy> {
            val list = ArrayList<AllOrderedStrategy>(10)
            if (mediaType == StalkerMediaType.ITV) {
                for (cand in listOf("*", "0", "")) {
                    val omit = cand.isEmpty()
                    val s = AllOrderedStrategy(cand, sendCategory = false, sendGenre = true, omitOptional = omit)
                    if (s != initial) list.add(s)
                }
                val cleanStar = AllOrderedStrategy("*", sendCategory = false, sendGenre = true, omitOptional = true)
                if (cleanStar != initial && !list.contains(cleanStar)) list.add(cleanStar)
                for (cand in listOf("*", "0")) {
                    val catOnly = AllOrderedStrategy(cand, sendCategory = true, sendGenre = false, omitOptional = false)
                    if (catOnly != initial && !list.contains(catOnly)) list.add(catOnly)
                }
                return list
            }
            val candidates = listOf(
                AllOrderedStrategy("*", sendCategory = true, sendGenre = false, omitOptional = false),
                AllOrderedStrategy("0", sendCategory = true, sendGenre = false, omitOptional = false),
                AllOrderedStrategy("*", sendCategory = false, sendGenre = true, omitOptional = false),
                AllOrderedStrategy("*", sendCategory = true, sendGenre = true, omitOptional = false),
                AllOrderedStrategy("0", sendCategory = true, sendGenre = true, omitOptional = false),
                AllOrderedStrategy("*", sendCategory = true, sendGenre = false, omitOptional = true),
                AllOrderedStrategy("0", sendCategory = true, sendGenre = false, omitOptional = true),
                AllOrderedStrategy("", sendCategory = false, sendGenre = false, omitOptional = true),
                AllOrderedStrategy("*", sendCategory = true, sendGenre = true, omitOptional = true),
                AllOrderedStrategy("*", sendCategory = false, sendGenre = true, omitOptional = true)
            )
            for (c in candidates) {
                if (c != initial) list.add(c)
            }
            return list
        }

        fun parseCandidate(p: StalkerPortal, rawBody: String): StalkerPageResult? {
            val origin = extractPortalOrigin(p.endpointUrl ?: p.portalUrl)
            return try {
                parseOrderedListJson(
                    jsonText = rawBody,
                    portalId = p.id,
                    portalOrigin = origin,
                    mediaType = mediaType,
                    categoryId = categoryId,
                    fallbackParentCmd = "",
                    movieIdContext = movieId,
                    seasonIdContext = seasonId,
                    requestedPage = safePage
                )
            } catch (_: Exception) {
                null
            }
        }

        var currentPortal = portal
        val strategyKey = "${portal.id}|${mediaType.apiType}"
        val cachedStrategy = if (isAllRequest) winningAllStrategyCache[strategyKey] else null

        if (isAllRequest &&
            mediaType == StalkerMediaType.ITV &&
            safePage == 1 &&
            searchQuery.isBlank() &&
            cachedStrategy?.startsWith("ordered") != true
        ) {
            val allParams = linkedMapOf(
                "type" to "itv",
                "action" to "get_all_channels",
                "JsHttpRequest" to "1-xml"
            )
            val (allPortal, allBody) = executeAuthenticated(currentPortal, allParams, onSessionUpdated)
            currentPortal = allPortal
            val allParsed = parseCandidate(allPortal, allBody)
            if (allParsed != null && allParsed.items.isNotEmpty()) {
                winningAllStrategyCache[strategyKey] = "all_channels"
                return allPortal to allBody
            }
        }

        val initialStrategy = strategyFromToken(cachedStrategy)
        var (updated, body) = executeAuthenticated(
            currentPortal,
            buildRequestParams(
                catOrGenreValue = initialStrategy.param,
                omitOptionalFilters = initialStrategy.omitOptional,
                sendCategory = initialStrategy.sendCategory,
                sendGenre = initialStrategy.sendGenre
            ),
            onSessionUpdated
        )
        var parsed = parseCandidate(updated, body)

        if (isAllRequest && parsed != null && parsed.items.isNotEmpty() && cachedStrategy == null) {
            winningAllStrategyCache[strategyKey] = tokenForStrategy(initialStrategy)
        }

        // Fallback: portals frequently expect type=vod for Series seasons/episodes or type=series for VOD shows
        if ((parsed == null || parsed.items.isEmpty()) &&
            movieId.isNotBlank() &&
            (mediaType == StalkerMediaType.SERIES || mediaType == StalkerMediaType.VOD)
        ) {
            val altType = if (mediaType == StalkerMediaType.SERIES) "vod" else "series"
            val (updatedAlt, altBody) = executeAuthenticated(
                updated,
                buildRequestParams(primaryId, typeOverride = altType),
                onSessionUpdated
            )
            val altParsed = parseCandidate(updatedAlt, altBody)
            if (altParsed != null && altParsed.items.isNotEmpty()) {
                return updatedAlt to altBody
            }
            updated = updatedAlt
        }

        // Fallback for "All" across ITV / VOD / SERIES when primary "*" or "0" yields empty items
        if ((parsed == null || parsed.items.isEmpty()) && isAllRequest) {
            for (cand in fallbackStrategies(initialStrategy)) {
                val (candPortal, candBody) = executeAuthenticated(
                    updated,
                    buildRequestParams(
                        catOrGenreValue = cand.param,
                        omitOptionalFilters = cand.omitOptional,
                        sendCategory = cand.sendCategory,
                        sendGenre = cand.sendGenre
                    ),
                    onSessionUpdated
                )
                updated = candPortal
                val candParsed = parseCandidate(candPortal, candBody)
                if (candParsed != null && candParsed.items.isNotEmpty()) {
                    winningAllStrategyCache[strategyKey] = tokenForStrategy(cand)
                    body = candBody
                    parsed = candParsed
                    break
                }
            }
        }

        return updated to body
    }

    private data class AllOrderedStrategy(
        val param: String,
        val sendCategory: Boolean,
        val sendGenre: Boolean,
        val omitOptional: Boolean
    )

    /**
     * Streams a Stalker ordered list / `get_all_channels` HTTP JSON payload straight from the socket
     * into [JsonReader] without allocating massive multi-megabyte JSON strings in memory.
     *
     * Invokes [onBatch] as soon as the first [firstBatchSize] (e.g. 90) items arrive so the UI
     * opens instantly (<100ms), then delivers subsequent [chunkBatchSize] batches until EOF.
     */
    fun streamOrderedListPage(
        portal: StalkerPortal,
        mediaType: StalkerMediaType,
        categoryId: String,
        page: Int = 1,
        searchQuery: String = "",
        movieId: String = "",
        seasonId: String = "",
        episodeId: String = "0",
        firstBatchSize: Int = 90,
        chunkBatchSize: Int = 600,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null,
        onBatch: (batch: List<StalkerMediaItem>, isFirst: Boolean, activePortalNow: StalkerPortal, portalOrigin: String) -> Unit
    ): StreamOrderedResult {
        val safePage = page.coerceAtLeast(1)
        val isAllRequest = movieId.isBlank() && isAllCategoryId(categoryId)
        val primaryId = when {
            categoryId.isBlank() -> "*"
            categoryId.equals("all", ignoreCase = true) -> "*"
            else -> categoryId
        }

        fun buildRequestParams(
            catOrGenreValue: String,
            typeOverride: String = mediaType.apiType,
            omitOptionalFilters: Boolean = false,
            sendCategory: Boolean = true,
            sendGenre: Boolean = true
        ): LinkedHashMap<String, String> {
            val params = LinkedHashMap<String, String>()
            params["type"] = typeOverride
            params["action"] = "get_ordered_list"
            if (mediaType == StalkerMediaType.ITV) {
                if (catOrGenreValue.isNotEmpty() || !omitOptionalFilters) {
                    if (sendCategory && !sendGenre) {
                        params["category"] = catOrGenreValue
                    } else if (sendCategory && sendGenre && omitOptionalFilters && isAllRequest) {
                        params["category"] = catOrGenreValue
                        params["genre"] = catOrGenreValue
                    } else {
                        params["genre"] = catOrGenreValue
                    }
                }
                if (!omitOptionalFilters) {
                    params["force_ch_link_check"] = ""
                    params["fav"] = "0"
                    params["sortby"] = "number"
                    params["hd"] = "0"
                }
            } else {
                if (movieId.isNotBlank()) {
                    params["movie_id"] = movieId
                    params["season_id"] = seasonId.ifBlank { "0" }
                    params["episode_id"] = episodeId.ifBlank { "0" }
                } else {
                    if (catOrGenreValue.isNotEmpty() || !omitOptionalFilters) {
                        if (sendCategory) {
                            params["category"] = catOrGenreValue
                        }
                        if (sendGenre) {
                            params["genre"] = catOrGenreValue.ifEmpty { "*" }
                        }
                    }
                    if (!omitOptionalFilters) {
                        params["sortby"] = "added"
                    }
                }
                if (!omitOptionalFilters) {
                    params["fav"] = "0"
                }
            }
            if (searchQuery.isNotBlank()) {
                params["search"] = searchQuery.trim()
            }
            params["p"] = safePage.toString()
            params["JsHttpRequest"] = "1-xml"
            return params
        }

        fun strategyFromToken(token: String?): AllOrderedStrategy {
            if (token.isNullOrBlank() || token == "all_channels") {
                return AllOrderedStrategy(primaryId, sendCategory = true, sendGenre = true, omitOptional = false)
            }
            val omit = token.endsWith("_omit")
            val withoutOmit = if (omit) token.removeSuffix("_omit") else token
            val (sendCat, sendGenre, paramVal) = when {
                withoutOmit.startsWith("ordered_co:") -> Triple(true, false, withoutOmit.removePrefix("ordered_co:"))
                withoutOmit.startsWith("ordered_go:") -> Triple(false, true, withoutOmit.removePrefix("ordered_go:"))
                else -> Triple(true, true, withoutOmit.removePrefix("ordered:"))
            }
            return AllOrderedStrategy(paramVal, sendCat, sendGenre, omit || paramVal.isEmpty())
        }

        fun tokenForStrategy(s: AllOrderedStrategy): String {
            val prefix = when {
                s.sendCategory && !s.sendGenre -> "ordered_co:"
                !s.sendCategory && s.sendGenre -> "ordered_go:"
                else -> "ordered:"
            }
            return if (s.omitOptional) "$prefix${s.param}_omit" else "$prefix${s.param}"
        }

        fun fallbackStrategies(initial: AllOrderedStrategy): List<AllOrderedStrategy> {
            val list = ArrayList<AllOrderedStrategy>(10)
            if (mediaType == StalkerMediaType.ITV) {
                for (cand in listOf("*", "0", "")) {
                    val omit = cand.isEmpty()
                    val s = AllOrderedStrategy(cand, sendCategory = false, sendGenre = true, omitOptional = omit)
                    if (s != initial) list.add(s)
                }
                val cleanStar = AllOrderedStrategy("*", sendCategory = false, sendGenre = true, omitOptional = true)
                if (cleanStar != initial && !list.contains(cleanStar)) list.add(cleanStar)
                for (cand in listOf("*", "0")) {
                    val catOnly = AllOrderedStrategy(cand, sendCategory = true, sendGenre = false, omitOptional = false)
                    if (catOnly != initial && !list.contains(catOnly)) list.add(catOnly)
                }
                return list
            }
            val candidates = listOf(
                AllOrderedStrategy("*", sendCategory = true, sendGenre = false, omitOptional = false),
                AllOrderedStrategy("0", sendCategory = true, sendGenre = false, omitOptional = false),
                AllOrderedStrategy("*", sendCategory = false, sendGenre = true, omitOptional = false),
                AllOrderedStrategy("*", sendCategory = true, sendGenre = true, omitOptional = false),
                AllOrderedStrategy("0", sendCategory = true, sendGenre = true, omitOptional = false),
                AllOrderedStrategy("*", sendCategory = true, sendGenre = false, omitOptional = true),
                AllOrderedStrategy("0", sendCategory = true, sendGenre = false, omitOptional = true),
                AllOrderedStrategy("", sendCategory = false, sendGenre = false, omitOptional = true),
                AllOrderedStrategy("*", sendCategory = true, sendGenre = true, omitOptional = true),
                AllOrderedStrategy("*", sendCategory = false, sendGenre = true, omitOptional = true)
            )
            for (c in candidates) {
                if (c != initial) list.add(c)
            }
            return list
        }

        fun tryStreamRequest(
            startPortal: StalkerPortal,
            params: Map<String, String>
        ): Pair<StalkerPortal, StalkerPageResult?> {
            var current = startPortal
            if (current.endpointUrl.isNullOrBlank()) {
                current = refreshSession(current, onSessionUpdated)
            }

            for (attempt in 0..1) {
                val endpoint = requireNotNull(current.endpointUrl)
                val origin = extractPortalOrigin(endpoint.ifBlank { current.portalUrl })
                val sep = if (endpoint.contains('?')) '&' else '?'
                val query = params.entries.joinToString("&") { (k, v) ->
                    if (k.equals("mac", ignoreCase = true)) {
                        "${encodeQueryComponent(k)}=${sanitizeHeaderValue(v).replace(" ", "%20")}"
                    } else {
                        "${encodeQueryComponent(k)}=${encodeQueryComponent(v)}"
                    }
                }
                val fullUrl = "$endpoint$sep$query"
                val reqBuilder = Request.Builder().url(fullUrl).get()
                for ((k, v) in buildHeadersForPortal(current)) {
                    val cleanVal = sanitizeHeaderValue(v)
                    if (k.isNotBlank() && cleanVal.isNotEmpty()) {
                        reqBuilder.header(k, cleanVal)
                    }
                }

                var needsAuthRetry = false
                var streamedCount = 0
                val callResult: StalkerPageResult? = try {
                    val call = httpClient.newCall(reqBuilder.build())
                    val handle = threadCancelHandle.get()
                    handle?.attach(call)
                    try {
                        call.execute().use { resp ->
                            storeCookiesFromResponse(endpoint, resp.headers)
                            storeCookiesFromResponse(resp.request.url.toString(), resp.headers)
                            val body = resp.body ?: return@use null
                        val buffered = java.io.BufferedReader(
                            java.io.InputStreamReader(body.byteStream(), Charsets.UTF_8),
                            65_536
                        )
                        buffered.mark(1024)
                        val headBuf = CharArray(512)
                        val headRead = buffered.read(headBuf, 0, headBuf.size)
                        if (headRead <= 0) {
                            needsAuthRetry = true
                            return@use null
                        }
                        val headStr = String(headBuf, 0, headRead)
                        val headTrimmed = headStr.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                        val looksSmallAuthError = headRead < 512 && isAuthErrorResponse(headTrimmed)
                        val containsExplicitAuthErr = !headTrimmed.startsWith("{") && !headTrimmed.startsWith("[")
                        if (looksSmallAuthError || containsExplicitAuthErr ||
                            headTrimmed.contains("Authorization failed", ignoreCase = true) ||
                            headTrimmed.contains("token expired", ignoreCase = true) ||
                            headTrimmed.contains("invalid token", ignoreCase = true) ||
                            headTrimmed.contains("access denied", ignoreCase = true)
                        ) {
                            needsAuthRetry = true
                            return@use null
                        }
                        buffered.reset()
                        JsonReader(buffered).apply { isLenient = true }.use { reader ->
                            parseOrderedListFromReader(
                                reader = reader,
                                portalId = current.id,
                                portalOrigin = origin,
                                mediaType = mediaType,
                                categoryId = categoryId,
                                fallbackParentCmd = "",
                                movieIdContext = movieId,
                                seasonIdContext = seasonId,
                                requestedPage = safePage,
                                firstBatchSize = firstBatchSize,
                                chunkBatchSize = chunkBatchSize
                            ) { batch, isFirst ->
                                if (batch.isNotEmpty()) {
                                    streamedCount += batch.size
                                    onBatch(batch, isFirst, current, origin)
                                }
                            }
                        }
                    }
                    } finally {
                        handle?.detach(call)
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }

                if (streamedCount > 0 && callResult != null) {
                    return current to callResult.copy(totalItems = callResult.totalItems.coerceAtLeast(streamedCount))
                }
                if (attempt == 0 && needsAuthRetry) {
                    current = runCatching { refreshSession(current, onSessionUpdated) }.getOrDefault(current)
                    continue
                }
                return current to null
            }
            return current to null
        }

        var currentPortal = portal
        val strategyKey = "${portal.id}|${mediaType.apiType}"
        val cachedStrategy = if (isAllRequest) winningAllStrategyCache[strategyKey] else null

        if (isAllRequest &&
            mediaType == StalkerMediaType.ITV &&
            safePage == 1 &&
            searchQuery.isBlank() &&
            cachedStrategy?.startsWith("ordered") != true
        ) {
            val allParams = linkedMapOf(
                "type" to "itv",
                "action" to "get_all_channels",
                "JsHttpRequest" to "1-xml"
            )
            val (allPortal, allRes) = tryStreamRequest(currentPortal, allParams)
            currentPortal = allPortal
            if (allRes != null && allRes.totalItems > 0) {
                winningAllStrategyCache[strategyKey] = "all_channels"
                val origin = extractPortalOrigin(currentPortal.endpointUrl ?: currentPortal.portalUrl)
                return StreamOrderedResult(
                    portal = currentPortal,
                    portalOrigin = origin,
                    totalItems = allRes.totalItems,
                    totalParsed = allRes.totalItems,
                    page = allRes.page,
                    hasMore = allRes.hasMore,
                    strategyUsed = "all_channels"
                )
            }
        }

        val initialStrategy = strategyFromToken(cachedStrategy)
        var (updated, streamedRes) = tryStreamRequest(
            currentPortal,
            buildRequestParams(
                catOrGenreValue = initialStrategy.param,
                omitOptionalFilters = initialStrategy.omitOptional,
                sendCategory = initialStrategy.sendCategory,
                sendGenre = initialStrategy.sendGenre
            )
        )
        if (isAllRequest && streamedRes != null && streamedRes.totalItems > 0 && cachedStrategy == null) {
            winningAllStrategyCache[strategyKey] = tokenForStrategy(initialStrategy)
        }

        if ((streamedRes == null || streamedRes.totalItems <= 0) && isAllRequest) {
            for (cand in fallbackStrategies(initialStrategy)) {
                val (candPortal, candRes) = tryStreamRequest(
                    updated,
                    buildRequestParams(
                        catOrGenreValue = cand.param,
                        omitOptionalFilters = cand.omitOptional,
                        sendCategory = cand.sendCategory,
                        sendGenre = cand.sendGenre
                    )
                )
                updated = candPortal
                if (candRes != null && candRes.totalItems > 0) {
                    winningAllStrategyCache[strategyKey] = tokenForStrategy(cand)
                    streamedRes = candRes
                    break
                }
            }
        }

        val finalOrigin = extractPortalOrigin(updated.endpointUrl ?: updated.portalUrl)
        return StreamOrderedResult(
            portal = updated,
            portalOrigin = finalOrigin,
            totalItems = streamedRes?.totalItems ?: 0,
            totalParsed = streamedRes?.totalItems ?: 0,
            page = streamedRes?.page ?: safePage,
            hasMore = streamedRes?.hasMore ?: false,
            strategyUsed = winningAllStrategyCache[strategyKey] ?: "ordered:$primaryId"
        )
    }

    private fun tryCreateLink(
        portal: StalkerPortal,
        origin: String,
        apiType: String,
        cmd: String,
        seriesNumber: Int,
        forcedStorage: String,
        allowSessionRefresh: Boolean,
        mediaType: StalkerMediaType,
        fallbackStreamId: String,
        fallbackExtension: String,
        extraParams: Map<String, String> = emptyMap(),
        preferLiveM3u8: Boolean = true,
        onSessionUpdated: ((HandshakeResult) -> Unit)?
    ): Pair<StalkerPortal, String?> {
        if (cmd.isBlank() || isCurrentCallCancelled()) return portal to null

        val params = LinkedHashMap<String, String>()
        params["type"] = apiType
        params["action"] = "create_link"
        params["cmd"] = cmd
        if (seriesNumber > 0) {
            params["series"] = seriesNumber.toString()
        }
        params["forced_storage"] = forcedStorage
        params["disable_ad"] = "0"
        params["download"] = "0"
        for ((k, v) in extraParams) {
            if (v.isNotBlank()) params[k] = v
        }
        params["JsHttpRequest"] = "1-xml"

        var (current, body) = try {
            executeAuthenticated(portal, params, onSessionUpdated, client = playbackHttpClient)
        } catch (_: Exception) {
            return portal to null
        }
        var resolved = parseCreateLinkUrl(
            jsonText = body,
            portalOrigin = origin,
            fallbackCmd = "",
            macAddress = current.macAddress,
            mediaType = mediaType,
            fallbackStreamId = fallbackStreamId,
            fallbackExtension = fallbackExtension,
            preferLiveM3u8 = preferLiveM3u8
        )

        if (resolved == null && allowSessionRefresh && (isEmptyJsResponse(body) || isAuthErrorResponse(body))) {
            current = try {
                refreshSession(current, onSessionUpdated)
            } catch (_: Exception) {
                return current to null
            }
            val retryBody = try {
                executeGet(requireNotNull(current.endpointUrl), params, buildHeadersForPortal(current), playbackHttpClient)
            } catch (_: Exception) {
                ""
            }
            resolved = parseCreateLinkUrl(
                jsonText = retryBody,
                portalOrigin = origin,
                fallbackCmd = "",
                macAddress = current.macAddress,
                mediaType = mediaType,
                fallbackStreamId = fallbackStreamId,
                fallbackExtension = fallbackExtension,
                preferLiveM3u8 = preferLiveM3u8
            )
        }

        return current to resolved
    }

    private fun fetchVodOrEpisodeFileItems(
        portal: StalkerPortal,
        item: StalkerMediaItem,
        origin: String,
        onSessionUpdated: ((HandshakeResult) -> Unit)?
    ): Pair<StalkerPortal, List<StalkerMediaItem>> {
        val targetMovieId = item.movieId.ifBlank { item.id }.takeIf {
            it.isNotBlank() && !it.startsWith("row_") && !it.contains("_ep_")
        } ?: return portal to emptyList()

        val targetSeasonId = item.seasonId.ifBlank { "0" }
        val targetEpisodeId = if (
            item.kind == StalkerItemKind.EPISODE &&
            item.id != targetMovieId &&
            !item.id.startsWith("row_") &&
            !itLooksSyntheticEpisode(item.id)
        ) {
            item.id
        } else {
            "0"
        }

        val queryAttempts = mutableListOf<Pair<StalkerMediaType, String>>()
        val primaryType = if (item.mediaType == StalkerMediaType.SERIES) StalkerMediaType.VOD else item.mediaType
        queryAttempts.add(primaryType to targetEpisodeId)
        if (targetEpisodeId != "0") {
            queryAttempts.add(primaryType to "0")
        }
        if (item.mediaType == StalkerMediaType.SERIES) {
            queryAttempts.add(StalkerMediaType.SERIES to targetEpisodeId)
        }

        var current = portal
        for ((queryType, epId) in queryAttempts) {
            try {
                val (updated, body) = fetchOrderedListRaw(
                    portal = current,
                    mediaType = queryType,
                    categoryId = item.categoryId.ifBlank { "*" },
                    page = 1,
                    movieId = targetMovieId,
                    seasonId = targetSeasonId,
                    episodeId = epId,
                    onSessionUpdated = onSessionUpdated
                )
                current = updated
                val parsed = parseOrderedListJson(
                    jsonText = body,
                    portalId = current.id,
                    portalOrigin = origin,
                    mediaType = StalkerMediaType.VOD,
                    categoryId = item.categoryId.ifBlank { "*" },
                    fallbackParentCmd = item.parentCmd,
                    movieIdContext = targetMovieId,
                    seasonIdContext = targetSeasonId
                )
                if (parsed.items.isNotEmpty()) {
                    return current to parsed.items
                }
            } catch (_: Exception) {}
        }
        return current to emptyList()
    }

    private fun itLooksSyntheticEpisode(id: String): Boolean = id.contains("_ep_")

    fun resolvePlaybackUrl(
        portal: StalkerPortal,
        item: StalkerMediaItem,
        forceSessionRefresh: Boolean = false,
        avoidStaleUrl: String? = null,
        preferLiveM3u8: Boolean = true,
        tokenlessMode: Boolean = false,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): Pair<StalkerPortal, String?> {
        var current = portal
        val rawCmd = item.cmd.takeUnless { it.equals("null", ignoreCase = true) }?.trim().orEmpty()
        val rawParentCmd = item.parentCmd.takeUnless { it.equals("null", ignoreCase = true) }?.trim().orEmpty()
        val effectiveCmd = rawCmd.ifBlank { rawParentCmd }
        if (tokenlessMode && effectiveCmd.isNotBlank()) {
            val decoded = tryDecodeBase64Command(effectiveCmd) ?: effectiveCmd
            val cleaned = cleanCommandPrefix(decoded)
            if (isPlayPhpEndpoint(cleaned) && isValidPlayableUrl(cleaned) && !isLoopbackUrl(cleaned)) {
                return current to toTokenlessPlayUrl(cleaned, item.mediaType, preferLiveM3u8 = preferLiveM3u8)
            }
        }
        val resolvedStreamId = item.streamId.ifBlank {
            extractStreamIdFromText(effectiveCmd)
                .ifBlank { extractStreamIdFromText(item.id) }
                .ifBlank { extractStreamIdFromText(item.movieId) }
                .ifBlank { if (!item.id.startsWith("row_") && !item.id.contains("_ep_")) item.id else "" }
        }
        val resolvedExt = item.containerExtension.ifBlank { extractExtensionFromText(effectiveCmd) }
        var fallbackCandidateUrl: String? = null

        if (item.mediaType == StalkerMediaType.ITV) {
            current = ensureActiveSessionForPlayback(current, forceSessionRefresh, onSessionUpdated)
            val origin = extractPortalOrigin(current.endpointUrl ?: current.portalUrl)
            val chExtra = if (resolvedStreamId.isNotBlank()) {
                mapOf("ch_id" to resolvedStreamId)
            } else if (item.id.isNotBlank() && !item.id.startsWith("row_")) {
                mapOf("ch_id" to item.id)
            } else {
                emptyMap()
            }

            val itvCandidates = LinkedHashSet<String>()
            val cmdIsTokenlessPlayUrl = effectiveCmd.isNotBlank() && needsPlayToken(effectiveCmd)
            if (cmdIsTokenlessPlayUrl && resolvedStreamId.isNotBlank()) {
                // XUI.one create_link issues a fresh play_token when given ffrt http://localhost/ch/<id>
                itvCandidates.add("ffrt http://localhost/ch/$resolvedStreamId")
                itvCandidates.add("ffmpeg http://localhost/ch/$resolvedStreamId")
            }
            if (effectiveCmd.isNotBlank()) {
                itvCandidates.add(effectiveCmd)
                val cleaned = cleanCommandPrefix(effectiveCmd)
                if (cleaned.isNotBlank()) itvCandidates.add(cleaned)
                tryDecodeBase64Command(effectiveCmd)?.let { dec ->
                    itvCandidates.add(dec)
                    val decClean = cleanCommandPrefix(dec)
                    if (decClean.isNotBlank()) itvCandidates.add(decClean)
                }
            }
            if (resolvedStreamId.isNotBlank()) {
                itvCandidates.add("ffrt http://localhost/ch/$resolvedStreamId")
                itvCandidates.add("ffmpeg http://localhost/ch/$resolvedStreamId")
                itvCandidates.add("/ch/$resolvedStreamId")
                itvCandidates.add(resolvedStreamId)
            }
            if (item.id.isNotBlank() && !item.id.startsWith("row_") && item.id != resolvedStreamId) {
                itvCandidates.add("ffrt http://localhost/ch/${item.id}")
                itvCandidates.add("/ch/${item.id}")
            }

            // Original Stalker/Ministra JS player uses forced_storage="undefined" on create_link first
            var refreshedOnce = forceSessionRefresh
            for (cand in itvCandidates) {
                if (isCurrentCallCancelled()) return current to null
                var (u, resolved) = tryCreateLink(
                    portal = current,
                    origin = origin,
                    apiType = "itv",
                    cmd = cand,
                    seriesNumber = 0,
                    forcedStorage = "undefined",
                    allowSessionRefresh = !refreshedOnce,
                    mediaType = StalkerMediaType.ITV,
                    fallbackStreamId = resolvedStreamId,
                    fallbackExtension = resolvedExt,
                    extraParams = chExtra,
                    preferLiveM3u8 = preferLiveM3u8,
                    onSessionUpdated = onSessionUpdated
                )
                current = u
                refreshedOnce = true
                if (resolved != null && !tokenlessMode && isSamePlayUrlIgnoringExtension(resolved, avoidStaleUrl)) {
                    val refreshedPortal = runCatching {
                        refreshSession(current, onSessionUpdated, forceNewHandshake = true)
                    }.getOrDefault(current)
                    val (u2, freshResolved) = tryCreateLink(
                        portal = refreshedPortal,
                        origin = extractPortalOrigin(refreshedPortal.endpointUrl ?: refreshedPortal.portalUrl),
                        apiType = "itv",
                        cmd = cand,
                        seriesNumber = 0,
                        forcedStorage = "undefined",
                        allowSessionRefresh = false,
                        mediaType = StalkerMediaType.ITV,
                        fallbackStreamId = resolvedStreamId,
                        fallbackExtension = resolvedExt,
                        extraParams = chExtra,
                        preferLiveM3u8 = preferLiveM3u8,
                        onSessionUpdated = onSessionUpdated
                    )
                    current = u2
                    if (freshResolved != null) resolved = freshResolved
                }
                if (resolved != null) {
                    if (tokenlessMode) {
                        return current to toTokenlessPlayUrl(resolved, StalkerMediaType.ITV, preferLiveM3u8 = preferLiveM3u8)
                    }
                    if (!needsPlayToken(resolved)) {
                        return current to resolved
                    } else if (fallbackCandidateUrl == null) {
                        fallbackCandidateUrl = resolved
                    }
                }
            }

            if (isCurrentCallCancelled()) return current to null

            // Secondary attempt with forced_storage=0 & no ch_id (some strict portals reject ch_id or expect forced_storage=0)
            val primaryItvCand = itvCandidates.firstOrNull()
            if (primaryItvCand != null) {
                val (u, resolved) = tryCreateLink(
                    portal = current,
                    origin = origin,
                    apiType = "itv",
                    cmd = primaryItvCand,
                    seriesNumber = 0,
                    forcedStorage = "0",
                    allowSessionRefresh = !refreshedOnce,
                    mediaType = StalkerMediaType.ITV,
                    fallbackStreamId = resolvedStreamId,
                    fallbackExtension = resolvedExt,
                    extraParams = emptyMap(),
                    preferLiveM3u8 = preferLiveM3u8,
                    onSessionUpdated = onSessionUpdated
                )
                current = u
                if (resolved != null && tokenlessMode) {
                    return current to toTokenlessPlayUrl(resolved, StalkerMediaType.ITV, preferLiveM3u8 = preferLiveM3u8)
                } else if (resolved != null && !needsPlayToken(resolved)) {
                    return current to resolved
                } else if (resolved != null && fallbackCandidateUrl == null) {
                    fallbackCandidateUrl = resolved
                }
            }

            if (fallbackCandidateUrl != null) {
                return current to if (tokenlessMode) {
                    toTokenlessPlayUrl(fallbackCandidateUrl, StalkerMediaType.ITV, preferLiveM3u8 = preferLiveM3u8)
                } else {
                    fallbackCandidateUrl
                }
            }

            // Final fallback: direct playable stream URL embedded directly in channel cmd
            if (effectiveCmd.isNotBlank()) {
                val decoded = tryDecodeBase64Command(effectiveCmd) ?: effectiveCmd
                val direct = cleanCommandPrefix(decoded)
                if (isValidPlayableUrl(direct) && !isLoopbackUrl(direct)) {
                    val repaired = repairPlayEndpointUrl(
                        url = direct,
                        macAddress = current.macAddress,
                        mediaType = StalkerMediaType.ITV,
                        fallbackStreamId = resolvedStreamId,
                        fallbackExtension = resolvedExt,
                        preferLiveM3u8 = preferLiveM3u8
                    )
                    return current to if (tokenlessMode) {
                        toTokenlessPlayUrl(repaired, StalkerMediaType.ITV, preferLiveM3u8 = preferLiveM3u8)
                    } else {
                        repaired
                    }
                }
            }
            return current to null
        }

        // Movies (VOD) & Shows (SERIES / EPISODE)
        current = ensureActiveSessionForPlayback(current, forceSessionRefresh, onSessionUpdated)
        val origin = extractPortalOrigin(current.endpointUrl ?: current.portalUrl)
        val primaryType = if (item.mediaType == StalkerMediaType.SERIES && item.seriesNumber <= 0) "series" else "vod"
        val secondaryType = if (primaryType == "vod") "series" else "vod"
        val forcedStorage = "undefined"
        var forcedHandshakeForStaleUrl = forceSessionRefresh

        fun resolveAvoidingStaleVodUrl(
            cand: String,
            apiType: String,
            fallbackSid: String,
            fallbackExt: String,
            resolvedInput: String?
        ): String? {
            var resolved = resolvedInput
            if (resolved != null && !avoidStaleUrl.isNullOrBlank() && isSamePlayUrlIgnoringExtension(resolved, avoidStaleUrl)) {
                val refreshedPortal = runCatching {
                    refreshSession(current, onSessionUpdated, forceNewHandshake = true)
                }.getOrDefault(current)
                forcedHandshakeForStaleUrl = true
                val (u2, freshResolved) = tryCreateLink(
                    portal = refreshedPortal,
                    origin = extractPortalOrigin(refreshedPortal.endpointUrl ?: refreshedPortal.portalUrl),
                    apiType = apiType,
                    cmd = cand,
                    seriesNumber = item.seriesNumber,
                    forcedStorage = forcedStorage,
                    allowSessionRefresh = false,
                    mediaType = item.mediaType,
                    fallbackStreamId = fallbackSid,
                    fallbackExtension = fallbackExt,
                    preferLiveM3u8 = false,
                    onSessionUpdated = onSessionUpdated
                )
                current = u2
                if (freshResolved != null && !isSamePlayUrlIgnoringExtension(freshResolved, avoidStaleUrl)) {
                    resolved = freshResolved
                } else if (freshResolved != null) {
                    resolved = freshResolved
                }
            }
            return resolved
        }

        val directCmdCandidates = LinkedHashSet<String>()
        if (effectiveCmd.isNotBlank()) {
            directCmdCandidates.add(effectiveCmd)
            val cleaned = cleanCommandPrefix(effectiveCmd)
            if (cleaned.isNotBlank()) directCmdCandidates.add(cleaned)
            tryDecodeBase64Command(effectiveCmd)?.let { dec ->
                directCmdCandidates.add(dec)
                val decClean = cleanCommandPrefix(dec)
                if (decClean.isNotBlank()) directCmdCandidates.add(decClean)
            }
        }

        // Try direct cmd if we have one (unless portal omitted it / requires 2-step file resolution)
        for (cand in directCmdCandidates) {
            for (typeTry in listOf(primaryType, secondaryType)) {
                if (isCurrentCallCancelled()) return current to null
                val (u, rawResolved) = tryCreateLink(
                    portal = current,
                    origin = extractPortalOrigin(current.endpointUrl ?: current.portalUrl),
                    apiType = typeTry,
                    cmd = cand,
                    seriesNumber = item.seriesNumber,
                    forcedStorage = forcedStorage,
                    allowSessionRefresh = !forcedHandshakeForStaleUrl,
                    mediaType = item.mediaType,
                    fallbackStreamId = resolvedStreamId,
                    fallbackExtension = resolvedExt,
                    preferLiveM3u8 = false,
                    onSessionUpdated = onSessionUpdated
                )
                current = u
                val resolved = resolveAvoidingStaleVodUrl(
                    cand = cand,
                    apiType = typeTry,
                    fallbackSid = resolvedStreamId,
                    fallbackExt = resolvedExt,
                    resolvedInput = rawResolved
                )
                if (resolved != null) {
                    if (tokenlessMode) {
                        return current to toTokenlessPlayUrl(resolved, item.mediaType, preferLiveM3u8 = false)
                    }
                    if (!needsPlayToken(resolved) && (avoidStaleUrl.isNullOrBlank() || !isSamePlayUrlIgnoringExtension(resolved, avoidStaleUrl))) {
                        return current to resolved
                    } else if (fallbackCandidateUrl == null) {
                        fallbackCandidateUrl = resolved
                    }
                }
            }
        }

        // 2-Step VOD / Episode File Resolution via get_ordered_list(movie_id, season_id, episode_id)
        val (updatedAfterLookup, fileItems) = fetchVodOrEpisodeFileItems(current, item, origin, onSessionUpdated)
        current = updatedAfterLookup
        if (fileItems.isNotEmpty()) {
            val playableFiles = fileItems.filter { it.kind != StalkerItemKind.FOLDER }.ifEmpty { fileItems }
            val chosen = if (item.seriesNumber > 0) {
                playableFiles.firstOrNull { it.seriesNumber == item.seriesNumber }
                    ?: playableFiles.getOrNull(item.seriesNumber - 1)
                    ?: playableFiles.first()
            } else {
                playableFiles.first()
            }

            val chosenStreamId = chosen.streamId.ifBlank {
                extractStreamIdFromText(chosen.cmd)
                    .ifBlank { extractStreamIdFromText(chosen.id) }
                    .ifBlank { resolvedStreamId }
            }
            val chosenExt = chosen.containerExtension.ifBlank { resolvedExt }

            val fileCmds = LinkedHashSet<String>()
            if (chosen.cmd.isNotBlank()) {
                fileCmds.add(chosen.cmd)
                val cleaned = cleanCommandPrefix(chosen.cmd)
                if (cleaned.isNotBlank()) fileCmds.add(cleaned)
            }
            if (chosen.id.isNotBlank() && !chosen.id.startsWith("row_") && !chosen.id.contains("_ep_")) {
                fileCmds.add("/media/file_${chosen.id}.mpg")
                fileCmds.add("/media/${chosen.id}.mpg")
                fileCmds.add("ffrt http://localhost/movie/${chosen.id}")
                if (item.mediaType == StalkerMediaType.SERIES || item.kind == StalkerItemKind.EPISODE) {
                    fileCmds.add("ffrt http://localhost/series/${chosen.id}")
                }
                fileCmds.add(chosen.id)
            }

            for (cand in fileCmds) {
                for (typeTry in listOf("vod", "series")) {
                    if (isCurrentCallCancelled()) return current to null
                    val (u, rawResolved) = tryCreateLink(
                        portal = current,
                        origin = extractPortalOrigin(current.endpointUrl ?: current.portalUrl),
                        apiType = typeTry,
                        cmd = cand,
                        seriesNumber = item.seriesNumber,
                        forcedStorage = forcedStorage,
                        allowSessionRefresh = !forcedHandshakeForStaleUrl,
                        mediaType = item.mediaType,
                        fallbackStreamId = chosenStreamId,
                        fallbackExtension = chosenExt,
                        preferLiveM3u8 = false,
                        onSessionUpdated = onSessionUpdated
                    )
                    current = u
                    val resolved = resolveAvoidingStaleVodUrl(
                        cand = cand,
                        apiType = typeTry,
                        fallbackSid = chosenStreamId,
                        fallbackExt = chosenExt,
                        resolvedInput = rawResolved
                    )
                    if (resolved != null) {
                        if (tokenlessMode) {
                            return current to toTokenlessPlayUrl(resolved, item.mediaType, preferLiveM3u8 = false)
                        }
                        if (!needsPlayToken(resolved) && (avoidStaleUrl.isNullOrBlank() || !isSamePlayUrlIgnoringExtension(resolved, avoidStaleUrl))) {
                            return current to resolved
                        } else if (fallbackCandidateUrl == null) {
                            fallbackCandidateUrl = resolved
                        }
                    }
                }
            }
            for (cand in fileCmds) {
                val decoded = tryDecodeBase64Command(cand) ?: cand
                val direct = cleanCommandPrefix(decoded)
                if (isValidPlayableUrl(direct) && !isLoopbackUrl(direct)) {
                    val repaired = repairPlayEndpointUrl(
                        url = direct,
                        macAddress = current.macAddress,
                        mediaType = item.mediaType,
                        fallbackStreamId = chosenStreamId,
                        fallbackExtension = chosenExt,
                        preferLiveM3u8 = false
                    )
                    if (!needsPlayToken(repaired) && (avoidStaleUrl.isNullOrBlank() || !isSamePlayUrlIgnoringExtension(repaired, avoidStaleUrl))) {
                        return current to repaired
                    }
                    if (fallbackCandidateUrl == null) fallbackCandidateUrl = repaired
                }
            }
        }

        // Fallback /media/<id>.mpg & XUI movie/series candidates (including base64 XUI payload when streamId/ext exist)
        val mediaIdCandidates = LinkedHashSet<String>()
        val isSeriesItem = item.mediaType == StalkerMediaType.SERIES || item.kind == StalkerItemKind.EPISODE
        if (resolvedStreamId.isNotBlank()) {
            val extJson = resolvedExt.ifBlank { "mp4" }
            val xuiType = if (isSeriesItem) "series" else "movie"
            val xuiJson = JSONObject().apply {
                put("type", xuiType)
                put("stream_id", resolvedStreamId)
                put("stream_source", JSONObject.NULL)
                put("target_container", "[\"$extJson\"]")
            }.toString()
            val xuiB64 = Base64.encodeToString(xuiJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            mediaIdCandidates.add(xuiB64)
        }
        if (item.id.isNotBlank() && !item.id.startsWith("row_") && !item.id.contains("_ep_")) {
            mediaIdCandidates.add("/media/file_${item.id}.mpg")
            mediaIdCandidates.add("/media/${item.id}.mpg")
            mediaIdCandidates.add("ffrt http://localhost/movie/${item.id}")
            if (isSeriesItem) {
                mediaIdCandidates.add("ffrt http://localhost/series/${item.id}")
            }
        }
        if (item.movieId.isNotBlank() && item.movieId != item.id && !item.movieId.startsWith("row_") && !item.movieId.contains("_ep_")) {
            mediaIdCandidates.add("/media/file_${item.movieId}.mpg")
            mediaIdCandidates.add("/media/${item.movieId}.mpg")
            if (isSeriesItem) {
                mediaIdCandidates.add("ffrt http://localhost/series/${item.movieId}")
            }
        }
        for (cand in mediaIdCandidates) {
            for (typeTry in listOf("vod", "series")) {
                if (isCurrentCallCancelled()) return current to null
                val (u, rawResolved) = tryCreateLink(
                    portal = current,
                    origin = extractPortalOrigin(current.endpointUrl ?: current.portalUrl),
                    apiType = typeTry,
                    cmd = cand,
                    seriesNumber = item.seriesNumber,
                    forcedStorage = forcedStorage,
                    allowSessionRefresh = !forcedHandshakeForStaleUrl,
                    mediaType = item.mediaType,
                    fallbackStreamId = resolvedStreamId,
                    fallbackExtension = resolvedExt,
                    preferLiveM3u8 = false,
                    onSessionUpdated = onSessionUpdated
                )
                current = u
                val resolved = resolveAvoidingStaleVodUrl(
                    cand = cand,
                    apiType = typeTry,
                    fallbackSid = resolvedStreamId,
                    fallbackExt = resolvedExt,
                    resolvedInput = rawResolved
                )
                if (resolved != null) {
                    if (tokenlessMode) {
                        return current to toTokenlessPlayUrl(resolved, item.mediaType, preferLiveM3u8 = false)
                    }
                    if (!needsPlayToken(resolved) && (avoidStaleUrl.isNullOrBlank() || !isSamePlayUrlIgnoringExtension(resolved, avoidStaleUrl))) {
                        return current to resolved
                    } else if (fallbackCandidateUrl == null) {
                        fallbackCandidateUrl = resolved
                    }
                }
            }
        }

        if (fallbackCandidateUrl != null) {
            return current to if (tokenlessMode) {
                toTokenlessPlayUrl(fallbackCandidateUrl, item.mediaType, preferLiveM3u8 = false)
            } else {
                fallbackCandidateUrl
            }
        }

        // Final fallback: direct playable URL already present in cmd
        if (effectiveCmd.isNotBlank()) {
            val decoded = tryDecodeBase64Command(effectiveCmd) ?: effectiveCmd
            val direct = cleanCommandPrefix(decoded)
            if (isValidPlayableUrl(direct) && !isLoopbackUrl(direct)) {
                val repaired = repairPlayEndpointUrl(
                    url = direct,
                    macAddress = current.macAddress,
                    mediaType = item.mediaType,
                    fallbackStreamId = resolvedStreamId,
                    fallbackExtension = resolvedExt,
                    preferLiveM3u8 = false
                )
                return current to if (tokenlessMode) {
                    toTokenlessPlayUrl(repaired, item.mediaType, preferLiveM3u8 = false)
                } else {
                    repaired
                }
            }
        }

        return current to null
    }

    /**
     * Refreshes an expiring Stalker `/play/movie.php` or `/play/series.php` URL even when no saved
     * [StalkerPlaybackContext] was passed into the player (for instance M3U entries or direct intents).
     */
    fun refreshPlayUrlDirectly(
        rawPlayUrl: String,
        portalLookup: ((origin: String, mac: String) -> StalkerPortal?)? = null,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): Pair<StalkerPortal, String?>? {
        if (!isPlayPhpEndpoint(rawPlayUrl)) return null
        val origin = extractPortalOrigin(rawPlayUrl).takeIf { it.isNotBlank() } ?: return null
        val qIdx = rawPlayUrl.indexOf('?')
        val rawQuery = if (qIdx >= 0) rawPlayUrl.substring(qIdx + 1).substringBefore('#') else ""
        val queryMap = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            if (eq > 0) {
                queryMap[pair.substring(0, eq).trim().lowercase()] = pair.substring(eq + 1).trim()
            }
        }
        val mac = normalizeMac(queryMap["mac"].orEmpty()) ?: return null
        val rawStream = queryMap["stream"].orEmpty()
        val streamId = rawStream.substringBefore('.').trim().takeIf { it.isNotEmpty() }
            ?: extractStreamIdFromText(rawPlayUrl)
        if (streamId.isBlank()) return null
        val ext = normalizeExtension(rawStream.substringAfter('.', ""))
            .ifBlank { normalizeExtension(queryMap["extension"].orEmpty()) }
            .ifBlank { "mp4" }
        val urlType = queryMap["type"].orEmpty().lowercase()
        val isSeries = urlType.contains("series") || rawPlayUrl.lowercase().contains("/play/series.php")
        val mediaType = if (isSeries) StalkerMediaType.SERIES else StalkerMediaType.VOD

        val matchedPortal = runCatching { portalLookup?.invoke(origin, mac) }.getOrNull()
            ?: StalkerPortal(
                id = "ephemeral_${origin.hashCode()}_$mac",
                name = origin,
                portalUrl = origin,
                endpointUrl = null,
                macAddress = mac,
                serialNumber = deriveSerialNumber(mac),
                deviceId = deriveDeviceId(mac, "DEV1"),
                lastToken = null
            )

        val synItem = StalkerMediaItem(
            id = streamId,
            portalId = matchedPortal.id,
            mediaType = mediaType,
            kind = if (isSeries) StalkerItemKind.EPISODE else StalkerItemKind.MOVIE,
            name = streamId,
            cmd = "",
            movieId = streamId,
            streamId = streamId,
            containerExtension = ext
        )
        return resolvePlaybackUrl(
            portal = matchedPortal,
            item = synItem,
            forceSessionRefresh = true,
            avoidStaleUrl = rawPlayUrl,
            preferLiveM3u8 = false,
            onSessionUpdated = onSessionUpdated
        )
    }

    /**
     * Emulates MAG STB / STB Emu Pro watchdog keep-alive polling (`type=watchdog&action=get_events`).
     * Ministra and Stalker portals drop active streams or invalidate tokens after ~20-30s
     * if the STB stops sending periodic watchdog heartbeats.
     */
    fun sendWatchdogHeartbeat(
        portal: StalkerPortal,
        curPlayType: Int = 1,
        init: Int = 0,
        eventActiveId: String = "0",
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): StalkerPortal {
        val effectiveEventId = if (init == 1) {
            eventActiveId
        } else {
            portalEventActiveIds[portal.id]?.takeIf { it.isNotBlank() } ?: eventActiveId
        }
        val params = linkedMapOf(
            "type" to "watchdog",
            "action" to "get_events",
            "cur_play_type" to curPlayType.toString(),
            "event_active_id" to effectiveEventId,
            "init" to init.toString(),
            "JsHttpRequest" to "1-xml"
        )
        // Portals such as XUI.one routinely return {"js":false} or {"js":[]} when no events are queued;
        // treat that as a benign keep-alive ACK rather than tearing down & replacing the active session token.
        val (updated, body) = executeAuthenticated(
            portal = portal,
            params = params,
            onSessionUpdated = onSessionUpdated,
            allowBooleanFalseJs = true
        )
        var needsReAuth = false
        if (body.trimStart().startsWith("{")) {
            try {
                if (isAuthErrorResponse(body, allowBooleanFalseJs = true)) {
                    needsReAuth = true
                } else {
                    val root = JSONObject(body)
                    val js = root.optJSONObject("js")
                    val wdTimeout = normalizeWatchdogTimeoutSec(optIntSafe(js, "watchdog_timeout"))
                    if (wdTimeout > 0) {
                        portalWatchdogTimeouts[updated.id] = wdTimeout
                    }
                    val dataObj = js?.optJSONObject("data")
                    val activeEvt = optClean(js, "event_active_id")
                        .ifBlank { optClean(js, "id") }
                        .ifBlank { optClean(dataObj, "id") }
                    if (activeEvt.isNotBlank() && activeEvt != "0") {
                        portalEventActiveIds[updated.id] = activeEvt
                    }
                    val event = optClean(js, "event")
                        .ifBlank { optClean(dataObj, "event") }
                        .lowercase()
                    if (event == "reload_portal" || event == "cut_off" || event == "update_channels") {
                        needsReAuth = true
                    }
                }
            } catch (_: Exception) {}
        }
        if (needsReAuth) {
            return runCatching {
                refreshSession(updated, onSessionUpdated, forceNewHandshake = true)
            }.getOrDefault(updated)
        }
        updated.endpointUrl?.takeIf { it.isNotBlank() }?.let { ep ->
            updated.lastToken?.takeIf { it.isNotBlank() }?.let { tok ->
                markSessionVerified(updated, StbDeviceProfile.resolve(updated.stbModel).model, tok)
            }
        }
        return updated
    }

    /**
     * Notifies the Stalker/Ministra portal that Live TV playback started:
     * sends initial watchdog (`init=1`), `itv/set_played`, and `stb/log` (`real_action=play`)
     * through [executeAuthenticated] so expired tokens self-heal automatically.
     */
    fun notifyPlaybackStarted(
        portal: StalkerPortal,
        item: StalkerMediaItem,
        curPlayType: Int = 1,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): StalkerPortal {
        var current = try {
            sendWatchdogHeartbeat(
                portal = portal,
                curPlayType = curPlayType,
                init = 1,
                onSessionUpdated = onSessionUpdated
            )
        } catch (_: Exception) {
            portal
        }
        val channelId = item.streamId.ifBlank { item.id }.takeIf {
            it.isNotBlank() && !it.startsWith("row_")
        }.orEmpty()

        if (item.mediaType == StalkerMediaType.ITV && channelId.isNotBlank()) {
            runCatching {
                val (u, _) = executeAuthenticated(
                    portal = current,
                    params = linkedMapOf(
                        "type" to "itv",
                        "action" to "set_played",
                        "itv_id" to channelId,
                        "JsHttpRequest" to "1-xml"
                    ),
                    onSessionUpdated = onSessionUpdated,
                    allowBooleanFalseJs = true
                )
                current = u
            }
        }

        current = sendLiveTelemetryPing(current, item, curPlayType, onSessionUpdated)
        return current
    }

    /**
     * Sends periodic STB Emu Pro playback activity telemetry (`type=stb&action=log&real_action=play`)
     * so portals that couple stream token leases to active `stb/log` heartbeats never drop Live TV.
     */
    fun sendLiveTelemetryPing(
        portal: StalkerPortal,
        item: StalkerMediaItem,
        curPlayType: Int = 1,
        onSessionUpdated: ((HandshakeResult) -> Unit)? = null
    ): StalkerPortal {
        var current = portal
        val channelId = item.streamId.ifBlank { item.id }.takeIf {
            it.isNotBlank() && !it.startsWith("row_")
        }.orEmpty()
        val logParam = item.cmd.ifBlank { item.parentCmd }.ifBlank { channelId }
        if (logParam.isNotBlank() || channelId.isNotBlank()) {
            runCatching {
                val (u, _) = executeAuthenticated(
                    portal = current,
                    params = linkedMapOf(
                        "type" to "stb",
                        "action" to "log",
                        "real_action" to "play",
                        "param" to logParam,
                        "content_id" to channelId,
                        "tmp_type" to curPlayType.toString(),
                        "JsHttpRequest" to "1-xml"
                    ),
                    onSessionUpdated = onSessionUpdated,
                    allowBooleanFalseJs = true
                )
                current = u
            }
        }
        return current
    }

    /**
     * Notifies the Stalker/Ministra portal that Live TV playback stopped (`stb/log real_action=stop`
     * + `watchdog cur_play_type=0`), releasing single-connection active stream slots cleanly.
     * Skips cleanly if a newer channel playback session has already started on the same portal.
     */
    fun notifyPlaybackStopped(
        portal: StalkerPortal,
        sessionSeq: Long? = null,
        item: StalkerMediaItem? = null,
        curPlayType: Int = 1
    ) {
        if (sessionSeq != null && !isPlaybackSessionCurrent(portal.id, sessionSeq)) {
            return
        }
        portalEventActiveIds.remove(portal.id)
        val endpoint = portal.endpointUrl?.takeIf { it.isNotBlank() } ?: return
        val headers = buildHeadersForPortal(portal)
        val fastClient = httpClient.newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .build()

        fun fireQuickGet(params: Map<String, String>) {
            val sep = if (endpoint.contains('?')) '&' else '?'
            val query = params.entries.joinToString("&") { (k, v) ->
                "${encodeQueryComponent(k)}=${encodeQueryComponent(v)}"
            }
            val reqBuilder = Request.Builder().url("$endpoint$sep$query").get()
            for ((k, v) in headers) {
                val cleanVal = sanitizeHeaderValue(v)
                if (k.isNotBlank() && cleanVal.isNotEmpty()) {
                    reqBuilder.header(k, cleanVal)
                }
            }
            fastClient.newCall(reqBuilder.build()).execute().close()
        }

        val channelId = item?.let {
            it.streamId.ifBlank { it.id }.takeIf { id -> id.isNotBlank() && !id.startsWith("row_") }
        }.orEmpty()
        runCatching {
            fireQuickGet(
                linkedMapOf(
                    "type" to "stb",
                    "action" to "log",
                    "real_action" to "stop",
                    "param" to "",
                    "content_id" to channelId,
                    "tmp_type" to curPlayType.toString(),
                    "JsHttpRequest" to "1-xml"
                )
            )
        }
        runCatching {
            fireQuickGet(
                linkedMapOf(
                    "type" to "watchdog",
                    "action" to "get_events",
                    "cur_play_type" to "0",
                    "event_active_id" to "0",
                    "init" to "0",
                    "JsHttpRequest" to "1-xml"
                )
            )
        }
    }

    private fun storeCookiesFromResponse(url: String, headers: okhttp3.Headers) {
        val host = extractHostKey(url)
        if (host.isEmpty()) return
        val setCookies = headers.values("Set-Cookie")
        if (setCookies.isEmpty()) return
        val jar = hostSessionCookies.getOrPut(host) { ConcurrentHashMap() }
        for (rawCookie in setCookies) {
            val pair = rawCookie.substringBefore(';').trim()
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty() && !value.equals("deleted", ignoreCase = true)) {
                    jar[name] = value
                }
            }
        }
    }

    private fun storeCookiesFromJson(url: String, cookiesObj: JSONObject?) {
        if (cookiesObj == null) return
        val host = extractHostKey(url)
        if (host.isEmpty()) return
        val keys = cookiesObj.keys()
        if (!keys.hasNext()) return
        val jar = hostSessionCookies.getOrPut(host) { ConcurrentHashMap() }
        while (keys.hasNext()) {
            val k = keys.next()
            val v = cookiesObj.optString(k, "").trim()
            if (k.isNotEmpty() && v.isNotEmpty() && !v.equals("deleted", ignoreCase = true)) {
                jar[k] = v
            }
        }
    }

    private fun readBoundedUtf8(respBody: okhttp3.ResponseBody, maxBytes: Int): String {
        val source = respBody.source()
        val buf = okio.Buffer()
        var total = 0L
        while (total < maxBytes) {
            if (isCurrentCallCancelled()) {
                throw java.io.InterruptedIOException("Stalker request cancelled")
            }
            val read = source.read(buf, (maxBytes - total).coerceAtMost(65_536L))
            if (read == -1L) break
            total += read
        }
        return buf.readUtf8()
    }

    private fun buildQueryString(params: Map<String, String>): String {
        return params.entries.joinToString("&") { (k, v) ->
            if (k.equals("mac", ignoreCase = true)) {
                "${encodeQueryComponent(k)}=${sanitizeHeaderValue(v).replace(" ", "%20")}"
            } else {
                "${encodeQueryComponent(k)}=${encodeQueryComponent(v)}"
            }
        }
    }

    private fun executeRequestWithRetry(
        baseUrl: String,
        headers: Map<String, String>,
        client: OkHttpClient = httpClient,
        buildRequest: () -> Request
    ): String {
        val cleanHeaders = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val cleanVal = sanitizeHeaderValue(v)
            if (k.isNotBlank() && cleanVal.isNotEmpty()) {
                cleanHeaders[k] = cleanVal
            }
        }
        val maxRateLimitRetries = 2
        var rateAttempt = 0
        while (true) {
            if (isCurrentCallCancelled()) {
                throw java.io.InterruptedIOException("Stalker request cancelled")
            }
            waitForHostRateLimitPace(baseUrl)
            val reqBuilder = buildRequest().newBuilder()
            for ((k, cleanVal) in cleanHeaders) {
                reqBuilder.header(k, cleanVal)
            }
            val call = client.newCall(reqBuilder.build())
            val handle = threadCancelHandle.get()
            handle?.attach(call)
            val retryDelayMs: Long = try {
                call.execute().use { resp ->
                    storeCookiesFromResponse(baseUrl, resp.headers)
                    storeCookiesFromResponse(resp.request.url.toString(), resp.headers)
                    val body = resp.body?.let { readBoundedUtf8(it, 32 * 1024 * 1024) }.orEmpty()
                    if (resp.code == 429 || (resp.code == 503 && !body.trimStart().startsWith("{"))) {
                        val retryAfter = parseRetryAfterMs(resp.header("Retry-After"))
                        recordHostRateLimited(baseUrl, retryAfter)
                        if (rateAttempt < maxRateLimitRetries) {
                            rateAttempt++
                            retryAfter.takeIf { it > 0L } ?: (1_250L * rateAttempt)
                        } else {
                            throw PortalHttpException(resp.code, retryAfter, body)
                        }
                    } else if ((resp.code == 404 || resp.code == 405) && !body.trimStart().startsWith("{")) {
                        throw PortalHttpException(resp.code, 0L, body)
                    } else if (!resp.isSuccessful && body.isBlank()) {
                        throw PortalHttpException(resp.code, 0L, body)
                    } else {
                        return body
                    }
                }
            } finally {
                handle?.detach(call)
            }
            sleepWithCancellation(retryDelayMs)
        }
    }

    private fun executeGet(
        baseUrl: String,
        params: Map<String, String>,
        headers: Map<String, String>,
        client: OkHttpClient = httpClient
    ): String {
        val sep = if (baseUrl.contains('?')) '&' else '?'
        val fullUrl = "$baseUrl$sep${buildQueryString(params)}"
        return executeRequestWithRetry(baseUrl, headers, client) {
            Request.Builder().url(fullUrl).get().build()
        }
    }

    private fun executePost(
        baseUrl: String,
        params: Map<String, String>,
        headers: Map<String, String>,
        client: OkHttpClient = httpClient
    ): String {
        val mediaType = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
        val body = buildQueryString(params).toRequestBody(mediaType)
        return executeRequestWithRetry(baseUrl, headers, client) {
            Request.Builder().url(baseUrl).post(body).build()
        }
    }
}
