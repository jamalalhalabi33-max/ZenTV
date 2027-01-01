package com.example

import android.app.Activity
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.VideoPlayerApp
import com.example.data.update.AppUpdateInfo
import com.example.data.update.AppUpdateStorage
import com.example.data.update.ChunkedApkDownloader
import com.example.data.update.GitHubReleaseUpdater
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.dialog.AppUpdateDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-television")
class TvAppUpdateCrashRegressionTest {

    private val sampleUpdate = AppUpdateInfo(
        versionName = "99.9",
        tagName = "v99.9",
        assetName = "ZenTV-v99.9.apk",
        assetDownloadUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v99.9/ZenTV-v99.9.apk",
        releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v99.9",
        assetSizeBytes = 20_000_000L,
        isLogEdition = false
    )

    @Before
    fun setUp() {
        GitHubReleaseUpdater.resetForTest()
    }

    @After
    fun tearDown() {
        GitHubReleaseUpdater.resetForTest()
    }

    @Test
    fun playerAdapter_updateBarDeferredDuringComputingLayoutWithoutDesync() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        val adapter = PlayerAdapter(onPlayerSelected = {})
        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            this.adapter = adapter
        }
        activity.setContentView(rv)
        val players = listOf(
            VideoPlayerApp(label = "Built-in", packageName = "builtin", activityName = "", icon = null, isBuiltIn = true),
            VideoPlayerApp(label = "System Default", packageName = "", activityName = "", icon = null, isSystemDefault = true)
        )
        adapter.submitData(players, currentPrefPackage = null, availableUpdate = null)
        rv.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(960, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(540, android.view.View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 960, 540)
        val ctx = activity

        // Simulate RecyclerView mid-layout state when GitHub update arrives on TV.
        val field = RecyclerView::class.java.getDeclaredField("mLayoutOrScrollCounter")
        field.isAccessible = true
        field.setInt(rv, 1)
        try {
            adapter.updateAvailableUpdate(sampleUpdate, ctx)
            // Must NOT mutate items out from under RecyclerView while layout is active.
            assertEquals(-1, adapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))
        } finally {
            field.setInt(rv, 0)
        }

        // Once layout settles, the deferred rebuild lands cleanly with the update bar at row 0.
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, adapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))
        // Out-of-bounds calls must safely no-op instead of throwing IndexOutOfBoundsException.
        assertEquals(PlayerAdapter.VIEW_TYPE_PLAYER, adapter.getItemViewType(999))
    }

    @Test
    fun appUpdateStorage_cleanupSkipsInvalidApkWithoutThrowing() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tempDir = Files.createTempDirectory("zentv_tv_corrupt_apk").toFile()
        try {
            val corruptOld = File(tempDir, "ZenTV-v1.0.apk").apply { writeText("not-a-zip-header") }
            val corruptNew = File(tempDir, "ZenTV-v99.0.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

            val summary = AppUpdateStorage.cleanupOutdatedUpdateApks(
                context = ctx,
                currentVersionName = "2.0",
                isLogEdition = false,
                directoriesOverride = listOf(tempDir)
            )
            assertFalse(corruptOld.exists())
            assertTrue(corruptNew.exists())
            assertEquals(1, summary.deletedFiles)
            assertEquals(1, summary.keptNewerFiles)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun appUpdateDialog_tvApi28_opensHandlesDismissAndFinishingActivitySafely() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_ZenTV)
        (activity.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.let {
            shadowOf(it).currentModeType = Configuration.UI_MODE_TYPE_TELEVISION
        }

        val sheet = AppUpdateDialog(
            context = activity,
            updateInfo = sampleUpdate,
            currentVersionName = "1.0"
        )
        sheet.show()
        sheet.awaitStorageProbeForTest()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = sheet.getDialogForTest()
        assertTrue(dialog.isShowing)
        val btnPrimary = dialog.findViewById<Button>(R.id.btn_update_download)
        val tvTitle = dialog.findViewById<TextView>(R.id.tv_update_dialog_title)
        assertNotNull(btnPrimary)
        assertNotNull(tvTitle)

        // Dismiss must shut down executor cleanly without throwing on subsequent clicks.
        dialog.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        btnPrimary.performClick()
        assertEquals(ChunkedApkDownloader.Status.IDLE, sheet.getCurrentStatusForTest())

        // Opening against a finishing activity must safely no-op without BadTokenException.
        activity.finish()
        var dismissedOnBlockedShow = false
        val blockedSheet = AppUpdateDialog(
            context = activity,
            updateInfo = sampleUpdate,
            currentVersionName = "1.0",
            onDismissed = { dismissedOnBlockedShow = true }
        )
        blockedSheet.show()
        assertFalse(blockedSheet.isShowing())
        assertFalse(dismissedOnBlockedShow)
    }

    @Test
    fun chunkedApkDownloader_capsWorkerPoolOnLowRamTvAndFailsGracefullyOnBadPath() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setIsLowRamDevice(true)

        assertEquals(4, ChunkedApkDownloader.computeMaxWorkerPoolSize(ctx, 16))
        assertEquals(3, ChunkedApkDownloader.computeMaxWorkerPoolSize(ctx, 3))

        val tempDir = Files.createTempDirectory("zentv_tv_bad_path").toFile()
        try {
            // Create a regular file where parent directory is expected so mkdirs/write fails.
            val blockingFile = File(tempDir, "not_a_dir").apply { writeText("x") }
            val impossibleApk = File(blockingFile, "ZenTV-v99.9.apk")
            val downloader = ChunkedApkDownloader(ctx)
            val result = downloader.download(
                downloadUrl = "http://127.0.0.1:1/ZenTV-v99.9.apk",
                targetApkFile = impossibleApk,
                expectedSizeBytes = 1024L
            ) {}
            assertEquals(ChunkedApkDownloader.Status.FAILED, result.status)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mainActivity_tvApi28_withAvailableUpdateInCache_launchesWithoutCrash() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        (ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.let {
            shadowOf(it).currentModeType = Configuration.UI_MODE_TYPE_TELEVISION
        }
        val field = GitHubReleaseUpdater::class.java.getDeclaredField("cachedUpdate")
        field.isAccessible = true
        field.set(GitHubReleaseUpdater, sampleUpdate)
        val checkedField = GitHubReleaseUpdater::class.java.getDeclaredField("hasCheckedThisLaunch")
        checkedField.isAccessible = true
        checkedField.setBoolean(GitHubReleaseUpdater, true)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val rvPlayers = activity.findViewById<RecyclerView>(R.id.rv_players)
        assertNotNull(rvPlayers)
        val playerAdapter = rvPlayers.adapter as PlayerAdapter
        assertEquals(0, playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))

        controller.pause().stop().destroy()
    }

    @Test
    fun releasesJsonParser_capsIterationSafelyForLargeArrays() {
        val items = (1..80).joinToString(",") { i ->
            val v = if (i <= 50) "1.$i" else "99.$i"
            """{"tag_name":"v$v","draft":false,"html_url":"https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v$v","assets":[]}"""
        }
        val json = "[$items]"
        val parsed = GitHubReleaseUpdater.parseLatestUpdateFromReleasesJson(
            json = json,
            currentVersionName = "1.0",
            isLogEdition = false
        )
        assertNotNull(parsed)
        assertEquals("1.50", parsed!!.versionName)
    }

    @Test
    fun atomWithOnlyOtherEditionTags_fallsBackToLatestRedirectWithoutLockingOut() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val atomHits = java.util.concurrent.atomic.AtomicInteger(0)
        val latestHits = java.util.concurrent.atomic.AtomicInteger(0)
        val logOnlyAtom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <link rel="alternate" type="text/html" href="https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/log-v1.90"/>
              </entry>
            </feed>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = s.getOutputStream()
                            if (reqLine.contains("/releases.atom")) {
                                atomHits.incrementAndGet()
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Type: application/atom+xml\r\nContent-Length: ${logOnlyAtom.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(logOnlyAtom)
                            } else if (reqLine.contains("/releases/latest")) {
                                latestHits.incrementAndGet()
                                out.write(
                                    ("HTTP/1.1 302 Found\r\nLocation: https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.80\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                            } else {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val found = GitHubReleaseUpdater.checkForUpdateOnce(
                context = ctx,
                currentVersionName = "1.70",
                isLogEdition = false,
                feedUrlOverride = "http://127.0.0.1:$port/releases.atom",
                latestUrlOverride = "http://127.0.0.1:$port/releases/latest",
                clientOverride = client
            )
            assertEquals(1, atomHits.get())
            assertEquals(1, latestHits.get())
            assertTrue(GitHubReleaseUpdater.hasCheckedSuccessfully())
            assertNotNull(found)
            assertEquals("1.80", found!!.versionName)
            assertEquals("v1.80", found.tagName)
            assertEquals("ZenTV-v1.80.apk", found.assetName)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun atomWithEmptyFeed_fallsBackToReleasesApiWhenLatestUnavailable() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val apiHits = java.util.concurrent.atomic.AtomicInteger(0)
        val emptyFeed = """<?xml version="1.0" encoding="UTF-8"?><feed xmlns="http://www.w3.org/2005/Atom"></feed>"""
            .toByteArray(Charsets.UTF_8)
        val apiJson = """
            [{"tag_name":"v1.85","draft":false,"html_url":"https://github.com/jamalalhalabi33-max/ZenTV/releases/tag/v1.85","assets":[{"name":"ZenTV-v1.85.apk","browser_download_url":"https://github.com/jamalalhalabi33-max/ZenTV/releases/download/v1.85/ZenTV-v1.85.apk","size":19000000}]}]
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = s.getOutputStream()
                            if (reqLine.contains("/releases.atom")) {
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Type: application/atom+xml\r\nContent-Length: ${emptyFeed.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(emptyFeed)
                            } else if (reqLine.contains("/api/releases")) {
                                apiHits.incrementAndGet()
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${apiJson.size}\r\nConnection: close\r\n\r\n").toByteArray()
                                )
                                out.write(apiJson)
                            } else {
                                out.write("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val found = GitHubReleaseUpdater.checkForUpdateOnce(
                context = ctx,
                currentVersionName = "1.70",
                isLogEdition = false,
                feedUrlOverride = "http://127.0.0.1:$port/releases.atom",
                latestUrlOverride = "http://127.0.0.1:$port/releases/latest",
                apiFallbackUrlOverride = "http://127.0.0.1:$port/api/releases",
                clientOverride = client
            )
            assertEquals(1, apiHits.get())
            assertNotNull(found)
            assertEquals("1.85", found!!.versionName)
            assertEquals(19000000L, found.assetSizeBytes)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun ttlExpiry_allowsRecheckOnLongLivedTvProcess() {
        val checkedField = GitHubReleaseUpdater::class.java.getDeclaredField("hasCheckedThisLaunch")
        checkedField.isAccessible = true
        checkedField.setBoolean(GitHubReleaseUpdater, true)

        val cachedField = GitHubReleaseUpdater::class.java.getDeclaredField("cachedUpdate")
        cachedField.isAccessible = true
        cachedField.set(GitHubReleaseUpdater, null)

        val tsField = GitHubReleaseUpdater::class.java.getDeclaredField("lastCheckedAtMs")
        tsField.isAccessible = true
        tsField.setLong(GitHubReleaseUpdater, System.currentTimeMillis())
        assertTrue(GitHubReleaseUpdater.hasCheckedSuccessfully())

        // Simulate TV process left alive in background for 5 minutes after an up-to-date check.
        tsField.setLong(GitHubReleaseUpdater, System.currentTimeMillis() - 5 * 60 * 1000L)
        assertFalse(GitHubReleaseUpdater.hasCheckedSuccessfully())
    }

    @Test
    fun playerAdapter_onUpdateRowInserted_firesAfterDeferredRebuildOnTv() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        var insertedCallbacks = 0
        val adapter = PlayerAdapter(onPlayerSelected = {}).apply {
            onUpdateRowInserted = { insertedCallbacks++ }
        }
        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            this.adapter = adapter
        }
        activity.setContentView(rv)
        val players = listOf(
            VideoPlayerApp(label = "Built-in", packageName = "builtin", activityName = "", icon = null, isBuiltIn = true)
        )
        adapter.submitData(players, currentPrefPackage = null, availableUpdate = null)
        rv.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(960, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(540, android.view.View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 960, 540)

        val field = RecyclerView::class.java.getDeclaredField("mLayoutOrScrollCounter")
        field.isAccessible = true
        field.setInt(rv, 1)
        try {
            adapter.updateAvailableUpdate(sampleUpdate, activity)
            assertEquals(0, insertedCallbacks)
        } finally {
            field.setInt(rv, 0)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, insertedCallbacks)
        assertEquals(0, adapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))
    }

    @Test
    fun mainActivity_tvApi28_lateUpdateAfterSettingsOpened_revealsRowZeroWithoutStaleKey() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        (ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.let {
            shadowOf(it).currentModeType = Configuration.UI_MODE_TYPE_TELEVISION
        }
        val checkedField = GitHubReleaseUpdater::class.java.getDeclaredField("hasCheckedThisLaunch")
        checkedField.isAccessible = true
        checkedField.setBoolean(GitHubReleaseUpdater, true)
        val tsField = GitHubReleaseUpdater::class.java.getDeclaredField("lastCheckedAtMs")
        tsField.isAccessible = true
        tsField.setLong(GitHubReleaseUpdater, System.currentTimeMillis())

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val rvPlayers = activity.findViewById<RecyclerView>(R.id.rv_players)
        val playerAdapter = rvPlayers.adapter as PlayerAdapter
        assertEquals(-1, playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))

        // Simulate a stale lastRenderedSettingsKey already containing the update tag
        // while the row is still missing from PlayerAdapter, then call bindSettingsAdapter.
        val cachedField = MainActivity::class.java.getDeclaredField("cachedAvailableUpdate")
        cachedField.isAccessible = true
        cachedField.set(activity, sampleUpdate)
        val keyMethod = MainActivity::class.java.getDeclaredMethod("buildCurrentSettingsKey", List::class.java)
        keyMethod.isAccessible = true
        val staleKey = keyMethod.invoke(activity, emptyList<VideoPlayerApp>()) as String
        val lastKeyField = MainActivity::class.java.getDeclaredField("lastRenderedSettingsKey")
        lastKeyField.isAccessible = true
        lastKeyField.set(activity, staleKey)

        val bindMethod = MainActivity::class.java.getDeclaredMethod("bindSettingsAdapter", List::class.java)
        bindMethod.isAccessible = true
        bindMethod.invoke(activity, emptyList<VideoPlayerApp>())
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, playerAdapter.findPositionByRowTag(PlayerAdapter.TAG_APP_UPDATE))
        val lm = rvPlayers.layoutManager as LinearLayoutManager
        assertTrue(lm.findFirstVisibleItemPosition() <= 0)

        controller.pause().stop().destroy()
    }
}
