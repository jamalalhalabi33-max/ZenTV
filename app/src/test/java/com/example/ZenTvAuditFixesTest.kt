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
    fun faborTvParser_parsesLiveWinnerScoresLocalTimeAndLogos() {
        assertEquals("https://fabor-tv.to/fabor5/", MatchRepository.BASE_URL)
        assertEquals("https://fabor-tv.to/", MatchRepository.BASE_ORIGIN)

        val faborHtml = """
            <div class="AY_Match live" id="m-10846" data-start="2026-12-20 14:00:00+01:00">
              <div class="AY_Inner">
                <div class='MT_Team TM1'>
                  <div class="TM_Logo"><img alt="رايو فاييكانو" src="https://fabor-tv.to/wp-content/uploads/2026/12/rayo.webp" width="70" height="70" loading='lazy'/></div>
                  <div class="TM_Name">رايو فاييكانو</div>
                </div>
                <div class="MT_Data">
                  <span class='MT_Time'><span>14:00</span></span>
                  <span class="MT_Result"><span class="RS-goals winner-score">2</span><span>-</span><span class="RS-goals">1</span></span>
                  <div class='MT_Stat'>مباشر</div>
                </div>
                <div class="MT_Team TM2">
                  <div class="TM_Logo"><img alt="مالقا" src="/wp-content/uploads/2026/12/malaga.webp" width="70" height="70" loading='lazy'/></div>
                  <div class="TM_Name">مالقا</div>
                </div>
              </div>
              <a href="https://fabortvto.kora-live.app/?m=4750744&p=87350" rel="nofollow noopener"><div class='MT_Mask'><div class='MT_MaskText'></div></div></a>
            </div>
            <div class="AY_Match not-started AY_WithJS" id="m-10866" data-start="2026-12-20 16:15:00+01:00">
              <div class="AY_Inner">
                <div class='MT_Team TM1'>
                  <div class="TM_Logo"><img alt="سيلتا فيجو" src="https://fabor-tv.to/wp-content/uploads/2026/12/celta.webp" width="70" height="70"/></div>
                  <div class="TM_Name">سيلتا فيجو</div>
                </div>
                <div class="MT_Data">
                  <span class='MT_Time'><span>16:15</span></span>
                  <span class="MT_Result"><span class="RS-goals">0</span><span>-</span><span class="RS-goals">0</span></span>
                  <div class='MT_Stat'>لم تبدأ بعد</div>
                </div>
                <div class="MT_Team TM2">
                  <div class="TM_Logo"><img alt="أتلتيكو مدريد" src="https://fabor-tv.to/wp-content/uploads/2026/12/atletico.webp" width="70" height="70"/></div>
                  <div class="TM_Name">أتلتيكو مدريد</div>
                </div>
              </div>
              <a href="https://fabor-tv.to/matches/watch-celta-vs-atletico/"><div class='MT_Mask'><div class='MT_MaskText'></div></div></a>
            </div>
        """.trimIndent()

        val matches = MatchHtmlParser.parseTodayMatches(faborHtml)
        assertEquals(2, matches.size)

        val live = matches[0]
        assertEquals("m-10846", live.id)
        assertEquals("4750744", live.externalMatchId)
        assertEquals("رايو فاييكانو", live.homeName)
        assertEquals("مالقا", live.awayName)
        assertEquals("https://fabor-tv.to/wp-content/uploads/2026/12/rayo.webp", live.homeLogo)
        assertEquals("https://fabor-tv.to/wp-content/uploads/2026/12/malaga.webp", live.awayLogo)
        assertEquals("2", live.homeScore)
        assertEquals("1", live.awayScore)
        assertEquals(MatchStatus.LIVE, live.status)
        assertTrue(live.isLiveNow())
        assertTrue(live.startEpochMs > 0L)
        assertEquals("https://fabortvto.kora-live.app/?m=4750744&p=87350", live.watchUrl)

        val upcoming = matches[1]
        assertEquals("m-10866", upcoming.id)
        assertEquals(MatchStatus.NOT_STARTED, upcoming.status)
        assertTrue(upcoming.startEpochMs > live.startEpochMs)
        assertTrue(upcoming.localTimeText.matches(Regex("""\d{2}:\d{2}""")))
    }

    @Test
    fun sireTvParserAndBoardApi_extractMatchesAndLiveHref() {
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
    fun sireTvLiveStrip_parsesLiveCard_preservesKickoff_andResolvesRelativeRedirect() {
        val html = """
            <section class="comp live-strip">
              <a class="card live streamable" href="https://siretv.kora-live.app/?m=4750744" rel="nofollow noopener" target="_blank" data-mid="70542">
                <div class="card-main">
                  <div class="side home"><span class="crest"><img src="/uploads/teams/232.webp" alt="رايو فاييكانو"/></span><span class="tname">رايو فاييكانو</span></div>
                  <div class="mid"><b class="score">0 - 1</b><span class="pill live"><i class="dot"></i>15&#039;</span></div>
                  <div class="side away"><span class="crest"><img src="/uploads/teams/4087.webp" alt="مالقا"/></span><span class="tname">مالقا</span></div>
                </div>
                <div class="card-meta"><span class="mi lg">الدوري الإسباني</span><span class="mi ch">beIN Sports 5 HD</span></div>
              </a>
            </section>
            <section class="comp">
              <h2 class="comp-head"><a href="/league/laliga">La Liga</a></h2>
              <div class="comp-rows">
                <a class="card soon" href="/matches/upcoming" data-mid="70599">
                  <div class="side home"><span class="crest"><img src="/uploads/teams/10.webp"/></span><span class="tname">Home</span></div>
                  <div class="mid"><b class="kick" data-kickoff="2026-12-20T20:00:00Z">20:00</b><span class="pill soon">لم تبدأ</span></div>
                  <div class="side away"><span class="crest"><img src="/uploads/teams/20.webp"/></span><span class="tname">Away</span></div>
                </a>
              </div>
            </section>
        """.trimIndent()

        val parsed = MatchHtmlParser.parseTodayMatches(html)
        assertEquals(2, parsed.size)

        val live = parsed[0]
        assertEquals(MatchStatus.LIVE, live.status)
        assertTrue(live.isLiveNow())
        assertEquals("70542", live.id)
        assertEquals("4750744", live.externalMatchId)
        assertEquals("0", live.homeScore)
        assertEquals("1", live.awayScore)
        assertEquals("https://siretv.kora-live.app/?m=4750744", live.watchUrl)
        assertEquals(0L, live.startEpochMs)

        // Preserve known kickoff timestamp when a match transitions into live-strip without data-kickoff
        val knownKickoffMs = 1_700_000_000_000L
        val previous = listOf(
            live.copy(status = MatchStatus.NOT_STARTED, startEpochMs = knownKickoffMs, localTimeText = "21:00")
        )
        val merged = MatchRepository.preserveKnownKickoffTimes(parsed, previous)
        assertEquals(knownKickoffMs, merged[0].startEpochMs)
        assertEquals(parsed[1].startEpochMs, merged[1].startEpochMs)

        // Verify relative JS redirect resolution keeps query parameters
        val redirectHtml = "<script>location.replace('2908c7d4425d87350.html'+location.search+location.hash);</script>"
        val resolved = MatchStreamResolver.extractRelativeRedirectUrl(
            "https://n2.sirtv.info/hard/2908c7d4425d87351.html?match=4750744",
            redirectHtml
        )
        assertEquals("https://n2.sirtv.info/hard/2908c7d4425d87350.html?match=4750744", resolved)
    }

    @Test
    fun matchStreamResolver_followsHttpRedirectFinalUrlBeforeRelativeJsRedirect() = kotlinx.coroutines.runBlocking {
        val seenRequests = mutableListOf<Pair<String, String>>()
        val result = MatchStreamResolver.resolveWithFinalUrl(
            watchUrl = "https://siretv.kora-live.app/?m=4750744",
            externalMatchId = "70542"
        ) { url, referer ->
            seenRequests.add(url to referer)
            when (url) {
                "https://siretv.kora-live.app/?m=4750744" -> MatchRepository.FetchedPage(
                    finalUrl = "https://n2.sirtv.info/hard/2908c7d4425d87351.html?match=4750744",
                    body = "<script>location.replace('2908c7d4425d87350.html'+location.search+location.hash);</script>"
                )
                "https://n2.sirtv.info/hard/2908c7d4425d87350.html?match=4750744" -> MatchRepository.FetchedPage(
                    finalUrl = url,
                    body = """<script>var s = "https://cdn.example.net/live/stream.m3u8";</script>"""
                )
                else -> MatchRepository.FetchedPage(finalUrl = url, body = "")
            }
        }

        assertEquals(2, seenRequests.size)
        assertEquals(
            "https://n2.sirtv.info/hard/2908c7d4425d87350.html?match=4750744",
            seenRequests[1].first
        )
        assertEquals(
            "https://n2.sirtv.info/hard/2908c7d4425d87351.html?match=4750744",
            seenRequests[1].second
        )
        assertEquals(1, result.servers.size)
        assertEquals("https://cdn.example.net/live/stream.m3u8", result.servers[0].streamUrl)
        assertEquals("https://n2.sirtv.info/", result.servers[0].referer)
        assertEquals("https://n2.sirtv.info", result.servers[0].origin)

        val adIframeRedirectResult = MatchStreamResolver.resolveWithFinalUrl(
            watchUrl = "https://siretv.kora-live.app/?m=99",
            externalMatchId = "99"
        ) { url, _ ->
            when {
                url.contains("siretv.kora-live.app") -> MatchRepository.FetchedPage(
                    finalUrl = "https://n2.sirtv.info/hard/step1.html?match=99",
                    body = """<iframe src="https://doubleclick.net/ad"></iframe><script>window.location.href = 'step2.html'+location.search;</script>"""
                )
                url.contains("step2.html") -> MatchRepository.FetchedPage(
                    finalUrl = url,
                    body = """<script>var s = "https://cdn.example.net/live/99.m3u8";</script>"""
                )
                else -> MatchRepository.FetchedPage(finalUrl = url, body = "")
            }
        }
        assertEquals(1, adIframeRedirectResult.servers.size)
        assertEquals("https://cdn.example.net/live/99.m3u8", adIframeRedirectResult.servers[0].streamUrl)
    }

    @Test
    fun hlsMasterPlaylistParser_andRelativeIframe_workCleanly() = kotlinx.coroutines.runBlocking {
        val master1 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="mp4a.40.2"
            audio/mono.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=854x480
            tracks-v2a1/mono.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            tracks-v1a1/mono.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
            tracks-v3a1/mono.m3u8
        """.trimIndent()
        val mediaOnly = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            seg_1.ts
        """.trimIndent()

        val servers = listOf(
            com.example.data.matches.MatchServer(
                name = "Server 1",
                streamUrl = "https://cdn1.example.com/live/s1/index.m3u8",
                fallbackUrls = listOf("https://cdn2.example.com/live/s1/index.m3u8"),
                referer = "https://embed.example.com/",
                origin = "https://embed.example.com",
                isHls = true
            ),
            com.example.data.matches.MatchServer(
                name = "Server 2",
                streamUrl = "https://cdn1.example.com/live/s2/index.m3u8",
                fallbackUrls = emptyList(),
                referer = "https://embed.example.com/",
                origin = "https://embed.example.com",
                isHls = true
            ),
            com.example.data.matches.MatchServer(
                name = "Server 3",
                streamUrl = "https://cdn1.example.com/live/s3/mono.m3u8",
                fallbackUrls = emptyList(),
                referer = "https://embed.example.com/",
                origin = "https://embed.example.com",
                isHls = true
            )
        )

        val expanded = com.example.data.matches.HlsMasterPlaylistParser.expandServersWithHdVariants(servers) { url, _, _ ->
            when {
                url.contains("/s1/") -> master1
                url.contains("/s2/") -> master1.replace("tracks-v1a1/mono.m3u8", "https://edge.example.com/s2/1080p.m3u8")
                else -> mediaOnly
            }
        }

        assertEquals(listOf("Server 1", "Server 1 HD", "Server 2", "Server 2 HD", "Server 3"), expanded.map { it.name })
        assertEquals("https://cdn1.example.com/live/s1/tracks-v1a1/mono.m3u8", expanded[1].streamUrl)
        assertEquals(listOf("https://cdn2.example.com/live/s1/tracks-v1a1/mono.m3u8"), expanded[1].fallbackUrls)
        assertEquals("https://edge.example.com/s2/1080p.m3u8", expanded[3].streamUrl)
        assertTrue(expanded[3].fallbackUrls.isEmpty())
        assertEquals("Server 1 HD (Max)", com.example.data.matches.HlsMasterPlaylistParser.formatHdLabel("Server 1 HD"))

        // Relative and protocol-relative iframe parsing
        assertEquals(
            "https://n2.sirtv.info/hard/embed.php?m=10",
            MatchStreamResolver.extractPlayerSrc(
                html = """<iframe src="embed.php?m=10"></iframe>""",
                externalMatchId = "10",
                baseUrl = "https://n2.sirtv.info/hard/watch.html"
            )
        )
        assertEquals(
            "https://player.example.net/embed?m=10",
            MatchStreamResolver.extractPlayerSrc(
                html = """<iframe src="//player.example.net/embed?m=10"></iframe>""",
                externalMatchId = "10",
                baseUrl = "https://n2.sirtv.info/hard/watch.html"
            )
        )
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

        // Inside final minute / after kickoff -> wake at kickoff + 1h45m across ALL matches (+250ms jitter buffer)
        val afterPre1 = base + 29L * 60_000L + 250L
        val delayToPostKickoff1 = MatchRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), afterPre1)
        val expectedPost1 = (matchAt1500.startEpochMs + 105L * 60_000L - afterPre1) + 250L
        assertEquals(expectedPost1, delayToPostKickoff1)

        // With multiple matches, wakes at the earliest pending boundary (laterMatch's -1m comes before matchAt1500's +1h45m)
        val delayToNextAcrossAll = MatchRepository.computeNextMatchRefreshDelayMs(
            listOf(matchAt1500, laterMatch),
            base + 35L * 60_000L
        )
        val expectedLaterPre = (laterMatch.startEpochMs - 60_000L - (base + 35L * 60_000L)) + 250L
        assertEquals(expectedLaterPre, delayToNextAcrossAll)

        // After matchAt1500's +1h45m -> returns null when no future refresh boundary remains
        assertNull(MatchRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), matchAt1500.startEpochMs + 105L * 60_000L))
        assertNull(MatchRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), matchAt1500.startEpochMs + 110L * 60_000L))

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
            val homeSlotLp = (homeIv.parent as android.view.View).layoutParams as android.widget.LinearLayout.LayoutParams
            val awaySlotLp = (awayIv.parent as android.view.View).layoutParams as android.widget.LinearLayout.LayoutParams
            assertEquals("Home slot weight must equal 1f for $tier", 1f, homeSlotLp.weight, 0.001f)
            assertEquals("Away slot weight must equal 1f for $tier", 1f, awaySlotLp.weight, 0.001f)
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

    @Test
    fun embedResolution_skipsFetchingPlayerV5_andUpgradesStaleMatchCardUrl() = kotlinx.coroutines.runBlocking {
        val fetchedUrls = mutableListOf<String>()
        val embedSrc = "https://912acsss8af382.siiir.online/playerv5.php?match=4741942&key=298a5fb08863d3e7ec37e2ded1df0ee3"
        val wrapperUrl = "https://n2.sirtv.info/hard/2908c7d4425d87350.html?match=4741942"
        val faborBoardHtml = """
            <div class="AY_Match live" id="m-991" data-start="2026-12-20 15:00:00+01:00">
              <div class="AY_Inner">
                <div class='MT_Team TM1'><div class="TM_Logo"><img src="https://fabor-tv.to/a.webp"/></div><div class="TM_Name">Crystal Palace</div></div>
                <div class="MT_Data"><span class='MT_Time'><span>15:00</span></span><div class='MT_Stat'>مباشر</div></div>
                <div class='MT_Team TM2'><div class="TM_Logo"><img src="https://fabor-tv.to/b.webp"/></div><div class="TM_Name">Sunderland</div></div>
              </div>
              <a href="https://fabortvto.kora-live.app/?m=4741942&p=87350"><div class='MT_Mask'></div></a>
            </div>
        """.trimIndent()

        val result = MatchStreamResolver.resolveWithFinalUrl(
            watchUrl = "https://fabor-tv.to/matches/watch-crystal-palace-vs-sunderland/",
            externalMatchId = "",
            matchCardId = "m-991"
        ) { url, _ ->
            fetchedUrls.add(url)
            when (url) {
                MatchRepository.BASE_URL -> MatchRepository.FetchedPage(url, faborBoardHtml)
                "https://fabortvto.kora-live.app/?m=4741942&p=87350" -> MatchRepository.FetchedPage(
                    finalUrl = wrapperUrl,
                    body = """<iframe id="player"></iframe><script>window.__playerSrc = '$embedSrc';</script>"""
                )
                else -> error("Must not fetch protected embed script URL: $url")
            }
        }

        assertTrue(fetchedUrls.none { it.contains("playerv5") || it.contains("siiir.online") })
        assertTrue(result.servers.isEmpty())
        assertEquals(embedSrc, result.embedUrl)
        assertEquals(wrapperUrl, result.embedReferer)
        assertEquals("https://fabortvto.kora-live.app/?m=4741942&p=87350", result.watchUrl)
        assertEquals(
            "siiir.online",
            com.example.player.MatchWebEmbedViewManager.extractRegistrableDomain("912acsss8af382.siiir.online")
        )
        assertTrue(com.example.player.MatchWebEmbedViewManager.isBlockedAdOrPromoHost("t.me"))
        assertTrue(com.example.player.MatchWebEmbedViewManager.isBlockedAdOrPromoHost("telegram.me"))
        assertTrue(com.example.player.MatchWebEmbedViewManager.isBlockedAdOrPromoHost("doubleclick.net"))
        assertFalse(com.example.player.MatchWebEmbedViewManager.isBlockedAdOrPromoHost("912acsss8af382.siiir.online"))
        assertTrue(com.example.player.MatchWebEmbedViewManager.EMBED_UI_ENHANCER_JS.contains("zen-fs-player"))
        assertTrue(com.example.player.MatchWebEmbedViewManager.EMBED_UI_ENHANCER_JS.contains("zen-hidden-ui"))
        assertTrue(com.example.player.MatchWebEmbedViewManager.EMBED_UI_ENHANCER_JS.contains("sweepPromoNode"))
    }

    @Test
    fun matchPlayerUiController_embedModeIsZeroUiAndPassesDpadToWebView() {
        val activity = org.robolectric.Robolectric.buildActivity(com.example.player.PlayerActivity::class.java)
            .create()
            .get()
        val pv = androidx.media3.ui.PlayerView(activity)
        val controllerRoot = activity.layoutInflater.inflate(com.example.R.layout.view_match_controller, null)
        var closeCalls = 0
        val controller = com.example.player.MatchPlayerUiController(
            activity = activity,
            playerView = pv,
            controllerRoot = controllerRoot,
            onServerSelected = { _, _ -> },
            onClosePlayer = { closeCalls++ }
        )

        controller.setEmbedMode(true)
        assertTrue(controller.isEmbedMode())
        assertFalse(controllerRoot.isClickable)
        assertEquals(android.view.View.GONE, controllerRoot.visibility)
        assertFalse(controller.isControllerVisible())
        val hudGroup = controllerRoot.findViewById<android.view.View>(com.example.R.id.match_hud_group)
        val hsv = controllerRoot.findViewById<android.view.View>(com.example.R.id.hsv_match_servers)
        assertEquals(android.view.View.GONE, hudGroup.visibility)
        assertEquals(android.view.View.GONE, hsv.visibility)

        // Zero-UI embed mode never shows HUD via showController or MENU key, and forwards D-pad/Enter/Space
        controller.showController(focusActiveServer = true)
        assertFalse(controller.isControllerVisible())
        assertFalse(controller.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MENU)))
        assertFalse(controller.isControllerVisible())
        assertFalse(controller.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertFalse(controller.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER)))
        assertFalse(controller.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_SPACE)))

        // BACK exits immediately
        assertTrue(controller.handleKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK)))
        assertEquals(1, closeCalls)

        controller.release()
    }
}
