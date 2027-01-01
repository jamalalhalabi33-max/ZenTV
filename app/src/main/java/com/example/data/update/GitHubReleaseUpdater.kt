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
    const val RELEASES_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=15"

    @Volatile
    private var hasCheckedThisLaunch: Boolean = false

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

    fun getCachedUpdate(): AppUpdateInfo? = cachedUpdate

    fun hasCheckedSuccessfully(): Boolean = hasCheckedThisLaunch

    /**
     * Checks the repository's `releases.atom` feed once per successful check in this process
     * launch unless [forceRefresh] is true. If `releases.atom` fails or returns an unusable body,
     * falls back to the public GitHub Releases JSON API so Android TV devices with flaky proxies
     * or CDN hiccups can still discover updates. Transient failures never lock out retries.
     */
    fun checkForUpdateOnce(
        context: Context,
        forceRefresh: Boolean = false,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isLogEdition: Boolean = BuildConfig.LOG_EDITION,
        feedUrlOverride: String? = null,
        clientOverride: OkHttpClient? = null,
        apiFallbackUrlOverride: String? = null
    ): AppUpdateInfo? {
        if (!forceRefresh && hasCheckedThisLaunch) {
            return cachedUpdate
        }
        synchronized(checkLock) {
            if (!forceRefresh && hasCheckedThisLaunch) {
                return cachedUpdate
            }

            val client = clientOverride ?: updateClient
            val targetUrl = feedUrlOverride ?: RELEASES_ATOM_URL
            val fallbackUrl = apiFallbackUrlOverride ?: if (feedUrlOverride == null) RELEASES_API_URL else null

            val atomOutcome = runCatching {
                val request = Request.Builder()
                    .url(targetUrl)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        logUpdateWarning("Update check HTTP ${response.code} for $targetUrl")
                        return@use null
                    }
                    val xml = response.body?.string().orEmpty()
                    if (!xml.contains("<feed", ignoreCase = true) &&
                        !xml.contains("<entry", ignoreCase = true)
                    ) {
                        logUpdateWarning("Update check returned non-Atom body for $targetUrl")
                        return@use null
                    }
                    parseLatestUpdateFromAtom(
                        atomXml = xml,
                        currentVersionName = currentVersionName,
                        isLogEdition = isLogEdition
                    ) to true
                }
            }.onFailure { err ->
                logUpdateWarning("Update check failed for $targetUrl: ${err.message}", err)
                com.example.player.FastDns.invalidate(runCatching { java.net.URI(targetUrl).host }.getOrNull())
            }.getOrNull()

            if (atomOutcome != null && atomOutcome.second) {
                cachedUpdate = atomOutcome.first
                hasCheckedThisLaunch = true
                return atomOutcome.first
            }

            // Fallback: public GitHub Releases JSON API (also supplies exact APK asset name & byte size).
            if (!fallbackUrl.isNullOrBlank()) {
                val apiOutcome = runCatching {
                    val request = Request.Builder()
                        .url(fallbackUrl)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                        .get()
                        .build()

                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            logUpdateWarning("Update API fallback HTTP ${response.code} for $fallbackUrl")
                            return@use null
                        }
                        val body = response.body?.string().orEmpty()
                        if (!body.trimStart().startsWith("[")) {
                            logUpdateWarning("Update API fallback returned non-array body for $fallbackUrl")
                            return@use null
                        }
                        parseLatestUpdateFromReleasesJson(
                            json = body,
                            currentVersionName = currentVersionName,
                            isLogEdition = isLogEdition
                        ) to true
                    }
                }.onFailure { err ->
                    logUpdateWarning("Update API fallback failed for $fallbackUrl: ${err.message}", err)
                    com.example.player.FastDns.invalidate(runCatching { java.net.URI(fallbackUrl).host }.getOrNull())
                }.getOrNull()

                if (apiOutcome != null && apiOutcome.second) {
                    cachedUpdate = apiOutcome.first
                    hasCheckedThisLaunch = true
                    return apiOutcome.first
                }
            }

            return cachedUpdate
        }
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
