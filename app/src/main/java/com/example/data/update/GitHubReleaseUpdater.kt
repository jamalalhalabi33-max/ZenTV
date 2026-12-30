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

    @Volatile
    private var hasCheckedThisLaunch: Boolean = false

    @Volatile
    private var cachedUpdate: AppUpdateInfo? = null

    private val checkLock = Any()

    private val updateClient: OkHttpClient by lazy {
        NetworkClients.epgClient.newBuilder()
            .dns(okhttp3.Dns.SYSTEM)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun getCachedUpdate(): AppUpdateInfo? = cachedUpdate

    fun hasCheckedSuccessfully(): Boolean = hasCheckedThisLaunch

    /**
     * Checks the repository's `releases.atom` feed once per successful check in this process
     * launch unless [forceRefresh] is true. Transient network failures never lock out retries.
     */
    fun checkForUpdateOnce(
        context: Context,
        forceRefresh: Boolean = false,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isLogEdition: Boolean = BuildConfig.LOG_EDITION,
        feedUrlOverride: String? = null,
        clientOverride: OkHttpClient? = null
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

            val outcome = runCatching {
                val request = Request.Builder()
                    .url(targetUrl)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("User-Agent", "ZenTV-Updater/$currentVersionName")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w("ZenTV", "Update check HTTP ${response.code} for $targetUrl")
                        return@use null
                    }
                    val xml = response.body?.string().orEmpty()
                    if (!xml.contains("<feed", ignoreCase = true) &&
                        !xml.contains("<entry", ignoreCase = true)
                    ) {
                        Log.w("ZenTV", "Update check returned non-Atom body for $targetUrl")
                        return@use null
                    }
                    parseLatestUpdateFromAtom(
                        atomXml = xml,
                        currentVersionName = currentVersionName,
                        isLogEdition = isLogEdition
                    ) to true
                }
            }.onFailure { err ->
                Log.w("ZenTV", "Update check failed for $targetUrl: ${err.message}")
            }.getOrNull()

            if (outcome != null && outcome.second) {
                cachedUpdate = outcome.first
                hasCheckedThisLaunch = true
                return outcome.first
            }
            return cachedUpdate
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
            val rawTag = ENTRY_LINK_TAG_REGEX.find(entryXml)?.groupValues?.getOrNull(1)?.trim()
                ?: ENTRY_ID_TAG_REGEX.find(entryXml)?.groupValues?.getOrNull(1)?.trim()
                ?: continue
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
