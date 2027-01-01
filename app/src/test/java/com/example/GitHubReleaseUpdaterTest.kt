package com.example

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.VideoPlayerApp
import com.example.data.update.AppUpdateInfo
import com.example.data.update.AppUpdateStorage
import com.example.data.update.ChunkedApkDownloader
import com.example.data.update.GitHubReleaseUpdater
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.dialog.AppUpdateDialog
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitHubReleaseUpdaterTest {

    private val sampleReleasesAtom = """
        <?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Release notes from ZenTV</title>
          <entry>
            <id>tag:github.com,2008:Repository/123456/v1.10</id>
            <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.10"/>
            <title>ZenTV v1.10</title>
            <content type="html">Mentions /releases/tag/v99.9 in release notes — must be ignored!</content>
          </entry>
          <entry>
            <id>tag:github.com,2008:Repository/123456/v1.9</id>
            <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.9"/>
            <title>ZenTV v1.9</title>
          </entry>
          <entry>
            <id>tag:github.com,2008:Repository/123456/log-v1.12</id>
            <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/log-v1.12"/>
            <title>ZenTV LOG v1.12</title>
          </entry>
          <entry>
            <id>tag:github.com,2008:Repository/123456/v99.0-pr</id>
            <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v99.0-pr"/>
            <title>PR Build</title>
          </entry>
        </feed>
    """.trimIndent()

    @Before
    fun setUp() {
        GitHubReleaseUpdater.resetForTest()
    }

    @Test
    fun versionComparison_handlesMultiDigitMinorVersionsCorrectly() {
        assertTrue(GitHubReleaseUpdater.compareVersions("v1.10", "1.9") > 0)
        assertTrue(GitHubReleaseUpdater.compareVersions("log-v1.12", "1.2") > 0)
        assertEquals(0, GitHubReleaseUpdater.compareVersions("v1.10", "1.10"))
        assertTrue(GitHubReleaseUpdater.compareVersions("v1.9", "1.10") < 0)
        assertTrue(GitHubReleaseUpdater.compareVersions("2.0", "1.99") > 0)
    }

    @Test
    fun standardEdition_onlySelectsStandardReleaseAndSkipsLogAndPr() {
        val update = GitHubReleaseUpdater.parseLatestUpdateFromAtom(
            atomXml = sampleReleasesAtom,
            currentVersionName = "1.9",
            isLogEdition = false
        )
        assertNotNull(update)
        assertEquals("1.10", update!!.versionName)
        assertEquals("v1.10", update.tagName)
        assertEquals("ZenTV-v1.10.apk", update.assetName)
        assertEquals(
            "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v1.10/ZenTV-v1.10.apk",
            update.assetDownloadUrl
        )
        assertFalse(update.isLogEdition)
    }

    @Test
    fun logEdition_onlySelectsLogReleaseAndNeverStandardRelease() {
        val update = GitHubReleaseUpdater.parseLatestUpdateFromAtom(
            atomXml = sampleReleasesAtom,
            currentVersionName = "1.10",
            isLogEdition = true
        )
        assertNotNull(update)
        assertEquals("1.12", update!!.versionName)
        assertEquals("log-v1.12", update.tagName)
        assertEquals("ZenTV-LOG-v1.12.apk", update.assetName)
        assertEquals(
            "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/log-v1.12/ZenTV-LOG-v1.12.apk",
            update.assetDownloadUrl
        )
        assertTrue(update.isLogEdition)
    }

    @Test
    fun upToDateEdition_returnsNull() {
        assertNull(
            GitHubReleaseUpdater.parseLatestUpdateFromAtom(
                atomXml = sampleReleasesAtom,
                currentVersionName = "1.10",
                isLogEdition = false
            )
        )
        assertNull(
            GitHubReleaseUpdater.parseLatestUpdateFromAtom(
                atomXml = sampleReleasesAtom,
                currentVersionName = "1.12",
                isLogEdition = true
            )
        )
    }

    @Test
    fun repoUrl_and_v143ToV144_pointToCanonicalZenTvRepo() {
        assertEquals("jamalalhalabi33-max", GitHubReleaseUpdater.REPO_OWNER)
        assertEquals("ZenTV", GitHubReleaseUpdater.REPO_NAME)
        assertEquals(
            "https://github.com/jamalalhalabi33-max/ZenTV/releases.atom",
            GitHubReleaseUpdater.RELEASES_ATOM_URL
        )

        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>tag:github.com,2008:Repository/999/v1.44</id>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.44"/>
                <title>ZenTV v1.44</title>
              </entry>
            </feed>
        """.trimIndent()
        val update = GitHubReleaseUpdater.parseLatestUpdateFromAtom(
            atomXml = atomXml,
            currentVersionName = "1.43",
            isLogEdition = false
        )
        assertNotNull(update)
        assertEquals("1.44", update!!.versionName)
        assertEquals("v1.44", update.tagName)
        assertEquals(
            "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v1.44/ZenTV-v1.44.apk",
            update.assetDownloadUrl
        )
        assertEquals(
            "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.44",
            update.releaseHtmlUrl
        )
    }

    @Test
    fun playerAdapter_placesUpdateRowAtVeryTopOnlyWhenUpdateExists() {
        val context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val players = listOf(
            VideoPlayerApp(
                packageName = "",
                activityName = null,
                label = "Built-in Player",
                icon = null,
                isBuiltIn = true
            )
        )
        var clicked: AppUpdateInfo? = null
        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onUpdateClick = { clicked = it },
            showLoggingRow = false
        )

        adapter.submitData(players, null, availableUpdate = null)
        assertEquals(-1, adapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))

        val info = AppUpdateInfo(
            versionName = "1.5",
            tagName = "v1.5",
            assetName = "ZenTV-v1.5.apk",
            assetDownloadUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v1.5/ZenTV-v1.5.apk",
            releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.5",
            assetSizeBytes = 20_000_000L,
            isLogEdition = false
        )
        adapter.updateAvailableUpdate(info)
        assertEquals(0, adapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))
        assertTrue(adapter.isRowFocusable(0))

        val parent = FrameLayout(context)
        val vh = adapter.createViewHolder(parent, PlayerAdapter.VIEW_TYPE_SETTING_UPDATE)
        adapter.bindViewHolder(vh, 0)

        val title = vh.itemView.findViewById<TextView>(R.id.tv_player_name)
        assertEquals(context.getString(R.string.setting_download_new_version), title.text.toString())

        vh.itemView.performClick()
        assertEquals(info, clicked)
    }

    @Test
    fun appUpdateStorage_verifiesVersionBeforeCleaningOldAndSameVersionApks() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tempDir = Files.createTempDirectory("zentv_update_cleanup").toFile()
        try {
            val olderApk = File(tempDir, "ZenTV-v1.2.apk").apply { writeText("old") }
            val sameApk = File(tempDir, "ZenTV-v1.5.apk").apply { writeText("same") }
            val samePart = File(tempDir, "ZenTV-v1.5.apk.part").apply { writeText("part") }
            val sameMeta = File(tempDir, "ZenTV-v1.5.apk.meta.json").apply { writeText("{}") }
            val newerApk = File(tempDir, "ZenTV-v1.8.apk").apply { writeText("newer") }
            val otherEditionApk = File(tempDir, "ZenTV-LOG-v1.1.apk").apply { writeText("log") }

            val summary = AppUpdateStorage.cleanupOutdatedUpdateApks(
                context = ctx,
                currentVersionName = "1.5",
                isLogEdition = false,
                directoriesOverride = listOf(tempDir)
            )

            assertFalse("Older APK must be deleted", olderApk.exists())
            assertFalse("Same-version APK must be deleted", sameApk.exists())
            assertFalse("Same-version .part must be deleted", samePart.exists())
            assertFalse("Same-version .meta.json must be deleted", sameMeta.exists())
            assertTrue("Newer APK must be kept", newerApk.exists())
            assertTrue("Other edition APK must not be touched", otherEditionApk.exists())
            assertEquals(4, summary.deletedFiles)
            assertEquals(1, summary.keptNewerFiles)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun chunkedApkDownloader_splitsInto8To16RangeChunksAndResumesWithoutRestarting() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        // 768 KB synthetic APK starting with ZIP/APK magic bytes PK\x03\x04
        val totalBytes = 768 * 1024
        val payload = ByteArray(totalBytes) { idx -> ((idx * 31 + 7) % 251).toByte() }
        payload[0] = 0x50
        payload[1] = 0x4B
        payload[2] = 0x03
        payload[3] = 0x04

        assertEquals(8, ChunkedApkDownloader.computeChunkCount(totalBytes.toLong(), ChunkedApkDownloader.NetworkTier.METERED_OR_CELLULAR))
        assertEquals(12, ChunkedApkDownloader.computeChunkCount(8L * 1024 * 1024, ChunkedApkDownloader.NetworkTier.STANDARD_WIFI))
        assertEquals(16, ChunkedApkDownloader.computeChunkCount(24L * 1024 * 1024, ChunkedApkDownloader.NetworkTier.HIGH_SPEED_UNMETERED))

        val rangeRequestsSeen = AtomicInteger(0)
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val failAfterFirstChunks = AtomicBoolean(true)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            reader.readLine() ?: return@use
                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    headers[line.substring(0, idx).trim().lowercase()] =
                                        line.substring(idx + 1).trim()
                                }
                            }
                            val rangeHeader = headers["range"]
                            val out = s.getOutputStream()
                            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                rangeRequestsSeen.incrementAndGet()
                                val spec = rangeHeader.removePrefix("bytes=").split('-')
                                val start = spec[0].toInt()
                                val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(totalBytes - 1) ?: (totalBytes - 1)
                                if (failAfterFirstChunks.get() && start > totalBytes / 2) {
                                    out.write("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                    return@use
                                }
                                val sliceLen = (end - start + 1).coerceAtLeast(0)
                                out.write(
                                    ("HTTP/1.1 206 Partial Content\r\n" +
                                        "Accept-Ranges: bytes\r\n" +
                                        "ETag: \"v1.9-test\"\r\n" +
                                        "Content-Range: bytes $start-$end/$totalBytes\r\n" +
                                        "Content-Length: $sliceLen\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray()
                                )
                                out.write(payload, start, sliceLen)
                                out.flush()
                            } else {
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Length: $totalBytes\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(payload)
                                out.flush()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val tempDir = Files.createTempDirectory("zentv_dl_test").toFile()
        try {
            val targetApk = File(tempDir, "ZenTV-v1.9.apk")
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val downloader = ChunkedApkDownloader(ctx, client)
            val url = "http://127.0.0.1:$port/ZenTV-v1.9.apk"

            // Phase 1: Interrupt midway via simulated 503 on upper chunks -> saves .part & .meta.json
            val firstAttempt = downloader.download(url, targetApk, totalBytes.toLong()) {}
            assertEquals(ChunkedApkDownloader.Status.FAILED, firstAttempt.status)
            assertTrue("Partial progress > 0 must be preserved for resume", firstAttempt.downloadedBytes > 0L)
            assertTrue(downloader.hasPartialDownload(targetApk))
            val savedResume = downloader.readResumableProgress(targetApk)
            assertNotNull(savedResume)
            assertTrue(savedResume!!.downloadedBytes > 0L)

            // Phase 2: Recover & resume remaining chunks without restarting
            failAfterFirstChunks.set(false)
            val secondAttempt = downloader.download(url, targetApk, totalBytes.toLong()) {}
            assertEquals(ChunkedApkDownloader.Status.COMPLETED, secondAttempt.status)
            assertTrue(targetApk.exists())
            assertFalse(AppUpdateStorage.getPartFile(targetApk).exists())
            assertFalse(AppUpdateStorage.getMetaFile(targetApk).exists())
            assertTrue(rangeRequestsSeen.get() >= ChunkedApkDownloader.MIN_CHUNKS)
            assertArrayEquals(payload, targetApk.readBytes())
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adaptiveConnectionController_scalesDownOnErrorsAndUpOnThroughput() {
        val controller = ChunkedApkDownloader.AdaptiveConnectionController(
            initialTier = ChunkedApkDownloader.NetworkTier.HIGH_SPEED_UNMETERED,
            totalChunks = 16
        )
        assertEquals(16, controller.targetConcurrency())
        controller.recordTransientFailure()
        assertEquals(8, controller.targetConcurrency())
        controller.recordTransientFailure()
        assertEquals(4, controller.targetConcurrency())

        controller.recordSample(4_000_000L)
        controller.recordSample(4_000_000L)
        assertEquals(6, controller.targetConcurrency())
        controller.recordChunkSuccess()
        controller.recordChunkSuccess()
        assertEquals(7, controller.targetConcurrency())
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-port")
    fun appUpdateDialog_portrait_showsInstallDirectlyWhenVerifiedApkAlreadyDownloaded() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        val update = AppUpdateInfo(
            versionName = "99.5",
            tagName = "v99.5",
            assetName = "ZenTV-v99.5.apk",
            assetDownloadUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v99.5/ZenTV-v99.5.apk",
            releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v99.5",
            assetSizeBytes = 1024L,
            isLogEdition = false
        )
        val readyFile = AppUpdateStorage.resolveTargetApkFile(activity, update).apply {
            parentFile?.mkdirs()
            val bytes = ByteArray(1024)
            bytes[0] = 0x50; bytes[1] = 0x4B; bytes[2] = 0x03; bytes[3] = 0x04
            writeBytes(bytes)
        }
        AppUpdateStorage.getPartFile(readyFile).delete()

        var installedFile: File? = null
        val sheet = AppUpdateDialog(
            context = activity,
            updateInfo = update,
            currentVersionName = "1.0",
            installerLauncher = { _, f ->
                installedFile = f
                ChunkedApkDownloader.InstallLaunchResult.LAUNCHED
            }
        )
        try {
            sheet.show()
            sheet.awaitStorageProbeForTest()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = sheet.getDialogForTest()
            assertTrue(dialog.isShowing)
            val window = dialog.window!!
            assertEquals(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, window.attributes.gravity)

            val title = dialog.findViewById<TextView>(R.id.tv_update_dialog_title)
            val btnPrimary = dialog.findViewById<Button>(R.id.btn_update_download)
            val pb = dialog.findViewById<ProgressBar>(R.id.pb_update_progress)

            assertEquals(activity.getString(R.string.update_dialog_title_ready), title.text.toString())
            assertEquals(activity.getString(R.string.update_dialog_action_install), btnPrimary.text.toString())
            assertEquals(View.VISIBLE, pb.visibility)
            assertEquals(100, pb.progress)

            btnPrimary.performClick()
            assertEquals(readyFile.absolutePath, installedFile?.absolutePath)
            assertFalse(dialog.isShowing)
            assertNull("No browser ACTION_VIEW should ever be launched", shadowOf(activity).nextStartedActivity)
        } finally {
            readyFile.delete()
        }
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun appUpdateDialog_landscape_fitsViewportWithoutOverflow() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        val update = AppUpdateInfo(
            versionName = "1.8",
            tagName = "log-v1.8",
            assetName = "ZenTV-LOG-v1.8.apk",
            assetDownloadUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/log-v1.8/ZenTV-LOG-v1.8.apk",
            releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/log-v1.8",
            assetSizeBytes = 25_000_000L,
            isLogEdition = true
        )
        val sheet = AppUpdateDialog(
            context = activity,
            updateInfo = update,
            currentVersionName = "1.7"
        )
        sheet.show()
        val dialog = sheet.getDialogForTest()
        assertTrue(dialog.isShowing)
        val window = dialog.window!!
        assertEquals(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, window.attributes.gravity)
        assertTrue(window.attributes.width <= activity.resources.displayMetrics.widthPixels)
        dialog.dismiss()
    }

    @Test
    fun manifest_declaresRequestInstallPackagesAndFileProviderForBuiltInInstaller() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_PROVIDERS
        )
        val permissions = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertTrue(
            "Built-in GitHub updater requires REQUEST_INSTALL_PACKAGES",
            permissions.contains("android.permission.REQUEST_INSTALL_PACKAGES")
        )
        val providers = pkgInfo.providers?.map { it.authority }.orEmpty()
        assertTrue(
            "Built-in installer requires FileProvider authority",
            providers.contains("${context.packageName}.fileprovider")
        )
    }

    @Test
    fun parseAtomReleaseTags_separatesStandardFromLogAndSkipsPr() {
        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.41"/>
              </entry>
              <entry>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/log-v1.42"/>
              </entry>
              <entry>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.43-pr"/>
              </entry>
              <entry>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.40"/>
              </entry>
            </feed>
        """.trimIndent()

        val standardTags = GitHubReleaseUpdater.parseAtomReleaseTags(atomXml, isLogEdition = false)
        assertEquals(listOf("v1.41", "v1.40"), standardTags)

        val logTags = GitHubReleaseUpdater.parseAtomReleaseTags(atomXml, isLogEdition = true)
        assertEquals(listOf("log-v1.42"), logTags)
    }

    @Test
    fun singleSystemAtomCheck_usesOneRequestAndRetriesAfterTransientFailure() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val requestCount = AtomicInteger(0)
        val shouldFail = AtomicBoolean(true)
        val atomBody = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.41"/>
              </entry>
            </feed>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            requestCount.incrementAndGet()
                            val out = s.getOutputStream()
                            if (shouldFail.get()) {
                                out.write("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Type: application/atom+xml\r\nContent-Length: ${atomBody.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(atomBody)
                            }
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val feedUrl = "http://127.0.0.1:$port/releases.atom"

            // First call fails transiently -> must NOT lock out future retries
            val first = GitHubReleaseUpdater.checkForUpdateOnce(
                context = ctx,
                currentVersionName = "1.40",
                isLogEdition = false,
                feedUrlOverride = feedUrl,
                clientOverride = client
            )
            assertNull(first)
            assertFalse(GitHubReleaseUpdater.hasCheckedSuccessfully())
            assertEquals(1, requestCount.get())

            // Second call succeeds in exactly ONE HTTP request and caches v1.41
            shouldFail.set(false)
            val second = GitHubReleaseUpdater.checkForUpdateOnce(
                context = ctx,
                currentVersionName = "1.40",
                isLogEdition = false,
                feedUrlOverride = feedUrl,
                clientOverride = client
            )
            assertNotNull(second)
            assertEquals("1.41", second!!.versionName)
            assertTrue(GitHubReleaseUpdater.hasCheckedSuccessfully())
            assertEquals(2, requestCount.get())

            // Third call uses cached result with zero extra network requests
            val third = GitHubReleaseUpdater.checkForUpdateOnce(
                context = ctx,
                currentVersionName = "1.40",
                isLogEdition = false,
                feedUrlOverride = feedUrl,
                clientOverride = client
            )
            assertEquals("1.41", third!!.versionName)
            assertEquals(2, requestCount.get())
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun updaterState_startsUncheckedAndResetsCleanly() {
        assertFalse(GitHubReleaseUpdater.hasCheckedSuccessfully())
        assertNull(GitHubReleaseUpdater.getCachedUpdate())
        GitHubReleaseUpdater.resetForTest()
        assertFalse(GitHubReleaseUpdater.hasCheckedSuccessfully())
    }

    @Test
    fun matchLogoContourStroke_appliesOnlyToDarkMonochromeLogosAndLeavesBrightCrestsUntouched() {
        fun makeCircleBitmap(size: Int, outerR: Int, outerColor: Int, innerR: Int = 0, innerColor: Int = 0): android.graphics.Bitmap {
            val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val px = IntArray(size * size)
            val c = size / 2
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val d2 = (x - c) * (x - c) + (y - c) * (y - c)
                    if (innerR > 0 && d2 <= innerR * innerR) {
                        px[y * size + x] = innerColor
                    } else if (d2 <= outerR * outerR) {
                        px[y * size + x] = outerColor
                    }
                }
            }
            bmp.setPixels(px, 0, size, 0, 0, size, size)
            return bmp
        }

        // 1. Dark navy silhouette on transparent background (like Tottenham Hotspur)
        val navyColor = android.graphics.Color.rgb(19, 34, 87)
        val darkBmp = makeCircleBitmap(size = 128, outerR = 34, outerColor = navyColor)

        assertTrue(
            "Dark navy crest on transparent bg must receive light contour stroke",
            com.example.data.image.TvImageLoader.needsLightContourStroke(darkBmp)
        )

        val stroked = com.example.data.image.TvImageLoader.addWhiteOuterStroke(darkBmp)
        assertTrue(stroked.width > darkBmp.width)
        assertTrue(stroked.height > darkBmp.height)
        // 2px above the navy circle's top edge (y=30) must be bright opaque white contour
        val pad = (stroked.width - darkBmp.width) / 2
        val edgeHaloPx = stroked.getPixel(pad + 64, pad + 28)
        assertTrue("Contour halo must be opaque", android.graphics.Color.alpha(edgeHaloPx) > 180)
        assertTrue("Contour halo must be bright white", android.graphics.Color.red(edgeHaloPx) > 220)
        assertTrue("Contour halo must be bright white", android.graphics.Color.green(edgeHaloPx) > 220)
        assertTrue("Contour halo must be bright white", android.graphics.Color.blue(edgeHaloPx) > 220)
        // Original dark interior must be preserved untouched
        val centerPx = stroked.getPixel(pad + 64, pad + 64)
        assertEquals(navyColor, centerPx)
        // Far outer corner must remain completely transparent
        assertEquals(0, android.graphics.Color.alpha(stroked.getPixel(0, 0)))
        darkBmp.recycle()
        stroked.recycle()

        // 2. Colorful crest with bright white outer border (like Blackburn / Brighton / Man City)
        val brightBorderBmp = makeCircleBitmap(
            size = 128,
            outerR = 44,
            outerColor = android.graphics.Color.WHITE,
            innerR = 34,
            innerColor = android.graphics.Color.rgb(0, 87, 184)
        )

        assertFalse(
            "White-bordered colorful crest must NOT receive an extra contour stroke",
            com.example.data.image.TvImageLoader.needsLightContourStroke(brightBorderBmp)
        )
        brightBorderBmp.recycle()
    }

    @Test
    fun favoriteCategoryBar_recoversFromShrunkScaleImmediatelyOnClick() {
        val context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        var clicked = false
        val adapter = com.example.ui.adapter.FavoritesAdapter(
            onCategoryClick = { clicked = true },
            onCategoryLongClick = {},
            onChannelClick = { _, _ -> },
            onChannelToggleFavorite = { _, _ -> }
        )
        val cat = com.example.data.model.FavoriteCategory(
            id = "cat_1",
            playlistId = "pl_1",
            playlistName = "Main",
            categoryName = "Sports",
            isAllChannels = false,
            channelCount = 12,
            createdAt = 1_700_000_000_000L,
            displayName = "Sports"
        )
        adapter.submitList(listOf(com.example.ui.adapter.FavoriteListItem.CategoryItem(cat, "Sports")))
        shadowOf(Looper.getMainLooper()).idle()

        val parent = FrameLayout(context)
        val vh = adapter.onCreateViewHolder(parent, com.example.ui.adapter.FavoritesAdapter.VIEW_TYPE_CATEGORY)
        adapter.onBindViewHolder(vh, 0)

        // Simulate card left mid-squish from press/D-pad down
        vh.itemView.scaleX = 0.96f
        vh.itemView.scaleY = 0.96f
        vh.itemView.performClick()

        assertTrue(clicked)
        assertEquals(1.0f, vh.itemView.scaleX, 0.001f)
        assertEquals(1.0f, vh.itemView.scaleY, 0.001f)
    }

    @Test
    fun atomFailure_fallsBackToReleasesJsonApiAndExtractsRealAssetMetadata() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val atomHits = AtomicInteger(0)
        val apiHits = AtomicInteger(0)
        val releasesJson = """
            [
              {
                "tag_name": "v1.99",
                "draft": true,
                "html_url": "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.99",
                "assets": []
              },
              {
                "tag_name": "log-v1.80",
                "draft": false,
                "html_url": "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/log-v1.80",
                "assets": [
                  {
                    "name": "ZenTV-LOG-v1.80.apk",
                    "browser_download_url": "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/log-v1.80/ZenTV-LOG-v1.80.apk",
                    "size": 24000000
                  }
                ]
              },
              {
                "tag_name": "v1.55",
                "draft": false,
                "html_url": "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.55",
                "assets": [
                  {
                    "name": "ZenTV-universal-v1.55.apk",
                    "browser_download_url": "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v1.55/ZenTV-universal-v1.55.apk",
                    "size": 21500123
                  }
                ]
              }
            ]
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = s.getOutputStream()
                            if (reqLine.contains("/releases.atom")) {
                                atomHits.incrementAndGet()
                                out.write("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                apiHits.incrementAndGet()
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${releasesJson.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(releasesJson)
                            }
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val update = GitHubReleaseUpdater.checkForUpdateOnce(
                context = ctx,
                currentVersionName = "1.40",
                isLogEdition = false,
                feedUrlOverride = "http://127.0.0.1:$port/releases.atom",
                apiFallbackUrlOverride = "http://127.0.0.1:$port/api/releases",
                clientOverride = client
            )
            assertEquals(1, atomHits.get())
            assertEquals(1, apiHits.get())
            assertTrue(GitHubReleaseUpdater.hasCheckedSuccessfully())
            assertNotNull(update)
            assertEquals("1.55", update!!.versionName)
            assertEquals("v1.55", update.tagName)
            assertEquals("ZenTV-universal-v1.55.apk", update.assetName)
            assertEquals(21500123L, update.assetSizeBytes)
            assertFalse(update.isLogEdition)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun chunkedApkDownloader_probeFallsBackToSingleStreamOnHttp405() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val server = ServerSocket(0)
        val port = server.localPort
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                            reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = s.getOutputStream()
                            out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val downloader = ChunkedApkDownloader(ctx, client)
            val probe = downloader.probeRemoteFile("http://127.0.0.1:$port/ZenTV-v1.55.apk", 12345L)
            assertFalse(probe.supportsRanges)
            assertEquals(12345L, probe.totalBytes)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun manifest_queriesIncludeApkPackageInstallerIntents() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""application/vnd.android.package-archive"""))
        assertTrue(manifest.contains("""android.intent.action.INSTALL_PACKAGE"""))
    }
}

