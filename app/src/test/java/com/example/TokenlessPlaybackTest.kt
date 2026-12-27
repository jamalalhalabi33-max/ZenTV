package com.example

import android.content.Context
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.SettingsManager
import com.example.data.settings.StarterTab
import com.example.data.stalker.StalkerItemKind
import com.example.data.stalker.StalkerMediaItem
import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.player.PlayerActivity
import com.example.player.StalkerHlsProxyManager
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.view.ZenRiveSwitchView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TokenlessPlaybackTest {

    private fun themedContext(): Context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext(),
        R.style.Theme_ZenTV
    )

    @Test
    fun `toTokenlessPlayUrl strips tokens and rewrites live extension accurately`() {
        val liveInput =
            "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=ts&play_token=G5Eqw7Nrit"
        assertEquals(
            "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=m3u8",
            StalkerPortalClient.toTokenlessPlayUrl(liveInput, StalkerMediaType.ITV, preferLiveM3u8 = true)
        )
        assertEquals(
            "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=ts",
            StalkerPortalClient.toTokenlessPlayUrl(liveInput, StalkerMediaType.ITV, preferLiveM3u8 = false)
        )

        val preRedirectLive =
            "http://main.light-ott.net:80/play/live.php?mac=00:1B:79:41:33:CA&stream=1312832&extension=m3u8"
        assertEquals(
            preRedirectLive,
            StalkerPortalClient.toTokenlessPlayUrl(preRedirectLive, StalkerMediaType.ITV, preferLiveM3u8 = true)
        )

        val movieInput =
            "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&play_token=maDdCa7QAC&type=movie"
        assertEquals(
            "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&type=movie",
            StalkerPortalClient.toTokenlessPlayUrl(movieInput, StalkerMediaType.VOD, preferLiveM3u8 = true)
        )

        val seriesInput =
            "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&token=abc123&type=series"
        assertEquals(
            "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&type=series",
            StalkerPortalClient.toTokenlessPlayUrl(seriesInput, StalkerMediaType.SERIES, preferLiveM3u8 = true)
        )

        val nonPlayPhp = "https://edge02.cdn.omxx.net/live/ar/qa/bein/bein_sport_1_fhd/index.m3u8?token=keep"
        assertEquals(
            nonPlayPhp,
            StalkerPortalClient.toTokenlessPlayUrl(nonPlayPhp, StalkerMediaType.ITV, preferLiveM3u8 = true)
        )
    }

    @Test
    fun `resolvePlaybackUrl in tokenless mode short-circuits play php commands without network`() {
        val portal = StalkerPortal(
            id = "p_tok",
            name = "TestPortal",
            portalUrl = "http://127.0.0.1:9/c/",
            endpointUrl = "http://127.0.0.1:9/server/load.php",
            macAddress = "00:1A:79:A0:E1:74",
            serialNumber = "SN123",
            deviceId = "DEV123",
            lastToken = "OLD_TOKEN"
        )
        val item = StalkerMediaItem(
            id = "2521109",
            portalId = portal.id,
            mediaType = StalkerMediaType.ITV,
            kind = StalkerItemKind.CHANNEL,
            name = "Test Channel",
            cmd = "ffrt http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=ts&play_token=G5Eqw7Nrit"
        )

        val client = StalkerPortalClient()
        val (_, resolved) = client.resolvePlaybackUrl(
            portal = portal,
            item = item,
            preferLiveM3u8 = true,
            tokenlessMode = true
        )
        assertEquals(
            "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=m3u8",
            resolved
        )

        val movieItem = item.copy(
            id = "2066627",
            mediaType = StalkerMediaType.VOD,
            kind = StalkerItemKind.MOVIE,
            cmd = "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&play_token=maDdCa7QAC&type=movie"
        )
        val (_, resolvedMovie) = client.resolvePlaybackUrl(
            portal = portal,
            item = movieItem,
            preferLiveM3u8 = true,
            tokenlessMode = true
        )
        assertEquals(
            "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&type=movie",
            resolvedMovie
        )
    }

    @Test
    fun `tokenless mode disables stalkerhek proxy and token handling and re-enabling stalkerhek clears tokenless`() {
        val context = themedContext()
        val settings = SettingsManager(context)
        settings.setTokenlessPlaybackEnabled(false)
        settings.setStalkerhekEnabled(true)

        assertFalse(settings.isTokenlessPlaybackEnabled())
        assertTrue(settings.isStalkerhekEnabled())
        assertTrue(settings.isTokenHandlingEnabled())
        assertTrue(StalkerHlsProxyManager.isEnabled(context))

        settings.setStalkerhekEnabled(false)
        assertFalse(settings.isStalkerhekEnabled())
        assertFalse(settings.isTokenHandlingEnabled())
        assertFalse(StalkerHlsProxyManager.isEnabled(context))

        settings.setStalkerhekEnabled(true)
        assertTrue(settings.isTokenHandlingEnabled())

        val portal = StalkerPortal(
            id = "p_proxy",
            name = "TestPortal",
            portalUrl = "http://127.0.0.1:9/c/",
            endpointUrl = "http://127.0.0.1:9/server/load.php",
            macAddress = "00:1A:79:A0:E1:74",
            serialNumber = "SN123",
            deviceId = "DEV123",
            lastToken = "TOK"
        )
        val item = StalkerMediaItem(
            id = "1312832",
            portalId = portal.id,
            mediaType = StalkerMediaType.ITV,
            kind = StalkerItemKind.CHANNEL,
            name = "Channel",
            cmd = "http://main.light-ott.net:80/play/live.php?mac=00:1B:79:41:33:CA&stream=1312832&extension=m3u8"
        )

        settings.setTokenlessPlaybackEnabled(true)
        assertTrue(settings.isTokenlessPlaybackEnabled())
        assertFalse(settings.isStalkerhekEnabled())
        assertFalse(settings.isTokenHandlingEnabled())
        assertFalse(StalkerHlsProxyManager.isEnabled(context))
        assertNull(
            StalkerHlsProxyManager.prepareLiveStream(
                context = context,
                portal = portal,
                item = item,
                resolvedUrl = item.cmd,
                headers = emptyMap()
            )
        )

        settings.setStalkerhekEnabled(true)
        assertFalse(settings.isTokenlessPlaybackEnabled())
        assertTrue(settings.isStalkerhekEnabled())
        assertTrue(settings.isTokenHandlingEnabled())
        assertTrue(StalkerHlsProxyManager.isEnabled(context))
    }

    @Test
    fun `buildStreamIntent rewrites play php urls and strips auth and fallback ts in tokenless mode`() {
        val context = themedContext()
        val settings = SettingsManager(context)
        val builtIn = settings.getInstalledVideoPlayers().first {
            it.packageName == SettingsManager.PACKAGE_BUILT_IN
        }
        settings.setPreferredPlayer(builtIn)
        settings.setFullHlsModeEnabled(true)
        settings.setTokenlessPlaybackEnabled(true)

        val liveIntent = settings.buildStreamIntent(
            streamUrl = "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=ts&play_token=G5Eqw7Nrit",
            headers = mapOf("Authorization" to "Bearer SECRET", "User-Agent" to "ZenTV"),
            isVod = false,
            fallbackTsUrl = "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=ts&play_token=G5Eqw7Nrit"
        )
        assertNotNull(liveIntent)
        assertEquals(
            "http://main.light-ott.net:80/play/live.php?mac=00:1A:79:A0:E1:74&stream=2521109&extension=m3u8",
            liveIntent!!.dataString
        )
        assertNull(liveIntent.getStringExtra(PlayerActivity.EXTRA_FALLBACK_TS_URL))
        assertNull("Authorization header must be stripped in tokenless mode", liveIntent.getStringExtra("header_Authorization"))
        assertEquals("Non-auth headers should be preserved", "ZenTV", liveIntent.getStringExtra("header_User-Agent"))

        val movieIntent = settings.buildStreamIntent(
            streamUrl = "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&play_token=maDdCa7QAC&type=movie",
            headers = mapOf("Authorization" to "Bearer SECRET"),
            isVod = true
        )
        assertNotNull(movieIntent)
        assertEquals(
            "http://main.light-ott.net:80/play/movie.php?mac=00:1B:79:41:33:CA&stream=2066627.mkv&type=movie",
            movieIntent!!.dataString
        )
    }

    @Test
    fun `PlayerAdapter displays Tokenless playback with key_off icon and toggles Stalkerhek off`() {
        val context = themedContext()
        val settings = SettingsManager(context)
        settings.setTokenlessPlaybackEnabled(false)
        settings.setStalkerhekEnabled(true)

        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onStalkerhekToggle = { enabled ->
                settings.setStalkerhekEnabled(enabled)
            },
            onTokenlessPlaybackToggle = { enabled ->
                settings.setTokenlessPlaybackEnabled(enabled)
            }
        )
        adapter.submitData(
            newList = settings.getInstalledVideoPlayers(),
            currentPrefPackage = SettingsManager.PACKAGE_BUILT_IN,
            starterTab = StarterTab.FAVORITES,
            matchSourceMode = MatchSourceMode.DEFAULT,
            fullHlsModeEnabled = false,
            stalkerhekEnabled = settings.isStalkerhekEnabled(),
            tokenlessPlaybackEnabled = settings.isTokenlessPlaybackEnabled()
        )

        val rv = RecyclerView(context).apply {
            itemAnimator = null
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            measure(
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(3200, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 800, 3200)
        }

        val tokenlessRow = rv.findViewWithTag<View>(PlayerAdapter.TAG_TOKENLESS_PLAYBACK)
        val stalkerhekRow = rv.findViewWithTag<View>(PlayerAdapter.TAG_STALKERHEK)
        assertNotNull("Tokenless playback row must appear in Settings", tokenlessRow)
        assertNotNull("Stalkerhek row must appear in Settings", stalkerhekRow)

        val title = tokenlessRow.findViewById<TextView>(R.id.tv_player_name).text.toString()
        assertEquals(context.getString(R.string.setting_tokenless_playback_title), title)
        val icon = tokenlessRow.findViewById<ImageView>(R.id.iv_player_icon)
        assertNotNull(icon.drawable)

        val tokenlessSwitch = tokenlessRow.findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle)
        val stalkerhekSwitch = stalkerhekRow.findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle)
        assertFalse(tokenlessSwitch.isChecked)
        assertTrue(stalkerhekSwitch.isChecked)

        tokenlessSwitch.performClick()
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(3200, View.MeasureSpec.EXACTLY)
        )
        rv.layout(0, 0, 800, 3200)

        assertTrue("Tokenless should now be enabled", settings.isTokenlessPlaybackEnabled())
        assertFalse("Stalkerhek should automatically turn off", settings.isStalkerhekEnabled())
        assertFalse("All token handling should be off", settings.isTokenHandlingEnabled())
        assertTrue(
            rv.findViewWithTag<View>(PlayerAdapter.TAG_TOKENLESS_PLAYBACK)
                .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle).isChecked
        )
        assertFalse(
            rv.findViewWithTag<View>(PlayerAdapter.TAG_STALKERHEK)
                .findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle).isChecked
        )
    }
}
