package com.example

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.VideoPlayerApp
import com.example.data.update.AppUpdateInfo
import com.example.data.update.GitHubReleaseUpdater
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.dialog.AppUpdateDialog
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitHubReleaseUpdaterTest {

    private val sampleReleasesJson = """
        [
          {
            "tag_name": "v1.10",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/v1.10",
            "assets": [
              {
                "name": "ZenTV-v1.10.apk",
                "size": 25600000,
                "browser_download_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/v1.10/ZenTV-v1.10.apk"
              }
            ]
          },
          {
            "tag_name": "v1.9",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/v1.9",
            "assets": [
              {
                "name": "ZenTV-v1.9.apk",
                "size": 24000000,
                "browser_download_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/v1.9/ZenTV-v1.9.apk"
              }
            ]
          },
          {
            "tag_name": "log-v1.12",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/log-v1.12",
            "assets": [
              {
                "name": "ZenTV-LOG-v1.12.apk",
                "size": 26100000,
                "browser_download_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/log-v1.12/ZenTV-LOG-v1.12.apk"
              }
            ]
          },
          {
            "tag_name": "v99.0-pr",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/v99.0-pr",
            "assets": [
              {
                "name": "ZenTV-v99.0-pr.apk",
                "size": 25000000,
                "browser_download_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/v99.0-pr/ZenTV-v99.0-pr.apk"
              }
            ]
          },
          {
            "tag_name": "v99.1",
            "draft": true,
            "prerelease": false,
            "html_url": "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/v99.1",
            "assets": []
          }
        ]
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
    fun standardEdition_onlySelectsStandardReleaseAndSkipsLogAndPrAndDrafts() {
        val update = GitHubReleaseUpdater.parseLatestCompatibleRelease(
            releasesJson = sampleReleasesJson,
            currentVersionName = "1.9",
            isLogEdition = false
        )
        assertNotNull(update)
        assertEquals("1.10", update!!.versionName)
        assertEquals("v1.10", update.tagName)
        assertEquals("ZenTV-v1.10.apk", update.assetName)
        assertFalse(update.isLogEdition)
    }

    @Test
    fun logEdition_onlySelectsLogReleaseAndNeverStandardRelease() {
        val update = GitHubReleaseUpdater.parseLatestCompatibleRelease(
            releasesJson = sampleReleasesJson,
            currentVersionName = "1.10",
            isLogEdition = true
        )
        assertNotNull(update)
        assertEquals("1.12", update!!.versionName)
        assertEquals("log-v1.12", update.tagName)
        assertEquals("ZenTV-LOG-v1.12.apk", update.assetName)
        assertTrue(update.isLogEdition)
    }

    @Test
    fun upToDateEdition_returnsNull() {
        assertNull(
            GitHubReleaseUpdater.parseLatestCompatibleRelease(
                releasesJson = sampleReleasesJson,
                currentVersionName = "1.10",
                isLogEdition = false
            )
        )
        assertNull(
            GitHubReleaseUpdater.parseLatestCompatibleRelease(
                releasesJson = sampleReleasesJson,
                currentVersionName = "1.12",
                isLogEdition = true
            )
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
            assetDownloadUrl = "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/v1.5/ZenTV-v1.5.apk",
            releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/v1.5",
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
    @Config(qualifiers = "w411dp-h891dp-port")
    fun appUpdateDialog_portrait_usesBottomSheetGeometryAndLaunchesActionView() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        val update = AppUpdateInfo(
            versionName = "1.5",
            tagName = "v1.5",
            assetName = "ZenTV-v1.5.apk",
            assetDownloadUrl = "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/v1.5/ZenTV-v1.5.apk",
            releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/v1.5",
            assetSizeBytes = 26_214_400L,
            isLogEdition = false
        )
        val sheet = AppUpdateDialog(
            context = activity,
            updateInfo = update,
            currentVersionName = "1.0"
        )
        sheet.show()
        val dialog = sheet.getDialogForTest()
        assertTrue(dialog.isShowing)

        val window = dialog.window!!
        assertEquals(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, window.attributes.gravity)

        val title = dialog.findViewById<TextView>(R.id.tv_update_dialog_title)
        val versions = dialog.findViewById<TextView>(R.id.tv_update_versions)
        val size = dialog.findViewById<TextView>(R.id.tv_update_size)
        val btnCancel = dialog.findViewById<Button>(R.id.btn_update_cancel)
        val btnDownload = dialog.findViewById<Button>(R.id.btn_update_download)

        assertEquals(activity.getString(R.string.update_dialog_title), title.text.toString())
        assertTrue(versions.text.toString().contains("v1.0"))
        assertTrue(versions.text.toString().contains("v1.5"))
        assertEquals(View.VISIBLE, size.visibility)
        assertTrue(btnCancel.layoutParams.height >= 48)
        assertTrue(btnDownload.layoutParams.height >= 48)

        btnDownload.performClick()
        assertFalse(dialog.isShowing)

        val launched = shadowOf(activity).nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(update.assetDownloadUrl, launched.dataString)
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
            assetDownloadUrl = "https://github.com/jamalalhalabi33-max/zentv-final/releases/download/log-v1.8/ZenTV-LOG-v1.8.apk",
            releaseHtmlUrl = "https://github.com/jamalalhalabi33-max/zentv-final/releases/tag/log-v1.8",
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
    fun manifest_doesNotDeclareProhibitedRequestInstallPackagesPermission() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val permissions = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertFalse(
            "Creator Program policy prohibits REQUEST_INSTALL_PACKAGES",
            permissions.contains("android.permission.REQUEST_INSTALL_PACKAGES")
        )
    }
}
