package com.example

import com.example.data.matches.FootballTeamLogoResolver
import com.example.data.network.NetworkClients
import com.example.data.search.SearchMatcher
import com.example.player.LiveHlsUrlResolver
import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimizationVerificationTest {

    @Test
    fun searchMatcher_filterAndRank_preservesOrderOnTiesAndRanksExactFirst() {
        val items = listOf(
            "SuperSports HD",
            "beIN Sports 2",
            "Sports",
            "Sports News",
            "Cinema 1"
        )
        val ranked = SearchMatcher.filterAndRank(items, "Sports") { it }
        assertEquals(
            listOf("Sports", "Sports News", "beIN Sports 2", "SuperSports HD"),
            ranked
        )

        val tiedWordBoundary = listOf("Super Sports HD", "beIN Sports 2")
        assertEquals(tiedWordBoundary, SearchMatcher.filterAndRank(tiedWordBoundary, "Sports") { it })
    }

    @Test
    fun footballTeamLogoResolver_lazyTables_resolveEnglishAndArabicHints() {
        assertEquals("Real Madrid CF", FootballTeamLogoResolver.lookupWikipediaTitleHint("ريال مدريد"))
        assertEquals("FC Barcelona", FootballTeamLogoResolver.lookupWikipediaTitleHint("برشلونة"))
        assertEquals("https://a.espncdn.com/i/teamlogos/soccer/500/86.png", FootballTeamLogoResolver.lookupBuiltInPngUrl("Real Madrid"))
        assertTrue(FootballTeamLogoResolver.toSearchQuery("باريس سان جيرمان").contains("Paris", ignoreCase = true))
    }

    @Test
    fun networkClients_shareBackgroundPoolAndIsolatePlaybackClients() {
        val base = NetworkClients.baseClient
        val vod = NetworkClients.vodClient
        val portal = NetworkClients.portalClient
        val live = NetworkClients.liveBaseClient
        val match = NetworkClients.matchClient
        val epg = NetworkClients.epgClient
        val translator = NetworkClients.translatorClient
        val probe = NetworkClients.liveProbeClient
        val proxyPlaylist = NetworkClients.proxyPlaylistClient
        val proxyPump = NetworkClients.proxyStreamPumpClient

        // Background/UI clients share one evictable pool
        assertSame(base.connectionPool, match.connectionPool)
        assertSame(base.connectionPool, epg.connectionPool)
        assertSame(base.connectionPool, translator.connectionPool)
        assertTrue(NetworkClients.isPoolInitialized())

        // Playback, portal, live, probe, and proxy clients stay isolated from background eviction
        assertTrue(base.connectionPool !== portal.connectionPool)
        assertTrue(base.connectionPool !== vod.connectionPool)
        assertTrue(base.connectionPool !== live.connectionPool)
        assertTrue(base.connectionPool !== probe.connectionPool)
        assertTrue(base.connectionPool !== proxyPlaylist.connectionPool)
        assertTrue(base.connectionPool !== proxyPump.connectionPool)
        assertTrue(proxyPlaylist.connectionPool !== proxyPump.connectionPool)
        assertTrue(base.dispatcher !== live.dispatcher)
        assertTrue(base.dispatcher !== vod.dispatcher)

        // Portal and proxy clients use system DNS so Stalker DDNS/load balancers never serve stale cached IPs
        assertSame(okhttp3.Dns.SYSTEM, portal.dns)
        assertSame(okhttp3.Dns.SYSTEM, proxyPlaylist.dns)
        assertSame(okhttp3.Dns.SYSTEM, proxyPump.dns)

        assertEquals(listOf(Protocol.HTTP_1_1), vod.protocols)
        assertEquals(listOf(Protocol.HTTP_1_1), proxyPlaylist.protocols)
        assertEquals(listOf(Protocol.HTTP_1_1), proxyPump.protocols)
        assertTrue(portal.protocols.contains(Protocol.HTTP_2))
        assertFalse(probe.followRedirects)
        assertFalse(probe.retryOnConnectionFailure)
        assertFalse(proxyPlaylist.followRedirects)
        assertFalse(proxyPump.followRedirects)
    }

    @Test
    fun liveHlsResolver_blockingProbe_resolvesAndFallsBackToOriginalTs() {
        LiveHlsUrlResolver.setProbeOverrideForTest { url, _ ->
            url.endsWith("extension=m3u8")
        }
        try {
            val hlsResult = LiveHlsUrlResolver.resolveWithTsFallbackBlocking(
                originalUrl = "http://stream.example.com/play?id=10&extension=ts",
                fullHlsEnabled = true
            )
            assertTrue(hlsResult.isHls)
            assertFalse(hlsResult.usedFallbackTs)
            assertEquals("http://stream.example.com/play?id=10&extension=m3u8", hlsResult.url)

            LiveHlsUrlResolver.setProbeOverrideForTest { _, _ -> false }
            val fallbackResult = LiveHlsUrlResolver.resolveWithTsFallbackBlocking(
                originalUrl = "http://stream.example.com/live/99.ts",
                fullHlsEnabled = true
            )
            assertFalse(fallbackResult.isHls)
            assertTrue(fallbackResult.usedFallbackTs)
            assertEquals("http://stream.example.com/live/99.ts", fallbackResult.url)
        } finally {
            LiveHlsUrlResolver.setProbeOverrideForTest(null)
        }
    }

    @Test
    fun rustEngineBridge_unloadedInJvm_keepsFullRustFlagDisabledAndSafeCallsNull() {
        assertFalse(BuildConfig.RUST_BACKEND_ENABLED)
        assertFalse(com.stalkerhek.tv.engine.RustEngineBridge.isFullRustBackendActive)
        assertEquals(null, com.stalkerhek.tv.engine.RustEngineBridge.safeInit("/tmp/test"))
        assertEquals(null, com.stalkerhek.tv.engine.RustEngineBridge.safeRegisterLiveStream("{}"))
        assertEquals(null, com.stalkerhek.tv.engine.RustEngineBridge.safeGetLiveProxyStatus())
        assertEquals(null, com.stalkerhek.tv.engine.RustEngineBridge.safeTrimMemory(15))
        assertFalse(com.example.player.StalkerHlsProxyManager.isNativeEngineInitialized())
    }
}
