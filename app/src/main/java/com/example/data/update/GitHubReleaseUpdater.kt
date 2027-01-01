package com.example.data.update

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.data.network.NetworkClients
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val versionName: String,
    val tagName: String,
    val assetName: String,
    val assetDownloadUrl: String,
    val releaseHtmlUrl: String,
    val assetSizeBytes: Long,
    val isLogEdition: Boolean
)

/**
 * Single-system, zero-API-rate-limit GitHub Releases update checker for ZenTV.
 *
 * Uses one single ultra-lightweight HTTP GET to the repository's public `releases.atom` CDN feed
 * (no `api.github.com` 60/hr rate limit, no API key, no WebView, no multi-system fallbacks),
 * matches tags strictly for the installed edition (`v*` -> `ZenTV-v*.apk`, `log-v*` ->
 * `ZenTV-LOG-v*.apk`), and builds the deterministic CI release download URL directly.
 */
object GitHubReleaseUpdater {

    const val REPO_OWNER = "jamalalhalabi33-max"
    const val REPO_NAME = "ZenTV"
    const val RELEASES_ATOM_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases.atom"
    const val RELEASES_LATEST_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASES_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=30"

    private const val NO_UPDATE_CACHE_TTL_MS = 2 * 60 * 1000L
    private const val FOUND_UPDATE_CACHE_TTL_MS = 30 * 60 * 1000L

    @Volatile
    private var hasCheckedThisLaunch: Boolean = false

    @Volatile
    private var lastCheckedAtMs: Long = 0L

    @Volatile
    private var cachedUpdate: AppUpdateInfo? = null

    private val checkLock = Any()

    // Dedicated lightweight client using IPv4-first FastDns so broken IPv6 on Android TV
    // never stalls update checks, and isolated from EPG/logo preloads on sharedDispatcher.
    private val updateClient: OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .dns(com.example.player.FastDns)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 4
                maxRequestsPerHost = 2
            })
            .connectionPool(okhttp3.ConnectionPool(2, 30, TimeUnit.SECONDS))
            .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Secondary HTTP/1.1 + system-DNS client used only when primary HTTP/2 or FastDns fails on TV.
    private val http1FallbackClient: OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .dns(okhttp3.Dns.SYSTEM)
            .connectionPool(okhttp3.ConnectionPool(1, 15, TimeUnit.SECONDS))
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // No-redirect client used to read GitHub's zero-rate-limit /releases/latest Location header.
    private val latestRedirectClient: OkHttpClient by lazy {
        http1FallbackClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun getCachedUpdate(): AppUpdateInfo? = cachedUpdate

    fun hasCheckedSuccessfully(): Boolean {
        if (!hasCheckedThisLaunch) return false
        val lastMs = lastCheckedAtMs
        if (lastMs <= 0L) return true
        val ttl = if (cachedUpdate != null) FOUND_UPDATE_CACHE_TTL_MS else NO_UPDATE_CACHE_TTL_MS
        val elapsed = System.currentTimeMillis() - lastMs
        // Guard against clock skew moving backward on Android TV boxes without RTC battery.
        return elapsed in 0L until ttl
    }

    private fun recordSuccessfulCheck(update: AppUpdateInfo?) {
        cachedUpdate = update
        lastCheckedAtMs = System.currentTimeMillis()
        hasCheckedThisLaunch = true
    }

    /**
     * Checks the repository's `releases.atom` feed once per TTL window unless [forceRefresh] is true.
     * Falls back to GitHub's zero-rate-limit `/releases/latest` redirect (standard edition) and the
     * public Releases JSON API (with HTTP/1.1 + system-DNS retry on TV) whenever `releases.atom`
     * fails, returns an unusable body, or contains zero tags matching this edition.
     * Transient failures never lock out retries.
     */
    fun checkForUpdateOnce(
        context: Context,
        forceRefresh: Boolean = false,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isLogEdition: Boolean = BuildConfig.LOG_EDITION,
        feedUrlOverride: String? = null,
        clientOverride: OkHttpClient? = null,
        apiFallbackUrlOverride: String? = null,
        latestUrlOverride: String? = null
    ): AppUpdateInfo? {
        if (!forceRefresh && hasCheckedSuccessfully()) {
            return cachedUpdate
        }
        synchronized(checkLock) {
            if (!forceRefresh && hasCheckedSuccessfully()) {
                return cachedUpdate
            }

            val client = clientOverride ?: updateClient
            val allowHttp1Retry = clientOverride == null
            val targetUrl = feedUrlOverride ?: RELEASES_ATOM_URL
            val latestUrl = latestUrlOverride ?: if (feedUrlOverride == null && !isLogEdition) RELEASES_LATEST_URL else null
            val fallbackUrl = apiFallbackUrlOverride ?: if (feedUrlOverride == null) RELEASES_API_URL else null

            // Tier 1: releases.atom CDN feed (zero API rate limit).
            var atomResult = fetchAtomOutcome(
                client = client,
                url = targetUrl,
                currentVersionName = currentVersionName,
                isLogEdition = isLogEdition
            )
            if (atomResult == null && allowHttp1Retry) {
                atomResult = fetchAtomOutcome(
                    client = http1FallbackClient,
                    url = targetUrl,
                    currentVersionName = currentVersionName,
                    isLogEdition = isLogEdition
                )
            }
            if (atomResult != null && atomResult.sawMatchingEditionTag) {
                // Only finalize from Atom when we either found a newer release or verified this
                // edition's real tags in the feed. If Atom saw 0 matching tags (e.g. drowned out
                // by another edition / truncated proxy body), fall through to Tier 2 & Tier 3.
                recordSuccessfulCheck(atomResult.update)
                return atomResult.update
            }

            // Tier 2 (standard edition): zero-rate-limit /releases/latest 302 Location redirect.
            if (!latestUrl.isNullOrBlank() && !isLogEdition) {
                val redirectClient = clientOverride?.newBuilder()
                    ?.followRedirects(false)
                    ?.followSslRedirects(false)
                    ?.build() ?: latestRedirectClient
                val latestOutcome = fetchLatestRedirectOutcome(
                    client = redirectClient,
                    url = latestUrl,
                    currentVersionName = currentVersionName,
                    isLogEdition = isLogEdition
                )
                if (latestOutcome != null && latestOutcome.sawMatchingEditionTag) {
                    recordSuccessfulCheck(latestOutcome.update)
                    return latestOutcome.update
                }
            }

            // Tier 3: public GitHub Releases JSON API (also supplies exact APK asset name & byte size).
            if (!fallbackUrl.isNullOrBlank()) {
                var apiOutcome = fetchReleasesApiOutcome(
                    client = client,
                    url = fallbackUrl,
                    currentVersionName = currentVersionName,
                    isLogEdition = isLogEdition
                )
                if (apiOutcome == null && allowHttp1Retry) {
                    apiOutcome = fetchReleasesApiOutcome(
                        client = http1FallbackClient,
                        url = fallbackUrl,
                        currentVersionName = currentVersionName,
                        isLogEdition = isLogEdition
                    )
                }
                if (apiOutcome != null) {
                    recordSuccessfulCheck(apiOutcome.update)
                    return apiOutcome.update
                }
            }

            return cachedUpdate
        }
    }

    private data class FeedCheckOutcome(
        val update: AppUpdateInfo?,
        val sawMatchingEditionTag: Boolean
    )

    private fun fetchAtomOutcome(
        client: OkHttpClient,
        url: String,
        currentVersionName: String,
        isLogEdition: Boolean
    ): FeedCheckOutcome? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logUpdateWarning("Update check HTTP ${response.code} for $url")
                    return@use null
                }
                val xml = response.body?.string().orEmpty()
                if (!xml.contains("<feed", ignoreCase = true) &&
                    !xml.contains("<entry", ignoreCase = true)
                ) {
                    logUpdateWarning("Update check returned non-Atom body for $url")
                    return@use null
                }
                val tags = parseAtomReleaseTags(xml, isLogEdition = isLogEdition)
                val update = parseLatestUpdateFromAtom(
                    atomXml = xml,
                    currentVersionName = currentVersionName,
                    isLogEdition = isLogEdition
                )
                FeedCheckOutcome(update = update, sawMatchingEditionTag = tags.isNotEmpty())
            }
        }.onFailure { err ->
            logUpdateWarning("Update check failed for $url: ${err.message}", err)
            com.example.player.FastDns.invalidate(runCatching { java.net.URI(url).host }.getOrNull())
        }.getOrNull()
    }

    private fun fetchLatestRedirectOutcome(
        client: OkHttpClient,
        url: String,
        currentVersionName: String,
        isLogEdition: Boolean
    ): FeedCheckOutcome? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                .head()
                .build()

            client.newCall(request).execute().use { response ->
                val location = response.header("Location")?.trim().orEmpty()
                val rawUrl = if (location.isNotEmpty()) location else response.request.url.toString()
                val tag = extractTagFromReleaseUrl(rawUrl) ?: return@use null
                val lowerTag = tag.lowercase(Locale.US)
                if (lowerTag.endsWith("-pr")) return@use null
                val isLogTag = lowerTag.startsWith("log-v") || lowerTag.startsWith("log_")
                if (isLogTag != isLogEdition) return@use FeedCheckOutcome(null, sawMatchingEditionTag = false)
                val version = normalizeVersionString(tag)
                if (parseNumericSegments(version) == null) return@use null
                if (compareVersions(version, currentVersionName) <= 0) {
                    return@use FeedCheckOutcome(null, sawMatchingEditionTag = true)
                }
                val assetName = AppUpdateStorage.buildApkFileName(version, isLogEdition)
                val update = AppUpdateInfo(
                    versionName = version,
                    tagName = tag,
                    assetName = assetName,
                    assetDownloadUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/$assetName",
                    releaseHtmlUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tag",
                    assetSizeBytes = 0L,
                    isLogEdition = isLogEdition
                )
                FeedCheckOutcome(update = update, sawMatchingEditionTag = true)
            }
        }.onFailure { err ->
            logUpdateWarning("Update latest redirect failed for $url: ${err.message}", err)
            com.example.player.FastDns.invalidate(runCatching { java.net.URI(url).host }.getOrNull())
        }.getOrNull()
    }

    private fun fetchReleasesApiOutcome(
        client: OkHttpClient,
        url: String,
        currentVersionName: String,
        isLogEdition: Boolean
    ): FeedCheckOutcome? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logUpdateWarning("Update API fallback HTTP ${response.code} for $url")
                    return@use null
                }
                val body = response.body?.string().orEmpty()
                if (!body.trimStart().startsWith("[")) {
                    logUpdateWarning("Update API fallback returned non-array body for $url")
                    return@use null
                }
                val parsed = parseLatestUpdateFromReleasesJson(
                    json = body,
                    currentVersionName = currentVersionName,
                    isLogEdition = isLogEdition
                )
                FeedCheckOutcome(update = parsed, sawMatchingEditionTag = true)
            }
        }.onFailure { err ->
            logUpdateWarning("Update API fallback failed for $url: ${err.message}", err)
            com.example.player.FastDns.invalidate(runCatching { java.net.URI(url).host }.getOrNull())
        }.getOrNull()
    }

    private val RELEASE_URL_TAG_REGEX = Regex("""/releases/tag/([^/?#\s]+)""", RegexOption.IGNORE_CASE)

    internal fun extractTagFromReleaseUrl(url: String): String? {
        val raw = RELEASE_URL_TAG_REGEX.find(url)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun logUpdateWarning(message: String, throwable: Throwable? = null) {
        Log.w("ZenTV", message)
        if (BuildConfig.LOG_EDITION) {
            runCatching {
                com.example.diagnostics.ZenLogRecorder.warn(
                    category = com.example.diagnostics.ZenLogRecorder.LogCategory.SYSTEM,
                    source = "GitHubReleaseUpdater",
                    message = message,
                    throwable = throwable
                )
            }
        }
    }

    /**
     * Parses a GitHub `releases.atom` feed and returns the newest edition-compatible release
     * strictly newer than [currentVersionName], or null when already up to date.
     */
    fun parseLatestUpdateFromAtom(
        atomXml: String,
        currentVersionName: String,
        isLogEdition: Boolean
    ): AppUpdateInfo? {
        val tags = parseAtomReleaseTags(atomXml, isLogEdition = isLogEdition)
        var bestTag: String? = null
        var bestVersion: String? = null
        for (tag in tags) {
            val normalized = normalizeVersionString(tag)
            if (parseNumericSegments(normalized) == null) continue
            if (compareVersions(normalized, currentVersionName) <= 0) continue
            if (bestVersion == null || compareVersions(normalized, bestVersion) > 0) {
                bestVersion = normalized
                bestTag = tag
            }
        }
        val tag = bestTag ?: return null
        val version = bestVersion ?: return null
        val assetName = AppUpdateStorage.buildApkFileName(version, isLogEdition)
        val downloadUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/$assetName"
        val htmlUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tag"
        return AppUpdateInfo(
            versionName = version,
            tagName = tag,
            assetName = assetName,
            assetDownloadUrl = downloadUrl,
            releaseHtmlUrl = htmlUrl,
            assetSizeBytes = 0L,
            isLogEdition = isLogEdition
        )
    }

    /**
     * Parses the GitHub Releases REST API JSON array (`/repos/{owner}/{repo}/releases`),
     * selecting the newest non-draft, edition-matching release strictly newer than [currentVersionName]
     * and extracting its real APK asset URL and size when present.
     */
    fun parseLatestUpdateFromReleasesJson(
        json: String,
        currentVersionName: String,
        isLogEdition: Boolean
    ): AppUpdateInfo? {
        val array = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return null
        var bestUpdate: AppUpdateInfo? = null
        val maxEntries = minOf(array.length(), 50)
        for (i in 0 until maxEntries) {
            val rel = array.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false)) continue
            val tag = rel.optString("tag_name", "").trim()
            if (tag.isEmpty()) continue
            val lowerTag = tag.lowercase(Locale.US)
            if (lowerTag.endsWith("-pr")) continue
            val isLogTag = lowerTag.startsWith("log-v") || lowerTag.startsWith("log_")
            if (isLogTag != isLogEdition) continue

            val version = normalizeVersionString(tag)
            if (parseNumericSegments(version) == null) continue
            if (compareVersions(version, currentVersionName) <= 0) continue

            val expectedAssetName = AppUpdateStorage.buildApkFileName(version, isLogEdition)
            var assetName = expectedAssetName
            var downloadUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/$expectedAssetName"
            var sizeBytes = 0L

            val assets = rel.optJSONArray("assets")
            if (assets != null) {
                var fallbackApk: org.json.JSONObject? = null
                var exactApk: org.json.JSONObject? = null
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name", "").trim()
                    val url = asset.optString("browser_download_url", "").trim()
                    if (!name.lowercase(Locale.US).endsWith(".apk") || url.isEmpty()) continue
                    if (name.equals(expectedAssetName, ignoreCase = true)) {
                        exactApk = asset
                        break
                    }
                    val assetIsLog = name.lowercase(Locale.US).contains("log")
                    if (fallbackApk == null && assetIsLog == isLogEdition) {
                        fallbackApk = asset
                    }
                }
                val chosen = exactApk ?: fallbackApk
                if (chosen != null) {
                    assetName = chosen.optString("name", expectedAssetName).trim().ifEmpty { expectedAssetName }
                    downloadUrl = chosen.optString("browser_download_url", downloadUrl).trim().ifEmpty { downloadUrl }
                    sizeBytes = chosen.optLong("size", 0L).coerceAtLeast(0L)
                }
            }

            val htmlUrl = rel.optString("html_url", "")
                .trim()
                .ifEmpty { "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tag" }
            val candidate = AppUpdateInfo(
                versionName = version,
                tagName = tag,
                assetName = assetName,
                assetDownloadUrl = downloadUrl,
                releaseHtmlUrl = htmlUrl,
                assetSizeBytes = sizeBytes,
                isLogEdition = isLogEdition
            )
            if (bestUpdate == null || compareVersions(candidate.versionName, bestUpdate.versionName) > 0) {
                bestUpdate = candidate
            }
        }
        return bestUpdate
    }

    private val ENTRY_REGEX = Regex("""<entry\b[^>]*>([\s\S]*?)</entry>""", RegexOption.IGNORE_CASE)
    private val ENTRY_LINK_TAG_REGEX = Regex(
        """<link\b[^>]*href\s*=\s*["'][^"']*?/releases/tag/([^"'<\s?#]+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ENTRY_ID_TAG_REGEX = Regex(
        """<id\b[^>]*>[^<]*?/([^/<\s]+)</id>""",
        RegexOption.IGNORE_CASE
    )

    internal fun parseAtomReleaseTags(atomXml: String, isLogEdition: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        for (entryMatch in ENTRY_REGEX.findAll(atomXml)) {
            val entryXml = entryMatch.groupValues[1]
            val rawCandidate = ENTRY_LINK_TAG_REGEX.find(entryXml)?.groupValues?.getOrNull(1)?.trim()
                ?: ENTRY_ID_TAG_REGEX.find(entryXml)?.groupValues?.getOrNull(1)?.trim()
                ?: continue
            val rawTag = runCatching { java.net.URLDecoder.decode(rawCandidate, "UTF-8") }
                .getOrDefault(rawCandidate)
                .trim()
            if (rawTag.isEmpty()) continue
            val lower = rawTag.lowercase(Locale.US)
            if (lower.endsWith("-pr")) continue
            val isLogTag = lower.startsWith("log-v") || lower.startsWith("log_")
            if (isLogTag != isLogEdition) continue
            if (parseNumericSegments(normalizeVersionString(rawTag)) == null) continue
            out.add(rawTag)
        }
        return out.toList()
    }

    internal fun resetForTest() {
        synchronized(checkLock) {
            hasCheckedThisLaunch = false
            lastCheckedAtMs = 0L
            cachedUpdate = null
        }
    }

    /**
     * Strips leading edition/tag prefixes (`log-v`, `log_v`, `v`) while preserving numeric parts.
     */
    fun normalizeVersionString(raw: String): String {
        var s = raw.trim()
        val lower = s.lowercase(Locale.US)
        s = when {
            lower.startsWith("log-v") -> s.substring(5)
            lower.startsWith("log_v") -> s.substring(5)
            lower.startsWith("log-") -> s.substring(4)
            lower.startsWith("v") -> s.substring(1)
            else -> s
        }
        return s.trim()
    }

    /**
     * Compares two version strings numerically segment-by-segment.
     * Returns `> 0` if [remote] is strictly newer than [local],
     * `0` if equal, `< 0` if [remote] is older.
     */
    fun compareVersions(remote: String, local: String): Int {
        val remoteSegments = parseNumericSegments(normalizeVersionString(remote)) ?: return -1
        val localSegments = parseNumericSegments(normalizeVersionString(local)) ?: return 1

        val maxLen = maxOf(remoteSegments.size, localSegments.size)
        for (i in 0 until maxLen) {
            val r = remoteSegments.getOrElse(i) { 0L }
            val l = localSegments.getOrElse(i) { 0L }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }

    private fun parseNumericSegments(version: String): List<Long>? {
        val cleaned = version.trim()
        if (cleaned.isEmpty()) return null
        val corePart = cleaned.substringBefore('-').substringBefore('+')
        if (corePart.isEmpty()) return null
        val parts = corePart.split('.')
        if (parts.isEmpty()) return null
        val parsed = ArrayList<Long>(parts.size)
        for (part in parts) {
            val num = part.toLongOrNull() ?: return null
            if (num < 0L) return null
            parsed.add(num)
        }
        return parsed
    }

    fun formatByteSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            val kb = (bytes / 1024.0).coerceAtLeast(1.0)
            String.format(Locale.US, "%.0f KB", kb)
        }
    }
}
