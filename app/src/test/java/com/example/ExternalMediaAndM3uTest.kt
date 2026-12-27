package com.example

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MimeTypes
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.parser.M3uParser
import com.example.player.ExternalMediaIntentHelper
import com.example.player.PlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExternalMediaAndM3uTest {

    private fun appContext(): Context = ApplicationProvider.getApplicationContext()

    private fun resolvesTo(intent: Intent, targetClassName: String): Boolean {
        val pm = appContext().packageManager
        val matches = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return matches.any { it.activityInfo?.name == targetClassName }
    }

    @Test
    fun `manifest registers PlayerActivity for video files and live stream protocols`() {
        val playerClass = PlayerActivity::class.java.name
        val cases = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///storage/emulated/0/movie.mp4"), "video/mp4"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/video/1"), "video/x-matroska"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://cdn.example.com/v.webm"), "video/webm"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://cdn.example.com/ch1.ts"), "video/mp2t"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://cdn.example.com/live/index.m3u8"), "application/vnd.apple.mpegurl"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://cdn.example.com/live/index.m3u8"), "application/x-mpegurl"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://cdn.example.com/manifest.mpd"), "application/dash+xml"),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("rtsp://example.com:554/stream1")),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("https://cdn.example.com/video.mp4")),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("https://cdn.example.com/movie.mkv")),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("https://cdn.example.com/live.m3u8")),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("https://cdn.example.com/stream.mpd")),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("https://cdn.example.com/channel.ts")),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sdcard/Downloads/clip.mkv"), "application/octet-stream")
        )
        for (intent in cases) {
            assertTrue(
                "Expected PlayerActivity to handle $intent",
                resolvesTo(intent, playerClass)
            )
        }
    }

    @Test
    fun `manifest registers MainActivity for m3u and m3u8 playlist files`() {
        val mainClass = MainActivity::class.java.name
        val cases = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://files/channels.m3u"), "audio/x-mpegurl"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sdcard/Downloads/tv.m3u"), "audio/mpegurl"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sdcard/Downloads/iptv.m3u"), "application/octet-stream"),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("file:///sdcard/Downloads/iptv.m3u")),
            Intent(Intent.ACTION_VIEW).setData(Uri.parse("file:///sdcard/Downloads/iptv.m3u8"))
        )
        for (intent in cases) {
            assertTrue(
                "Expected MainActivity to handle $intent",
                resolvesTo(intent, mainClass)
            )
        }
    }

    @Test
    fun `VOD vs Live classification and MIME hints handle all ExoPlayer formats`() {
        assertTrue(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("file:///sdcard/movie.mp4"), "video/mp4"))
        assertTrue(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("file:///sdcard/movie.mkv"), null))
        assertTrue(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("content://media/external/video/42"), "video/webm"))
        assertTrue(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("file:///sdcard/recording.ts"), "video/mp2t"))
        assertTrue(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("https://cdn.example.com/movie.mkv"), null))

        assertFalse(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("https://cdn.example.com/live/ch1.ts"), null))
        assertFalse(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("https://cdn.example.com/live/index.m3u8"), null))
        assertFalse(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("https://cdn.example.com/live/manifest.mpd"), null))
        assertFalse(ExternalMediaIntentHelper.shouldOpenAsVod(Uri.parse("rtsp://example.com/live"), null))
        assertFalse(
            ExternalMediaIntentHelper.shouldOpenAsVod(
                Uri.parse("content://files/opaque_123"),
                "application/vnd.apple.mpegurl"
            )
        )

        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            ExternalMediaIntentHelper.resolveMimeTypeHint(Uri.parse("content://files/opaque_123"), "application/x-mpegurl")
        )
        assertEquals(
            MimeTypes.APPLICATION_MPD,
            ExternalMediaIntentHelper.resolveMimeTypeHint(Uri.parse("https://cdn.example.com/manifest.mpd"), null)
        )
        assertEquals(
            MimeTypes.APPLICATION_RTSP,
            ExternalMediaIntentHelper.resolveMimeTypeHint(Uri.parse("rtsp://example.com/cam1"), null)
        )
        assertNull(ExternalMediaIntentHelper.resolveMimeTypeHint(Uri.parse("file:///sdcard/movie.mkv"), "video/x-matroska"))
        assertNull(ExternalMediaIntentHelper.resolveMimeTypeHint(Uri.parse("file:///sdcard/movie.mp4"), "video/mp4"))
    }

    @Test
    fun `HLS manifest detection distinguishes manifests from IPTV playlists`() {
        val hlsMedia = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:6.0,
            seg_100.ts
        """.trimIndent()
        val hlsMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720
            720p.m3u8
        """.trimIndent()
        val iptvList = "\uFEFF" + """
            #EXTM3U
            #EXTINF:-1 tvg-name="Channel 1" group-title="Sports",Channel 1
            http://example.com/live/ch1.ts
            #EXTINF:-1 tvg-name="Channel 2" group-title="News",Channel 2
            http://example.com/live/ch2.m3u8
        """.trimIndent()

        assertTrue(ExternalMediaIntentHelper.shouldPlayAsHlsManifest(hlsMedia))
        assertTrue(ExternalMediaIntentHelper.shouldPlayAsHlsManifest(hlsMaster))
        assertFalse(ExternalMediaIntentHelper.shouldPlayAsHlsManifest(iptvList))
        assertTrue(ExternalMediaIntentHelper.hasPlayablePlaylistEntries(iptvList))
        assertEquals("My Channels", ExternalMediaIntentHelper.stripPlaylistExtension("My Channels.m3u"))
        assertEquals("Sports", ExternalMediaIntentHelper.stripPlaylistExtension("Sports.M3U8"))
    }

    @Test
    fun `M3uParser strips UTF-8 BOM cleanly`() {
        val raw = "\uFEFF#EXTM3U\n#EXTINF:-1 group-title=\"News\",BBC World\nhttps://example.com/bbc.m3u8\n"
        val channels = M3uParser.parse(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)), "pl_bom", "BOM List")
        assertEquals(1, channels.size)
        assertEquals("BBC World", channels.first().name)
        assertEquals("News", channels.first().groupTitle)
        assertEquals("https://example.com/bbc.m3u8", channels.first().streamUrl)
    }

    @Test
    fun `MainActivity imports opened m3u file and clears consumed intent`() {
        val ctx = appContext()
        val db = ZenDatabaseHelper.getInstance(ctx)
        val beforeCount = db.getPlaylists().size

        val m3uFile = File(ctx.cacheDir, "External Test List.m3u")
        m3uFile.writeText(
            "\uFEFF#EXTM3U\n" +
                "#EXTINF:-1 group-title=\"Sports\",Test Sport 1\n" +
                "https://example.com/sport1.m3u8\n" +
                "#EXTINF:-1 group-title=\"Movies\",Test Movie 1\n" +
                "https://example.com/movie1.mp4\n",
            Charsets.UTF_8
        )

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.fromFile(m3uFile), "audio/x-mpegurl")
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, viewIntent).setup()
        val activity = controller.get()

        // Allow IO import coroutine to finish
        repeat(20) {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
            if (db.getPlaylists().size > beforeCount) return@repeat
        }

        val imported = db.getPlaylists().firstOrNull { it.name == "External Test List" }
        assertNotNull("Expected playlist to be imported from ACTION_VIEW file", imported)
        assertEquals(2, imported?.channelCount)
        assertNull("Consumed intent action should be cleared", activity.intent?.action)
        assertNull("Consumed intent data should be cleared", activity.intent?.data)

        imported?.let { db.deletePlaylist(it.id) }
        m3uFile.delete()
    }

    @Test
    fun `MainActivity forwards local HLS m3u8 manifest to PlayerActivity instead of importing`() {
        val ctx = appContext()
        val db = ZenDatabaseHelper.getInstance(ctx)
        val beforeNames = db.getPlaylists().map { it.name }.toSet()

        val hlsFile = File(ctx.cacheDir, "stream_manifest.m3u8")
        hlsFile.writeText(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg0.ts\n",
            Charsets.UTF_8
        )

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.fromFile(hlsFile), "application/vnd.apple.mpegurl")
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, viewIntent).setup()
        val activity = controller.get()

        var startedIntent: Intent? = null
        for (i in 0 until 20) {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
            startedIntent = shadowOf(activity).nextStartedActivity
            if (startedIntent != null) break
        }

        assertNotNull("Expected HLS manifest to be forwarded to PlayerActivity", startedIntent)
        assertEquals(PlayerActivity::class.java.name, startedIntent?.component?.className)
        assertTrue(startedIntent?.getBooleanExtra(ExternalMediaIntentHelper.EXTRA_FROM_EXTERNAL_INTENT, false) == true)
        assertFalse("HLS manifest must not be added as an IPTV playlist", db.getPlaylists().any { it.name == "stream_manifest" && it.name !in beforeNames })

        hlsFile.delete()
    }

    @Test
    fun `MainActivity ignores empty m3u file without saving 0-channel playlist`() {
        val ctx = appContext()
        val db = ZenDatabaseHelper.getInstance(ctx)
        val emptyFile = File(ctx.cacheDir, "empty_list.m3u")
        emptyFile.writeText("#EXTM3U\n\n", Charsets.UTF_8)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.fromFile(emptyFile), "audio/x-mpegurl")
        }
        Robolectric.buildActivity(MainActivity::class.java, viewIntent).setup()

        repeat(10) {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertFalse("Empty m3u must not persist a 0-channel playlist", db.getPlaylists().any { it.name == "empty_list" })
        emptyFile.delete()
    }
}
