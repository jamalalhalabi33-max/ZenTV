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
}
