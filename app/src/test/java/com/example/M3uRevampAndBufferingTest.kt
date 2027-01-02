package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.matches.BeinChannelResolver
import com.example.data.matches.BeinChannelTarget
import com.example.data.parser.M3uParser
import com.example.data.settings.SettingsManager
import com.example.player.PlayerActivity
import com.example.player.ZeroStreamEngine
import com.example.ui.adapter.ChannelAdapter
import com.example.ui.adapter.PagedChannelAdapter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3uRevampAndBufferingTest {

    @Test
    fun liveBufferConfig_matchesTv5s15To20MbAndPhone8s25To30Mb() {
        val tvConstrained = ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = true, isTvDevice = true)
        val tvNormal = ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = false, isTvDevice = true)
        val phoneConstrained = ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = true, isTvDevice = false)
        val phoneNormal = ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = false, isTvDevice = false)

        assertEquals(5_000, tvConstrained.minBufferMs)
        assertEquals(5_000, tvConstrained.maxBufferMs)
        assertEquals(15 * 1024 * 1024, tvConstrained.targetBufferBytes)

        assertEquals(5_000, tvNormal.minBufferMs)
        assertEquals(5_000, tvNormal.maxBufferMs)
        assertEquals(20 * 1024 * 1024, tvNormal.targetBufferBytes)

        assertEquals(8_000, phoneConstrained.minBufferMs)
        assertEquals(8_000, phoneConstrained.maxBufferMs)
        assertEquals(25 * 1024 * 1024, phoneConstrained.targetBufferBytes)

        assertEquals(8_000, phoneNormal.minBufferMs)
        assertEquals(8_000, phoneNormal.maxBufferMs)
        assertEquals(30 * 1024 * 1024, phoneNormal.targetBufferBytes)
    }

    @Test
    fun fullHlsMode_appliesStrictlyToStalkerAndNeverRewritesM3u() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = SettingsManager(context)
        settings.setFullHlsModeEnabled(true)

        val m3uTsUrl = "http://provider.example.com:8080/live/user/pass/12345.ts"
        val m3uIntent = settings.buildStreamIntent(
            streamUrl = m3uTsUrl,
            isVod = false,
            streamTitle = "M3U Sports",
            stalkerContextJson = null,
            forceLiveM3u8 = false
        )
        assertNotNull(m3uIntent)
        assertEquals(m3uTsUrl, m3uIntent!!.data.toString())
        assertFalse(m3uIntent.getBooleanExtra(PlayerActivity.EXTRA_FORCE_M3U8, false))

        val stalkerIntent = settings.buildStreamIntent(
            streamUrl = m3uTsUrl,
            isVod = false,
            streamTitle = "Stalker Sports",
            stalkerContextJson = """{"portalId":"p1","itemId":"1"}""",
            forceLiveM3u8 = false
        )
        assertNotNull(stalkerIntent)
        assertTrue(
            "Stalker stream should still honor Full HLS Mode",
            stalkerIntent!!.data.toString().endsWith(".m3u8")
        )
        assertTrue(stalkerIntent.getBooleanExtra(PlayerActivity.EXTRA_FORCE_M3U8, false))
    }

    @Test
    fun pagedAndFavoriteChannelAdapters_useDistinctViewTypes() {
        val paged = PagedChannelAdapter(
            onChannelClick = { _, _ -> },
            onChannelToggleFavorite = { _, _ -> }
        )
        val fav = ChannelAdapter(
            onChannelClick = {},
            onChannelToggleFavorite = { _, _ -> }
        )

        assertNotEquals(
            PagedChannelAdapter.VIEW_TYPE_PAGED_CHANNEL,
            ChannelAdapter.VIEW_TYPE_FAV_CHANNEL_CARD
        )
        assertNotEquals(paged.getItemViewType(0), fav.getItemViewType(0))
        assertEquals(PagedChannelAdapter.VIEW_TYPE_PAGED_CHANNEL, paged.getItemViewType(0))
        assertEquals(ChannelAdapter.VIEW_TYPE_FAV_CHANNEL_CARD, fav.getItemViewType(0))
    }

    @Test
    fun m3uParser_skipsHtmlAndGarbageLinesWhileKeepingValidStreams() {
        val dirtyM3u = """
            #EXTM3U
            <html><body>Error 403</body></html>
            {"error":"unauthorized"}
            just some random note
            #EXTINF:-1 group-title="Sports",Real Sports 1
            http://stream.example.com/live/1.ts
            #EXTINF:-1 group-title="News",Real News HLS
            https://cdn.example.com/news/index.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(ByteArrayInputStream(dirtyM3u.toByteArray()), "pl_dirty", "Dirty")
        assertEquals(2, channels.size)
        assertEquals("Real Sports 1", channels[0].name)
        assertEquals("http://stream.example.com/live/1.ts", channels[0].streamUrl)
        assertEquals("Real News HLS", channels[1].name)
        assertEquals("https://cdn.example.com/news/index.m3u8", channels[1].streamUrl)
    }

    @Test
    fun playlistCache_isolatesAllChannelsAndCategoriesAcrossPlaylists() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper(context)
        try {
            val m3uA = """
                #EXTM3U
                #EXTINF:-1 group-title="Movies",A Movie 1
                http://a.example.com/m1.ts
                #EXTINF:-1 group-title="News",A News 1
                http://a.example.com/n1.ts
            """.trimIndent()
            val m3uB = """
                #EXTM3U
                #EXTINF:-1 group-title="Sports",B Sports 1
                http://b.example.com/s1.ts
                #EXTINF:-1 group-title="Docs",B Docs 1
                http://b.example.com/d1.ts
            """.trimIndent()

            db.insertPlaylistStreaming("pl_a", "Alpha", "URL", "http://a.example.com/get.php", ByteArrayInputStream(m3uA.toByteArray()))
            db.insertPlaylistStreaming("pl_b", "Beta", "URL", "http://b.example.com/get.php", ByteArrayInputStream(m3uB.toByteArray()))

            val allA = db.getChannels("pl_a", null, null)
            assertEquals(listOf("A Movie 1", "A News 1"), allA.map { it.name })

            val sportsB = db.getChannels("pl_b", "Sports", null)
            assertEquals(listOf("B Sports 1"), sportsB.map { it.name })

            val allB = db.getChannels("pl_b", null, null)
            assertEquals(listOf("B Sports 1", "B Docs 1"), allB.map { it.name })
        } finally {
            db.close()
            context.deleteDatabase("zentv.db")
        }
    }

    @Test
    fun beinChannelResolver_findsM3uChannelPast2000RowFavoriteCacheCap() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper(context)
        BeinChannelResolver.clearCache()
        try {
            val sb = StringBuilder("#EXTM3U\n")
            for (i in 1..2050) {
                sb.append("#EXTINF:-1 group-title=\"General\",Filler Channel ").append(i).append('\n')
                sb.append("http://big.example.com/ch/").append(i).append(".ts\n")
            }
            sb.append("#EXTINF:-1 group-title=\"Sports\",beIN SPORTS 1 HD\n")
            sb.append("http://big.example.com/live/bein1.ts\n")

            val playlist = db.insertPlaylistStreaming(
                "pl_big",
                "Big M3U",
                "URL",
                "http://big.example.com/get.php",
                ByteArrayInputStream(sb.toString().toByteArray())
            )
            val favId = db.buildFavoriteCategoryId(playlist.id, "", isAllChannels = true)
            db.toggleFavoriteCategory(playlist.id, playlist.name, "", isAllChannels = true, channelCount = playlist.channelCount)
            val first2000 = db.playlistCache.getChannelsWithLogos(playlist.id, null, limit = 2000)
            assertEquals(2000, first2000.size)
            db.saveCachedFavoriteCategoryM3uItems(favId, first2000)

            val resolved = BeinChannelResolver.resolveChannelsForMatch(
                db = db,
                selectedCategoryIds = listOf(BeinChannelResolver.PREFIX_M3U + favId),
                channelNumber = 1
            )
            assertEquals(1, resolved.size)
            val target = resolved.single().target as BeinChannelTarget.M3uChannelTarget
            assertEquals("beIN SPORTS 1 HD", target.channel.name)
            assertEquals("http://big.example.com/live/bein1.ts", target.channel.streamUrl)
        } finally {
            BeinChannelResolver.clearCache()
            db.close()
            context.deleteDatabase("zentv.db")
        }
    }
}
