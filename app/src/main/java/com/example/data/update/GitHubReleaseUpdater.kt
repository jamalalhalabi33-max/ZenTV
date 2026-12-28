package com.example.data.update

import android.content.Context
import com.example.BuildConfig
import com.example.data.network.NetworkClients
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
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
 * Lightweight, reliable GitHub Releases update checker for ZenTV.
 *
 * Performs a bounded JSON GET against the repository's Releases API during splash warmup
 * (no WebView or background browser process), falls back seamlessly to rate-limit-free
 * GitHub `releases.atom` / `expanded_assets` / `releases/latest` endpoints if `api.github.com`
 * returns 403/429 or fails, separates Standard (`v*` / `ZenTV-v*.apk`) from LOG
 * (`log-v*` / `ZenTV-LOG-v*.apk`) releases, and never caches failed checks as complete.
 */
object GitHubReleaseUpdater {

    const val REPO_OWNER = "jamalalhalabi33-max"
    const val REPO_NAME = "zentv-final"
    const val RELEASES_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=30"
    const val RELEASES_ATOM_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases.atom"
    const val RELEASES_LATEST_WEB_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"

    @Volatile
    private var hasCheckedThisLaunch: Boolean = false

    @Volatile
    private var cachedUpdate: AppUpdateInfo? = null

    private val checkLock = Any()

    private val updateClient: OkHttpClient by lazy {
        NetworkClients.epgClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun getCachedUpdate(): AppUpdateInfo? = cachedUpdate

    fun hasCheckedSuccessfully(): Boolean = hasCheckedThisLaunch

    /**
     * Checks GitHub Releases once per successful check in this process launch unless [forceRefresh] is true.
     * Transient network/API failures do NOT permanently mark the launch as checked so later opens/resumes
     * automatically retry.
     */
    fun checkForUpdateOnce(
        context: Context,
        forceRefresh: Boolean = false,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isLogEdition: Boolean = BuildConfig.LOG_EDITION
    ): AppUpdateInfo? {
        if (!forceRefresh && hasCheckedThisLaunch) {
            return cachedUpdate
        }
        synchronized(checkLock) {
            if (!forceRefresh && hasCheckedThisLaunch) {
                return cachedUpdate
            }

            var checkSucceeded = false
            var resolved: AppUpdateInfo? = null

            // 1. Primary: GitHub Releases REST API
            runCatching {
                val request = Request.Builder()
                    .url(RELEASES_API_URL)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                    .get()
                    .build()

                updateClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body?.string().orEmpty().trim()
                    if (body.startsWith("[") || body.startsWith("{")) {
                        checkSucceeded = true
                        resolved = parseLatestCompatibleRelease(
                            releasesJson = body,
                            currentVersionName = currentVersionName,
                            isLogEdition = isLogEdition
                        )
                    }
                }
            }

            // 2. Fallback: Rate-limit-free GitHub Releases Atom feed + expanded_assets / canonical APK probe
            if (!checkSucceeded) {
                val webResult = checkViaWebFeedFallback(
                    currentVersionName = currentVersionName,
                    isLogEdition = isLogEdition
                )
                if (webResult.succeeded) {
                    checkSucceeded = true
                    resolved = webResult.update
                }
            }

            if (checkSucceeded) {
                cachedUpdate = resolved
                hasCheckedThisLaunch = true
                return resolved
            }
            return cachedUpdate
        }
    }

    private data class FallbackCheckOutcome(
        val succeeded: Boolean,
        val update: AppUpdateInfo?
    )

    private fun checkViaWebFeedFallback(
        currentVersionName: String,
        isLogEdition: Boolean
    ): FallbackCheckOutcome {
        val atomBody = runCatching {
            val req = Request.Builder()
                .url(RELEASES_ATOM_URL)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Accept", "application/atom+xml,application/xml,text/xml")
                .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                .get()
                .build()
            updateClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull()

        if (!atomBody.isNullOrBlank()) {
            val tags = parseAtomReleaseTags(atomBody, isLogEdition = isLogEdition)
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
            if (bestTag == null || bestVersion == null) {
                // Atom feed fetched cleanly and confirmed we are already on the latest release.
                return FallbackCheckOutcome(succeeded = true, update = null)
            }
            val resolvedFromTag = resolveApkAssetForTag(
                tagName = bestTag,
                normalizedVersion = bestVersion,
                isLogEdition = isLogEdition,
                userAgentVersion = currentVersionName
            )
            if (resolvedFromTag != null) {
                return FallbackCheckOutcome(succeeded = true, update = resolvedFromTag)
            }
        }

        // Last-resort Standard fallback: /releases/latest redirect (never picks LOG prerelease/non-latest)
        if (!isLogEdition) {
            val latestRedirectTag = runCatching {
                val req = Request.Builder()
                    .url(RELEASES_LATEST_WEB_URL)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                    .get()
                    .build()
                updateClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val finalPath = resp.request.url.encodedPath
                    val marker = "/releases/tag/"
                    val idx = finalPath.indexOf(marker)
                    if (idx >= 0) {
                        finalPath.substring(idx + marker.length).substringBefore('/').substringBefore('?').trim()
                    } else {
                        null
                    }
                }
            }.getOrNull()

            if (!latestRedirectTag.isNullOrBlank()) {
                val lowerTag = latestRedirectTag.lowercase(Locale.US)
                val isLogTag = lowerTag.startsWith("log-v") || lowerTag.startsWith("log_")
                if (!isLogTag && !lowerTag.endsWith("-pr")) {
                    val ver = normalizeVersionString(latestRedirectTag)
                    if (parseNumericSegments(ver) != null) {
                        if (compareVersions(ver, currentVersionName) <= 0) {
                            return FallbackCheckOutcome(succeeded = true, update = null)
                        }
                        val resolved = resolveApkAssetForTag(
                            tagName = latestRedirectTag,
                            normalizedVersion = ver,
                            isLogEdition = false,
                            userAgentVersion = currentVersionName
                        )
                        if (resolved != null) {
                            return FallbackCheckOutcome(succeeded = true, update = resolved)
                        }
                    }
                }
            }
        }

        return FallbackCheckOutcome(succeeded = false, update = null)
    }

    private fun resolveApkAssetForTag(
        tagName: String,
        normalizedVersion: String,
        isLogEdition: Boolean,
        userAgentVersion: String
    ): AppUpdateInfo? {
        val expandedUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/expanded_assets/$tagName"
        val htmlUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tagName"

        val expandedHtml = runCatching {
            val req = Request.Builder()
                .url(expandedUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", "ZenTV-Updater/$userAgentVersion")
                .get()
                .build()
            updateClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull()

        if (!expandedHtml.isNullOrBlank()) {
            val parsedAsset = parseExpandedAssetsApk(expandedHtml, isLogEdition = isLogEdition)
            if (parsedAsset != null) {
                return AppUpdateInfo(
                    versionName = normalizedVersion,
                    tagName = tagName,
                    assetName = parsedAsset.assetName,
                    assetDownloadUrl = parsedAsset.downloadUrl,
                    releaseHtmlUrl = htmlUrl,
                    assetSizeBytes = parsedAsset.sizeBytes,
                    isLogEdition = isLogEdition
                )
            }
        }

        // Canonical CI filename fallback verified via HEAD request
        val canonicalName = AppUpdateStorage.buildApkFileName(normalizedVersion, isLogEdition)
        val canonicalUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tagName/$canonicalName"
        val verifiedSize = runCatching {
            val headReq = Request.Builder()
                .url(canonicalUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", "ZenTV-Updater/$userAgentVersion")
                .head()
                .build()
            updateClient.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    resp.header("Content-Length")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                } else {
                    -1L
                }
            }
        }.getOrDefault(-1L)

        if (verifiedSize >= 0L) {
            return AppUpdateInfo(
                versionName = normalizedVersion,
                tagName = tagName,
                assetName = canonicalName,
                assetDownloadUrl = canonicalUrl,
                releaseHtmlUrl = htmlUrl,
                assetSizeBytes = verifiedSize,
                isLogEdition = isLogEdition
            )
        }
        return null
    }

    internal data class ParsedExpandedAsset(
        val assetName: String,
        val downloadUrl: String,
        val sizeBytes: Long
    )

    internal fun parseAtomReleaseTags(atomXml: String, isLogEdition: Boolean): List<String> {
        val tagRegex = Regex("""/releases/tag/([^"<\s?]+)""")
        val out = LinkedHashSet<String>()
        for (match in tagRegex.findAll(atomXml)) {
            val rawTag = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (rawTag.isEmpty()) continue
            val lower = rawTag.lowercase(Locale.US)
            if (lower.endsWith("-pr")) continue
            val isLogTag = lower.startsWith("log-v") || lower.startsWith("log_")
            if (isLogTag != isLogEdition) continue
            out.add(rawTag)
        }
        return out.toList()
    }

    internal fun parseExpandedAssetsApk(expandedHtml: String, isLogEdition: Boolean): ParsedExpandedAsset? {
        val hrefRegex = Regex("""href="([^"]*?/releases/download/[^"]+?\.apk)"""", RegexOption.IGNORE_CASE)
        for (match in hrefRegex.findAll(expandedHtml)) {
            val rawHref = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (rawHref.isEmpty()) continue
            val fullUrl = if (rawHref.startsWith("http", ignoreCase = true)) {
                rawHref
            } else {
                "https://github.com$rawHref"
            }
            val assetName = fullUrl.substringAfterLast('/').substringBefore('?').trim()
            if (assetName.isEmpty()) continue
            val lowerName = assetName.lowercase(Locale.US)
            val isLogAsset = lowerName.contains("zentv-log") || lowerName.contains("-log-")
            if (isLogEdition && !isLogAsset) continue
            if (!isLogEdition && isLogAsset) continue

            // Best-effort size extraction near the asset link (e.g. "25.4 MB")
            val tailWindow = expandedHtml.substring(
                match.range.last,
                minOf(expandedHtml.length, match.range.last + 500)
            )
            val sizeBytes = parseHumanSizeToBytes(tailWindow)
            return ParsedExpandedAsset(
                assetName = assetName,
                downloadUrl = fullUrl,
                sizeBytes = sizeBytes
            )
        }
        return null
    }

    private fun parseHumanSizeToBytes(snippet: String): Long {
        val sizeMatch = Regex("""(\d+(?:\.\d+)?)\s*(MB|KB|Bytes)""", RegexOption.IGNORE_CASE).find(snippet)
            ?: return 0L
        val num = sizeMatch.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = sizeMatch.groupValues[2].uppercase(Locale.US)
        return when (unit) {
            "MB" -> (num * 1024.0 * 1024.0).toLong().coerceAtLeast(0L)
            "KB" -> (num * 1024.0).toLong().coerceAtLeast(0L)
            else -> num.toLong().coerceAtLeast(0L)
        }
    }

    internal fun resetForTest() {
        synchronized(checkLock) {
            hasCheckedThisLaunch = false
            cachedUpdate = null
        }
    }

    /**
     * Parses a GitHub Releases JSON payload (either array from `/releases` or single object)
     * and returns the newest compatible release strictly newer than [currentVersionName], or null.
     */
    fun parseLatestCompatibleRelease(
        releasesJson: String,
        currentVersionName: String,
        isLogEdition: Boolean
    ): AppUpdateInfo? {
        val trimmed = releasesJson.trim()
        if (trimmed.isEmpty()) return null

        val releases: List<JSONObject> = when {
            trimmed.startsWith("[") -> {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
                List(arr.length()) { idx -> arr.optJSONObject(idx) }.filterNotNull()
            }
            trimmed.startsWith("{") -> {
                listOfNotNull(runCatching { JSONObject(trimmed) }.getOrNull())
            }
            else -> return null
        }

        var bestCandidate: AppUpdateInfo? = null
        for (releaseObj in releases) {
            val candidate = parseReleaseIfCompatible(
                releaseObj = releaseObj,
                isLogEdition = isLogEdition
            ) ?: continue

            if (compareVersions(candidate.versionName, currentVersionName) <= 0) {
                continue
            }
            val currentBest = bestCandidate
            if (currentBest == null || compareVersions(candidate.versionName, currentBest.versionName) > 0) {
                bestCandidate = candidate
            }
        }
        return bestCandidate
    }

    private fun parseReleaseIfCompatible(
        releaseObj: JSONObject,
        isLogEdition: Boolean
    ): AppUpdateInfo? {
        if (releaseObj.optBoolean("draft", false)) return null
        if (releaseObj.optBoolean("prerelease", false)) return null

        val tagName = releaseObj.optString("tag_name", "").trim()
        if (tagName.isEmpty()) return null
        val lowerTag = tagName.lowercase(Locale.US)
        if (lowerTag.endsWith("-pr")) return null

        val isLogTag = lowerTag.startsWith("log-v") || lowerTag.startsWith("log_")
        if (isLogEdition != isLogTag) return null

        val normalizedVersion = normalizeVersionString(tagName)
        if (parseNumericSegments(normalizedVersion) == null) return null

        val releaseHtmlUrl = releaseObj.optString("html_url", "").trim()
        val assets = releaseObj.optJSONArray("assets")

        var selectedAssetName = ""
        var selectedAssetUrl = ""
        var selectedAssetSize = 0L

        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val downloadUrl = asset.optString("browser_download_url", "").trim()
                if (name.isEmpty() || downloadUrl.isEmpty()) continue
                if (!name.endsWith(".apk", ignoreCase = true)) continue

                val lowerName = name.lowercase(Locale.US)
                val isLogAsset = lowerName.contains("zentv-log") || lowerName.contains("-log-")
                if (isLogEdition && !isLogAsset) continue
                if (!isLogEdition && isLogAsset) continue

                selectedAssetName = name
                selectedAssetUrl = downloadUrl
                selectedAssetSize = asset.optLong("size", 0L).coerceAtLeast(0L)
                break
            }
        }

        if (selectedAssetUrl.isEmpty()) return null

        return AppUpdateInfo(
            versionName = normalizedVersion,
            tagName = tagName,
            assetName = selectedAssetName,
            assetDownloadUrl = selectedAssetUrl,
            releaseHtmlUrl = releaseHtmlUrl,
            assetSizeBytes = selectedAssetSize,
            isLogEdition = isLogEdition
        )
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
