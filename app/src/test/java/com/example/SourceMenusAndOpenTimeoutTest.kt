package com.example

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.model.Playlist
import com.example.data.settings.SettingsManager
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPlaybackContext
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.player.PlayerActivity
import com.example.player.StalkerHlsProxyManager
import com.example.player.ZeroStreamEngine
import com.example.settings.PlayerSettings
import com.example.ui.adapter.HomeSourceAdapter
import com.example.ui.adapter.HomeSourceItem
import com.example.ui.adapter.StalkerBrowseAdapter
import com.example.ui.adapter.StalkerListItem
import com.example.ui.dialog.SourceMenuDialogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SourceMenusAndOpenTimeoutTest {

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath("zentv.db")
        if (dbFile.exists()) {
            context.deleteDatabase("zentv.db")
        }
        StalkerHlsProxyManager.stopAllSessions()
    }

    private fun testPortal(id: String = "portal_1") = StalkerPortal(
        id = id,
        name = "Alpha IPTV",
        portalUrl = "http://old.portal.example:8080/c/",
        endpointUrl = "http://old.portal.example:8080/portal.php",
        macAddress = "00:1A:79:AA:BB:CC",
        serialNumber = "OLDSER",
        deviceId = "OLDDEV",
        lastToken = "tok_old_123",
        createdAt = 100L
    )

    private fun testPlaylist(id: String = "m3u_1") = Playlist(
        id = id,
        name = "Sport Channels",
        sourceType = "URL",
        sourcePath = "http://list.example.com/channels.m3u",
        channelCount = 12
    )

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Stalker cards have no inline delete button and both touch and DPAD long-press invoke menu callbacks`() {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        try {
            val portal = testPortal()
            val playlist = testPlaylist()
            val stalkerMenuCalls = mutableListOf<String>()
            val m3uMenuCalls = mutableListOf<String>()
            val m3uDeleteCalls = mutableListOf<String>()

            val homeAdapter = HomeSourceAdapter(
                onM3uClick = {},
                onM3uDelete = { m3uDeleteCalls.add(it.id) },
                onM3uLongClick = { m3uMenuCalls.add(it.id) },
                onStalkerClick = {},
                onStalkerLongClick = { stalkerMenuCalls.add(it.id) }
            )
            homeAdapter.submitList(listOf(HomeSourceItem.M3uItem(playlist), HomeSourceItem.StalkerItem(portal)))

            val rv = RecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity)
                adapter = homeAdapter
            }
            activity.setContentView(rv)
            rv.measure(
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
            )
            rv.layout(0, 0, 1000, 800)

            val m3uCard = rv.findViewHolderForAdapterPosition(0)!!.itemView
            val stalkerCard = rv.findViewHolderForAdapterPosition(1)!!.itemView

            assertNotNull(m3uCard.findViewById<ImageButton>(R.id.btn_delete_playlist))
            val delId = activity.resources.getIdentifier("btn_delete_portal", "id", activity.packageName)
            assertEquals(0, delId)

            assertTrue(m3uCard.performLongClick())
            assertTrue(stalkerCard.performLongClick())
            m3uCard.findViewById<ImageButton>(R.id.btn_delete_playlist).performClick()

            assertTrue("stalkerCard must be focusable on TV/keyboard", stalkerCard.requestFocus())
            val dpadDown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)
            stalkerCard.dispatchKeyEvent(dpadDown)
            val dpadLongUp = KeyEvent(
                0L,
                10L,
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_DPAD_CENTER,
                0,
                0,
                0,
                0,
                KeyEvent.FLAG_LONG_PRESS
            )
            assertTrue("Expected KeyEvent.isLongPress=true", dpadLongUp.isLongPress)
            assertTrue(stalkerCard.dispatchKeyEvent(dpadLongUp))
            assertEquals(listOf("m3u_1"), m3uMenuCalls)
            assertEquals(listOf("m3u_1"), m3uDeleteCalls)
            assertEquals(listOf("portal_1", "portal_1"), stalkerMenuCalls)

            // Also verify StalkerBrowseAdapter PortalRow fires onPortalLongClick
            val browseLongClicks = mutableListOf<String>()
            val browseAdapter = StalkerBrowseAdapter(
                onPortalClick = {},
                onPortalLongClick = { browseLongClicks.add(it.id) },
                onSectionClick = {},
                onCategoryClick = {},
                onCategoryLongClick = { _, _ -> },
                onMediaClick = { _, _ -> },
                onMediaLongClick = { _, _ -> }
            )
            browseAdapter.submitList(listOf(StalkerListItem.PortalRow(portal)))
            rv.adapter = browseAdapter
            rv.measure(
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
            )
            rv.layout(0, 0, 1000, 800)
            val browsePortalCard = rv.findViewHolderForAdapterPosition(0)!!.itemView
            assertTrue(browsePortalCard.performLongClick())
            assertEquals(listOf("portal_1"), browseLongClicks)
        } finally {
            activity.finish()
        }
    }

    private fun verifyMenusConsistentForFormFactor(expectedTwoCol: Boolean) {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        try {
            val portal = testPortal()
            val clicked = mutableListOf<String>()
            val portalDialog = SourceMenuDialogs.showStalkerPortalOptionsMenu(
                activity = activity,
                portal = portal,
                onRename = { clicked.add("rename") },
                onChangeUrl = { clicked.add("url") },
                onChangeMac = { clicked.add("mac") },
                onDelete = { clicked.add("delete") }
            )
            assertTrue(portalDialog.isShowing)

            val renameRow = portalDialog.findViewById<LinearLayout>(R.id.btn_portal_opt_rename)!!
            val urlRow = portalDialog.findViewById<LinearLayout>(R.id.btn_portal_opt_change_url)!!
            val macRow = portalDialog.findViewById<LinearLayout>(R.id.btn_portal_opt_change_mac)!!
            val deleteRow = portalDialog.findViewById<LinearLayout>(R.id.btn_portal_opt_delete)!!

            val chevronView = renameRow.getChildAt(renameRow.childCount - 1)
            assertEquals(
                if (expectedTwoCol) View.GONE else View.VISIBLE,
                chevronView.visibility
            )
            if (expectedTwoCol) {
                assertEquals(renameRow.parent, urlRow.parent)
                assertEquals(macRow.parent, deleteRow.parent)
                assertNotEquals(renameRow.parent, macRow.parent)
            } else {
                assertEquals(renameRow.parent, urlRow.parent)
                assertEquals(urlRow.parent, macRow.parent)
                assertEquals(macRow.parent, deleteRow.parent)
            }
            urlRow.performClick()
            assertFalse(portalDialog.isShowing)
            assertEquals(listOf("url"), clicked)

            val m3uClicked = mutableListOf<String>()
            val m3uDialog = SourceMenuDialogs.showM3uPlaylistOptionsMenu(
                activity = activity,
                playlist = testPlaylist(),
                onRename = { m3uClicked.add("rename") },
                onDelete = { m3uClicked.add("delete") }
            )
            assertTrue(m3uDialog.isShowing)
            val m3uRename = m3uDialog.findViewById<LinearLayout>(R.id.btn_playlist_opt_rename)!!
            val m3uDelete = m3uDialog.findViewById<LinearLayout>(R.id.btn_playlist_opt_delete)!!
            assertNotNull(m3uRename)
            assertNotNull(m3uDelete)
            m3uDelete.performClick()
            assertEquals(listOf("delete"), m3uClicked)
        } finally {
            activity.finish()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Portal and M3U option menus render 1-column layout consistently in Mobile Portrait`() {
        verifyMenusConsistentForFormFactor(expectedTwoCol = false)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w891dp-h411dp-land")
    fun `Portal and M3U option menus render 2-column layout consistently in Mobile Landscape`() {
        verifyMenusConsistentForFormFactor(expectedTwoCol = true)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `Portal and M3U option menus render 2-column layout consistently on Android TV`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uiMode = Shadows.shadowOf(ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
        uiMode.currentModeType = Configuration.UI_MODE_TYPE_TELEVISION
        verifyMenusConsistentForFormFactor(expectedTwoCol = true)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Change portal URL and Change MAC dialogs validate input and clear stale token and endpoint`() {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_ZenTV)
        try {
            val db = ZenDatabaseHelper.getInstance(activity)
            val portal = testPortal()
            db.insertStalkerPortal(portal)

            var updatedUrl: String? = null
            val urlDialog = SourceMenuDialogs.showChangePortalUrlDialog(activity, portal) { newUrl ->
                updatedUrl = newUrl
                db.updateStalkerPortalUrl(portal.id, newUrl)
            }
            val etUrl = urlDialog.findViewById<EditText>(R.id.et_portal_edit_value)!!
            val btnSaveUrl = urlDialog.findViewById<Button>(R.id.btn_portal_edit_save)!!

            etUrl.setText("   ")
            btnSaveUrl.performClick()
            assertTrue("Blank URL must keep dialog open", urlDialog.isShowing)

            etUrl.setText("new.host.example/c/")
            btnSaveUrl.performClick()
            assertFalse(urlDialog.isShowing)
            assertEquals("http://new.host.example/c/", updatedUrl)

            val afterUrlUpdate = db.getStalkerPortalById(portal.id)!!
            assertEquals("http://new.host.example/c/", afterUrlUpdate.portalUrl)
            assertNull("Changing URL must reset cached endpointUrl", afterUrlUpdate.endpointUrl)
            assertNull("Changing URL must reset cached lastToken", afterUrlUpdate.lastToken)

            var updatedMac: String? = null
            val macDialog = SourceMenuDialogs.showChangePortalMacDialog(activity, afterUrlUpdate) { newMac ->
                updatedMac = newMac
                db.updateStalkerPortalMac(portal.id, newMac)
            }
            val etMac = macDialog.findViewById<EditText>(R.id.et_portal_edit_value)!!
            val btnSaveMac = macDialog.findViewById<Button>(R.id.btn_portal_edit_save)!!

            etMac.setText("not-a-mac")
            btnSaveMac.performClick()
            assertTrue("Invalid MAC must keep dialog open", macDialog.isShowing)

            etMac.setText("001a79112233")
            btnSaveMac.performClick()
            assertFalse(macDialog.isShowing)
            assertEquals("00:1A:79:11:22:33", updatedMac)

            val afterMacUpdate = db.getStalkerPortalById(portal.id)!!
            assertEquals("00:1A:79:11:22:33", afterMacUpdate.macAddress)
            assertNotEquals("OLDSER", afterMacUpdate.serialNumber)
            assertNotEquals("OLDDEV", afterMacUpdate.deviceId)
            assertNull(afterMacUpdate.endpointUrl)
            assertNull(afterMacUpdate.lastToken)
        } finally {
            activity.finish()
        }
    }

    @Test
    fun `StalkerPortalClient CancellationHandle cancels blocked in-flight portal calls immediately`() {
        val server = ServerSocket(0)
        val acceptedSockets = mutableListOf<Socket>()
        val connectionAccepted = CountDownLatch(1)
        val acceptThread = Thread {
            runCatching {
                val sock = server.accept()
                synchronized(acceptedSockets) { acceptedSockets.add(sock) }
                connectionAccepted.countDown()
                // Hold connection open without sending response headers/body
                Thread.sleep(10_000L)
            }
        }.apply {
            isDaemon = true
            start()
        }

        val handle = StalkerPortalClient.CancellationHandle()
        val elapsedRef = AtomicInteger(-1)
        val finished = CountDownLatch(1)
        val portal = StalkerPortal(
            id = "p_hang",
            name = "Slow Portal",
            portalUrl = "http://127.0.0.1:${server.localPort}/c/",
            endpointUrl = "http://127.0.0.1:${server.localPort}/portal.php",
            macAddress = "00:1A:79:00:11:22",
            serialNumber = "SER",
            deviceId = "DEV",
            lastToken = "tok_1",
            createdAt = 1L
        )
        val item = StalkerMediaItem(
            id = "ch_1",
            portalId = portal.id,
            mediaType = StalkerMediaType.ITV,
            kind = StalkerItemKind.CHANNEL,
            name = "Stalled Ch",
            cmd = "ffrt http://127.0.0.1/live.ts"
        )

        val worker = Thread {
            val t0 = System.currentTimeMillis()
            StalkerPortalClient.withCancellationHandle(handle) {
                runCatching {
                    StalkerPortalClient().resolvePlaybackUrl(portal = portal, item = item, preferLiveM3u8 = false)
                }
            }
            elapsedRef.set((System.currentTimeMillis() - t0).toInt())
            finished.countDown()
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue("Portal call did not connect in time", connectionAccepted.await(2, TimeUnit.SECONDS))
            handle.cancel()
            assertTrue("Cancelled portal call must abort quickly", finished.await(1500, TimeUnit.MILLISECONDS))
            assertTrue("Elapsed ${elapsedRef.get()}ms should be well under 2s", elapsedRef.get() in 0..1500)
        } finally {
            worker.interrupt()
            acceptThread.interrupt()
            synchronized(acceptedSockets) {
                acceptedSockets.forEach { runCatching { it.close() } }
            }
            runCatching { server.close() }
        }
    }

    @Test
    fun `StalkerHlsProxyManager stops fallback proxy session cleanly when cancelled`() {
        val ctx = StalkerPlaybackContext(
            portalId = "p1",
            portalName = "Portal",
            portalUrl = "http://127.0.0.1:9999/c/",
            endpointUrl = "http://127.0.0.1:9999/portal.php",
            macAddress = "00:1A:79:00:00:01",
            serialNumber = "S",
            deviceId = "D",
            lastToken = "tok",
            stbModel = "MAG254",
            watchdogTimeoutSec = 25,
            itemId = "10",
            itemName = "Live",
            cmd = "http://127.0.0.1:9999/live.ts"
        )
        val proxied = StalkerHlsProxyManager.prepareFallbackOnlyForTest(
            playbackCtx = ctx,
            resolvedUrl = "http://127.0.0.1:9999/live.ts"
        )
        assertNotNull(proxied)
        assertTrue(StalkerHlsProxyManager.hasActiveFallbackSessionForTest(proxied!!.sessionId))

        StalkerHlsProxyManager.stopSession(proxied.sessionId)
        assertFalse(StalkerHlsProxyManager.hasActiveFallbackSessionForTest(proxied.sessionId))
    }

    @Test
    fun `ZeroStreamEngine cancelChannelOpenAndStop aborts cleanly without exceptions`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = ZeroStreamEngine(
            context = context,
            settings = PlayerSettings(
                amlogicFix = true,
                autoFrameRate = false,
                useSurfaceView = true,
                hardwareVideoDecoding = true,
                hardwareAudioDecoding = true,
                zeroRefreshEngine = true,
                testStreamUrl = ""
            ),
            isVodContent = false
        )
        engine.initPlayer()
        assertFalse(engine.hasOpenedCurrentChannel)
        engine.markChannelOpened()
        assertTrue(engine.hasOpenedCurrentChannel)
        engine.playStream(MediaItem.fromUri(Uri.parse("http://127.0.0.1:9999/live.ts")))
        assertFalse(engine.hasOpenedCurrentChannel)

        engine.cancelChannelOpenAndStop()
        assertNull(engine.player)
    }

    @Test
    fun `PlayerActivity finishes and stops proxy session when live channel does not open within 5 seconds`() {
        val ctx = StalkerPlaybackContext(
            portalId = "p1",
            portalName = "Portal",
            portalUrl = "http://127.0.0.1:9999/c/",
            endpointUrl = null,
            macAddress = "00:1A:79:00:00:01",
            serialNumber = "S",
            deviceId = "D",
            lastToken = null,
            stbModel = "MAG254",
            watchdogTimeoutSec = 25,
            itemId = "10",
            itemName = "Hung Channel",
            cmd = "http://127.0.0.1:9999/live.ts"
        )
        val proxied = StalkerHlsProxyManager.prepareFallbackOnlyForTest(
            playbackCtx = ctx,
            resolvedUrl = "http://127.0.0.1:9999/live.ts"
        )!!
        assertTrue(StalkerHlsProxyManager.hasActiveFallbackSessionForTest(proxied.sessionId))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = SettingsManager(context)
        val deadline = SystemClock.elapsedRealtime() + PlayerActivity.CHANNEL_OPEN_TIMEOUT_MS
        val intent = settings.buildStreamIntent(
            streamUrl = proxied.proxyUrl,
            isVod = false,
            streamTitle = "Hung Channel",
            stalkerContextJson = ctx.copy(proxySessionId = proxied.sessionId).toJsonString(),
            channelOpenDeadlineElapsedMs = deadline
        )!!
        assertEquals(deadline, intent.getLongExtra(PlayerActivity.EXTRA_CHANNEL_OPEN_DEADLINE_ELAPSED_MS, 0L))

        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            assertFalse(activity.isFinishing)
            ShadowSystemClock.advanceBy(Duration.ofMillis(PlayerActivity.CHANNEL_OPEN_TIMEOUT_MS + 100L))
            ShadowLooper.idleMainLooper()

            assertTrue("PlayerActivity must finish after 5s open timeout", activity.isFinishing)
            assertFalse(
                "Proxy session must be cancelled on 5s open timeout",
                StalkerHlsProxyManager.hasActiveFallbackSessionForTest(proxied.sessionId)
            )
            assertEquals(
                activity.getString(R.string.channel_open_timeout_toast),
                ShadowToast.getTextOfLatestToast()
            )
        } finally {
            controller.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `SettingsManager does not pass channel open timeout deadline for VOD playback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = SettingsManager(context)
        val vodIntent = settings.buildStreamIntent(
            streamUrl = "http://example.com/movie.mp4",
            isVod = true,
            streamTitle = "Movie",
            channelOpenDeadlineElapsedMs = 99_999L
        )!!
        assertEquals(0L, vodIntent.getLongExtra(PlayerActivity.EXTRA_CHANNEL_OPEN_DEADLINE_ELAPSED_MS, 0L))
    }
}
