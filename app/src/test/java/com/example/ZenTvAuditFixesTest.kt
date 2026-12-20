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
import org.junit.Assert.assertNotNull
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

    @Test
    fun tvsiiirLogoCache_parsesPairs_preventsCollisions_andPurgesAt02Am() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cache = com.example.data.matches.TvsiiirLogoCache
        cache.init(context)
        cache.clearForTest()

        val sampleHtml = """
            <div class="AY_Match not-started AY_WithJS" id="m-1">
                <div class="AY_Inner">
                    <div class='MT_Team TM1'>
                        <div class="TM_Logo"><img alt="أرسنال" src="https://tvsiiir.co/wp-content/uploads/2026/12/arsenal.webp" width="70" height="70"/></div>
                        <div class="TM_Name">أرسنال</div>
                    </div>
                    <div class="MT_Data"><span class='MT_Time'>18:00</span></div>
                    <div class='MT_Team TM2'>
                        <div class="TM_Logo"><img alt="مانشستر يونايتد" src="https://tvsiiir.co/wp-content/uploads/2026/12/manutd.webp" width="70" height="70"/></div>
                        <div class="TM_Name">مانشستر يونايتد</div>
                    </div>
                </div>
                <div class="MT_Info"><ul><li><span>x</span></li></ul></div>
                <a href="https://tvsiiir.co/matches/arsenal-vs-manchester-united-%d9%81%d9%8a-%d8%a7%d9%84%d8%af%d9%88%d8%b1%d9%8a-2026-12-20/"><div class='MT_Mask'></div></a>
            </div>
            <div class="AY_Match not-started AY_WithJS" id="m-2">
                <div class="AY_Inner">
                    <div class='MT_Team TM1'>
                        <div class="TM_Logo"><img alt="الأهلي" src="https://tvsiiir.co/wp-content/uploads/2026/12/al-ahly-egypt.webp" width="70" height="70"/></div>
                        <div class="TM_Name">الأهلي</div>
                    </div>
                    <div class="MT_Data"><span class='MT_Time'>20:00</span></div>
                    <div class='MT_Team TM2'>
                        <div class="TM_Logo"><img alt="الرجاء البيضاوي" src="https://tvsiiir.co/wp-content/uploads/2026/12/raja.webp" width="70" height="70"/></div>
                        <div class="TM_Name">الرجاء البيضاوي</div>
                    </div>
                </div>
                <div class="MT_Info"><ul><li><span>x</span></li></ul></div>
                <a href="https://tvsiiir.co/matches/al-ahly-sc-vs-raja-casablanca-2026-12-20/"><div class='MT_Mask'></div></a>
            </div>
            <div class="siir-leagues-picker"><img alt="الدوري الإنجليزي" src="https://tvsiiir.co/wp-content/uploads/2026/12/epl-league.webp"/></div>
        """.trimIndent()

        val index = cache.parseIndexFromHtml(sampleHtml)
        assertEquals(2, index.entries.size)

        // Exact Arabic + English canonical match succeeds; league image ignored
        val matches = listOf(
            com.example.data.matches.SportMatch(
                id = "s1",
                externalMatchId = "1",
                homeName = "Arsenal",
                awayName = "Manchester United",
                homeLogo = "https://siretv.net/old_arsenal.png",
                awayLogo = "https://siretv.net/old_utd.png",
                rawTimeText = "18:00",
                startEpochMs = 1L,
                localTimeText = "18:00",
                status = com.example.data.matches.MatchStatus.NOT_STARTED,
                watchUrl = ""
            ),
            // Saudi Al-Ahli must NOT receive Egyptian Al Ahly SC crest!
            com.example.data.matches.SportMatch(
                id = "s2",
                externalMatchId = "2",
                homeName = "الأهلي السعودي",
                awayName = "الفتح",
                homeLogo = "https://siretv.net/old_ahli_saudi.png",
                awayLogo = "https://siretv.net/old_fateh.png",
                rawTimeText = "21:00",
                startEpochMs = 2L,
                localTimeText = "21:00",
                status = com.example.data.matches.MatchStatus.NOT_STARTED,
                watchUrl = ""
            )
        )

        val enriched = cache.applyLogosToMatches(matches, index)
        assertEquals("https://tvsiiir.co/wp-content/uploads/2026/12/arsenal.webp", enriched[0].homeLogo)
        assertEquals("https://tvsiiir.co/wp-content/uploads/2026/12/manutd.webp", enriched[0].awayLogo)
        assertEquals("https://siretv.net/old_ahli_saudi.png", enriched[1].homeLogo)
        assertEquals("https://siretv.net/old_fateh.png", enriched[1].awayLogo)
        assertNull(index.resolveSingleTeam("الدوري الإنجليزي"))

        // Verify disk round-trip and 02:00 AM purge lifecycle
        val json = cache.serializeIndex(index)
        val restored = cache.deserializeIndex(json)
        assertNotNull(restored)
        assertEquals(2, restored!!.entries.size)

        val before02 = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 20, 1, 30, 0) }.timeInMillis
        val after02 = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 20, 2, 5, 0) }.timeInMillis
        assertFalse(cache.purgeIfDue(before02))
        assertTrue(cache.purgeIfDue(after02))
        cache.clearForTest()
    }

    @Test
    fun matchesAdapter_usesSymmetricSquareLogosAcrossAllTiers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val parent = android.widget.FrameLayout(context)
        val adapter = com.example.ui.adapter.MatchesAdapter { _, _ -> }
        val sample = listOf(
            com.example.data.matches.SportMatch(
                id = "m1",
                externalMatchId = "m1",
                homeName = "Team A",
                awayName = "Team B",
                homeLogo = "",
                awayLogo = "",
                rawTimeText = "19:00",
                startEpochMs = 1L,
                localTimeText = "19:00",
                status = com.example.data.matches.MatchStatus.NOT_STARTED,
                watchUrl = ""
            )
        )
        adapter.submitList(sample)
        val holder = adapter.onCreateViewHolder(parent, 0)
        val homeIv = holder.itemView.findViewById<android.widget.ImageView>(com.example.R.id.iv_match_home_logo)
        val awayIv = holder.itemView.findViewById<android.widget.ImageView>(com.example.R.id.iv_match_away_logo)

        for (tier in com.example.ui.adapter.MatchesAdapter.LayoutTier.values()) {
            holder.bind(sample[0], 0L, tier)
            assertEquals("Home logo must be square for $tier", homeIv.layoutParams.width, homeIv.layoutParams.height)
            assertEquals("Away logo must be square for $tier", awayIv.layoutParams.width, awayIv.layoutParams.height)
            assertEquals("Home & away logo sizes must match for $tier", homeIv.layoutParams.width, awayIv.layoutParams.width)
            assertEquals("Home & away logo padding must match for $tier", homeIv.paddingLeft, awayIv.paddingLeft)
        }
    }

    @Test
    fun zenMotion_momentumBounce_isMonotonicStrictlyCappedAndSmooth() {
        val density = 2.0f
        val viewportH = 1200f
        val maxCap = minOf(viewportH * 0.085f, 44f * density)

        assertEquals(0f, ZenMotion.computeMomentumBouncePx(0f, viewportH, density), 0.001f)
        assertEquals(0f, ZenMotion.computeMomentumBouncePx(400f * density, viewportH, density), 0.001f)

        val slow = ZenMotion.computeMomentumBouncePx(900f * density, viewportH, density)
        val fast = ZenMotion.computeMomentumBouncePx(2500f * density, viewportH, density)
        val extreme = ZenMotion.computeMomentumBouncePx(25000f * density, viewportH, density)
        assertTrue(slow > 0f)
        assertTrue(fast > slow)
        assertTrue(extreme >= fast)
        assertTrue(extreme <= maxCap + 0.01f)

        // Critically-damped single-impulse starts at 0, peaks cleanly near 1, ends at 0
        assertEquals(0f, ZenMotion.criticallyDampedImpulse(0f), 0.0001f)
        assertEquals(0f, ZenMotion.criticallyDampedImpulse(1f), 0.0001f)
        var peak = 0f
        for (i in 0..100) {
            val v = ZenMotion.criticallyDampedImpulse(i / 100f)
            assertTrue("Impulse must stay >= 0 at $i%", v >= 0f)
            assertTrue("Impulse must stay <= 1 at $i%", v <= 1.001f)
            if (v > peak) peak = v
        }
        assertTrue("Impulse peak should reach near 1.0, got $peak", peak >= 0.96f)
    }
}
