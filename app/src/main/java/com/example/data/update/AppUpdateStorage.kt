package com.example.data.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.example.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.util.Locale

data class ParsedUpdateArtifact(
    val versionName: String,
    val isLogEdition: Boolean,
    val kind: Kind
) {
    enum class Kind { APK, PART, META }
}

data class CleanupSummary(
    val scannedFiles: Int,
    val deletedFiles: Int,
    val keptNewerFiles: Int
)

/**
 * Resolves the dedicated `ZenTV` update directory outside any `Android/` app-scoped folder,
 * generates canonical edition-aware filenames (`ZenTV-vX.Y.apk` / `ZenTV-LOG-vX.Y.apk`),
 * and safely cleans up same-version or older APKs during splash warmup.
 */
object AppUpdateStorage {

    const val FOLDER_NAME = "ZenTV"
    private val ARTIFACT_NAME_REGEX = Regex(
        """^ZenTV-(LOG-)?v?([0-9]+(?:\.[0-9]+)*)(?:\.apk(\.part|\.meta\.json)?)?$""",
        RegexOption.IGNORE_CASE
    )

    fun buildApkFileName(versionName: String, isLogEdition: Boolean): String {
        val cleanVersion = GitHubReleaseUpdater.normalizeVersionString(versionName)
            .ifBlank { versionName.trim() }
        val prefix = if (isLogEdition) "ZenTV-LOG-v" else "ZenTV-v"
        return "$prefix$cleanVersion.apk"
    }

    fun getPartFile(apkFile: File): File = File(apkFile.parentFile, "${apkFile.name}.part")

    fun getMetaFile(apkFile: File): File = File(apkFile.parentFile, "${apkFile.name}.meta.json")

    /**
     * Returns candidate `ZenTV` directories NOT inside `Android/`, falling back to internal `filesDir/ZenTV`
     * only if public storage is blocked on scoped-storage Android 11+ builds.
     */
    fun getCandidateUpdateDirectories(context: Context): List<File> {
        val out = LinkedHashMap<String, File>()
        runCatching {
            Environment.getExternalStorageDirectory()?.let { extRoot ->
                val dir = File(extRoot, FOLDER_NAME)
                if (!isInsideAndroidFolder(dir)) out[dir.absolutePath] = dir
            }
        }
        runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.let { downloads ->
                val dir = File(downloads, FOLDER_NAME)
                if (!isInsideAndroidFolder(dir)) out[dir.absolutePath] = dir
            }
        }
        runCatching {
            val internal = File(context.filesDir, FOLDER_NAME)
            out[internal.absolutePath] = internal
        }.onFailure {
            runCatching {
                val fallback = File(context.cacheDir, FOLDER_NAME)
                out[fallback.absolutePath] = fallback
            }
        }
        return out.values.toList()
    }

    fun resolveWritableUpdateDir(context: Context): File {
        for (dir in getCandidateUpdateDirectories(context)) {
            if (isDirectoryWritable(dir)) {
                return dir
            }
        }
        return runCatching {
            File(context.filesDir, FOLDER_NAME).apply { mkdirs() }
        }.getOrElse {
            File(context.cacheDir, FOLDER_NAME).apply { runCatching { mkdirs() } }
        }
    }

    fun resolveTargetApkFile(context: Context, updateInfo: AppUpdateInfo): File {
        val fileName = buildApkFileName(updateInfo.versionName, updateInfo.isLogEdition)
        // Prefer an existing resumable/complete directory first so resumes always hit the same file.
        for (dir in getCandidateUpdateDirectories(context)) {
            val candidate = File(dir, fileName)
            val part = getPartFile(candidate)
            if ((candidate.exists() || part.exists()) && isDirectoryWritable(dir)) {
                return candidate
            }
        }
        return File(resolveWritableUpdateDir(context), fileName)
    }

    fun findVerifiedReadyApk(context: Context, updateInfo: AppUpdateInfo): File? {
        val fileName = buildApkFileName(updateInfo.versionName, updateInfo.isLogEdition)
        for (dir in getCandidateUpdateDirectories(context)) {
            val candidate = File(dir, fileName)
            val part = getPartFile(candidate)
            if (candidate.exists() && !part.exists() && isValidApkFile(candidate, updateInfo.assetSizeBytes)) {
                return candidate
            }
        }
        return null
    }

    fun parseUpdateArtifactName(fileName: String): ParsedUpdateArtifact? {
        val trimmed = fileName.trim()
        val match = ARTIFACT_NAME_REGEX.matchEntire(trimmed) ?: return null
        val suffix = match.groupValues[3].lowercase(Locale.US)
        if (!trimmed.lowercase(Locale.US).contains(".apk")) return null
        val isLog = match.groupValues[1].isNotEmpty()
        val version = match.groupValues[2]
        val kind = when (suffix) {
            ".part" -> ParsedUpdateArtifact.Kind.PART
            ".meta.json" -> ParsedUpdateArtifact.Kind.META
            else -> ParsedUpdateArtifact.Kind.APK
        }
        return ParsedUpdateArtifact(versionName = version, isLogEdition = isLog, kind = kind)
    }

    /**
     * Cleans outdated or already-installed update APKs (and their stale resume artifacts)
     * in all `ZenTV` update folders during splash warmup.
     *
     * Always verifies the artifact version BEFORE deleting:
     * - version <= currentVersionName -> deleted
     * - version > currentVersionName  -> kept
     */
    fun cleanupOutdatedUpdateApks(
        context: Context,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        isLogEdition: Boolean = BuildConfig.LOG_EDITION,
        directoriesOverride: List<File>? = null
    ): CleanupSummary {
        val dirs = directoriesOverride ?: getCandidateUpdateDirectories(context)
        var scanned = 0
        var deleted = 0
        var kept = 0

        for (dir in dirs) {
            val files = runCatching {
                if (!dir.exists() || !dir.isDirectory) return@runCatching null
                dir.listFiles()
            }.getOrNull() ?: continue
            for (file in files) {
                runCatching {
                    if (!file.isFile) return@runCatching
                    scanned++
                    val artifact = parseUpdateArtifactName(file.name) ?: return@runCatching
                    if (artifact.isLogEdition != isLogEdition) return@runCatching

                    var effectiveVersion = artifact.versionName
                    if (artifact.kind == ParsedUpdateArtifact.Kind.APK) {
                        val archiveVersion = readApkArchiveVersion(context, file)
                        if (!archiveVersion.isNullOrBlank() &&
                            GitHubReleaseUpdater.compareVersions(archiveVersion, effectiveVersion) > 0
                        ) {
                            effectiveVersion = archiveVersion
                        }
                    }

                    val cmp = GitHubReleaseUpdater.compareVersions(effectiveVersion, currentVersionName)
                    if (cmp <= 0) {
                        if (runCatching { file.delete() }.getOrDefault(false)) {
                            deleted++
                        }
                    } else {
                        kept++
                    }
                }
            }
        }
        return CleanupSummary(scannedFiles = scanned, deletedFiles = deleted, keptNewerFiles = kept)
    }

    internal fun isValidApkFile(file: File, expectedSizeBytes: Long = 0L): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 4L) return false
        if (expectedSizeBytes > 0L && file.length() != expectedSizeBytes) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val magic = ByteArray(4)
                if (fis.read(magic) < 4) return@use false
                // ZIP/APK local file header signature: 0x50 0x4B 0x03 0x04 ("PK\u0003\u0004")
                magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte() &&
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun readApkArchiveVersion(context: Context, apkFile: File): String? {
        if (!isValidApkFile(apkFile)) return null
        return runCatching {
            val pm = context.packageManager ?: return@runCatching null
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            } ?: return@runCatching null
            val expectedPkg = context.packageName
            if (!expectedPkg.isNullOrBlank() && info.packageName != expectedPkg) {
                return@runCatching null
            }
            info.versionName?.let { GitHubReleaseUpdater.normalizeVersionString(it) }
        }.getOrNull()
    }

    private fun isInsideAndroidFolder(dir: File): Boolean {
        val norm = dir.absolutePath.replace('\\', '/').lowercase(Locale.US)
        return norm.contains("/android/") || norm.endsWith("/android")
    }

    private fun isDirectoryWritable(dir: File): Boolean {
        return runCatching {
            if (!dir.exists() && !dir.mkdirs()) return@runCatching false
            if (!dir.isDirectory) return@runCatching false
            val probe = File(dir, ".zentv_write_probe")
            try {
                probe.writeText("ok")
                probe.exists()
            } finally {
                runCatching { probe.delete() }
            }
        }.getOrDefault(false)
    }
}
