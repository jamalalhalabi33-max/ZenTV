package com.example.data.update

import android.content.Context
import com.example.BuildConfig
import com.example.data.network.NetworkClients
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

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
 * Lightweight, single-shot GitHub Releases update checker for ZenTV.
 *
 * Performs a single bounded JSON GET against the repository's Releases API
 * during splash warmup (no WebView or background browser process), cleanly
 * separates Standard (`v*` / `ZenTV-v*.apk`) from LOG (`log-v*` / `ZenTV-LOG-v*.apk`)
 * releases, and compares numeric version segments rather than raw strings.
 */
object GitHubReleaseUpdater {

    const val RELEASES_API_URL =
        "https://api.github.com/repos/jamalalhalabi33-max/zentv-final/releases?per_page=20"

    @Volatile
    private var hasCheckedThisLaunch: Boolean = false

    @Volatile
    private var cachedUpdate: AppUpdateInfo? = null

    private val checkLock = Any()

    fun getCachedUpdate(): AppUpdateInfo? = cachedUpdate

    /**
     * Checks GitHub Releases at most once per app process launch unless [forceRefresh] is true.
     * Always safe to call from `Dispatchers.IO`; swallows transient network/JSON failures.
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
            val result = runCatching {
                val request = Request.Builder()
                    .url(RELEASES_API_URL)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "ZenTV-Updater/${currentVersionName}")
                    .get()
                    .build()

                NetworkClients.epgClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) return@use null
                    parseLatestCompatibleRelease(
                        releasesJson = body,
                        currentVersionName = currentVersionName,
                        isLogEdition = isLogEdition
                    )
                }
            }.getOrNull()

            cachedUpdate = result
            hasCheckedThisLaunch = true
            return result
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

        val effectiveUrl = selectedAssetUrl.ifEmpty { releaseHtmlUrl }
        if (effectiveUrl.isEmpty()) return null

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
