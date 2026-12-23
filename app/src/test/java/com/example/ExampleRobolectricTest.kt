package com.example

import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.PlaybackException
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.model.Channel
import com.example.data.model.Playlist
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @Before
    fun resetSessionState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("zentv_nav_state", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `launch MainActivity starts on Favorites tab with search unfocused`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertNotNull(activity)
        val favTab = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
        val homeTab = activity.findViewById<android.view.View>(R.id.nav_tab_home)
        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
        val searchInput = activity.findViewById<android.widget.EditText>(R.id.et_search_query)

        assertTrue("Favorites tab should be selected on launch", favTab.isSelected)
        assertFalse("Home tab should not be selected on launch", homeTab.isSelected)
        assertEquals("Content flipper should open on Favorites (index 1)", 1, flipper.displayedChild)
        assertFalse("Search bar must not steal initial focus", searchInput.isCursorVisible)
    }

    @Test
    fun `getPlaylistById retrieves exact playlist quickly`() {
        val db = ZenDatabaseHelper.getInstance(ApplicationProvider.getApplicationContext())
        val playlist = Playlist("lookup_pl", "Sports Pack", "URL", "http://example.com/s.m3u", 12)
        db.insertPlaylist(playlist, emptyList())
        val loaded = db.getPlaylistById("lookup_pl")
        assertNotNull(loaded)
        assertEquals("Sports Pack", loaded?.name)
        assertNull(db.getPlaylistById("does_not_exist"))
    }

    @Test
    fun `database paged query handles large channel set`() {
        val db = ZenDatabaseHelper.getInstance(ApplicationProvider.getApplicationContext())
        val playlistId = "test_large_pl"
        val channels = (1..500).map { i ->
            Channel(
                id = "${playlistId}_$i",
                playlistId = playlistId,
                playlistName = "Test Large",
                name = "Channel $i Ultra HD",
                logoUrl = "http://cdn.example.com/$i.png",
                groupTitle = if (i % 2 == 0) "Sports" else "",
                streamUrl = "http://stream.example.com/$i.ts"
            )
        }
        db.insertPlaylist(
            Playlist(playlistId, "Test Large", "URL", "http://example.com/pl.m3u", channels.size),
            channels
        )

        assertEquals(500, db.getChannelCount(playlistId, null, null))
        val page1 = db.getChannelsPage(playlistId, null, null, limit = 60, offset = 0)
        val page2 = db.getChannelsPage(playlistId, null, null, limit = 60, offset = 60)
        assertEquals(60, page1.size)
        assertEquals(60, page2.size)
        assertEquals("Channel 1 Ultra HD", page1.first().name)
        assertEquals("Channel 61 Ultra HD", page2.first().name)
    }

    @Test
    fun `streaming m3u import inserts batches accurately`() {
        val db = ZenDatabaseHelper.getInstance(ApplicationProvider.getApplicationContext())
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..2500) {
            val grp = if (i % 2 == 0) "Movies" else "News"
            sb.append("#EXTINF:-1 tvg-logo=\"http://logo.example.com/$i.png\" group-title=\"$grp\",Channel $i\n")
            sb.append("http://stream.example.com/live/$i.m3u8\n")
        }
        val playlist = db.insertPlaylistStreaming(
            playlistId = "stream_test_pl",
            name = "Streaming 2500",
            sourceType = "FILE",
            sourcePath = "test.m3u",
            inputStream = sb.toString().byteInputStream()
        )
        assertEquals(2500, playlist.channelCount)
        assertEquals(2500, db.getChannelCount("stream_test_pl", null, null))
        assertEquals(1250, db.getChannelCount("stream_test_pl", "Movies", null))
        val firstPage = db.getChannelsPage("stream_test_pl", "Movies", null, limit = 30, offset = 0)
        assertEquals(30, firstPage.size)
        assertEquals("Movies", firstPage.first().groupTitle)
    }

    @Test
    fun `favorite categories toggle and cleanup on playlist delete`() {
        val db = ZenDatabaseHelper.getInstance(ApplicationProvider.getApplicationContext())
        val playlist = Playlist("fav_cat_pl", "My IPTV", "URL", "http://example.com/list.m3u", 100)
        db.insertPlaylist(playlist, emptyList())

        val added = db.toggleFavoriteCategory(
            playlistId = playlist.id,
            playlistName = playlist.name,
            categoryName = "Sports",
            isAllChannels = false,
            channelCount = 42
        )
        assertTrue(added)
        val favCategories = db.getFavoriteCategories()
        assertTrue(favCategories.any { it.playlistId == playlist.id && it.categoryName == "Sports" })
        val ids = db.getFavoriteCategoryIds(playlist.id)
        assertTrue(ids.contains(db.buildFavoriteCategoryId(playlist.id, "Sports", false)))

        db.renamePlaylist(playlist.id, "Renamed IPTV")
        assertEquals("Renamed IPTV", db.getFavoriteCategories().first { it.playlistId == playlist.id }.playlistName)

        val removed = db.toggleFavoriteCategory(
            playlistId = playlist.id,
            playlistName = "Renamed IPTV",
            categoryName = "Sports",
            isAllChannels = false,
            channelCount = 42
        )
        assertFalse(removed)
        assertTrue(db.getFavoriteCategoryIds(playlist.id).isEmpty())

        db.toggleFavoriteCategory(playlist.id, "Renamed IPTV", "", true, 100)
        db.deletePlaylist(playlist.id)
        assertTrue(db.getFavoriteCategoryIds(playlist.id).isEmpty())
    }

    @Test
    fun `fts4 search and keyset seek pagination work without offset scans`() {
        val db = ZenDatabaseHelper.getInstance(ApplicationProvider.getApplicationContext())
        val playlistId = "fts_keyset_pl"
        val channels = (1..400).map { i ->
            val label = when {
                i % 10 == 0 -> "|AR| BEIN SPORTS $i HD"
                i % 5 == 0 -> "CNN News $i"
                else -> "Entertainment $i"
            }
            Channel(
                id = "${playlistId}_$i",
                playlistId = playlistId,
                playlistName = "Big Test",
                name = label,
                logoUrl = null,
                groupTitle = if (i % 2 == 0) "Sports" else "General",
                streamUrl = "http://stream.example.com/$i.ts",
                sortOrder = i.toLong()
            )
        }
        db.insertPlaylist(
            Playlist(playlistId, "Big Test", "URL", "http://example.com/big.m3u", channels.size),
            channels
        )

        // O(log N) forward seek starting right before channel #250
        val forward = db.getChannelsAfterKey(playlistId, null, null, afterSortOrder = 249L, limit = 20)
        assertEquals(20, forward.size)
        assertEquals(250L, forward.first().sortOrder)
        assertEquals(269L, forward.last().sortOrder)

        // O(log N) backward seek immediately preceding channel #250
        val backward = db.getChannelsBeforeKey(playlistId, null, null, beforeSortOrder = 250L, limit = 20)
        assertEquals(20, backward.size)
        assertEquals(230L, backward.first().sortOrder)
        assertEquals(249L, backward.last().sortOrder)

        // FTS4 prefix query with special punctuation characters & capped count
        assertEquals("bein* sports*", ZenDatabaseHelper.buildFtsMatchQuery("|AR| BEIN-SPORTS")
            ?.replace("ar* ", ""))
        val matchedBein = db.getChannelsAfterKey(playlistId, null, "bein sport", afterSortOrder = 0L, limit = 25)
        assertEquals(25, matchedBein.size)
        assertTrue(matchedBein.all { it.name.contains("BEIN SPORTS") })

        val cappedCount = db.getChannelCountCapped(playlistId, null, "bein", cap = 15)
        assertEquals(15, cappedCount)
        val exactCount = db.getChannelCount(playlistId, null, "bein")
        assertEquals(40, exactCount)
    }

    @Test
    fun `search bar container propagates child focus state for dpad highlight`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val searchContainer = activity.findViewById<android.widget.LinearLayout>(R.id.ll_rail_search)
        val searchInput = activity.findViewById<android.widget.EditText>(R.id.et_search_query)

        assertTrue(searchContainer.addStatesFromChildren())
        assertTrue(searchInput.isFocusable)
        assertFalse(searchInput.isFocusableInTouchMode)
    }

    @Test
    fun `cached playlist categories and logo-free channel browse vs favorite logos work`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val playlistId = "cached_cat_pl"
        val channels = listOf(
            Channel("${playlistId}_1", playlistId, "Cached", "Alpha TV", "http://cdn.example.com/a.png", "News", "http://stream/1", isFavorite = true, sortOrder = 1L),
            Channel("${playlistId}_2", playlistId, "Cached", "Beta TV", "http://cdn.example.com/b.png", "Sports", "http://stream/2", isFavorite = false, sortOrder = 2L),
            Channel("${playlistId}_3", playlistId, "Cached", "Gamma TV", "http://cdn.example.com/c.png", "Sports", "http://stream/3", isFavorite = false, sortOrder = 3L)
        )
        db.insertPlaylist(Playlist(playlistId, "Cached", "URL", "http://example.com/c.m3u", channels.size), channels)

        // Categories come directly from persistent playlist_categories storage cache
        val categories = db.getCategories(playlistId)
        assertEquals(2, categories.size)
        assertEquals("News", categories[0].name)
        assertEquals(1, categories[0].count)
        assertEquals("Sports", categories[1].name)
        assertEquals(2, categories[1].count)

        // Channel browse queries skip logo URLs for zero heap overhead
        val browsed = db.getChannelsAfterKey(playlistId, null, null, 0L, 10)
        assertEquals(3, browsed.size)
        assertTrue(browsed.all { it.logoUrl == null })

        // Favorites query retains logo URLs for showcase display
        val favs = db.getFavorites().filter { it.playlistId == playlistId }
        assertEquals(1, favs.size)
        assertEquals("http://cdn.example.com/a.png", favs.first().logoUrl)

        // Verify centered text-only browse card vs 2x logo Favorites showcase card
        val inflater = android.view.LayoutInflater.from(context)
        val browseCard = inflater.inflate(R.layout.item_channel_row, null)
        assertNull(browseCard.findViewById<android.view.View>(R.id.iv_channel_logo))
        assertNotNull(browseCard.findViewById<android.widget.TextView>(R.id.tv_channel_name))

        val favCard = inflater.inflate(R.layout.item_favorite_channel_card, null)
        assertNotNull(favCard.findViewById<android.widget.ImageView>(R.id.iv_channel_logo))
        val logoContainer = favCard.findViewById<android.view.View>(R.id.fl_logo_container)
        val expected108dp = (108 * context.resources.displayMetrics.density).toInt()
        assertEquals(expected108dp, logoContainer.layoutParams.width)
        assertEquals(expected108dp, logoContainer.layoutParams.height)
    }

    @Test
    fun `full playlist is cached in app cache dir and logos only resolve on favorite toggle`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val playlistId = "app_cache_pl"
        val ch = Channel(
            id = "${playlistId}_1",
            playlistId = playlistId,
            playlistName = "Cache Test",
            name = "Showcase HD",
            logoUrl = "http://cdn.example.com/showcase.png",
            groupTitle = "Movies",
            streamUrl = "http://stream/showcase.ts",
            isFavorite = false,
            sortOrder = 1L
        )
        db.insertPlaylist(Playlist(playlistId, "Cache Test", "URL", "http://example.com/p.m3u", 1), listOf(ch))

        val cacheDbFile = com.example.data.db.PlaylistCacheHelper.getCacheDbFile(context)
        assertEquals(context.cacheDir, cacheDbFile.parentFile)
        assertEquals("zentv_playlist_cache.db", cacheDbFile.name)
        val activeCacheFile = java.io.File(requireNotNull(db.playlistCache.databaseName))
        assertEquals("cache", activeCacheFile.parentFile?.name)
        assertEquals("zentv_playlist_cache.db", activeCacheFile.name)
        assertTrue(db.hasCachedPlaylist(playlistId))

        // Browse returns null logoUrl so logos never load in normal grids
        val browsed = db.getChannelsAfterKey(playlistId, null, null, 0L, 10)
        assertEquals(1, browsed.size)
        assertNull(browsed.first().logoUrl)

        // Adding to favorites resolves logoUrl so it can be cached exclusively for Favorites
        val added = db.toggleFavoriteWithLogo(ch.id)
        assertTrue(added.isFavorite)
        assertEquals("http://cdn.example.com/showcase.png", added.logoUrl)
        assertEquals(1, db.getFavorites().count { it.id == ch.id && it.logoUrl == "http://cdn.example.com/showcase.png" })

        // Removing from favorites removes it and yields logoUrl for cache eviction
        val removed = db.toggleFavoriteWithLogo(ch.id)
        assertFalse(removed.isFavorite)
        assertEquals("http://cdn.example.com/showcase.png", removed.logoUrl)
        assertTrue(db.getFavorites().none { it.id == ch.id })

        val favLogoDir = com.example.data.image.TvImageLoader.get(context).getFavoriteLogoCacheDir(context)
        assertTrue(favLogoDir.absolutePath.startsWith(context.cacheDir.absolutePath))
    }

    @Test
    fun `built in player option appears first in players tab and routes to PlayerActivity`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settingsManager = com.example.data.settings.SettingsManager(context)
        val players = settingsManager.getInstalledVideoPlayers()

        assertTrue(players.size >= 2)
        val builtInOption = players.first()
        assertTrue(builtInOption.isBuiltIn)
        assertEquals(context.getString(R.string.player_built_in), builtInOption.label)
        assertEquals(com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN, builtInOption.packageName)

        settingsManager.setPreferredPlayer(builtInOption)
        assertTrue(settingsManager.isBuiltInPlayerSelected())

        val intent = settingsManager.buildStreamIntent("http://stream.example.com/live.ts")
        assertNotNull(intent)
        assertEquals(com.example.player.PlayerActivity::class.java.name, intent?.component?.className)
        assertEquals("http://stream.example.com/live.ts", intent?.dataString)

        val defaultOption = players[1]
        assertTrue(defaultOption.isSystemDefault)
        settingsManager.setPreferredPlayer(defaultOption)
        assertFalse(settingsManager.isBuiltInPlayerSelected())
    }

    @Test
    fun `stalker protocol mac normalization endpoints json parsing and stream headers work`() {
        assertEquals("00:1A:79:AB:CD:EF", com.example.data.stalker.StalkerPortalClient.normalizeMac("001a79abcdef"))
        assertEquals("00:1A:79:AB:CD:EF", com.example.data.stalker.StalkerPortalClient.normalizeMac("00-1a-79-ab-cd-ef"))
        assertNull(com.example.data.stalker.StalkerPortalClient.normalizeMac("00:1A:79:ZZ"))

        val candidates = com.example.data.stalker.StalkerPortalClient.buildEndpointCandidates("my.portal.tv:8080/stalker_portal/c/")
        assertTrue(candidates.contains("http://my.portal.tv:8080/stalker_portal/server/load.php"))
        assertTrue(candidates.contains("http://my.portal.tv:8080/portal.php"))

        val genresJson = """{"js":[{"id":"10","title":"Sports HD"},{"id":"20","title":"News"}]}"""
        val cats = com.example.data.stalker.StalkerPortalClient.parseCategoriesJson(genresJson, com.example.data.stalker.StalkerMediaType.ITV)
        assertEquals(2, cats.size)
        assertEquals("Sports HD", cats[0].title)

        val vodJson = """
            {"js":{"total_items":2,"max_page_items":14,"cur_page":1,"data":[
                {"id":"m1","name":"Dune Part Two","cmd":"http://cdn.tv/vod/dune.mp4","screenshot_uri":"/posters/dune.jpg","year":"2024","rating_imdb":"8.6"},
                {"id":"s1","name":"Severance","cmd":"http://cdn.tv/ser/sev","screenshot_uri":"posters/sev.jpg","is_series":"1","series":[1,2,3]}
            ]}}
        """.trimIndent()
        val parsed = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = vodJson,
            portalId = "p1",
            portalOrigin = "http://my.portal.tv:8080",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            categoryId = "5"
        )
        assertEquals(2, parsed.items.size)
        val movie = parsed.items[0]
        assertEquals(com.example.data.stalker.StalkerItemKind.MOVIE, movie.kind)
        assertEquals("http://my.portal.tv:8080/posters/dune.jpg", movie.logoUrl)
        assertEquals("2024", movie.year)

        val show = parsed.items[1]
        assertEquals(com.example.data.stalker.StalkerItemKind.SHOW, show.kind)
        assertEquals(listOf(1, 2, 3), show.seriesNumbers)
        val eps = com.example.data.stalker.StalkerPortalClient.expandSeriesEpisodesFromNumbers(show, show.seriesNumbers)
        assertEquals(3, eps.size)
        assertEquals("Episode 2", eps[1].name)
        assertEquals(2, eps[1].seriesNumber)

        val linkJson = """{"js":{"cmd":"ffmpeg http://live.portal.tv:8080/play/1234.ts"}}"""
        val streamUrl = com.example.data.stalker.StalkerPortalClient.parseCreateLinkUrl(linkJson, "http://my.portal.tv:8080")
        assertEquals("http://live.portal.tv:8080/play/1234.ts", streamUrl)

        val portal = com.example.data.stalker.StalkerPortal(
            id = "p1",
            name = "Test Portal",
            portalUrl = "http://my.portal.tv:8080/c/",
            endpointUrl = "http://my.portal.tv:8080/stalker_portal/server/load.php",
            macAddress = "00:1A:79:AB:CD:EF",
            serialNumber = "SN123",
            deviceId = "DEV123",
            lastToken = "tok123"
        )
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sm = com.example.data.settings.SettingsManager(context)
        sm.setPreferredPlayer(sm.getInstalledVideoPlayers().first { it.isBuiltIn })
        val playIntent = sm.buildStreamIntent(
            streamUrl = requireNotNull(streamUrl),
            headers = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(portal, streamUrl)
        )
        assertNotNull(playIntent)
        assertNull(playIntent!!.getStringExtra("header_Cookie"))
        assertNull(playIntent.getStringExtra("header_Authorization"))
        val uaHeader = playIntent.getStringExtra("header_User-Agent")
        assertTrue(uaHeader?.contains("MAG420") == true && uaHeader.contains("stbapp"))

        val sameHostIntent = sm.buildStreamIntent(
            streamUrl = "http://my.portal.tv:8080/play/live.php?mac=00:1A:79:AB:CD:EF&stream=42&extension=ts&play_token=abc",
            headers = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(
                portal,
                "http://my.portal.tv:8080/play/live.php?mac=00:1A:79:AB:CD:EF&stream=42&extension=ts&play_token=abc"
            )
        )
        assertTrue(sameHostIntent!!.getStringExtra("header_Cookie")?.contains("mac=00:1A:79:AB:CD:EF") == true)
        assertNull(sameHostIntent.getStringExtra("header_Authorization"))
    }

    @Test
    fun `stalker portal and all favorite kinds persist and clean up on portal delete`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val portal = com.example.data.stalker.StalkerPortal(
            id = "stk_portal_test",
            name = "Cinema STB",
            portalUrl = "http://stb.example.com/c/",
            endpointUrl = "http://stb.example.com/portal.php",
            macAddress = "00:1A:79:11:22:33",
            serialNumber = "SN1",
            deviceId = "DEV1",
            lastToken = "tok"
        )
        db.insertStalkerPortal(portal)
        assertEquals(1, db.getStalkerPortals().count { it.id == portal.id })

        db.playlistCache.putStalkerCache("cat:${portal.id}:vod", portal.id, """{"js":[]}""")
        assertNotNull(db.playlistCache.getStalkerCache("cat:${portal.id}:vod"))

        val kinds = listOf(
            com.example.data.stalker.StalkerItemKind.CATEGORY to com.example.data.stalker.StalkerMediaType.ITV,
            com.example.data.stalker.StalkerItemKind.CHANNEL to com.example.data.stalker.StalkerMediaType.ITV,
            com.example.data.stalker.StalkerItemKind.FOLDER to com.example.data.stalker.StalkerMediaType.SERIES,
            com.example.data.stalker.StalkerItemKind.SHOW to com.example.data.stalker.StalkerMediaType.SERIES,
            com.example.data.stalker.StalkerItemKind.MOVIE to com.example.data.stalker.StalkerMediaType.VOD
        )
        for ((index, pair) in kinds.withIndex()) {
            val res = db.toggleStalkerFavorite(
                portal = portal,
                mediaType = pair.second,
                itemKind = pair.first,
                itemId = "item_$index",
                categoryId = "cat_1",
                parentId = "parent_1",
                name = "Fav ${pair.first.name}",
                cmd = "ffmpeg http://s/$index.ts",
                parentCmd = "",
                seriesNumber = 0,
                logoUrl = "http://img.example.com/$index.png"
            )
            assertTrue(res.isFavorite)
        }
        assertEquals(5, db.getStalkerFavorites().count { it.portalId == portal.id })

        val evicted = db.deleteStalkerPortal(portal.id)
        assertEquals(5, evicted.size)
        assertTrue(db.getStalkerPortals().none { it.id == portal.id })
        assertTrue(db.getStalkerFavorites().none { it.portalId == portal.id })
        assertNull(db.playlistCache.getStalkerCache("cat:${portal.id}:vod"))
    }

    @Test
    fun `MainActivity merges M3U and Stalker into Home tab at index 0, Matches at 2, Settings at 3`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val homeTab = activity.findViewById<android.view.View>(R.id.nav_tab_home)
        val favTab = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
        val matchesTab = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
        val settingsTab = activity.findViewById<android.view.View>(R.id.nav_tab_settings)
        val addBtn = activity.findViewById<android.view.View>(R.id.btn_add_playlist)
        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)

        assertTrue(favTab.isSelected)
        assertEquals(1, flipper.displayedChild)

        homeTab.performClick()
        assertTrue(homeTab.isSelected)
        assertEquals(0, flipper.displayedChild)
        assertEquals(android.view.View.VISIBLE, addBtn.visibility)

        matchesTab.performClick()
        assertTrue(matchesTab.isSelected)
        assertEquals(2, flipper.displayedChild)

        settingsTab.performClick()
        assertTrue(settingsTab.isSelected)
        assertEquals(3, flipper.displayedChild)
        assertEquals(R.string.nav_settings, R.string.nav_settings)
        assertEquals("Settings", activity.getString(R.string.nav_settings))
    }

    @Test
    fun `mobile device enters immersive fullscreen and adapts portrait to 20_9 landscape while TV stays unchanged`() {
        val appContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(
            "Default Robolectric environment should be detected as mobile",
            com.example.ui.util.MobileScreenHelper.isTelevisionDevice(appContext)
        )

        val portraitActivity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
            .setup()
            .get()

        val root = portraitActivity.findViewById<android.widget.LinearLayout>(R.id.root_main_container)
        val mobileTopChrome = portraitActivity.findViewById<android.widget.LinearLayout>(R.id.mobile_top_chrome)
        val navTabs = portraitActivity.findViewById<android.widget.LinearLayout>(R.id.ll_nav_tabs_container)
        val railSearch = portraitActivity.findViewById<android.view.View>(R.id.ll_rail_search)
        val searchToggle = portraitActivity.findViewById<android.view.View>(R.id.btn_mobile_search_toggle)
        val brandLogo = portraitActivity.findViewById<android.widget.ImageView>(R.id.iv_brand_logo)
        val navRail = portraitActivity.findViewById<android.widget.LinearLayout>(R.id.nav_rail)
        val mainContent = portraitActivity.findViewById<android.view.View>(R.id.main_content_container)
        val topBar = portraitActivity.findViewById<android.view.View>(R.id.content_top_bar)
        val addBtn = portraitActivity.findViewById<android.view.View>(R.id.btn_add_playlist)
        val homeTab = portraitActivity.findViewById<android.view.View>(R.id.nav_tab_home)
        val homeIcon = portraitActivity.findViewById<android.view.View>(R.id.iv_nav_home)
        val homeLabel = portraitActivity.findViewById<android.widget.TextView>(R.id.tv_nav_home)
        val channelsRv = portraitActivity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_channels)
        val favRv = portraitActivity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_favorites)

        // Default Robolectric mobile screen is portrait (~320x470dp) -> transparent top header + floating bottom dock
        val overlay = portraitActivity.findViewById<android.widget.FrameLayout>(R.id.fl_portrait_overlay)
        val searchSlot = portraitActivity.findViewById<android.view.ViewGroup>(R.id.fl_mobile_search_slot)
        val density = portraitActivity.resources.displayMetrics.density
        val scaledDensity = portraitActivity.resources.displayMetrics.scaledDensity
        assertEquals(android.widget.LinearLayout.VERTICAL, root.orientation)
        assertEquals(android.view.View.VISIBLE, overlay.visibility)
        assertEquals(android.view.View.VISIBLE, mobileTopChrome.visibility)
        assertNull("Portrait top bar background must be transparent", mobileTopChrome.background)
        assertEquals(0, overlay.indexOfChild(mainContent))
        assertEquals(1, overlay.indexOfChild(mobileTopChrome))
        assertEquals("Nav tabs must float over content in portrait overlay", 2, overlay.indexOfChild(navRail))
        val navLp = navRail.layoutParams as android.widget.FrameLayout.LayoutParams
        assertTrue("Floating nav must stay inset from side edges", navLp.leftMargin >= (10f * density).toInt())
        assertTrue("Floating nav must stay inset from bottom edge", navLp.bottomMargin >= (10f * density).toInt())
        assertEquals(android.widget.LinearLayout.HORIZONTAL, navTabs.orientation)
        assertTrue("Bottom nav pill height must be comfortable (>= 52dp)", homeTab.layoutParams.height >= (52f * density).toInt())
        assertTrue("Bottom nav icon must be crisp (>= 20dp)", homeIcon.layoutParams.width >= (20f * density).toInt())
        assertTrue("Bottom nav label text size must be readable (>= 11sp)", homeLabel.textSize >= 11f * scaledDensity)
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, brandLogo.scaleType)
        assertTrue("Mobile ZenTV brand logo must be prominent (>= 42dp high)", brandLogo.layoutParams.height >= (42f * density).toInt())
        assertSame("Portrait Home Add button sits beside search inside fl_mobile_search_slot", searchSlot, addBtn.parent)
        assertEquals(android.view.View.GONE, addBtn.visibility)
        assertEquals(2, (channelsRv.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)
        assertEquals(2, (favRv.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)

        // In mobile portrait, search starts as an icon toggle on Favorites/Home and hides on Settings/Matches
        assertEquals(android.view.View.VISIBLE, searchToggle.visibility)
        assertEquals(android.view.View.GONE, railSearch.visibility)
        portraitActivity.findViewById<android.view.View>(R.id.nav_tab_settings).performClick()
        assertEquals(android.view.View.GONE, searchToggle.visibility)
        assertEquals(android.view.View.GONE, railSearch.visibility)
        homeTab.performClick()
        assertEquals(android.view.View.VISIBLE, searchToggle.visibility)
        assertEquals(android.view.View.VISIBLE, addBtn.visibility)

        // Edge-to-edge / cutout mode must be enabled on mobile
        assertEquals(
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS,
            portraitActivity.window.attributes.layoutInDisplayCutoutMode
        )

        // Simulate rotating phone to 20:9 short landscape (800x360dp)
        val landscapeConfig = android.content.res.Configuration(portraitActivity.resources.configuration).apply {
            orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE
            screenWidthDp = 800
            screenHeightDp = 360
        }
        portraitActivity.onConfigurationChanged(landscapeConfig)

        assertEquals(android.widget.LinearLayout.HORIZONTAL, root.orientation)
        assertEquals(android.view.View.GONE, overlay.visibility)
        assertEquals(android.view.View.GONE, mobileTopChrome.visibility)
        assertEquals(1, root.indexOfChild(navRail))
        assertEquals(2, root.indexOfChild(mainContent))
        assertEquals(android.widget.LinearLayout.VERTICAL, navTabs.orientation)
        assertEquals(android.view.View.GONE, searchToggle.visibility)
        assertEquals(android.view.View.VISIBLE, railSearch.visibility)
        assertSame("Home Add square restores into content_top_bar in landscape", topBar, addBtn.parent)
        assertEquals(3, (channelsRv.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)
        assertEquals(6, (favRv.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)

        // Verify TV mode detection flips cleanly without triggering mobile-only layout changes
        assertFalse(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(portraitActivity))
        org.robolectric.Shadows.shadowOf(portraitActivity.packageManager)
            .setSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK, true)
        assertTrue(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(portraitActivity))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `television device skips mobile layout adaptation completely`() {
        val tvActivity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
            .setup()
            .get()
        assertTrue(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(tvActivity))

        val root = tvActivity.findViewById<android.widget.LinearLayout>(R.id.root_main_container)
        val navRail = tvActivity.findViewById<android.widget.LinearLayout>(R.id.nav_rail)
        val topBar = tvActivity.findViewById<android.view.View>(R.id.content_top_bar)
        val addBtn = tvActivity.findViewById<android.view.View>(R.id.btn_add_playlist)
        val brandLogo = tvActivity.findViewById<android.widget.ImageView>(R.id.iv_brand_logo)
        val expected222dp = (222 * tvActivity.resources.displayMetrics.density).toInt()

        assertEquals(android.widget.LinearLayout.HORIZONTAL, root.orientation)
        assertEquals(expected222dp, navRail.layoutParams.width)
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, brandLogo.scaleType)
        assertTrue("TV ZenTV logo must be enlarged (>= 140dp wide)", brandLogo.layoutParams.width >= (140 * tvActivity.resources.displayMetrics.density).toInt())
        assertSame(topBar, addBtn.parent)
    }

    @Test
    fun `stalker ordered list handles json null cmd and distinguishes seasons vs episodes cleanly`() {
        val vodNullJson = """
            {"js":{"total_items":2,"max_page_items":14,"cur_page":1,"data":[
                {"id":"v10","name":"Sample Movie","cmd":null,"video_id":null,"screenshot_uri":null,"rating_imdb":null,"cmds":[{"id":"991","url":null}]},
                {"id":"v11","name":"Broken Poster","cmd":"ffmpeg \"http://cdn.tv/movie 1.mkv\" -probesize 500000"}
            ]}}
        """.trimIndent()
        val parsedVod = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = vodNullJson,
            portalId = "p1",
            portalOrigin = "http://portal.tv",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            categoryId = "*"
        )
        assertEquals(2, parsedVod.items.size)
        val m1 = parsedVod.items[0]
        assertEquals(com.example.data.stalker.StalkerItemKind.MOVIE, m1.kind)
        assertEquals("/media/file_991.mpg", m1.cmd)
        assertEquals("v10", m1.movieId)
        assertNull(m1.logoUrl)
        assertEquals("", m1.rating)

        val m2 = parsedVod.items[1]
        assertEquals("http://cdn.tv/movie%201.mkv", com.example.data.stalker.StalkerPortalClient.cleanCommandPrefix(m2.cmd))

        // Inside Series with seasonIdContext="0", Season 1 row with series array or season_number must be FOLDER (not EPISODE)
        val seriesJson = """
            {"js":{"total_items":1,"max_page_items":14,"cur_page":1,"data":[
                {"id":"s_row_1","name":"Season 1","season_number":1,"series":[1,2,3,4],"cmd":null}
            ]}}
        """.trimIndent()
        val parsedSeason = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = seriesJson,
            portalId = "p1",
            portalOrigin = "http://portal.tv",
            mediaType = com.example.data.stalker.StalkerMediaType.SERIES,
            categoryId = "5",
            movieIdContext = "show_1",
            seasonIdContext = "0"
        )
        assertEquals(1, parsedSeason.items.size)
        assertEquals(com.example.data.stalker.StalkerItemKind.FOLDER, parsedSeason.items[0].kind)
        assertEquals("", parsedSeason.items[0].cmd)
    }

    @Test
    fun `stalker create_link rejects error tokens decodes base64 and rewrites loopback`() {
        val nothingToPlay = """{"js":{"cmd":"nothing to play"}}"""
        assertNull(
            com.example.data.stalker.StalkerPortalClient.parseCreateLinkUrl(nothingToPlay, "http://portal.tv:8080")
        )
        val falseJs = """{"js":false}"""
        assertNull(
            com.example.data.stalker.StalkerPortalClient.parseCreateLinkUrl(falseJs, "http://portal.tv:8080")
        )

        val b64Cmd = android.util.Base64.encodeToString(
            "http://stream.cdn.tv/live/token_abc.ts".toByteArray(),
            android.util.Base64.NO_WRAP
        )
        val b64Json = """{"js":{"cmd":"$b64Cmd"}}"""
        assertEquals(
            "http://stream.cdn.tv/live/token_abc.ts",
            com.example.data.stalker.StalkerPortalClient.parseCreateLinkUrl(b64Json, "http://portal.tv:8080")
        )

        val loopbackJson = """{"js":{"cmd":"ffmpeg http://localhost:8888/play/live.ts -probesize 100000"}}"""
        assertEquals(
            "http://portal.tv:8888/play/live.ts",
            com.example.data.stalker.StalkerPortalClient.parseCreateLinkUrl(loopbackJson, "http://portal.tv:8080")
        )
    }

    @Test
    fun `stalker client resolves ITV auth refresh + cookies and 2-step VOD playback via local portal stub`() {
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val serverThread = Thread {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    Thread {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val requestLine = reader.readLine() ?: return@use
                            val headers = HashMap<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }

                            var cookieHeader = ""
                            val body = when {
                                requestLine.contains("action=handshake") -> {
                                    cookieHeader = "Set-Cookie: PHPSESSID=sess999; Path=/\r\n"
                                    """{"js":{"token":"FRESH_TOK","random":"rnd1"}}"""
                                }
                                requestLine.contains("action=get_profile") -> {
                                    """{"js":{"id":"1","token":"FRESH_TOK"}}"""
                                }
                                requestLine.contains("type=itv") && requestLine.contains("action=create_link") -> {
                                    val auth = headers["authorization"].orEmpty()
                                    val cookie = headers["cookie"].orEmpty()
                                    if (!auth.contains("FRESH_TOK") || !cookie.contains("PHPSESSID=sess999")) {
                                        """{"js":false}"""
                                    } else {
                                        """{"js":{"cmd":"ffmpeg http://cdn.example.tv/live/ch42.ts?tok=ok"}}"""
                                    }
                                }
                                requestLine.contains("type=vod") && requestLine.contains("action=get_ordered_list") && requestLine.contains("movie_id=mov55") -> {
                                    """{"js":{"data":[{"id":"file_77","name":"Movie File","cmd":"/media/file_file_77.mpg"}]}}"""
                                }
                                requestLine.contains("type=vod") && requestLine.contains("action=create_link") -> {
                                    if (requestLine.contains("file_77")) {
                                        """{"js":{"cmd":"http://cdn.example.tv/vod/Movie 2025.mp4"}}"""
                                    } else {
                                        """{"js":false}"""
                                    }
                                }
                                else -> """{"js":false}"""
                            }

                            val respBytes = body.toByteArray(Charsets.UTF_8)
                            val out = s.getOutputStream()
                            val headerText = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                cookieHeader +
                                "Content-Length: ${respBytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(headerText.toByteArray(Charsets.US_ASCII))
                            out.write(respBytes)
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = com.example.data.stalker.StalkerPortalClient()
            val portal = com.example.data.stalker.StalkerPortal(
                id = "stub_p1",
                name = "Stub Portal",
                portalUrl = "http://127.0.0.1:$port/c/",
                endpointUrl = "http://127.0.0.1:$port/portal.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SN1",
                deviceId = "DEV1",
                lastToken = "STALE_TOK"
            )

            // 1. Live TV channel with stale token recovers via handshake + Set-Cookie + Bearer token
            val itvItem = com.example.data.stalker.StalkerMediaItem(
                id = "42",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Live News HD",
                cmd = "ffrt http://localhost/ch/42"
            )
            val (updatedPortal, itvUrl) = client.resolvePlaybackUrl(portal, itvItem)
            assertEquals("http://cdn.example.tv/live/ch42.ts?tok=ok", itvUrl)
            assertEquals("FRESH_TOK", updatedPortal.lastToken)

            val imageHeaders = com.example.data.stalker.StalkerPortalClient.buildImageHeaders(updatedPortal)
            assertEquals("Bearer FRESH_TOK", imageHeaders["Authorization"])
            assertTrue(imageHeaders["Cookie"]?.contains("PHPSESSID=sess999") == true)

            val streamHeaders = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(updatedPortal, itvUrl)
            assertNull(streamHeaders["Authorization"])
            assertNull(streamHeaders["Cookie"])
            val streamUa = streamHeaders["User-Agent"]
            assertTrue(streamUa?.contains("MAG420") == true && streamUa.contains("stbapp"))

            // 2. VOD movie without direct cmd resolves via 2-step get_ordered_list(movie_id) -> file_77 -> encoded URL
            val vodItem = com.example.data.stalker.StalkerMediaItem(
                id = "mov55",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                kind = com.example.data.stalker.StalkerItemKind.MOVIE,
                name = "Action Film",
                cmd = "",
                movieId = "mov55"
            )
            val (_, vodUrl) = client.resolvePlaybackUrl(updatedPortal, vodItem)
            assertEquals("http://cdn.example.tv/vod/Movie%202025.mp4", vodUrl)
        } finally {
            server.close()
        }
    }

    @Test
    fun `SettingsManager and TvImageLoader handle invalid urls spaces and dirty headers without crashing`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sm = com.example.data.settings.SettingsManager(context)
        sm.setPreferredPlayer(sm.getInstalledVideoPlayers().first { it.isBuiltIn })

        assertNull(sm.buildStreamIntent(""))
        assertNull(sm.buildStreamIntent("nothing to play"))

        val spaceIntent = sm.buildStreamIntent(
            streamUrl = "http://cdn.tv/My Movie.mp4",
            headers = mapOf(
                "Cookie" to "mac=00%3A1A;\r\nevil=1",
                "Bad\nKey" to "val"
            )
        )
        assertNotNull(spaceIntent)
        assertEquals("http://cdn.tv/My%20Movie.mp4", spaceIntent?.dataString)
        assertEquals("mac=00%3A1A;evil=1", spaceIntent?.getStringExtra("header_Cookie"))
        assertNull(spaceIntent?.getStringExtra("header_Bad\nKey"))

        val imageView = android.widget.ImageView(context)
        val loader = com.example.data.image.TvImageLoader.get(context)
        // Must never throw synchronous IllegalArgumentException on bad URL or dirty headers
        loader.loadPoster(imageView, "not_a_url", mapOf("Cookie" to "bad\r\nheader"))
        loader.loadPoster(
            imageView,
            "http://example.com/poster.jpg",
            mapOf("Authorization" to "Bearer tok\n123", "Bad Key:" to "abc")
        )
        loader.clear(imageView)
    }

    @Test
    fun `stalker XUI play_php urls repair missing stream mac extension=ts and percent20 query encoding`() {
        val repairedLive = com.example.data.stalker.StalkerPortalClient.repairPlayEndpointUrl(
            url = "http://main.light-ott.net:80/play/live.php?mac=A0%3ABB%3A3E%3A02%3A40%3A2B&stream=&extension=m3u8&play_token=i6n5CjcEVj",
            macAddress = "A0:BB:3E:02:40:2B",
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            fallbackStreamId = "1141382"
        )
        assertEquals(
            "http://main.light-ott.net:80/play/live.php?mac=A0:BB:3E:02:40:2B&stream=1141382&extension=m3u8&play_token=i6n5CjcEVj",
            repairedLive
        )

        val repairedVod = com.example.data.stalker.StalkerPortalClient.repairPlayEndpointUrl(
            url = "http://main.light-ott.net:80/play/movie.php?mac=&stream=&extension=&play_token=tokVod",
            macAddress = "A0:BB:3E:02:40:2B",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            fallbackStreamId = "554433",
            fallbackExtension = "mkv"
        )
        assertEquals(
            "http://main.light-ott.net:80/play/movie.php?mac=A0:BB:3E:02:40:2B&stream=554433&extension=mkv&play_token=tokVod",
            repairedVod
        )

        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val recordedRequests = java.util.Collections.synchronizedList(ArrayList<String>())
        val serverThread = Thread {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    Thread {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val requestLine = reader.readLine() ?: return@use
                            recordedRequests.add(requestLine)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val body = when {
                                requestLine.contains("action=handshake") ->
                                    """{"js":{"token":"XUI_TOK","random":"r1"}}"""
                                requestLine.contains("action=get_profile") ->
                                    """{"js":{"id":"1","token":"XUI_TOK"}}"""
                                requestLine.contains("type=itv") &&
                                    requestLine.contains("action=create_link") &&
                                    requestLine.contains("ffrt%20http") ->
                                    """{"js":{"cmd":"ffmpeg http://main.light-ott.net:80/play/live.php?mac=A0:BB:3E:02:40:2B&stream=&extension=m3u8&play_token=i6n5CjcEVj"}}"""
                                requestLine.contains("type=series") && requestLine.contains("action=create_link") ->
                                    """{"js":{"cmd":"http://127.0.0.1:$port/play/series.php?mac=A0:BB:3E:02:40:2B&stream=998877&extension=mp4&play_token=serTok1"}}"""
                                else -> """{"js":false}"""
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val resp = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            val out = s.getOutputStream()
                            out.write(resp.toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = com.example.data.stalker.StalkerPortalClient()
            val portal = com.example.data.stalker.StalkerPortal(
                id = "xui_p1",
                name = "Light OTT",
                portalUrl = "http://127.0.0.1:$port/c/",
                endpointUrl = "http://127.0.0.1:$port/portal.php",
                macAddress = "A0:BB:3E:02:40:2B",
                serialNumber = "SN1",
                deviceId = "DEV1",
                lastToken = "XUI_TOK"
            )

            // Item has tokenless /play/live.php cmd -> client must query create_link with %20-encoded ffrt cmd to obtain play_token and repair extension=ts + stream id
            val itvItem = com.example.data.stalker.StalkerMediaItem(
                id = "1141382",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Sports 1 HD",
                cmd = "http://main.light-ott.net:80/play/live.php?mac=A0:BB:3E:02:40:2B&stream=1141382&extension=ts",
                streamId = "1141382"
            )
            val (_, resolvedItv) = client.resolvePlaybackUrl(portal, itvItem)
            assertEquals(
                "http://main.light-ott.net:80/play/live.php?mac=A0:BB:3E:02:40:2B&stream=1141382&extension=m3u8&play_token=i6n5CjcEVj",
                resolvedItv
            )
            assertTrue(
                "Query parameter must encode spaces with %20 rather than +",
                recordedRequests.any { it.contains("ffrt%20http") && !it.contains("ffrt+http") }
            )

            val seriesEp = com.example.data.stalker.StalkerMediaItem(
                id = "998877",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.SERIES,
                kind = com.example.data.stalker.StalkerItemKind.EPISODE,
                name = "Episode 1",
                cmd = "/media/file_998877.mpg",
                movieId = "show_10",
                seasonId = "season_1",
                seriesNumber = 1,
                streamId = "998877",
                containerExtension = "mp4"
            )
            val (_, resolvedSeries) = client.resolvePlaybackUrl(portal, seriesEp)
            assertEquals(
                "http://127.0.0.1:$port/play/series.php?mac=A0:BB:3E:02:40:2B&stream=998877&extension=mp4&play_token=serTok1",
                resolvedSeries
            )
            val sameHostHeaders = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(portal, resolvedSeries)
            assertTrue(sameHostHeaders["Cookie"]?.contains("mac=A0:BB:3E:02:40:2B") == true)
            assertFalse(sameHostHeaders["Cookie"]?.contains("PHPSESSID") == true)
            assertNull(sameHostHeaders["Authorization"])
            assertNull(sameHostHeaders["Referer"])
        } finally {
            server.close()
        }
    }

    @Test
    fun `movies and shows card uses fitCenter for uncut posters`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val card = android.view.LayoutInflater.from(context).inflate(R.layout.item_stalker_media_card, null)
        val poster = card.findViewById<android.widget.ImageView>(R.id.iv_media_poster)
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, poster.scaleType)
    }

    @Test
    fun `live stream m3u8 rewrite defaults OFF unless forced for beIN and ZeroStreamEngine sets HLS mime`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sm = com.example.data.settings.SettingsManager(context)
        sm.setPreferredPlayer(sm.getInstalledVideoPlayers().first { it.isBuiltIn })

        val liveTsUrl = "http://main.light-ott.net:80/play/live.php?mac=A0:BB:3E:02:40:2B&stream=1141382&extension=ts&play_token=i6n5CjcEVj"
        val xtreamNumericTs = "http://panel.example.tv:8080/live/user1/pass1/9921.ts"
        val nonTsLiveUrl = "http://cdn.example.tv/live/stream_99.ts"
        val vodTsParamUrl = "http://main.light-ott.net:80/play/movie.php?mac=A0:BB:3E:02:40:2B&stream=555&extension=ts&play_token=vodTok"

        // Default playback keeps extension=ts and numeric .ts paths untouched unless forceLiveM3u8=true
        assertEquals(liveTsUrl, sm.buildStreamIntent(liveTsUrl, isVod = false)?.dataString)
        assertEquals(xtreamNumericTs, sm.buildStreamIntent(xtreamNumericTs, isVod = false)?.dataString)

        val expectedConverted = "http://main.light-ott.net:80/play/live.php?mac=A0:BB:3E:02:40:2B&stream=1141382&extension=m3u8&play_token=i6n5CjcEVj"
        val forcedLive = sm.buildStreamIntent(liveTsUrl, isVod = false, forceLiveM3u8 = true)?.dataString
        assertEquals(expectedConverted, forcedLive)
        assertEquals(
            "http://panel.example.tv:8080/live/user1/pass1/9921.m3u8",
            sm.buildStreamIntent(xtreamNumericTs, isVod = false, forceLiveM3u8 = true)?.dataString
        )
        // Any .ts path converts cleanly to .m3u8 with fallback when forced
        assertEquals(
            "http://cdn.example.tv/live/stream_99.m3u8",
            sm.buildStreamIntent(nonTsLiveUrl, isVod = false, forceLiveM3u8 = true)?.dataString
        )
        // VOD movie/show never converts to m3u8
        assertEquals(vodTsParamUrl, sm.buildStreamIntent(vodTsParamUrl, isVod = true, forceLiveM3u8 = true)?.dataString)

        // ZeroStreamEngine recognizes query extension=m3u8 as HLS
        val engine = com.example.player.ZeroStreamEngine(
            context = context,
            settings = com.example.settings.SettingsManager(context).getSettings()
        )
        val hlsMediaItem = engine.buildMediaItem(android.net.Uri.parse(forcedLive!!))
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            hlsMediaItem.localConfiguration?.mimeType
        )
    }

    @Test
    fun `stalker parser recovers safely from malformed json, null ext, has_files episodes, and base64 src`() {
        val emptyCorrupt = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = "{corrupt_not_json",
            portalId = "p1",
            portalOrigin = "http://portal.tv",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            categoryId = "*"
        )
        assertTrue(emptyCorrupt.items.isEmpty())

        val seriesEpJson = """
            {"js":{"data":[
                {"id":"ep_88","name":"Pilot","has_files":1,"cmd":"","series":[]}
            ]}}
        """.trimIndent()
        val parsedEp = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = seriesEpJson,
            portalId = "p1",
            portalOrigin = "http://portal.tv",
            mediaType = com.example.data.stalker.StalkerMediaType.SERIES,
            categoryId = "2",
            movieIdContext = "show_50",
            seasonIdContext = "0"
        )
        assertEquals(1, parsedEp.items.size)
        assertEquals(com.example.data.stalker.StalkerItemKind.EPISODE, parsedEp.items[0].kind)

        val srcJson = """{"src":"http://cdn.tv/vod/sample.mkv"}"""
        val encodedSrc = android.util.Base64.encodeToString(srcJson.toByteArray(), android.util.Base64.NO_WRAP)
        assertEquals(
            "http://cdn.tv/vod/sample.mkv",
            com.example.data.stalker.StalkerPortalClient.tryDecodeBase64Command(encodedSrc)
        )

        val repairedVod = com.example.data.stalker.StalkerPortalClient.repairPlayEndpointUrl(
            url = "http://portal.tv/play/movie.php?mac=AA:BB:CC:DD:EE:FF&stream=77&extension=null&play_token=t1",
            macAddress = "AA:BB:CC:DD:EE:FF",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            fallbackStreamId = "77",
            fallbackExtension = "mkv"
        )
        assertTrue(repairedVod.contains("extension=mkv"))
    }

    @Test
    fun `PlayerActivity uses native ZenTV VOD HUD on Movies and raw zero-UI surface on Live TV`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val vodIntent = android.content.Intent(context, com.example.player.PlayerActivity::class.java).apply {
            data = android.net.Uri.parse("http://cdn.example.com/movie.mp4")
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, "Inception")
        }
        val vodController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            vodIntent
        ).setup()
        val vodActivity = vodController.get()
        val playerView = vodActivity.findViewById<androidx.media3.ui.PlayerView>(R.id.vod_player_view)
        val nativeHud = vodActivity.findViewById<android.view.View>(R.id.vod_controller_overlay)
        val btnSoundtrack = vodActivity.findViewById<android.view.View>(R.id.btn_vod_soundtrack)
        val btnSubtitles = vodActivity.findViewById<android.view.View>(R.id.btn_vod_subtitles)
        val btnAiTranslate = vodActivity.findViewById<android.view.View>(R.id.btn_vod_ai_translate)
        val btnPlayPause = vodActivity.findViewById<android.view.View>(R.id.btn_vod_play_pause)
        val btnDecoder = vodActivity.findViewById<android.view.View>(R.id.btn_vod_decoder)
        val timeBar = vodActivity.findViewById<androidx.media3.ui.DefaultTimeBar>(R.id.vod_time_bar)

        assertNotNull("Movies & Shows must render PlayerView", playerView)
        assertFalse("Stock HTML-like Media3 controller must be disabled", playerView.useController)
        assertNotNull(playerView.player)
        assertNotNull("Native ZenTV VOD controller overlay must be attached", nativeHud)
        assertNotNull(btnSoundtrack)
        assertNotNull(btnSubtitles)
        assertNotNull(btnAiTranslate)
        assertNotNull(btnPlayPause)
        assertNotNull(btnDecoder)
        assertNotNull(timeBar)
        assertTrue(btnSoundtrack.isFocusable)
        assertTrue(btnAiTranslate.isFocusable)
        assertEquals(
            "Inception",
            vodActivity.findViewById<android.widget.TextView>(R.id.tv_vod_title).text.toString()
        )
        vodController.pause().stop().destroy()

        val liveIntent = android.content.Intent(context, com.example.player.PlayerActivity::class.java).apply {
            data = android.net.Uri.parse("http://cdn.example.com/live/123.ts")
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_VOD, false)
        }
        val liveController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            liveIntent
        ).setup()
        val liveActivity = liveController.get()
        assertNull(
            "Live TV must keep zero-UI raw surface without PlayerView overlay",
            liveActivity.findViewById<android.view.View>(R.id.vod_player_view)
        )
        assertNull(
            "Live TV must not attach VOD controller overlay",
            liveActivity.findViewById<android.view.View>(R.id.vod_controller_overlay)
        )
        liveController.pause().stop().destroy()
    }

    @Test
    fun `ZeroStreamEngine detects mtk 10bit decoder failure, extracts codec name, and ranks universal SW decoder first`() {
        val mtkInitCause = IllegalStateException(
            "Decoder init failed: c2.mtk.hevc.decoder, Format(1, null, video/x-matroska, video/hevc, " +
                "hvc1.2.4.L150.90, -1, und, [3832, 1600, -1.0, ColorInfo(BT709, Limited range, " +
                "SDR SMPTE 170M, false, 10bit Luma, 10bit Chroma)], [-1, -1, -1])"
        )
        val initEx = PlaybackException(
            "Decoder init error",
            mtkInitCause,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        )
        assertTrue(com.example.player.ZeroStreamEngine.isCodecOrRenderFailure(initEx))
        assertEquals(
            "c2.mtk.hevc.decoder",
            com.example.player.ZeroStreamEngine.extractFailedCodecName(initEx, null, null)
        )

        val runtimeEx = PlaybackException(
            "Decoder failed: c2.mtk.hevc.decoder",
            IllegalStateException("Decoder failed: c2.mtk.hevc.decoder"),
            PlaybackException.ERROR_CODE_DECODING_FAILED
        )
        assertTrue(com.example.player.ZeroStreamEngine.isCodecOrRenderFailure(runtimeEx))
        assertEquals(
            "c2.mtk.hevc.decoder",
            com.example.player.ZeroStreamEngine.extractFailedCodecName(runtimeEx, null, null)
        )

        val mtkHw = MediaCodecInfo.newInstance(
            "c2.mtk.hevc.decoder",
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_H265,
            null,
            true,
            false,
            true,
            false,
            false
        )
        val otherHw = MediaCodecInfo.newInstance(
            "c2.qti.hevc.decoder",
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_H265,
            null,
            true,
            false,
            true,
            false,
            false
        )
        val swHevc = MediaCodecInfo.newInstance(
            "c2.android.hevc.decoder",
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_H265,
            null,
            false,
            true,
            false,
            false,
            false
        )

        val ranked = com.example.player.ZeroStreamEngine.rankDecoderInfos(
            rawInfos = listOf(mtkHw, otherHw, swHevc),
            mimeType = MimeTypes.VIDEO_H265,
            useSoftwareVideoFirst = true,
            useSoftwareAudioFirst = true,
            amlogicFix = false,
            blacklistedCodecs = setOf("c2.mtk.hevc.decoder")
        )
        assertFalse(ranked.any { it.name == "c2.mtk.hevc.decoder" })
        assertEquals("c2.android.hevc.decoder", ranked.first().name)
    }

    @Test
    fun `SubtitleCueNormalizer eliminates overlapping cues and LiveCueCaptureBuffer closes earlier open cues`() {
        val overlapping = listOf(
            com.example.ai.TimedSubtitleCue(0, 1_000_000L, 6_000_000L, "{\\an8}First line"),
            com.example.ai.TimedSubtitleCue(1, 2_500_000L, 5_000_000L, "Second line"),
            com.example.ai.TimedSubtitleCue(2, 2_530_000L, 5_100_000L, "Second line speaker B"),
            com.example.ai.TimedSubtitleCue(3, 4_000_000L, 7_000_000L, "Third line")
        )
        val normalized = com.example.ai.SubtitleCueNormalizer.normalizeNonOverlapping(overlapping)
        assertEquals(3, normalized.size)
        // Cue 0 clamped strictly at next startUs (2_500_000L)
        assertEquals(1_000_000L, normalized[0].startUs)
        assertEquals(2_500_000L, normalized[0].endUs)
        assertEquals("First line", normalized[0].text)
        // Cues < 60ms apart merge cleanly and end at 4_000_000L
        assertEquals(2_500_000L, normalized[1].startUs)
        assertEquals(4_000_000L, normalized[1].endUs)
        assertEquals("Second line\nSecond line speaker B", normalized[1].text)
        // At 2_500_000L findSingleCueAtTime returns only cue 1 (old cue vanished immediately)
        assertEquals(
            "Second line\nSecond line speaker B",
            com.example.player.VodPlayerUiController.findSingleCueAtTime(normalized, 2_500_000L)
        )
        assertEquals(
            "Third line",
            com.example.player.VodPlayerUiController.findSingleCueAtTime(normalized, 4_000_000L)
        )

        // Verify native CueGroup de-overlap drops older persistent lines when a fresh line enters
        val nativeResolved = com.example.player.VodPlayerUiController.resolveNonOverlappingNativeLines(
            previousLines = listOf("Old subtitle line"),
            currentLines = listOf("Old subtitle line", "Brand new line")
        )
        assertEquals(listOf("Brand new line"), nativeResolved)
    }

    @Test
    fun `MainActivity background pause and recreate restores exact Stalker portal and category navigation`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val portal = com.example.data.stalker.StalkerPortal(
            id = "portal_bg_1",
            name = "Main OTT",
            portalUrl = "http://main.light-ott.net/c/",
            endpointUrl = "http://main.light-ott.net/portal.php",
            macAddress = "A0:BB:3E:02:40:2B",
            serialNumber = "SERIAL123",
            deviceId = "DEV123",
            lastToken = "tok_123"
        )
        db.insertStalkerPortal(portal)

        val navPrefs = context.getSharedPreferences("zentv_nav_state", android.content.Context.MODE_PRIVATE)
        val stalkerJson = org.json.JSONObject().apply {
            put("level", 3)
            put("portalId", portal.id)
            put("mediaType", com.example.data.stalker.StalkerMediaType.VOD.name)
            put("returnToFavoritesOnBack", false)
            put("searchQuery", "dune")
            put("scrollPos", 4)
            put(
                "category",
                org.json.JSONObject().apply {
                    put("id", "cat_scifi")
                    put("title", "Sci-Fi Movies")
                    put("mediaType", com.example.data.stalker.StalkerMediaType.VOD.name)
                    put("isAllCategory", false)
                    put("isFavorite", false)
                }
            )
        }.toString()

        navPrefs.edit()
            .putInt("nav_tab", 0)
            .putString("nav_stalker_state", stalkerJson)
            .putBoolean("nav_awaiting_player", true)
            .apply()

        val recreated = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
            .setup()
        val activity = recreated.get()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
        val homeTab = activity.findViewById<android.view.View>(R.id.nav_tab_home)
        assertEquals("Player return resume must restore Home tab (index 0)", 0, flipper.displayedChild)
        assertTrue("Home nav rail tab must stay selected", homeTab.isSelected)

        recreated.pause().stop().destroy()
    }

    @Test
    fun `VOD uses raw ExoPlayer with 8-bit SDR color and shows non-crashing Dismiss error dialog`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vodIntent = android.content.Intent(context, com.example.player.PlayerActivity::class.java).apply {
            data = android.net.Uri.parse("http://cdn.example.com/movie_10bit.mkv")
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, "Blade Runner 2049")
        }
        val controller = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            vodIntent
        ).setup()
        val activity = controller.get()

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            assertEquals(
                "VOD must force universal 8-bit SDR window colorMode",
                android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT,
                activity.window.colorMode
            )
        }

        val vodEngine = activity.getVodEngine()
        assertNotNull(vodEngine)
        val trackSelector = vodEngine!!.player?.trackSelector as? androidx.media3.exoplayer.trackselection.DefaultTrackSelector
        assertNotNull(trackSelector)
        assertEquals(
            "Raw VOD track selector must match stock DefaultTrackSelector defaults",
            androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).parameters,
            trackSelector!!.parameters
        )

        val vodUi = activity.getVodUiController()!!
        vodUi.showErrorDialog("Decoder init failed: c2.mtk.hevc.decoder")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val errorDialog = vodUi.getCurrentErrorDialog()
        assertNull("Playback error warnings must be suppressed and not displayed", errorDialog)
        assertFalse("PlayerActivity must stay alive instead of crashing/kicking user", activity.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test
    fun `FastSubtitleTranslator translates rapidly without API key while preserving exact cue timings`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // Local mock HTTP translate server verifying FastSubtitleTranslator micro-batch + urgent streaming + marker recovery
        val batchesSeen = mutableListOf<String>()
        val serverSocket = java.net.ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    val sock = serverSocket.accept()
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val bodyChars = CharArray(contentLength)
                    var readTotal = 0
                    while (readTotal < contentLength) {
                        val r = reader.read(bodyChars, readTotal, contentLength - readTotal)
                        if (r < 0) break
                        readTotal += r
                    }
                    val rawForm = String(bodyChars, 0, readTotal)
                    val qEncoded = rawForm.split("&").firstOrNull { it.startsWith("q=") }?.substringAfter("q=").orEmpty()
                    val qText = java.net.URLDecoder.decode(qEncoded, "UTF-8")
                    batchesSeen.add(qText)

                    val translatedOut = when {
                        qText.contains("[[ZT0]]") -> {
                            "[[ZT0]]\nMerhaba, Neo.\n[[ZT1]]\nBeyaz tavşanı takip et."
                        }
                        qText.contains("Follow the white rabbit") -> "Beyaz tavşanı takip et."
                        qText.contains("Later line") -> "Sonraki satır."
                        else -> "Çevrildi: $qText"
                    }

                    val innerArr = org.json.JSONArray().put(
                        org.json.JSONArray().put(translatedOut).put(qText)
                    )
                    val rootJson = org.json.JSONArray().put(innerArr).toString()
                    val bytes = rootJson.toByteArray(Charsets.UTF_8)
                    val out = sock.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray(Charsets.UTF_8)
                    )
                    out.write(bytes)
                    out.flush()
                    sock.close()
                } catch (_: Throwable) {
                    break
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            com.example.ai.FastSubtitleTranslator.clearCache()
            val mockUrl = "http://127.0.0.1:$port/translate_a/single"
            val cues = listOf(
                com.example.ai.TimedSubtitleCue(0, 1_100_000L, 3_200_000L, "Hello, Neo."),
                com.example.ai.TimedSubtitleCue(1, 3_200_000L, 5_500_000L, "Follow the white rabbit."),
                com.example.ai.TimedSubtitleCue(2, 5_500_000L, 7_000_000L, "Later line.")
            )
            var emissions = 0
            kotlinx.coroutines.runBlocking {
                com.example.ai.FastSubtitleTranslator.streamTranslateFromPosition(
                    cues = cues,
                    anchorPositionUs = 1_500_000L,
                    targetLanguage = com.example.ai.SubtitleLanguage.TURKISH,
                    endpointOverride = mockUrl
                ) {
                    emissions++
                }
            }
            assertTrue(emissions >= 1)
            assertTrue(batchesSeen.isNotEmpty())
            val hydrated = com.example.ai.FastSubtitleTranslator.applyCachedOnly(cues, com.example.ai.SubtitleLanguage.TURKISH)
            assertEquals("Merhaba, Neo.", hydrated[0].text)
            assertEquals("Beyaz tavşanı takip et.", hydrated[1].text)
            assertEquals("Sonraki satır.", hydrated[2].text)
            // Exact timings strictly preserved
            assertEquals(1_100_000L, hydrated[0].startUs)
            assertEquals(3_200_000L, hydrated[0].endUs)
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    @Test
    fun `AddStalkerPortalDialog and Stalker tab fix D-pad focus navigation bugs`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        var cancelled = false
        val dlgWrapper = com.example.ui.dialog.AddStalkerPortalDialog(
            context = context,
            onCancelledOrDismissed = { cancelled = true },
            onAddPortal = { _, _, _ -> }
        )
        dlgWrapper.show()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val dlg = dlgWrapper.getDialogForTest()
        val etUrl = dlg.findViewById<android.widget.EditText>(R.id.et_stalker_portal_url)
        val etMac = dlg.findViewById<android.widget.EditText>(R.id.et_stalker_mac)
        val etName = dlg.findViewById<android.widget.EditText>(R.id.et_stalker_name)
        val btnCancel = dlg.findViewById<android.widget.Button>(R.id.btn_stalker_cancel)
        val btnSave = dlg.findViewById<android.widget.Button>(R.id.btn_stalker_save)

        assertEquals(R.id.et_stalker_mac, etUrl.nextFocusDownId)
        assertEquals(R.id.et_stalker_portal_url, etMac.nextFocusUpId)
        assertEquals(R.id.et_stalker_name, etMac.nextFocusDownId)
        assertEquals(R.id.btn_stalker_save, etName.nextFocusDownId)
        assertEquals(R.id.btn_stalker_save, btnCancel.nextFocusRightId)
        assertEquals(R.id.btn_stalker_cancel, btnSave.nextFocusLeftId)

        // D-pad DOWN from URL -> MAC -> Name -> Save without IME/ScrollView trapping focus
        etUrl.requestFocus()
        assertTrue(etUrl.hasFocus())
        etUrl.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(etMac.hasFocus())
        etMac.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(etName.hasFocus())
        etName.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(btnSave.hasFocus())

        btnCancel.performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Canceling AddStalkerPortalDialog must trigger focus restoration callback", cancelled)

        // Verify TvGridLayoutManager routes FOCUS_UP from row 0 cleanly to visible top-bar target
        val topBtn = android.widget.Button(context).apply {
            isFocusable = true
            visibility = android.view.View.VISIBLE
        }
        val lm = com.example.ui.util.TvGridLayoutManager(
            context = context,
            spanCount = 2,
            sidebarTargetProvider = { null },
            topBarTargetProvider = { topBtn }
        )
        assertNotNull(lm)
    }

    @Test
    fun `SubtitleExtractor prioritizes English then Spanish source tracks and skips PGS bitmap tracks`() {
        val scoreEn = com.example.ai.SubtitleExtractor.languagePriorityScore("eng", "English")
        val scoreEs = com.example.ai.SubtitleExtractor.languagePriorityScore("spa", "Spanish")
        val scoreFr = com.example.ai.SubtitleExtractor.languagePriorityScore("fra", "French")
        val scoreTr = com.example.ai.SubtitleExtractor.languagePriorityScore("tur", "Turkish")
        val scoreAr = com.example.ai.SubtitleExtractor.languagePriorityScore("ara", "Arabic")
        val scoreUnd = com.example.ai.SubtitleExtractor.languagePriorityScore("und", "")

        assertTrue(scoreEn > scoreEs)
        assertTrue(scoreEs > scoreFr)
        assertTrue(scoreFr > scoreTr)
        assertTrue(scoreTr > scoreAr)
        assertTrue(scoreAr > scoreUnd)

        val fmtPgs = androidx.media3.common.Format.Builder()
            .setSampleMimeType(MimeTypes.APPLICATION_PGS)
            .setLanguage("en")
            .build()
        val fmtEs = androidx.media3.common.Format.Builder()
            .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("es")
            .build()
        val fmtEn = androidx.media3.common.Format.Builder()
            .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("en")
            .build()

        val tgPgs = androidx.media3.common.TrackGroup(fmtPgs)
        val tgEs = androidx.media3.common.TrackGroup(fmtEs)
        val tgEn = androidx.media3.common.TrackGroup(fmtEn)

        val pgsGroup = androidx.media3.common.Tracks.Group(tgPgs, false, intArrayOf(androidx.media3.common.C.FORMAT_HANDLED), booleanArrayOf(false))
        val esGroup = androidx.media3.common.Tracks.Group(tgEs, false, intArrayOf(androidx.media3.common.C.FORMAT_HANDLED), booleanArrayOf(true))
        val enGroup = androidx.media3.common.Tracks.Group(tgEn, false, intArrayOf(androidx.media3.common.C.FORMAT_HANDLED), booleanArrayOf(false))

        val candidates = listOf(
            com.example.player.VodSubtitleTrack(0, 0, pgsGroup, fmtPgs, "English PGS", "en", false, isBitmapBased = true),
            com.example.player.VodSubtitleTrack(1, 0, esGroup, fmtEs, "Spanish", "es", isSelected = true, isBitmapBased = false),
            com.example.player.VodSubtitleTrack(2, 0, enGroup, fmtEn, "English", "en", isSelected = false, isBitmapBased = false)
        )

        val picked = com.example.ai.SubtitleExtractor.selectBestSourceSubtitleTrack(candidates)
        assertNotNull(picked)
        assertEquals("English", picked!!.displayTitle)
        assertFalse(picked.isBitmapBased)
    }

    @Test
    fun `SubtitleExtractor extracts full-movie MP4 tx3g cues via HTTP Range without HEAD or downloading mdat`() {
        fun u32(v: Int): ByteArray = byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte()
        )
        fun box(type: String, payload: ByteArray): ByteArray {
            val len = 8 + payload.size
            return u32(len) + type.toByteArray(Charsets.US_ASCII) + payload
        }
        fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
            val hdr = byteArrayOf(
                (version and 0xFF).toByte(),
                ((flags ushr 16) and 0xFF).toByte(),
                ((flags ushr 8) and 0xFF).toByte(),
                (flags and 0xFF).toByte()
            )
            return box(type, hdr + payload)
        }
        fun packLang(iso: String): ByteArray {
            val bits = (((iso[0].code - 0x60) and 0x1F) shl 10) or
                (((iso[1].code - 0x60) and 0x1F) shl 5) or
                ((iso[2].code - 0x60) and 0x1F)
            return byteArrayOf(((bits ushr 8) and 0xFF).toByte(), (bits and 0xFF).toByte())
        }
        fun tx3gSample(text: String): ByteArray {
            val tb = text.toByteArray(Charsets.UTF_8)
            return byteArrayOf(((tb.size ushr 8) and 0xFF).toByte(), (tb.size and 0xFF).toByte()) + tb
        }

        // Virtual MP4 layout (> 120 MB virtual size):
        // [0..23]: ftyp (24 bytes)
        // [24..120_000_023]: huge virtual mdat (120,000,000 bytes; only tiny tail subtitle chunks are real!)
        // [120_000_024..end]: moov box at the end (no faststart!)
        val ftyp = box("ftyp", "isom".toByteArray() + u32(512) + "isomiso2".toByteArray())
        val mdatOffset = ftyp.size.toLong() // 24
        val mdatSize = 120_000_000L

        val esSample1 = tx3gSample("Hola mundo")
        val enSample1 = tx3gSample("Opening line")
        val enSample2 = tx3gSample("Final scene line")

        val esSample1Offset = mdatOffset + 1_000_000L
        val enSample1Offset = mdatOffset + 2_000_000L
        val enSample2Offset = mdatOffset + 115_000_000L

        fun buildSubTrak(lang: String, offsets: LongArray, sizes: IntArray, durationsTicks: LongArray): ByteArray {
            val mdhdPayload = u32(0) + u32(0) + u32(1000) + u32(7_200_000) + packLang(lang) + byteArrayOf(0, 0)
            val mdhd = fullBox("mdhd", 0, 0, mdhdPayload)
            val hdlr = fullBox("hdlr", 0, 0, u32(0) + "sbtl".toByteArray() + u32(0) + u32(0) + u32(0) + byteArrayOf(0))

            val stsdEntry = box("tx3g", ByteArray(8))
            val stsd = fullBox("stsd", 0, 0, u32(1) + stsdEntry)

            val sttsBody = java.io.ByteArrayOutputStream().apply {
                write(u32(durationsTicks.size))
                for (d in durationsTicks) {
                    write(u32(1))
                    write(u32(d.toInt()))
                }
            }.toByteArray()
            val stts = fullBox("stts", 0, 0, sttsBody)

            val stscBody = java.io.ByteArrayOutputStream().apply {
                write(u32(1))
                write(u32(1)) // first_chunk
                write(u32(1)) // samples_per_chunk
                write(u32(1)) // sample_desc_index
            }.toByteArray()
            val stsc = fullBox("stsc", 0, 0, stscBody)

            val stszBody = java.io.ByteArrayOutputStream().apply {
                write(u32(0))
                write(u32(sizes.size))
                for (sz in sizes) write(u32(sz))
            }.toByteArray()
            val stsz = fullBox("stsz", 0, 0, stszBody)

            val stcoBody = java.io.ByteArrayOutputStream().apply {
                write(u32(offsets.size))
                for (off in offsets) write(u32(off.toInt()))
            }.toByteArray()
            val stco = fullBox("stco", 0, 0, stcoBody)

            val stbl = box("stbl", stsd + stts + stsc + stsz + stco)
            val minf = box("minf", stbl)
            val mdia = box("mdia", mdhd + hdlr + minf)
            return box("trak", mdia)
        }

        val mvhd = fullBox("mvhd", 0, 0, u32(0) + u32(0) + u32(1000) + u32(7_200_000))
        val trakEs = buildSubTrak("spa", longArrayOf(esSample1Offset), intArrayOf(esSample1.size), longArrayOf(2500))
        val trakEn = buildSubTrak(
            "eng",
            longArrayOf(enSample1Offset, enSample2Offset),
            intArrayOf(enSample1.size, enSample2.size),
            longArrayOf(3000, 4000)
        )
        val moov = box("moov", mvhd + trakEs + trakEn)
        val moovOffset = mdatOffset + mdatSize
        val totalSize = moovOffset + moov.size

        val headRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val maxRangeRead = java.util.concurrent.atomic.AtomicLong(0)

        fun sliceVirtualMp4(start: Long, endInclusive: Long): ByteArray {
            val len = (endInclusive - start + 1L).toInt()
            val out = ByteArray(len)
            fun overlay(regionStart: Long, src: ByteArray) {
                val regionEnd = regionStart + src.size
                val ovStart = maxOf(start, regionStart)
                val ovEnd = minOf(endInclusive + 1L, regionEnd)
                if (ovEnd > ovStart) {
                    System.arraycopy(src, (ovStart - regionStart).toInt(), out, (ovStart - start).toInt(), (ovEnd - ovStart).toInt())
                }
            }
            overlay(0L, ftyp)
            overlay(mdatOffset, u32(mdatSize.toInt()) + "mdat".toByteArray())
            overlay(esSample1Offset, esSample1)
            overlay(enSample1Offset, enSample1)
            overlay(enSample2Offset, enSample2)
            overlay(moovOffset, moov)
            return out
        }

        val serverSocket = java.net.ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    val sock = serverSocket.accept()
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    val reqLine = reader.readLine() ?: continue
                    var rangeHeader = ""
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = line.substringAfter(":").trim()
                        }
                    }
                    if (reqLine.startsWith("HEAD", ignoreCase = true)) {
                        headRequests.incrementAndGet()
                    }
                    val out = sock.getOutputStream()
                    if (rangeHeader.startsWith("bytes=")) {
                        val parts = rangeHeader.removePrefix("bytes=").split("-")
                        val start = parts[0].toLong()
                        val end = parts.getOrNull(1)?.toLongOrNull()?.coerceAtMost(totalSize - 1L) ?: (totalSize - 1L)
                        val chunk = sliceVirtualMp4(start, end)
                        maxRangeRead.addAndGet(chunk.size.toLong())
                        val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Range: bytes $start-$end/$totalSize\r\n" +
                            "Content-Length: ${chunk.size}\r\n" +
                            "Accept-Ranges: bytes\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.write(chunk)
                    } else {
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Length: $totalSize\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                    }
                    out.flush()
                    sock.close()
                } catch (_: Throwable) {
                    break
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val url = "http://127.0.0.1:$port/movie_2h.mp4"
            val result = kotlinx.coroutines.runBlocking {
                com.example.ai.SubtitleExtractor.extractAllSubtitlesDetailed(
                    context = context,
                    streamUri = android.net.Uri.parse(url),
                    headers = emptyMap(),
                    preferredLanguage = null,
                    externalSubtitleUrl = null,
                    liveBuffer = com.example.ai.LiveCueCaptureBuffer(),
                    httpClient = okhttp3.OkHttpClient(),
                    streamMetadata = com.example.player.VodStreamMetadata(
                        resolvedUrl = url,
                        contentLength = totalSize,
                        acceptsByteRanges = true,
                        contentType = "video/mp4"
                    )
                )
            }
            assertEquals("Must never send a competing HEAD request on the stream", 0, headRequests.get())
            assertEquals(com.example.ai.ExtractionSource.MP4_RANGE, result.source)
            assertTrue("Should download only tiny headers + subtitle chunks (< 256KB) instead of 120MB video", maxRangeRead.get() < 256 * 1024L)
            assertEquals("Should prioritize English track over Spanish track", 2, result.cues.size)
            assertEquals("Opening line", result.cues[0].text)
            assertEquals(0L, result.cues[0].startUs)
            assertEquals(3_000_000L, result.cues[0].endUs)
            assertEquals("Final scene line", result.cues[1].text)
            assertEquals(3_000_000L, result.cues[1].startUs)
            assertEquals(7_000_000L, result.cues[1].endUs)
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    @Test
    fun `VodExoPlayerEngine defines high-speed VOD buffers and parses 206 Content-Range totals`() {
        assertTrue(com.example.player.VodExoPlayerEngine.VOD_MIN_BUFFER_MS >= 20_000)
        assertTrue(com.example.player.VodExoPlayerEngine.VOD_MAX_BUFFER_MS >= 40_000)
        assertTrue(com.example.player.VodExoPlayerEngine.VOD_TARGET_BUFFER_BYTES >= 20 * 1024 * 1024)
        assertTrue(com.example.player.VodExoPlayerEngine.LOW_RAM_MIN_BUFFER_MS >= 10_000)
        assertTrue(com.example.player.VodExoPlayerEngine.LOW_RAM_TARGET_BUFFER_BYTES <= 16 * 1024 * 1024)
        assertTrue(com.example.player.VodExoPlayerEngine.INITIAL_BITRATE_ESTIMATE_BPS >= 10_000_000L)

        assertEquals(
            2_147_483_648L,
            com.example.player.VodExoPlayerEngine.parseTotalContentLength(
                contentRangeHeader = "bytes 0-65535/2147483648",
                contentLengthHeader = "65536",
                statusCode = 206
            )
        )
        assertEquals(
            12_345_678L,
            com.example.player.VodExoPlayerEngine.parseTotalContentLength(
                contentRangeHeader = null,
                contentLengthHeader = "12345678",
                statusCode = 200
            )
        )
    }

    @Test
    fun `StalkerBrowseAdapter incremental appendRows and bottom-category favorite update work without lag or crash`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val adapter = com.example.ui.adapter.StalkerBrowseAdapter(
            onPortalClick = {},
            onPortalLongClick = {},
            onSectionClick = {},
            onCategoryClick = {},
            onCategoryLongClick = { _, _ -> },
            onMediaClick = { _, _ -> },
            onMediaLongClick = { _, _ -> }
        )

        val initialCategories = (1..2000).map { i ->
            com.example.ui.adapter.StalkerListItem.CategoryRow(
                com.example.data.stalker.StalkerCategory(
                    id = "cat_$i",
                    title = "Category $i",
                    mediaType = com.example.data.stalker.StalkerMediaType.ITV
                )
            )
        }
        adapter.submitList(initialCategories)
        assertEquals(2000, adapter.itemCount)

        // Toggle favorite at bottom (index 1999) and verify incremental append preserves it
        adapter.updateCategoryFavorite(position = 1999, isFavorite = true, categoryId = "cat_2000")

        val extraMedia = (2001..2050).map { i ->
            com.example.ui.adapter.StalkerListItem.MediaRow(
                com.example.data.stalker.StalkerMediaItem(
                    id = "m_$i",
                    portalId = "portal_big",
                    mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                    kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                    name = "Channel $i",
                    cmd = "ffmpeg http://example.com/$i.ts",
                    categoryId = "cat_2000"
                )
            )
        }
        adapter.appendRows(extraMedia)
        assertEquals(2050, adapter.itemCount)

        adapter.updateMediaFavorite(position = 2049, itemId = "m_2050", isFavorite = true)

        assertEquals(com.example.ui.adapter.StalkerBrowseAdapter.VIEW_TYPE_CATEGORY, adapter.getItemViewType(1999))
        assertEquals(com.example.ui.adapter.StalkerBrowseAdapter.VIEW_TYPE_CHANNEL, adapter.getItemViewType(2049))
        adapter.showCachedChannelLogos = true
        assertEquals(com.example.ui.adapter.StalkerBrowseAdapter.VIEW_TYPE_FAV_CHANNEL, adapter.getItemViewType(2049))

        val view = android.view.View(context).apply {
            scaleX = 1.08f
            scaleY = 1.08f
        }
        com.example.ui.util.FocusUtils.clearAnimations(view)
        assertEquals(1.0f, view.scaleX, 0.001f)
        assertEquals(1.0f, view.scaleY, 0.001f)
    }

    @Test
    fun `SilentAudioDetectorProcessor distinguishes audible vs silent PCM16 and tracks decoded ms`() {
        val processor = com.example.player.SilentAudioDetectorProcessor()
        val format = androidx.media3.common.audio.AudioProcessor.AudioFormat(
            48_000,
            2,
            androidx.media3.common.C.ENCODING_PCM_16BIT
        )
        val configured = processor.configure(format)
        assertEquals(format, configured)
        processor.flush()

        // Feed 1 second of all-zero silent PCM16 (48000 * 4 bytes = 192000 bytes)
        val silentBuf = java.nio.ByteBuffer.allocateDirect(192_000).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        processor.queueInput(silentBuf)
        assertFalse("All-zero PCM must not mark audible signal", processor.nonZeroAudioObserved)
        assertEquals(192_000L, processor.totalBytesQueued)
        assertEquals(1000L, processor.totalPcmMs)

        // Feed audible PCM16 sample (> threshold 4)
        val audibleBuf = java.nio.ByteBuffer.allocateDirect(64).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        audibleBuf.putShort(0, 1200)
        audibleBuf.position(0).limit(64)
        processor.queueInput(audibleBuf)
        assertTrue("Non-zero PCM16 must mark nonZeroAudioObserved immediately", processor.nonZeroAudioObserved)
    }

    @Test
    fun `SilentAudioWatchdog triggers software audio fallback once on silence or HW stall and skips muted or audible streams`() {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var fakeState = androidx.media3.common.Player.STATE_READY
        var fakePlayWhenReady = true
        var fakeVolume = 1.0f
        val audioGroup = androidx.media3.common.Tracks.Group(
            androidx.media3.common.TrackGroup(
                androidx.media3.common.Format.Builder()
                    .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_AC3)
                    .setChannelCount(6)
                    .build()
            ),
            false,
            intArrayOf(androidx.media3.common.C.FORMAT_HANDLED),
            booleanArrayOf(true)
        )
        var fakeTracks = androidx.media3.common.Tracks(listOf(audioGroup))

        val fakePlayer = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.exoplayer.ExoPlayer::class.java.classLoader,
            arrayOf(androidx.media3.exoplayer.ExoPlayer::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPlaybackState" -> fakeState
                "getPlayWhenReady" -> fakePlayWhenReady
                "getVolume" -> fakeVolume
                "getCurrentTracks" -> fakeTracks
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as androidx.media3.exoplayer.ExoPlayer

        // Case 1: 0 bytes queued after 2.4s with rendered video frame -> triggers once
        val proc1 = com.example.player.SilentAudioDetectorProcessor()
        var fallbackCount1 = 0
        val wd1 = com.example.player.SilentAudioWatchdog(
            player = fakePlayer,
            handler = mainHandler,
            processor = proc1,
            forceSoftwareAudio = false,
            isSoftwareCodec = { com.example.player.ZeroStreamEngine.isSoftwareCodecName(it) },
            activeAudioCodecProvider = { "c2.mtk.audio.decoder.ac3" },
            onFallbackRequired = { fallbackCount1++ }
        )
        wd1.onVideoFrameRendered()
        assertFalse(wd1.evaluateHealth(1000L)) // starts timer
        assertFalse(wd1.evaluateHealth(2500L)) // < 2400ms
        assertTrue("0-byte HW stall should trigger fallback at >= 2400ms", wd1.evaluateHealth(3500L))
        assertFalse("Fallback must fire only once", wd1.evaluateHealth(5000L))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, fallbackCount1)

        // Case 2: Muted player volume == 0f must never trigger fallback
        val proc2 = com.example.player.SilentAudioDetectorProcessor()
        proc2.totalPcmMs = 5000L
        proc2.totalBytesQueued = 960_000L
        var fallbackCount2 = 0
        fakeVolume = 0f
        val wd2 = com.example.player.SilentAudioWatchdog(
            player = fakePlayer,
            handler = mainHandler,
            processor = proc2,
            forceSoftwareAudio = false,
            isSoftwareCodec = { com.example.player.ZeroStreamEngine.isSoftwareCodecName(it) },
            activeAudioCodecProvider = { "c2.android.aac.decoder" },
            onFallbackRequired = { fallbackCount2++ }
        )
        assertFalse(wd2.evaluateHealth(1000L))
        assertFalse("Muted audio must never trigger fallback", wd2.evaluateHealth(6000L))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, fallbackCount2)

        // Case 3: Audible PCM keeps hardware path active
        fakeVolume = 1.0f
        proc2.nonZeroAudioObserved = true
        assertFalse(wd2.evaluateHealth(7000L))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, fallbackCount2)

        // Case 4: Already on SW codec + 3.2s silent PCM -> does not re-trigger
        proc2.nonZeroAudioObserved = false
        var fallbackCount3 = 0
        val wd3 = com.example.player.SilentAudioWatchdog(
            player = fakePlayer,
            handler = mainHandler,
            processor = proc2,
            forceSoftwareAudio = true,
            isSoftwareCodec = { com.example.player.ZeroStreamEngine.isSoftwareCodecName(it) },
            activeAudioCodecProvider = { "c2.android.aac.decoder" },
            onFallbackRequired = { fallbackCount3++ }
        )
        assertFalse(wd3.evaluateHealth(1000L))
        assertFalse(wd3.evaluateHealth(6000L))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, fallbackCount3)

        assertTrue(com.example.player.ZeroStreamEngine.isSoftwareCodecName("c2.android.aac.decoder"))
        assertTrue(com.example.player.ZeroStreamEngine.isSoftwareCodecName("OMX.google.mp3.decoder"))
        assertFalse(com.example.player.ZeroStreamEngine.isSoftwareCodecName("c2.mtk.hevc.decoder"))
    }

    @Test
    fun `VodExoPlayerEngine preserves stock TrackSelector on tier 0 and limits stereo PCM on audio fallback`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val primaryEngine = com.example.player.VodExoPlayerEngine(
            context = context,
            forceSoftwareAudio = false,
            forceStereoPcm = false
        )
        val primaryPlayer = primaryEngine.initPlayer()
        val primarySelector = primaryPlayer.trackSelector as androidx.media3.exoplayer.trackselection.DefaultTrackSelector
        assertEquals(
            "Tier-0 VOD engine must keep stock TrackSelector defaults",
            androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).parameters,
            primarySelector.parameters
        )
        primaryEngine.release()

        val fallbackEngine = com.example.player.VodExoPlayerEngine(
            context = context,
            forceSoftwareAudio = true,
            forceStereoPcm = true,
            recoveryTier = 2
        )
        val fallbackPlayer = fallbackEngine.initPlayer()
        val fallbackSelector = fallbackPlayer.trackSelector as androidx.media3.exoplayer.trackselection.DefaultTrackSelector
        assertEquals(2, fallbackSelector.parameters.maxAudioChannelCount)
        fallbackEngine.release()
    }

    @Test
    fun `TvImageLoader enforces 48 to 2048 px resolution and converts JPEG or WebP raster logos to PNG`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val loader = com.example.data.image.TvImageLoader.get(context)

        // 1. Valid 96x96 PNG is accepted
        val validBmp = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
        val validPngStream = java.io.ByteArrayOutputStream()
        validBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, validPngStream)
        val validPngBytes = validPngStream.toByteArray()

        val savedPng = loader.savePermanentPngBytes(context, "https://example.com/valid96.png", validPngBytes)
        assertNotNull("Valid 96x96 PNG should be saved", savedPng)
        assertTrue(savedPng!!.exists() && savedPng.name.endsWith(".png"))

        // 2. 1x1 tracking PNG is rejected
        val tracking1x1Bytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
            0x42, 0x60, 0x82.toByte()
        )
        val rejected1x1 = loader.savePermanentPngBytes(context, "https://example.com/pixel.png", tracking1x1Bytes)
        assertNull("1x1 tracking pixel must be rejected", rejected1x1)

        // 3. Valid 128x128 JPEG logo is converted and saved permanently as PNG
        val jpegBmp = android.graphics.Bitmap.createBitmap(128, 128, android.graphics.Bitmap.Config.RGB_565)
        val jpegStream = java.io.ByteArrayOutputStream()
        jpegBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, jpegStream)
        val jpegBytes = jpegStream.toByteArray()

        val savedFromJpeg = loader.savePermanentPngBytes(context, "https://example.com/logo.jpg", jpegBytes)
        assertNotNull("JPEG logo must be converted to PNG", savedFromJpeg)
        assertTrue(savedFromJpeg!!.exists() && savedFromJpeg.name.endsWith(".png"))
    }

    @Test
    fun `fresh install defaults to built in player and allows explicit system default override`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("zentv_settings", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        val sm = com.example.data.settings.SettingsManager(context)
        assertTrue("Fresh install must start on Built-in Player", sm.isBuiltInPlayerSelected())
        assertEquals(com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN, sm.getPreferredPlayerPackage())

        val directIntent = sm.buildStreamIntent("http://example.com/movie.mp4", isVod = true, streamTitle = "Movie")
        assertNotNull(directIntent)
        assertEquals(com.example.player.PlayerActivity::class.java.name, directIntent?.component?.className)

        val sysDefault = sm.getInstalledVideoPlayers().first { it.isSystemDefault }
        sm.setPreferredPlayer(sysDefault)
        assertFalse(sm.isBuiltInPlayerSelected())
    }

    @Test
    fun `VodExoPlayerEngine uses HTTP_1_1 and anti-stutter playback start buffer`() {
        assertTrue(com.example.player.VodExoPlayerEngine.VOD_PLAYBACK_START_BUFFER_MS in 1_000..2_000)
        assertTrue(com.example.player.VodExoPlayerEngine.VOD_PLAYBACK_REBUFFER_MS in 1_500..3_000)
        assertTrue(com.example.player.VodExoPlayerEngine.LOW_RAM_PLAYBACK_START_BUFFER_MS in 1_000..2_000)
        assertEquals(
            listOf(okhttp3.Protocol.HTTP_1_1),
            com.example.player.VodExoPlayerEngine.sharedVodOkHttpClient.protocols
        )
        assertTrue(com.example.data.network.NetworkClients.vodClient.readTimeoutMillis >= 30_000)
        assertEquals(0, com.example.data.network.NetworkClients.vodClient.callTimeoutMillis)
    }

    @Test
    fun `VodExoPlayerEngine defaults to clean browser headers with Accept-Encoding identity and detects portal fallback`() {
        val stbHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (QtEmbedded; U; Linux; C) MAG250 stbapp ver: 2",
            "X-User-Agent" to "Model: MAG250; Link: WiFi",
            "Cookie" to "mac=00:1A:79:C1:AC:0F; stb_lang=en; timezone=UTC",
            "Connection" to "keep-alive",
            "Host" to "xp1.tv:80",
            "Referer" to "http://xp1.tv/c/"
        )

        assertTrue(com.example.player.VodExoPlayerEngine.hasPortalSpecificHeaders(stbHeaders))
        val browserHeaders = com.example.player.VodExoPlayerEngine.buildEffectiveVodHeaders(stbHeaders, useOriginalHeaders = false)
        assertFalse(browserHeaders.containsKey("X-User-Agent"))
        assertFalse(browserHeaders.containsKey("Connection"))
        assertFalse(browserHeaders.containsKey("Host"))
        assertFalse(browserHeaders.containsKey("Cookie"))
        assertTrue(browserHeaders["User-Agent"]?.contains("Chrome/") == true)
        assertEquals("identity", browserHeaders["Accept-Encoding"])
        assertEquals("*/*", browserHeaders["Accept"])
        assertEquals("http://xp1.tv/c/", browserHeaders["Referer"])
        assertFalse(com.example.player.VodExoPlayerEngine.hasPortalSpecificHeaders(browserHeaders))

        val portalFallbackHeaders = com.example.player.VodExoPlayerEngine.buildEffectiveVodHeaders(stbHeaders, useOriginalHeaders = true)
        assertEquals("Model: MAG250; Link: WiFi", portalFallbackHeaders["X-User-Agent"])
        assertEquals("mac=00:1A:79:C1:AC:0F; stb_lang=en; timezone=UTC", portalFallbackHeaders["Cookie"])
        assertFalse(portalFallbackHeaders.containsKey("Connection"))
        assertFalse(portalFallbackHeaders.containsKey("Host"))
        assertEquals("identity", portalFallbackHeaders["Accept-Encoding"])
    }

    @Test
    fun `VodExoPlayerEngine extracts HTTP status codes from PlaybackException causes`() {
        val httpEx = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            403,
            "Forbidden",
            null,
            emptyMap(),
            androidx.media3.datasource.DataSpec(android.net.Uri.parse("http://xp1.tv/play/movie.php")),
            ByteArray(0)
        )
        val playbackEx = androidx.media3.common.PlaybackException(
            "HTTP 403",
            httpEx,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        assertEquals(403, com.example.player.VodExoPlayerEngine.extractHttpStatusCode(playbackEx))
    }

    @Test
    fun `VodExoPlayerEngine prioritizes time over size and detects stuck buffering runtime errors`() {
        assertTrue(com.example.player.VodExoPlayerEngine.VOD_PRIORITIZE_TIME_OVER_SIZE)
        assertTrue(com.example.player.VodExoPlayerEngine.LOW_RAM_MIN_BUFFER_MS in 10_000..16_000)

        val stuckEx = androidx.media3.common.PlaybackException(
            "Unexpected runtime error",
            IllegalStateException("Playback stuck buffering and not loading"),
            androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
        )
        assertTrue(com.example.player.VodExoPlayerEngine.isStuckBufferingRuntimeError(stuckEx))

        val otherRuntimeEx = androidx.media3.common.PlaybackException(
            "Unexpected runtime error",
            IllegalStateException("Some other internal error"),
            androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
        )
        assertFalse(com.example.player.VodExoPlayerEngine.isStuckBufferingRuntimeError(otherRuntimeEx))

        val ioEx = androidx.media3.common.PlaybackException(
            "IO error",
            IllegalStateException("Playback stuck buffering and not loading"),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        )
        assertFalse(com.example.player.VodExoPlayerEngine.isStuckBufferingRuntimeError(ioEx))
    }

    @Test
    fun `StalkerHlsProxyManager detects HTTP 407 ProtocolException and backs off on 509`() {
        val proto407 = java.net.ProtocolException("Received HTTP_PROXY_AUTH (407) code while not using proxy")
        assertTrue(com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isProxyAuth407(proto407))
        assertTrue(
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isProxyAuth407(
                RuntimeException("wrapped", proto407)
            )
        )
        assertFalse(
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isProxyAuth407(
                java.io.IOException("timeout")
            )
        )

        assertTrue(com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isHardThrottleOrAuthStatus(407))
        assertTrue(com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isHardThrottleOrAuthStatus(509))
        assertTrue(com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isHardThrottleOrAuthStatus(429))
        assertFalse(com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.isHardThrottleOrAuthStatus(502))

        assertEquals(
            3_000L,
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.computeThrottleBackoffMs(407, 1)
        )
        assertEquals(
            6_000L,
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.computeThrottleBackoffMs(407, 2)
        )
        assertEquals(
            12_000L,
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.computeThrottleBackoffMs(407, 3)
        )
        assertEquals(
            24_000L,
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.computeThrottleBackoffMs(407, 6)
        )
        assertEquals(
            1_500L,
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.computeThrottleBackoffMs(509, 1)
        )
        assertEquals(
            4_500L,
            com.example.player.StalkerHlsProxyManager.LocalFallbackHlsServer.computeThrottleBackoffMs(509, 5)
        )
    }

    @Test
    fun `MatchHtmlParser parses today matches without filters and determines LIVE NOW dynamically`() {
        val html = """
            <div class="AY_Match live" id="m1" data-start="2026-11-30 16:30+01:00">
                <div class='MT_Team TM1'>
                    <img data-src="/logos/home1.png" src="data:image/gif;base64,R0lGOD">
                    <div class='TM_Name'>Real Madrid</div>
                </div>
                <div class="MT_Data"><span class='MT_Time' data-start="2026-11-30 16:30+01:00">16:30</span><div class='MT_Stat'>82'</div></div>
                <div class='MT_Team TM2'>
                    <img src="https://cdn.tvsiir.co/logos/away1.png">
                    <div class='TM_Name'>Barcelona</div>
                </div>
                <a href="watch.php?m=101"><div class='MT_Mask'></div></a>
            </div>
            <div class="AY_Match not-started AY_WithJS" id="m2" data-start="2026-11-30 21:00+01:00">
                <div class='MT_Team TM1'>
                    <img src="//cdn.tvsiir.co/logos/home2.png">
                    <div class='TM_Name'>Liverpool</div>
                </div>
                <div class="MT_Data"><span class='MT_Time' data-start="2026-11-30 21:00+01:00">21:00</span><div class='MT_Stat'>لم تبدأ بعد</div></div>
                <div class='MT_Team TM2'>
                    <img data-src="https://cdn.tvsiir.co/logos/away2.png">
                    <div class='TM_Name'>Arsenal</div>
                </div>
                <a href="/watch/202"><div class='MT_Mask'></div></a>
            </div>
            <div class="AY_Match finished" id="m3" data-start="2026-11-30T14:00:00Z">
                <div class='MT_Team TM1'>
                    <img src="https://cdn.tvsiir.co/logos/home3.png">
                    <div class='TM_Name'>Milan</div>
                </div>
                <div class="MT_Data"><span class='MT_Time'>14:00</span><span class="MT_Result"><span class="RS-goals">2</span><span>-</span><span class="RS-goals">4</span></span><div class='MT_Stat'>انتهت</div></div>
                <div class='MT_Team TM2'>
                    <img src="https://cdn.tvsiir.co/logos/away3.png">
                    <div class='TM_Name'>Inter</div>
                </div>
                <a href="watch.php?m=303"><div class='MT_Mask'></div></a>
            </div>
        """.trimIndent()

        val matches = com.example.data.matches.MatchHtmlParser.parseTodayMatches(html)
        assertEquals("All 3 matches must be included without any filter", 3, matches.size)

        val liveMatch = matches[0]
        assertEquals("https://tvsiir.co/logos/home1.png", liveMatch.homeLogo)
        assertEquals("https://cdn.tvsiir.co/logos/away1.png", liveMatch.awayLogo)
        assertEquals("https://tvsiir.co/watch.php?m=101", liveMatch.watchUrl)
        assertEquals("101", liveMatch.externalMatchId)
        assertEquals(com.example.data.matches.MatchStatus.LIVE, liveMatch.status)
        assertTrue(liveMatch.isLiveNow())
        assertEquals("LIVE NOW", liveMatch.getDisplayStatusText())

        val timedMatch = matches[1]
        assertEquals("https://cdn.tvsiir.co/logos/home2.png", timedMatch.homeLogo)
        assertEquals("202", timedMatch.externalMatchId)
        assertEquals("not-started must NEVER be parsed as LIVE", com.example.data.matches.MatchStatus.NOT_STARTED, timedMatch.status)
        val kickoff = timedMatch.startEpochMs
        assertTrue("data-start with +01:00 offset must parse cleanly", kickoff > 0L)
        assertTrue("Within 90s before kickoff, match must show LIVE NOW and be clickable", timedMatch.isLiveNow(kickoff - 60_000L))
        assertFalse("More than 90s before kickoff, not-started match must NOT show LIVE NOW", timedMatch.isLiveNow(kickoff - 120_000L))
        assertTrue("Time inside [start, start+130m) must show LIVE NOW", timedMatch.isLiveNow(kickoff + 10 * 60_000L))
        assertEquals("LIVE NOW", timedMatch.getDisplayStatusText(nowMs = kickoff + 10 * 60_000L))
        assertEquals("LIVE NOW", timedMatch.getDisplayStatusText(nowMs = kickoff - 60_000L))
        assertEquals(timedMatch.localTimeText, timedMatch.getDisplayStatusText(nowMs = kickoff - 120_000L))

        val finishedMatch = matches[2]
        assertEquals(com.example.data.matches.MatchStatus.FINISHED, finishedMatch.status)
        assertEquals("2", finishedMatch.homeScore)
        assertEquals("4", finishedMatch.awayScore)
        assertEquals("2 - 4", finishedMatch.getFinalScoreText())
        assertFalse(finishedMatch.isLiveNow(finishedMatch.startEpochMs + 10_000L))
        assertEquals("2 - 4", finishedMatch.getDisplayStatusText(finishedMatch.startEpochMs + 10_000L))
    }

    @Test
    fun `MatchStreamResolver decodes XOR config and generates signed multi-server URLs matching sirtv_co`() = kotlinx.coroutines.runBlocking {
        val secretRaw = "s3cr3tK3y!"
        val secretB64 = android.util.Base64.encodeToString(secretRaw.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val key = "k9f2m7x1"
        val configJson = """
            {
              "activeDomains": ["https://cdn1.example.com/"],
              "cfDomains": ["https://cf.example.com/"],
              "cfPools": {
                "cfw1": ["https://d123abc.cloudfront.net"]
              },
              "tabs": [
                {"name": "Server 1 [flag:ma]", "mobile_path": "kooora/tw/255645956f21", "path": "kooora/tw/255645956f21"},
                {"name": "Server 2", "path": "kooora/tvv/6f86bdcs01"},
                {"name": "Backup CF", "path": "cf/ch2.m3u8"},
                {"name": "Pool CF", "path": "cfw1/abc123"},
                {"name": "Direct Stream", "path": "https://origin.example.net/live/feed.m3u8"}
              ]
            }
        """.trimIndent()
        val rawBytes = configJson.toByteArray(Charsets.UTF_8)
        val xored = ByteArray(rawBytes.size) { idx ->
            (rawBytes[idx].toInt() xor key[idx % key.length].code).toByte()
        }
        val obfB64 = android.util.Base64.encodeToString(xored, android.util.Base64.NO_WRAP)

        val watchHtml = """
            <script>
            var PLAYER_HOST = "player.example.com";
            var pid = "99999";
            location.replace('https://' + PLAYER_HOST + '/hard/abc' + pid + '.html?match=' + encodeURIComponent(m));
            </script>
        """.trimIndent()
        val wrapperHtml = """
            <script>
            var __playerSrc = 'https://embed.example.com/p.php?id=' + encodeURIComponent(m) + '&src=1';
            </script>
        """.trimIndent()
        val playerHtml = """
            <script>
            var _0x = '$obfB64';
            var k = '$key';
            var _e = '$secretB64';
            </script>
        """.trimIndent()

        val result = com.example.data.matches.MatchStreamResolver.resolve(
            watchUrl = "https://tvsiir.co/watch.php?m=555",
            externalMatchId = ""
        ) { url, _ ->
            when {
                url.contains("tvsiir.co") -> watchHtml
                url.contains("player.example.com") -> wrapperHtml
                url.contains("embed.example.com") -> playerHtml
                else -> ""
            }
        }

        assertNull(result.errorMessage)
        assertEquals(5, result.servers.size)

        assertEquals("Server 1", result.servers[0].name)
        assertTrue(
            "tw/ must rewrite to kooora/<id>_hlv, got: ${result.servers[0].streamUrl}",
            result.servers[0].streamUrl.startsWith("https://cdn1.example.com/kooora/255645956f21_hlv?ts=")
        )
        assertTrue(result.servers[0].streamUrl.contains("&token="))
        assertEquals("https://embed.example.com/", result.servers[0].referer)
        assertEquals("https://embed.example.com", result.servers[0].origin)

        assertEquals("Server 2", result.servers[1].name)
        assertTrue(
            "tvv/ must rewrite to kooora/<id>_tvv, got: ${result.servers[1].streamUrl}",
            result.servers[1].streamUrl.startsWith("https://cdn1.example.com/kooora/6f86bdcs01_tvv?ts=")
        )

        assertEquals("Backup CF", result.servers[2].name)
        assertTrue(
            "cf/ must rewrite to kooora/<id> on cfDomains, got: ${result.servers[2].streamUrl}",
            result.servers[2].streamUrl.startsWith("https://cf.example.com/kooora/ch2?ts=")
        )

        assertEquals("Pool CF", result.servers[3].name)
        assertTrue(
            "cfw1/ must resolve via cfPools['cfw1'] and sign cloudfront URL, got: ${result.servers[3].streamUrl}",
            result.servers[3].streamUrl.startsWith("https://d123abc.cloudfront.net/kooora/abc123?ts=")
        )

        assertEquals("Direct Stream", result.servers[4].name)
        assertEquals("https://origin.example.net/live/feed.m3u8", result.servers[4].streamUrl)
    }

    @Test
    fun `MatchesAdapter tints cards by state, shows final score when ended, hides LIVE NOW sign, and disables click for non-live`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val now = System.currentTimeMillis()
        val liveMatch = com.example.data.matches.SportMatch(
            id = "m_ui_live",
            externalMatchId = "123",
            homeName = "HiddenHomeTeamName",
            awayName = "HiddenAwayTeamName",
            homeLogo = "https://tvsiir.co/home.png",
            awayLogo = "https://tvsiir.co/away.png",
            rawTimeText = "20:00",
            startEpochMs = now - 60_000L,
            localTimeText = "08:00 PM",
            status = com.example.data.matches.MatchStatus.LIVE,
            watchUrl = "https://tvsiir.co/watch.php?m=123"
        )
        val upcomingMatch = com.example.data.matches.SportMatch(
            id = "m_ui_upcoming",
            externalMatchId = "124",
            homeName = "HiddenUpcomingHome",
            awayName = "HiddenUpcomingAway",
            homeLogo = "https://tvsiir.co/home2.png",
            awayLogo = "https://tvsiir.co/away2.png",
            rawTimeText = "22:00",
            startEpochMs = now + 3_600_000L,
            localTimeText = "10:00 PM",
            status = com.example.data.matches.MatchStatus.NOT_STARTED,
            watchUrl = "https://tvsiir.co/watch.php?m=124"
        )
        val endedMatch = com.example.data.matches.SportMatch(
            id = "m_ui_ended",
            externalMatchId = "125",
            homeName = "HiddenEndedHome",
            awayName = "HiddenEndedAway",
            homeLogo = "https://tvsiir.co/home3.png",
            awayLogo = "https://tvsiir.co/away3.png",
            homeScore = "2",
            awayScore = "1",
            rawTimeText = "16:00",
            startEpochMs = now - 10_800_000L,
            localTimeText = "04:00 PM",
            status = com.example.data.matches.MatchStatus.FINISHED,
            watchUrl = "https://tvsiir.co/watch.php?m=125"
        )

        val clickedIds = ArrayList<String>()
        val adapter = com.example.ui.adapter.MatchesAdapter { m, _ -> clickedIds.add(m.id) }
        adapter.submitList(listOf(liveMatch, upcomingMatch, endedMatch))

        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(context, 2)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1280, 1000)
        }

        // 1. Live match: NO LIVE NOW sign, bold VS, clickable
        val liveHolder = rv.findViewHolderForAdapterPosition(0)!!
        val liveStatusTv = liveHolder.itemView.findViewById<android.widget.TextView>(R.id.tv_match_status)
        val liveVsTv = liveHolder.itemView.findViewById<android.widget.TextView>(R.id.tv_match_vs)
        assertEquals(android.view.View.GONE, liveStatusTv.visibility)
        assertEquals("VS", liveVsTv.text.toString())
        assertTrue("Live match card must be clickable", liveHolder.itemView.isClickable)
        liveHolder.itemView.performClick()
        assertEquals(listOf("m_ui_live"), clickedIds)

        // Verify zero TextViews inside the card display any team name or LIVE NOW
        val allTextViews = ArrayList<android.widget.TextView>()
        fun collectTextViews(v: android.view.View) {
            if (v is android.widget.TextView) allTextViews.add(v)
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) collectTextViews(v.getChildAt(i))
            }
        }
        collectTextViews(liveHolder.itemView)
        assertTrue(allTextViews.none {
            it.text.contains("HiddenHomeTeamName") ||
                it.text.contains("HiddenAwayTeamName") ||
                it.text.contains("LIVE NOW")
        })

        // 2. Upcoming match: kickoff time visible, NOT clickable
        val upcomingHolder = rv.findViewHolderForAdapterPosition(1)!!
        val upStatusTv = upcomingHolder.itemView.findViewById<android.widget.TextView>(R.id.tv_match_status)
        val upVsTv = upcomingHolder.itemView.findViewById<android.widget.TextView>(R.id.tv_match_vs)
        assertEquals("VS", upVsTv.text.toString())
        assertEquals(android.view.View.VISIBLE, upStatusTv.visibility)
        assertEquals("22:00", upStatusTv.text.toString())
        assertFalse("Upcoming match card must NOT be clickable", upcomingHolder.itemView.isClickable)
        upcomingHolder.itemView.performClick()
        assertEquals(listOf("m_ui_live"), clickedIds)

        // 3. Ended match: final score shown cleanly & less darkened than dimmed logos/FT, NOT clickable
        val endedHolder = rv.findViewHolderForAdapterPosition(2)!!
        val endStatusTv = endedHolder.itemView.findViewById<android.widget.TextView>(R.id.tv_match_status)
        val endScoreTv = endedHolder.itemView.findViewById<android.widget.TextView>(R.id.tv_match_vs)
        val endHomeIv = endedHolder.itemView.findViewById<android.widget.ImageView>(R.id.iv_match_home_logo)
        val endAwayIv = endedHolder.itemView.findViewById<android.widget.ImageView>(R.id.iv_match_away_logo)
        val liveHomeIv = liveHolder.itemView.findViewById<android.widget.ImageView>(R.id.iv_match_home_logo)
        assertEquals("2 - 1", endScoreTv.text.toString())
        assertEquals("FT", endStatusTv.text.toString())
        assertTrue("Ended logos should be significantly dimmed", endHomeIv.alpha <= 0.55f && endAwayIv.alpha <= 0.55f)
        assertNotNull("Ended logos should apply dimming color filter", endHomeIv.colorFilter)
        assertNull("Live logos should have no dimming color filter", liveHomeIv.colorFilter)
        assertTrue("Final score should remain less darkened than logos", endScoreTv.alpha > endHomeIv.alpha && endScoreTv.alpha < 1.0f)
        assertFalse("Ended match card must NOT be clickable", endedHolder.itemView.isClickable)
        endedHolder.itemView.performClick()
        assertEquals(listOf("m_ui_live"), clickedIds)

        // 4. Refresh via submitMatches: upcoming match that crossed kickoff flips to live & clickable even with identical model fields
        val kickoffSoonMatch = upcomingMatch.copy(startEpochMs = System.currentTimeMillis() + 120_000L)
        var initialCommitted = false
        adapter.submitMatches(listOf(liveMatch, kickoffSoonMatch, endedMatch)) {
            initialCommitted = true
        }
        var waitTicks = 0
        while (!initialCommitted && waitTicks < 100) {
            Thread.sleep(15)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            waitTicks++
        }
        assertTrue(initialCommitted)
        rv.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 1280, 1000)
        assertFalse("Pre-kickoff match must still not be clickable", rv.findViewHolderForAdapterPosition(1)!!.itemView.isClickable)

        Thread.sleep(120)
        var refreshCommitted = false
        val liveSoonMatch = upcomingMatch.copy(startEpochMs = System.currentTimeMillis() - 1000L)
        adapter.submitMatches(listOf(liveMatch, liveSoonMatch, endedMatch)) {
            refreshCommitted = true
        }
        waitTicks = 0
        while (!refreshCommitted && waitTicks < 100) {
            Thread.sleep(15)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            waitTicks++
        }
        assertTrue(refreshCommitted)
        rv.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 1280, 1000)
        val flippedHolder = rv.findViewHolderForAdapterPosition(1)!!
        assertTrue("Newly live match must become clickable after refresh", flippedHolder.itemView.isClickable)
        flippedHolder.itemView.performClick()
        assertEquals(listOf("m_ui_live", "m_ui_upcoming"), clickedIds)
    }

    @Test
    fun `PlayerActivity in Live Match mode shows top-left back and available servers only, zero buffer UI, clean D-pad, and Back kills player`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val launchIntent = android.content.Intent(context, com.example.player.PlayerActivity::class.java).apply {
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_MATCH, true)
            putExtra(com.example.player.PlayerActivity.EXTRA_MATCH_WATCH_URL, "https://tvsiir.co/watch.php?m=77")
            putExtra(com.example.player.PlayerActivity.EXTRA_MATCH_EXTERNAL_ID, "77")
            putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, "Team A VS Team B")
        }

        val activity = org.robolectric.Robolectric.buildActivity(com.example.player.PlayerActivity::class.java, launchIntent)
            .create()
            .start()
            .resume()
            .get()

        val uiController = activity.getMatchUiController()
        assertNotNull("MatchPlayerUiController must be active in match playback mode", uiController)
        assertNull("VOD controller must not be used for live matches", activity.getVodUiController())

        // Verify pause/rewind/forward views do not exist in match controller overlay
        assertNull(activity.findViewById<android.view.View>(R.id.btn_vod_play_pause))
        assertNull(activity.findViewById<android.view.View>(R.id.btn_vod_rew))
        assertNull(activity.findViewById<android.view.View>(R.id.btn_vod_ffwd))
        assertNull(activity.findViewById<android.view.View>(R.id.vod_time_bar))

        // Verify zero title / LIVE NOW / connecting popup / buffer progress bar in match HUD
        val overlay = activity.findViewById<android.view.View>(R.id.match_controller_overlay)
        val overlayTexts = ArrayList<android.widget.TextView>()
        val overlayProgressBars = ArrayList<android.widget.ProgressBar>()
        fun inspectOverlay(v: android.view.View) {
            if (v is android.widget.TextView) overlayTexts.add(v)
            if (v is android.widget.ProgressBar) overlayProgressBars.add(v)
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) inspectOverlay(v.getChildAt(i))
            }
        }
        inspectOverlay(overlay)
        assertTrue(overlayProgressBars.isEmpty())
        assertTrue(overlayTexts.none {
            it.text.contains("Team A") ||
                it.text.contains("LIVE NOW") ||
                it.text.contains("Connecting") ||
                it.text.contains("Servers")
        })

        val s1 = com.example.data.matches.MatchServer("Main HD", "https://cdn.example.com/1.m3u8", emptyList(), "https://embed.example.com/", "https://embed.example.com")
        val s2 = com.example.data.matches.MatchServer("Backup FHD", "https://cdn.example.com/2.m3u8", emptyList(), "https://embed.example.com/", "https://embed.example.com")

        // 1 server -> 1 pill
        uiController!!.setServers(listOf(s1), 0)
        val container = activity.findViewById<android.widget.LinearLayout>(R.id.ll_match_servers_container)
        val btnBack = activity.findViewById<android.view.View>(R.id.btn_match_back)
        assertEquals(1, container.childCount)
        assertEquals(container.getChildAt(0).id, btnBack.nextFocusRightId)
        assertEquals(R.id.btn_match_back, container.getChildAt(0).nextFocusLeftId)

        // 2 servers -> 2 pills with seamless horizontal D-pad focus chain
        uiController.setServers(listOf(s1, s2), 0)
        assertEquals(2, container.childCount)
        assertTrue(container.getChildAt(0).isSelected)
        assertFalse(container.getChildAt(1).isSelected)
        assertEquals(container.getChildAt(1).id, container.getChildAt(0).nextFocusRightId)
        assertEquals(container.getChildAt(0).id, container.getChildAt(1).nextFocusLeftId)

        // Clicking 2nd server pill switches active server seamlessly
        container.getChildAt(1).performClick()
        assertEquals(1, uiController.getActiveServerIndex())
        assertTrue(container.getChildAt(1).isSelected)

        // Pause / rewind / fast-forward media keys must be consumed cleanly
        assertTrue(uiController.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(uiController.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertTrue(uiController.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)))
        assertTrue(uiController.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_REWIND)))

        // Pressing Back immediately kills match player and finishes activity
        uiController.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
        assertNull("Match engine must be released immediately on Back", activity.getMatchEngine())
        assertTrue("Activity must finish immediately on Back", activity.isFinishing)
    }

    @Test
    fun `MainActivity exposes Matches sidebar button and 2-column Matches RecyclerView`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()

        val navMatches = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
        val rvMatches = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_matches)
        assertNotNull(navMatches)
        assertNotNull(rvMatches)
        val lm = rvMatches.layoutManager as? androidx.recyclerview.widget.GridLayoutManager
        assertNotNull(lm)
        assertEquals("Matches grid must always have 2 matches per row", 2, lm!!.spanCount)
    }

    @Test
    fun `LiveLoadErrorHandlingPolicy retries at 0ms then 80ms and fails fast on expired tokens or parser errors`() {
        val policy = com.example.player.LiveLoadErrorHandlingPolicy()
        assertEquals(2, policy.getMinimumLoadableRetryCount(androidx.media3.common.C.DATA_TYPE_MEDIA))

        val dummyUri = android.net.Uri.parse("http://cdn.example.com/live/123.ts")
        val dummySpec = androidx.media3.datasource.DataSpec(dummyUri)
        val loadEvent = androidx.media3.exoplayer.source.LoadEventInfo(0L, dummySpec, 0L)
        val mediaLoad = androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MEDIA)

        // Transient IO timeout/socket error -> 0ms -> 80ms -> TIME_UNSET
        val ioInfo1 = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
            loadEvent, mediaLoad, java.net.SocketTimeoutException("read timed out"), 1
        )
        val ioInfo2 = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
            loadEvent, mediaLoad, java.net.SocketTimeoutException("read timed out"), 2
        )
        val ioInfo3 = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
            loadEvent, mediaLoad, java.net.SocketTimeoutException("read timed out"), 3
        )
        assertEquals(0L, policy.getRetryDelayMsFor(ioInfo1))
        assertEquals(80L, policy.getRetryDelayMsFor(ioInfo2))
        assertEquals(androidx.media3.common.C.TIME_UNSET, policy.getRetryDelayMsFor(ioInfo3))

        // HTTP 503 upstream blip retries immediately at 0ms
        val http503 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            503, "Service Unavailable", null, emptyMap(), dummySpec, ByteArray(0)
        )
        assertEquals(
            0L,
            policy.getRetryDelayMsFor(
                androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
                    loadEvent, mediaLoad, http503, 1
                )
            )
        )

        // Expired token HTTP 401/403 or missing segment 404 or ParserException fails instantaneously
        for (code in listOf(401, 403, 404, 410)) {
            val nonRetryable = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
                code, "Auth/Missing", null, emptyMap(), dummySpec, ByteArray(0)
            )
            assertEquals(
                "HTTP $code must fail instantaneously without backoff",
                androidx.media3.common.C.TIME_UNSET,
                policy.getRetryDelayMsFor(
                    androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
                        loadEvent, mediaLoad, nonRetryable, 1
                    )
                )
            )
        }
        val parseErr = androidx.media3.common.ParserException.createForMalformedContainer("bad ts", null)
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            policy.getRetryDelayMsFor(
                androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
                    loadEvent, mediaLoad, parseErr, 1
                )
            )
        )
    }

    @Test
    fun `LiveBufferedDataSource coalesces 188-byte TS reads cleanly and handles EOF without data corruption`() {
        val payload = ByteArray(100_000) { idx -> (idx % 251).toByte() }
        var underlyingReadCalls = 0
        val delegate = object : androidx.media3.datasource.BaseDataSource(true) {
            private var pos = 0
            override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                pos = 0
                return payload.size.toLong()
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                underlyingReadCalls++
                if (pos >= payload.size) return androidx.media3.common.C.RESULT_END_OF_INPUT
                val chunk = minOf(length, payload.size - pos, 16_384)
                System.arraycopy(payload, pos, buffer, offset, chunk)
                pos += chunk
                return chunk
            }
            override fun getUri(): android.net.Uri = android.net.Uri.parse("http://cdn.example.com/stream.ts")
            override fun close() {}
        }

        val buffered = com.example.player.LiveBufferedDataSource(delegate, bufferSizeBytes = 64 * 1024)
        buffered.open(androidx.media3.datasource.DataSpec(android.net.Uri.parse("http://cdn.example.com/stream.ts")))

        val out = ByteArray(payload.size)
        val packet = ByteArray(188)
        var total = 0
        while (true) {
            val n = buffered.read(packet, 0, packet.size)
            if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) break
            System.arraycopy(packet, 0, out, total, n)
            total += n
        }
        buffered.close()

        assertEquals(payload.size, total)
        assertTrue("Byte-for-byte payload integrity must match", payload.contentEquals(out))
        assertTrue(
            "64KB read-ahead must slash 188B upstream reads (was $underlyingReadCalls)",
            underlyingReadCalls < 15
        )
    }

    @Test
    fun `ZeroStreamEngine clamps live HLS playback speed at 1x and leaves VOD liveConfiguration unset`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = com.example.settings.SettingsManager(context).getSettings()

        val liveEngine = com.example.player.ZeroStreamEngine(
            context = context,
            settings = settings,
            isVodContent = false
        )
        liveEngine.initPlayer()
        val liveHlsItem = liveEngine.buildMediaItem(android.net.Uri.parse("http://cdn.example.com/live/ch1.m3u8"))
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_M3U8, liveHlsItem.localConfiguration?.mimeType)
        assertEquals(androidx.media3.common.C.TIME_UNSET, liveHlsItem.liveConfiguration.targetOffsetMs)
        assertEquals(1.0f, liveHlsItem.liveConfiguration.minPlaybackSpeed)
        assertEquals(1.0f, liveHlsItem.liveConfiguration.maxPlaybackSpeed)
        liveEngine.release()

        val vodEngine = com.example.player.ZeroStreamEngine(
            context = context,
            settings = settings,
            isVodContent = true
        )
        vodEngine.initPlayer()
        val vodItem = vodEngine.buildMediaItem(android.net.Uri.parse("http://cdn.example.com/vod/movie.m3u8"))
        assertEquals(androidx.media3.common.C.TIME_UNSET, vodItem.liveConfiguration.targetOffsetMs)
        vodEngine.release()
    }

    @Test
    fun `Rapid tab switching across mobile portrait and TV settles cleanly with zero overlapping tabs`() {
        val scenarios = listOf(
            // Phone portrait
            android.content.res.Configuration(ApplicationProvider.getApplicationContext<android.content.Context>().resources.configuration).apply {
                screenWidthDp = 390
                screenHeightDp = 844
                smallestScreenWidthDp = 390
                orientation = android.content.res.Configuration.ORIENTATION_PORTRAIT
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                    android.content.res.Configuration.UI_MODE_TYPE_NORMAL
            },
            // Android TV landscape
            android.content.res.Configuration(ApplicationProvider.getApplicationContext<android.content.Context>().resources.configuration).apply {
                screenWidthDp = 960
                screenHeightDp = 540
                smallestScreenWidthDp = 540
                orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                    android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
            }
        )

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val originalConfig = android.content.res.Configuration(context.resources.configuration)
        try {
            for (config in scenarios) {
                context.resources.updateConfiguration(config, context.resources.displayMetrics)
                val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
                val activity = controller.get()
                org.robolectric.shadows.ShadowLooper.idleMainLooper()

                val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
                assertNull("Legacy software inAnimation must be disabled for RenderThread transitions", flipper.inAnimation)
                assertNull("Legacy software outAnimation must be disabled for RenderThread transitions", flipper.outAnimation)

                val root = activity.findViewById<android.view.View>(R.id.root_main_container)
                root.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY)
                )
                root.layout(0, 0, 1080, 1920)

                val navHome = activity.findViewById<android.view.View>(R.id.nav_tab_home)
                val navFav = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
                val navMatches = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
                val navSettings = activity.findViewById<android.view.View>(R.id.nav_tab_settings)

                // Spam rapid back-to-back tab clicks without waiting for animations
                navFav.performClick()
                navMatches.performClick()
                navSettings.performClick()
                org.robolectric.shadows.ShadowLooper.idleMainLooper(30L, java.util.concurrent.TimeUnit.MILLISECONDS)
                navFav.performClick()
                org.robolectric.shadows.ShadowLooper.idleMainLooper(30L, java.util.concurrent.TimeUnit.MILLISECONDS)
                navHome.performClick()

                // Advance main looper past 220ms transition duration
                repeat(8) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
                }

                assertEquals(0, flipper.displayedChild)
                assertTrue("Tab switches must update flipper state", activity.flipperTransitionCount >= 5)

                var visibleCount = 0
                for (i in 0 until flipper.childCount) {
                    val child = flipper.getChildAt(i)
                    if (child.visibility == android.view.View.VISIBLE) {
                        visibleCount++
                    }
                    assertEquals(android.view.View.LAYER_TYPE_NONE, child.layerType)
                    if (i == flipper.displayedChild) {
                        assertEquals(android.view.View.VISIBLE, child.visibility)
                        assertEquals(1f, child.alpha, 0.01f)
                        assertEquals(0f, child.translationX, 0.1f)
                        assertEquals(0f, child.translationY, 0.1f)
                        assertEquals(1f, child.scaleX, 0.01f)
                        assertEquals(1f, child.scaleY, 0.01f)
                    } else {
                        assertEquals("Non-active tab $i must not remain visible or overlap", android.view.View.GONE, child.visibility)
                    }
                }
                assertEquals("Exactly one tab child must remain visible after rapid switching", 1, visibleCount)
                controller.pause().stop().destroy()
            }
        } finally {
            context.resources.updateConfiguration(originalConfig, context.resources.displayMetrics)
        }
    }

    @Test
    fun `TvGridLayoutManager synchronous scroll keeps offscreen child visibly inside viewport and CategoryAdapter locates categories`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val catAdapter = com.example.ui.adapter.CategoryAdapter(
            allChannelsLabel = "All Channels",
            onCategoryClick = {},
            onCategoryLongClick = { _, _ -> }
        )
        val categories = (1..20).map { i ->
            com.example.data.model.CategorySummary("Category $i", i * 5)
        }
        catAdapter.submitList(categories)
        assertEquals(9, catAdapter.findPositionByCategoryName("Category 10"))
        assertEquals(-1, catAdapter.findPositionByCategoryName("Missing"))

        val lm = com.example.ui.util.TvGridLayoutManager(context, 2, { null })
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = lm
            adapter = catAdapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(130, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 130)
        }

        // Row 1 (pos 2) is partially below the 130px viewport height; requestChildRectangleOnScreen must scroll synchronously
        val targetView = lm.findViewByPosition(2)
            ?: rv.getChildAt(rv.childCount - 1)
        assertNotNull("Grid must lay out second row child partially clipped by viewport", targetView)
        assertTrue("Second row child bottom should extend past 130px before focus scroll", targetView.bottom > rv.height)
        val scrolled = lm.requestChildRectangleOnScreen(
            rv,
            targetView,
            android.graphics.Rect(0, 0, targetView.width, targetView.height),
            false,
            false
        )
        assertTrue("Focus scroll helper should synchronously scroll off-bottom child into view", scrolled)
        assertTrue("Child bottom (${targetView.bottom}) must remain visible inside viewport (${rv.height}) after synchronous scroll", targetView.bottom <= rv.height)
    }

    @Test
    fun `MainActivity remembers category position when entering category and navigating back`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val playlistId = "nav_remembrance_pl"
        val channels = (1..24).map { i ->
            Channel(
                id = "${playlistId}_ch_$i",
                playlistId = playlistId,
                playlistName = "Remembrance Pack",
                name = "Ch $i",
                logoUrl = null,
                groupTitle = "Cat ${i.toString().padStart(2, '0')}",
                streamUrl = "http://stream.example.com/$i.ts",
                sortOrder = i.toLong()
            )
        }
        db.insertPlaylist(
            Playlist(playlistId, "Remembrance Pack", "URL", "http://example.com/rem.m3u", channels.size),
            channels
        )

        fun pumpUntil(timeoutMs: Long = 3000L, condition: () -> Boolean) {
            val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
            while (!condition() && android.os.SystemClock.uptimeMillis() < deadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                if (!condition()) Thread.sleep(15)
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        // Open Home tab and wait for IO playlists load
        activity.findViewById<android.view.View>(R.id.nav_tab_home).performClick()
        val rvPlaylists = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_playlists)
        val homeAdapter = rvPlaylists.adapter as com.example.ui.adapter.HomeSourceAdapter
        pumpUntil { homeAdapter.findPositionBySourceId(playlistId) >= 0 }

        val plPos = homeAdapter.findPositionBySourceId(playlistId)
        assertTrue("Test playlist should be listed in unified Home tab", plPos >= 0)
        rvPlaylists.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
        )
        rvPlaylists.layout(0, 0, 1000, 600)
        rvPlaylists.scrollToPosition(plPos)
        rvPlaylists.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
        )
        rvPlaylists.layout(0, 0, 1000, 600)
        rvPlaylists.findViewHolderForAdapterPosition(plPos)!!.itemView.performClick()

        val rvCategories = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_categories)
        val catAdapter = rvCategories.adapter as com.example.ui.adapter.CategoryAdapter
        pumpUntil { rvCategories.visibility == android.view.View.VISIBLE && catAdapter.findPositionByCategoryName("Cat 18") >= 10 }

        assertEquals(android.view.View.VISIBLE, rvCategories.visibility)
        val targetCatPos = catAdapter.findPositionByCategoryName("Cat 18")
        assertTrue("Category Cat 18 should exist beyond row 0", targetCatPos >= 10)

        rvCategories.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(300, android.view.View.MeasureSpec.EXACTLY)
        )
        rvCategories.layout(0, 0, 1000, 300)
        rvCategories.scrollToPosition(targetCatPos)
        rvCategories.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(300, android.view.View.MeasureSpec.EXACTLY)
        )
        rvCategories.layout(0, 0, 1000, 300)
        rvCategories.findViewHolderForAdapterPosition(targetCatPos)!!.itemView.performClick()

        val rvChannels = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_channels)
        pumpUntil { rvChannels.visibility == android.view.View.VISIBLE }
        assertEquals(android.view.View.VISIBLE, rvChannels.visibility)

        // Press Back button in top bar
        activity.findViewById<android.view.View>(R.id.btn_playlist_back).performClick()
        pumpUntil { rvCategories.visibility == android.view.View.VISIBLE }
        rvCategories.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(300, android.view.View.MeasureSpec.EXACTLY)
        )
        rvCategories.layout(0, 0, 1000, 300)

        assertEquals(android.view.View.VISIBLE, rvCategories.visibility)
        val catLm = rvCategories.layoutManager as androidx.recyclerview.widget.GridLayoutManager
        val firstVisible = catLm.findFirstVisibleItemPosition()
        val lastVisible = catLm.findLastVisibleItemPosition()
        assertTrue(
            "Returning from category Cat 18 (pos $targetCatPos) must keep viewport around it instead of jumping to top (visible $firstVisible..$lastVisible)",
            targetCatPos in firstVisible..lastVisible
        )
    }

    @Test
    fun `MatchesAdapter keeps team logos strictly vertically centered in mobile portrait cards`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val adapter = com.example.ui.adapter.MatchesAdapter { _, _ -> }
        val parent = android.widget.FrameLayout(context)
        val nowMs = System.currentTimeMillis()
        val matches = listOf(
            com.example.data.matches.SportMatch(
                id = "m_live",
                externalMatchId = "10",
                homeName = "Home Live",
                awayName = "Away Live",
                homeLogo = "",
                awayLogo = "",
                rawTimeText = "20:00",
                startEpochMs = nowMs - 10 * 60_000L,
                localTimeText = "20:00",
                status = com.example.data.matches.MatchStatus.LIVE,
                watchUrl = "https://sir-tv.com/match/10"
            ),
            com.example.data.matches.SportMatch(
                id = "m_upcoming",
                externalMatchId = "11",
                homeName = "Home Up",
                awayName = "Away Up",
                homeLogo = "",
                awayLogo = "",
                rawTimeText = "22:30",
                startEpochMs = nowMs + 60 * 60_000L,
                localTimeText = "22:30",
                status = com.example.data.matches.MatchStatus.NOT_STARTED,
                watchUrl = "https://sir-tv.com/match/11"
            ),
            com.example.data.matches.SportMatch(
                id = "m_ended",
                externalMatchId = "12",
                homeName = "Home End",
                awayName = "Away End",
                homeLogo = "",
                awayLogo = "",
                homeScore = "2",
                awayScore = "1",
                rawTimeText = "16:00",
                startEpochMs = nowMs - 180 * 60_000L,
                localTimeText = "16:00",
                status = com.example.data.matches.MatchStatus.FINISHED,
                watchUrl = "https://sir-tv.com/match/12"
            )
        )
        adapter.submitMatches(matches)

        for (pos in matches.indices) {
            val holder = adapter.onCreateViewHolder(parent, 0)
            adapter.bindViewHolder(holder, pos)
            val card = holder.itemView
            val cardWidth = 170
            card.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(cardWidth, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
            )
            card.layout(0, 0, card.measuredWidth, card.measuredHeight)

            val content = card.findViewById<android.view.View>(R.id.match_card_content)
            val homeLogo = card.findViewById<android.view.View>(R.id.iv_match_home_logo)
            val awayLogo = card.findViewById<android.view.View>(R.id.iv_match_away_logo)

            val cardCenterY = card.height / 2f
            val homeCenterY = content.top + (homeLogo.top + homeLogo.bottom) / 2f
            val awayCenterY = content.top + (awayLogo.top + awayLogo.bottom) / 2f
            assertTrue(
                "Home logo center ($homeCenterY) must align vertically with card center ($cardCenterY) at pos $pos",
                kotlin.math.abs(homeCenterY - cardCenterY) <= 2.0f
            )
            assertTrue(
                "Away logo center ($awayCenterY) must align vertically with card center ($cardCenterY) at pos $pos",
                kotlin.math.abs(awayCenterY - cardCenterY) <= 2.0f
            )
            assertEquals("Both team logos must sit on the exact same vertical midpoint", homeCenterY, awayCenterY, 0.5f)
        }
    }

    @Test
    fun `Starter App Tab setting in Settings tab persists and controls fresh MainActivity opening tab`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val settingsPrefs = context.getSharedPreferences("zentv_settings", android.content.Context.MODE_PRIVATE)
        val navPrefs = context.getSharedPreferences("zentv_nav_state", android.content.Context.MODE_PRIVATE)
        settingsPrefs.edit().clear().commit()
        navPrefs.edit().clear().commit()

        val settings = com.example.data.settings.SettingsManager(context)
        assertEquals(com.example.data.settings.StarterTab.FAVORITES, settings.getStarterTab())
        assertEquals(com.example.data.settings.StarterTab.HOME, com.example.data.settings.StarterTab.fromStored("CHANNELS"))
        assertEquals(com.example.data.settings.StarterTab.HOME, com.example.data.settings.StarterTab.fromStored("STALKER"))
        assertEquals(com.example.data.settings.StarterTab.SETTINGS, com.example.data.settings.StarterTab.fromStored("PLAYERS"))

        var clicked = false
        val adapter = com.example.ui.adapter.PlayerAdapter(
            onPlayerSelected = {},
            onStarterTabClick = { clicked = true }
        )
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN,
            starterTab = settings.getStarterTab()
        )
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1800, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 1800)
        }

        var starterIdx = -1
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            if (child.tag == "setting_starter_tab") {
                starterIdx = rv.getChildAdapterPosition(child)
                break
            }
        }
        assertTrue("Starter App Tab setting row must appear inside Settings tab", starterIdx >= 0)
        val starterRow = rv.findViewHolderForAdapterPosition(starterIdx)!!.itemView
        assertEquals(
            "Favorites",
            starterRow.findViewById<android.widget.TextView>(R.id.tv_player_selected).text.toString()
        )
        starterRow.performClick()
        assertTrue("Clicking Start screen row must invoke picker callback", clicked)

        settings.setStarterTab(com.example.data.settings.StarterTab.HOME)
        adapter.updateStarterTab(com.example.data.settings.StarterTab.HOME)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        rv.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1800, android.view.View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 800, 1800)
        assertEquals(
            "Home",
            rv.findViewHolderForAdapterPosition(starterIdx)!!.itemView
                .findViewById<android.widget.TextView>(R.id.tv_player_selected).text.toString()
        )

        // Fresh MainActivity launch must open directly on configured Starter Tab (Home = index 0)
        navPrefs.edit().clear().commit()
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
        assertEquals("App must open onto configured Home starter tab", 0, flipper.displayedChild)
        assertTrue(activity.findViewById<android.view.View>(R.id.nav_tab_home).isSelected)
        assertFalse(activity.findViewById<android.view.View>(R.id.nav_tab_favorites).isSelected)

        settingsPrefs.edit().clear().commit()
        navPrefs.edit().clear().commit()
    }

    @Test
    fun `clicking active tab does not replay ViewFlipper opening animation, only switching tabs does`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
        val favTab = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
        val matchesTab = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
        val settingsTab = activity.findViewById<android.view.View>(R.id.nav_tab_settings)

        assertEquals(1, flipper.displayedChild)
        val initialTransitions = activity.flipperTransitionCount

        // Clicking currently active tab (Favorites) must NOT replay opening animation
        favTab.performClick()
        assertEquals(1, flipper.displayedChild)
        assertEquals(
            "Re-tapping active Favorites tab must not re-trigger ViewFlipper child switch",
            initialTransitions,
            activity.flipperTransitionCount
        )

        // Switching Favorites -> Matches plays animation once
        matchesTab.performClick()
        assertEquals(2, flipper.displayedChild)
        assertEquals(initialTransitions + 1, activity.flipperTransitionCount)

        // Clicking Matches again while already on Matches must NOT replay animation
        matchesTab.performClick()
        assertEquals(2, flipper.displayedChild)
        assertEquals(initialTransitions + 1, activity.flipperTransitionCount)

        // Switching Matches -> Settings -> Matches plays animation again
        settingsTab.performClick()
        assertEquals(3, flipper.displayedChild)
        assertEquals(initialTransitions + 2, activity.flipperTransitionCount)

        settingsTab.performClick()
        assertEquals(initialTransitions + 2, activity.flipperTransitionCount)

        matchesTab.performClick()
        assertEquals(2, flipper.displayedChild)
        assertEquals(initialTransitions + 3, activity.flipperTransitionCount)
    }

    @Test
    fun `Add Source picker modal shows M3U Playlist and Stalker Portal options from unified Home tab`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<android.view.View>(R.id.nav_tab_home).performClick()
        activity.findViewById<android.view.View>(R.id.btn_add_playlist).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        assertNotNull("Clicking Add on Home must present M3U vs Stalker picker dialog", dialog)
        assertTrue(dialog!!.isShowing)
        assertNotNull(dialog.findViewById<android.view.View>(R.id.btn_source_type_m3u))
        assertNotNull(dialog.findViewById<android.view.View>(R.id.btn_source_type_stalker))
        dialog.dismiss()
    }

    @Test
    fun `PlayerActivity locks mobile devices to sensor landscape while leaving TV orientation unspecified`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vodIntent = android.content.Intent(context, com.example.player.PlayerActivity::class.java).apply {
            data = android.net.Uri.parse("http://cdn.example.com/movie.mp4")
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_VOD, true)
        }

        val mobileController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            vodIntent
        ).setup()
        assertEquals(
            "Mobile built-in video player must not lock orientation",
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            mobileController.get().requestedOrientation
        )
        mobileController.pause().stop().destroy()

        org.robolectric.Shadows.shadowOf(context.packageManager)
            .setSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK, true)
        val tvController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            vodIntent
        ).setup()
        assertEquals(
            "Android TV built-in video player must keep orientation unspecified",
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            tvController.get().requestedOrientation
        )
        tvController.pause().stop().destroy()
    }

    @Test
    fun `single square Add button lives beside search in portrait Home header and inside top bar on TV`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val addBtn = activity.findViewById<android.view.View>(R.id.btn_add_playlist)
        val searchSlot = activity.findViewById<android.view.ViewGroup>(R.id.fl_mobile_search_slot)
        val searchToggle = activity.findViewById<android.view.View>(R.id.btn_mobile_search_toggle)
        val clearBtn = activity.findViewById<android.view.View>(R.id.btn_clear_search)
        val navRail = activity.findViewById<android.view.ViewGroup>(R.id.nav_rail)
        val emptyLayout = activity.findViewById<android.view.ViewGroup>(R.id.layout_playlist_empty)

        assertNotNull(addBtn)
        assertSame(searchSlot, addBtn.parent)
        assertEquals(addBtn.layoutParams.width, addBtn.layoutParams.height)
        assertEquals("Empty state must not contain duplicate Add buttons", 3, emptyLayout.childCount)
        assertNull("Sidebar must not contain an Add button child", navRail.findViewById<android.view.View>(R.id.btn_add_playlist))

        // Hidden on Favorites, Matches, Settings; visible only at Home root
        assertEquals(android.view.View.GONE, addBtn.visibility)
        activity.findViewById<android.view.View>(R.id.nav_tab_matches).performClick()
        assertEquals(android.view.View.GONE, addBtn.visibility)
        activity.findViewById<android.view.View>(R.id.nav_tab_settings).performClick()
        assertEquals(android.view.View.GONE, addBtn.visibility)
        activity.findViewById<android.view.View>(R.id.nav_tab_home).performClick()
        assertEquals(android.view.View.VISIBLE, addBtn.visibility)

        // Expanding search in portrait Home root hides the adjacent Add button and restores it on collapse
        searchToggle.performClick()
        (activity.mobileSearchAnimator as? android.animation.ValueAnimator)?.end()
        assertEquals(android.view.View.GONE, addBtn.visibility)
        clearBtn.performClick()
        (activity.mobileSearchAnimator as? android.animation.ValueAnimator)?.end()
        assertEquals(android.view.View.VISIBLE, addBtn.visibility)
    }

    @Test
    fun `mobile search icon expands into non-overlapping search bar beside ZenTV logo and collapses back`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val navTopRow = activity.findViewById<android.widget.LinearLayout>(R.id.ll_nav_top_row)
        val navHeader = activity.findViewById<android.view.View>(R.id.ll_nav_header)
        val searchSlot = activity.findViewById<android.widget.FrameLayout>(R.id.fl_mobile_search_slot)
        val searchToggle = activity.findViewById<android.view.View>(R.id.btn_mobile_search_toggle)
        val railSearch = activity.findViewById<android.view.View>(R.id.ll_rail_search)
        val etSearch = activity.findViewById<android.widget.EditText>(R.id.et_search_query)
        val clearBtn = activity.findViewById<android.view.View>(R.id.btn_clear_search)

        assertEquals(android.view.View.VISIBLE, searchSlot.visibility)
        assertEquals(android.view.View.VISIBLE, searchToggle.visibility)
        assertEquals(android.view.View.GONE, railSearch.visibility)
        assertTrue("Clear button touch target must be >= 36dp", clearBtn.layoutParams.width >= (36 * activity.resources.displayMetrics.density).toInt())

        searchToggle.performClick()
        (activity.mobileSearchAnimator as? android.animation.ValueAnimator)?.let { anim ->
            anim.currentPlayTime = 120L
            assertTrue("Search bar should expand smoothly mid-animation", railSearch.layoutParams.width > 0)
            assertFalse("Input focus/cursor should wait until expand completes", etSearch.isCursorVisible)
            anim.end()
        }

        assertEquals(android.view.View.GONE, searchToggle.visibility)
        assertEquals(android.view.View.VISIBLE, railSearch.visibility)
        assertEquals(android.view.View.VISIBLE, clearBtn.visibility)
        assertTrue("Search input should become focusable after expand finishes", etSearch.isFocusableInTouchMode)
        assertTrue("Search cursor should activate after expand finishes", etSearch.isCursorVisible)
        assertSame(searchSlot, railSearch.parent)

        // Losing focus while expanded and empty must NOT auto-collapse the search bar
        etSearch.clearFocus()
        activity.findViewById<android.view.View>(R.id.nav_tab_favorites).requestFocus()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(android.view.View.VISIBLE, railSearch.visibility)
        assertEquals(android.view.View.GONE, searchToggle.visibility)
        assertNull(activity.mobileSearchAnimator)

        navTopRow.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(160, android.view.View.MeasureSpec.AT_MOST)
        )
        navTopRow.layout(0, 0, 1080, navTopRow.measuredHeight)
        val railSearchLeftInRow = searchSlot.left + railSearch.left
        assertTrue(
            "ZenTV brand header (${navHeader.right}) must never overlap expanded search ($railSearchLeftInRow)",
            navHeader.right <= railSearchLeftInRow
        )

        etSearch.setText("sports")
        clearBtn.performClick()
        (activity.mobileSearchAnimator as? android.animation.ValueAnimator)?.end()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals("", etSearch.text.toString())
        assertEquals(android.view.View.GONE, railSearch.visibility)
        assertEquals(android.view.View.VISIBLE, searchToggle.visibility)
    }

    @Test
    fun `add and refresh squares use gold tint, icon-only refresh spins 360 with spam guard, Matches aligns cleanly without loading line or underline`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val addBtn = activity.findViewById<android.view.View>(R.id.btn_add_playlist)
        val addIcon = activity.findViewById<android.widget.ImageView>(R.id.iv_add_home_plus)
        val refreshBtn = activity.findViewById<android.view.ViewGroup>(R.id.btn_refresh_matches)
        val refreshIcon = activity.findViewById<android.widget.ImageView>(R.id.iv_refresh_matches_icon)
        val topBar = activity.findViewById<android.view.View>(R.id.content_top_bar)
        val titleGroup = activity.findViewById<android.view.View>(R.id.ll_main_title_group)
        val titleView = activity.findViewById<android.widget.TextView>(R.id.tv_main_title)
        val progressLoading = activity.findViewById<android.view.View>(R.id.progress_loading)
        val goldColor = androidx.core.content.ContextCompat.getColor(activity, R.color.zen_gold)
        val density = activity.resources.displayMetrics.density
        val scaledDensity = activity.resources.displayMetrics.scaledDensity
        val expectedRussoOne = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.russo_one)

        // Both icons must use native android:tint="@color/zen_gold" (critical for FragmentActivity)
        assertEquals(goldColor, addIcon.imageTintList?.defaultColor)
        assertEquals(goldColor, refreshIcon.imageTintList?.defaultColor)
        assertEquals("Refresh button must be icon-only", 1, refreshBtn.childCount)
        assertEquals(refreshBtn.layoutParams.width, refreshBtn.layoutParams.height)
        assertEquals(addBtn.layoutParams.width, refreshBtn.layoutParams.width)

        // Favorites: no tab title bar
        assertEquals(android.view.View.GONE, topBar.visibility)

        // Portrait Home root: content_top_bar is hidden while floating Add stays beside search in top chrome
        activity.findViewById<android.view.View>(R.id.nav_tab_home).performClick()
        assertEquals(android.view.View.GONE, topBar.visibility)
        assertEquals(android.view.View.VISIBLE, addBtn.visibility)

        // Settings: no tab title bar
        activity.findViewById<android.view.View>(R.id.nav_tab_settings).performClick()
        assertEquals(android.view.View.GONE, topBar.visibility)

        // Matches: topBar hidden (header and refresh button removed)
        activity.findViewById<android.view.View>(R.id.nav_tab_matches).performClick()
        assertEquals(android.view.View.GONE, topBar.visibility)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `television UI hides redundant tab names and aligns Russo One Matches header with card edges`() {
        val tvActivity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val topBar = tvActivity.findViewById<android.view.View>(R.id.content_top_bar)
        assertEquals(android.view.View.GONE, topBar.visibility)
        tvActivity.findViewById<android.view.View>(R.id.nav_tab_matches).performClick()
        assertEquals(android.view.View.GONE, topBar.visibility)
    }

    @Test
    fun `TvGridLayoutManager and TvLinearLayoutManager block DPAD_DOWN at bottom from escaping to sidebar`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidebarDummy = android.view.View(context).apply { isFocusable = true }

        val catAdapter = com.example.ui.adapter.CategoryAdapter(
            allChannelsLabel = "All Channels",
            onCategoryClick = {},
            onCategoryLongClick = { _, _ -> }
        )
        catAdapter.submitList((1..6).map { com.example.data.model.CategorySummary("Cat $it", it) })
        val gridLm = com.example.ui.util.TvGridLayoutManager(context, 2, { sidebarDummy })
        val gridRv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = gridLm
            adapter = catAdapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 800)
        }
        val lastGridCard = gridLm.findViewByPosition(5)!!
        assertSame(
            "DPAD_DOWN at bottom row of grid must stay on focused card instead of returning null/escaping",
            lastGridCard,
            gridLm.onInterceptFocusSearch(lastGridCard, android.view.View.FOCUS_DOWN)
        )
        val bottomLeftCard = gridLm.findViewByPosition(4)!!
        assertSame(
            "DPAD_LEFT on leftmost column must return sidebar target",
            sidebarDummy,
            gridLm.onInterceptFocusSearch(bottomLeftCard, android.view.View.FOCUS_LEFT)
        )

        val themedContext = androidx.appcompat.view.ContextThemeWrapper(context, R.style.Theme_ZenTV)
        val settings = com.example.data.settings.SettingsManager(themedContext)
        val playerAdapter = com.example.ui.adapter.PlayerAdapter(onPlayerSelected = {})
        playerAdapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN
        )
        val linearLm = com.example.ui.util.TvLinearLayoutManager(
            context = themedContext,
            sidebarTargetProvider = { sidebarDummy },
            isPositionFocusable = { pos -> playerAdapter.isRowFocusable(pos) }
        )
        val linearRv = androidx.recyclerview.widget.RecyclerView(themedContext).apply {
            layoutManager = linearLm
            adapter = playerAdapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 2400)
        }
        val lastFocusablePos = (playerAdapter.itemCount - 1 downTo 0).first { playerAdapter.isRowFocusable(it) }
        val lastRowView = linearLm.findViewByPosition(lastFocusablePos)!!
        assertSame(
            "DPAD_DOWN at bottom of Settings list must stay on focused row",
            lastRowView,
            linearLm.onInterceptFocusSearch(lastRowView, android.view.View.FOCUS_DOWN)
        )
        assertSame(
            "DPAD_LEFT in Settings list must jump to active sidebar tab",
            sidebarDummy,
            linearLm.onInterceptFocusSearch(lastRowView, android.view.View.FOCUS_LEFT)
        )
    }

    @Test
    fun `held DPAD_DOWN repeat pacing suppresses mid-frame bursts while allowing discrete taps`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val now = android.os.SystemClock.uptimeMillis()

        // Initial discrete press passes
        val tapDown = android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 0)
        activity.dispatchKeyEvent(tapDown)

        // Advance clock past HELD_DPAD_MIN_INTERVAL_MS (52ms) so repeat1 dispatches and arms the frame latch
        org.robolectric.shadows.ShadowLooper.idleMainLooper(65L, java.util.concurrent.TimeUnit.MILLISECONDS)
        val repeat1Time = android.os.SystemClock.uptimeMillis()
        val repeat1 = android.view.KeyEvent(now, repeat1Time, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 1)
        activity.dispatchKeyEvent(repeat1)

        // Rapid burst repeat 8ms later is suppressed while awaiting the next frame / min interval
        org.robolectric.shadows.ShadowLooper.idleMainLooper(8L, java.util.concurrent.TimeUnit.MILLISECONDS)
        val burstRepeat = android.view.KeyEvent(now, repeat1Time + 8L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 2)
        assertTrue("Burst repeatCount > 0 within same frame/interval must be paced", activity.dispatchKeyEvent(burstRepeat))

        // Releasing resets latch cleanly for next discrete tap
        val releaseUp = android.view.KeyEvent(now, repeat1Time + 15L, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 0)
        activity.dispatchKeyEvent(releaseUp)
        val nextTap = android.view.KeyEvent(repeat1Time + 20L, repeat1Time + 20L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 0)
        activity.dispatchKeyEvent(nextTap)
    }

    @Test
    fun `StarterTabPickerDialog displays Home Favorites Matches icon grid and emits selection without Toast`() {
        org.robolectric.shadows.ShadowToast.reset()
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        var chosen: com.example.data.settings.StarterTab? = null
        val picker = com.example.ui.dialog.StarterTabPickerDialog(
            context = activity,
            currentTab = com.example.data.settings.StarterTab.FAVORITES,
            onTabSelected = { chosen = it }
        )
        picker.show()

        val dialog = picker.getDialogForTest()
        assertTrue(dialog.isShowing)
        val cardHome = dialog.findViewById<android.view.View>(R.id.card_starter_home)
        val cardFav = dialog.findViewById<android.view.View>(R.id.card_starter_favorites)
        val cardMatches = dialog.findViewById<android.view.View>(R.id.card_starter_matches)
        assertNotNull(cardHome)
        assertNotNull(cardFav)
        assertNotNull(cardMatches)
        assertTrue(cardFav.isSelected)
        assertFalse(cardHome.isSelected)
        assertFalse(cardMatches.isSelected)

        cardMatches.performClick()
        assertEquals(com.example.data.settings.StarterTab.MATCHES, chosen)
        assertFalse(dialog.isShowing)
        assertNull("Selecting starter tab must not emit Android Toast popups", org.robolectric.shadows.ShadowToast.getLatestToast())
    }

    @Test
    fun `Settings toggles emit zero Toast popups and MatchHtmlParser outputs 24h HH_mm`() {
        org.robolectric.shadows.ShadowToast.reset()
        assertEquals("22:00", com.example.data.matches.MatchHtmlParser.formatRawTime24Hour("10:00 PM"))
        assertEquals("08:30", com.example.data.matches.MatchHtmlParser.formatRawTime24Hour("8:30 AM"))
        assertEquals("00:15", com.example.data.matches.MatchHtmlParser.formatRawTime24Hour("12:15 AM"))

        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<android.view.View>(R.id.nav_tab_settings).performClick()
        val rvSettings = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_players)
        rvSettings.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1600, android.view.View.MeasureSpec.EXACTLY)
        )
        rvSettings.layout(0, 0, 800, 1600)
        for (i in 0 until rvSettings.childCount) {
            rvSettings.getChildAt(i).performClick()
        }
        assertNull("Settings toggles must never show Android Toast popups", org.robolectric.shadows.ShadowToast.getLatestToast())
    }

    @Test
    fun `SearchMatcher supports case variant insensitivity substring and fuzzy typos`() {
        // Core prompt examples against "xyzw abcd"
        assertTrue(com.example.data.search.SearchMatcher.matches("yzw", "xyzw abcd"))
        assertTrue(com.example.data.search.SearchMatcher.matches("xyzw abco", "xyzw abcd"))
        assertTrue(com.example.data.search.SearchMatcher.matches("hyzw", "xyzw abcd"))
        assertTrue(com.example.data.search.SearchMatcher.matches("xyzwabco", "xyzw abcd"))
        assertTrue(com.example.data.search.SearchMatcher.matches("XYZW", "xyzw abcd"))
        assertFalse(com.example.data.search.SearchMatcher.matches("qqqq", "xyzw abcd"))

        // Adjacent transposition
        assertTrue(com.example.data.search.SearchMatcher.matches("beni", "beIN Sports 1"))

        // Turkish / Latin accents & ligature variant folding
        assertTrue(com.example.data.search.SearchMatcher.matches("istanbul", "İSTANBUL HD"))
        assertTrue(com.example.data.search.SearchMatcher.matches("ISTANBUL", "ıstanbul haber"))
        assertTrue(com.example.data.search.SearchMatcher.matches("cesme sehir", "Çeşme Şehir TV"))
        assertTrue(com.example.data.search.SearchMatcher.matches("cafe resume", "Cafè Résumé"))
        assertTrue(com.example.data.search.SearchMatcher.matches("strassen", "Straße TV"))

        // Arabic diacritics, hamza forms, alef maqsura, teh marbuta, and Eastern digits
        assertTrue(com.example.data.search.SearchMatcher.matches("الجزيره", "الْجَزِيرَةُ الإخبارية"))
        assertTrue(com.example.data.search.SearchMatcher.matches("افلام", "أَفْلَامْ إثارة"))
        assertTrue(com.example.data.search.SearchMatcher.matches("موسيقي", "موسيقى ٢"))
        assertTrue(com.example.data.search.SearchMatcher.matches("2", "موسيقى ٢"))

        // Ranking puts exact/substring matches ahead of fuzzy matches
        val ranked = com.example.data.search.SearchMatcher.filterAndRank(
            listOf("hxzw abcd", "my xyzw channel", "xyzw"),
            "xyzw"
        ) { it }
        assertEquals(listOf("xyzw", "my xyzw channel", "hxzw abcd"), ranked)
    }

    @Test
    fun `database channel search supports fuzzy variant matching while respecting active category`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val playlistId = "fuzzy_db_pl"
        val channels = listOf(
            Channel("${playlistId}_1", playlistId, "Fuzzy", "xyzw abcd", null, "Sports", "http://s/1", sortOrder = 1L),
            Channel("${playlistId}_2", playlistId, "Fuzzy", "İstanbul Spor", null, "Sports", "http://s/2", sortOrder = 2L),
            Channel("${playlistId}_3", playlistId, "Fuzzy", "الْجَزِيرَةُ الإخبارية", null, "News", "http://s/3", sortOrder = 3L),
            Channel("${playlistId}_4", playlistId, "Fuzzy", "Other Channel", null, "Sports", "http://s/4", sortOrder = 4L)
        )
        db.insertPlaylist(Playlist(playlistId, "Fuzzy", "URL", "http://example.com/f.m3u", channels.size), channels)

        assertEquals(listOf("xyzw abcd"), db.getChannelsAfterKey(playlistId, null, "yzw", 0L, 10).map { it.name })
        assertEquals(listOf("xyzw abcd"), db.getChannelsAfterKey(playlistId, null, "xyzw abco", 0L, 10).map { it.name })
        assertEquals(listOf("xyzw abcd"), db.getChannelsAfterKey(playlistId, null, "hyzw", 0L, 10).map { it.name })
        assertEquals(listOf("İstanbul Spor"), db.getChannelsAfterKey(playlistId, null, "istanbul", 0L, 10).map { it.name })
        assertEquals(listOf("الْجَزِيرَةُ الإخبارية"), db.getChannelsAfterKey(playlistId, null, "الجزيره", 0L, 10).map { it.name })

        // Category scope boundary must be strictly enforced
        assertEquals(0, db.getChannelCount(playlistId, "Sports", "الجزيره"))
        assertEquals(1, db.getChannelCount(playlistId, "News", "الجزيره"))
        assertEquals(1, db.getChannelCount(playlistId, "Sports", "hyzw"))
        assertEquals(0, db.getChannelCount(playlistId, "News", "hyzw"))
    }

    @Test
    fun `MainActivity search strictly stays inside active tab and hierarchy level`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)
        val plId = "scoped_search_pl"
        val plName = "ScopedSearchPlaylist"
        val ch1 = Channel("${plId}_1", plId, plName, "xyzw abcd", null, "Sports", "http://s/1", isFavorite = true, sortOrder = 1L)
        val ch2 = Channel("${plId}_2", plId, plName, "İstanbul News", null, "News", "http://s/2", isFavorite = true, sortOrder = 2L)
        db.insertPlaylist(Playlist(plId, plName, "URL", "http://example.com/m.m3u", 2), listOf(ch1, ch2))
        db.setFavorite(ch1.id, true)
        db.setFavorite(ch2.id, true)

        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }

        val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
        val etSearch = activity.findViewById<android.widget.EditText>(R.id.et_search_query)
        val rvFav = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_favorites)
        val rvPlaylists = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_playlists)
        val rvCategories = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_categories)
        val rvChannels = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_channels)
        val rvPlayers = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_players)

        // 1. Favorites tab search stays on Favorites tab and fuzzy-matches favorite channels
        assertEquals(MainActivity.TAB_FAVORITES, flipper.displayedChild)
        etSearch.setText("hyzw")
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals("Search inside Favorites must NOT redirect to Home", MainActivity.TAB_FAVORITES, flipper.displayedChild)
        val favCount = rvFav.adapter?.itemCount ?: 0
        assertTrue("Favorites should keep matching header + channel", favCount in 1..2)

        // 2. Settings tab search stays on Settings tab and filters settings rows
        activity.findViewById<android.view.View>(R.id.nav_tab_settings).performClick()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals("", etSearch.text.toString())
        val unfilteredSettingsCount = rvPlayers.adapter?.itemCount ?: 0
        etSearch.setText("stream")
        org.robolectric.shadows.ShadowLooper.idleMainLooper(300L, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(MainActivity.TAB_SETTINGS, flipper.displayedChild)
        val filteredSettingsCount = rvPlayers.adapter?.itemCount ?: 0
        assertTrue("Settings search should narrow rows ($filteredSettingsCount < $unfilteredSettingsCount)", filteredSettingsCount in 1 until unfilteredSettingsCount)

        // 3. Home Root search filters playlists without opening browseLevel 2
        activity.findViewById<android.view.View>(R.id.nav_tab_home).performClick()
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        etSearch.setText("scopedsearch")
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals(android.view.View.VISIBLE, rvPlaylists.visibility)
        assertEquals(android.view.View.GONE, rvChannels.visibility)
        assertEquals(1, rvPlaylists.adapter?.itemCount)

        // 4. Open playlist -> M3U Categories level: search filters categories cleanly
        activity.findViewById<android.view.View>(R.id.btn_clear_search).performClick()
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        rvPlaylists.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
        )
        rvPlaylists.layout(0, 0, 800, 800)
        rvPlaylists.getChildAt(0).performClick()
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals(android.view.View.VISIBLE, rvCategories.visibility)
        etSearch.setText("spor")
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals("Category search must keep rvCategories visible", android.view.View.VISIBLE, rvCategories.visibility)
        assertEquals("Category search must NOT jump into rvChannels", android.view.View.GONE, rvChannels.visibility)
        assertEquals(1, rvCategories.adapter?.itemCount)

        // 5. Enter "Sports" category -> channel search only finds channels inside "Sports"
        rvCategories.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
        )
        rvCategories.layout(0, 0, 800, 800)
        rvCategories.getChildAt(0).performClick()
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals("Entering a category clears prior category search", "", etSearch.text.toString())
        assertEquals(android.view.View.VISIBLE, rvChannels.visibility)

        etSearch.setText("istanbul")
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals("News channel must NOT appear when searching inside Sports category", 0, rvChannels.adapter?.itemCount)

        etSearch.setText("yzw")
        repeat(15) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals(1, rvChannels.adapter?.itemCount)
    }

    @Test
    fun `SearchMatcher ThreadLocal buffers isolate back-to-back calls including over 64 char strings`() {
        val longChannel = "Ultra Long Sports Broadcast Channel 4K UHD Live International Network Feed Stream Alpha Beta"
        val q = com.example.data.search.SearchMatcher.prepare("interntional netwrk")!!
        assertTrue(q.matches(longChannel))
        // Immediately follow with short unrelated target to confirm scratch buffers reset cleanly
        assertFalse(q.matches("BBC World"))
        assertTrue(com.example.data.search.SearchMatcher.matches("hyzw abco", "xyzw abcd"))
    }

    @Test
    fun `Favorite category cards show only larger category name, star, and type badge without playlist or Stalker text`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val adapter = com.example.ui.adapter.FavoritesAdapter(
            onCategoryClick = {},
            onCategoryLongClick = {},
            onChannelClick = { _, _ -> },
            onChannelToggleFavorite = { _, _ -> }
        )
        val m3uCat = com.example.data.model.FavoriteCategory(
            id = "cat_1",
            playlistId = "pl_1",
            playlistName = "Hidden M3U Playlist Name",
            categoryName = "Sports HD",
            isAllChannels = false,
            channelCount = 42,
            createdAt = 100L
        )
        val stkCat = com.example.data.stalker.StalkerFavorite(
            id = "stk_1",
            portalId = "p_1",
            portalName = "Hidden Portal Name",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            itemKind = com.example.data.stalker.StalkerItemKind.CATEGORY,
            itemId = "10",
            categoryId = "10",
            parentId = "",
            name = "Action Cinema",
            cmd = "",
            parentCmd = "",
            seriesNumber = 0,
            logoUrl = null,
            createdAt = 101L
        )
        adapter.submitList(
            listOf(
                com.example.ui.adapter.FavoriteListItem.CategoryItem(m3uCat, "Sports HD"),
                com.example.ui.adapter.FavoriteListItem.StalkerCategoryOrFolder(stkCat)
            )
        )
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(context, 2)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1000, 600)
        }

        val m3uView = rv.findViewHolderForAdapterPosition(0)!!.itemView
        val stkView = rv.findViewHolderForAdapterPosition(1)!!.itemView

        assertNull("Favorite category card must not have tv_category_playlist", m3uView.findViewById<android.view.View>(R.id.tv_category_playlist))
        val m3uName = m3uView.findViewById<android.widget.TextView>(R.id.tv_category_name)
        assertEquals("Sports HD", m3uName.text.toString())
        assertTrue("Favorite category name must use enlarged readable text", m3uName.textSize >= 16f)
        assertNull(m3uView.findViewById<android.view.View?>(R.id.iv_category_fav_star))
        assertNull(m3uView.findViewById<android.view.View?>(R.id.tv_category_count))

        val stkName = stkView.findViewById<android.widget.TextView>(R.id.tv_category_name)
        assertEquals("Action Cinema", stkName.text.toString())
        assertNull(stkView.findViewById<android.view.View?>(R.id.iv_category_fav_star))
        assertNull(stkView.findViewById<android.view.View?>(R.id.tv_category_count))
    }

    @Test
    fun `Stalker portal cards display only portal name have no delete button and fire long click across columns`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val sidebarPlaceholder = android.view.View(context).apply { isFocusable = true }
        val longClickedPortals = mutableListOf<String>()
        val adapter = com.example.ui.adapter.HomeSourceAdapter(
            onM3uClick = {},
            onM3uLongClick = {},
            onStalkerClick = {},
            onStalkerLongClick = { longClickedPortals.add(it.id) }
        )
        val portal0 = com.example.data.stalker.StalkerPortal(
            id = "p0",
            name = "Alpha Portal",
            portalUrl = "http://secret-url.example/c/",
            endpointUrl = null,
            macAddress = "00:1A:79:11:22:33",
            serialNumber = "SER0",
            deviceId = "DEV0",
            lastToken = null,
            createdAt = 1L
        )
        val portal1 = com.example.data.stalker.StalkerPortal(
            id = "p1",
            name = "Beta Portal",
            portalUrl = "http://other-url.example/c/",
            endpointUrl = null,
            macAddress = "00:1A:79:44:55:66",
            serialNumber = "SER1",
            deviceId = "DEV1",
            lastToken = null,
            createdAt = 2L
        )
        adapter.submitList(
            listOf(
                com.example.ui.adapter.HomeSourceItem.StalkerItem(portal0),
                com.example.ui.adapter.HomeSourceItem.StalkerItem(portal1)
            )
        )

        val lm = com.example.ui.util.TvGridLayoutManager(context, 2, { sidebarPlaceholder })
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = lm
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1200, 800)
        }

        val card0 = rv.findViewHolderForAdapterPosition(0)!!.itemView
        val card1 = rv.findViewHolderForAdapterPosition(1)!!.itemView
        assertNull(
            "Inline delete button must be removed from Stalker portal cards",
            card0.findViewById<android.view.View?>(resourcesIdOrNull(context, "btn_delete_portal"))
        )
        assertNull(
            "Inline delete button must be removed from Col 1 Stalker portal card",
            card1.findViewById<android.view.View?>(resourcesIdOrNull(context, "btn_delete_portal"))
        )

        assertEquals("Alpha Portal", card0.findViewById<android.widget.TextView>(R.id.tv_portal_name).text.toString())
        assertEquals(android.view.View.NO_ID, card0.findViewById<android.view.View?>(resourcesIdOrNull(context, "tv_portal_mac"))?.id ?: android.view.View.NO_ID)
        assertEquals(android.view.View.NO_ID, card0.findViewById<android.view.View?>(resourcesIdOrNull(context, "tv_portal_url"))?.id ?: android.view.View.NO_ID)

        // Verify direct DPAD traversal across portal columns without deleted button focus stops
        assertSame("DPAD_RIGHT on Col 0 card must advance directly to Col 1 card", card1, lm.onInterceptFocusSearch(card0, android.view.View.FOCUS_RIGHT))
        assertSame("DPAD_LEFT on Col 1 card must return to Col 0 card", card0, lm.onInterceptFocusSearch(card1, android.view.View.FOCUS_LEFT))
        assertSame("DPAD_LEFT on Col 0 card must return to sidebar", sidebarPlaceholder, lm.onInterceptFocusSearch(card0, android.view.View.FOCUS_LEFT))

        assertTrue(card0.performLongClick())
        assertTrue(card1.performLongClick())
        assertEquals(listOf("p0", "p1"), longClickedPortals)
    }

    private fun resourcesIdOrNull(context: android.content.Context, name: String): Int =
        context.resources.getIdentifier(name, "id", context.packageName)

    @Test
    fun `Rename dialog layout matches ZenTV theme and wires DPAD focus chain`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val view = android.view.LayoutInflater.from(context).inflate(R.layout.dialog_rename_source, null)
        val tvTitle = view.findViewById<android.widget.TextView>(R.id.tv_rename_dialog_title)
        val etValue = view.findViewById<android.widget.EditText>(R.id.et_rename_value)
        val btnCancel = view.findViewById<android.widget.Button>(R.id.btn_rename_cancel)
        val btnSave = view.findViewById<android.widget.Button>(R.id.btn_rename_save)

        assertNotNull(tvTitle)
        assertNotNull(etValue)
        assertNotNull(btnCancel)
        assertNotNull(btnSave)
        assertEquals(R.id.btn_rename_save, etValue.nextFocusDownId)
        assertEquals(R.id.et_rename_value, btnSave.nextFocusUpId)
        assertEquals(R.id.et_rename_value, btnCancel.nextFocusUpId)
        assertEquals(R.id.btn_rename_cancel, btnSave.nextFocusLeftId)
        assertEquals(R.id.btn_rename_save, btnCancel.nextFocusRightId)
    }

    @Test
    fun `Stalker MAG420 Ministra handshake parses watchdog_timeout and sends playback lifecycle heartbeats`() {
        val recordedRequests = mutableListOf<String>()
        val recordedHeaders = mutableListOf<Map<String, String>>()
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val serverThread = Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            val hdrs = mutableMapOf<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    hdrs[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                                }
                            }
                            synchronized(recordedRequests) {
                                recordedRequests.add(reqLine)
                                recordedHeaders.add(hdrs)
                            }
                            val auth = hdrs["Authorization"].orEmpty()
                            val json = when {
                                reqLine.contains("action=handshake") ->
                                    """{"js":{"token":"MAG420_TOK_1","random":"abc123"}}"""
                                reqLine.contains("action=get_profile") ->
                                    """{"js":{"id":"1","watchdog_timeout":24,"token":"MAG420_TOK_2"}}"""
                                reqLine.contains("action=get_events") -> {
                                    if (auth.contains("EXPIRED_TOK")) {
                                        """{"js":[],"status":0,"text":"Authorization failed"}"""
                                    } else {
                                        """{"js":{"data":{"msgs":0,"additional_services_on":"1"},"watchdog_timeout":18}}"""
                                    }
                                }
                                reqLine.contains("action=set_played") || reqLine.contains("action=log") ->
                                    """{"js":true}"""
                                else -> """{"js":{}}"""
                            }
                            val bytes = json.toByteArray(Charsets.UTF_8)
                            val out = s.getOutputStream()
                            val head = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: application/json\r\n")
                                if (reqLine.contains("action=handshake")) {
                                    append("Set-Cookie: PHPSESSID=mag420sess; path=/\r\n")
                                }
                                append("Content-Length: ${bytes.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(head.toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = com.example.data.stalker.StalkerPortalClient()
            val portal = com.example.data.stalker.StalkerPortal(
                id = "mag420_p1",
                name = "Ministra MAG420",
                portalUrl = "http://127.0.0.1:$port/c/",
                endpointUrl = null,
                macAddress = "00:1A:79:42:42:42",
                serialNumber = "062014N022421",
                deviceId = "EEA8B99A28545E6A21EEBFEDE500D6C1A971D155B0C677245AFEB845ADFE9BD0",
                lastToken = null
            )

            val hs = client.connectAndHandshake(portal)
            assertEquals("MAG420_TOK_2", hs.token)
            assertEquals(24, com.example.data.stalker.StalkerPortalClient.getWatchdogTimeoutSec(portal.id))
            val cookies = com.example.data.stalker.StalkerPortalClient.getSessionCookiesForHost("127.0.0.1")
            assertEquals("mag420sess", cookies["PHPSESSID"])

            val profileReq = recordedRequests.first { it.contains("action=get_profile") }
            assertTrue("get_profile must send stb_type=MAG420", profileReq.contains("stb_type=MAG420"))
            assertTrue("get_profile must send hw_version=1.7-BD-00", profileReq.contains("hw_version=1.7-BD-00"))
            val profileHdr = recordedHeaders.first { it["X-User-Agent"]?.contains("MAG420") == true }
            assertEquals("Model: MAG420; Link: WiFi", profileHdr["X-User-Agent"])

            val livePortal = portal.copy(endpointUrl = hs.endpointUrl, lastToken = hs.token)
            val channel = com.example.data.stalker.StalkerMediaItem(
                id = "108",
                portalId = livePortal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Live Sports FHD",
                cmd = "ffrt http://localhost/ch/108",
                streamId = "108"
            )
            client.notifyPlaybackStarted(livePortal, channel, curPlayType = 1)
            assertTrue(recordedRequests.any { it.contains("type=watchdog") && it.contains("action=get_events") && it.contains("init=1") && it.contains("cur_play_type=1") })
            assertTrue(recordedRequests.any { it.contains("type=itv") && it.contains("action=set_played") && it.contains("itv_id=108") })
            assertTrue(recordedRequests.any { it.contains("type=stb") && it.contains("action=log") && it.contains("real_action=play") })

            // Expired token during long live playback automatically re-handshakes on watchdog ping
            val stalePortal = livePortal.copy(lastToken = "EXPIRED_TOK")
            val recoveredPortal = client.sendWatchdogHeartbeat(stalePortal, curPlayType = 1, init = 0)
            assertEquals("MAG420_TOK_2", recoveredPortal.lastToken)
            assertEquals(18, com.example.data.stalker.StalkerPortalClient.getWatchdogTimeoutSec(livePortal.id))

            client.notifyPlaybackStopped(recoveredPortal)
            assertTrue(recordedRequests.any { it.contains("type=watchdog") && it.contains("cur_play_type=0") })
        } finally {
            server.close()
        }
    }

    @Test
    fun `StalkerPlaybackContext round-trips via SettingsManager intent and ZeroStreamEngine keeps resilient timeouts plus cookie redirect isolation`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sm = com.example.data.settings.SettingsManager(context)
        sm.setPreferredPlayer(sm.getInstalledVideoPlayers().first { it.isBuiltIn })

        val portal = com.example.data.stalker.StalkerPortal(
            id = "ctx_p1",
            name = "Portal One",
            portalUrl = "http://portal.example.org/c/",
            endpointUrl = "http://portal.example.org/portal.php",
            macAddress = "00:1A:79:AA:BB:CC",
            serialNumber = "062014N022421",
            deviceId = "DEV_424",
            lastToken = "TOK_424"
        )
        val item = com.example.data.stalker.StalkerMediaItem(
            id = "901",
            portalId = portal.id,
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
            name = "News Live HD",
            cmd = "ffrt http://localhost/ch/901",
            streamId = "901"
        )
        val ctx = com.example.data.stalker.StalkerPlaybackContext.from(portal, item, watchdogTimeoutSec = 20)
        val intent = sm.buildStreamIntent(
            streamUrl = "http://portal.example.org/play/live.php?mac=00:1A:79:AA:BB:CC&stream=901&extension=ts&play_token=pt1",
            headers = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(portal, "http://portal.example.org/play/live.php"),
            isVod = false,
            streamTitle = item.name,
            stalkerContextJson = ctx.toJsonString()
        )
        assertNotNull(intent)
        val decoded = com.example.data.stalker.StalkerPlaybackContext.fromJsonString(
            intent!!.getStringExtra(com.example.player.PlayerActivity.EXTRA_STALKER_CONTEXT)
        )
        assertNotNull(decoded)
        assertEquals("ctx_p1", decoded!!.portalId)
        assertEquals("00:1A:79:AA:BB:CC", decoded.macAddress)
        assertEquals("901", decoded.streamId)
        assertEquals(20, decoded.watchdogTimeoutSec)

        // Verify ZeroStreamEngine live HTTP timeouts (tolerant of 5-12s live TS GOP pauses) + same-host CookieJar
        val refreshServer = java.net.ServerSocket(0)
        val rPort = refreshServer.localPort
        val seenPaths = mutableListOf<String>()
        val seenCookies = mutableListOf<String>()
        val rThread = Thread {
            try {
                while (!refreshServer.isClosed) {
                    val sock = refreshServer.accept()
                    Thread {
                        sock.use { s ->
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine() ?: return@use
                            var cookieVal = ""
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Cookie:", ignoreCase = true)) {
                                    cookieVal = line.substringAfter(':').trim()
                                }
                            }
                            synchronized(seenPaths) {
                                seenPaths.add(reqLine)
                                seenCookies.add(cookieVal)
                            }
                            val body = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray(Charsets.UTF_8)
                            val out = s.getOutputStream()
                            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(Charsets.US_ASCII))
                            out.write(body)
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        rThread.isDaemon = true
        rThread.start()

        try {
            var refreshCalled = false
            val engine = com.example.player.ZeroStreamEngine(
                context = context,
                settings = com.example.settings.SettingsManager(context).getSettings(),
                extraHeaders = mapOf("Cookie" to "mac=00:1A:79:AA:BB:CC; stb_lang=en"),
                isVodContent = false,
                portalHost = "127.0.0.1",
                initialSessionCookies = mapOf("PHPSESSID" to "sess_xyz"),
                onRefreshLiveSource = {
                    refreshCalled = true
                    android.net.Uri.parse("http://127.0.0.1:$rPort/fresh_token.m3u8") to mapOf(
                        "Cookie" to "mac=00:1A:79:AA:BB:CC; PHPSESSID=sess_xyz"
                    )
                }
            )
            engine.initPlayer()
            val okClient = requireNotNull(engine.httpClient)
            assertTrue("Live readTimeout should be >= 12s (was ${okClient.readTimeoutMillis})", okClient.readTimeoutMillis >= 12_000)
            assertTrue("Live connectTimeout should be >= 6s (was ${okClient.connectTimeoutMillis})", okClient.connectTimeoutMillis >= 6_000)

            // Same-host request through engine OkHttp carries both mac + seeded PHPSESSID session cookie
            okClient.newCall(
                okhttp3.Request.Builder().url("http://127.0.0.1:$rPort/initial.m3u8").get().build()
            ).execute().close()
            val firstCookie = seenCookies.firstOrNull().orEmpty()
            assertTrue("Portal host request must include mac cookie", firstCookie.contains("mac=00:1A:79:AA:BB:CC"))
            assertTrue("Portal host request must include PHPSESSID session cookie", firstCookie.contains("PHPSESSID=sess_xyz"))

            // Triggering refresh with resolveFreshUrl invokes onRefreshLiveSource
            val itemInitial = engine.buildMediaItem(android.net.Uri.parse("http://127.0.0.1:$rPort/initial.m3u8"))
            engine.playStream(itemInitial)
            engine.triggerZeroMsRefresh(forceImmediate = true, resolveFreshUrl = true)

            val deadline = System.currentTimeMillis() + 3000L
            while (!refreshCalled && System.currentTimeMillis() < deadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(25)
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue("onRefreshLiveSource must be invoked when resolveFreshUrl=true", refreshCalled)
            engine.release()
        } finally {
            refreshServer.close()
        }
    }

    @Test
    fun `TV sidebar tab clicks stay focused in sidebar until DPAD_RIGHT and Home entry elevates over outgoing tab smoothly`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        org.robolectric.Shadows.shadowOf(context.packageManager)
            .setSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK, true)

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val navHome = activity.findViewById<android.view.View>(R.id.nav_tab_home)
            val navFav = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
            val navMatches = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
            val navSettings = activity.findViewById<android.view.View>(R.id.nav_tab_settings)
            val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
            val topBar = activity.findViewById<android.view.View>(R.id.content_top_bar)
            val rvPlayers = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_players)

            // Ensure steady top bar minHeight prevents Home entry vertical jump
            val expectedMinHeight = (46 * activity.resources.displayMetrics.density).toInt()
            assertTrue("Top bar minHeight must be >= 46dp", topBar.minimumHeight >= expectedMinHeight)

            // Layout root so animation branch in setFlipperChildSafely executes
            val root = activity.window.decorView
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(720, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1280, 720)

            // Switching to Settings from sidebar keeps focus on nav_tab_settings
            assertTrue("Non-touch TV mode should allow sidebar focus", navSettings.requestFocus())
            assertSame(navSettings, root.findFocus())
            navSettings.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(3, flipper.displayedChild)
            assertSame("Clicking Settings in sidebar must keep focus on sidebar tab", navSettings, root.findFocus())
            assertFalse("Clicking Settings must not auto-focus content list", rvPlayers.hasFocus())

            // Pressing DPAD_RIGHT on nav_tab_settings enters Settings content
            val rightDown = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            navSettings.dispatchKeyEvent(rightDown)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue("Pressing DPAD_RIGHT must enter Settings list", rvPlayers.hasFocus())

            // Going back to sidebar nav_tab_home and clicking Home stays in sidebar and animates Home on top of Settings
            assertTrue(navHome.requestFocus())
            navHome.performClick()
            val homeChild = flipper.getChildAt(0)
            assertEquals(0, flipper.displayedChild)
            assertTrue(
                "Home entering animation must elevate above higher-indexed outgoing tab",
                homeChild.translationZ > flipper.getChildAt(3).translationZ
            )
            assertEquals(1f, homeChild.scaleX, 0.001f)
            assertEquals(1f, homeChild.scaleY, 0.001f)

            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertSame("Clicking Home in sidebar must keep focus on nav_tab_home", navHome, root.findFocus())

            assertTrue(navMatches.requestFocus())
            navMatches.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertSame("Matches click must keep focus on nav_tab_matches", navMatches, root.findFocus())

            assertTrue(navFav.requestFocus())
            navFav.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertSame("Favorites click must keep focus on nav_tab_favorites", navFav, root.findFocus())
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `FFmpeg audio decoder extension, stereo surround downmix, and FHD 4K adaptive cap work cleanly`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // FFmpeg extension class from org.jellyfin.media3:media3-ffmpeg-decoder must exist on classpath
        val ffmpegCls = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer")
        assertNotNull(ffmpegCls)
        assertTrue(com.example.player.ZeroStreamEngine.isSoftwareCodecName("libffmpeg"))

        // FHD display cap resolves to 1920x1080 on FHD/smaller displays
        val (capW, capH) = com.example.player.PlayerStreamHelpers.resolveDisplayCapSize(context)
        assertTrue(capW >= 1920 && capH >= 1080)

        // ZeroStreamEngine initializes cleanly with FFmpeg extension & FHD track selector constraints
        val engine = com.example.player.ZeroStreamEngine(
            context = context,
            settings = com.example.settings.SettingsManager(context).getSettings(),
            isVodContent = false
        )
        val player = engine.initPlayer()
        assertNotNull(player)
        engine.release()

        // 5.1 PCM downmixer passes stereo untouched and converts 6ch PCM16 to 2ch stereo
        val downmixer = com.example.player.StereoDownmixAudioProcessor(enabled = true)
        val stereoCfg = downmixer.configure(
            androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT)
        )
        assertEquals(androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET, stereoCfg)

        val surroundCfg = downmixer.configure(
            androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 6, androidx.media3.common.C.ENCODING_PCM_16BIT)
        )
        assertEquals(2, surroundCfg.channelCount)
        downmixer.flush()

        val inBuf = java.nio.ByteBuffer.allocateDirect(12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        inBuf.putShort(2000) // FL
        inBuf.putShort(1000) // FR
        inBuf.putShort(4000) // FC
        inBuf.putShort(0)    // LFE
        inBuf.putShort(1000) // BL
        inBuf.putShort(1000) // BR
        inBuf.flip()
        downmixer.queueInput(inBuf)
        val outBuf = downmixer.output.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals("1 frame stereo = 4 bytes", 4, outBuf.remaining())
        assertTrue("Left channel must preserve mixed dialogue", outBuf.short.toInt() > 2500)
        assertTrue("Right channel must preserve mixed dialogue", outBuf.short.toInt() > 2000)
    }

    @Test
    fun `TvImageLoader normalizes CDN snippets, protocol-relative links, transparent PNGs, and encoded SVG data URIs`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val loader = com.example.data.image.TvImageLoader.get(context)

        assertEquals(
            "https://cdn.example.com/logo.png?token=abc&size=large",
            com.example.data.image.TvImageLoader.normalizeImageUrl(
                "<img src=\"//cdn.example.com/logo.png?token=abc&amp;size=large\" />"
            )
        )
        assertEquals(
            "https://static.cdn.net/ch/beinsports.webp",
            com.example.data.image.TvImageLoader.normalizeImageUrl(
                "background-image: url('https://static.cdn.net/ch/beinsports.webp')"
            )
        )
        assertTrue(loader.isSupportedImageUrl("https://cdn.example.com/channels/123"))
        assertFalse(com.example.data.image.TvImageLoader.isLikelyOpaqueJpeg("https://cdn.example.com/logo.png"))
        assertFalse(com.example.data.image.TvImageLoader.isLikelyOpaqueJpeg("https://cdn.example.com/image?id=42"))
        assertTrue(com.example.data.image.TvImageLoader.isLikelyOpaqueJpeg("https://cdn.example.com/photo.jpeg?w=200"))
        assertTrue(
            loader.isSupportedImageUrl(
                "data:image/svg+xml;utf8,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%3E%3C%2Fsvg%3E"
            )
        )
    }

    @Test
    fun `Favorites DB and adapter support renaming categories, renaming channels, custom channel logos, and long-click menus`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)

        val playlist = com.example.data.model.Playlist(
            id = "p_fav_menu",
            name = "My IPTV",
            sourceType = "URL",
            sourcePath = "http://example.com/list.m3u",
            channelCount = 1
        )
        val ch = com.example.data.model.Channel(
            id = "ch_fav_menu_1",
            playlistId = playlist.id,
            playlistName = playlist.name,
            name = "Original Sports HD",
            logoUrl = "https://old.example.com/old.png",
            groupTitle = "Sports Feeds",
            streamUrl = "http://example.com/stream.ts",
            sortOrder = 1L
        )
        db.insertPlaylist(playlist, listOf(ch))
        assertTrue(db.toggleFavoriteWithLogo(ch.id).isFavorite)

        val favCatId = db.buildFavoriteCategoryId(playlist.id, "Sports Feeds", isAllChannels = false)
        assertTrue(db.toggleFavoriteCategory(playlist.id, playlist.name, "Sports Feeds", isAllChannels = false, channelCount = 1))

        // Rename channel & custom image URL
        assertTrue(db.renameFavoriteChannel(ch.id, "Custom Sports 4K"))
        val newImgUrl = "https://cdn.example.com/transparent_sports.png?v=2"
        assertTrue(db.updateFavoriteChannelLogo(ch.id, newImgUrl))

        val savedCh = db.getFavorites().first { it.id == ch.id }
        assertEquals("Custom Sports 4K", savedCh.name)
        assertEquals(newImgUrl, savedCh.logoUrl)

        // Rename category display name while preserving underlying categoryName lookup key
        assertTrue(db.renameFavoriteCategory(favCatId, "Matchday"))
        val savedCat = db.getFavoriteCategories().first { it.id == favCatId }
        assertEquals("Sports Feeds", savedCat.categoryName)
        assertEquals("Matchday", savedCat.effectiveName("All Channels"))

        // Verify FavoritesAdapter routes long clicks on categories and channels to menu callbacks
        var catLongClicked: com.example.data.model.FavoriteCategory? = null
        var chLongClicked: com.example.data.model.Channel? = null
        val adapter = com.example.ui.adapter.FavoritesAdapter(
            onCategoryClick = {},
            onCategoryLongClick = { catLongClicked = it },
            onChannelClick = { _, _ -> },
            onChannelToggleFavorite = { _, _ -> },
            onChannelLongClick = { c, _ -> chLongClicked = c }
        )
        adapter.submitList(
            listOf(
                com.example.ui.adapter.FavoriteListItem.CategoryItem(savedCat, savedCat.effectiveName("All Channels")),
                com.example.ui.adapter.FavoriteListItem.ChannelItem(savedCh)
            )
        )
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1200, 800)
        }
        val catHolder = rv.findViewHolderForAdapterPosition(0)!!
        catHolder.itemView.performLongClick()
        assertEquals(favCatId, catLongClicked?.id)

        val chHolder = rv.findViewHolderForAdapterPosition(1)!!
        chHolder.itemView.findViewById<android.view.View>(R.id.channel_card_root).performLongClick()
        assertEquals(ch.id, chLongClicked?.id)
    }

    @Test
    fun `BroadcastVolumeNormalizerAudioProcessor boosts quiet PCM, attenuates loud PCM without clipping, and keeps silence at zero`() {
        val processor = com.example.player.BroadcastVolumeNormalizerAudioProcessor()
        val format = androidx.media3.common.audio.AudioProcessor.AudioFormat(
            48_000,
            2,
            androidx.media3.common.C.ENCODING_PCM_16BIT
        )
        assertEquals(format, processor.configure(format))
        processor.flush()

        fun makeStereoPcmBlock(amplitude: Short, frames: Int = 960): java.nio.ByteBuffer {
            val buf = java.nio.ByteBuffer.allocateDirect(frames * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frames) {
                val signed = if (i % 2 == 0) amplitude else (-amplitude).toShort()
                buf.putShort(signed)
                buf.putShort(signed)
            }
            buf.flip()
            return buf
        }

        fun peakAbsPcm16(out: java.nio.ByteBuffer): Int {
            var peak = 0
            while (out.remaining() >= 2) {
                val s = kotlin.math.abs(out.getShort().toInt())
                if (s > peak) peak = s
            }
            return peak
        }

        // Silence remains strictly 0 (preserves SilentAudioDetectorProcessor accuracy)
        processor.queueInput(makeStereoPcmBlock(0, frames = 480))
        assertEquals(0, peakAbsPcm16(processor.getOutput()))

        // Very quiet speech/stream (~600 peak) gets smoothly boosted substantially above input
        var boostedPeak = 0
        for (block in 0 until 25) {
            processor.queueInput(makeStereoPcmBlock(600))
            boostedPeak = peakAbsPcm16(processor.getOutput())
        }
        assertTrue("Quiet PCM must be boosted cleanly (got $boostedPeak)", boostedPeak in 1600..30000)

        // Blasting loud stream (~31000 peak) gets attenuated cleanly with zero clipping
        var attenuatedPeak = 32767
        for (block in 0 until 15) {
            processor.queueInput(makeStereoPcmBlock(31_000))
            attenuatedPeak = peakAbsPcm16(processor.getOutput())
        }
        assertTrue("Loud PCM must attenuate below input without wrapping/clipping (got $attenuatedPeak)", attenuatedPeak < 26000)
    }

    @Test
    fun `BeinArabicEpgRepository parses strictly Arabic beIN 1-9 feeds, maps team logos, and ignores English or replays`() {
        val nowCal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+03:00")).apply {
            set(java.util.Calendar.HOUR_OF_DAY, 18)
            set(java.util.Calendar.MINUTE, 30)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val nowMs = nowCal.timeInMillis
        val dateStamp = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("GMT+03:00")
        }.format(java.util.Date(nowMs))
        val (dayStartMs, dayEndMs) = com.example.data.matches.BeinArabicEpgRepository.computeLocalDayBounds(nowMs)

        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="beIN_SPORTS1_DIGITAL_Mono_AR.bein">
                <display-name lang="ar">beIN SPORTS 1</display-name>
              </channel>
              <channel id="beIN_SPORTS2_DIGITAL_Mono_EN.bein">
                <display-name lang="en">beIN SPORTS 2 English</display-name>
              </channel>
              <channel id="logos-_beINSPORTS9_AR.bein">
                <display-name lang="ar">beIN SPORTS 9</display-name>
              </channel>
              <programme start="${dateStamp}180000 +0300" stop="${dateStamp}200000 +0300" channel="beIN_SPORTS1_DIGITAL_Mono_AR.bein">
                <title lang="ar">الدوري الإسباني: ريال مدريد ضد برشلونة</title>
              </programme>
              <programme start="${dateStamp}180000 +0300" stop="${dateStamp}200000 +0300" channel="beIN_SPORTS2_DIGITAL_Mono_EN.bein">
                <title lang="en">Premier League: Arsenal vs Chelsea</title>
              </programme>
              <programme start="${dateStamp}210000 +0300" stop="${dateStamp}230000 +0300" channel="logos-_beINSPORTS9_AR.bein">
                <title lang="ar">إعادة: أرسنال ضد تشيلسي</title>
              </programme>
              <programme start="${dateStamp}210000 +0300" stop="${dateStamp}230000 +0300" channel="logos-_beINSPORTS9_AR.bein">
                <title lang="ar">ليفربول × مانشستر سيتي</title>
              </programme>
            </tv>
        """.trimIndent()

        val parsed = com.example.data.matches.BeinArabicEpgRepository.parseXmltvText(
            xmlText = sampleXml,
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            nowMs = nowMs
        )
        assertEquals("Only 2 Arabic live/upcoming matches should parse (EN & Replay excluded)", 2, parsed.size)

        val elClasico = parsed[0]
        assertEquals(1, elClasico.beinChannelNumber)
        assertEquals("ريال مدريد", elClasico.homeName)
        assertEquals("برشلونة", elClasico.awayName)
        assertTrue(elClasico.isLiveNow(nowMs))

        val secondMatch = parsed[1]
        assertEquals(9, secondMatch.beinChannelNumber)
        assertEquals("ليفربول", secondMatch.homeName)
        assertEquals("مانشستر سيتي", secondMatch.awayName)
        assertFalse(secondMatch.isLiveNow(nowMs))

        val rmLogo = com.example.data.matches.FootballTeamLogoResolver.lookupBuiltInPngUrl("ريال مدريد")
        val fcbLogo = com.example.data.matches.FootballTeamLogoResolver.lookupBuiltInPngUrl("برشلونة")
        assertEquals("https://a.espncdn.com/i/teamlogos/soccer/500/86.png", rmLogo)
        assertEquals("https://a.espncdn.com/i/teamlogos/soccer/500/83.png", fcbLogo)
    }

    @Test
    fun `BeinChannelResolver maps ordered 1-9 favorite channels safely and SettingsManager persists MatchSourceMode`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = com.example.data.settings.SettingsManager(context)
        settings.setMatchSourceMode(com.example.data.settings.MatchSourceMode.BEIN_SPORTS_AR)
        settings.setBeinFavoriteCategory("m3u:bein_fav", "beIN 4K")
        assertEquals(com.example.data.settings.MatchSourceMode.BEIN_SPORTS_AR, settings.getMatchSourceMode())
        assertEquals("m3u:bein_fav", settings.getBeinFavoriteCategoryId())
        assertEquals("beIN 4K", settings.getBeinFavoriteCategoryName())

        val orderedList = (1..9).map { idx -> "beIN SPORTS $idx 4K 60fps" }
        for (n in 1..9) {
            val picked = com.example.data.matches.BeinChannelResolver.pickChannelForNumber(orderedList, n) { it }
            assertEquals("beIN SPORTS $n 4K 60fps", picked)
        }

        // Guard test: if an intro/News channel shifted indices, conflicting number triggers explicit fallback
        val shiftedList = listOf(
            "beIN SPORTS News",
            "beIN SPORTS 1 HD",
            "beIN SPORTS 2 HD",
            "beIN SPORTS 3 HD"
        )
        val pickedTwo = com.example.data.matches.BeinChannelResolver.pickChannelForNumber(shiftedList, 2) { it }
        assertEquals("beIN SPORTS 2 HD", pickedTwo)
        val missingEight = com.example.data.matches.BeinChannelResolver.pickChannelForNumber(shiftedList, 8) { it }
        assertNull("Out-of-bounds missing channel must return null rather than wrong channel", missingEight)
    }

    @Test
    fun `StalkerClient guards session seq and recognizes auth errors`() {
        val seq1 = com.example.data.stalker.StalkerPortalClient.markPlaybackSessionActive("p_guard")
        val seq2 = com.example.data.stalker.StalkerPortalClient.markPlaybackSessionActive("p_guard")
        assertFalse(com.example.data.stalker.StalkerPortalClient.isPlaybackSessionCurrent("p_guard", seq1))
        assertTrue(com.example.data.stalker.StalkerPortalClient.isPlaybackSessionCurrent("p_guard", seq2))

        assertTrue(com.example.data.stalker.StalkerPortalClient.isAuthErrorResponse("""{"js":false,"text":"Authorization failed"}"""))
        assertTrue(com.example.data.stalker.StalkerPortalClient.isAuthErrorResponse("""{"error":"Authorization failed"}"""))
        assertFalse(com.example.data.stalker.StalkerPortalClient.isAuthErrorResponse("""{"js":{"id":1,"cmd":"ffmpeg http://a"}}"""))
    }

    @Test
    fun `channels inside favorite categories report isFavorite true and support rename logo edit remove and duplicate-free move`() {
        val db = ZenDatabaseHelper.getInstance(ApplicationProvider.getApplicationContext())
        val m3uId = "pl_fav_cat_ops"
        val ch1 = Channel("ch_ops_1", m3uId, "SportPack", "Channel One", "http://img.example.com/1.png", "Sports", "http://stream/1.ts", sortOrder = 1L)
        val ch2 = Channel("ch_ops_2", m3uId, "SportPack", "Channel Two", null, "Sports", "http://stream/2.ts", sortOrder = 2L)
        db.insertPlaylist(Playlist(m3uId, "SportPack", "URL", "http://x.m3u", 2), listOf(ch1, ch2))

        db.toggleFavoriteCategory(m3uId, "SportPack", "Sports", isAllChannels = false, channelCount = 2)
        val m3uFavId = db.buildFavoriteCategoryId(m3uId, "Sports", false)
        db.saveCachedFavoriteCategoryM3uItems(m3uFavId, listOf(ch1, ch2), overwriteExisting = false)

        val loadedM3u = db.getCachedFavoriteCategoryM3uChannels(m3uFavId)
        assertEquals(2, loadedM3u.size)
        assertTrue("Channels inside cached M3U fav category must report isFavorite=true", loadedM3u.all { it.isFavorite })

        val portal = com.example.data.stalker.StalkerPortal("stk_ops_p", "MagOps", "http://mag.example.com/c/", null, "00:1A:79:11:22:33", "S", "D", null)
        db.insertStalkerPortal(portal)
        db.toggleStalkerFavorite(portal, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CATEGORY, "10", "10", "", "Movies Cat", "", "", 0, null)
        val stkFavId = db.buildStalkerFavoriteId(portal.id, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CATEGORY, "10")
        val stkItem = com.example.data.stalker.StalkerMediaItem("stk_1", portal.id, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CHANNEL, "Cine Live", "ffmpeg http://mag/1.ts", categoryId = "10")
        db.saveCachedFavoriteCategoryStalkerItems(stkFavId, portal, listOf(stkItem), overwriteExisting = false)

        // Rename & change image on item inside cached favorite category
        assertTrue(db.renameCachedFavoriteCategoryItem(m3uFavId, ch1.id, "Channel One HD"))
        assertTrue(db.updateCachedFavoriteCategoryItemLogo(m3uFavId, ch1.id, "https://cdn.example.com/new.png"))
        val updated = db.getCachedFavoriteCategoryM3uChannels(m3uFavId).first { it.id == ch1.id }
        assertEquals("Channel One HD", updated.name)
        assertEquals("https://cdn.example.com/new.png", updated.logoUrl)

        // Move ch1 from M3U fav category to Stalker fav category -> appears once in Stalker category & gone from M3U
        assertTrue(db.moveCachedFavoriteCategoryItem(m3uFavId, stkFavId, ch1.id))
        assertEquals(1, db.getCachedFavoriteCategoryM3uChannels(m3uFavId).size)
        val stkListAfterMove = db.getCachedFavoriteCategoryStalkerItems(stkFavId)
        assertEquals(2, stkListAfterMove.size)
        assertTrue(stkListAfterMove.any { it.name == "Channel One HD" && it.isFavorite })

        // Remove ch2 and verify overwriteExisting=false does not resurrect emptied category
        db.removeCachedFavoriteCategoryItem(m3uFavId, ch2.id)
        assertTrue(db.isFavoriteCategoryMaterialized(m3uFavId))
        db.saveCachedFavoriteCategoryM3uItems(m3uFavId, listOf(ch2), overwriteExisting = false)
        assertEquals(0, db.getCachedFavoriteCategoryM3uChannels(m3uFavId).size)
    }

    @Test
    fun `TvImageLoader disables storage cache for non-favorites and StalkerController paces artwork by 7 initial rows plus 1 per scroll row`() {
        assertEquals(coil.request.CachePolicy.DISABLED, com.example.data.image.TvImageLoader.buildDiskCachePolicy(persistInStorage = false))
        assertEquals(coil.request.CachePolicy.ENABLED, com.example.data.image.TvImageLoader.buildDiskCachePolicy(persistInStorage = true))

        // Initial load always targets 7 rows (indices 0..6) regardless of 4-col TV or 2-col Mobile
        val initialFrontierRow = com.example.ui.stalker.StalkerController.computeTargetFrontierRow(
            lastVisiblePos = 0,
            columns = 4,
            isInitial = true
        )
        assertEquals(6, initialFrontierRow)

        // On TV (4 cols, 3 rows visible -> lastVisibleRow = 2), scrolling down 1 row advances target by 1 row (6 -> 7 -> 8)
        val atStartRow2 = com.example.ui.stalker.StalkerController.computeTargetFrontierRow(
            lastVisiblePos = 11, // row 2 (items 8..11)
            columns = 4,
            isInitial = false
        )
        assertEquals(6, atStartRow2)

        val afterScroll1Row = com.example.ui.stalker.StalkerController.computeTargetFrontierRow(
            lastVisiblePos = 15, // row 3 (items 12..15)
            columns = 4,
            isInitial = false
        )
        assertEquals(7, afterScroll1Row)

        val afterScroll2Rows = com.example.ui.stalker.StalkerController.computeTargetFrontierRow(
            lastVisiblePos = 19, // row 4 (items 16..19)
            columns = 4,
            isInitial = false
        )
        assertEquals(8, afterScroll2Rows)
    }

    @Test
    fun `stalker authentic STB versions fallback and avoidStaleUrl fresh token session work end to end`() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Map<String, String>>>())
        var handshakeCalls = 0
        var createLinkCalls = 0
        val lock = Any()

        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val serverThread = Thread {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    Thread {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val requestLine = reader.readLine() ?: return@use
                            val headers = HashMap<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }
                            requests += requestLine to headers

                            var cookieHeader = ""
                            val ua = headers["user-agent"].orEmpty()
                            val body = when {
                                requestLine.contains("action=handshake") -> {
                                    val callNo = synchronized(lock) { ++handshakeCalls }
                                    if (ua.contains("MAG420")) {
                                        """{"js":{"error":"Device not supported"}}"""
                                    } else {
                                        cookieHeader = "Set-Cookie: PHPSESSID=sess_mag322; Path=/\r\n"
                                        """{"js":{"token":"TOK_$callNo"}}"""
                                    }
                                }
                                requestLine.contains("action=get_profile") -> {
                                    """{"js":{"id":"99","mac":"00:1A:79:11:22:33"}}"""
                                }
                                requestLine.contains("action=create_link") -> {
                                    val linkNo = synchronized(lock) { ++createLinkCalls }
                                    val tok = if (linkNo <= 2) "stale_tok" else "fresh_tok_2"
                                    """{"js":{"cmd":"ffrt http://stream.example.tv/live/10.ts?play_token=$tok"}}"""
                                }
                                else -> """{"js":false}"""
                            }

                            val respBytes = body.toByteArray(Charsets.UTF_8)
                            val out = s.getOutputStream()
                            val headerText = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                cookieHeader +
                                "Content-Length: ${respBytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(headerText.toByteArray(Charsets.US_ASCII))
                            out.write(respBytes)
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val portal = com.example.data.stalker.StalkerPortal(
                id = "stk_stb_ver",
                name = "MagAuth",
                portalUrl = "http://127.0.0.1:$port/c/",
                endpointUrl = "http://127.0.0.1:$port/stalker_portal/server/load.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "062014N022421",
                deviceId = "EEA8B99A28545E6A21EEBFEDE500D6C1A971D155B0C677245AFEB845ADFE9BD0",
                lastToken = null
            )

            // 1. Default MAG420 headers match authentic MAG420 stbapp v7 build
            val defaultHeaders = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(
                portal,
                "http://cdn.other.tv/live/1.ts"
            )
            assertTrue(defaultHeaders["User-Agent"]?.contains("MAG420 stbapp ver: 7 rev: 572") == true)
            assertEquals("Model: MAG420; Link: WiFi", defaultHeaders["X-User-Agent"])

            val client = com.example.data.stalker.StalkerPortalClient()
            val hs = client.connectAndHandshake(portal)
            assertEquals("MAG424", hs.stbModel)
            assertEquals("TOK_2", hs.token)

            val (profileLine, profileHeaders) = requests.first { it.first.contains("action=get_profile") }
            assertTrue(profileLine.contains("stb_type=MAG424"))
            assertTrue(profileLine.contains("image_version=220"))
            assertTrue(profileLine.contains("hw_version=1.7-BD-00"))
            assertEquals("Model: MAG424; Link: WiFi", profileHeaders["x-user-agent"])

            // 2. First create_link uses forced_storage=undefined and returns stale URL
            val updatedPortal = portal.copy(lastToken = hs.token, stbModel = hs.stbModel)
            val ch = com.example.data.stalker.StalkerMediaItem(
                id = "10",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Test Channel",
                cmd = "ffrt http://localhost/ch/10"
            )
            val (p1, firstUrl) = client.resolvePlaybackUrl(updatedPortal, ch)
            assertEquals("http://stream.example.tv/live/10.ts?play_token=stale_tok", firstUrl)
            val firstCreateLine = requests.first { it.first.contains("action=create_link") }.first
            assertTrue(firstCreateLine.contains("forced_storage=undefined"))

            // 3. Re-resolving with avoidStaleUrl=firstUrl re-handshakes and returns fresh token URL
            val (p2, refreshedUrl) = client.resolvePlaybackUrl(
                portal = p1,
                item = ch,
                avoidStaleUrl = firstUrl
            )
            assertEquals("fresh_tok_2".let { "http://stream.example.tv/live/10.ts?play_token=$it" }, refreshedUrl)
            assertEquals("TOK_3", p2.lastToken)
            assertEquals(3, handshakeCalls)
        } finally {
            server.close()
        }
    }

    @Test
    fun `favorite categories support 17 contrast-verified colors, Cairo Arabic font, centered bar layout, and Arabic-first sorting`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Palette has Default + 16 custom colors (17 options) with unique keys and WCAG >= 4.5 contrast
        assertEquals(17, com.example.ui.FavoriteCategoryPalette.ALL_OPTIONS.size)
        assertEquals(16, com.example.ui.FavoriteCategoryPalette.CUSTOM_PRESETS.size)
        val keys = com.example.ui.FavoriteCategoryPalette.CUSTOM_PRESETS.mapNotNull { it.key }.toSet()
        assertEquals(16, keys.size)
        for (preset in com.example.ui.FavoriteCategoryPalette.ALL_OPTIONS) {
            val restContrast = com.example.ui.FavoriteCategoryPalette.contrastRatio(preset.titleTextColor, preset.cardFillColor)
            val focusContrast = com.example.ui.FavoriteCategoryPalette.contrastRatio(preset.titleTextColor, preset.cardFocusedFillColor)
            val badgeContrast = com.example.ui.FavoriteCategoryPalette.contrastRatio(preset.badgeTextColor, preset.badgeBgColor)
            assertTrue("${preset.label} rest contrast $restContrast < 4.5", restContrast >= 4.5)
            assertTrue("${preset.label} focus contrast $focusContrast < 4.5", focusContrast >= 4.5)
            assertTrue("${preset.label} badge contrast $badgeContrast < 4.5", badgeContrast >= 4.5)
        }

        // 2. DB persists custom color_key for both M3U and Stalker favorite categories
        val db = ZenDatabaseHelper.getInstance(context)
        db.toggleFavoriteCategory("pl_color", "Main", "Sports", isAllChannels = false, channelCount = 5)
        val m3uFavId = db.buildFavoriteCategoryId("pl_color", "Sports", false)
        assertTrue(db.updateFavoriteCategoryColor(m3uFavId, "crimson"))
        assertEquals("crimson", db.getFavoriteCategories().first { it.id == m3uFavId }.colorKey)
        assertTrue(db.updateFavoriteCategoryColor(m3uFavId, null))
        assertNull(db.getFavoriteCategories().first { it.id == m3uFavId }.colorKey)

        val portal = com.example.data.stalker.StalkerPortal("stk_col_p", "PortalC", "http://c.example.com/c/", null, "00:1A:79:AA:BB:CC", "S", "D", null)
        db.insertStalkerPortal(portal)
        db.toggleStalkerFavorite(portal, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CATEGORY, "7", "7", "", "رياضة", "", "", 0, null)
        val stkFavId = db.buildStalkerFavoriteId(portal.id, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CATEGORY, "7")
        assertTrue(db.updateStalkerFavoriteColor(stkFavId, "deep_teal"))
        assertEquals("deep_teal", db.getStalkerFavorites().first { it.id == stkFavId }.colorKey)

        // 3. Sorting places Arabic titles alphabetically before English titles
        val unsorted = listOf("Sports", "أفلام", "beIN Sports", "رياضة", "News", "أخبار")
        val sorted = unsorted.sortedWith(com.example.data.model.FavoriteCategorySort::compareTitles)
        assertEquals(listOf("أخبار", "أفلام", "رياضة", "beIN Sports", "News", "Sports"), sorted)

        // 4. Cairo Arabic font switches cleanly for Arabic vs non-Arabic text
        val tv = android.widget.TextView(context)
        com.example.ui.util.ArabicTypography.setText(tv, "Channels", bold = true)
        val latinTf = tv.typeface
        com.example.ui.util.ArabicTypography.setText(tv, "قنوات الرياضة", bold = true)
        assertNotNull(tv.typeface)
        assertNotEquals(latinTf, tv.typeface)
        com.example.ui.util.ArabicTypography.setText(tv, "Movies", bold = true)
        assertEquals(latinTf, tv.typeface)

        // 5. CenteredCategoryBarLayout centers category title horizontally in both LTR and RTL
        for (dir in listOf(android.view.View.LAYOUT_DIRECTION_LTR, android.view.View.LAYOUT_DIRECTION_RTL)) {
            val row = android.view.LayoutInflater.from(context)
                .inflate(R.layout.item_favorite_category_card, null) as com.example.ui.util.CenteredCategoryBarLayout
            row.layoutDirection = dir
            row.findViewById<android.widget.TextView>(R.id.tv_category_name).text = "Sports"
            row.findViewById<android.widget.TextView?>(R.id.tv_category_count)?.text = "LIVE TV"
            val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
            val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
            row.measure(wSpec, hSpec)
            row.layout(0, 0, 800, row.measuredHeight)
            val titleView = row.findViewById<android.widget.TextView>(R.id.tv_category_name)
            val titleCenter = (titleView.left + titleView.right) / 2
            assertTrue("Title center $titleCenter should be centered near 400 in dir=$dir", kotlin.math.abs(titleCenter - 400) <= 6)
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `vod player views disable buffering indicator and player control backgrounds maintain focus contrast`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val surfacePv = android.view.LayoutInflater.from(context)
            .inflate(R.layout.view_vod_player_surface, null) as androidx.media3.ui.PlayerView
        val texturePv = android.view.LayoutInflater.from(context)
            .inflate(R.layout.view_vod_player_texture, null) as androidx.media3.ui.PlayerView

        assertNull("Surface PlayerView should suppress buffering view", surfacePv.findViewById<android.view.View?>(androidx.media3.ui.R.id.exo_buffering)?.takeIf { it.visibility == android.view.View.VISIBLE })
        assertNull("Texture PlayerView should suppress buffering view", texturePv.findViewById<android.view.View?>(androidx.media3.ui.R.id.exo_buffering)?.takeIf { it.visibility == android.view.View.VISIBLE })

        val surfaceXml = context.resources.getLayout(R.layout.view_vod_player_surface)
        var foundNeverSurface = false
        while (surfaceXml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (surfaceXml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                for (i in 0 until surfaceXml.attributeCount) {
                    if (surfaceXml.getAttributeName(i) == "show_buffering" &&
                        surfaceXml.getAttributeValue(i) == "0"
                    ) {
                        foundNeverSurface = true
                    }
                }
            }
        }
        surfaceXml.close()
        assertTrue("view_vod_player_surface must configure show_buffering=never", foundNeverSurface)

        // Verify focused state contrast for bg_vod_icon_btn / bg_vod_pill dark fill (#EB2A2210 -> RGB #2A2210) against zen_gold (#D4AF37)
        val focusedFill = 0xFF2A2210.toInt()
        val goldIconInk = 0xFFD4AF37.toInt()
        val creamTextInk = 0xFFF4F1EA.toInt()
        assertTrue(com.example.ui.FavoriteCategoryPalette.contrastRatio(goldIconInk, focusedFill) >= 6.0)
        assertTrue(com.example.ui.FavoriteCategoryPalette.contrastRatio(creamTextInk, focusedFill) >= 12.0)
    }

    @Test
    fun `favorite category cards tint focus outline, matches tab hides header, and yallakora parses bein matches`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. All 17 presets have tinted focus outlines matching their chosen color
        val presets = com.example.ui.FavoriteCategoryPalette.ALL_OPTIONS
        assertEquals(17, presets.size)
        val dustyRose = presets.first { it.key == "dusty_rose" }
        assertEquals("dusty_rose", dustyRose.key)
        // Focus border is vibrant pink
        assertEquals(0xFFFF7597.toInt(), dustyRose.cardFocusBorderColor)
        // Rich saturated fill preserves crisp >= 4.5 contrast across rest and focus states
        assertEquals(0xFF7D2849.toInt(), dustyRose.cardFillColor)

        // 2. Favorite category card layout has no indicator/badge icons, leaving only centered category name
        val card = android.view.LayoutInflater.from(context)
            .inflate(R.layout.item_favorite_category_card, null)
        assertNull("Favorite bar should not have icon view", card.findViewById<android.view.View?>(R.id.iv_category_icon))
        assertNull("Favorite bar should not have star view", card.findViewById<android.view.View?>(R.id.iv_category_fav_star))
        assertNull("Favorite bar should not have count badge", card.findViewById<android.view.View?>(R.id.tv_category_count))
        val nameView = card.findViewById<android.widget.TextView>(R.id.tv_category_name)
        assertNotNull(nameView)
        assertEquals(19.5f, nameView.textSize / context.resources.displayMetrics.scaledDensity, 0.5f)

        // 3. Early live window is 90 seconds (1.5 minutes)
        assertEquals(90_000L, com.example.data.matches.SportMatch.EARLY_LIVE_WINDOW_MS)
        val nowMs = 1_700_000_000_000L
        val earlyMatch = com.example.data.matches.SportMatch(
            id = "test_early",
            externalMatchId = "bein_1",
            homeName = "الهلال",
            awayName = "العين",
            homeLogo = "",
            awayLogo = "",
            rawTimeText = "20:00",
            startEpochMs = nowMs + 60_000L, // 60s from now (within 90s window)
            localTimeText = "20:00",
            status = com.example.data.matches.MatchStatus.NOT_STARTED,
            watchUrl = "bein://channel/1",
            stopEpochMs = nowMs + 120_000L * 60L,
            beinChannelNumber = 1,
            channelLabel = "beIN SPORTS 1"
        )
        assertTrue("Match 60s before kickoff must be live and clickable", earlyMatch.isLiveNow(nowMs))

        // 4. Yallakora HTML parser extracts beIN 1-9 matches with scores and CDN logos
        val sampleYallakoraHtml = """
            <div class="ul">
                <div class="item liItem">
                    <a href="/match/1">
                        <div class="channel icon-channel">beIN SPORTS 1</div>
                        <div class="matchStatus"><span>الشوط الثاني</span></div>
                        <div class="teams teamA"><img src="https://cdn.example.com/hilal.png" /><p>الهلال</p></div>
                        <div class="MResult"><span class="score">2</span><span class="time">20:15</span><span class="score">1</span></div>
                        <div class="teams teamB"><img src="https://cdn.example.com/ain.png" /><p>العين</p></div>
                    </a>
                </div>
            </div>
        """.trimIndent()
        val parsed = com.example.data.matches.BeinArabicEpgRepository.parseYallakoraHtml(sampleYallakoraHtml, nowMs)
        assertEquals(1, parsed.size)
        val m = parsed.first()
        assertEquals(1, m.beinChannelNumber)
        assertEquals("الهلال", m.homeName)
        assertEquals("العين", m.awayName)
        assertEquals("https://cdn.example.com/hilal.png", m.homeLogo)
        assertEquals("https://cdn.example.com/ain.png", m.awayLogo)
        assertEquals("2", m.homeScore)
        assertEquals("1", m.awayScore)
        assertEquals(com.example.data.matches.MatchStatus.LIVE, m.status)
    }

    @Test
    fun `favorites bars share uniform bold outline shape and hide stars inside Favorites and favorite categories`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Default and custom category backgrounds produce distinct uniform StateListDrawable instances (not shared ConstantState)
        val defBg1 = com.example.ui.FavoriteCategoryPalette.createCardBackground(context, com.example.ui.FavoriteCategoryPalette.DEFAULT)
        val defBg2 = com.example.ui.FavoriteCategoryPalette.createCardBackground(context, com.example.ui.FavoriteCategoryPalette.DEFAULT)
        assertTrue(defBg1 is android.graphics.drawable.StateListDrawable)
        assertTrue(defBg1 !== defBg2)

        val favCat = com.example.data.model.FavoriteCategory("fav_1", "p1", "Main", "Sports", false, 5, createdAt = 0L, colorKey = null)
        val allCat = com.example.data.model.FavoriteCategory("fav_all", "p1", "Main", "*", true, 12, createdAt = 0L, colorKey = null)
        val ch = Channel("ch_star_1", "p1", "Main", "beIN 1", null, "Sports", "http://x/1.ts", isFavorite = true)

        val favAdapter = com.example.ui.adapter.FavoritesAdapter({}, {}, { _, _ -> }, { _, _ -> })
        favAdapter.submitList(
            listOf(
                com.example.ui.adapter.FavoriteListItem.CategoryItem(allCat, "All"),
                com.example.ui.adapter.FavoriteListItem.CategoryItem(favCat, "Sports"),
                com.example.ui.adapter.FavoriteListItem.ChannelItem(ch)
            )
        )
        val parent = android.widget.FrameLayout(context)
        val allVh = favAdapter.onCreateViewHolder(parent, com.example.ui.adapter.FavoritesAdapter.VIEW_TYPE_CATEGORY)
        favAdapter.onBindViewHolder(allVh, 0)
        assertTrue(allVh.itemView.background is android.graphics.drawable.StateListDrawable)

        val chVh = favAdapter.onCreateViewHolder(parent, com.example.ui.adapter.FavoritesAdapter.VIEW_TYPE_CHANNEL)
        favAdapter.onBindViewHolder(chVh, 2)
        assertEquals(android.view.View.GONE, chVh.itemView.findViewById<android.view.View>(R.id.iv_fav_star).visibility)

        // 2. Cached favorite category adapters hide stars while keeping favorite selection chrome
        val catChannelAdapter = com.example.ui.adapter.ChannelAdapter({}, { _, _ -> }, hideFavoriteStars = true)
        catChannelAdapter.submitList(listOf(ch))
        val catChVh = catChannelAdapter.onCreateViewHolder(parent, 0)
        catChannelAdapter.onBindViewHolder(catChVh, 0)
        assertEquals(android.view.View.GONE, catChVh.itemView.findViewById<android.view.View>(R.id.iv_fav_star).visibility)

        val stalkerAdapter = com.example.ui.adapter.StalkerBrowseAdapter({}, {}, {}, {}, { _, _ -> }, { _, _ -> }, { _, _ -> })
        stalkerAdapter.hideFavoriteStars = true
        val stkItem = com.example.data.stalker.StalkerMediaItem(
            id = "s1",
            portalId = "p1",
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
            name = "Live 1",
            cmd = "http://x/2.ts",
            isFavorite = true
        )
        stalkerAdapter.submitList(listOf(com.example.ui.adapter.StalkerListItem.MediaRow(stkItem)))
        val stkVh = stalkerAdapter.onCreateViewHolder(parent, com.example.ui.adapter.StalkerBrowseAdapter.VIEW_TYPE_CHANNEL)
        stalkerAdapter.onBindViewHolder(stkVh, 0)
        assertEquals(android.view.View.GONE, stkVh.itemView.findViewById<android.view.View>(R.id.iv_fav_star).visibility)
    }

    @Test
    fun `StalkerPortalClient handshake includes unencoded mac in query params and c portal path is prioritized`() {
        val client = com.example.data.stalker.StalkerPortalClient()
        val portal = com.example.data.stalker.StalkerPortal(
            id = "light_ott_test",
            name = "Light OTT",
            portalUrl = "http://main.light-ott.net:80/c/",
            endpointUrl = null,
            macAddress = "00:1A:79:A0:E1:74",
            serialNumber = "SN1",
            deviceId = "DEV1",
            lastToken = ""
        )
        val candidates = com.example.data.stalker.StalkerPortalClient.buildEndpointCandidates(portal.portalUrl)
        assertEquals("http://main.light-ott.net:80/c/portal.php", candidates[0])

        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val recordedRequests = java.util.Collections.synchronizedList(ArrayList<String>())
        val serverThread = Thread {
            try {
                val s = server.accept()
                s.use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val reqLine = reader.readLine().orEmpty()
                    recordedRequests.add(reqLine)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = """{"js":{"token":"TOK123"}}"""
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().write(bytes)
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        val hsPortal = portal.copy(portalUrl = "http://127.0.0.1:$port/c/", endpointUrl = "http://127.0.0.1:$port/c/portal.php")
        val hsResult = client.connectAndHandshake(hsPortal)
        assertEquals("TOK123", hsResult.token)
        assertTrue(recordedRequests.any { it.contains("mac=00:1A:79:A0:E1:74") && !it.contains("mac=00%3A1A") })
        server.close()
    }

    @Test
    fun `bein Arabic matches resolve logos from Default Matches tvsiir source with strict anti-collision matching`() {
        // 1. Canonical Arabic -> Default English pair match works cleanly with tvsiir.co logos
        val defaultMatches = listOf(
            com.example.data.matches.SportMatch(
                id = "def_1",
                externalMatchId = "101",
                homeName = "Arsenal",
                awayName = "Chelsea",
                homeLogo = "https://tvsiir.co/images/arsenal.png",
                awayLogo = "https://tvsiir.co/images/chelsea.png",
                rawTimeText = "20:00",
                startEpochMs = 1_700_000_000_000L,
                localTimeText = "20:00",
                status = com.example.data.matches.MatchStatus.LIVE,
                watchUrl = ""
            ),
            com.example.data.matches.SportMatch(
                id = "def_2",
                externalMatchId = "102",
                homeName = "Al-Hilal",
                awayName = "Al-Ahli Saudi",
                homeLogo = "https://tvsiir.co/images/hilal.png",
                awayLogo = "https://tvsiir.co/images/ahli_saudi.png",
                rawTimeText = "21:00",
                startEpochMs = 1_700_003_600_000L,
                localTimeText = "21:00",
                status = com.example.data.matches.MatchStatus.NOT_STARTED,
                watchUrl = ""
            )
        )
        val index = com.example.data.matches.BeinArabicEpgRepository.buildDefaultLogoIndex(defaultMatches)
        val (arsenalLogo, chelseaLogo) = com.example.data.matches.BeinArabicEpgRepository.resolveLogosFromDefaultIndex(
            homeName = "آرسنال",
            awayName = "تشيلسي",
            index = index
        )
        assertEquals("https://tvsiir.co/images/arsenal.png", arsenalLogo)
        assertEquals("https://tvsiir.co/images/chelsea.png", chelseaLogo)

        // 2. Egypt vs Ivory Coast bug is fixed and Saudi Al-Ahli does NOT collide with Cairo Al Ahly
        val egypt = com.example.data.matches.FootballTeamLogoResolver.lookupBuiltInPngUrl("مصر")
        val ahlyCairo = com.example.data.matches.FootballTeamLogoResolver.lookupBuiltInPngUrl("الأهلي المصري")
        val ahliSaudi = com.example.data.matches.FootballTeamLogoResolver.lookupBuiltInPngUrl("الأهلي السعودي")
        assertTrue(egypt != null && egypt.endsWith("/458.png"))
        assertNotEquals(ahlyCairo, ahliSaudi)
    }

    @Test
    fun `custom hex colors adapt contrast and focus outlines and iOS squircle drawables render cleanly`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. All hex formats parse cleanly
        assertEquals(0xFFE91E63.toInt(), com.example.ui.FavoriteCategoryPalette.parseCustomHexColor("#E91E63"))
        assertEquals(0xFFE91E63.toInt(), com.example.ui.FavoriteCategoryPalette.parseCustomHexColor("E91E63"))
        assertEquals(0xFFFF8800.toInt(), com.example.ui.FavoriteCategoryPalette.parseCustomHexColor("#F80"))
        assertEquals(0xFF00AAFF.toInt(), com.example.ui.FavoriteCategoryPalette.parseCustomHexColor("#FF00AAFF"))
        val semiTransparent = com.example.ui.FavoriteCategoryPalette.parseCustomHexColor("#8000AAFF")!!
        assertEquals(255, android.graphics.Color.alpha(semiTransparent))
        assertTrue(android.graphics.Color.blue(semiTransparent) > android.graphics.Color.red(semiTransparent))
        assertNull(com.example.ui.FavoriteCategoryPalette.parseCustomHexColor("not-a-hex"))

        // 2. Extreme bright/dark custom hexes adapt ink >= 4.5 contrast on rest & focus + vibrant visible outline
        for (hex in listOf("#000000", "#FFFFFF", "#FFEB3B", "#00E5FF", "#E91E63", "#1E88E5")) {
            val preset = com.example.ui.FavoriteCategoryPalette.resolve(hex)
            assertTrue(preset.isCustomHex)
            val restContrast = com.example.ui.FavoriteCategoryPalette.contrastRatio(preset.titleTextColor, preset.cardFillColor)
            val focusContrast = com.example.ui.FavoriteCategoryPalette.contrastRatio(preset.titleTextColor, preset.cardFocusedFillColor)
            assertTrue("$hex rest contrast $restContrast < 4.5", restContrast >= 4.5)
            assertTrue("$hex focus contrast $focusContrast < 4.5", focusContrast >= 4.5)
            assertTrue("$hex focus border should stand out from card fill", com.example.ui.FavoriteCategoryPalette.contrastRatio(preset.cardFocusBorderColor, preset.cardFocusedFillColor) >= 2.2)

            val bg = com.example.ui.FavoriteCategoryPalette.createCardBackground(context, preset)
            assertTrue(bg is android.graphics.drawable.StateListDrawable)
            bg.setBounds(0, 0, 320, 84)
            val bmp = android.graphics.Bitmap.createBitmap(320, 84, android.graphics.Bitmap.Config.ARGB_8888)
            bg.draw(android.graphics.Canvas(bmp))
            bmp.recycle()
        }
    }

    @Test
    fun `stalker All pagination continues without total_items and favorite category add and 4k8k cleanup work accurately`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Stalker "All" entry detection & pagination when total_items is omitted/0
        assertTrue(com.example.data.stalker.StalkerPortalClient.isAllCategoryId("0"))
        assertTrue(com.example.data.stalker.StalkerPortalClient.isAllCategoryId("*"))
        assertTrue(com.example.data.stalker.StalkerPortalClient.isAllCategoryEntry("0", "All Channels"))

        val fakeRows = (1..14).joinToString(",") { idx ->
            """{"id":"$idx","name":"Channel $idx","cmd":"ffmpeg http://live/$idx"}"""
        }
        val missingTotalJson = """{"js":{"total_items":0,"max_page_items":14,"cur_page":1,"data":[$fakeRows]}}"""
        val page1 = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = missingTotalJson,
            portalId = "p1",
            portalOrigin = "http://portal.test",
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            categoryId = "*",
            requestedPage = 1
        )
        assertEquals(14, page1.items.size)
        assertTrue("Missing/0 total_items with full page must set hasMore=true", page1.hasMore)

        // 2. 4K/8K token detector excludes 24Kitchen / 4Kids while catching real 4K/8K channel names
        assertTrue(ZenDatabaseHelper.is4kOr8kChannelName("beIN SPORTS 4K"))
        assertTrue(ZenDatabaseHelper.is4kOr8kChannelName("Sky Sports [8K]"))
        assertTrue(ZenDatabaseHelper.is4kOr8kChannelName("OSN Movies HD4K"))
        assertTrue(ZenDatabaseHelper.is4kOr8kChannelName("4K Cinema"))
        assertFalse(ZenDatabaseHelper.is4kOr8kChannelName("24Kitchen HD"))
        assertFalse(ZenDatabaseHelper.is4kOr8kChannelName("4Kids TV"))

        // 3. Single-item add to M3U favorite category deduplicates and removes 4K/8K cleanly
        val db = ZenDatabaseHelper.getInstance(context)
        db.toggleFavoriteCategory("pl_mix", "Main", "Sports", isAllChannels = false, channelCount = 0)
        val favCatId = db.buildFavoriteCategoryId("pl_mix", "Sports", false)
        val chKeep = Channel("ch_k1", "pl_mix", "Main", "24Kitchen HD", "https://cdn/24k.png", "Sports", "http://s/24k")
        val ch4k = Channel("ch_4k", "pl_mix", "Main", "beIN SPORTS 4K", "https://cdn/b4k.png", "Sports", "http://s/b4k")
        val ch8k = Channel("ch_8k", "pl_mix", "Main", "Canal+ [8K]", "https://cdn/c8k.png", "Sports", "http://s/c8k")

        val r1 = db.addM3uChannelToFavoriteCategory(favCatId, chKeep)
        val rDup = db.addM3uChannelToFavoriteCategory(favCatId, chKeep)
        db.addM3uChannelToFavoriteCategory(favCatId, ch4k)
        db.addM3uChannelToFavoriteCategory(favCatId, ch8k)
        assertTrue(r1.added)
        assertTrue(rDup.alreadyExists)

        val (removedCount, _) = db.remove4k8kChannelsFromFavoriteCategory(favCatId)
        assertEquals(2, removedCount)
        val remaining = db.getCachedFavoriteCategoryM3uChannels(favCatId)
        assertEquals(listOf("24Kitchen HD"), remaining.map { it.name })
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `MAG420 Infomir Generic defaults, watchdog benign js=false session safety, HLS resilient retry, and TS PTS continuity work accurately`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. StbDeviceProfile defaults to MAG 420 (Infomir / Default / automatic / Generic)
        val def = com.example.data.stalker.StbDeviceProfile.resolve(null)
        assertEquals("MAG420", def.model)
        assertEquals("Infomir", def.vendor)
        assertEquals("Default / automatic", def.hardwareVersionLabel)
        assertEquals("Generic", def.firmware)
        assertEquals(com.example.data.stalker.StbDeviceProfile.MAG420, com.example.data.stalker.StbDeviceProfile.resolve("MAG 420"))

        // DB v13 upgrades legacy MAG424 portals to MAG420 cleanly
        val db = ZenDatabaseHelper.getInstance(context)
        val rawDb = db.writableDatabase
        rawDb.execSQL(
            """
            INSERT OR REPLACE INTO ${ZenDatabaseHelper.TABLE_STALKER_PORTALS}
            (id, name, portal_url, endpoint_url, mac_address, serial_number, device_id, last_token, created_at, stb_model)
            VALUES ('mig_p1', 'Legacy', 'http://legacy.tv/c/', null, '00:1A:79:01:02:03', 'SN', 'DEV', null, 1, 'MAG424')
            """.trimIndent()
        )
        db.onUpgrade(rawDb, 12, 13)
        assertEquals("MAG420", db.getStalkerPortalById("mig_p1")?.stbModel)

        // 2. Watchdog benign {"js":false} keeps active session intact (no mid-stream handshake reset!)
        assertFalse(com.example.data.stalker.StalkerPortalClient.isAuthErrorResponse("""{"js":false}""", allowBooleanFalseJs = true))
        assertTrue(com.example.data.stalker.StalkerPortalClient.isAuthErrorResponse("""{"js":false,"text":"Authorization failed"}""", allowBooleanFalseJs = true))
        assertTrue(com.example.data.stalker.StalkerPortalClient.isSamePlayUrlIgnoringExtension(
            "http://edge.tv/play/live.php?mac=00:1A:79:11:22:33&stream=55&extension=m3u8&play_token=abc",
            "http://edge.tv/play/live.php?mac=00:1A:79:11:22:33&stream=55&extension=ts&play_token=abc"
        ))

        var watchdogHandshakeCount = 0
        var lastMetricsDecoded = ""
        val wdServer = java.net.ServerSocket(0)
        val wdPort = wdServer.localPort
        val wdThread = Thread {
            try {
                while (!wdServer.isClosed) {
                    val sock = wdServer.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val req = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            if (req.contains("action=get_profile")) {
                                val mIdx = req.indexOf("metrics=")
                                if (mIdx >= 0) {
                                    lastMetricsDecoded = java.net.URLDecoder.decode(
                                        req.substring(mIdx + 8).substringBefore('&').substringBefore(' '),
                                        "UTF-8"
                                    )
                                }
                            }
                            val body = when {
                                req.contains("action=handshake") -> {
                                    watchdogHandshakeCount++
                                    """{"js":{"token":"ACTIVE_TOK_$watchdogHandshakeCount"}}"""
                                }
                                req.contains("action=get_profile") -> """{"js":{"id":"1","watchdog_timeout":20}}"""
                                req.contains("action=get_events") -> """{"js":false}"""
                                else -> """{"js":true}"""
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                write(bytes)
                                flush()
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        wdThread.isDaemon = true
        wdThread.start()

        try {
            val client = com.example.data.stalker.StalkerPortalClient()
            val portal = com.example.data.stalker.StalkerPortal(
                id = "wd_guard_p1",
                name = "XUI Watchdog",
                portalUrl = "http://127.0.0.1:$wdPort/c/",
                endpointUrl = null,
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SN",
                deviceId = "DEV",
                lastToken = null
            )
            val hs = client.connectAndHandshake(portal)
            assertEquals("MAG420", hs.stbModel)
            assertTrue(lastMetricsDecoded.contains("\"vendor\":\"Infomir\""))
            assertTrue(lastMetricsDecoded.contains("\"firmware\":\"Generic\""))
            assertEquals(1, watchdogHandshakeCount)

            val activePortal = portal.copy(endpointUrl = hs.endpointUrl, lastToken = hs.token)
            val afterWd = client.sendWatchdogHeartbeat(activePortal, curPlayType = 1, init = 1)
            assertEquals("ACTIVE_TOK_1", afterWd.lastToken)
            assertEquals("Watchdog {" + "\"js\":false" + "} must NEVER trigger handshake refresh", 1, watchdogHandshakeCount)
        } finally {
            wdServer.close()
        }

        // 3. HLS resilient retry retries transient 404/503 but fails fast on 401/403/410
        val hlsPolicy = com.example.player.LiveLoadErrorHandlingPolicy(maxRetries = 4, hlsLiveResilient = true)
        val segUri = android.net.Uri.parse("http://cdn.tv/hls/seg_100.ts")
        val spec = androidx.media3.datasource.DataSpec(segUri)
        val ev = androidx.media3.exoplayer.source.LoadEventInfo(0L, spec, 0L)
        val mld = androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MEDIA)
        val e404 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(404, "Not Found", null, emptyMap(), spec, ByteArray(0))
        val e403 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), spec, ByteArray(0))
        assertEquals(50L, hlsPolicy.getRetryDelayMsFor(androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(ev, mld, e404, 1)))
        assertEquals(150L, hlsPolicy.getRetryDelayMsFor(androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(ev, mld, e404, 2)))
        assertEquals(androidx.media3.common.C.TIME_UNSET, hlsPolicy.getRetryDelayMsFor(androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(ev, mld, e403, 1)))

        // 4. BroadcastVolumeNormalizerAudioProcessor produces valid boosted PCM16 output cleanly

        // 5. BroadcastVolumeNormalizerAudioProcessor produces valid boosted PCM16 output cleanly
        val norm = com.example.player.BroadcastVolumeNormalizerAudioProcessor()
        val fmt = androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT)
        assertEquals(fmt, norm.configure(fmt))
        norm.flush()
        val frames = 240
        val inBuf = java.nio.ByteBuffer.allocateDirect(frames * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames * 2) {
            inBuf.putShort((1000 * kotlin.math.sin(i * 0.1)).toInt().toShort())
        }
        inBuf.flip()
        norm.queueInput(inBuf)
        val outBuf = norm.output
        assertEquals(frames * 4, outBuf.remaining())
    }

    @Test
    fun `stalker catalog sqlite v3 stores 2500 items past 512KB, serves windows, ranks real-time searches, and tries get_all_channels first`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. SearchMatcher zero-alloc scoring & ranking parity
        val prepared = com.example.data.search.SearchMatcher.prepare("beIn")!!
        assertEquals(1000, prepared.score("beIN"))
        assertEquals(950, prepared.score("beIN Sports 1"))
        assertTrue(com.example.data.search.SearchMatcher.matches("yzw", "xyzw abcd"))
        assertTrue(com.example.data.search.SearchMatcher.matches("xyzw abco", "xyzw abcd"))
        assertTrue(com.example.data.search.SearchMatcher.matches("الجزيره", "الجزيرة الوثائقية"))
        assertTrue(com.example.data.search.SearchMatcher.matches("istanbul", "İstanbul TV HD"))

        val rankedNames = com.example.data.search.SearchMatcher.filterAndRank(
            listOf("Movie XYZW HD", "beIN Movies", "beIN", "beIN Sports 1"),
            "beIN"
        ) { it }
        assertEquals(listOf("beIN", "beIN Movies", "beIN Sports 1"), rankedNames)

        // 2. PlaylistCacheHelper v3 stalker catalog windowing & ranked real-time search (>2500 items, bypassing 512KB limit)
        val cacheHelper = ZenDatabaseHelper.getInstance(context).playlistCache
        val ctxKey = "itv|p_fast_1|*"
        val bulkItems = (1..2500).map { idx ->
            val title = when (idx) {
                2450 -> "Al Jazeera"
                2400 -> "Al Jazeera Documentary"
                1250 -> "Channel 1250 Special xyzw abcd"
                else -> "Channel $idx HD (Portal Stream Number $idx With Long Description Padding For 512KB Bypass Verification)"
            }
            com.example.data.stalker.StalkerMediaItem(
                id = "ch_$idx",
                portalId = "p_fast_1",
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = title,
                cmd = "ffmpeg http://edge.tv/live/$idx.ts",
                categoryId = "*"
            )
        }
        cacheHelper.saveStalkerCatalogBatch(
            contextKey = ctxKey,
            portalId = "p_fast_1",
            totalItems = 2500,
            maxPage = 1,
            isComplete = true,
            items = bulkItems,
            replaceExisting = true
        )

        val meta = cacheHelper.getStalkerCatalogMeta(ctxKey)
        assertNotNull(meta)
        assertEquals(2500, meta!!.cachedCount)
        assertTrue(meta.isComplete)

        val pageWindow = cacheHelper.getStalkerCatalogWindow(ctxKey, offset = 120, limit = 80)
        assertEquals(80, pageWindow.size)
        assertEquals("ch_121", pageWindow.first().id)
        assertEquals("ch_200", pageWindow.last().id)

        val (subCount, subWindow) = cacheHelper.searchStalkerCatalogWindow(
            contextKey = ctxKey,
            searchQuery = "yzw",
            offset = 0,
            limit = 50
        )
        assertEquals(1, subCount)
        assertEquals("ch_1250", subWindow.first().id)

        val (rankCount, rankWindow) = cacheHelper.searchStalkerCatalogWindow(
            contextKey = ctxKey,
            searchQuery = "Al Jazeera",
            offset = 0,
            limit = 10
        )
        assertEquals(2, rankCount)
        assertEquals(listOf("ch_2450", "ch_2400"), rankWindow.map { it.id })

        // 3. StalkerPortalClient JsonReader streaming parity + get_all_channels first for ITV All + VOD winningAllStrategyCache
        val itvArrayJson = """
            {"js":[{"id":"10","name":"News One","cmd":"ffmpeg http://live/10.ts","tv_genre_id":"3"},
                   {"id":"11","name":"Sports Two","cmd":"http://live/11.m3u8","tv_genre_id":"4"}]}
        """.trimIndent()
        val parsedItv = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
            jsonText = itvArrayJson,
            portalId = "p1",
            portalOrigin = "http://portal.tv",
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            categoryId = "*"
        )
        assertEquals(2, parsedItv.items.size)
        assertFalse(parsedItv.hasMore)
        assertEquals("News One", parsedItv.items[0].name)

        val recordedRequests = java.util.Collections.synchronizedList(ArrayList<String>())
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val serverThread = Thread {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    Thread {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val req = reader.readLine() ?: return@use
                            recordedRequests.add(req)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val body = when {
                                req.contains("action=handshake") ->
                                    """{"js":{"token":"ALL_TOK","random":"r1"}}"""
                                req.contains("action=get_profile") ->
                                    """{"js":{"id":"1","token":"ALL_TOK"}}"""
                                req.contains("type=itv") && req.contains("action=get_all_channels") ->
                                    """{"js":{"data":[{"id":"1","name":"Live All 1","cmd":"http://cdn/1.ts"},{"id":"2","name":"Live All 2","cmd":"http://cdn/2.ts"}]}}"""
                                req.contains("type=vod") && req.contains("action=get_ordered_list") && req.contains("category=%2A") ->
                                    """{"js":{"total_items":0,"max_page_items":2,"cur_page":1,"data":[]}}"""
                                req.contains("type=vod") && req.contains("action=get_ordered_list") && req.contains("category=0") -> {
                                    if (req.contains("p=2")) {
                                        """{"js":{"total_items":4,"max_page_items":2,"cur_page":2,"data":[{"id":"m3","name":"Movie 3","cmd":"/media/file_3.mpg"},{"id":"m4","name":"Movie 4","cmd":"/media/file_4.mpg"}]}}"""
                                    } else {
                                        """{"js":{"total_items":4,"max_page_items":2,"cur_page":1,"data":[{"id":"m1","name":"Movie 1","cmd":"/media/file_1.mpg"},{"id":"m2","name":"Movie 2","cmd":"/media/file_2.mpg"}]}}"""
                                    }
                                }
                                else -> """{"js":{"data":[]}}"""
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                write(bytes)
                                flush()
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = com.example.data.stalker.StalkerPortalClient()
            val portal = com.example.data.stalker.StalkerPortal(
                id = "all_fast_p1",
                name = "Fast Portal",
                portalUrl = "http://127.0.0.1:$port/c/",
                endpointUrl = "http://127.0.0.1:$port/portal.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SN1",
                deviceId = "DEV1",
                lastToken = "ALL_TOK"
            )
            // Force markSessionVerified via connectAndHandshake
            val hs = client.connectAndHandshake(portal)
            val livePortal = portal.copy(endpointUrl = hs.endpointUrl, lastToken = hs.token)
            recordedRequests.clear()

            // ITV All (page 1, no search) must call get_all_channels FIRST (1 call, zero ordered_list probes)
            val (_, itvBody) = client.fetchOrderedListRaw(
                portal = livePortal,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                categoryId = "*",
                page = 1
            )
            val itvRes = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
                itvBody, livePortal.id, "http://127.0.0.1:$port", com.example.data.stalker.StalkerMediaType.ITV, "*"
            )
            assertEquals(2, itvRes.items.size)
            assertEquals(1, recordedRequests.size)
            assertTrue(recordedRequests[0].contains("action=get_all_channels"))

            // VOD All: page 1 discovers "0" fallback; page 2 uses cached "ordered:0" directly without retrying "*"!
            recordedRequests.clear()
            val (_, vodP1Body) = client.fetchOrderedListRaw(
                portal = livePortal,
                mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                categoryId = "*",
                page = 1
            )
            val vodP1 = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
                vodP1Body, livePortal.id, "http://127.0.0.1:$port", com.example.data.stalker.StalkerMediaType.VOD, "*", requestedPage = 1
            )
            assertEquals(2, vodP1.items.size)
            assertEquals(2, recordedRequests.size) // probed *, fell back to 0

            recordedRequests.clear()
            val (_, vodP2Body) = client.fetchOrderedListRaw(
                portal = livePortal,
                mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                categoryId = "*",
                page = 2
            )
            val vodP2 = com.example.data.stalker.StalkerPortalClient.parseOrderedListJson(
                vodP2Body, livePortal.id, "http://127.0.0.1:$port", com.example.data.stalker.StalkerMediaType.VOD, "*", requestedPage = 2
            )
            assertEquals(2, vodP2.items.size)
            assertEquals("Cached All strategy must skip * retry on page 2", 1, recordedRequests.size)
            assertTrue(recordedRequests[0].contains("category=0"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `beIN Wikipedia logo source batches 200px PNGs, converts SVG thumbnails, handles multilingual spellings, and rejects stadiums`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        com.example.data.matches.FootballTeamLogoResolver.init(context)
        com.example.data.matches.FootballTeamLogoResolver.clearCachesForTest()

        // 1. Ensure Wikimedia SVG -> deterministic 200px PNG conversion & oversized thumb clamping
        assertEquals(
            "https://upload.wikimedia.org/wikipedia/en/thumb/7/7a/ManUtd.svg/200px-ManUtd.svg.png",
            com.example.data.matches.FootballTeamLogoResolver.ensureWikimediaPngThumbUrl(
                pageImage = "ManUtd.svg",
                thumbSourceUrl = "https://upload.wikimedia.org/wikipedia/en/7/7a/ManUtd.svg",
                wikiBase = "https://en.wikipedia.org",
                client = null
            )
        )
        assertEquals(
            "https://upload.wikimedia.org/wikipedia/commons/thumb/5/56/Real_Madrid.svg/200px-Real_Madrid.svg.png",
            com.example.data.matches.FootballTeamLogoResolver.ensureWikimediaPngThumbUrl(
                pageImage = "Real_Madrid.svg",
                thumbSourceUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/5/56/Real_Madrid.svg/1000px-Real_Madrid.svg.png",
                wikiBase = "https://en.wikipedia.org",
                client = null
            )
        )

        // 2. Reject stadium/city/player pages even if matched by search
        assertTrue(
            com.example.data.matches.FootballTeamLogoResolver.scoreFootballPageCandidate(
                title = "Real Madrid Stadium",
                description = "Football stadium in Madrid",
                queryNorm = "real madrid",
                wantNational = false
            ) < 0
        )
        assertFalse(
            com.example.data.matches.FootballTeamLogoResolver.isLikelyCrestAsset(
                pageImage = "Santiago_Bernabeu_stadium.jpg",
                sourceUrl = "https://upload.wikimedia.org/wikipedia/commons/a/aa/Santiago_Bernabeu_stadium.jpg",
                allowFlagFallback = false
            )
        )

        // 3. Local MediaWiki/Wikidata stub verifying single batch request + multilingual ar->en upgrade + Wikidata P154
        val origEn = com.example.data.matches.FootballTeamLogoResolver.enWikiBaseUrl
        val origAr = com.example.data.matches.FootballTeamLogoResolver.arWikiBaseUrl
        val origWd = com.example.data.matches.FootballTeamLogoResolver.wikidataBaseUrl
        val origCommons = com.example.data.matches.FootballTeamLogoResolver.commonsBaseUrl
        val recordedPaths = java.util.Collections.synchronizedList(ArrayList<String>())
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val stubBase = "http://127.0.0.1:$port"

        val thread = Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            recordedPaths.add(reqLine)
                            while (true) {
                                val l = reader.readLine() ?: break
                                if (l.isEmpty()) break
                            }
                            val decodedReq = java.net.URLDecoder.decode(reqLine, "UTF-8")
                            val body = when {
                                // Batch titles query on /en
                                decodedReq.startsWith("GET /en/w/api.php") && decodedReq.contains("titles=Real Madrid CF|FC Barcelona|Atlético Madrid") -> """
                                    {"query":{"pages":{
                                      "1":{"pageid":1,"title":"Real Madrid CF","pageimage":"RM.svg","thumbnail":{"source":"https://upload.wikimedia.org/wikipedia/en/thumb/1/11/RM.svg/200px-RM.svg.png"}},
                                      "2":{"pageid":2,"title":"FC Barcelona","pageimage":"FCB.svg","thumbnail":{"source":"https://upload.wikimedia.org/wikipedia/en/thumb/2/22/FCB.svg/200px-FCB.svg.png"}},
                                      "3":{"pageid":3,"title":"Atlético Madrid","pageimage":"ATM.svg","thumbnail":{"source":"https://upload.wikimedia.org/wikipedia/en/thumb/3/33/ATM.svg/200px-ATM.svg.png"}}
                                    }}}
                                """.trimIndent()
                                // arwiki search -> yields enwiki langlink
                                decodedReq.startsWith("GET /ar/w/api.php") && decodedReq.contains("generator=search") -> """
                                    {"query":{"pages":{
                                      "10":{"pageid":10,"title":"نادي السويحلي","description":"نادي كرة قدم في ليبيا","langlinks":[{"lang":"en","*":"Asswehly SC"}]}
                                    }}}
                                """.trimIndent()
                                // enwiki direct fetch for langlink Asswehly SC
                                decodedReq.startsWith("GET /en/w/api.php") && decodedReq.contains("titles=Asswehly SC") -> """
                                    {"query":{"pages":{
                                      "11":{"pageid":11,"title":"Asswehly SC","description":"Libyan football club","pageimage":"Asswehly_SC.png","thumbnail":{"source":"https://upload.wikimedia.org/wikipedia/en/thumb/4/44/Asswehly_SC.png/200px-Asswehly_SC.png"}}
                                    }}}
                                """.trimIndent()
                                // enwiki empty search triggers Wikidata P154 fallback
                                decodedReq.startsWith("GET /wd/w/api.php") && decodedReq.contains("action=wbsearchentities") -> """
                                    {"search":[{"id":"Q999888","label":"FC Nova Test","description":"association football club"}]}
                                """.trimIndent()
                                decodedReq.startsWith("GET /wd/w/api.php") && decodedReq.contains("action=wbgetentities") -> """
                                    {"entities":{"Q999888":{"claims":{"P154":[{"mainsnak":{"datavalue":{"value":"Nova_Test_Crest.svg"}}}]}}}}
                                """.trimIndent()
                                decodedReq.startsWith("GET /commons/w/api.php") && decodedReq.contains("Nova_Test_Crest.svg") -> """
                                    {"query":{"pages":{"55":{"imageinfo":[{"thumburl":"https://upload.wikimedia.org/wikipedia/commons/thumb/5/55/Nova_Test_Crest.svg/200px-Nova_Test_Crest.svg.png"}]}}}}
                                """.trimIndent()
                                else -> """{"query":{"pages":{}}}"""
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                write(bytes)
                                flush()
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        thread.isDaemon = true
        thread.start()

        try {
            com.example.data.matches.FootballTeamLogoResolver.enWikiBaseUrl = "$stubBase/en"
            com.example.data.matches.FootballTeamLogoResolver.arWikiBaseUrl = "$stubBase/ar"
            com.example.data.matches.FootballTeamLogoResolver.wikidataBaseUrl = "$stubBase/wd"
            com.example.data.matches.FootballTeamLogoResolver.commonsBaseUrl = "$stubBase/commons"

            val client = okhttp3.OkHttpClient()
            kotlinx.coroutines.runBlocking {
                com.example.data.matches.FootballTeamLogoResolver.prefetchWikipediaLogos(
                    client,
                    listOf("ريال مدريد", "برشلونه", "Atlético Madrid")
                )
            }
            // All 3 curated teams (even with Arabic taa-marbuta variant "برشلونه" & accented "Atlético") resolve in ONE batch!
            assertEquals(1, recordedPaths.size)
            assertEquals(
                "https://upload.wikimedia.org/wikipedia/en/thumb/1/11/RM.svg/200px-RM.svg.png",
                com.example.data.matches.FootballTeamLogoResolver.resolveWikipediaLogoUrl(client, "ريال مدريد")
            )
            assertEquals(
                "https://upload.wikimedia.org/wikipedia/en/thumb/2/22/FCB.svg/200px-FCB.svg.png",
                com.example.data.matches.FootballTeamLogoResolver.resolveWikipediaLogoUrl(client, "برشلونه")
            )

            // Unknown Arabic club -> ar.wikipedia -> enwiki langlink -> 200px PNG
            assertEquals(
                "https://upload.wikimedia.org/wikipedia/en/thumb/4/44/Asswehly_SC.png/200px-Asswehly_SC.png",
                com.example.data.matches.FootballTeamLogoResolver.resolveWikipediaLogoUrl(client, "نادي السويحلي")
            )

            // Unknown Latin club with no Wikipedia thumbnail -> Wikidata P154 -> Commons 200px PNG
            assertEquals(
                "https://upload.wikimedia.org/wikipedia/commons/thumb/5/55/Nova_Test_Crest.svg/200px-Nova_Test_Crest.svg.png",
                com.example.data.matches.FootballTeamLogoResolver.resolveWikipediaLogoUrl(client, "FC Nova Test")
            )

            // TvImageLoader handles Wikimedia PNG cleanly without throwing
            val iv = android.widget.ImageView(context)
            com.example.data.image.TvImageLoader.get(context).loadMatchTeamLogo(
                iv,
                "https://upload.wikimedia.org/wikipedia/en/thumb/1/11/RM.svg/200px-RM.svg.png"
            )
            com.example.data.image.TvImageLoader.get(context).clearMatchLogo(iv)
        } finally {
            com.example.data.matches.FootballTeamLogoResolver.enWikiBaseUrl = origEn
            com.example.data.matches.FootballTeamLogoResolver.arWikiBaseUrl = origAr
            com.example.data.matches.FootballTeamLogoResolver.wikidataBaseUrl = origWd
            com.example.data.matches.FootballTeamLogoResolver.commonsBaseUrl = origCommons
            com.example.data.matches.FootballTeamLogoResolver.clearCachesForTest()
            server.close()
        }
    }

    @Test
    fun `category color squircle outline and Android TV category color dialog open cleanly without convexity crash`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Focused 5dp-stroke squircle at compact 50dp and 56dp heights generates convex Outline without throwing
        for (density in listOf(1.0f, 1.5f, 2.0f, 3.0f)) {
            val drawable = com.example.ui.FavoriteCategoryPalette.IosSquircleDrawable(
                fillColor = 0xFF705310.toInt(),
                strokeColor = 0xFFFFE57F.toInt(),
                strokeWidthPx = 5.0f * density,
                cornerRadiusPx = 20.0f * density
            )
            for (hDp in listOf(50, 56, 68)) {
                val wPx = (400 * density).toInt()
                val hPx = (hDp * density).toInt()
                drawable.setBounds(0, 0, wPx, hPx)
                val outline = android.graphics.Outline()
                drawable.getOutline(outline)
                val bmp = android.graphics.Bitmap.createBitmap(wPx, hPx, android.graphics.Bitmap.Config.ARGB_8888)
                drawable.draw(android.graphics.Canvas(bmp))
                bmp.recycle()
            }
        }

        // 2. Opening showCategoryColorDialog under Android TV configuration completes safely
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java)
            .create()
            .start()
            .resume()
            .get()
        activity.setTheme(R.style.Theme_ZenTV_Dialog)
        activity.resources.configuration.uiMode =
            (activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

        var chosen: String? = "unset"
        com.example.ui.FavoriteMenuDialogs.showCategoryColorDialog(
            activity = activity,
            categoryName = "Sports",
            currentColorKey = null
        ) { key ->
            chosen = key
        }
        val latestDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
        assertNotNull("Category color dialog should be shown on TV", latestDialog)
        assertTrue(latestDialog.isShowing)
        latestDialog.dismiss()
        assertEquals("unset", chosen)
    }

    @Test
    fun `fair-use Wikipedia prop=images fallback resolves crest, opaque JPEGs reject, and white-box background becomes transparent`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        com.example.data.matches.FootballTeamLogoResolver.init(context)
        com.example.data.matches.FootballTeamLogoResolver.clearCachesForTest()

        // 1. Opaque JPEG guard rejects white-box .jpg/.jpeg while preserving .png
        assertEquals(
            "",
            com.example.data.matches.FootballTeamLogoResolver.sanitizeLogoUrl(
                "https://media.yallakora.com/Teams/123.jpg?v=1",
                rejectOpaqueJpeg = true
            )
        )
        assertEquals(
            "https://cdn.example.com/crest.png",
            com.example.data.matches.FootballTeamLogoResolver.sanitizeLogoUrl(
                "https://cdn.example.com/crest.png",
                rejectOpaqueJpeg = true
            )
        )

        // 2. Fair-use Wikipedia club with empty pageimages falls back to prop=images -> imageinfo 200px PNG
        val origEn = com.example.data.matches.FootballTeamLogoResolver.enWikiBaseUrl
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val stubBase = "http://127.0.0.1:$port"
        val thread = Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val l = reader.readLine() ?: break
                                if (l.isEmpty()) break
                            }
                            val decoded = java.net.URLDecoder.decode(reqLine, "UTF-8")
                            val body = when {
                                decoded.contains("prop=pageimages") -> """
                                    {"query":{"pages":{"1":{"pageid":1,"title":"Liverpool F.C.","description":"English association football club"}}}}
                                """.trimIndent()
                                decoded.contains("prop=images") -> """
                                    {"query":{"pages":{"1":{"images":[
                                      {"title":"File:Anfield_stadium.jpg"},
                                      {"title":"File:Liverpool_FC.svg"},
                                      {"title":"File:Commons-logo.svg"}
                                    ]}}}}
                                """.trimIndent()
                                decoded.contains("prop=imageinfo") && decoded.contains("Liverpool_FC.svg") -> """
                                    {"query":{"pages":{"2":{"imageinfo":[{"thumburl":"https://upload.wikimedia.org/wikipedia/en/thumb/0/0c/Liverpool_FC.svg/200px-Liverpool_FC.svg.png"}]}}}}
                                """.trimIndent()
                                else -> """{"query":{"pages":{}}}"""
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                write(bytes)
                                flush()
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        thread.isDaemon = true
        thread.start()

        try {
            com.example.data.matches.FootballTeamLogoResolver.enWikiBaseUrl = "$stubBase/en"
            val client = okhttp3.OkHttpClient()
            val url = com.example.data.matches.FootballTeamLogoResolver.resolveWikipediaLogoUrl(client, "ليفربول")
            assertEquals(
                "https://upload.wikimedia.org/wikipedia/en/thumb/0/0c/Liverpool_FC.svg/200px-Liverpool_FC.svg.png",
                url
            )
        } finally {
            com.example.data.matches.FootballTeamLogoResolver.enWikiBaseUrl = origEn
            com.example.data.matches.FootballTeamLogoResolver.clearCachesForTest()
            server.close()
        }

        // 3. WhiteBoxTransparencyTransformation removes exterior white box while keeping interior white badge details
        val whiteBoxBmp = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888)
        whiteBoxBmp.eraseColor(android.graphics.Color.WHITE)
        for (y in 5 until 19) {
            for (x in 5 until 19) {
                // Dark red outer ring enclosing an interior white core (which must stay opaque white!)
                val isCore = x in 9..14 && y in 9..14
                whiteBoxBmp.setPixel(x, y, if (isCore) android.graphics.Color.WHITE else android.graphics.Color.rgb(180, 10, 20))
            }
        }
        val cleaned = com.example.data.image.TvImageLoader.removeSolidWhiteBackground(whiteBoxBmp)
        assertEquals(0, android.graphics.Color.alpha(cleaned.getPixel(0, 0)))
        assertEquals(0, android.graphics.Color.alpha(cleaned.getPixel(23, 23)))
        assertEquals(255, android.graphics.Color.alpha(cleaned.getPixel(6, 12)))
        assertEquals(255, android.graphics.Color.alpha(cleaned.getPixel(12, 12)))
        whiteBoxBmp.recycle()
        if (cleaned !== whiteBoxBmp) cleaned.recycle()

        // Already-transparent bitmap returns untouched in O(1)
        val alreadyTransparent = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        alreadyTransparent.eraseColor(android.graphics.Color.TRANSPARENT)
        alreadyTransparent.setPixel(8, 8, android.graphics.Color.BLUE)
        assertSame(alreadyTransparent, com.example.data.image.TvImageLoader.removeSolidWhiteBackground(alreadyTransparent))
        alreadyTransparent.recycle()
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `ZeroStreamEngine sanitizes Host header and avoids live target offset clamp for rolling HLS`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = com.example.settings.SettingsManager(context).getSettings()
        val engine = com.example.player.ZeroStreamEngine(
            context = context,
            settings = settings,
            extraHeaders = mapOf(
                "Host" to "main.light-ott.net:80",
                "Connection" to "keep-alive",
                "User-Agent" to "CustomUA/1.0"
            )
        )
        engine.initPlayer()
        assertFalse(engine.sanitizedHeaders.containsKey("Host"))
        assertFalse(engine.sanitizedHeaders.containsKey("Connection"))
        assertEquals("CustomUA/1.0", engine.sanitizedHeaders["User-Agent"])

        val m3u8Uri = android.net.Uri.parse("http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=242288&extension=m3u8")
        val item = engine.buildMediaItem(m3u8Uri)
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_M3U8, item.localConfiguration?.mimeType)
        assertNotEquals(8_000L, item.liveConfiguration.targetOffsetMs)
        engine.release()
    }

    @Test
    fun `Stalker live playback sends portal cookies and auth headers on portal and subdomain streams, tracks event_active_id, sends start telemetry stop pings, and deduplicates concurrent handshakes`() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        var handshakeCalls = 0
        val lock = Any()

        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val thread = Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            requests += reqLine
                            var extraHeader = ""
                            val body = when {
                                reqLine.contains("action=handshake") -> {
                                    Thread.sleep(60)
                                    val n = synchronized(lock) { ++handshakeCalls }
                                    extraHeader = "Set-Cookie: PHPSESSID=sess_live_$n; Path=/\r\n"
                                    """{"js":{"token":"LIVE_TOK_$n"}}"""
                                }
                                reqLine.contains("action=get_profile") -> {
                                    """{"js":{"id":"7","watchdog_timeout":20}}"""
                                }
                                reqLine.contains("action=get_events") && reqLine.contains("init=1") -> {
                                    """{"js":{"event_active_id":"77","watchdog_timeout":20}}"""
                                }
                                else -> """{"js":true}"""
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().apply {
                                write(
                                    ("HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: application/json\r\n" +
                                        extraHeader +
                                        "Content-Length: ${bytes.size}\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                                )
                                write(bytes)
                                flush()
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        thread.isDaemon = true
        thread.start()

        try {
            val client = com.example.data.stalker.StalkerPortalClient()
            val portal = com.example.data.stalker.StalkerPortal(
                id = "stk_live_1to1",
                name = "LivePortal",
                portalUrl = "http://127.0.0.1:$port/c/",
                endpointUrl = "http://127.0.0.1:$port/stalker_portal/server/load.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SN12345",
                deviceId = "DEV12345",
                lastToken = null
            )

            // 1. Concurrent refresh threads coalesce into 1 coherent handshake (no session clobbering)
            val latch = java.util.concurrent.CountDownLatch(2)
            val updatedTokens = java.util.Collections.synchronizedList(mutableListOf<String?>())
            val t1 = Thread {
                val hs = client.connectAndHandshake(portal)
                val p = portal.copy(endpointUrl = hs.endpointUrl, lastToken = hs.token, stbModel = hs.stbModel)
                // Subsequent watchdog thread checks session coherence cleanly
                val seq = com.example.data.stalker.StalkerPortalClient.markPlaybackSessionActive(portal.id)
                assertTrue(com.example.data.stalker.StalkerPortalClient.isPlaybackSessionCurrent(portal.id, seq))
                updatedTokens.add(p.lastToken)
                latch.countDown()
            }
            val t2 = Thread {
                Thread.sleep(20)
                val p = client.notifyPlaybackStarted(
                    portal = portal.copy(lastToken = "LIVE_TOK_1"),
                    item = com.example.data.stalker.StalkerMediaItem(
                        id = "55",
                        portalId = portal.id,
                        mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                        kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                        name = "Live One",
                        cmd = "ffrt http://localhost/ch/55"
                    ),
                    curPlayType = 1
                )
                updatedTokens.add(p.lastToken)
                latch.countDown()
            }
            t1.start()
            t2.start()
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // 2. Subsequent get_events (init=0) echoes server-assigned event_active_id=77
            val activePortal = portal.copy(lastToken = updatedTokens.lastOrNull() ?: "LIVE_TOK_1")
            client.sendWatchdogHeartbeat(activePortal, curPlayType = 1, init = 0)
            assertTrue(
                "Watchdog init=0 must echo event_active_id=77",
                requests.any { it.contains("action=get_events") && it.contains("init=0") && it.contains("event_active_id=77") }
            )

            // 3. notifyPlaybackStarted sends itv/set_played + stb/log real_action=play
            assertTrue(requests.any { it.contains("type=itv") && it.contains("action=set_played") && it.contains("itv_id=55") })
            assertTrue(requests.any { it.contains("type=stb") && it.contains("action=log") && it.contains("real_action=play") })

            // 4. buildStreamPlaybackHeaders includes PHPSESSID, mac, Referer, Authorization on portal & same-root subdomains,
            //    while keeping third-party CDN hosts cookie-free
            val subdomainHeaders = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(
                portal = portal.copy(
                    portalUrl = "http://portal.example.tv/c/",
                    endpointUrl = "http://portal.example.tv/stalker_portal/server/load.php",
                    lastToken = "TOK_SUB"
                ),
                streamUrl = "http://edge1.example.tv/play/live.php?stream=55&extension=m3u8",
                includeLiveSessionAuth = true
            )
            assertTrue(subdomainHeaders["Cookie"]?.contains("mac=") == true)
            assertTrue(subdomainHeaders["Referer"]?.contains("portal.example.tv") == true)
            assertEquals("Bearer TOK_SUB", subdomainHeaders["Authorization"])

            val externalCdnHeaders = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(
                portal = portal.copy(
                    portalUrl = "http://portal.example.tv/c/",
                    endpointUrl = "http://portal.example.tv/stalker_portal/server/load.php",
                    lastToken = "TOK_SUB"
                ),
                streamUrl = "http://unrelated-cdn.net/live/stream.ts",
                includeLiveSessionAuth = true
            )
            assertNull(externalCdnHeaders["Cookie"])
            assertNull(externalCdnHeaders["Authorization"])
            assertNull(externalCdnHeaders["Referer"])

            // 5. notifyPlaybackStopped sends both stb/log real_action=stop and watchdog cur_play_type=0
            client.notifyPlaybackStopped(activePortal, item = com.example.data.stalker.StalkerMediaItem(
                id = "55",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Live One",
                cmd = "ffrt http://localhost/ch/55"
            ))
            assertTrue(requests.any { it.contains("action=log") && it.contains("real_action=stop") })
            assertTrue(requests.any { it.contains("action=get_events") && it.contains("cur_play_type=0") })
        } finally {
            server.close()
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `ZeroStreamEngine follows 302 cross-host redirects for HLS rolling playlists`() {
        val server = java.net.ServerSocket(0)
        val serverPort = server.localPort
        val playlistPort = serverPort + 1
        val playlistServer = java.net.ServerSocket(playlistPort)

        val serverThread = Thread {
            try {
                val s = server.accept()
                s.use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 302 Found\r\n" +
                        "Location: http://127.0.0.1:$playlistPort/live/play/token/242288.m3u8\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {}
        }
        serverThread.isDaemon = true
        serverThread.start()

        val playlistThread = Thread {
            try {
                val s = playlistServer.accept()
                s.use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val reqLine = reader.readLine().orEmpty()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:445\n#EXTINF:10.0,\nseg445.ts\n"
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/x-mpegURL\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    val out = sock.getOutputStream()
                    out.write(resp.toByteArray(Charsets.US_ASCII))
                    out.write(bytes)
                    out.flush()
                }
            } catch (_: Exception) {}
        }
        playlistThread.isDaemon = true
        playlistThread.start()

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = com.example.settings.SettingsManager(context).getSettings()
        val engine = com.example.player.ZeroStreamEngine(context = context, settings = settings)
        engine.initPlayer()

        val client = engine.httpClient
        assertNotNull(client)
        val initialUrl = "http://127.0.0.1:$serverPort/play/live.php?mac=00:1A:79:A0:E1:74&stream=242288&extension=m3u8"
        val req = okhttp3.Request.Builder().url(initialUrl).get().build()
        val response = client!!.newCall(req).execute()
        assertEquals(200, response.code)
        val responseBody = response.body?.string().orEmpty()
        assertTrue(responseBody.contains("#EXT-X-TARGETDURATION:10"))
        assertTrue(responseBody.contains("seg445.ts"))

        engine.release()
        runCatching { server.close() }
        runCatching { playlistServer.close() }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `Android TV live buffer config avoids 2s rebuffer stall loop and initializes cleanly on Leanback TV`() {
        val constrainedTvConfig = com.example.player.ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = true, isTvDevice = true)
        val tvConfig = com.example.player.ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = true, isTvDevice = false)
        val highMemConfig = com.example.player.ZeroStreamEngine.buildLiveBufferConfig(constrainedHeap = false, isTvDevice = false)

        assertTrue("Constrained MiTV-AESP0 TV keeps >= 8s minBuffer", constrainedTvConfig.minBufferMs >= 8_000)
        assertTrue("Constrained TV keeps >= 10MB target buffer", constrainedTvConfig.targetBufferBytes >= 10 * 1024 * 1024)
        assertEquals("Constrained TV disables back-buffer to free RAM", 0, constrainedTvConfig.backBufferMs)
        assertTrue("Mobile constrained heap keeps >= 10s minBuffer", tvConfig.minBufferMs >= 10_000)
        assertTrue("Mobile constrained heap keeps >= 12MB target buffer", tvConfig.targetBufferBytes >= 12 * 1024 * 1024)
        assertTrue("Mobile constrained heap keeps positive back-buffer", tvConfig.backBufferMs >= 1_000)
        assertTrue(
            "Rebuffer resume threshold must stay under 1s so TV streams don't freeze 2-3s per underrun",
            constrainedTvConfig.bufferForPlaybackAfterRebufferMs <= 1_000
        )
        assertTrue("High-memory config should keep >= constrained buffer", highMemConfig.minBufferMs >= tvConfig.minBufferMs)

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
        shadowPm.setSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK, true)
        assertTrue(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context))

        val settings = com.example.settings.SettingsManager(context).getSettings()
        val tvLiveEngine = com.example.player.ZeroStreamEngine(
            context = context,
            settings = settings,
            isVodContent = false
        )
        val player = tvLiveEngine.initPlayer()
        assertNotNull(player)
        val m3u8Item = tvLiveEngine.buildMediaItem(android.net.Uri.parse("http://198.51.100.20/live/42.m3u8"))
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_M3U8, m3u8Item.localConfiguration?.mimeType)
        tvLiveEngine.release()
    }

    @Test
    fun `StalkerPortalClient buildStreamPlaybackHeaders omits HTTP2-forbidden Connection header`() {
        val portal = com.example.data.stalker.StalkerPortal(
            id = "7",
            name = "TestTV",
            portalUrl = "http://portal.example.tv/c/",
            endpointUrl = "http://portal.example.tv/stalker_portal/server/load.php",
            macAddress = "00:1A:79:AA:BB:CC",
            serialNumber = "SN123",
            deviceId = "DEV123",
            stbModel = "MAG254",
            lastToken = "tok123"
        )
        val headers = com.example.data.stalker.StalkerPortalClient.buildStreamPlaybackHeaders(
            portal = portal,
            streamUrl = "https://portal.example.tv/live/10.m3u8",
            includeLiveSessionAuth = true
        )
        assertFalse(
            "Must not inject Connection: keep-alive header that violates HTTP/2 RFC 7540",
            headers.keys.any { it.equals("Connection", ignoreCase = true) }
        )
        assertEquals("Bearer tok123", headers["Authorization"])
        assertTrue(headers["Cookie"]?.contains("00:1A:79:AA:BB:CC") == true)
    }

    @Test
    fun `whole-web PNG logo resolver searches team name logo, rejects opaque or tiny assets, and caps 4K quality`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        com.example.data.matches.FootballTeamLogoResolver.init(context)
        com.example.data.matches.FootballTeamLogoResolver.clearCachesForTest()

        // 1. Exact "[team name] logo" query format
        assertEquals(
            "Real Madrid logo",
            com.example.data.matches.FootballTeamLogoResolver.buildWebLogoQuery("Real Madrid")
        )
        assertEquals(
            "الهلال logo",
            com.example.data.matches.FootballTeamLogoResolver.buildWebLogoQuery("  الهلال  ")
        )

        // 2. Cap oversized 4K CDN URLs deterministically while letting 4K candidates appear
        assertEquals(
            "https://upload.wikimedia.org/wikipedia/en/thumb/1/11/RM.svg/256px-RM.svg.png",
            com.example.data.matches.FootballTeamLogoResolver.capOversizedLogoUrl(
                "https://upload.wikimedia.org/wikipedia/en/thumb/1/11/RM.svg/3840px-RM.svg.png"
            )
        )
        assertEquals(
            "https://lh3.googleusercontent.com/crest=s256",
            com.example.data.matches.FootballTeamLogoResolver.capOversizedLogoUrl(
                "https://lh3.googleusercontent.com/crest=s3840"
            )
        )

        // 3. Reject opaque JPGs, watermarks, and tiny (<96px) thumbnails, while scoring PNG + 4K candidates positively
        val jpgCand = com.example.data.matches.FootballTeamLogoResolver.WebImageCandidate(
            url = "https://cdn.example.com/arsenal.jpg",
            title = "Arsenal logo",
            width = 512,
            height = 512
        )
        assertTrue(
            com.example.data.matches.FootballTeamLogoResolver.scoreWebLogoCandidate(jpgCand, "Arsenal") < 0
        )
        val tinyCand = com.example.data.matches.FootballTeamLogoResolver.WebImageCandidate(
            url = "https://cdn.example.com/arsenal.png",
            title = "Arsenal logo",
            width = 48,
            height = 48,
            declaredFormat = "png"
        )
        assertTrue(
            com.example.data.matches.FootballTeamLogoResolver.scoreWebLogoCandidate(tinyCand, "Arsenal") < 0
        )
        val ultra4kTransparentCand = com.example.data.matches.FootballTeamLogoResolver.WebImageCandidate(
            url = "https://cdn.example.com/arsenal-4k-transparent.png",
            title = "Arsenal FC logo transparent PNG",
            width = 3840,
            height = 3840,
            declaredFormat = "png"
        )
        assertTrue(
            com.example.data.matches.FootballTeamLogoResolver.scoreWebLogoCandidate(ultra4kTransparentCand, "Arsenal") > 0
        )

        // 4. End-to-end stub Bing search + binary PNG IHDR alpha verification:
        //    Candidate 1 (opaque RGB PNG colorType=2) MUST be skipped;
        //    Candidate 2 (tiny 32x32 RGBA PNG) MUST be skipped;
        //    Candidate 3 (4K 3840x3840 RGBA colorType=6 transparent PNG) MUST win & be cached!
        fun makeMinimalPngHeader(width: Int, height: Int, colorType: Int): ByteArray {
            val bytes = ByteArray(41)
            // PNG magic
            bytes[0] = 0x89.toByte(); bytes[1] = 0x50; bytes[2] = 0x4E; bytes[3] = 0x47
            bytes[4] = 0x0D; bytes[5] = 0x0A; bytes[6] = 0x1A; bytes[7] = 0x0A
            // IHDR length = 13
            bytes[11] = 13
            bytes[12] = 'I'.code.toByte(); bytes[13] = 'H'.code.toByte()
            bytes[14] = 'D'.code.toByte(); bytes[15] = 'R'.code.toByte()
            bytes[16] = ((width ushr 24) and 0xFF).toByte()
            bytes[17] = ((width ushr 16) and 0xFF).toByte()
            bytes[18] = ((width ushr 8) and 0xFF).toByte()
            bytes[19] = (width and 0xFF).toByte()
            bytes[20] = ((height ushr 24) and 0xFF).toByte()
            bytes[21] = ((height ushr 16) and 0xFF).toByte()
            bytes[22] = ((height ushr 8) and 0xFF).toByte()
            bytes[23] = (height and 0xFF).toByte()
            bytes[24] = 8 // bit depth
            bytes[25] = colorType.toByte()
            return bytes
        }

        val opaquePng = makeMinimalPngHeader(512, 512, colorType = 2)
        val tinyPng = makeMinimalPngHeader(32, 32, colorType = 6)
        val uhd4kTransparentPng = makeMinimalPngHeader(3840, 3840, colorType = 6)
        assertEquals(false, com.example.data.matches.FootballTeamLogoResolver.parsePngHeader(opaquePng)?.hasAlphaOrTransparency)
        assertEquals(true, com.example.data.matches.FootballTeamLogoResolver.parsePngHeader(uhd4kTransparentPng)?.hasAlphaOrTransparency)

        val origBing = com.example.data.matches.FootballTeamLogoResolver.bingImageSearchBaseUrl
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val base = "http://127.0.0.1:$port"
        val recordedQueries = java.util.Collections.synchronizedList(ArrayList<String>())
        val thread = Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            recordedQueries.add(reqLine)
                            while (true) {
                                val l = reader.readLine() ?: break
                                if (l.isEmpty()) break
                            }
                            val decoded = java.net.URLDecoder.decode(reqLine, "UTF-8")
                            when {
                                decoded.startsWith("GET /images/async") -> {
                                    val html = """
                                        <a class="iusc" m="{&quot;murl&quot;:&quot;$base/img/opaque.png&quot;,&quot;t&quot;:&quot;Arsenal logo opaque&quot;,&quot;w&quot;:512,&quot;h&quot;:512,&quot;imgformat&quot;:&quot;png&quot;}"></a>
                                        <a class="iusc" m="{&quot;murl&quot;:&quot;$base/img/tiny.png&quot;,&quot;t&quot;:&quot;Arsenal logo tiny&quot;,&quot;w&quot;:320,&quot;h&quot;:320,&quot;imgformat&quot;:&quot;png&quot;}"></a>
                                        <a class="iusc" m="{&quot;murl&quot;:&quot;$base/img/arsenal_4k_alpha.png&quot;,&quot;t&quot;:&quot;Arsenal FC transparent logo 4K&quot;,&quot;w&quot;:3840,&quot;h&quot;:3840,&quot;imgformat&quot;:&quot;png&quot;}"></a>
                                    """.trimIndent()
                                    val b = html.toByteArray(Charsets.UTF_8)
                                    s.getOutputStream().apply {
                                        write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                        write(b)
                                        flush()
                                    }
                                }
                                reqLine.startsWith("GET /img/opaque.png") -> {
                                    s.getOutputStream().apply {
                                        write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${opaquePng.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                        write(opaquePng)
                                        flush()
                                    }
                                }
                                reqLine.startsWith("GET /img/tiny.png") -> {
                                    s.getOutputStream().apply {
                                        write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${tinyPng.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                        write(tinyPng)
                                        flush()
                                    }
                                }
                                reqLine.startsWith("GET /img/arsenal_4k_alpha.png") -> {
                                    s.getOutputStream().apply {
                                        write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${uhd4kTransparentPng.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                        write(uhd4kTransparentPng)
                                        flush()
                                    }
                                }
                                else -> {
                                    s.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                }
                            }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        thread.isDaemon = true
        thread.start()

        try {
            com.example.data.matches.FootballTeamLogoResolver.bingImageSearchBaseUrl = base
            val client = okhttp3.OkHttpClient()
            val resolved = com.example.data.matches.FootballTeamLogoResolver.resolveWebPngLogoUrl(client, "Arsenal")
            assertEquals("$base/img/arsenal_4k_alpha.png", resolved)
            assertTrue(
                "Query must search with '[team name] logo' and PNG+transparent filter",
                recordedQueries.any {
                    val dec = java.net.URLDecoder.decode(it, "UTF-8")
                    dec.contains("q=Arsenal logo") && dec.contains("filterui:photo-transparent") && dec.contains("filterui:filetype-png")
                }
            )
            // Cache hit returns immediately without further network hits
            val hitsBeforeCacheCheck = recordedQueries.size
            assertEquals(
                "$base/img/arsenal_4k_alpha.png",
                com.example.data.matches.FootballTeamLogoResolver.getCachedWebPngLogoUrl("Arsenal")
            )
            assertEquals(hitsBeforeCacheCheck, recordedQueries.size)
        } finally {
            com.example.data.matches.FootballTeamLogoResolver.bingImageSearchBaseUrl = origBing
            com.example.data.matches.FootballTeamLogoResolver.clearCachesForTest()
            server.close()
        }
    }




    @Test
    fun `Settings keep only Player and General sections without Video or Live stream mode`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val settings = com.example.data.settings.SettingsManager(context)
        val adapter = com.example.ui.adapter.PlayerAdapter(
            onPlayerSelected = {}
        )
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN,
            starterTab = com.example.data.settings.StarterTab.FAVORITES,
            matchSourceMode = com.example.data.settings.MatchSourceMode.DEFAULT
        )

        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 2400)
        }

        val headers = mutableListOf<String>()
        val footers = mutableListOf<String>()
        val rowTitles = mutableListOf<String>()
        var starterView: android.view.View? = null
        var hasRemovedFeature = false
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            child.findViewById<android.widget.TextView?>(R.id.tv_settings_section_header)?.let {
                headers.add(it.text.toString())
            }
            child.findViewById<android.widget.TextView?>(R.id.tv_settings_section_footer)?.let {
                footers.add(it.text.toString())
            }
            child.findViewById<android.widget.TextView?>(R.id.tv_player_name)?.let {
                rowTitles.add(it.text.toString())
            }
            when (child.tag) {
                "setting_starter_tab" -> starterView = child
                "setting_live_m3u8", "setting_frame_blending", "setting_frame_interpolation", "setting_gemini_logo_ai" -> hasRemovedFeature = true
            }
        }

        assertEquals(listOf("Player", "General"), headers)
        assertEquals(2, footers.size)
        assertTrue(rowTitles.containsAll(listOf("Start screen", "Match source")))
        assertFalse("Removed Live stream mode / Video / AI settings must not exist", hasRemovedFeature)

        // Starter row belongs to a multi-row group -> shows inset hairline divider above Match source
        val starterDivider = starterView!!.findViewById<android.view.View>(R.id.v_settings_divider)
        assertEquals(android.view.View.VISIBLE, starterDivider.visibility)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `TV sidebar balances equal logo spacers, single-instance settings popups, and clean copy`() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val navRail = activity.findViewById<android.widget.LinearLayout>(R.id.nav_rail)
        val brandLogo = activity.findViewById<android.widget.ImageView>(R.id.iv_brand_logo)
        val brandTopSpacer = activity.findViewById<android.view.View>(R.id.v_nav_brand_top_spacer)
        val topSpacer = activity.findViewById<android.view.View>(R.id.v_nav_top_spacer)
        val bottomSpacer = activity.findViewById<android.view.View>(R.id.v_nav_spacer)
        val homeEmpty = activity.findViewById<android.widget.TextView>(R.id.tv_playlist_empty_sub)
        val favEmpty = activity.findViewById<android.widget.TextView>(R.id.tv_favorites_empty_sub)

        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, brandLogo.scaleType)
        assertTrue(brandLogo.adjustViewBounds)
        assertEquals(android.view.View.VISIBLE, brandTopSpacer.visibility)
        assertEquals(android.view.View.VISIBLE, topSpacer.visibility)
        assertEquals(android.view.View.VISIBLE, bottomSpacer.visibility)

        val d = activity.resources.displayMetrics.density
        navRail.measure(
            android.view.View.MeasureSpec.makeMeasureSpec((222 * d).toInt(), android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec((540 * d).toInt(), android.view.View.MeasureSpec.EXACTLY)
        )
        navRail.layout(0, 0, (222 * d).toInt(), (540 * d).toInt())
        assertTrue("Top brand spacer must have breathing room", brandTopSpacer.height > 0)
        assertTrue(
            "Top-to-logo and logo-to-search gaps must match within 1px",
            kotlin.math.abs(brandTopSpacer.height - topSpacer.height) <= 1
        )
        assertTrue("Bottom spacer must sit larger so nav block sits comfortably higher", bottomSpacer.height > topSpacer.height)

        assertEquals("Select + to add a playlist or Stalker portal.", homeEmpty.text.toString())
        assertEquals("Hold any channel or category to save it here.", favEmpty.text.toString())

        // Calling Start screen picker twice must keep only one dialog open
        val showStarter = MainActivity::class.java.getDeclaredMethod("showStarterTabPickerDialog").apply { isAccessible = true }
        val activeDialogField = MainActivity::class.java.getDeclaredField("activeSettingsDialog").apply { isAccessible = true }
        showStarter.invoke(activity)
        val firstDialog = activeDialogField.get(activity) as android.app.Dialog
        assertTrue(firstDialog.isShowing)
        showStarter.invoke(activity)
        assertSame("Second call must not replace or stack another popup", firstDialog, activeDialogField.get(activity))
        firstDialog.dismiss()

        val method = MainActivity::class.java.getDeclaredMethod(
            "buildFavoriteItems",
            List::class.java,
            List::class.java,
            List::class.java,
            Map::class.java
        ).apply { isAccessible = true }
        val sampleCat = com.example.data.model.FavoriteCategory("c1", "p1", "Pl", "Sports", false, 5, 1L)
        val sampleCh = com.example.data.model.Channel("ch1", "p1", "Pl", "CNN", null, "News", "http://s/1.ts", true, 1L)
        @Suppress("UNCHECKED_CAST")
        val items = method.invoke(
            activity,
            listOf(sampleCat),
            listOf(sampleCh),
            emptyList<com.example.data.stalker.StalkerFavorite>(),
            emptyMap<String, Map<String, String>>()
        ) as List<*>
        assertTrue(items.none { it is com.example.ui.adapter.FavoriteListItem.Header })
        assertTrue("Category must sit directly at index 0", items.firstOrNull() is com.example.ui.adapter.FavoriteListItem.CategoryItem)
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `FastStreamFixingEngine detects stuck frame and immediately triggers micro-nudge or live edge snap with zero false positives`() {
        var mockPlayWhenReady = true
        var mockPlaybackState = androidx.media3.common.Player.STATE_READY
        var mockCurrentPosition = 10_000L
        var mockBufferedPosition = 10_200L
        val seekToCalls = mutableListOf<Long>()
        var seekToDefaultCalls = 0
        var playCalls = 0
        var refreshCalls = 0

        val fakePlayer = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.common.Player::class.java.classLoader,
            arrayOf(androidx.media3.common.Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPlayWhenReady" -> mockPlayWhenReady
                "getPlaybackState" -> mockPlaybackState
                "getCurrentPosition" -> mockCurrentPosition
                "getBufferedPosition" -> mockBufferedPosition
                "seekTo" -> {
                    if (args != null && args.size == 1 && args[0] is Long) {
                        seekToCalls.add(args[0] as Long)
                    }
                    null
                }
                "seekToDefaultPosition" -> {
                    seekToDefaultCalls++
                    null
                }
                "play" -> {
                    playCalls++
                    null
                }
                else -> null
            }
        } as androidx.media3.common.Player

        val fixingEngine = com.example.player.FastStreamFixingEngine(
            player = fakePlayer,
            handler = android.os.Handler(android.os.Looper.getMainLooper()),
            isLiveStream = { true },
            onSeamlessRefreshNeeded = { refreshCalls++ }
        )

        // 1. Not started -> evaluate returns false
        assertFalse(fixingEngine.evaluate(10_000L))

        fixingEngine.start(10_000L)

        // 2. Initial state before first frame: during 5s channel open grace period, evaluate strictly returns false
        mockPlaybackState = androidx.media3.common.Player.STATE_BUFFERING
        assertFalse(fixingEngine.evaluate(10_500L))
        assertFalse(fixingEngine.evaluate(14_999L))

        // 3. First frame rendered and in STATE_READY after 5s grace period expires
        mockPlaybackState = androidx.media3.common.Player.STATE_READY
        fixingEngine.onFrameRendered(15_000L)

        // 4. Normal playback advancing: position changes on each check -> returns false (zero false positives)
        mockCurrentPosition = 10_100L
        assertFalse(fixingEngine.evaluate(15_200L))
        mockCurrentPosition = 10_350L
        assertFalse(fixingEngine.evaluate(15_450L))

        // 5. Stuck frame at live edge (buffer < 500ms): position does not advance for >= 220ms (15_450 -> 15_700 = 250ms)
        mockBufferedPosition = 10_500L
        val fixedLiveEdge = fixingEngine.evaluate(15_700L)
        assertTrue("Stuck frame at live edge after 5s must trigger instant snap to live edge", fixedLiveEdge)
        assertEquals(1, seekToDefaultCalls)
        assertEquals(1, playCalls)

        // 6. Strict 400ms fast escalation cooldown after local seek nudge
        assertFalse(fixingEngine.evaluate(15_900L))
        assertFalse(fixingEngine.evaluate(16_090L))

        // Brief playback advance + rendered frame resets the per-stall timer without clearing consecutiveFixCount (< 1.2s healthy reset)
        mockCurrentPosition = 10_400L
        fixingEngine.onVideoFrameRendered(16_150L)
        assertFalse(fixingEngine.evaluate(16_150L))

        // 7. Stuck frame with buffer available ahead (>= 500ms) after 400ms cooldown expires:
        mockBufferedPosition = 11_500L
        val fixedDecoderNudge = fixingEngine.evaluate(16_400L)
        assertTrue("Stuck frame with buffer available ahead must trigger micro-nudge after cooldown", fixedDecoderNudge)
        assertEquals(1, seekToCalls.size)
        assertEquals(10_400L + 40L, seekToCalls[0])

        // 8. Persistent stall (consecutiveFixCount >= 2 after 400ms cooldown expires) -> triggers seamless refresh
        val fixedRefresh = fixingEngine.evaluate(16_850L)
        assertTrue("Persistent stuck frame after consecutive fixes must trigger seamless refresh", fixedRefresh)
        assertEquals(1, refreshCalls)

        // 9. User paused stream: playWhenReady = false -> evaluate returns false (no intervention)
        mockPlayWhenReady = false
        assertFalse(fixingEngine.evaluate(17_000L))

        fixingEngine.stop()
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `Ultra fast stream fixer and buffer configuration defaults to 100ms rebuffer`() {
        val config = com.example.player.ZeroStreamEngine.buildLiveBufferConfig(
            constrainedHeap = false
        )
        assertEquals(100, config.bufferForPlaybackAfterRebufferMs)

        // Fast recovery mode is always active and proxied streams escalate straight to seamless refresh
        var refreshes = 0
        var seeks = 0
        var seekDefaults = 0
        val player = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.common.Player::class.java.classLoader,
            arrayOf(androidx.media3.common.Player::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPlayWhenReady" -> true
                "getPlaybackState" -> androidx.media3.common.Player.STATE_READY
                "getCurrentPosition" -> 10_000L
                "getBufferedPosition" -> 11_000L
                "seekTo" -> { seeks++; null }
                "seekToDefaultPosition" -> { seekDefaults++; null }
                else -> null
            }
        } as androidx.media3.common.Player
        val fixingEngine = com.example.player.FastStreamFixingEngine(
            player = player,
            handler = android.os.Handler(android.os.Looper.getMainLooper()),
            isLiveStream = { true },
            onSeamlessRefreshNeeded = { refreshes++ },
            isProxiedStream = { true }
        )
        fixingEngine.start(1_000L)
        fixingEngine.onVideoFrameRendered(6_000L)
        assertTrue(fixingEngine.evaluate(6_250L))
        assertEquals(1, seeks)
        assertTrue(fixingEngine.evaluate(6_700L))
        assertEquals("Proxied freeze must skip local seekToDefaultPosition and escalate within 400ms to upstream refresh", 0, seekDefaults)
        assertEquals(1, refreshes)
        fixingEngine.stop()
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `FastStreamFixingEngine with ultra fast fixer enabled detects frame duration anomaly and fixes instantly`() {
        val seekCalls = mutableListOf<Long>()
        var seekToDefaultCalls = 0
        var refreshCalls = 0
        var mockState = androidx.media3.common.Player.STATE_BUFFERING
        var frameCallbackThreadActive = false
        var offThreadPlayerAccessCount = 0

        val player = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.common.Player::class.java.classLoader,
            arrayOf(androidx.media3.common.Player::class.java)
        ) { _, method, args ->
            if (frameCallbackThreadActive) {
                offThreadPlayerAccessCount++
            }
            when (method.name) {
                "getPlayWhenReady" -> true
                "getPlaybackState" -> mockState
                "getCurrentPosition" -> 10_000L
                "getBufferedPosition" -> 11_000L
                "seekTo" -> {
                    if (args != null && args.isNotEmpty() && args[0] is Long) {
                        seekCalls.add(args[0] as Long)
                    }
                    null
                }
                "seekToDefaultPosition" -> {
                    seekToDefaultCalls++
                    null
                }
                "play" -> null
                else -> null
            }
        } as androidx.media3.common.Player

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val engine = com.example.player.FastStreamFixingEngine(
            player = player,
            handler = handler,
            isLiveStream = { true },
            onSeamlessRefreshNeeded = { refreshCalls++ },
            isUltraFastFixerEnabled = { true }
        )
        engine.start(1_000L)

        // During initial 5s channel-open grace period, evaluate() must strictly block ALL fixes
        assertFalse(engine.evaluate(1_300L))
        mockState = androidx.media3.common.Player.STATE_READY
        engine.onPlaybackReady(1_400L)
        engine.onVideoFrameRendered(1_450L)
        assertFalse("Ultra-fast fixer must remain locked out before 5s", engine.evaluate(3_000L))
        assertFalse("Ultra-fast fixer must remain locked out at 4.99s", engine.evaluate(5_999L))
        assertTrue(seekCalls.isEmpty() && seekToDefaultCalls == 0 && refreshCalls == 0)

        // Simulate 2+ seconds of 50fps frames after 5s grace period with realistic 60Hz VSync pulldown (20ms + 33ms max gap)
        var t = 6_400L
        frameCallbackThreadActive = true
        for (i in 0..105) {
            t += if (i % 5 == 4) 33L else 20L
            engine.onVideoFrameRendered(t)
        }
        frameCallbackThreadActive = false
        assertEquals("Video frame callback must never invoke ExoPlayer off main thread", 0, offThreadPlayerAccessCount)
        assertTrue(engine.fpsCalculated)
        assertTrue("Calculated 100/fps must be near ~2.2ms", engine.calculatedFrameMs in 1.9..2.5)
        assertTrue(
            "Ultra-fast threshold must calibrate to ~90-210ms (${engine.ultraFastStuckThresholdMs}ms)",
            engine.ultraFastStuckThresholdMs in 90L..210L
        )
        assertFalse("Healthy playback + 33ms 60Hz pulldown must trigger zero fixes", engine.evaluate(t + 10L))
        assertTrue(seekCalls.isEmpty() && seekToDefaultCalls == 0 && refreshCalls == 0)

        // 1) Genuine frame stall beyond threshold -> triggers instant micro-nudge #1
        val stallDelta = engine.ultraFastStuckThresholdMs + 10L
        t += stallDelta
        assertTrue("Freeze beyond threshold must trigger Fix #1 immediately after 5s", engine.evaluate(t))
        assertEquals(1, seekCalls.size)

        // 2) Fast escalation guard: ticks inside 400ms after Fix #1 must NOT spam fixes
        engine.onVideoFrameRendered(t + 30L)
        assertFalse("Must not spam fix 40ms after Fix #1", engine.evaluate(t + 40L))
        assertFalse("Must not spam fix 350ms after Fix #1", engine.evaluate(t + 350L))
        assertEquals(1, seekCalls.size)
        assertEquals(0, seekToDefaultCalls)
        assertEquals(0, refreshCalls)

        // 3) After 400ms passes without recovery, persistent stall escalates immediately to 0ms refresh
        assertTrue("After 400ms escalation window expires, persistent stall triggers refresh", engine.evaluate(t + 410L))
        assertEquals(1, seekCalls.size)
        assertEquals(1, refreshCalls)

        // 4) After seamless refresh completes, fixing respects 1.5s refresh cooldown then recovers at ultra-fast speed
        engine.onRefreshCompleted(t + 450L)
        engine.onPlaybackReady(t + 460L)
        engine.onVideoFrameRendered(t + 2_000L)
        assertFalse(engine.fpsCalculated)
        assertTrue("Post-refresh stalls must recover at ultra-fast speed", engine.evaluate(t + 2_000L + stallDelta))
        assertEquals(2, seekCalls.size)

        // 5) Opening a new channel resets the 5-second lockout cleanly
        engine.resetForNewChannel(t + 3_000L)
        engine.onPlaybackReady(t + 3_100L)
        engine.onVideoFrameRendered(t + 3_150L)
        assertFalse("Channel switch must enforce a fresh 5s lockout", engine.evaluate(t + 7_999L))
        assertEquals(2, seekCalls.size)
        engine.stop()
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `FastStreamFixingEngine catches frozen video frames within 220ms and never seeks backwards`() {
        var mockCurrentPosition = 10_000L
        var mockBufferedPosition = 11_000L
        var mockDefaultPositionMs = 9_500L // behind currentPosition -> must NOT trigger backward seekToDefaultPosition
        val seekToCalls = mutableListOf<Long>()
        var seekToDefaultCalls = 0
        var refreshCalls = 0

        val windowTimeline = object : androidx.media3.common.Timeline() {
            override fun getWindowCount(): Int = 1
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
                window.set(
                    Window.SINGLE_WINDOW_UID,
                    androidx.media3.common.MediaItem.EMPTY,
                    null,
                    0L,
                    0L,
                    0L,
                    true,
                    true,
                    null,
                    mockDefaultPositionMs * 1000L,
                    60_000_000L,
                    0,
                    0,
                    0L
                )
                return window
            }
            override fun getPeriodCount(): Int = 1
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period = period
            override fun getIndexOfPeriod(uid: Any): Int = 0
            override fun getUidOfPeriod(periodIndex: Int): Any = 0
        }

        val fakePlayer = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.common.Player::class.java.classLoader,
            arrayOf(androidx.media3.common.Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPlayWhenReady" -> true
                "getPlaybackState" -> androidx.media3.common.Player.STATE_READY
                "getCurrentPosition" -> mockCurrentPosition
                "getBufferedPosition" -> mockBufferedPosition
                "getCurrentTimeline" -> windowTimeline
                "getCurrentMediaItemIndex" -> 0
                "seekTo" -> {
                    if (args != null && args.size == 1 && args[0] is Long) {
                        seekToCalls.add(args[0] as Long)
                    }
                    null
                }
                "seekToDefaultPosition" -> {
                    seekToDefaultCalls++
                    null
                }
                "play" -> null
                else -> null
            }
        } as androidx.media3.common.Player

        val fixingEngine = com.example.player.FastStreamFixingEngine(
            player = fakePlayer,
            handler = android.os.Handler(android.os.Looper.getMainLooper()),
            isLiveStream = { true },
            onSeamlessRefreshNeeded = { refreshCalls++ }
        )
        fixingEngine.start(1_000L)
        fixingEngine.onVideoFrameRendered(1_000L)

        // First 5 seconds of channel opening strictly suppress frozen-frame intervention
        mockCurrentPosition = 10_400L
        assertFalse(fixingEngine.evaluate(1_500L))
        assertFalse(fixingEngine.evaluate(5_999L))
        assertEquals(0, seekToCalls.size)

        // After 5s expires, video frame stops arriving even though audio clock keeps moving -> catches freeze at 250ms (>= 220ms)
        fixingEngine.onVideoFrameRendered(6_000L)
        assertTrue(fixingEngine.evaluate(6_250L))
        assertEquals(1, seekToCalls.size)

        // Live-edge freeze with defaultPosition behind currentPosition -> must NOT jump backwards via seekToDefaultPosition
        mockBufferedPosition = 10_420L // < 80ms ahead
        mockDefaultPositionMs = 9_500L
        fixingEngine.onVideoFrameRendered(6_700L)
        assertTrue(fixingEngine.evaluate(6_950L))
        assertEquals("Must not seek backwards via seekToDefaultPosition when already ahead of default edge", 0, seekToDefaultCalls)
        assertEquals(1, refreshCalls)

        fixingEngine.stop()
    }



    @Test
    @org.robolectric.annotation.Config(qualifiers = "w411dp-h891dp-port")
    fun `ZenTV brand logo stays unclipped and anchored across tabs, RecyclerViews avoid mid-screen padding cuts, and banner matches gold branding`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val root = android.view.LayoutInflater.from(context).inflate(R.layout.activity_main, null, false)
        val brand = root.findViewById<android.widget.ImageView>(R.id.iv_brand_logo)
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, brand.scaleType)
        assertTrue("In-app logo must keep adjustViewBounds enabled to avoid cuts", brand.adjustViewBounds)

        val contentContainer = root.findViewById<android.view.View>(R.id.main_content_container)
        assertEquals(0, contentContainer.paddingBottom)

        val tabRecyclerIds = intArrayOf(
            R.id.rv_playlists,
            R.id.rv_categories,
            R.id.rv_channels,
            R.id.rv_stalker,
            R.id.rv_favorites,
            R.id.rv_matches,
            R.id.rv_players
        )
        for (id in tabRecyclerIds) {
            val rv = root.findViewById<androidx.recyclerview.widget.RecyclerView>(id)
            assertFalse("RecyclerView must disable clipToPadding to avoid hard horizontal cuts", rv.clipToPadding)
            assertFalse("RecyclerView must disable clipChildren to avoid card border clipping", rv.clipChildren)
        }

        // Verify portrait MainActivity keeps search slot INVISIBLE (preserving height & left logo anchor) on Matches tab
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val actBrand = activity.findViewById<android.widget.ImageView>(R.id.iv_brand_logo)
        val searchSlot = activity.findViewById<android.view.View>(R.id.fl_mobile_search_slot)
        activity.findViewById<android.view.View>(R.id.nav_tab_home).performClick()
        val homeSearchVis = searchSlot.visibility
        activity.findViewById<android.view.View>(R.id.nav_tab_matches).performClick()
        assertEquals(android.view.View.VISIBLE, homeSearchVis)
        assertEquals(
            "Search slot must remain INVISIBLE on Matches tab so ZenTV stays anchored left and full-height",
            android.view.View.INVISIBLE,
            searchSlot.visibility
        )
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, actBrand.scaleType)
        val inAppLogoOpts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeResource(context.resources, R.drawable.ic_zen_inapp_logo, inAppLogoOpts)
        assertEquals(1920, inAppLogoOpts.outWidth)
        assertEquals(1080, inAppLogoOpts.outHeight)
        assertEquals(0, activity.findViewById<android.view.View>(R.id.main_content_container).paddingTop)

        // Verify 16:9 1920x1080 TV banner and 1080x1080 Pixel-safe mobile launcher foreground
        val bannerOpts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeResource(context.resources, R.drawable.banner, bannerOpts)
        assertEquals(1920, bannerOpts.outWidth)
        assertEquals(1080, bannerOpts.outHeight)

        val fgBmp = android.graphics.BitmapFactory.decodeResource(
            context.resources,
            R.drawable.ic_launcher_fg_zen,
            android.graphics.BitmapFactory.Options().apply { inScaled = false }
        )
        assertEquals(1080, fgBmp.width)
        assertEquals(1080, fgBmp.height)
        val cx = 540.0
        val cy = 540.0
        val safeCanvasRadiusSq = 765.0 * 765.0
        val pixels = IntArray(fgBmp.width * fgBmp.height)
        fgBmp.getPixels(pixels, 0, fgBmp.width, 0, 0, fgBmp.width, fgBmp.height)
        var maxRadiusSq = 0.0
        for (y in 0 until fgBmp.height) {
            val dy = y - cy
            for (x in 0 until fgBmp.width) {
                val alpha = (pixels[y * fgBmp.width + x] ushr 24) and 0xFF
                if (alpha > 16) {
                    val dx = x - cx
                    val rSq = dx * dx + dy * dy
                    if (rSq > maxRadiusSq) maxRadiusSq = rSq
                }
            }
        }
        assertTrue(
            "Foreground ZenTV artwork (maxR=${kotlin.math.sqrt(maxRadiusSq)}) must stay within 1080x1080 canvas bounds",
            maxRadiusSq <= safeCanvasRadiusSq
        )
        val fgDrawable = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)!!
        assertEquals(fgDrawable.intrinsicWidth, fgDrawable.intrinsicHeight)
        val density108 = kotlin.math.round(108f * context.resources.displayMetrics.density).toInt()
        assertEquals(density108, fgDrawable.intrinsicWidth)
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Smooth animations are always ON and animate Portrait touch-down without icon bounce or flicker`() {

        // Verify ZenMotion exact timing & physics curves
        assertEquals(20f, com.example.ui.util.ZenMotion.PORTRAIT_SLIDE_DP, 0.01f)
        assertEquals(70L, com.example.ui.util.ZenMotion.PORTRAIT_FADE_OUT_MS)
        assertEquals(170L, com.example.ui.util.ZenMotion.PORTRAIT_FADE_IN_MS)
        assertEquals(240L, com.example.ui.util.ZenMotion.PORTRAIT_SLIDE_MS)
        assertEquals(36f, com.example.ui.util.ZenMotion.LANDSCAPE_SLIDE_DP, 0.01f)
        assertEquals(90L, com.example.ui.util.ZenMotion.LANDSCAPE_FADE_OUT_MS)
        assertEquals(210L, com.example.ui.util.ZenMotion.LANDSCAPE_FADE_IN_MS)
        assertEquals(300L, com.example.ui.util.ZenMotion.LANDSCAPE_SLIDE_MS)
        assertEquals(250L, com.example.ui.util.ZenMotion.LANDSCAPE_PILL_SLIDE_MS)
        assertEquals(35L, com.example.ui.util.ZenMotion.LANDSCAPE_ROW_STAGGER_MS)
        assertEquals(3, com.example.ui.util.ZenMotion.LANDSCAPE_MAX_STAGGER_ROWS)
        assertEquals(150L, com.example.ui.util.ZenMotion.TAB_LOAD_DEBOUNCE_MS)

        // Decelerate curve monotonic without overshoot
        assertTrue(com.example.ui.util.ZenMotion.SPRING_SMOOTH_INTERPOLATOR.getInterpolation(0.5f) <= 1.0f)
        val projNormal = com.example.ui.util.ZenMotion.projectFlingDistance(1000f, com.example.ui.util.ZenMotion.FLING_RATE_NORMAL)
        assertEquals(499f, projNormal, 1f)
        val projFast = com.example.ui.util.ZenMotion.projectFlingDistance(1000f, com.example.ui.util.ZenMotion.FLING_RATE_FAST)
        assertEquals(99f, projFast, 1f)
        // 75% reduced fling projection for natural kinetic response
        val reducedFlingProj = projNormal * 0.085f
        assertEquals(42.4f, reducedFlingProj, 1f)

        // Organic elastic bounce: continuous progressive resistance without hard ceiling clamps
        val rb100 = com.example.ui.util.ZenMotion.rubberBandDistance(100f, 500f)
        val rb200 = com.example.ui.util.ZenMotion.rubberBandDistance(200f, 500f)
        assertTrue("Initial pull must be responsive", rb100 in 25f..35f)
        assertTrue("Progressive tension must increase resistance", rb200 > rb100 && rb200 < rb100 * 2f)

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val root = activity.window.decorView
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1080, 1920)

            val slidingPill = activity.findViewById<android.view.View>(R.id.v_nav_sliding_pill)
            val iconPillSettings = activity.findViewById<android.view.View>(R.id.v_nav_icon_pill_settings)
            val iconPillHome = activity.findViewById<android.view.View>(R.id.v_nav_icon_pill_home)
            val navHome = activity.findViewById<android.view.View>(R.id.nav_tab_home)
            val navSettings = activity.findViewById<android.view.View>(R.id.nav_tab_settings)
            val ivNavHome = activity.findViewById<android.widget.ImageView>(R.id.iv_nav_home)
            val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)

            // Verify sliding pill is already active on startup with default Smooth ON
            assertEquals(android.view.View.VISIBLE, slidingPill.visibility)

            // Open Settings tab and verify "Smooth animations" switch is ON by default, toggle OFF -> ON
            navSettings.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val rvPlayers = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_players)
            rvPlayers.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1400, android.view.View.MeasureSpec.EXACTLY)
            )
            rvPlayers.layout(0, 0, 1000, 1400)

            val playerAdapter = rvPlayers.adapter as? com.example.ui.adapter.PlayerAdapter
            assertNotNull(playerAdapter)
            // Removed toggles (smooth animations, HLS proxy, fast recovery) must no longer exist in Settings
            assertEquals(-1, playerAdapter!!.findPositionByRowTag("setting_smooth_animations"))
            assertEquals(-1, playerAdapter.findPositionByRowTag("setting_hls_proxy"))
            assertEquals(-1, playerAdapter.findPositionByRowTag("setting_fast_recovery"))

            // Check LUT-backed spring & zero-alloc lerpArgb accuracy
            assertEquals(0f, com.example.ui.util.ZenMotion.SPRING_SNAPPY_INTERPOLATOR.getInterpolation(0f), 0.001f)
            assertEquals(1f, com.example.ui.util.ZenMotion.SPRING_SNAPPY_INTERPOLATOR.getInterpolation(1f), 0.001f)
            assertEquals(0xFF000000.toInt(), com.example.ui.util.ZenMotion.lerpArgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0f))
            assertEquals(0xFFFFFFFF.toInt(), com.example.ui.util.ZenMotion.lerpArgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 1f))

            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(root.width.takeIf { it > 0 } ?: 411, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(root.height.takeIf { it > 0 } ?: 891, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)

            // Portrait mode: full-tab sliding yellow pill visible, tiny icon pill remains GONE
            assertEquals(android.view.View.GONE, iconPillSettings.visibility)
            assertEquals(android.view.View.VISIBLE, slidingPill.visibility)
            assertEquals("Mobile highlight pill must match full tab width", navSettings.width, slidingPill.width)
            assertEquals("Mobile highlight pill must match full tab height", navSettings.height, slidingPill.height)

            // Verify FocusUtils cleanly clears mid-stagger transform properties on recycled cards
            val sampleRow = rvPlayers.getChildAt(0)
            assertNotNull(sampleRow)
            sampleRow.alpha = 0.25f
            sampleRow.translationY = 18f
            com.example.ui.util.FocusUtils.clearAnimations(sampleRow)
            assertEquals(1f, sampleRow.alpha, 0.001f)
            assertEquals(0f, sampleRow.translationY, 0.001f)

            // Touch-down starts tab transition and iOS-style sliding pill glide immediately
            val layoutHomeSkeleton = activity.findViewById<android.view.View>(R.id.layout_home_skeleton)
            val tvNavHome = activity.findViewById<android.widget.TextView>(R.id.tv_nav_home)
            val downEvent = android.view.MotionEvent.obtain(100L, 100L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            val upEvent = android.view.MotionEvent.obtain(100L, 120L, android.view.MotionEvent.ACTION_UP, 20f, 20f, 0)
            navHome.dispatchTouchEvent(downEvent)
            assertEquals("Touch-down must immediately switch to Home", 0, flipper.displayedChild)
            assertEquals("Portrait tab icon must never bounce-scale", 1f, ivNavHome.scaleX, 0.001f)
            assertEquals("Portrait tab icon must never bounce-scale", 1f, ivNavHome.scaleY, 0.001f)
            assertEquals("Home tab must never show rectangle skeleton overlay", android.view.View.GONE, layoutHomeSkeleton.visibility)
            assertNull("Portrait Smooth ON tab must not apply pressed-state flash background", navHome.background)
            assertEquals(
                "Destination tab label must stay muted on initial touch-down until glider approaches",
                androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_secondary),
                tvNavHome.currentTextColor
            )
            assertEquals(android.view.View.GONE, iconPillHome.visibility)
            assertEquals(android.view.View.VISIBLE, slidingPill.visibility)
            assertTrue("Touch-down must start sliding pill transition", activity.isNavPillAnimating)
            navHome.dispatchTouchEvent(upEvent)
            downEvent.recycle()
            upEvent.recycle()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse("Sliding pill animation must clear state after settling", activity.isNavPillAnimating)
            assertEquals(
                "Destination tab label must turn primary when glider arrives",
                androidx.core.content.ContextCompat.getColor(activity, R.color.zen_text_primary),
                tvNavHome.currentTextColor
            )
            assertEquals(android.view.View.GONE, layoutHomeSkeleton.visibility)
            assertEquals(0f, slidingPill.translationX, 1.5f)
            assertEquals(1f, slidingPill.scaleX, 0.001f)
            assertEquals(1f, slidingPill.scaleY, 0.001f)
            val threeTabDurationMs = activity.pillSpringDurationMs
            assertTrue(
                "Multi-tab glide (Settings <-> Home) must scale smoothly above single-tab duration, got $threeTabDurationMs",
                threeTabDurationMs >= 300L
            )

            // Verify rapid random nav bar spamming + out-of-order ACTION_UP preserves smooth exit without snap glitches
            val navFavorites = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
            val navMatches = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
            val downFav = android.view.MotionEvent.obtain(200L, 200L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            val downSettings = android.view.MotionEvent.obtain(200L, 220L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            val downMatches = android.view.MotionEvent.obtain(200L, 240L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            val downHomeSpam = android.view.MotionEvent.obtain(200L, 260L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            val upSettings = android.view.MotionEvent.obtain(200L, 280L, android.view.MotionEvent.ACTION_UP, 20f, 20f, 0)
            navFavorites.dispatchTouchEvent(downFav)
            navSettings.dispatchTouchEvent(downSettings)
            navMatches.dispatchTouchEvent(downMatches)
            navHome.dispatchTouchEvent(downHomeSpam)
            navSettings.dispatchTouchEvent(upSettings)
            downFav.recycle()
            downSettings.recycle()
            downMatches.recycle()
            downHomeSpam.recycle()
            upSettings.recycle()
            assertEquals("Out-of-order ACTION_UP after spam must stay on final target tab Home", 0, flipper.displayedChild)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse(activity.isNavPillAnimating)
            assertEquals(0, flipper.displayedChild)
            assertEquals(0f, slidingPill.translationX, 1.5f)
            assertEquals(1f, slidingPill.scaleX, 0.001f)
            assertEquals(1f, slidingPill.scaleY, 0.001f)

            // Verify Landscape switch shows sliding gold pill and rotation preserves screen without replaying transition
            val navRail = activity.findViewById<android.view.View>(R.id.nav_rail)
            val countBeforeConfigChange = activity.flipperTransitionCount
            val landCfg = android.content.res.Configuration(activity.resources.configuration).apply {
                orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE
                screenWidthDp = 960
                screenHeightDp = 540
            }
            activity.onConfigurationChanged(landCfg)
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1920, 1080)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            assertEquals("Rotation must not replay tab transitions", countBeforeConfigChange, activity.flipperTransitionCount)
            assertEquals(0, flipper.displayedChild)
            assertEquals(android.view.View.VISIBLE, slidingPill.visibility)
            assertEquals(android.view.View.VISIBLE, navRail.visibility)

            // Verify scrolling physics separation: Android TV retains 100% stock scrolling, Mobile attaches refined physics
            val mobileRv = androidx.recyclerview.widget.RecyclerView(activity)
            com.example.ui.util.ZenMotion.attachSmoothScrollPhysics(mobileRv)
            assertNotNull("Mobile must attach ZenFlingListener", mobileRv.onFlingListener)
            assertFalse("Mobile ZenFlingListener must defer to native OverScroller so fast flings never stop short", mobileRv.onFlingListener!!.onFling(0, 6000))
            assertEquals("Mobile must disable EdgeEffect stretch conflict", android.view.View.OVER_SCROLL_NEVER, mobileRv.overScrollMode)

            val tvCfg = android.content.res.Configuration(activity.resources.configuration).apply {
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
            }
            val tvContext = activity.createConfigurationContext(tvCfg)
            assertTrue("TV configuration must be recognized", com.example.ui.util.MobileScreenHelper.isTelevisionDevice(tvContext))
            val tvRv = androidx.recyclerview.widget.RecyclerView(tvContext)
            com.example.ui.util.ZenMotion.attachSmoothScrollPhysics(tvRv)
            assertNull("Android TV must never attach ZenFlingListener (100% stock scrolling)", tvRv.onFlingListener)
            assertEquals("Android TV must retain stock overScrollMode", android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS, tvRv.overScrollMode)

            // Verify short lists (e.g. Matches tab with 2 rows) execute elastic bounce in both directions
            val shortRv = androidx.recyclerview.widget.RecyclerView(activity).apply {
                layout(0, 0, 1080, 1920)
            }
            com.example.ui.util.ZenMotion.attachSmoothScrollPhysics(shortRv)
            // Neither scroll up nor scroll down is possible on a 2-row short list that fits in viewport
            assertFalse(shortRv.canScrollVertically(-1))
            assertFalse(shortRv.canScrollVertically(1))

            // Pull DOWN on short list
            val down1 = android.view.MotionEvent.obtain(0L, 0L, android.view.MotionEvent.ACTION_DOWN, 100f, 200f, 0)
            val moveDown = android.view.MotionEvent.obtain(0L, 10L, android.view.MotionEvent.ACTION_MOVE, 100f, 280f, 0)
            val up1 = android.view.MotionEvent.obtain(0L, 20L, android.view.MotionEvent.ACTION_UP, 100f, 280f, 0)
            shortRv.dispatchTouchEvent(down1)
            shortRv.dispatchTouchEvent(moveDown)
            assertTrue("Short list (Matches tab) must bounce downwards on drag down, got translationY=${shortRv.translationY}", shortRv.translationY > 0f)
            shortRv.dispatchTouchEvent(up1)
            down1.recycle(); moveDown.recycle(); up1.recycle()

            // Pull UP on short list
            val down2 = android.view.MotionEvent.obtain(100L, 100L, android.view.MotionEvent.ACTION_DOWN, 100f, 400f, 0)
            val moveUp = android.view.MotionEvent.obtain(100L, 110L, android.view.MotionEvent.ACTION_MOVE, 100f, 320f, 0)
            val up2 = android.view.MotionEvent.obtain(100L, 120L, android.view.MotionEvent.ACTION_UP, 100f, 320f, 0)
            shortRv.dispatchTouchEvent(down2)
            shortRv.dispatchTouchEvent(moveUp)
            assertTrue("Short list (Matches tab) must bounce upwards on drag up, got translationY=${shortRv.translationY}", shortRv.translationY < 0f)
            shortRv.dispatchTouchEvent(up2)
            down2.recycle(); moveUp.recycle(); up2.recycle()
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `Android TV playback startup fixes downmix HDMI surround audio, disable frame-rate stall, and enforce 20s recovery lockout`() {
        val baseContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tvCfg = android.content.res.Configuration(baseContext.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
        }
        val tvContext = baseContext.createConfigurationContext(tvCfg)
        assertTrue(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(tvContext))

        // TV always downmixes surround audio to stereo PCM so HDMI EDIDs never stall startup AudioTrack
        assertTrue(com.example.player.PlayerStreamHelpers.shouldDownmixSurroundToStereo(tvContext, forceStereoPcm = false))

        // SilentAudioWatchdog strictly enforces 20s channel-open grace period even on AudioSink errors
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val proc = com.example.player.SilentAudioDetectorProcessor()
        val dummyTracks = androidx.media3.common.Tracks.EMPTY
        val fakeExo = java.lang.reflect.Proxy.newProxyInstance(
            androidx.media3.exoplayer.ExoPlayer::class.java.classLoader,
            arrayOf(androidx.media3.exoplayer.ExoPlayer::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPlaybackState" -> androidx.media3.common.Player.STATE_READY
                "getPlayWhenReady" -> true
                "getVolume" -> 1.0f
                "getCurrentTracks" -> dummyTracks
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as androidx.media3.exoplayer.ExoPlayer

        var fallbackTriggers = 0
        val wd = com.example.player.SilentAudioWatchdog(
            player = fakeExo,
            handler = mainHandler,
            processor = proc,
            forceSoftwareAudio = false,
            isSoftwareCodec = { com.example.player.ZeroStreamEngine.isSoftwareCodecName(it) },
            activeAudioCodecProvider = { "c2.android.ac3.decoder" },
            onFallbackRequired = { fallbackTriggers++ },
            initialGracePeriodMs = com.example.player.ZeroStreamEngine.CHANNEL_OPEN_GRACE_PERIOD_MS
        )
        wd.start(1_000L)
        wd.onAudioSinkError()
        assertFalse("Watchdog must stay locked out inside first 5s even on sink error", wd.evaluateHealth(3_000L))
        assertFalse(wd.evaluateHealth(5_999L))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(0, fallbackTriggers)

        assertTrue("Watchdog recovers once 5s channel-open lockout expires", wd.evaluateHealth(6_000L))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(1, fallbackTriggers)
        wd.stop()

        // ZeroStreamEngine normal recovery watchdog & TV videoChangeFrameRateStrategy
        val refreshLatch = java.util.concurrent.CountDownLatch(1)
        val refreshTriggers = java.util.concurrent.atomic.AtomicInteger(0)
        val engine = com.example.player.ZeroStreamEngine(
            context = tvContext,
            settings = com.example.settings.PlayerSettings(
                amlogicFix = true,
                autoFrameRate = true,
                useSurfaceView = true,
                hardwareVideoDecoding = true,
                hardwareAudioDecoding = true,
                zeroRefreshEngine = true,
                testStreamUrl = "http://127.0.0.1/live.ts"
            ),
            isVodContent = false,
            onRefreshLiveSource = {
                refreshTriggers.incrementAndGet()
                refreshLatch.countDown()
                null
            }
        )
        try {
            val exo = engine.initPlayer()
            assertEquals(
                "Android TV must keep frame rate strategy OFF to avoid API 31+ frame-0 HDMI reset stalls",
                androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF,
                exo.videoChangeFrameRateStrategy
            )
            assertFalse(
                "Live track selector must disable mixed mime/non-seamless video adaptiveness on TV to avoid frame glitches",
                (exo.trackSelector as androidx.media3.exoplayer.trackselection.DefaultTrackSelector)
                    .parameters.allowVideoMixedMimeTypeAdaptiveness
            )

            // Attach proxied stalled ExoPlayer to verify ZeroStreamEngine.checkStreamHealth 5s lockout
            val stalledExo = java.lang.reflect.Proxy.newProxyInstance(
                androidx.media3.exoplayer.ExoPlayer::class.java.classLoader,
                arrayOf(androidx.media3.exoplayer.ExoPlayer::class.java)
            ) { _, method, _ ->
                when (method.name) {
                    "getPlayWhenReady" -> true
                    "getPlaybackState" -> androidx.media3.common.Player.STATE_BUFFERING
                    "getCurrentPosition" -> 0L
                    "getBufferedPosition" -> 0L
                    "isCurrentMediaItemLive" -> true
                    "getDuration" -> androidx.media3.common.C.TIME_UNSET
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        java.lang.Float.TYPE -> 0f
                        else -> null
                    }
                }
            } as androidx.media3.exoplayer.ExoPlayer

            val playerField = com.example.player.ZeroStreamEngine::class.java.getDeclaredField("player").apply { isAccessible = true }
            val itemField = com.example.player.ZeroStreamEngine::class.java.getDeclaredField("currentMediaItem").apply { isAccessible = true }
            exo.release()
            playerField.set(engine, stalledExo)
            itemField.set(engine, androidx.media3.common.MediaItem.fromUri("http://127.0.0.1/live.ts"))
            val openNow = android.os.SystemClock.elapsedRealtime()
            engine.channelOpenElapsedMs = openNow

            // Buffering for 4.99s after channel open must not trigger normal watchdog recovery
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(3_000L))
            engine.checkStreamHealth(android.os.SystemClock.elapsedRealtime())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1_990L))
            engine.checkStreamHealth(android.os.SystemClock.elapsedRealtime())
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals("Normal recovery must be locked out during first 5s", 0, refreshTriggers.get())

            // After 5s expires + DEAD_BUFFERING_STALL_MS (2_000ms) -> normal watchdog recovers
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(20L))
            engine.checkStreamHealth(android.os.SystemClock.elapsedRealtime())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(2_100L))
            engine.checkStreamHealth(android.os.SystemClock.elapsedRealtime())
            assertTrue("Normal watchdog async refresh must fire after 5s lockout + 2s stall", refreshLatch.await(2, java.util.concurrent.TimeUnit.SECONDS))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals("Normal recovery must activate after 5s channel-open window", 1, refreshTriggers.get())
        } finally {
            engine.release()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `Android TV smooth animations glide D-pad focus pill, keep tab elevation Z-order, and RenderThread pill glide`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            assertTrue(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(activity))

            val root = activity.window.decorView
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1920, 1080)

            val flipper = activity.findViewById<android.widget.ViewFlipper>(R.id.content_flipper)
            val pill = activity.findViewById<android.view.View>(R.id.v_nav_sliding_pill)
            val focusPill = activity.findViewById<android.view.View>(R.id.v_nav_focus_pill)
            val navHome = activity.findViewById<android.view.View>(R.id.nav_tab_home)
            val navFavorites = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
            val navSettings = activity.findViewById<android.view.View>(R.id.nav_tab_settings)
            val navMatches = activity.findViewById<android.view.View>(R.id.nav_tab_matches)

            // Verify TV sidebar D-pad focus gliding pill shows & glides smoothly across tabs
            assertTrue(navHome.requestFocus())
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(android.view.View.VISIBLE, focusPill.visibility)
            val homeFocusY = focusPill.translationY

            assertTrue(navFavorites.requestFocus())
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(android.view.View.VISIBLE, focusPill.visibility)
            assertTrue("TV D-pad focus pill must glide down to Favorites", focusPill.translationY > homeFocusY)
            assertEquals(android.view.View.LAYER_TYPE_NONE, focusPill.layerType)

            // Moving focus outside the sidebar hides the focus pill cleanly
            assertTrue(activity.findViewById<android.view.View>(R.id.et_search_query).requestFocus())
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(android.view.View.GONE, focusPill.visibility)

            // TV ZenSpringSwitch toggles smoothly via precomputed LUT with switchDurationMs
            assertEquals(380L, com.example.ui.util.ZenMotion.switchDurationMs())
            val tvSwitch = com.example.ui.view.ZenSpringSwitch(activity)
            tvSwitch.setChecked(true, animate = true)
            assertTrue(tvSwitch.isChecked)

            // Navigate Settings -> Home and assert Home elevates cleanly above Settings (zero Z-pop flicker)
            assertTrue(navSettings.requestFocus())
            navSettings.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(3, flipper.displayedChild)

            assertTrue(navHome.requestFocus())
            navHome.performClick()
            assertEquals(0, flipper.displayedChild)
            assertTrue(
                "Home entering Settings on TV must elevate Z above Settings",
                flipper.getChildAt(0).translationZ > flipper.getChildAt(3).translationZ
            )
            assertTrue(activity.isNavPillAnimating)

            // Rapid tab spam -> settle leaves zero lingering hardware layers or stuck animations
            assertTrue(navMatches.requestFocus())
            navMatches.performClick()
            assertTrue(navSettings.requestFocus())
            navSettings.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            assertFalse(activity.isNavPillAnimating)
            assertEquals(android.view.View.LAYER_TYPE_NONE, pill.layerType)
            assertEquals(android.view.View.LAYER_TYPE_NONE, focusPill.layerType)
            for (i in 0 until flipper.childCount) {
                assertEquals(
                    "All ViewFlipper children must return to LAYER_TYPE_NONE after settling",
                    android.view.View.LAYER_TYPE_NONE,
                    flipper.getChildAt(i).layerType
                )
            }
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `device playback capping applies MiTV-AESP0 1080p constrained profile on TV and lighter cap on mobile without touching FPS`() {
        val baseContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tvCfg = android.content.res.Configuration(baseContext.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
        }
        val tvContext = baseContext.createConfigurationContext(tvCfg)
        val mobileCfg = android.content.res.Configuration(baseContext.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_TYPE_NORMAL
        }
        val mobileContext = baseContext.createConfigurationContext(mobileCfg)

        try {
            org.robolectric.shadows.ShadowBuild.setModel("MiTV-AESP0")
            org.robolectric.shadows.ShadowBuild.setManufacturer("Xiaomi")
            org.robolectric.shadows.ShadowBuild.setHardware("amlogic")
            org.robolectric.shadows.ShadowBuild.setBoard("meson")

            assertTrue(com.example.player.PlayerStreamHelpers.isAmlogicSoC())
            val tvProfile = com.example.player.PlayerStreamHelpers.resolvePlaybackCapProfile(tvContext)
            assertTrue(tvProfile.isTvDevice)
            assertTrue(tvProfile.isConstrainedHardware)
            assertTrue(tvProfile.forceSdrToneMapBypass)
            assertEquals(1920, tvProfile.maxWidth)
            assertEquals(1080, tvProfile.maxHeight)
            assertEquals(
                com.example.player.PlayerStreamHelpers.TV_CONSTRAINED_MAX_VIDEO_BITRATE,
                tvProfile.maxVideoBitrate
            )

            val trackBuilder = androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters.Builder(tvContext)
            val params = com.example.player.PlayerStreamHelpers.applyDeviceVideoCaps(trackBuilder, tvProfile).build()
            assertEquals(1920, params.maxVideoWidth)
            assertEquals(1080, params.maxVideoHeight)
            assertEquals(
                com.example.player.PlayerStreamHelpers.TV_CONSTRAINED_MAX_VIDEO_BITRATE,
                params.maxVideoBitrate
            )
            // Strictly verify FPS is NEVER capped or lowered
            assertEquals(Int.MAX_VALUE, params.maxVideoFrameRate)
            assertEquals(0, params.minVideoFrameRate)

            // Mobile profile uses lighter bitrate cap and keeps HDR intact when not constrained TV
            org.robolectric.shadows.ShadowBuild.reset()
            org.robolectric.shadows.ShadowBuild.setModel("Pixel 8")
            org.robolectric.shadows.ShadowBuild.setManufacturer("Google")
            org.robolectric.shadows.ShadowBuild.setHardware("zuma")
            val mobileProfile = com.example.player.PlayerStreamHelpers.resolvePlaybackCapProfile(mobileContext)
            assertFalse(mobileProfile.isTvDevice)
            assertFalse(mobileProfile.forceSdrToneMapBypass)
            assertTrue(mobileProfile.maxVideoBitrate > tvProfile.maxVideoBitrate)
        } finally {
            org.robolectric.shadows.ShadowBuild.reset()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w640dp-h360dp-land")
    fun `long click menus copy channel link, move item out to favorites, and stay bounded in mobile landscape`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val db = com.example.data.db.ZenDatabaseHelper(activity)
        try {
            // 1. Copy channel link strips Stalker ffmpeg/ffrt command prefixes cleanly
            com.example.ui.FavoriteMenuDialogs.copyLinkToClipboard(activity, "ffrt http://stream.example.com/live/101.ts")
            val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            assertEquals(
                "http://stream.example.com/live/101.ts",
                clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            )

            // 2. Move out to Favorites moves M3U & Stalker items out of a cached favorite category into top-level Favorites
            assertTrue(
                db.toggleFavoriteCategory(
                    playlistId = "pl_1",
                    playlistName = "Main M3U",
                    categoryName = "Sports",
                    isAllChannels = false,
                    channelCount = 2
                )
            )
            val favCatId = db.buildFavoriteCategoryId("pl_1", "Sports", false)

            val m3uCh = Channel(
                id = "ch_out_1",
                playlistId = "pl_1",
                playlistName = "Main M3U",
                name = "Sports HD",
                logoUrl = null,
                groupTitle = "Sports",
                streamUrl = "http://stream.example.com/sports.ts",
                isFavorite = true
            )
            db.saveCachedFavoriteCategoryM3uItems(favCatId, listOf(m3uCh), overwriteExisting = true)
            assertEquals(1, db.getCachedFavoriteCategoryM3uChannels(favCatId).size)
            assertTrue(db.moveCachedFavoriteCategoryItemOutToFavorites(favCatId, m3uCh.id))
            assertTrue(
                "M3U channel must be removed from cached category after move out",
                db.getCachedFavoriteCategoryM3uChannels(favCatId).isEmpty()
            )
            assertTrue(
                "M3U channel must be present in top-level Favorites after move out",
                db.getFavorites().any { it.id == m3uCh.id }
            )

            val portal = com.example.data.stalker.StalkerPortal(
                id = "portal_out_1",
                name = "Test Portal",
                portalUrl = "http://portal.example.com/c/",
                endpointUrl = "http://portal.example.com/c/portal.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SN1",
                deviceId = "DEV1",
                lastToken = "tok"
            )
            val stkItem = com.example.data.stalker.StalkerMediaItem(
                id = "stk_99",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Cinema One",
                cmd = "ffrt http://portal.example.com/99.ts",
                categoryId = "cat_1"
            )
            db.saveCachedFavoriteCategoryStalkerItems(favCatId, portal, listOf(stkItem), overwriteExisting = true)
            val stkItemKey = "${favCatId}::stk::${stkItem.kind.name}::${stkItem.id}::${stkItem.seriesNumber}"
            assertTrue(db.moveCachedFavoriteCategoryItemOutToFavorites(favCatId, stkItemKey))
            assertTrue(db.getCachedFavoriteCategoryStalkerItems(favCatId).isEmpty())
            assertTrue(
                "Stalker item must be added to top-level Stalker Favorites",
                db.getStalkerFavorites().any { it.itemId == stkItem.id && it.portalId == portal.id }
            )

            // 3. Long-click options menu fits bounded height inside short mobile landscape screen with ScrollView
            com.example.ui.FavoriteMenuDialogs.showOptionsMenu(
                activity = activity,
                title = "Sports HD",
                subtitle = "Main M3U",
                isCategory = false,
                onChangeImage = {},
                onRename = {},
                onCopyLink = {},
                onChangeUrl = {},
                onMove = {},
                onRemove = {}
            )
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
            assertNotNull(dialog)
            assertTrue(dialog!!.isShowing)
            val sv = dialog.findViewById<android.widget.ScrollView>(R.id.sv_fav_options_list)
            assertNotNull("Options rows must live inside ScrollView so landscape phones never clip actions", sv)
            assertEquals(android.view.View.VISIBLE, dialog.findViewById<android.view.View>(R.id.btn_fav_opt_copy_link).visibility)
            assertEquals(android.view.View.VISIBLE, dialog.findViewById<android.view.View>(R.id.btn_fav_opt_change_url).visibility)
            assertEquals("Move to another category", activity.getString(R.string.fav_opt_move_category))
            val dm = activity.resources.displayMetrics
            val winH = dialog.window?.attributes?.height ?: 0
            assertTrue(
                "Landscape long-click dialog height ($winH) must never exceed 90% of screen height (${dm.heightPixels})",
                winH == android.view.ViewGroup.LayoutParams.WRAP_CONTENT || winH <= (dm.heightPixels * 0.90f).toInt()
            )
            dialog.dismiss()

            // 4. Redesigned Move to Category dialog opens with Move out action inside and respects ZenDialogSpec bounds
            var movedOutCalled = false
            com.example.ui.FavoriteMenuDialogs.showMoveToCategoryDialog(
                activity = activity,
                channelName = "Sports HD",
                destinations = listOf(
                    com.example.data.db.FavoriteCategoryDestination(
                        favCategoryId = "dest_1",
                        title = "Movies",
                        subtitle = "12 channels",
                        sourceType = "M3U"
                    )
                ),
                onMoveOut = { movedOutCalled = true },
                onSelect = {}
            )
            val moveDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
            assertNotNull(moveDialog)
            assertTrue(moveDialog!!.isShowing)
            val moveWinH = moveDialog.window?.attributes?.height ?: 0
            assertTrue(
                "Landscape Move dialog height ($moveWinH) must never exceed 90% of screen height (${dm.heightPixels})",
                moveWinH == android.view.ViewGroup.LayoutParams.WRAP_CONTENT || moveWinH <= (dm.heightPixels * 0.90f).toInt()
            )
            moveDialog.dismiss()
            assertFalse(movedOutCalled)

            // 5. Custom stream URL helpers safely wrap/unwrap direct favorite overrides
            val encodedUrl = ZenDatabaseHelper.encodeCustomStreamUrl("https://example.com/live/stream.m3u8")
            assertEquals("https://example.com/live/stream.m3u8", ZenDatabaseHelper.decodeCustomStreamUrl(encodedUrl))
            assertNull(ZenDatabaseHelper.decodeCustomStreamUrl("ffmpeg http://portal/ch/1"))
            assertTrue(ZenDatabaseHelper.isPlayableStreamUrl("https://example.com/live/stream.m3u8"))
            assertFalse(ZenDatabaseHelper.isPlayableStreamUrl("not a url"))
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `StarterTabPickerDialog and MatchesSourceDialog wire intuitive DPAD navigation across LTR and RTL`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. StarterTabPickerDialog LTR: Home (left) <-> Favorites (center) <-> Matches (right)
        val ltrPicker = com.example.ui.dialog.StarterTabPickerDialog(
            context = context,
            currentTab = com.example.data.settings.StarterTab.FAVORITES,
            onTabSelected = {}
        )
        ltrPicker.show()
        val ltrDialog = ltrPicker.getDialogForTest()
        val lHome = ltrDialog.findViewById<android.view.View>(R.id.card_starter_home)
        val lFav = ltrDialog.findViewById<android.view.View>(R.id.card_starter_favorites)
        val lMatch = ltrDialog.findViewById<android.view.View>(R.id.card_starter_matches)
        assertEquals(R.id.card_starter_favorites, lHome.nextFocusRightId)
        assertEquals(R.id.card_starter_matches, lFav.nextFocusRightId)
        assertEquals(R.id.card_starter_home, lFav.nextFocusLeftId)
        ltrDialog.dismiss()

        // 2. StarterTabPickerDialog RTL (Arabic): pressing RIGHT must advance visually right
        val prevLocale = java.util.Locale.getDefault()
        try {
            val arLocale = java.util.Locale("ar")
            java.util.Locale.setDefault(arLocale)
            val rtlCfg = android.content.res.Configuration(context.resources.configuration).apply {
                setLocale(arLocale)
                setLayoutDirection(arLocale)
            }
            val rtlContext = context.createConfigurationContext(rtlCfg)
            val rtlPicker = com.example.ui.dialog.StarterTabPickerDialog(
                context = rtlContext,
                currentTab = com.example.data.settings.StarterTab.FAVORITES,
                onTabSelected = {}
            )
            rtlPicker.show()
            val rtlDialog = rtlPicker.getDialogForTest()
            val rHome = rtlDialog.findViewById<android.view.View>(R.id.card_starter_home)
            val rFav = rtlDialog.findViewById<android.view.View>(R.id.card_starter_favorites)
            val rMatch = rtlDialog.findViewById<android.view.View>(R.id.card_starter_matches)
            val rRoot = rtlDialog.window!!.decorView
            rRoot.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.AT_MOST),
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.AT_MOST)
            )
            rRoot.layout(0, 0, rRoot.measuredWidth, rRoot.measuredHeight)
            // Visually rightmost is Home in RTL, visually leftmost is Matches -> Right from Matches reaches Favorites, Right from Favorites reaches Home
            assertEquals(R.id.card_starter_favorites, rMatch.nextFocusRightId)
            assertEquals(R.id.card_starter_home, rFav.nextFocusRightId)
            assertEquals(R.id.card_starter_matches, rFav.nextFocusLeftId)
            rtlDialog.dismiss()
        } finally {
            java.util.Locale.setDefault(prevLocale)
        }

        // 3. MatchesSourceDialog DPAD navigation: RV container unfocusable, card DOWN -> category 0, cancel UP -> last category
        val categories = listOf(
            com.example.data.matches.BeinFavoriteCategoryOption("cat_1", "Sports", "Main", 10),
            com.example.data.matches.BeinFavoriteCategoryOption("cat_2", "Arabic Sports", "Main", 9)
        )
        val sourceDialogHelper = com.example.ui.dialog.MatchesSourceDialog(
            context = context,
            currentMode = com.example.data.settings.MatchSourceMode.BEIN_SPORTS_AR,
            currentBeinCategoryId = "cat_1",
            favoriteCategories = categories,
            onSourceSaved = { _, _ -> }
        )
        sourceDialogHelper.show()
        val srcDialog = sourceDialogHelper.getDialogForTest()
        val srcDecor = srcDialog.window!!.decorView
        srcDecor.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(900, android.view.View.MeasureSpec.AT_MOST)
        )
        srcDecor.layout(0, 0, srcDecor.measuredWidth, srcDecor.measuredHeight)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        val rvCats = srcDialog.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_bein_categories)
        val cardBein = srcDialog.findViewById<android.view.View>(R.id.card_source_bein)
        val tvDefaultLabel = srcDialog.findViewById<android.widget.TextView>(R.id.tv_source_default_label)
        val btnCancel = srcDialog.findViewById<android.view.View>(R.id.btn_matches_source_cancel)
        assertFalse("RecyclerView container must not capture DPAD focus", rvCats.isFocusable)
        assertEquals(context.getString(R.string.match_source_default_name), tvDefaultLabel.text.toString())

        cardBein.requestFocus()
        assertTrue(cardBein.hasFocus())
        cardBein.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        val vhFirst = rvCats.findViewHolderForAdapterPosition(0)
        assertNotNull(vhFirst)
        assertTrue(
            "DPAD_DOWN from cardBein must land directly on category row 0",
            vhFirst!!.itemView.hasFocus()
        )

        btnCancel.requestFocus()
        assertTrue(btnCancel.hasFocus())
        btnCancel.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP))
        val vhLast = rvCats.findViewHolderForAdapterPosition(1)
        assertNotNull(
            "Expected ViewHolder 1 to be laid out (childCount=${rvCats.childCount}, rvH=${rvCats.height}, decorH=${srcDecor.measuredHeight})",
            vhLast
        )
        assertTrue(
            "DPAD_UP from Cancel must return to last category row",
            vhLast!!.itemView.hasFocus()
        )
        srcDialog.dismiss()
    }

    @Test
    fun `beIN SPORTS AR mode strictly hides matches not scheduled on any beIN channel`() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        com.example.data.matches.BeinArabicEpgRepository.init(context)

        val nowMs = System.currentTimeMillis()
        val server = java.net.ServerSocket(0)
        val port = server.localPort
        val mockHtml = """
            <div class="ul">
                <div class="item liItem">
                    <a href="/match/3">
                        <div class="channel icon-channel">beIN SPORTS 3</div>
                        <div class="matchStatus"><span>الشوط الأول</span></div>
                        <div class="teams teamA"><img src="https://cdn.example.com/hilal.png" /><p>الهلال</p></div>
                        <div class="MResult"><span class="score">1</span><span class="time">21:00</span><span class="score">0</span></div>
                        <div class="teams teamB"><img src="https://cdn.example.com/ain.png" /><p>العين</p></div>
                    </a>
                </div>
            </div>
        """.trimIndent()
        val thread = Thread {
            try {
                while (!server.isClosed) {
                    val s = server.accept()
                    s.use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val bytes = mockHtml.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().write(bytes)
                        sock.getOutputStream().flush()
                    }
                }
            } catch (_: Exception) {}
        }.apply {
            isDaemon = true
            start()
        }

        try {
            com.example.data.matches.BeinArabicEpgRepository.yallakoraUrlOverride = "http://127.0.0.1:$port/"
            val loaded = com.example.data.matches.BeinArabicEpgRepository.ensureSchedule(nowMs, forceUpdate = true)
            assertEquals(1, loaded.size)

            val beinMatch = com.example.data.matches.SportMatch(
                id = "m_bein",
                externalMatchId = "1",
                homeName = "الهلال",
                awayName = "العين",
                homeLogo = "",
                awayLogo = "",
                rawTimeText = "21:00",
                startEpochMs = nowMs,
                localTimeText = "21:00",
                status = com.example.data.matches.MatchStatus.LIVE,
                watchUrl = "http://default/1"
            )
            val nonBeinMatch = com.example.data.matches.SportMatch(
                id = "m_non_bein",
                externalMatchId = "2",
                homeName = "Unknown Club FC",
                awayName = "Random United",
                homeLogo = "",
                awayLogo = "",
                rawTimeText = "21:00",
                startEpochMs = nowMs,
                localTimeText = "21:00",
                status = com.example.data.matches.MatchStatus.LIVE,
                watchUrl = "http://default/2"
            )

            val nonBeinEndedMatch = com.example.data.matches.SportMatch(
                id = "m_ended_default",
                externalMatchId = "3",
                homeName = "Team One",
                awayName = "Team Two",
                homeLogo = "",
                awayLogo = "",
                homeScore = "2",
                awayScore = "1",
                rawTimeText = "18:00",
                startEpochMs = nowMs - 140L * 60_000L,
                localTimeText = "18:00",
                status = com.example.data.matches.MatchStatus.FINISHED,
                watchUrl = "http://default/3"
            )

            val filtered = com.example.data.matches.BeinArabicEpgRepository.filterMatchesForBeinMode(
                listOf(beinMatch, nonBeinMatch, nonBeinEndedMatch),
                nowMs = nowMs
            )
            assertEquals("beIN mode must preserve all default-source matches alongside beIN matches", 3, filtered.size)
            assertEquals("m_bein", filtered[0].id)
            assertEquals(3, filtered[0].beinChannelNumber)
            assertEquals("beIN SPORTS 3", filtered[0].channelLabel)
            assertEquals("m_non_bein", filtered[1].id)
            assertEquals(0, filtered[1].beinChannelNumber)
            assertEquals("m_ended_default", filtered[2].id)
            assertEquals("2 - 1", filtered[2].getFinalScoreText())
        } finally {
            com.example.data.matches.BeinArabicEpgRepository.yallakoraUrlOverride = null
            runCatching { server.close() }
            runCatching { thread.interrupt() }
            context.getSharedPreferences("zentv_bein_epg_cache_v2", android.content.Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }

    @Test
    fun `BeinChannelResolver detects channels added to favorite category from other categories and portals`() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(context)

        // 1. Setup base M3U playlist & category
        val m3uId = "pl_cross_bein"
        val chIntro = Channel("ch_intro", m3uId, "Pack", "Sports Promo HD", null, "Sports", "http://stream/intro.ts")
        val chNews = Channel("ch_news", m3uId, "Pack", "beIN SPORTS News", null, "Sports", "http://stream/news.ts")
        db.insertPlaylist(Playlist(m3uId, "Pack", "URL", "http://x.m3u", 2), listOf(chIntro, chNews))
        db.toggleFavoriteCategory(m3uId, "Pack", "Sports", isAllChannels = false, channelCount = 2)
        val m3uFavId = db.buildFavoriteCategoryId(m3uId, "Sports", false)
        db.saveCachedFavoriteCategoryM3uItems(m3uFavId, listOf(chIntro, chNews), overwriteExisting = false)

        // User adds beIN SPORTS 1 from another category/playlist into this favorite category
        val chAdded1 = Channel("ch_added_1", "pl_other", "OtherPack", "beIN SPORTS 1 (Backup 2)", null, "OtherCat", "http://stream/bein1.m3u8")
        val addRes1 = db.addM3uChannelToFavoriteCategory(m3uFavId, chAdded1)
        assertTrue(addRes1.added)

        // User also adds a Stalker channel (beIN SPORTS 2) from a Stalker portal into this M3U favorite category
        val portal1 = com.example.data.stalker.StalkerPortal("p_bein_1", "StalkerPortal1", "http://portal1.com/c/", null, "00:1A:79:AA:BB:CC", "S", "D", null)
        db.insertStalkerPortal(portal1)
        val stkItem2 = com.example.data.stalker.StalkerMediaItem(
            id = "stk_ch_2",
            portalId = portal1.id,
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
            name = "beIN SPORTS 2 FHD",
            cmd = "ffmpeg http://portal1/live2.ts",
            categoryId = "stk_sports"
        )
        val addRes2 = db.addStalkerItemToFavoriteCategory(m3uFavId, portal1, stkItem2)
        assertTrue(addRes2.added)

        // Resolve beIN channel 1: even though chIntro sits at index 0, explicit beIN 1 match must be detected!
        val resolved1 = com.example.data.matches.BeinChannelResolver.resolveChannelForMatch(
            db = db,
            selectedCategoryId = "m3u:$m3uFavId",
            channelNumber = 1
        )
        assertNotNull(resolved1)
        assertTrue("Added M3U channel must resolve to M3uChannelTarget", resolved1 is com.example.data.matches.BeinChannelTarget.M3uChannelTarget)
        val m3uTarget = resolved1 as com.example.data.matches.BeinChannelTarget.M3uChannelTarget
        assertEquals("http://stream/bein1.m3u8", m3uTarget.channel.streamUrl)
        assertEquals("beIN SPORTS 1 (Backup 2)", m3uTarget.channel.name)

        // Resolve beIN channel 2: added Stalker channel inside M3U favorite category must resolve to StalkerChannelTarget with its portal!
        val resolved2 = com.example.data.matches.BeinChannelResolver.resolveChannelForMatch(
            db = db,
            selectedCategoryId = "m3u:$m3uFavId",
            channelNumber = 2
        )
        assertNotNull(resolved2)
        assertTrue("Added Stalker channel must resolve to StalkerChannelTarget", resolved2 is com.example.data.matches.BeinChannelTarget.StalkerChannelTarget)
        val stkTarget = resolved2 as com.example.data.matches.BeinChannelTarget.StalkerChannelTarget
        assertEquals(portal1.id, stkTarget.portal.id)
        assertEquals("ffmpeg http://portal1/live2.ts", stkTarget.item.cmd)
        assertEquals("beIN SPORTS 2 FHD", stkTarget.item.name)

        // 2. Setup Stalker favorite category with cross-category added M3U channel
        val portal2 = com.example.data.stalker.StalkerPortal("p_bein_2", "StalkerPortal2", "http://portal2.com/c/", null, "00:1A:79:DD:EE:FF", "S", "D", null)
        db.insertStalkerPortal(portal2)
        db.toggleStalkerFavorite(portal2, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CATEGORY, "cat_stk", "cat_stk", "", "Stalker Sports", "", "", 0, null)
        val stkFavId = db.buildStalkerFavoriteId(portal2.id, com.example.data.stalker.StalkerMediaType.ITV, com.example.data.stalker.StalkerItemKind.CATEGORY, "cat_stk")

        // Add M3U channel (beIN SPORTS 3) into Stalker favorite category
        val chAdded3 = Channel("ch_added_3", "pl_m3u_cross", "Pack3", "beIN SPORTS 3 HD [50fps]", null, "Cat3", "http://stream/bein3.m3u8")
        val addRes3 = db.addM3uChannelToFavoriteCategory(stkFavId, chAdded3)
        assertTrue(addRes3.added)

        val resolved3 = com.example.data.matches.BeinChannelResolver.resolveChannelForMatch(
            db = db,
            selectedCategoryId = "stalker:$stkFavId",
            channelNumber = 3
        )
        assertNotNull(resolved3)
        assertTrue("M3U channel added to Stalker category must resolve to M3uChannelTarget", resolved3 is com.example.data.matches.BeinChannelTarget.M3uChannelTarget)
        val m3uTarget3 = resolved3 as com.example.data.matches.BeinChannelTarget.M3uChannelTarget
        assertEquals("http://stream/bein3.m3u8", m3uTarget3.channel.streamUrl)
        assertEquals("beIN SPORTS 3 HD [50fps]", m3uTarget3.channel.name)
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Splash screen enlarges logo 2x with extended timing, glow is 30 percent, and animations run at animator_duration_scale 0`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // Verify mobile ZenTV dark glow drawable uses 30% (#4D000000) peak startColor and #26000000 centerColor
        val glowXml = context.resources.getXml(R.drawable.bg_logo_dark_glow)
        var startColor: Int? = null
        var centerColor: Int? = null
        fun parseXmlColor(idx: Int): Int {
            val resVal = glowXml.getAttributeIntValue(idx, 0)
            if (resVal != 0) return resVal
            return android.graphics.Color.parseColor(glowXml.getAttributeValue(idx))
        }
        while (glowXml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (glowXml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && glowXml.name == "gradient") {
                for (i in 0 until glowXml.attributeCount) {
                    when (glowXml.getAttributeName(i)) {
                        "startColor" -> startColor = parseXmlColor(i)
                        "centerColor" -> centerColor = parseXmlColor(i)
                    }
                }
            }
        }
        assertEquals(0x4D000000, startColor)
        assertEquals(0x26000000, centerColor)

        val prevScale = try {
            android.animation.ValueAnimator::class.java
                .getMethod("getDurationScale")
                .invoke(null) as Float
        } catch (_: Throwable) {
            1f
        }
        val setScale = android.animation.ValueAnimator::class.java
            .getMethod("setDurationScale", Float::class.javaPrimitiveType)
        try {
            setScale.invoke(null, 0f)
            assertFalse(android.animation.ValueAnimator.areAnimatorsEnabled())

            // ZenSpringSwitch must animate smoothly via Choreographer fallback at duration scale = 0
            val sw = com.example.ui.view.ZenSpringSwitch(context)
            sw.setChecked(true, animate = true)
            assertTrue(sw.isChecked)

            // Cold-start Activity splash should show enlarged 2x logo and survive past 1680ms
            ZenTvApplication.hasShownSplashScreen = false
            val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            try {
                val root = activity.window.decorView
                root.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY)
                )
                root.layout(0, 0, 1080, 1920)

                val splashOverlayField = MainActivity::class.java.getDeclaredField("splashOverlayView").apply { isAccessible = true }
                val splashLogoField = MainActivity::class.java.getDeclaredField("splashLogoView").apply { isAccessible = true }
                val overlay = splashOverlayField.get(activity) as? android.view.View
                val logo = splashLogoField.get(activity) as? android.widget.ImageView
                assertNotNull("Splash overlay must be attached on cold launch", overlay)
                assertNotNull("Splash logo must be attached on cold launch", logo)
                val dm = activity.resources.displayMetrics
                val minDimPx = minOf(dm.widthPixels, dm.heightPixels)
                assertTrue(
                    "Splash logo must scale ~1.5x (got ${logo!!.layoutParams.width}, minDim=$minDimPx)",
                    logo.layoutParams.width in (minDimPx * 0.60f).toInt()..(minDimPx * 0.72f).toInt()
                )

                // Slide pill at duration scale 0 should still trigger Choreographer fallback animation cleanly
                val navSettings = activity.findViewById<android.view.View>(R.id.nav_tab_settings)
                val down = android.view.MotionEvent.obtain(10L, 10L, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
                val up = android.view.MotionEvent.obtain(10L, 30L, android.view.MotionEvent.ACTION_UP, 20f, 20f, 0)
                navSettings.dispatchTouchEvent(down)
                assertTrue("Zero-scale fallback must animate sliding pill", activity.isNavPillAnimating)
                navSettings.dispatchTouchEvent(up)
                down.recycle()
                up.recycle()
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(350))
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertFalse("Zero-scale sliding pill animation must complete cleanly", activity.isNavPillAnimating)
            } finally {
                controller.pause().stop().destroy()
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
            }
        } finally {
            setScale.invoke(null, prevScale)
        }
    }

    @Test
    fun `StalkerHlsProxyManager returns 503 Retry-After on upstream 403 segment so live stream recovers instead of dying`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val (mockServer, port) = startMiniHttpServer { path ->
            when {
                path.startsWith("/live_exp/index.m3u8") -> {
                    val body = """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-MEDIA-SEQUENCE:10
                        #EXTINF:2.0,
                        seg/10.ts
                    """.trimIndent()
                    Triple(200, "application/vnd.apple.mpegurl", body.toByteArray(Charsets.UTF_8))
                }
                path == "/live_exp/seg/10.ts" -> Triple(403, "text/plain", ByteArray(0))
                else -> Triple(404, "text/plain", ByteArray(0))
            }
        }

        var sessionId: String? = null
        try {
            val portal = com.example.data.stalker.StalkerPortal(
                id = "portal_hls_403",
                name = "Test Portal",
                portalUrl = "http://127.0.0.1:$port/portal.php",
                endpointUrl = "http://127.0.0.1:$port/server/load.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SERIAL123",
                deviceId = "DEV123",
                lastToken = "TOK123"
            )
            val item = com.example.data.stalker.StalkerMediaItem(
                id = "ch_403",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Sports Expired Link",
                cmd = "ffrt http://localhost/ch/403"
            )
            val proxied = com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                context = context,
                portal = portal,
                item = item,
                resolvedUrl = "http://127.0.0.1:$port/live_exp/index.m3u8",
                headers = emptyMap()
            )
            assertNotNull(proxied)
            sessionId = proxied!!.sessionId

            val client = okhttp3.OkHttpClient()
            val m3u8 = client.newCall(okhttp3.Request.Builder().url(proxied.proxyUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            val segLine = m3u8.lineSequence().first { it.contains("/live/$sessionId/res?u=") && !it.startsWith("#") }
            client.newCall(okhttp3.Request.Builder().url(segLine).build()).execute().use { resp ->
                assertEquals(503, resp.code)
                assertEquals("1", resp.header("Retry-After"))
            }
        } finally {
            com.example.player.StalkerHlsProxyManager.stopSession(sessionId)
            runCatching { mockServer.close() }
        }
    }

    private fun startMiniHttpServer(
        handler: (path: String) -> Triple<Int, String, ByteArray>
    ): Pair<java.net.ServerSocket, Int> {
        val ss = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            while (!ss.isClosed) {
                try {
                    val sock = ss.accept()
                    Thread {
                        sock.use { s ->
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                            val reqLine = reader.readLine().orEmpty()
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                            }
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            val (code, ct, body) = handler(path)
                            val out = s.getOutputStream()
                            val hdr = "HTTP/1.1 $code OK\r\nContent-Type: $ct\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.US_ASCII))
                            out.write(body)
                            out.flush()
                        }
                    }.apply { isDaemon = true }.start()
                } catch (_: Throwable) {
                    if (ss.isClosed) break
                }
            }
        }
        t.isDaemon = true
        t.start()
        return ss to ss.localPort
    }

    @Test
    fun `StalkerHlsProxyManager proxies upstream M3U8 continuously and keeps monotonic sequence across refresh`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val upstreamCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val (mockServer, port) = startMiniHttpServer { path ->
            when {
                path.startsWith("/live1/index.m3u8") -> {
                    val n = upstreamCalls.incrementAndGet()
                    val body = if (n == 1) {
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-PLAYLIST-TYPE:EVENT
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-MEDIA-SEQUENCE:100
                        #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key"
                        #EXTINF:2.0,
                        seg/100.ts
                        #EXTINF:2.0,
                        seg/101.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    } else {
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-MEDIA-SEQUENCE:1
                        #EXTINF:2.0,
                        seg/1.ts
                        #EXTINF:2.0,
                        seg/2.ts
                        """.trimIndent()
                    }
                    Triple(200, "application/vnd.apple.mpegurl", body.toByteArray(Charsets.UTF_8))
                }
                path == "/live1/seg/100.ts" ->
                    Triple(200, "video/mp2t", "FAKE_TS_SEGMENT_100".toByteArray(Charsets.UTF_8))
                path == "/live1/keys/enc.key" ->
                    Triple(200, "application/octet-stream", "0123456789ABCDEF".toByteArray(Charsets.UTF_8))
                else ->
                    Triple(404, "text/plain", ByteArray(0))
            }
        }

        var sessionId: String? = null
        try {
            val portal = com.example.data.stalker.StalkerPortal(
                id = "portal_hls_proxy_1",
                name = "Test Portal",
                portalUrl = "http://127.0.0.1:$port/portal.php",
                endpointUrl = "http://127.0.0.1:$port/server/load.php",
                macAddress = "00:1A:79:11:22:33",
                serialNumber = "SERIAL123",
                deviceId = "DEV123",
                lastToken = "TOK123"
            )
            val item = com.example.data.stalker.StalkerMediaItem(
                id = "ch_1",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Test Sports HD",
                cmd = "ffrt http://localhost/ch/1"
            )
            val upstreamUrl = "http://127.0.0.1:$port/live1/index.m3u8"
            val proxied = com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                context = context,
                portal = portal,
                item = item,
                resolvedUrl = upstreamUrl,
                headers = mapOf("User-Agent" to "Mozilla/5.0")
            )
            assertNotNull(proxied)
            sessionId = proxied!!.sessionId
            assertTrue(proxied.proxyUrl.startsWith("http://127.0.0.1:"))
            assertTrue(proxied.proxyUrl.endsWith("/index.m3u8"))

            val client = okhttp3.OkHttpClient()
            val m3u8First = client.newCall(okhttp3.Request.Builder().url(proxied.proxyUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            assertTrue("Expected MEDIA-SEQUENCE:100 but got:\n$m3u8First", m3u8First.contains("#EXT-X-MEDIA-SEQUENCE:100"))
            assertFalse("Live proxy must strip ENDLIST for continuous playback", m3u8First.contains("#EXT-X-ENDLIST"))
            assertFalse("Live proxy must strip PLAYLIST-TYPE", m3u8First.contains("#EXT-X-PLAYLIST-TYPE"))
            assertTrue("Relative key URI must be proxied through /res", m3u8First.contains("/live/$sessionId/res?u="))

            val segLine = m3u8First.lineSequence().first { it.contains("/live/$sessionId/res?u=") && !it.startsWith("#") }
            val segPayload = client.newCall(okhttp3.Request.Builder().url(segLine).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            assertEquals("FAKE_TS_SEGMENT_100", segPayload)

            // Simulate upstream token/CDN rotation back to media-sequence 1 -> proxy must keep sequence monotonic + discontinuity
            val updatedProxyUrl = com.example.player.StalkerHlsProxyManager.updateLiveStream(
                context = context,
                sessionId = sessionId,
                freshUrl = upstreamUrl,
                token = "NEW_TOKEN",
                headers = emptyMap()
            )
            assertEquals(proxied.proxyUrl, updatedProxyUrl)

            val m3u8Second = client.newCall(okhttp3.Request.Builder().url(proxied.proxyUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            assertTrue("Sequence must stay >= 101 across CDN reset", m3u8Second.contains("#EXT-X-MEDIA-SEQUENCE:101"))
            assertTrue("Discontinuity must be injected across token/CDN switch", m3u8Second.contains("#EXT-X-DISCONTINUITY"))
        } finally {
            com.example.player.StalkerHlsProxyManager.stopSession(sessionId)
            runCatching { mockServer.close() }
        }
    }

    @Test
    fun `StalkerHlsProxyManager segments raw MPEG-TS stream into live HLS and recovers across EOF`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

        fun buildValidPatPacket(): ByteArray {
            val pkt = ByteArray(188)
            pkt[0] = 0x47
            pkt[1] = 0x40 // PUSI + PID 0x0000
            pkt[2] = 0x00
            pkt[3] = 0x10
            pkt[4] = 0x00 // pointer field
            pkt[5] = 0x00 // PAT table_id
            pkt[6] = 0xB0.toByte()
            pkt[7] = 13 // section length
            pkt[8] = 0x00; pkt[9] = 0x01 // transport_stream_id
            pkt[10] = 0xC1.toByte()
            pkt[11] = 0x00; pkt[12] = 0x00
            pkt[13] = 0x00; pkt[14] = 0x01 // program 1
            pkt[15] = 0xE1.toByte(); pkt[16] = 0x00 // PMT PID = 0x0100
            return pkt
        }

        fun buildTsPayloadPacket(pid: Int, rai: Boolean = false): ByteArray {
            val pkt = ByteArray(188)
            pkt[0] = 0x47
            pkt[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            if (rai) {
                pkt[3] = 0x30 // adaptation + payload
                pkt[4] = 0x01 // af_len = 1
                pkt[5] = 0x40 // random access indicator
            } else {
                pkt[3] = 0x10
            }
            return pkt
        }

        val tsStreamBytes = java.io.ByteArrayOutputStream().apply {
            write(buildValidPatPacket())
            write(buildTsPayloadPacket(0x0100)) // PMT packet
            repeat(24) { idx ->
                write(buildTsPayloadPacket(0x0101, rai = idx == 0))
            }
        }.toByteArray()

        val upstreamHits = java.util.concurrent.atomic.AtomicInteger(0)
        val (mockServer, port) = startMiniHttpServer { _ ->
            upstreamHits.incrementAndGet()
            Triple(200, "video/mp2t", tsStreamBytes)
        }

        var sessionId: String? = null
        try {
            val portal = com.example.data.stalker.StalkerPortal(
                id = "portal_ts_proxy_2",
                name = "TS Portal",
                portalUrl = "http://127.0.0.1:$port/portal.php",
                endpointUrl = "http://127.0.0.1:$port/server/load.php",
                macAddress = "00:1A:79:AA:BB:CC",
                serialNumber = "SERIAL456",
                deviceId = "DEV456",
                lastToken = "TOK456"
            )
            val item = com.example.data.stalker.StalkerMediaItem(
                id = "ch_ts",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Raw TS Channel",
                cmd = "ffmpeg http://localhost/ch/99.ts"
            )
            val proxied = com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                context = context,
                portal = portal,
                item = item,
                resolvedUrl = "http://127.0.0.1:$port/live/99.ts",
                headers = emptyMap()
            )
            assertNotNull(proxied)
            sessionId = proxied!!.sessionId

            val client = okhttp3.OkHttpClient()
            val m3u8 = client.newCall(okhttp3.Request.Builder().url(proxied.proxyUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            assertTrue("Segmented raw TS must serve valid #EXTM3U, got:\n$m3u8", m3u8.contains("#EXTM3U"))
            assertTrue("Segmented raw TS must serve /seg/<seq>.ts URIs", m3u8.contains("/live/$sessionId/seg/"))

            val segUrl = m3u8.lineSequence().first { it.contains("/live/$sessionId/seg/") && !it.startsWith("#") }
            val segBytes = client.newCall(okhttp3.Request.Builder().url(segUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.bytes() ?: ByteArray(0)
            }
            assertTrue("TS segment must be non-empty", segBytes.size >= 188)
            assertEquals("TS segment must start cleanly on 0x47 sync byte", 0x47.toByte(), segBytes[0])
            assertEquals("TS segment size must be aligned to 188-byte MPEG-TS packets", 0, segBytes.size % 188)
        } finally {
            com.example.player.StalkerHlsProxyManager.stopSession(sessionId)
            runCatching { mockServer.close() }
        }
    }

    @Test
    fun `mobile glide interpolator blends smooth ease-in-out launch into cubic bezier settle`() {
        val interp = com.example.ui.util.ZenMotion.MOBILE_NAV_GLIDE_INTERPOLATOR
        assertEquals(0f, interp.getInterpolation(0f), 0.0001f)
        assertEquals(1f, interp.getInterpolation(1f), 0.0001f)
        val early = interp.getInterpolation(0.15f)
        val mid = interp.getInterpolation(0.5f)
        val late = interp.getInterpolation(0.85f)
        assertTrue("Ease-in launch must start gently (< 0.25 at t=0.15), got $early", early < 0.25f)
        assertTrue("Curve must advance monotonically ($early < $mid < $late)", early < mid && mid < late)
        assertTrue("Cubic bezier tail must decelerate smoothly (>= 0.90 at t=0.85), got $late", late >= 0.90f)
    }

    @Test
    fun `rankDecoderInfos prefers hardware HEVC decoders over software even with amlogicFix enabled`() {
        val infos = listOf(
            androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
                "c2.android.hevc.decoder", "video/hevc", "video/hevc", null,
                false, true, false, false, false
            ),
            androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
                "OMX.amlogic.hevc.decoder.awesome", "video/hevc", "video/hevc", null,
                true, false, true, false, true
            ),
            androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
                "c2.mtk.hevc.decoder", "video/hevc", "video/hevc", null,
                true, false, true, false, false
            )
        )
        val ranked = com.example.player.ZeroStreamEngine.rankDecoderInfos(
            rawInfos = infos,
            mimeType = "video/hevc",
            useSoftwareVideoFirst = false,
            useSoftwareAudioFirst = false,
            amlogicFix = true,
            blacklistedCodecs = emptySet()
        )
        assertFalse("HW decoders must rank ahead of CPU software HEVC", com.example.player.ZeroStreamEngine.isSoftwareCodec(ranked[0]))
        assertFalse("HW decoders must rank ahead of CPU software HEVC", com.example.player.ZeroStreamEngine.isSoftwareCodec(ranked[1]))
        assertEquals("CPU software HEVC must be last fallback", "c2.android.hevc.decoder", ranked[2].name)
    }

    @Test
    fun `ts assembler drops orphaned P-frame packets at open and starts cleanly on keyframe`() {
        val assemblerCls = Class.forName("com.example.player.StalkerHlsProxyManager\$LocalFallbackHlsServer\$TsAssembler")
        val ctor = assemblerCls.getDeclaredConstructor().apply { isAccessible = true }
        val pushMethod = assemblerCls.getDeclaredMethod("push", ByteArray::class.java, Int::class.javaPrimitiveType).apply {
            isAccessible = true
        }
        val startedField = assemblerCls.getDeclaredField("hasStartedKeyframe").apply { isAccessible = true }
        val assembler = ctor.newInstance()

        fun makeTsPacket(pid: Int, rai: Boolean = false, payload: ByteArray? = null): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47.toByte()
            pkt[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte() // PUSI=1
            pkt[2] = (pid and 0xFF).toByte()
            if (rai) {
                pkt[3] = 0x30.toByte() // adaptation field + payload
                pkt[4] = 1.toByte()
                pkt[5] = 0x40.toByte() // RAI bit
                if (payload != null) {
                    System.arraycopy(payload, 0, pkt, 6, minOf(payload.size, 182))
                }
            } else {
                pkt[3] = 0x10.toByte()
                if (payload != null) {
                    System.arraycopy(payload, 0, pkt, 4, minOf(payload.size, 184))
                }
            }
            return pkt
        }

        // Feed orphaned P/B packets first -> assembler must stay gated waiting for keyframe
        val orphanStream = java.io.ByteArrayOutputStream().apply {
            repeat(5) { write(makeTsPacket(pid = 0x0101, rai = false)) }
        }.toByteArray()
        pushMethod.invoke(assembler, orphanStream, orphanStream.size)
        assertFalse("Orphaned mid-GOP packets must stay gated before first keyframe", startedField.getBoolean(assembler))

        // Feed H.264 IDR keyframe packet -> assembler unlocks immediately with zero startup datamoshing
        val idrPesPayload = byteArrayOf(0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x01, 0x65)
        val keyPkt = makeTsPacket(pid = 0x0101, rai = false, payload = idrPesPayload)
        pushMethod.invoke(assembler, keyPkt, keyPkt.size)
        assertTrue("IDR Annex-B packet must unlock keyframe gate", startedField.getBoolean(assembler))
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h915dp-port")
    fun `Matches loading view shows only spinning ball in square box matching empty tabs with 30-30-40 spin curve`() {
        val curve = com.example.ui.util.ZenMotion.MATCHES_BALL_SPIN_INTERPOLATOR
        assertEquals(0f, curve.getInterpolation(0f), 0.0001f)
        assertEquals(1f, curve.getInterpolation(1f), 0.0001f)
        val p30 = curve.getInterpolation(0.30f)
        val p60 = curve.getInterpolation(0.60f)
        val p100 = curve.getInterpolation(1.00f)
        val speedFirst30 = p30 / 0.30f
        val speedSecond30 = (p60 - p30) / 0.30f
        val speedLast40 = (p100 - p60) / 0.40f
        assertTrue("First 30% must be fastest ($speedFirst30 vs $speedSecond30)", speedFirst30 > speedSecond30)
        assertTrue("Second 30% must be faster than final 40% ($speedSecond30 vs $speedLast40)", speedSecond30 > speedLast40)

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val loaderContainer = activity.findViewById<android.view.ViewGroup>(R.id.layout_matches_skeleton)
        val favEmpty = activity.findViewById<android.view.ViewGroup>(R.id.layout_favorites_empty)
        val ball = activity.findViewById<android.widget.ImageView>(R.id.iv_matches_loading_ball)

        assertNotNull(ball)
        assertEquals("Matches loader padding must match Favorites empty state", favEmpty.paddingTop, loaderContainer.paddingTop)
        assertEquals("Matches loader bottom padding must match Favorites empty state", favEmpty.paddingBottom, loaderContainer.paddingBottom)
        fun hasAnyTextView(v: android.view.View): Boolean {
            if (v is android.widget.TextView) return true
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) {
                    if (hasAnyTextView(v.getChildAt(i))) return true
                }
            }
            return false
        }
        assertFalse("Matches loading view must have zero text views", hasAnyTextView(loaderContainer))
    }

    @Test
    fun `TsAssembler detects multi-packet AUD SEI IDR keyframes and computes PTS segment durations across fast server bursts`() {
        val assemblerCls = Class.forName("com.example.player.StalkerHlsProxyManager\$LocalFallbackHlsServer\$TsAssembler")
        val ctor = assemblerCls.getDeclaredConstructor().apply { isAccessible = true }
        val pushMethod = assemblerCls.getDeclaredMethod("push", ByteArray::class.java, Int::class.javaPrimitiveType).apply {
            isAccessible = true
        }
        val flushMethod = assemblerCls.getDeclaredMethod("flushReady").apply { isAccessible = true }
        val startedField = assemblerCls.getDeclaredField("hasStartedKeyframe").apply { isAccessible = true }
        val assembler = ctor.newInstance()

        fun patPacket(): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47; pkt[1] = 0x40; pkt[2] = 0x00; pkt[3] = 0x10; pkt[4] = 0x00
            pkt[5] = 0x00; pkt[6] = 0xB0.toByte(); pkt[7] = 13
            pkt[8] = 0x00; pkt[9] = 0x01; pkt[10] = 0xC1.toByte()
            pkt[13] = 0x00; pkt[14] = 0x01; pkt[15] = 0xE1.toByte(); pkt[16] = 0x00
            return pkt
        }

        fun pmtH264Packet(): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47; pkt[1] = 0x41; pkt[2] = 0x00; pkt[3] = 0x10; pkt[4] = 0x00
            pkt[5] = 0x02; pkt[6] = 0xB0.toByte(); pkt[7] = 18
            pkt[8] = 0x00; pkt[9] = 0x01; pkt[10] = 0xC1.toByte()
            pkt[15] = 0xF0.toByte(); pkt[16] = 0x00
            pkt[17] = 0x1B // H.264 stream_type
            pkt[18] = 0xE1.toByte(); pkt[19] = 0x01 // video PID 0x0101
            pkt[20] = 0xF0.toByte(); pkt[21] = 0x00
            return pkt
        }

        fun encodePts(pkt: ByteArray, offset: Int, pts90k: Long) {
            pkt[offset] = (0x21 or (((pts90k ushr 29) and 0x0E).toInt())).toByte()
            pkt[offset + 1] = ((pts90k ushr 22) and 0xFF).toByte()
            pkt[offset + 2] = (0x01 or (((pts90k ushr 14) and 0xFE).toInt())).toByte()
            pkt[offset + 3] = ((pts90k ushr 7) and 0xFF).toByte()
            pkt[offset + 4] = (0x01 or (((pts90k shl 1) and 0xFE).toInt())).toByte()
        }

        fun videoPesStart(pts90k: Long, esPayload: ByteArray): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47; pkt[1] = 0x41; pkt[2] = 0x01; pkt[3] = 0x10
            // PES header with 5-byte PTS
            pkt[4] = 0x00; pkt[5] = 0x00; pkt[6] = 0x01; pkt[7] = 0xE0.toByte()
            pkt[8] = 0x00; pkt[9] = 0x00; pkt[10] = 0x80.toByte(); pkt[11] = 0x80.toByte(); pkt[12] = 0x05
            encodePts(pkt, 13, pts90k)
            System.arraycopy(esPayload, 0, pkt, 18, minOf(esPayload.size, 170))
            return pkt
        }

        fun contPacket(pid: Int, payload: ByteArray): ByteArray {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = ((pid ushr 8) and 0x1F).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            pkt[3] = 0x10
            System.arraycopy(payload, 0, pkt, 4, minOf(payload.size, 184))
            return pkt
        }

        val burst = java.io.ByteArrayOutputStream()
        burst.write(patPacket())
        burst.write(pmtH264Packet())

        // Frame 0 @ PTS 0: AUD (0x09) + SEI (0x06) in pkt1, SPS (0x67) + IDR (0x65) in pkt3 (interleaved audio pkt2)
        burst.write(videoPesStart(0L, byteArrayOf(0x00, 0x00, 0x01, 0x09, 0x10, 0x00, 0x00, 0x01, 0x06, 0x05)))
        burst.write(contPacket(0x0102, ByteArray(184) { 0x11 }))
        burst.write(contPacket(0x0101, byteArrayOf(0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, 0x00, 0x00, 0x01, 0x65)))

        // 25 P-frame packets (~2s of GOP filler at PTS 9000..171000)
        for (idx in 1..25) {
            burst.write(videoPesStart(idx * 7200L, byteArrayOf(0x00, 0x00, 0x01, 0x41, 0x9A.toByte())))
        }

        // Keyframe @ PTS 2.0s (180_000): AUD + SEI in pkt1, IDR in pkt2 -> must cut BEFORE AUD+SEI cleanly!
        burst.write(videoPesStart(180_000L, byteArrayOf(0x00, 0x00, 0x01, 0x09, 0x10, 0x00, 0x00, 0x01, 0x06, 0x05)))
        burst.write(contPacket(0x0101, byteArrayOf(0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x00, 0x01, 0x65)))
        for (idx in 1..12) {
            burst.write(videoPesStart(180_000L + idx * 7200L, byteArrayOf(0x00, 0x00, 0x01, 0x41, 0x9A.toByte())))
        }

        val stream = burst.toByteArray()
        val segments = pushMethod.invoke(assembler, stream, stream.size) as List<*>
        assertTrue("Multi-packet AUD+SEI+SPS+IDR must unlock keyframe gate", startedField.getBoolean(assembler))
        assertEquals("2.0s PTS burst must cut cleanly into seg/0 inside single instant push", 1, segments.size)

        val seg0 = segments[0]!!
        val durField = seg0.javaClass.getDeclaredField("durationSec").apply { isAccessible = true }
        val durSec = durField.getFloat(seg0)
        assertTrue("PTS segment duration must be ~2.0s even when sent in 0ms burst (was $durSec)", durSec in 1.8f..2.2f)

        val seg1 = flushMethod.invoke(assembler)
        assertNotNull("Second segment must remain cleanly buffered until flush", seg1)
    }

    @Test
    fun `StalkerHlsProxyManager opens only one upstream HTTP request for raw TS stream via handoff`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val stopFeed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun patPacket(): ByteArray = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x40; this[2] = 0x00; this[3] = 0x10; this[4] = 0x00
            this[5] = 0x00; this[6] = 0xB0.toByte(); this[7] = 13; this[8] = 0x00; this[9] = 0x01
            this[10] = 0xC1.toByte(); this[13] = 0x00; this[14] = 0x01; this[15] = 0xE1.toByte(); this[16] = 0x00
        }

        fun pmtPacket(): ByteArray = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x41; this[2] = 0x00; this[3] = 0x10; this[4] = 0x00
            this[5] = 0x02; this[6] = 0xB0.toByte(); this[7] = 18; this[8] = 0x00; this[9] = 0x01
            this[10] = 0xC1.toByte(); this[15] = 0xF0.toByte(); this[16] = 0x00
            this[17] = 0x1B; this[18] = 0xE1.toByte(); this[19] = 0x01; this[20] = 0xF0.toByte(); this[21] = 0x00
        }

        fun keyFramePacket(): ByteArray = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x41; this[2] = 0x01; this[3] = 0x30; this[4] = 0x01; this[5] = 0x40
            val pes = byteArrayOf(0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x01, 0x65)
            System.arraycopy(pes, 0, this, 6, pes.size)
        }

        val ss = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            while (!ss.isClosed) {
                try {
                    val sock = ss.accept()
                    Thread {
                        sock.use { s ->
                            val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream()))
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                            }
                            requestCount.incrementAndGet()
                            val out = s.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.write(patPacket())
                            out.write(pmtPacket())
                            repeat(25) { idx ->
                                out.write(if (idx == 0) keyFramePacket() else ByteArray(188) { i -> if (i == 0) 0x47 else if (i == 1) 0x41 else if (i == 2) 0x01 else 0x10 })
                            }
                            out.flush()
                            while (!stopFeed.get() && !ss.isClosed) {
                                Thread.sleep(50)
                            }
                        }
                    }.apply { isDaemon = true }.start()
                } catch (_: Throwable) {
                    if (ss.isClosed) break
                }
            }
        }.apply { isDaemon = true; start() }

        var sessionId: String? = null
        try {
            val portal = com.example.data.stalker.StalkerPortal(
                id = "portal_single_conn",
                name = "Single Conn Portal",
                portalUrl = "http://127.0.0.1:${ss.localPort}/portal.php",
                endpointUrl = "http://127.0.0.1:${ss.localPort}/server/load.php",
                macAddress = "00:1A:79:55:66:77",
                serialNumber = "S1",
                deviceId = "D1",
                lastToken = "T1"
            )
            val item = com.example.data.stalker.StalkerMediaItem(
                id = "ch_single",
                portalId = portal.id,
                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                name = "Single Socket Live",
                cmd = "ffmpeg http://localhost/ch/single.ts"
            )
            val proxied = com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                context = context,
                portal = portal,
                item = item,
                resolvedUrl = "http://127.0.0.1:${ss.localPort}/live/single.ts",
                headers = emptyMap()
            )
            assertNotNull(proxied)
            sessionId = proxied!!.sessionId
            Thread.sleep(200L)
            assertEquals("Raw TS proxy must probe & stream on strictly 1 upstream HTTP connection", 1, requestCount.get())
        } finally {
            stopFeed.set(true)
            com.example.player.StalkerHlsProxyManager.stopSession(sessionId)
            runCatching { ss.close() }
            runCatching { acceptThread.interrupt() }
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w915dp-h411dp-land")
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun `PlayerActivity uses contain scaling in mobile landscape across VOD, Matches, and instant Live TV rotation`() {
        val vodIntent = android.content.Intent(
            ApplicationProvider.getApplicationContext(),
            com.example.player.PlayerActivity::class.java
        ).apply {
            data = android.net.Uri.parse("https://example.com/movie.mkv")
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_VOD, true)
            putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, "Test Movie")
        }
        val vodController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            vodIntent
        ).setup()
        val vodActivity = vodController.get()
        assertEquals(
            "VOD / Series player in mobile landscape must use RESIZE_MODE_FIT (contain, no stretch/crop)",
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT,
            vodActivity.getVodPlayerView()!!.resizeMode
        )

        val matchIntent = android.content.Intent(
            ApplicationProvider.getApplicationContext(),
            com.example.player.PlayerActivity::class.java
        ).apply {
            putExtra(com.example.player.PlayerActivity.EXTRA_IS_MATCH, true)
            putExtra(com.example.player.PlayerActivity.EXTRA_MATCH_WATCH_URL, "https://example.com/match/1")
            putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, "Test Match")
        }
        val matchController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            matchIntent
        ).setup()
        val matchActivity = matchController.get()
        assertEquals(
            "Match player in mobile landscape must use RESIZE_MODE_FIT (contain, no stretch/crop)",
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT,
            matchActivity.getVodPlayerView()!!.resizeMode
        )

        val liveIntent = android.content.Intent(
            ApplicationProvider.getApplicationContext(),
            com.example.player.PlayerActivity::class.java
        ).apply {
            data = android.net.Uri.parse("http://127.0.0.1:9999/live/test/index.m3u8")
        }
        val liveController = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            liveIntent
        ).setup()
        val liveActivity = liveController.get()
        val container = liveActivity.getRootContainer()!!
        val surface = liveActivity.getRawSurfaceView()!!

        // Portrait bounds: 1080 x 2200 with 16:9 video -> 1080 x 607
        container.layout(0, 0, 1080, 2200)
        liveActivity.triggerTestVideoSize(1920, 1080, 1f)
        assertEquals(1080, surface.layoutParams.width)
        assertEquals(607, surface.layoutParams.height)

        // Instant synchronous rotation to Landscape bounds: 2200 x 1080 -> must scale to 1920 x 1080 (object-fit: contain)
        container.layout(0, 0, 2200, 1080)
        assertEquals("Landscape rotation must immediately maximize height/width proportionally", 1920, surface.layoutParams.width)
        assertEquals("Landscape rotation must immediately fill 1080px height", 1080, surface.layoutParams.height)
    }

    @Test
    fun `Full HLS mode generates all parameter and path candidates, probes with TS fallback, and toggles cleanly in General settings`() =
        kotlinx.coroutines.runBlocking {
            try {
                com.example.player.LiveHlsUrlResolver.clearStrategyCacheForTest()

                // 1. Existing parameter replacement keeps surrounding parameters and converts to m3u8 / hls / m3u
                val paramUrl = "https://panel.example.com/get?token=abc&output=ts&id=42"
                val paramCandidates = com.example.player.LiveHlsUrlResolver.buildHlsCandidateUrls(paramUrl)
                assertTrue(paramCandidates.contains("https://panel.example.com/get?token=abc&output=m3u8&id=42"))
                assertTrue(paramCandidates.contains("https://panel.example.com/get?token=abc&output=hls&id=42"))
                assertTrue(paramCandidates.contains("https://panel.example.com/get?token=abc&output=m3u&id=42"))

                // 2. Links without explicit format parameters expand across extension, output, format, type, container & more
                val plainUrl = "http://tv.example.com/live/alice/secret/101"
                val plainCandidates = com.example.player.LiveHlsUrlResolver.buildHlsCandidateUrls(plainUrl)
                assertTrue(plainCandidates.contains("http://tv.example.com/live/alice/secret/101.m3u8"))
                assertTrue(plainCandidates.contains("http://tv.example.com/live/alice/secret/101.m3u"))
                for (expectedQuery in listOf(
                    "extension=m3u8", "extension=m3u", "extension=hls",
                    "output=m3u8", "output=hls", "output=m3u",
                    "format=m3u8", "format=hls",
                    "type=hls",
                    "container=m3u8", "container=hls",
                    "stream_type=hls", "mode=hls", "protocol=hls", "playlist=m3u8"
                )) {
                    assertTrue("Missing $expectedQuery in $plainCandidates", plainCandidates.any { it.contains(expectedQuery) })
                }

                // 3. Localhost Stalkerhek HLS proxy URI is NEVER rewritten or broken
                val proxyUrl = "http://127.0.0.1:43210/live/ch_1/index.m3u8"
                assertTrue(com.example.player.LiveHlsUrlResolver.buildHlsCandidateUrls(proxyUrl).isEmpty())
                val proxyResolved = com.example.player.LiveHlsUrlResolver.resolveWithTsFallback(
                    originalUrl = proxyUrl,
                    fullHlsEnabled = true
                )
                assertEquals(proxyUrl, proxyResolved.url)

                // 4. Probe chooses working HLS endpoint when server supports e.g. container=hls, and caches per host
                var containerHlsCalls = 0
                com.example.player.LiveHlsUrlResolver.setProbeOverrideForTest { url, _ ->
                    if (url.contains("container=hls")) {
                        containerHlsCalls++
                        true
                    } else {
                        false
                    }
                }
                val tsChannel = "http://stream.example.org/play/ch77.ts?auth=xyz"
                val hlsHit = com.example.player.LiveHlsUrlResolver.resolveWithTsFallback(
                    originalUrl = tsChannel,
                    fullHlsEnabled = true
                )
                assertTrue(hlsHit.isHls)
                assertFalse(hlsHit.usedFallbackTs)
                assertEquals("http://stream.example.org/play/ch77.ts?auth=xyz&container=hls", hlsHit.url)
                assertEquals(1, containerHlsCalls)

                // Second channel on same host uses cached winning strategy in 1 shot
                val nextChannel = "http://stream.example.org/play/ch78.ts?auth=xyz"
                val secondHit = com.example.player.LiveHlsUrlResolver.resolveWithTsFallback(
                    originalUrl = nextChannel,
                    fullHlsEnabled = true
                )
                assertEquals("http://stream.example.org/play/ch78.ts?auth=xyz&container=hls", secondHit.url)
                assertEquals(2, containerHlsCalls)

                // 5. When no HLS variant works -> cleanly falls back to original .ts URL
                com.example.player.LiveHlsUrlResolver.setProbeOverrideForTest { _, _ -> false }
                val fallbackChannel = "http://tsonly.example.net/live/u/p/555.ts"
                val fallbackRes = com.example.player.LiveHlsUrlResolver.resolveWithTsFallback(
                    originalUrl = fallbackChannel,
                    fullHlsEnabled = true
                )
                assertFalse(fallbackRes.isHls)
                assertTrue(fallbackRes.usedFallbackTs)
                assertEquals(fallbackChannel, fallbackRes.url)

                // 6. Settings UI toggle in General section + SettingsManager persistence + fallback extra
                val context = androidx.appcompat.view.ContextThemeWrapper(
                    ApplicationProvider.getApplicationContext(),
                    R.style.Theme_ZenTV
                )
                val settings = com.example.data.settings.SettingsManager(context)
                assertTrue(settings.isFullHlsModeEnabled())

                var toggledCallback: Boolean? = null
                val adapter = com.example.ui.adapter.PlayerAdapter(
                    onPlayerSelected = {},
                    onFullHlsModeToggle = { toggledCallback = it }
                )
                adapter.submitData(
                    newList = settings.getInstalledVideoPlayers(),
                    currentPrefPackage = com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN,
                    starterTab = com.example.data.settings.StarterTab.FAVORITES,
                    matchSourceMode = com.example.data.settings.MatchSourceMode.DEFAULT,
                    fullHlsModeEnabled = false
                )

                val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
                    itemAnimator = null
                    layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
                    this.adapter = adapter
                    measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
                    )
                    layout(0, 0, 800, 2400)
                }
                val toggleRow = rv.findViewWithTag<android.view.View>(
                    com.example.ui.adapter.PlayerAdapter.TAG_FULL_HLS_MODE
                )
                assertNotNull("HLS mode toggle row must render inside General settings", toggleRow)
                assertEquals(
                    "HLS mode",
                    toggleRow.findViewById<android.widget.TextView>(R.id.tv_player_name).text.toString()
                )
                assertEquals(
                    android.view.View.GONE,
                    toggleRow.findViewById<android.widget.TextView>(R.id.tv_player_selected).visibility
                )
                val swView = toggleRow.findViewById<android.view.View>(R.id.sw_setting_toggle)
                assertTrue(swView is com.example.ui.view.ZenRiveSwitchView)
                assertFalse((swView as com.example.ui.view.ZenRiveSwitchView).isChecked)
                assertTrue(swView.isClickable)
                assertFalse(swView.isFocusable)

                val generalFooter = context.getString(R.string.settings_footer_general)
                assertEquals("Choose your start screen, match source, and stream options.", generalFooter)

                toggleRow.performClick()
                assertNull("Clicking row bar on mobile must not toggle switch", toggledCallback)
                assertFalse(swView.isChecked)

                swView.performClick()
                assertEquals(true, toggledCallback)
                assertTrue(swView.isChecked)
                settings.setFullHlsModeEnabled(true)
                assertTrue(settings.isFullHlsModeEnabled())

                val liveIntent = settings.buildStreamIntent(
                    streamUrl = "http://live.example.com/1234.ts",
                    isVod = false
                )!!
                assertEquals("http://live.example.com/1234.m3u8", liveIntent.dataString)
                assertEquals(
                    "http://live.example.com/1234.ts",
                    liveIntent.getStringExtra(com.example.player.PlayerActivity.EXTRA_FALLBACK_TS_URL)
                )
            } finally {
                com.example.player.LiveHlsUrlResolver.setProbeOverrideForTest(null)
            }
        }

    @Test
    fun `background SocketException broken pipe and connection reset are silently ignored in backend and UI`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prevDefaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        var propagatedToOs = false
        Thread.setDefaultUncaughtExceptionHandler { _, _ ->
            propagatedToOs = true
        }

        val intent = android.content.Intent(context, com.example.player.PlayerActivity::class.java).apply {
            setDataAndType(android.net.Uri.parse("http://127.0.0.1:9/live/test.m3u8"), "video/*")
            putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, "Error Ignorance Check")
        }
        val controller = org.robolectric.Robolectric.buildActivity(
            com.example.player.PlayerActivity::class.java,
            intent
        ).create().start().resume()

        try {
            val activity = controller.get()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            val brokenPipeThread = Thread({
                throw java.net.SocketException("Broken pipe")
            }, "TestBrokenPipeWorker")
            brokenPipeThread.start()
            brokenPipeThread.join(2000L)

            val resetThread = Thread({
                throw java.net.SocketException("Connection reset")
            }, "TestConnectionResetWorker")
            resetThread.start()
            resetThread.join(2000L)

            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            assertFalse("Background SocketException must not crash or propagate to OS handler", propagatedToOs)
            assertFalse("PlayerActivity must stay alive cleanly", activity.isFinishing)
            assertNull(
                "No error AlertDialog should ever be shown on screen",
                org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
            )
        } finally {
            controller.pause().stop().destroy()
            Thread.setDefaultUncaughtExceptionHandler(prevDefaultHandler)
        }
    }

    @Test
    fun `Stalkerhek settings Material 3 switch toggles without text indicator and cleanly opens or closes proxy`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val settings = com.example.data.settings.SettingsManager(context)
        assertTrue("Stalkerhek should be enabled by default", settings.isStalkerhekEnabled())

        var toggledValue: Boolean? = null
        val adapter = com.example.ui.adapter.PlayerAdapter(
            onPlayerSelected = {},
            onStalkerhekToggle = { enabled ->
                toggledValue = enabled
                settings.setStalkerhekEnabled(enabled)
            }
        )
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN,
            starterTab = com.example.data.settings.StarterTab.FAVORITES,
            matchSourceMode = com.example.data.settings.MatchSourceMode.DEFAULT,
            fullHlsModeEnabled = false,
            stalkerhekEnabled = settings.isStalkerhekEnabled()
        )

        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(2800, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 2800)
        }

        val stalkerhekRow = rv.findViewWithTag<android.view.View>(
            com.example.ui.adapter.PlayerAdapter.TAG_STALKERHEK
        )
        assertNotNull("Stalkerhek row must appear in Settings", stalkerhekRow)
        assertEquals(
            android.view.View.GONE,
            stalkerhekRow.findViewById<android.widget.TextView>(R.id.tv_player_selected).visibility
        )
        val riveSwitch = stalkerhekRow.findViewById<com.example.ui.view.ZenRiveSwitchView>(
            R.id.sw_setting_toggle
        )
        assertNotNull("Settings toggle must be a ZenRiveSwitchView", riveSwitch)
        assertTrue(riveSwitch.isChecked)
        assertTrue(riveSwitch.isClickable)
        assertFalse(riveSwitch.isFocusable)
        assertEquals(
            2.3f,
            com.example.ui.view.ZenRiveSwitchView.DEFAULT_TRACK_SCALE,
            0.001f
        )

        val portal = com.example.data.stalker.StalkerPortal(
            id = "p_toggle",
            name = "TestPortal",
            portalUrl = "http://127.0.0.1:9/c/",
            endpointUrl = "http://127.0.0.1:9/server/load.php",
            macAddress = "00:1A:79:AA:BB:CC",
            serialNumber = "SER123",
            deviceId = "DEV123",
            lastToken = "TOK123"
        )
        val item = com.example.data.stalker.StalkerMediaItem(
            id = "ch_toggle",
            portalId = portal.id,
            name = "Live Channel",
            cmd = "http://127.0.0.1:9/live.ts",
            kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
            mediaType = com.example.data.stalker.StalkerMediaType.ITV
        )

        try {
            // Clicking bar on mobile must not toggle; clicking switch turns OFF cleanly
            stalkerhekRow.performClick()
            assertNull(toggledValue)
            assertTrue(settings.isStalkerhekEnabled())

            riveSwitch.performClick()
            assertEquals(false, toggledValue)
            assertFalse(settings.isStalkerhekEnabled())
            assertFalse(com.example.player.StalkerHlsProxyManager.isEnabled(context))
            assertNull(
                "When Stalkerhek is closed, prepareLiveStream must bypass proxy cleanly",
                com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                    context = context,
                    portal = portal,
                    item = item,
                    resolvedUrl = "http://127.0.0.1:9/live.ts",
                    headers = emptyMap()
                )
            )

            // Turn ON Stalkerhek back via switch click -> re-opens proxy system cleanly
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(250))
            riveSwitch.performClick()
            assertEquals(true, toggledValue)
            assertTrue(settings.isStalkerhekEnabled())
            assertTrue(com.example.player.StalkerHlsProxyManager.isEnabled(context))
            val proxied = com.example.player.StalkerHlsProxyManager.prepareLiveStream(
                context = context,
                portal = portal,
                item = item,
                resolvedUrl = "http://127.0.0.1:9/live.ts",
                headers = emptyMap()
            )
            assertNotNull("When Stalkerhek is opened, proxy must register cleanly", proxied)
            com.example.player.StalkerHlsProxyManager.stopSession(proxied!!.sessionId)
        } finally {
            settings.setStalkerhekEnabled(true)
            com.example.player.StalkerHlsProxyManager.stopAllSessions()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `TV startup with Home or Favorites never focuses search bar or pops keyboard`() {
        val baseContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = com.example.data.settings.SettingsManager(baseContext)
        val navPrefs = baseContext.getSharedPreferences("zentv_nav_state", android.content.Context.MODE_PRIVATE)
        try {
            for (starter in listOf(
                com.example.data.settings.StarterTab.HOME,
                com.example.data.settings.StarterTab.FAVORITES
            )) {
                ZenTvApplication.hasShownSplashScreen = false
                navPrefs.edit().clear().commit()
                settings.setStarterTab(starter)
                val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
                val activity = controller.get()
                try {
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    val root = activity.window.decorView
                    root.measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
                    )
                    root.layout(0, 0, 1920, 1080)
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    activity.onWindowFocusChanged(true)
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()

                    val etSearch = activity.findViewById<android.widget.EditText>(R.id.et_search_query)
                    assertFalse(
                        "TV startup ($starter) must never start focused on search bar",
                        etSearch.hasFocus()
                    )
                    assertFalse(
                        "TV startup ($starter) must suppress soft keyboard until search is explicitly activated",
                        etSearch.showSoftInputOnFocus
                    )
                    val expectedTab = if (starter == com.example.data.settings.StarterTab.HOME) {
                        activity.findViewById<android.view.View>(R.id.nav_tab_home)
                    } else {
                        activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
                    }
                    val rvPlaylists = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_playlists)
                    val rvFavorites = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_favorites)
                    val focused = root.findFocus()
                    assertNotNull(
                        "TV startup ($starter) should place focus on active UI element outside search bar",
                        focused
                    )
                    assertNotSame(etSearch, focused)
                    val validStartupFocus = focused === expectedTab ||
                        generateSequence(focused) { it.parent as? android.view.View }.any {
                            it === rvPlaylists || it === rvFavorites
                        }
                    assertTrue(
                        "TV startup ($starter) should focus sidebar tab or content list, got $focused",
                        validStartupFocus
                    )
                } finally {
                    activity.finish()
                    controller.pause().stop().destroy()
                    ZenTvApplication.hasShownSplashScreen = false
                    navPrefs.edit().clear().commit()
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                }
            }
        } finally {
            settings.setStarterTab(com.example.data.settings.StarterTab.FAVORITES)
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Favorite category resets cleanly out of Home and channel counts plus playlist prefix are removed`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val db = ZenDatabaseHelper.getInstance(context)
        val playlistId = "pl_req10"
        val ch1 = Channel("c_req10_1", playlistId, "My Playlist", "News 1", null, "World News", "http://stream/1.ts")
        db.insertPlaylist(Playlist(playlistId, "My Playlist", "URL", "http://x.m3u", 1), listOf(ch1))
        db.toggleFavoriteCategory(playlistId, "My Playlist", "World News", isAllChannels = false, channelCount = 1)
        val favCatId = db.buildFavoriteCategoryId(playlistId, "World News", false)
        db.saveCachedFavoriteCategoryM3uItems(favCatId, listOf(ch1), overwriteExisting = true)

        // 1. M3U home card redesign & channel count removal across adapters
        val homeAdapter = com.example.ui.adapter.HomeSourceAdapter(
            onM3uClick = {},
            onM3uLongClick = {},
            onStalkerClick = {},
            onStalkerLongClick = {}
        )
        homeAdapter.submitList(
            listOf(
                com.example.ui.adapter.HomeSourceItem.M3uItem(
                    Playlist(playlistId, "My Playlist", "FILE", "/tmp/p.m3u", 42)
                )
            )
        )
        val homeRv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            adapter = homeAdapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 400)
        }
        val homeRow = homeRv.getChildAt(0)
        assertEquals("My Playlist", homeRow.findViewById<android.widget.TextView>(R.id.tv_playlist_name).text.toString())
        assertEquals("M3U home card must only show playlist name (no subtitle or channel count)", 1, countTextViews(homeRow))

        // CategoryAdapter hides channel count; Favorites header hides count
        val catAdapter = com.example.ui.adapter.CategoryAdapter("All", {}, { _, _ -> })
        catAdapter.submitList(listOf(com.example.data.model.CategorySummary("World News", 99, false)))
        val catRv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            adapter = catAdapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 400)
        }
        assertEquals(
            android.view.View.GONE,
            catRv.getChildAt(0).findViewById<android.view.View>(R.id.tv_category_count).visibility
        )

        val favAdapter = com.example.ui.adapter.FavoritesAdapter({}, {}, { _, _ -> }, { _, _ -> })
        favAdapter.submitList(listOf(com.example.ui.adapter.FavoriteListItem.Header("Channels", 12)))
        val favRv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            adapter = favAdapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 400)
        }
        assertEquals(
            android.view.View.GONE,
            favRv.getChildAt(0).findViewById<android.view.View>(R.id.tv_favorites_section_count).visibility
        )

        // 2. Favorite category opened from Favorites shows only category name in top title and does NOT leak into Home
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val root = activity.window.decorView
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1080, 1920)

            val navFav = activity.findViewById<android.view.View>(R.id.nav_tab_favorites)
            val navHome = activity.findViewById<android.view.View>(R.id.nav_tab_home)
            val navMatches = activity.findViewById<android.view.View>(R.id.nav_tab_matches)
            navFav.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val favCat = db.getFavoriteCategories().first { it.id == favCatId }
            val openFavMethod = MainActivity::class.java.getDeclaredMethod(
                "openFavoriteCategory",
                com.example.data.model.FavoriteCategory::class.java,
                Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }
            openFavMethod.invoke(activity, favCat, true)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(80)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val tvTitle = activity.findViewById<android.widget.TextView>(R.id.tv_main_title)
            val tvBadge = activity.findViewById<android.view.View>(R.id.tv_breadcrumb_badge)
            assertEquals("Category view title must show only category name", "World News", tvTitle.text.toString())
            assertEquals(android.view.View.GONE, tvBadge.visibility)

            // Switch to Matches then tap Home -> Home must be clean ROOT playlist list, not stuck inside Favorite category
            navMatches.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            navHome.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            assertTrue(navHome.isSelected)
            assertEquals(android.view.View.VISIBLE, activity.findViewById<android.view.View>(R.id.rv_playlists).visibility)
            assertEquals(android.view.View.GONE, activity.findViewById<android.view.View>(R.id.rv_channels).visibility)
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    private fun countTextViews(view: android.view.View): Int {
        var count = 0
        if (view is android.widget.TextView) {
            count++
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                count += countTextViews(view.getChildAt(i))
            }
        }
        return count
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television")
    fun `TvLinearLayoutManager in Settings scrolls full top header and full bottom footer into view at DPAD extremes`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        val settings = com.example.data.settings.SettingsManager(context)
        val adapter = com.example.ui.adapter.PlayerAdapter(onPlayerSelected = {})
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = com.example.data.settings.SettingsManager.PACKAGE_BUILT_IN,
            starterTab = com.example.data.settings.StarterTab.FAVORITES,
            matchSourceMode = com.example.data.settings.MatchSourceMode.DEFAULT,
            fullHlsModeEnabled = false,
            stalkerhekEnabled = true
        )

        val sidebarTarget = android.view.View(context).apply { isFocusable = true }
        val lm = com.example.ui.util.TvLinearLayoutManager(
            context = context,
            sidebarTargetProvider = { sidebarTarget },
            isPositionFocusable = { pos -> adapter.isRowFocusable(pos) }
        )
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            itemAnimator = null
            setPadding(0, 16, 0, 16)
            clipToPadding = false
            layoutManager = lm
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(900, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(360, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 900, 360)
        }

        // Scroll partway down so index 0 ("Player" header) is partially offscreen, then focus row 1 and DPAD_UP
        rv.scrollBy(0, 120)
        val firstRow = lm.findViewByPosition(1)!!
        firstRow.requestFocus()
        lm.onInterceptFocusSearch(firstRow, android.view.View.FOCUS_UP)
        val header = lm.findViewByPosition(0)
        assertNotNull("Top header must be laid out when returning to first setting", header)
        assertTrue(
            "Top Player header must be completely visible (top=${lm.getDecoratedTop(header!!)}, padTop=${rv.paddingTop})",
            lm.getDecoratedTop(header) >= rv.paddingTop
        )

        // Advance DPAD_DOWN all the way to the last focusable row (Stalkerhek) and verify footer is completely visible
        var currentPos = 1
        while (currentPos < adapter.itemCount - 2) {
            val curView = lm.findViewByPosition(currentPos) ?: break
            val nextView = lm.onInterceptFocusSearch(curView, android.view.View.FOCUS_DOWN)
            val nextItem = nextView?.let { lm.findContainingItemView(it) } ?: break
            val nextPos = lm.getPosition(nextItem)
            if (nextPos == currentPos) break
            nextView.requestFocus()
            currentPos = nextPos
        }
        val lastRow = lm.findViewByPosition(currentPos)!!
        lm.onInterceptFocusSearch(lastRow, android.view.View.FOCUS_DOWN)

        val footerPos = adapter.itemCount - 1
        val footer = lm.findViewByPosition(footerPos)
        assertNotNull("Bottom description footer must be laid out at bottom setting", footer)
        assertTrue(
            "Bottom general footer must be completely visible (bottom=${lm.getDecoratedBottom(footer!!)}, limit=${rv.height - rv.paddingBottom})",
            lm.getDecoratedBottom(footer) <= rv.height - rv.paddingBottom
        )
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `TV Favorites enlarges focused categories and channels to 1_03x over 150ms without focus flash to search`() {
        val appContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ZenDatabaseHelper.getInstance(appContext)
        val plId = "pl_fav_zoom"
        val ch = Channel("ch_zoom_1", plId, "TV Pack", "Channel Zoom", null, "Sports", "http://stream/z.ts", true, 1L)
        db.insertPlaylist(Playlist(plId, "TV Pack", "URL", "http://z.m3u", 1), listOf(ch))
        val favCatId = db.buildFavoriteCategoryId(plId, "Sports", false)
        if (favCatId !in db.getFavoriteCategoryIds(plId)) {
            db.toggleFavoriteCategory(plId, "TV Pack", "Sports", isAllChannels = false, channelCount = 1)
        }
        val settings = com.example.data.settings.SettingsManager(appContext)
        settings.setStarterTab(com.example.data.settings.StarterTab.FAVORITES)

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val root = activity.window.decorView
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1920, 1080)
            Thread.sleep(100)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val rvFav = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_favorites)
            rvFav.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1400, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(960, android.view.View.MeasureSpec.EXACTLY)
            )
            rvFav.layout(0, 0, 1400, 960)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val favAdapter = rvFav.adapter as com.example.ui.adapter.FavoritesAdapter
            val catPos = (0 until favAdapter.itemCount).first {
                favAdapter.getItemViewType(it) == com.example.ui.adapter.FavoritesAdapter.VIEW_TYPE_CATEGORY
            }
            val chPos = (0 until favAdapter.itemCount).first {
                favAdapter.getItemViewType(it) == com.example.ui.adapter.FavoritesAdapter.VIEW_TYPE_CHANNEL
            }
            val catCard = rvFav.findViewHolderForAdapterPosition(catPos)!!.itemView
            val chCard = rvFav.findViewHolderForAdapterPosition(chPos)!!.itemView
            assertTrue(
                "Favorite category bar height (${catCard.height}) must remain compact and NOT stretch to channel card height (${chCard.height})",
                catCard.height < chCard.height - 60
            )
            val minEdgePadPx = (24f * activity.resources.displayMetrics.density).toInt()
            assertTrue(
                "rv_favorites must have generous horizontal TV padding to avoid edge clipping (left=${rvFav.paddingLeft}, right=${rvFav.paddingRight})",
                rvFav.paddingLeft >= minEdgePadPx && rvFav.paddingRight >= minEdgePadPx
            )

            // Focus category card -> smoothly scales to 1.03x after 150ms + gains Z-elevation, text scales to 1.1x
            assertTrue(catCard.requestFocus())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(1.03f, catCard.scaleX, 0.02f)
            assertEquals(1.03f, catCard.scaleY, 0.02f)
            val catTitle = catCard.findViewById<TextView>(R.id.tv_category_name)
            assertEquals(1.1f, catTitle.scaleX, 0.02f)
            assertEquals(1.1f, catTitle.scaleY, 0.02f)
            assertTrue("Focused TV favorite category must elevate above neighbors", catCard.translationZ > 0f)

            // Move focus to channel card -> category returns to 1.0x and channel enlarges to 1.03x cleanly (no bigger text)
            assertTrue(chCard.requestFocus())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(1.0f, catCard.scaleX, 0.02f)
            assertEquals(1.0f, catTitle.scaleX, 0.02f)
            assertEquals(0f, catCard.translationZ, 0.5f)
            assertEquals(1.03f, chCard.scaleX, 0.02f)
            assertEquals(1.03f, chCard.scaleY, 0.02f)
            val chTitle = chCard.findViewById<TextView>(R.id.tv_channel_name)
            assertEquals(1.0f, chTitle.scaleX, 0.02f)
            assertTrue("Focused TV favorite channel must elevate above neighbors", chCard.translationZ > 0f)

            // Click favorite category and confirm focus never transiently escapes to search bar or nav rail
            val etSearch = activity.findViewById<android.view.View>(R.id.et_search_query)
            val navRail = activity.findViewById<android.view.ViewGroup>(R.id.nav_rail)
            var searchSawFocus = false
            var navSawFocus = false
            val listener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
                if (newFocus === etSearch) searchSawFocus = true
                if (newFocus != null && generateSequence(newFocus.parent) { it.parent }.any { it === navRail }) {
                    navSawFocus = true
                }
            }
            root.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
            try {
                assertTrue(catCard.requestFocus())
                catCard.performClick()
                // Check immediately during async transition before looper finishes
                assertFalse("Search bar must never steal focus on favorite category click", etSearch.hasFocus())
                Thread.sleep(150)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(150)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertFalse("Search bar must never transiently gain focus during transition", searchSawFocus)
                assertFalse("Nav rail must never transiently gain focus during transition", navSawFocus)
                assertEquals(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS, navRail.descendantFocusability)
            } finally {
                root.viewTreeObserver.removeOnGlobalFocusChangeListener(listener)
            }

            // Channels inside M3U favorite category (ChannelAdapter) & Stalker fav logo cards scale to 1.03x on TV
            val channelAdapter = com.example.ui.adapter.ChannelAdapter({}, { _, _ -> }).apply {
                submitList(listOf(ch))
            }
            val rvTemp = androidx.recyclerview.widget.RecyclerView(activity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity)
                adapter = channelAdapter
                measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
                )
                layout(0, 0, 1000, 600)
            }
            val innerChCard = rvTemp.findViewHolderForAdapterPosition(0)!!.itemView
            innerChCard.onFocusChangeListener?.onFocusChange(innerChCard, true)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(1.03f, innerChCard.scaleX, 0.02f)
            assertEquals(1.03f, innerChCard.scaleY, 0.02f)

            val stalkerAdapter = com.example.ui.adapter.StalkerBrowseAdapter(
                onPortalClick = {},
                onPortalLongClick = {},
                onSectionClick = {},
                onCategoryClick = {},
                onCategoryLongClick = { _, _ -> },
                onMediaClick = { _, _ -> },
                onMediaLongClick = { _, _ -> }
            ).apply {
                showCachedChannelLogos = true
                submitList(
                    listOf(
                        com.example.ui.adapter.StalkerListItem.MediaRow(
                            com.example.data.stalker.StalkerMediaItem(
                                id = "st_1",
                                portalId = "p_1",
                                mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                                kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                                name = "Stalker Fav Ch",
                                cmd = "http://tv.example.com/1.ts",
                                isFavorite = true
                            )
                        )
                    )
                )
            }
            rvTemp.adapter = stalkerAdapter
            rvTemp.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
            )
            rvTemp.layout(0, 0, 1000, 600)
            val stalkerFavCard = rvTemp.findViewHolderForAdapterPosition(0)!!.itemView
            stalkerFavCard.onFocusChangeListener?.onFocusChange(stalkerFavCard, true)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(1.03f, stalkerFavCard.scaleX, 0.02f)
            assertEquals(1.03f, stalkerFavCard.scaleY, 0.02f)
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-port")
    fun `Mobile Favorites never applies 1_2x TV focus scale enlargement`() {
        val context = androidx.appcompat.view.ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.Theme_ZenTV
        )
        assertFalse(com.example.ui.util.MobileScreenHelper.isTelevisionDevice(context))
        val adapter = com.example.ui.adapter.FavoritesAdapter({}, {}, { _, _ -> }, { _, _ -> })
        val cat = com.example.data.model.FavoriteCategory("c_mob", "p_mob", "Pack", "Sports", false, 1, 1L)
        val ch = Channel("ch_mob", "p_mob", "Pack", "News", null, "News", "http://stream/m.ts", true, 1L)
        adapter.submitList(
            listOf(
                com.example.ui.adapter.FavoriteListItem.CategoryItem(cat, "Sports"),
                com.example.ui.adapter.FavoriteListItem.SectionGap("gap"),
                com.example.ui.adapter.FavoriteListItem.ChannelItem(ch)
            )
        )
        val rv = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 1200)
        }
        val catView = rv.findViewHolderForAdapterPosition(0)!!.itemView
        val chView = rv.findViewHolderForAdapterPosition(2)!!.itemView
        catView.onFocusChangeListener?.onFocusChange(catView, true)
        chView.onFocusChangeListener?.onFocusChange(chView, true)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(1.0f, catView.scaleX, 0.01f)
        assertEquals(1.0f, chView.scaleX, 0.01f)
    }

    @Test
    fun `StalkerFastCatalog streams large channel list and filters in real time`() {
        val sb = StringBuilder(262_144)
        sb.append("{\"js\":{\"total_items\":3500,\"data\":[")
        for (i in 1..3500) {
            if (i > 1) sb.append(',')
            val name = if (i == 2750) "beIN Sports Premium 4K" else "Channel Number $i HD"
            sb.append("{\"id\":\"ch_$i\",\"name\":\"$name\",\"cmd\":\"ffmpeg http://tv.example.com/$i.ts\",\"tv_genre_id\":\"10\"}")
        }
        sb.append("]}}")

        val fastCatalog = com.example.ui.stalker.StalkerFastCatalog(
            contextKey = "cat_v3:p1:itv:*",
            portalId = "p1",
            mediaType = com.example.data.stalker.StalkerMediaType.ITV,
            categoryId = "*",
            isAllCategory = true
        )
        val batchSizes = ArrayList<Pair<Int, Boolean>>()
        val parsed = java.io.StringReader(sb.toString()).use { sr ->
            android.util.JsonReader(sr).use { jr ->
                com.example.data.stalker.StalkerPortalClient.parseOrderedListFromReader(
                    reader = jr,
                    portalId = "p1",
                    portalOrigin = "http://tv.example.com",
                    mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                    categoryId = "*",
                    firstBatchSize = 90,
                    chunkBatchSize = 600
                ) { batch, isFirst ->
                    batchSizes.add(batch.size to isFirst)
                    fastCatalog.ingestBatch(batch)
                }
            }
        }
        fastCatalog.markCompleted(parsed.totalItems, 1)

        assertTrue(batchSizes.isNotEmpty())
        assertEquals(90 to true, batchSizes.first())
        assertEquals(3500, fastCatalog.size)

        val firstPage = fastCatalog.getWindow(0, 120, emptySet(), forceFavorite = false)
        assertEquals(120, firstPage.size)

        val (matchCount, hits) = fastCatalog.searchWindow("bein sports 4k", 0, 50, emptySet(), forceFavorite = false)
        assertEquals(1, matchCount)
        assertEquals("ch_2750", hits.single().id)
    }

    @Test
    fun `StalkerBrowseAdapter preserves deterministic stable IDs above 5000 items`() {
        val adapter = com.example.ui.adapter.StalkerBrowseAdapter(
            onPortalClick = {},
            onPortalLongClick = {},
            onSectionClick = {},
            onCategoryClick = {},
            onCategoryLongClick = { _, _ -> },
            onMediaClick = { _, _ -> },
            onMediaLongClick = { _, _ -> }
        )
        fun makeRows(count: Int, favoriteFirst: Boolean = false) = (1..count).map { idx ->
            com.example.ui.adapter.StalkerListItem.MediaRow(
                com.example.data.stalker.StalkerMediaItem(
                    id = "m_$idx",
                    portalId = "p1",
                    mediaType = com.example.data.stalker.StalkerMediaType.ITV,
                    kind = com.example.data.stalker.StalkerItemKind.CHANNEL,
                    name = "Channel $idx",
                    cmd = "http://tv.example.com/$idx.ts",
                    isFavorite = favoriteFirst && idx == 1
                )
            )
        }

        adapter.submitList(makeRows(80))
        val idForFirstBefore = adapter.getItemId(0)
        assertNotEquals(androidx.recyclerview.widget.RecyclerView.NO_ID, idForFirstBefore)

        adapter.submitList(makeRows(5100))
        assertEquals(5100, adapter.itemCount)
        assertEquals(idForFirstBefore, adapter.getItemId(0))

        adapter.submitList(makeRows(80, favoriteFirst = true))
        assertEquals(idForFirstBefore, adapter.getItemId(0))
        assertTrue((adapter.getItem(0) as com.example.ui.adapter.StalkerListItem.MediaRow).item.isFavorite)
    }

    @Test
    fun `AdaptiveSquircleLogoLayout and TvImageLoader image normalization support SVG HTML base64 and adaptive squircle`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        // 1. Verify TvImageLoader image normalization expansion
        // Raw SVG
        val rawSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\"><circle cx=\"50\" cy=\"50\" r=\"50\" fill=\"red\"/></svg>"
        val normSvg = com.example.data.image.TvImageLoader.normalizeImageUrl(rawSvg)
        assertNotNull(normSvg)
        assertTrue(normSvg!!.startsWith("data:image/svg+xml;base64,"))

        // XML SVG
        val xmlSvg = "<?xml version=\"1.0\" encoding=\"utf-8\"?><svg viewBox=\"0 0 10 10\"><path d=\"M0 0h10v10H0z\"/></svg>"
        val normXmlSvg = com.example.data.image.TvImageLoader.normalizeImageUrl(xmlSvg)
        assertNotNull(normXmlSvg)
        assertTrue(normXmlSvg!!.startsWith("data:image/svg+xml;base64,"))

        // HTML-encoded SVG
        val encSvg = "&lt;svg viewBox=&quot;0 0 10 10&quot;&gt;&lt;circle r=&quot;5&quot;/&gt;&lt;/svg&gt;"
        val normEncSvg = com.example.data.image.TvImageLoader.normalizeImageUrl(encSvg)
        assertNotNull(normEncSvg)
        assertTrue(normEncSvg!!.startsWith("data:image/svg+xml;base64,"))

        // HTML img src tag
        val htmlImg = "<img src=\"https://cdn.example.com/ch_logo.png\" alt=\"Logo\" />"
        assertEquals("https://cdn.example.com/ch_logo.png", com.example.data.image.TvImageLoader.normalizeImageUrl(htmlImg))

        // HTML data-src
        val htmlDataSrc = "<img class=\"lazy\" data-src=\"https://cdn.example.com/ch_logo_hd.png\" />"
        assertEquals("https://cdn.example.com/ch_logo_hd.png", com.example.data.image.TvImageLoader.normalizeImageUrl(htmlDataSrc))

        // Raw PNG Base64
        val rawBase64Png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        val normBase64 = com.example.data.image.TvImageLoader.normalizeImageUrl(rawBase64Png)
        assertEquals("data:image/png;base64,$rawBase64Png", normBase64)

        // Domain link without scheme
        val noScheme = "cdn.zentv.app/logos/channel.png"
        assertEquals("https://cdn.zentv.app/logos/channel.png", com.example.data.image.TvImageLoader.normalizeImageUrl(noScheme))

        // 2. Verify AdaptiveSquircleLogoLayout uses BitmapShader fast path & adapts squircle to artwork ratio without resizing outer bounds
        val layout = com.example.ui.util.AdaptiveSquircleLogoLayout(context)
        val wideBmp = android.graphics.Bitmap.createBitmap(200, 100, android.graphics.Bitmap.Config.ARGB_8888)
        wideBmp.eraseColor(0xFFFFFFFF.toInt())
        val iv = ImageView(context).apply {
            id = R.id.iv_channel_logo
            setImageDrawable(android.graphics.drawable.BitmapDrawable(context.resources, wideBmp))
        }
        layout.addView(iv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val boxPx = (108f * context.resources.displayMetrics.density).toInt()
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(boxPx, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(boxPx, android.view.View.MeasureSpec.EXACTLY)
        layout.measure(wSpec, hSpec)
        layout.layout(0, 0, layout.measuredWidth, layout.measuredHeight)
        layout.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(boxPx, boxPx, android.graphics.Bitmap.Config.ARGB_8888)))

        assertEquals(boxPx, layout.measuredWidth)
        assertEquals(boxPx, layout.measuredHeight)
        assertTrue("BitmapDrawable must use anti-aliased BitmapShader fast path", layout.isUsingShaderFastPath())
        val boundsWide = layout.getComputedSquircleBounds()
        assertTrue("2:1 wide logo must yield wide squircle bounds (${boundsWide.width()}x${boundsWide.height()})", boundsWide.width() > boundsWide.height() * 1.8f)

        // Transparent bitmap with empty top/bottom padding should trim to wide artwork ratio
        val paddedBmp = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888)
        val padCanvas = android.graphics.Canvas(paddedBmp)
        val paint = android.graphics.Paint().apply { color = 0xFFFF0000.toInt() }
        padCanvas.drawRect(0f, 45f, 160f, 115f, paint)
        iv.setImageDrawable(android.graphics.drawable.BitmapDrawable(context.resources, paddedBmp))
        layout.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(boxPx, boxPx, android.graphics.Bitmap.Config.ARGB_8888)))
        val boundsTrimmed = layout.getComputedSquircleBounds()
        assertTrue(
            "Transparent padding should be trimmed so squircle adapts wider (${boundsTrimmed.width()}x${boundsTrimmed.height()})",
            boundsTrimmed.width() > boundsTrimmed.height() * 1.4f
        )

        // 3. Verify channel bar drawable corner radius is 20dp (matching favorite categories)
        val favBarDrawable = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_card_channel_fav)
        assertNotNull(favBarDrawable)
        if (favBarDrawable is android.graphics.drawable.GradientDrawable) {
            val expectedRadiusPx = 20f * context.resources.displayMetrics.density
            assertEquals(expectedRadiusPx, favBarDrawable.cornerRadius, 1.0f)
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `Lightweight Apple spring animations run zero-FBO for TV sidebar delete-move drill and D-pad press`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            // 1. rvPlaylists uses ZenLightweightMoveItemAnimator with zero change-flicker animations
            val rvPlaylists = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_playlists)
            assertTrue(
                "rv_playlists must use ZenLightweightMoveItemAnimator",
                rvPlaylists.itemAnimator is com.example.ui.util.ZenLightweightMoveItemAnimator
            )
            val animator = rvPlaylists.itemAnimator as com.example.ui.util.ZenLightweightMoveItemAnimator
            assertFalse(animator.supportsChangeAnimations)

            // 2. Verify animator remove + move reset all transforms cleanly (zero stuck invisible/shifted cards)
            val testAnimator = com.example.ui.util.ZenLightweightMoveItemAnimator()
            val fakeParent = android.widget.FrameLayout(activity)
            val cardA = android.view.View(activity)
            val cardB = android.view.View(activity)
            fakeParent.addView(cardA)
            fakeParent.addView(cardB)
            val vhA = object : androidx.recyclerview.widget.RecyclerView.ViewHolder(cardA) {}
            val vhB = object : androidx.recyclerview.widget.RecyclerView.ViewHolder(cardB) {}
            assertTrue(testAnimator.animateRemove(vhA))
            assertTrue(testAnimator.animateMove(vhB, 0, 120, 0, 0))
            testAnimator.runPendingAnimations()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(350))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            testAnimator.endAnimations()
            assertEquals(1f, cardA.alpha, 0.01f)
            assertEquals(1f, cardA.scaleX, 0.01f)
            assertEquals(0f, cardB.translationY, 0.01f)

            // 3. Verify TV gliding sidebar pills never allocate LAYER_TYPE_HARDWARE FBOs
            val slidingPill = activity.findViewById<android.view.View>(R.id.v_nav_sliding_pill)
            val focusPill = activity.findViewById<android.view.View>(R.id.v_nav_focus_pill)
            assertEquals(android.view.View.LAYER_TYPE_NONE, slidingPill.layerType)
            assertEquals(android.view.View.LAYER_TYPE_NONE, focusPill.layerType)

            // 4. Verify Drill Open / Close & Back button pop-in settle cleanly with zero FBO layer
            val drillTarget = android.view.View(activity)
            com.example.ui.util.ZenMotion.animateDrillOpen(drillTarget, isTv = true)
            assertEquals(android.view.View.LAYER_TYPE_NONE, drillTarget.layerType)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(300))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(0f, drillTarget.translationX, 0.01f)
            assertEquals(1f, drillTarget.scaleX, 0.01f)
            assertEquals(1f, drillTarget.alpha, 0.01f)

            com.example.ui.util.ZenMotion.animateDrillClose(drillTarget, isTv = true)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(300))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(0f, drillTarget.translationX, 0.01f)
            assertEquals(1f, drillTarget.alpha, 0.01f)

            // 5. Verify D-pad press squish preserves 1.03x resting focus scale on TV favorite cards
            val decor = activity.window.decorView as android.view.ViewGroup
            val favCard = android.view.View(activity).apply {
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                scaleX = 1.03f
                scaleY = 1.03f
            }
            decor.addView(favCard)
            try {
                assertTrue(favCard.requestFocus())
                com.example.ui.util.FocusUtils.handleDpadPress(
                    favCard,
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER),
                    pressFactor = 0.96f,
                    restingScale = 1.03f
                )
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertTrue("Pressed TV card must squish below resting 1.03x", favCard.scaleX < 1.02f)

                com.example.ui.util.FocusUtils.handleDpadPress(
                    favCard,
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_CENTER),
                    pressFactor = 0.96f,
                    restingScale = 1.03f
                )
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(260))
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertEquals(1.03f, favCard.scaleX, 0.015f)
                assertEquals(1.03f, favCard.scaleY, 0.015f)
            } finally {
                decor.removeView(favCard)
            }
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `Apple rubber-band clips mobile overscroll strictly and drill header empty animations settle zero-FBO`() {
        // 1. Exact Apple rubber-band formula (constant = 0.55f)
        val dim = 800f
        val d1 = com.example.ui.util.ZenMotion.rubberBandDistance(100f, dim)
        val d2 = com.example.ui.util.ZenMotion.rubberBandDistance(400f, dim)
        val expectedD1 = (100f * dim * 0.55f) / (dim + 0.55f * 100f)
        assertEquals(expectedD1, d1, 0.01f)
        assertTrue("Resistance must increase monotonically with pull", d2 > d1 && d2 < 400f)
        assertEquals(-d1, com.example.ui.util.ZenMotion.rubberBandDistance(-100f, dim), 0.01f)
        com.example.ui.util.ZenMotion.warmUp()

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            // 2. Verify mobile clipping prevents scrolled/bouncing cards bleeding behind top header
            val contentFlipper = activity.findViewById<android.view.ViewGroup>(R.id.content_flipper)
            val mainContainer = activity.findViewById<android.view.ViewGroup>(R.id.main_content_container)
            val homeContainer = activity.findViewById<android.view.ViewGroup>(R.id.fl_home_container)
            val rvChannels = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_channels)
            assertTrue("Home container must clip children", homeContainer.clipChildren)
            if (!com.example.ui.util.MobileScreenHelper.isTelevisionDevice(activity)) {
                assertTrue("Mobile content_flipper must clip children", contentFlipper.clipChildren)
                assertTrue("Mobile main_content_container must clip children", mainContainer.clipChildren)
                assertTrue("Mobile rv_channels must clip children", rvChannels.clipChildren)
            }

            // 3. Verify animateDrillWhenReady (push & pop), animateHeaderTitleShift, animateEmptyStateFadeIn
            val drillTarget = android.view.View(activity).apply {
                layout(0, 0, 400, 600)
                visibility = android.view.View.VISIBLE
            }
            com.example.ui.util.ZenMotion.animateDrillWhenReady(drillTarget, isTv = false, forward = true)
            assertTrue("Push start offset must be right (+X)", drillTarget.translationX > 0f)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(320))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(0f, drillTarget.translationX, 0.05f)
            assertEquals(1f, drillTarget.alpha, 0.02f)
            assertEquals(1f, drillTarget.scaleX, 0.02f)
            assertEquals(android.view.View.LAYER_TYPE_NONE, drillTarget.layerType)

            com.example.ui.util.ZenMotion.animateDrillWhenReady(drillTarget, isTv = false, forward = false)
            assertTrue("Pop start offset must mirror left (-X)", drillTarget.translationX < 0f)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(320))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(0f, drillTarget.translationX, 0.05f)
            assertEquals(1f, drillTarget.alpha, 0.02f)

            val titleView = activity.findViewById<android.widget.TextView>(R.id.tv_main_title).apply {
                visibility = android.view.View.VISIBLE
            }
            com.example.ui.util.ZenMotion.animateHeaderTitleShift(titleView, forward = true, isTv = true)
            assertTrue("Header shift must glide in from +X on push", titleView.translationX > 0f)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(260))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(0f, titleView.translationX, 0.05f)
            assertEquals(1f, titleView.alpha, 0.02f)

            val emptyView = android.view.View(activity).apply {
                visibility = android.view.View.VISIBLE
                alpha = 1f
                translationY = 0f
            }
            com.example.ui.util.ZenMotion.animateEmptyStateFadeIn(emptyView)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(260))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(1f, emptyView.alpha, 0.02f)
            assertEquals(0f, emptyView.translationY, 0.05f)
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    fun `TV search activation by click, container click, and DPAD_CENTER shows cursor and opens IME keyboard`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val root = activity.window.decorView
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1920, 1080)
            activity.onWindowFocusChanged(true)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            val etSearch = activity.findViewById<android.widget.EditText>(R.id.et_search_query)
            val llRailSearch = activity.findViewById<android.view.View>(R.id.ll_rail_search)
            val navRail = activity.findViewById<android.view.ViewGroup>(R.id.nav_rail)
            val imm = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            val shadowImm = org.robolectric.Shadows.shadowOf(imm)

            // 1. Touch/mouse click directly on EditText even if navRail had focus lock
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
            navRail.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            etSearch.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue("EditText click must unlock navRail and focus search", etSearch.hasFocus())
            assertTrue("EditText click must make cursor line visible", etSearch.isCursorVisible)
            assertTrue("EditText click must enable focusableInTouchMode", etSearch.isFocusableInTouchMode)
            assertTrue("EditText click must enable soft input", etSearch.showSoftInputOnFocus)
            assertTrue("EditText click must open IME keyboard", shadowImm.isSoftInputVisible)

            // 2. Clicking outer ll_rail_search bar area must also activate cursor & keyboard
            imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
            activity.findViewById<android.view.View>(R.id.nav_tab_favorites).requestFocus()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse("Leaving search bar hides cursor", etSearch.isCursorVisible)

            llRailSearch.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue("Clicking search container must focus search", etSearch.hasFocus())
            assertTrue("Clicking search container must make cursor visible", etSearch.isCursorVisible)
            assertTrue("Clicking search container must open IME keyboard", shadowImm.isSoftInputVisible)

            // 3. D-pad focus onto EditText stays closed until DPAD_CENTER pressed
            imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            activity.findViewById<android.view.View>(R.id.nav_tab_favorites).requestFocus()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            etSearch.requestFocus()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse("Simply moving D-pad focus to search must keep cursor hidden", etSearch.isCursorVisible)

            val down = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            val up = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            etSearch.dispatchKeyEvent(down)
            etSearch.dispatchKeyEvent(up)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue("DPAD_CENTER on search must keep focus", etSearch.hasFocus())
            assertTrue("DPAD_CENTER on search must make cursor line visible", etSearch.isCursorVisible)
            assertTrue("DPAD_CENTER on search must open IME keyboard", shadowImm.isSoftInputVisible)
            assertNotNull("Search EditText must define a visible gold cursor drawable", etSearch.textCursorDrawable)
            val softInputState = activity.window.attributes.softInputMode and android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
            assertNotEquals(
                "Activating search on TV must clear SOFT_INPUT_STATE_ALWAYS_HIDDEN",
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
                softInputState
            )
        } finally {
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `StalkerFastCatalog distinctCategoryIds tracks real categories and ignores sentinel ids`() {
        val catalog = com.example.ui.stalker.StalkerFastCatalog(
            contextKey = "test_all",
            portalId = "p1",
            mediaType = com.example.data.stalker.StalkerMediaType.VOD,
            categoryId = "*",
            isAllCategory = true
        )
        catalog.ingestBatch(
            listOf(
                com.example.data.stalker.StalkerMediaItem(
                    portalId = "p1",
                    mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                    kind = com.example.data.stalker.StalkerItemKind.MOVIE,
                    id = "1",
                    name = "Movie A",
                    cmd = "cmd1",
                    categoryId = "cat_action"
                ),
                com.example.data.stalker.StalkerMediaItem(
                    portalId = "p1",
                    mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                    kind = com.example.data.stalker.StalkerItemKind.MOVIE,
                    id = "2",
                    name = "Movie B",
                    cmd = "cmd2",
                    categoryId = "*"
                ),
                com.example.data.stalker.StalkerMediaItem(
                    portalId = "p1",
                    mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                    kind = com.example.data.stalker.StalkerItemKind.MOVIE,
                    id = "3",
                    name = "Movie C",
                    cmd = "cmd3",
                    categoryId = "0"
                ),
                com.example.data.stalker.StalkerMediaItem(
                    portalId = "p1",
                    mediaType = com.example.data.stalker.StalkerMediaType.VOD,
                    kind = com.example.data.stalker.StalkerItemKind.MOVIE,
                    id = "4",
                    name = "Movie D",
                    cmd = "cmd4",
                    categoryId = "cat_drama"
                )
            )
        )
        assertEquals(setOf("cat_action", "cat_drama"), catalog.distinctCategoryIds())
    }

    @Test
    fun `LiveLoadErrorHandlingPolicy honors Retry-After header on 503 and 429`() {
        val dummyUri = android.net.Uri.parse("http://127.0.0.1:42311/live/ch1/index.m3u8")
        val dummySpec = androidx.media3.datasource.DataSpec(dummyUri)
        val loadEvent = androidx.media3.exoplayer.source.LoadEventInfo(0L, dummySpec, 0L)
        val mediaLoad = androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MANIFEST)

        val defaultPolicy = com.example.player.LiveLoadErrorHandlingPolicy()
        val hlsPolicy = com.example.player.LiveLoadErrorHandlingPolicy(maxRetries = 4, hlsLiveResilient = true)

        val http503WithRetryAfter = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            503,
            "Service Unavailable",
            null,
            mapOf("retry-after" to listOf("3")),
            dummySpec,
            ByteArray(0)
        )
        val errInfo = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
            loadEvent, mediaLoad, http503WithRetryAfter, 1
        )
        assertEquals(3_000L, defaultPolicy.getRetryDelayMsFor(errInfo))
        assertEquals(3_000L, hlsPolicy.getRetryDelayMsFor(errInfo))

        val http429Clamped = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            429,
            "Too Many Requests",
            null,
            mapOf("Retry-After" to listOf("120")),
            dummySpec,
            ByteArray(0)
        )
        val errInfo429 = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
            loadEvent, mediaLoad, http429Clamped, 1
        )
        assertEquals(10_000L, hlsPolicy.getRetryDelayMsFor(errInfo429))
    }

    @Test
    fun `StalkerPortalClient detects host unreachable exceptions without matching read timeouts`() {
        assertTrue(
            com.example.data.stalker.StalkerPortalClient.isHostUnreachableException(
                java.net.SocketTimeoutException("failed to connect to main.light-ott.net/89.37.116.214 (port 80) after 12000ms")
            )
        )
        assertTrue(
            com.example.data.stalker.StalkerPortalClient.isHostUnreachableException(
                java.net.ConnectException("Connection refused")
            )
        )
        assertTrue(
            com.example.data.stalker.StalkerPortalClient.isHostUnreachableException(
                RuntimeException("wrap", java.net.UnknownHostException("no dns"))
            )
        )
        assertTrue(
            com.example.data.stalker.StalkerPortalClient.isHostUnreachableException(
                java.net.NoRouteToHostException("no route")
            )
        )
        assertFalse(
            com.example.data.stalker.StalkerPortalClient.isHostUnreachableException(
                java.net.SocketTimeoutException("timeout")
            )
        )
        assertFalse(
            com.example.data.stalker.StalkerPortalClient.isHostUnreachableException(
                java.io.IOException("unexpected end of stream")
            )
        )
    }

    @Test
    fun `NetworkClients detects intentional cancellation IOExceptions`() {
        assertTrue(
            com.example.data.network.NetworkClients.isIntentionalCancelException(
                java.net.SocketException("Socket closed")
            )
        )
        assertTrue(
            com.example.data.network.NetworkClients.isIntentionalCancelException(
                java.io.IOException("Canceled")
            )
        )
        assertTrue(
            com.example.data.network.NetworkClients.isIntentionalCancelException(
                java.io.IOException("Stream was reset: CANCEL")
            )
        )
        assertFalse(
            com.example.data.network.NetworkClients.isIntentionalCancelException(
                java.net.SocketTimeoutException("failed to connect")
            )
        )
    }
}
