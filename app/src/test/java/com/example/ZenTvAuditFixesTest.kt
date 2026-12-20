package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.image.TvImageLoader
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.MatchHtmlParser
import com.example.data.matches.MatchRepository
import com.example.data.matches.MatchStatus
import com.example.data.matches.MatchStreamResolver
import com.example.data.matches.SportMatch
import com.example.player.PlayerStreamHelpers
import com.example.ui.util.AdaptiveSquircleLogoLayout
import com.example.ui.util.ZenMotion
import java.io.File
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZenTvAuditFixesTest {

    @Test
    fun sireTvParserAndBoardApi_extractMatchesAndLiveHref() {
        assertEquals("https://siretv.net/", MatchRepository.BASE_URL)

        val html = """
            <section class="comp">
              <h2 class="comp-head"><a href="/league/epl">Premier League</a></h2>
              <div class="comp-rows">
                <a class="card soon" href="/matches/arsenal-vs-chelsea" data-mid="70542">
                  <div class="side home"><span class="crest"><img src="/uploads/teams/1.webp"/></span><span class="tname">Arsenal</span></div>
                  <div class="mid"><b class="kick" data-kickoff="2026-12-20T15:00:00Z">15:00</b><span class="pill soon">لم تبدأ</span></div>
                  <div class="side away"><span class="crest"><img src="/uploads/teams/2.webp"/></span><span class="tname">Chelsea</span></div>
                  <span class="mi ch">beIN Sports 1</span>
                </a>
                <a class="card ended" href="/matches/real-vs-barca" data-mid="70543">
                  <div class="side home"><span class="crest"><img src="/uploads/teams/3.webp"/></span><span class="tname">Real Madrid</span></div>
                  <div class="mid"><b class="score">3 - 0</b><span class="pill ended">انتهت</span></div>
                  <div class="side away"><span class="crest"><img src="/uploads/teams/4.webp"/></span><span class="tname">Barcelona</span></div>
                </a>
              </div>
            </section>
        """.trimIndent()

        val matches = MatchHtmlParser.parseSireTvMatches(html)
        assertEquals(2, matches.size)

        val m1 = matches[0]
        assertEquals("70542", m1.externalMatchId)
        assertEquals("Arsenal", m1.homeName)
        assertEquals("Chelsea", m1.awayName)
        assertEquals("Premier League", m1.leagueName)
        assertEquals("beIN Sports 1", m1.channelLabel)
        assertEquals(MatchStatus.NOT_STARTED, m1.status)
        assertEquals("https://siretv.net/matches/arsenal-vs-chelsea", m1.watchUrl)
        assertTrue(m1.homeLogo.orEmpty().contains("/uploads/teams/1.webp"))
        assertTrue(m1.startEpochMs > 0L)

        val m2 = matches[1]
        assertEquals(MatchStatus.FINISHED, m2.status)
        assertEquals("3", m2.homeScore)
        assertEquals("0", m2.awayScore)

        val boardOff = """{"rows":{"70542":{"state":"soon","stream":0,"href":"/matches/arsenal-vs-chelsea"}}}"""
        val boardOn = """{"rows":{"70542":{"state":"live","stream":1,"href":"/live/70542"}}}"""
        assertNull(MatchStreamResolver.extractBoardLiveHref(boardOff, "70542"))
        assertEquals("/live/70542", MatchStreamResolver.extractBoardLiveHref(boardOn, "70542"))
    }

    @Test
    fun smartMatchRefresh_beinCache_and02AmPurgeCalculation() {
        val base = 1_700_000_000_000L
        val matchAt1500 = SportMatch(
            id = "1",
            externalMatchId = "1",
            homeName = "A",
            awayName = "B",
            homeLogo = "",
            awayLogo = "",
            homeScore = null,
            awayScore = null,
            rawTimeText = "15:00",
            startEpochMs = base + 30L * 60_000L, // 30 minutes from base
            localTimeText = "15:00",
            status = MatchStatus.NOT_STARTED,
            watchUrl = "https://siretv.net/matches/1"
        )
        val laterMatch = matchAt1500.copy(id = "2", startEpochMs = base + 90L * 60_000L)

        // Should wake at 14:59 (29 minutes from base, +250ms jitter buffer)
        val delayToPreKickoff = MatchRepository.computeNextMatchRefreshDelayMs(listOf(laterMatch, matchAt1500), base)
        assertEquals(29L * 60_000L + 250L, delayToPreKickoff)

        // Inside final minute -> wake at kickoff
        val delayToKickoff = MatchRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), base + 29L * 60_000L + 250L)
        assertEquals(60_000L, delayToKickoff)

        // All matches started -> null (stops periodic polling)
        assertNull(MatchRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), base + 35L * 60_000L))

        // beIN cache TTL is 24 hours
        assertEquals(24L * 60L * 60L * 1000L, BeinArabicEpgRepository.CACHE_TTL_MS)

        // 02:00 AM local purge calculation
        val calBefore = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 20, 1, 15, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val purgeBefore = Calendar.getInstance().apply { timeInMillis = TvImageLoader.computeNextLocal02AmMs(calBefore.timeInMillis) }
        assertEquals(20, purgeBefore.get(Calendar.DAY_OF_MONTH))
        assertEquals(2, purgeBefore.get(Calendar.HOUR_OF_DAY))

        val calAfter = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 20, 2, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val purgeAfter = Calendar.getInstance().apply { timeInMillis = TvImageLoader.computeNextLocal02AmMs(calAfter.timeInMillis) }
        assertEquals(21, purgeAfter.get(Calendar.DAY_OF_MONTH))
        assertEquals(2, purgeAfter.get(Calendar.HOUR_OF_DAY))
    }

    @Test
    fun rgb565_hevcCodec_splashFade_andSvgTransparencyCheck() {
        assertTrue(TvImageLoader.isSafeForRgb565("https://example.com/poster.jpg"))
        assertTrue(TvImageLoader.isSafeForRgb565("https://example.com/poster.jpeg?w=400"))
        assertTrue(TvImageLoader.isSafeForRgb565("data:image/jpeg;base64,/9j/4AAQ"))
        assertFalse(TvImageLoader.isSafeForRgb565("https://example.com/logo.png"))
        assertFalse(TvImageLoader.isSafeForRgb565("https://example.com/logo.svg"))
        assertFalse(TvImageLoader.isSafeForRgb565("https://example.com/team.webp"))
        assertFalse(TvImageLoader.isSafeForRgb565("https://example.com/photo.jpg", File("cached.png")))
        assertFalse(TvImageLoader.isSafeForRgb565("https://example.com/photo.jpg", File("cached.svg")))

        assertTrue(PlayerStreamHelpers.isPreferredAmlogicVideoCodec("OMX.amlogic.hevc.decoder.awesome"))
        assertTrue(PlayerStreamHelpers.isPreferredAmlogicVideoCodec("c2.amlogic.hevc.decoder"))
        assertFalse(PlayerStreamHelpers.isPreferredAmlogicVideoCodec("OMX.amlogic.hevc.decoder.awesome.secure"))
        assertFalse(PlayerStreamHelpers.isPreferredAmlogicVideoCodec("OMX.google.hevc.decoder"))

        assertEquals(900L, ZenMotion.SPLASH_FADE_DURATION_MS)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val layout = AdaptiveSquircleLogoLayout(context)

        // Opaque bitmap -> false (may use squircle full-bleed)
        val opaque = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        opaque.eraseColor(Color.rgb(89, 50, 137))
        opaque.setHasAlpha(true)
        assertFalse(layout.checkHasTransparentBackground(opaque))

        // beIN-style bitmap: top/left/bottom-left opaque, bottom-right transparent -> true (never crop)
        val beinLike = Bitmap.createBitmap(60, 40, Bitmap.Config.ARGB_8888)
        beinLike.eraseColor(Color.rgb(89, 50, 137))
        for (y in 20 until 40) {
            for (x in 40 until 60) {
                beinLike.setPixel(x, y, Color.TRANSPARENT)
            }
        }
        assertTrue(layout.checkHasTransparentBackground(beinLike))
    }
}
