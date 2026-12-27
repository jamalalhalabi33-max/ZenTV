package com.example

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.MatchStatus
import com.example.data.matches.SportMatch
import com.example.data.model.VideoPlayerApp
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.SettingsManager
import com.example.data.settings.StarterTab
import com.example.ui.adapter.PlayerAdapter
import com.example.ui.view.ZenRiveSwitchView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BeinEpgAndHideSettingTest {

    private fun themedContext(): Context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext(),
        R.style.Theme_ZenTV
    )

    @After
    fun tearDown() {
        BeinArabicEpgRepository.primaryEpgUrlsOverride = null
        BeinArabicEpgRepository.yallakoraUrlOverride = null
        BeinArabicEpgRepository.fallbackXmltvUrlsOverride = null
        BeinArabicEpgRepository.clearCachesForTest()
    }

    private fun startMockHttpServer(handler: (requestPath: String) -> Pair<Int, String>): Pair<ServerSocket, Int> {
        val server = ServerSocket(0)
        val port = server.localPort
        Thread {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val firstLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val path = firstLine.split(' ').getOrNull(1).orEmpty()
                        val (code, body) = handler(path)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val statusText = if (code == 200) "OK" else "Error"
                        val resp = "HTTP/1.1 $code $statusText\r\n" +
                            "Content-Type: application/xml; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().write(bytes)
                        s.getOutputStream().flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply {
            isDaemon = true
            start()
        }
        return server to port
    }

    private fun makeMatch(
        id: String,
        home: String,
        away: String,
        startEpochMs: Long
    ) = SportMatch(
        id = id,
        externalMatchId = id,
        homeName = home,
        awayName = away,
        homeLogo = "",
        awayLogo = "",
        rawTimeText = "20:00",
        startEpochMs = startEpochMs,
        localTimeText = "20:00",
        status = MatchStatus.LIVE,
        watchUrl = "http://default.stream/$id"
    )

    @Test
    fun `al7omed bein-epg parses MENA channels 1-9, skips AFC Xtra Max News NBA 4K FTA and non-football, and matches Arabic teams`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        BeinArabicEpgRepository.init(ctx)
        BeinArabicEpgRepository.clearCachesForTest()

        val nowMs = Calendar.getInstance(TimeZone.getTimeZone("GMT+03:00")).apply {
            set(Calendar.HOUR_OF_DAY, 19)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dateStamp = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT+03:00")
        }.format(Date(nowMs))

        val guideXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="beINSports1.qa@MENA"><display-name>beIN SPORTS 1</display-name></channel>
              <channel id="beINSports2.qa@MENA"><display-name>beIN SPORTS 2</display-name></channel>
              <channel id="beINSports3.qa@MENA"><display-name>beIN SPORTS 3</display-name></channel>
              <channel id="beINSports.qa@MENA"><display-name>beIN SPORTS</display-name></channel>
              <channel id="beINSportsAFC1.qa@SD"><display-name>beIN SPORTS AFC 1</display-name></channel>
              <channel id="beINSportsXtra1.qa@SD"><display-name>beIN SPORTS Xtra 1</display-name></channel>
              <channel id="beINSportsMax1.qa@MENA"><display-name>beIN SPORTS Max 1</display-name></channel>
              <channel id="beINSportsNews.qa@SD"><display-name>beIN SPORTS News</display-name></channel>
              <channel id="beINSportsNBA.qa@SD"><display-name>beIN SPORTS NBA</display-name></channel>
              <channel id="beIN4K.qa@SD"><display-name>beIN 4K</display-name></channel>

              <programme start="${dateStamp}183000 +0300" stop="${dateStamp}203000 +0300" channel="beINSports1.qa@MENA">
                <title>Crystal Palace vs Arsenal - English Premier League 2026/2027 - Week 17</title>
              </programme>
              <programme start="${dateStamp}190000 +0300" stop="${dateStamp}210000 +0300" channel="beINSports2.qa@MENA">
                <title>Al Nassr Club (KSA) vs Al Wasl FC (UAE) - AFC Champions League Elite 2026/2027 - MD 3</title>
              </programme>
              <programme start="${dateStamp}200000 +0300" stop="${dateStamp}220000 +0300" channel="beINSports3.qa@MENA">
                <title>Zamalek (EGY) vs Club Africain (TUN) - CAF Champions League 2026/27 MD1</title>
              </programme>

              <!-- Non-match / non-football programs on ch1-ch3 that MUST be skipped -->
              <programme start="${dateStamp}150000 +0300" stop="${dateStamp}160000 +0300" channel="beINSports1.qa@MENA">
                <title>Spain vs Argentina - FIP World Cup Padel</title>
              </programme>
              <programme start="${dateStamp}160000 +0300" stop="${dateStamp}170000 +0300" channel="beINSports1.qa@MENA">
                <title>EPL Highlights: Arsenal vs Chelsea</title>
              </programme>
              <programme start="${dateStamp}170000 +0300" stop="${dateStamp}180000 +0300" channel="beINSports2.qa@MENA">
                <title>Real Madrid vs Barcelona (Mini Match)</title>
              </programme>
              <programme start="${dateStamp}173000 +0300" stop="${dateStamp}183000 +0300" channel="beINSports3.qa@MENA">
                <title>Los Angeles Lakers vs Boston Celtics - NBA Season</title>
              </programme>

              <!-- Excluded channels that MUST all be skipped -->
              <programme start="${dateStamp}190000 +0300" stop="${dateStamp}210000 +0300" channel="beINSports.qa@MENA">
                <title>Liverpool vs Chelsea - Exhibition</title>
              </programme>
              <programme start="${dateStamp}190000 +0300" stop="${dateStamp}210000 +0300" channel="beINSportsAFC1.qa@SD">
                <title>Al Hilal vs Al Ain - AFC</title>
              </programme>
              <programme start="${dateStamp}190000 +0300" stop="${dateStamp}210000 +0300" channel="beINSportsXtra1.qa@SD">
                <title>Real Madrid vs Real Sociedad - La Liga</title>
              </programme>
              <programme start="${dateStamp}190000 +0300" stop="${dateStamp}210000 +0300" channel="beINSportsMax1.qa@MENA">
                <title>France vs Germany - Euro</title>
              </programme>
              <programme start="${dateStamp}190000 +0300" stop="${dateStamp}210000 +0300" channel="beIN4K.qa@SD">
                <title>Inter Milan vs AC Milan - Serie A</title>
              </programme>
            </tv>
        """.trimIndent()

        val hits = AtomicInteger(0)
        val (server, port) = startMockHttpServer { _ ->
            hits.incrementAndGet()
            200 to guideXml
        }
        try {
            BeinArabicEpgRepository.primaryEpgUrlsOverride = listOf("http://127.0.0.1:$port/guide.xml")
            BeinArabicEpgRepository.yallakoraUrlOverride = "http://127.0.0.1:$port/unused"
            BeinArabicEpgRepository.fallbackXmltvUrlsOverride = emptyList()

            val schedule = BeinArabicEpgRepository.ensureSchedule(nowMs, forceUpdate = true)
            assertEquals("Only the 3 real football broadcasts on beIN 1..3 should parse", 3, schedule.size)
            assertEquals(1, hits.get())

            assertEquals(1, schedule[0].channelNumber)
            assertEquals("Crystal Palace", schedule[0].homeName)
            assertEquals("Arsenal", schedule[0].awayName)
            assertEquals("English Premier League 2026/2027 - Week 17", schedule[0].leagueName)

            assertEquals(2, schedule[1].channelNumber)
            assertEquals("Al Nassr Club", schedule[1].homeName)
            assertEquals("Al Wasl FC", schedule[1].awayName)

            assertEquals(3, schedule[2].channelNumber)
            assertEquals("Zamalek", schedule[2].homeName)
            assertEquals("Club Africain", schedule[2].awayName)

            val arabicFixtures = listOf(
                makeMatch("m1", "كريستال بالاس", "آرسنال", nowMs),
                makeMatch("m2", "النصر", "الوصل", nowMs),
                makeMatch("m3", "الزمالك", "الإفريقي", nowMs),
                makeMatch("m_unmatched", "ريال مدريد", "برشلونة", nowMs)
            )

            // Default hideUnmatched=false keeps all 4 and annotates 3
            val allMode = BeinArabicEpgRepository.filterMatchesForBeinMode(
                defaultMatches = arabicFixtures,
                hideUnmatched = false,
                nowMs = nowMs
            )
            assertEquals(4, allMode.size)
            assertEquals(1, allMode[0].beinChannelNumber)
            assertEquals("beIN SPORTS 1", allMode[0].channelLabel)
            assertEquals(2, allMode[1].beinChannelNumber)
            assertEquals("beIN SPORTS 2", allMode[1].channelLabel)
            assertEquals(3, allMode[2].beinChannelNumber)
            assertEquals("beIN SPORTS 3", allMode[2].channelLabel)
            assertEquals(0, allMode[3].beinChannelNumber)

            // hideUnmatched=true drops m_unmatched (and Mini Match didn't match either)
            val hiddenMode = BeinArabicEpgRepository.filterMatchesForBeinMode(
                defaultMatches = arabicFixtures,
                hideUnmatched = true,
                nowMs = nowMs
            )
            assertEquals(3, hiddenMode.size)
            assertEquals(listOf("m1", "m2", "m3"), hiddenMode.map { it.id })
        } finally {
            server.close()
        }
    }

    @Test
    fun `falls back automatically to Yallakora when al7omed primary source fails`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        BeinArabicEpgRepository.init(ctx)
        BeinArabicEpgRepository.clearCachesForTest()

        val nowMs = System.currentTimeMillis()
        val fallbackHtml = """
            <div class="ul">
              <div class="item liItem">
                <a href="/match/7">
                  <div class="channel">beIN SPORTS 4</div>
                  <div class="matchStatus"><span>مباشر</span></div>
                  <div class="teams teamA"><img src="https://cdn.example.com/psg.png" /><p>باريس سان جيرمان</p></div>
                  <div class="MResult"><span class="time">20:30</span></div>
                  <div class="teams teamB"><img src="https://cdn.example.com/om.png" /><p>مارسيليا</p></div>
                </a>
              </div>
            </div>
        """.trimIndent()

        val (server, port) = startMockHttpServer { path ->
            if (path.contains("guide.xml")) {
                503 to "Service Unavailable"
            } else {
                200 to fallbackHtml
            }
        }
        try {
            BeinArabicEpgRepository.primaryEpgUrlsOverride = listOf("http://127.0.0.1:$port/guide.xml")
            BeinArabicEpgRepository.yallakoraUrlOverride = "http://127.0.0.1:$port/match-center"
            BeinArabicEpgRepository.fallbackXmltvUrlsOverride = emptyList()

            val schedule = BeinArabicEpgRepository.ensureSchedule(nowMs, forceUpdate = true)
            assertEquals(1, schedule.size)
            assertEquals(4, schedule[0].channelNumber)

            val matched = BeinArabicEpgRepository.findBeinChannelForMatch(
                makeMatch("psg_om", "Paris Saint Germain", "Olympique Marseille", nowMs),
                nowMs = nowMs
            )
            assertEquals(4, matched)
        } finally {
            server.close()
        }
    }

    @Test
    fun `multilingual matching handles Arabic European Turkish African names without ambiguous club collisions`() {
        // Exact multilingual pairs
        assertTrue(BeinArabicEpgRepository.isSameTeam("ريال مدريد", "Real Madrid CF"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("مانشستر سيتي", "Manchester City"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("مانشستر يونايتد", "Manchester United"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("إنتر ميلان", "Inter Milan"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("أي سي ميلان", "AC Milan"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("نهضة بركان", "RSB"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("بشكتاش", "Beşiktaş JK"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("سانت إيتيان", "St-Etienne"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("الأهلي المصري", "Al Ahly SC (EGY)"))
        assertTrue(BeinArabicEpgRepository.isSameTeam("الأهلي السعودي", "Al Ahli (KSA)"))

        // Must NEVER collide despite shared city/prefix tokens
        assertFalse(BeinArabicEpgRepository.isSameTeam("ريال مدريد", "Real Sociedad"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("ريال مدريد", "Real Betis"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("مانشستر سيتي", "Manchester United"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("إنتر ميلان", "AC Milan"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("وست هام", "West Brom"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("الأهلي المصري", "Al Ahli Saudi"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("أرسنال", "Arsenal (W)"))
        assertFalse(BeinArabicEpgRepository.isSameTeam("إسبانيا", "Spain U21"))
    }

    @Test
    fun `schedule cache persists before 02_00 AM and purges then renews on next open after 02_00 AM`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        BeinArabicEpgRepository.init(ctx)
        BeinArabicEpgRepository.clearCachesForTest()

        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, 2026)
            set(Calendar.MONTH, Calendar.NOVEMBER)
            set(Calendar.DAY_OF_MONTH, 10)
            set(Calendar.HOUR_OF_DAY, 22)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val fetchedAt10Pm = cal.timeInMillis
        val expected2Am = (cal.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 2)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(expected2Am, BeinArabicEpgRepository.computeDayExpirationMs(fetchedAt10Pm))

        val xmltvFmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val p1Start = xmltvFmt.format(Date(fetchedAt10Pm))
        val p1Stop = xmltvFmt.format(Date(fetchedAt10Pm + 90L * 60_000L))
        val p2Anchor = expected2Am + 16L * 60L * 60_000L // 18:00 local time after 02:00 AM
        val p2Start = xmltvFmt.format(Date(p2Anchor))
        val p2Stop = xmltvFmt.format(Date(p2Anchor + 90L * 60_000L))
        val hits = AtomicInteger(0)
        val (server, port) = startMockHttpServer { _ ->
            val hit = hits.incrementAndGet()
            val startStr = if (hit == 1) p1Start else p2Start
            val stopStr = if (hit == 1) p1Stop else p2Stop
            val teamB = if (hit == 1) "Chelsea" else "Liverpool"
            200 to """
                <?xml version="1.0" encoding="UTF-8"?>
                <tv>
                  <channel id="beINSports1.qa@MENA"><display-name>beIN SPORTS 1</display-name></channel>
                  <programme start="$startStr" stop="$stopStr" channel="beINSports1.qa@MENA">
                    <title>Arsenal vs $teamB - Premier League</title>
                  </programme>
                </tv>
            """.trimIndent()
        }

        try {
            BeinArabicEpgRepository.primaryEpgUrlsOverride = listOf("http://127.0.0.1:$port/guide.xml")
            BeinArabicEpgRepository.fallbackXmltvUrlsOverride = emptyList()

            val first = BeinArabicEpgRepository.ensureSchedule(fetchedAt10Pm)
            assertEquals(1, hits.get())
            assertEquals("Chelsea", first.first().awayName)

            // Re-open at 01:59 AM -> still valid, zero network hits
            val at159Am = expected2Am - 60_000L
            assertFalse(BeinArabicEpgRepository.isHourlyUpdateDue(at159Am))
            val cached = BeinArabicEpgRepository.ensureSchedule(at159Am)
            assertEquals(1, hits.get())
            assertEquals("Chelsea", cached.first().awayName)

            // Re-open at 02:01 AM -> expired at 02:00 AM, purges and fetches fresh schedule
            val at201Am = expected2Am + 60_000L
            assertTrue(BeinArabicEpgRepository.isHourlyUpdateDue(at201Am))
            val renewed = BeinArabicEpgRepository.ensureSchedule(at201Am)
            assertEquals(2, hits.get())
            assertEquals("Liverpool", renewed.first().awayName)
        } finally {
            server.close()
        }
    }

    @Test
    fun `Hide unmatched matches setting shows only in beIN mode, toggles cleanly, and persists`() {
        val ctx = themedContext()
        val settingsManager = SettingsManager(ctx)
        assertFalse(settingsManager.isHideUnmatchedBeinMatchesEnabled())

        var toggledValue: Boolean? = null
        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onHideUnmatchedBeinToggle = { enabled -> toggledValue = enabled }
        )
        val players = listOf(
            VideoPlayerApp(
                packageName = SettingsManager.PACKAGE_BUILT_IN,
                activityName = "com.example.player.PlayerActivity",
                label = ctx.getString(R.string.player_built_in),
                icon = null,
                isBuiltIn = true
            )
        )

        adapter.submitData(
            newList = players,
            currentPrefPackage = SettingsManager.PACKAGE_BUILT_IN,
            starterTab = StarterTab.FAVORITES,
            matchSourceMode = MatchSourceMode.DEFAULT,
            hideUnmatchedBeinEnabled = false
        )
        assertEquals(
            "Hide unmatched row must NOT appear in Default mode",
            RecyclerView.NO_POSITION,
            adapter.findPositionByRowTag(PlayerAdapter.TAG_HIDE_UNMATCHED_BEIN)
        )

        adapter.updateMatchSource(MatchSourceMode.BEIN_SPORTS_AR, "beIN")
        val hidePos = adapter.findPositionByRowTag(PlayerAdapter.TAG_HIDE_UNMATCHED_BEIN)
        assertTrue("Hide unmatched row must appear in beIN Sports mode", hidePos >= 0)

        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            this.adapter = adapter
        }
        val widthSpec = View.MeasureSpec.makeMeasureSpec(520, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST)
        rv.measure(widthSpec, heightSpec)
        rv.layout(0, 0, 520, rv.measuredHeight)

        val holder = rv.findViewHolderForAdapterPosition(hidePos)
        assertNotNull(holder)
        val rowView = holder!!.itemView
        val tvTitle = rowView.findViewById<TextView>(R.id.tv_player_name)
        val swToggle = rowView.findViewById<ZenRiveSwitchView>(R.id.sw_setting_toggle)
        assertEquals(ctx.getString(R.string.setting_bein_hide_unmatched_title), tvTitle.text.toString())
        assertTrue(tvTitle.right <= swToggle.left)
        assertFalse(swToggle.isChecked)

        // Click switch on mobile -> persists & animates checked
        swToggle.performClick()
        assertEquals(true, toggledValue)
        assertTrue(swToggle.isChecked)
        settingsManager.setHideUnmatchedBeinMatchesEnabled(true)
        assertTrue(settingsManager.isHideUnmatchedBeinMatchesEnabled())

        // Switch back to Default mode -> Hide unmatched row disappears cleanly
        adapter.updateMatchSource(MatchSourceMode.DEFAULT, "")
        assertEquals(
            RecyclerView.NO_POSITION,
            adapter.findPositionByRowTag(PlayerAdapter.TAG_HIDE_UNMATCHED_BEIN)
        )
    }
}
