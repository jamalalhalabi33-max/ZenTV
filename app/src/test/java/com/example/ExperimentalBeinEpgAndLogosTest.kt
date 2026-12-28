package com.example

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.FootballLogosCcRepository
import com.example.data.matches.MatchStatus
import com.example.data.settings.MatchSourceMode
import com.example.data.settings.SettingsManager
import com.example.ui.adapter.MatchesAdapter
import com.example.ui.adapter.PlayerAdapter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
class ExperimentalBeinEpgAndLogosTest {

    private lateinit var context: Context
    private lateinit var originalTimeZone: TimeZone

    @Before
    fun setUp() {
        originalTimeZone = TimeZone.getDefault()
        context = RuntimeEnvironment.getApplication()
        BeinArabicEpgRepository.init(context)
        FootballLogosCcRepository.init(context)
        BeinArabicEpgRepository.clearCachesForTest()
        FootballLogosCcRepository.clearCachesForTest()
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTimeZone)
        BeinArabicEpgRepository.clearCachesForTest()
        FootballLogosCcRepository.clearCachesForTest()
        BeinArabicEpgRepository.primaryEpgUrlsOverride = null
        BeinArabicEpgRepository.directOptaChannelsUrlOverride = null
        BeinArabicEpgRepository.directOptaEventsBaseUrlOverride = null
        BeinArabicEpgRepository.directEspnScoreboardBaseUrlOverride = null
        BeinArabicEpgRepository.disableDirectOptaForTest = false
        FootballLogosCcRepository.catalogUrlsOverride = null
    }

    private fun sampleCatalogJson(): String = """
        {
          "schemaVersion": 1,
          "defaultSize": 512,
          "assetBase": "https://assets.football-logos.cc/logos",
          "countries": {
            "england": {
              "iso2": "GB",
              "name": "England",
              "clubs": {
                "arsenal": {"slug": "arsenal", "name": "Arsenal", "hash": "02d595b0", "league": "epl"},
                "chelsea": {"slug": "chelsea", "name": "Chelsea", "hash": "1111aaaa", "league": "epl"},
                "coventry-city": {"slug": "coventry-city", "name": "Coventry City", "hash": "2222bbbb", "league": "epl"},
                "everton": {"slug": "everton", "name": "Everton", "hash": "3333cccc", "league": "epl"},
                "liverpool": {"slug": "liverpool", "name": "Liverpool FC", "hash": "4444dddd", "league": "epl"},
                "manchester-city": {"slug": "manchester-city", "name": "Manchester City", "hash": "5555eeee", "league": "epl"},
                "manchester-united": {"slug": "manchester-united", "name": "Manchester United", "hash": "6666ffff", "league": "epl"},
                "brighton": {"slug": "brighton", "name": "Brighton", "hash": "7777aaaa", "league": "epl"},
                "tottenham": {"slug": "tottenham", "name": "Tottenham", "hash": "8888bbbb", "league": "epl"},
                "nottingham-forest": {"slug": "nottingham-forest", "name": "Nottingham Forest", "hash": "9999cccc", "league": "epl"},
                "crystal-palace": {"slug": "crystal-palace", "name": "Crystal Palace", "hash": "aaaadddd", "league": "epl"}
              }
            },
            "chile": {
              "iso2": "CL",
              "name": "Chile",
              "clubs": {
                "everton": {"slug": "everton", "name": "Everton de Viña del Mar", "hash": "cl000001", "league": "cl"}
              }
            },
            "uruguay": {
              "iso2": "UY",
              "name": "Uruguay",
              "clubs": {
                "liverpool": {"slug": "liverpool", "name": "Liverpool", "hash": "uy000001", "league": "uy"}
              }
            },
            "france": {
              "iso2": "FR",
              "name": "France",
              "clubs": {
                "paris-saint-germain": {"slug": "paris-saint-germain", "name": "PSG", "hash": "fr000001", "league": "l1"},
                "as-saint-etienne": {"slug": "as-saint-etienne", "name": "AS Saint-Étienne", "hash": "fr000002", "league": "l2"},
                "nancy": {"slug": "nancy", "name": "Nancy Lorraine", "hash": "fr000003", "league": "l2"},
                "red-star-fc": {"slug": "red-star-fc", "name": "Red Star FC", "hash": "fr000004", "league": "l2"},
                "saint-pierre-milizac-pays-iroise": {"slug": "saint-pierre-milizac-pays-iroise", "name": "Saint-Pierre Milizac Pays Iroise", "hash": "fr000005", "league": "cup"},
                "marseille": {"slug": "marseille", "name": "Marseille", "hash": "fr000006", "league": "l1"}
              }
            },
            "spain": {
              "iso2": "ES",
              "name": "Spain",
              "clubs": {
                "deportivo": {"slug": "deportivo", "name": "Deportivo Alavés", "hash": "es000001", "league": "ll"},
                "deportivo-la-coruna": {"slug": "deportivo-la-coruna", "name": "Deportivo La Coruña", "hash": "es000002", "league": "ll"},
                "athletic-club": {"slug": "athletic-club", "name": "Athletic Club Bilbao", "hash": "es000003", "league": "ll"},
                "celta": {"slug": "celta", "name": "Celta", "hash": "es000004", "league": "ll"}
              }
            },
            "turkey": {
              "iso2": "TR",
              "name": "Turkey",
              "clubs": {
                "alanyaspor": {"slug": "alanyaspor", "name": "Alanyaspor", "hash": "tr000001", "league": "sl"}
              }
            },
            "saudi-arabia": {
              "iso2": "SA",
              "name": "Saudi Arabia",
              "clubs": {
                "al-ahli": {"slug": "al-ahli", "name": "Al Ahli", "hash": "sa000001", "league": "spl"},
                "al-hilal": {"slug": "al-hilal", "name": "Al Hilal", "hash": "sa000002", "league": "spl"},
                "al-nassr": {"slug": "al-nassr", "name": "Al Nassr", "hash": "sa000003", "league": "spl"}
              }
            },
            "qatar": {
              "iso2": "QA",
              "name": "Qatar",
              "clubs": {
                "al-ahli": {"slug": "al-ahli", "name": "Al Ahli", "hash": "qa000001", "league": "qsl"},
                "al-gharafa": {"slug": "al-gharafa", "name": "Al Gharafa", "hash": "qa000002", "league": "qsl"},
                "al-sadd": {"slug": "al-sadd", "name": "Al Sadd", "hash": "qa000003", "league": "qsl"}
              }
            },
            "egypt": {
              "iso2": "EG",
              "name": "Egypt",
              "clubs": {
                "al-ahly": {"slug": "al-ahly", "name": "Al Ahly SC", "hash": "eg000001", "league": "epl"},
                "pyramids": {"slug": "pyramids", "name": "Pyramids FC", "hash": "eg000002", "league": "epl"}
              }
            },
            "tunisia": {
              "iso2": "TN",
              "name": "Tunisia",
              "clubs": {
                "esperance": {"slug": "esperance", "name": "Espérance Sportive de Tunis", "hash": "tn000001", "league": "tn"},
                "js-el-omrane": {"slug": "js-el-omrane", "name": "Jeunesse Sportive d&#39;El Omrane", "hash": "tn000002", "league": "tn"}
              }
            },
            "morocco": {
              "iso2": "MA",
              "name": "Morocco",
              "clubs": {
                "rs-berkane": {"slug": "rs-berkane", "name": "RS Berkane", "hash": "ma000001", "league": "ma"},
                "maghreb-of-fez": {"slug": "maghreb-of-fez", "name": "Maghreb of Fez", "hash": "ma000002", "league": "ma"}
              }
            },
            "mozambique": {
              "iso2": "MZ",
              "name": "Mozambique",
              "clubs": {
                "black-bulls": {"slug": "black-bulls", "name": "Black Bulls", "hash": "mz000001", "league": "mz"}
              }
            },
            "angola": {
              "iso2": "AO",
              "name": "Angola",
              "clubs": {
                "petro-de-luanda": {"slug": "petro-de-luanda", "name": "Petro de Luanda", "hash": "ao000001", "league": "ao"}
              }
            },
            "south-africa": {
              "iso2": "ZA",
              "name": "South Africa",
              "clubs": {
                "orlando-pirates": {"slug": "orlando-pirates", "name": "Orlando Pirates", "hash": "za000001", "league": "za"}
              }
            },
            "tanzania": {
              "iso2": "TZ",
              "name": "Tanzania",
              "clubs": {
                "young-africans": {"slug": "young-africans", "name": "Young Africans", "hash": "tz000001", "league": "tz"}
              }
            },
            "japan": {
              "iso2": "JP",
              "name": "Japan",
              "clubs": {
                "kyoto-sanga": {"slug": "kyoto-sanga", "name": "Kyoto Sanga", "hash": "jp000001", "league": "j1"}
              }
            },
            "vietnam": {
              "iso2": "VN",
              "name": "Vietnam",
              "clubs": {
                "viettel": {"slug": "viettel", "name": "Thể Công – Viettel FC", "hash": "vn000001", "league": "vn"}
              }
            },
            "uae": {
              "iso2": "AE",
              "name": "UAE",
              "clubs": {
                "al-wasl": {"slug": "al-wasl", "name": "Al Wasl FC", "hash": "ae000001", "league": "uae"}
              }
            },
            "iraq": {
              "iso2": "IQ",
              "name": "Iraq",
              "clubs": {
                "al-quwa-al-jawiya": {"slug": "al-quwa-al-jawiya", "name": "Al-Quwa Al-Jawiya", "hash": "iq000001", "league": "iq"}
              }
            }
          }
        }
    """.trimIndent()

    @Test
    fun `football logos repository disambiguates countries competitions aliases and missing clubs`() {
        val index = FootballLogosCcRepository.loadCatalogFromJson(sampleCatalogJson())
        assertEquals(44, index.totalEntries)

        // Exact HTML entity unescaping
        val omrane = index.findExactByCountryAndSlug("tunisia", "js-el-omrane")
        assertNotNull(omrane)
        assertEquals("Jeunesse Sportive d'El Omrane", omrane!!.name)

        // Country disambiguation via competition hint (never Chile/Uruguay!)
        assertEquals(
            "https://assets.football-logos.cc/logos/england/512x512/everton.3333cccc.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Everton", "English Premier League 2026/2027 - Week 18")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/england/512x512/liverpool.4444dddd.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Liverpool", "English Premier League 2026/2027 - Week 18")
        )

        // Saudi vs Qatar Al Ahli disambiguation
        assertEquals(
            "https://assets.football-logos.cc/logos/saudi-arabia/512x512/al-ahli.sa000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Al Ahli Saudi FC (KSA)", "AFC Champions League Elite 2026/2027 - MD 3")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/qatar/512x512/al-ahli.qa000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Al Ahli (QAT)", "Qatar Stars League")
        )

        // CRITICAL: CAF Al Hilal SC (Sudan) MUST NOT collide with Saudi Al Hilal!
        assertEquals(
            "",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Al Hilal SC", "CAF Champions League 2026/27 MD3")
        )
        assertEquals(
            "",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Hilal (SUD)", "CAF Champions League 2026/27 MD1")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/saudi-arabia/512x512/al-hilal.sa000002.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Al Hilal SFC (KSA)", "AFC Champions League Elite 2026/2027 - MD 3")
        )

        // Tricky real EPG abbreviations, typos, dotted F.C., diacritics, sponsor prefixes, jammed suffixes
        assertEquals(
            "https://assets.football-logos.cc/logos/japan/512x512/kyoto-sanga.jp000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Kyoto Sanga F.C. (JPN)", "AFC Champions League Elite 2026/2027 - MD 3")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/vietnam/512x512/viettel.vn000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "The Cong - Viettel FC (VIE)", "AFC Champions League Two 2026/2027 - MD 3")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/france/512x512/paris-saint-germain.fr000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "PSG", "French Ligue 1 2026/2027 - Week 14")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/france/512x512/as-saint-etienne.fr000002.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Stvsetienne", "French Ligue 2 - 2026/2027")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/france/512x512/nancy.fr000003.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Nancy -French Ligue 2", "2026/2027")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/france/512x512/saint-pierre-milizac-pays-iroise.fr000005.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "La St Pierre de Milizac", "French Cup - 2026")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/spain/512x512/deportivo.es000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Alavés", "Spanish LaLiga 2026/2027 - Week 17")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/spain/512x512/deportivo-la-coruna.es000002.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Deportivo de A Coruña", "Spanish LaLiga 2026/2027 - Week 17")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/turkey/512x512/alanyaspor.tr000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Corendon Alanyaspor", "Turkish Super League 2027 - MD16")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/tunisia/512x512/esperance.tn000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "EST (TUN)", "CAF Champions League 2026/27 MD1")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/morocco/512x512/rs-berkane.ma000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "RSB (MAR)", "CAF Champions League 2026/27 MD1")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/angola/512x512/petro-de-luanda.ao000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "APL (ANG)", "CAF Champions League 2026/27 MD1")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/south-africa/512x512/orlando-pirates.za000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "OPFC (RSA)", "CAF Champions League 2026/27 MD1")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/tanzania/512x512/young-africans.tz000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Yanga (TAN)", "CAF Champions League 2026/27 MD1")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/mozambique/512x512/black-bulls.mz000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Lack Bulls", "CAF Confederations Cup 2026/27 MD3")
        )
        assertEquals(
            "https://assets.football-logos.cc/logos/iraq/512x512/al-quwa-al-jawiya.iq000001.png",
            FootballLogosCcRepository.resolveLogoUrlFromIndex(index, "Air Force SC (IRQ)", "AFC Champions League Elite 2026/2027 - MD 3")
        )
    }

    @Test
    fun `direct bein epg filters channels 1 to 9 mini matches non football and formats local times`() {
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+03:00"))
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 28, 13, 0, 0) // 16:00 local (GMT+3)
            set(Calendar.MILLISECOND, 0)
        }
        val nowMs = cal.timeInMillis
        val (dayStartMs, dayEndMs) = BeinArabicEpgRepository.computeLocalDayBounds(nowMs)

        val xml = """
            <tv>
              <channel id="beINSports1.qa@MENA"><display-name>beIN SPORTS 1</display-name></channel>
              <channel id="beINSports2.qa@MENA"><display-name>beIN SPORTS 2</display-name></channel>
              <channel id="beINSports5.qa@MENA"><display-name>beIN SPORTS 5</display-name></channel>
              <channel id="beINSportsAFC2.qa@MENA"><display-name>beIN SPORTS AFC 2</display-name></channel>
              <channel id="beINSportsXtra1.qa@MENA"><display-name>beIN SPORTS Xtra 1</display-name></channel>

              <!-- Full live match: 12:30-15:00 UTC => 15:30-18:00 GMT+3 (LIVE at 16:00) -->
              <programme channel="beINSports1.qa@MENA" start="20261228123000 +0000" stop="20261228150000 +0000">
                <title>Crystal Palace vs Arsenal - English Premier League 2026/2027 - Week 17</title>
              </programme>

              <!-- Full upcoming match: 19:00-21:30 UTC => 22:00-00:30 GMT+3 -->
              <programme channel="beINSports2.qa@MENA" start="20261228190000 +0000" stop="20261228213000 +0000">
                <title>Al Nassr Club (KSA) vs Al Wasl FC (UAE) - AFC Champions League Elite 2026/2027 - MD 3</title>
              </programme>

              <!-- Hyphenated home team name preserved -->
              <programme channel="beINSports5.qa@MENA" start="20261228170000 +0000" stop="20261228191000 +0000">
                <title>The Cong - Viettel FC (VIE) vs Kyoto Sanga F.C. (JPN) - AFC Champions League Two 2026/2027 - MD 3</title>
              </programme>

              <!-- 30-min mini-match WITHOUT keyword in title (MUST BE SKIPPED!) -->
              <programme channel="beINSports1.qa@MENA" start="20261228080000 +0000" stop="20261228083000 +0000">
                <title>Coventry City vs Chelsea - English Premier League 2026/2027 - Week 17</title>
              </programme>

              <!-- Non-football NBA & tennis (MUST BE SKIPPED!) -->
              <programme channel="beINSports1.qa@MENA" start="20261228150000 +0000" stop="20261228173000 +0000">
                <title>Charlotte vs Miami - NBA Season - 2026</title>
              </programme>
              <programme channel="beINSports2.qa@MENA" start="20261228150000 +0000" stop="20261228173000 +0000">
                <title>Carlos Alcaraz vs Novak Djokovic - Men's Singles Final - Australian Open 2026</title>
              </programme>

              <!-- Excluded AFC / Xtra channels (MUST BE SKIPPED!) -->
              <programme channel="beINSportsAFC2.qa@MENA" start="20261228150000 +0000" stop="20261228173000 +0000">
                <title>Al Sadd (QAT) vs Al Gharafa (QAT) - AFC Champions League</title>
              </programme>
              <programme channel="beINSportsXtra1.qa@MENA" start="20261228150000 +0000" stop="20261228173000 +0000">
                <title>Chelsea vs Liverpool - English Premier League</title>
              </programme>
            </tv>
        """.trimIndent()

        val entries = BeinArabicEpgRepository.parseDirectXmltvText(xml, dayStartMs, dayEndMs, nowMs)
        assertEquals(3, entries.size)

        val logoIndex = FootballLogosCcRepository.loadCatalogFromJson(sampleCatalogJson())
        val matches = BeinArabicEpgRepository.buildDirectSportMatches(entries, logoIndex, nowMs)

        // Sorted: LIVE first, then upcoming chronologically
        assertEquals("Crystal Palace", matches[0].homeName)
        assertEquals("Arsenal", matches[0].awayName)
        assertEquals(MatchStatus.LIVE, matches[0].status)
        assertEquals("15:30", matches[0].localTimeText)
        assertEquals("https://assets.football-logos.cc/logos/england/512x512/crystal-palace.aaaadddd.png", matches[0].homeLogo)
        assertEquals("https://assets.football-logos.cc/logos/england/512x512/arsenal.02d595b0.png", matches[0].awayLogo)
        assertEquals(1, matches[0].beinChannelNumber)

        // Second: 17:00 UTC => 20:00 GMT+3 (hyphenated home + dotted F.C. away!)
        assertEquals("The Cong - Viettel FC", matches[1].homeName)
        assertEquals("Kyoto Sanga F.C.", matches[1].awayName)
        assertEquals(MatchStatus.NOT_STARTED, matches[1].status)
        assertEquals("20:00", matches[1].localTimeText)
        assertEquals("https://assets.football-logos.cc/logos/vietnam/512x512/viettel.vn000001.png", matches[1].homeLogo)
        assertEquals("https://assets.football-logos.cc/logos/japan/512x512/kyoto-sanga.jp000001.png", matches[1].awayLogo)

        // Third: 19:00 UTC => 22:00 GMT+3
        assertEquals("Al Nassr Club", matches[2].homeName)
        assertEquals("Al Wasl FC", matches[2].awayName)
        assertEquals("22:00", matches[2].localTimeText)
        assertEquals("https://assets.football-logos.cc/logos/saudi-arabia/512x512/al-nassr.sa000003.png", matches[2].homeLogo)
        assertEquals("https://assets.football-logos.cc/logos/uae/512x512/al-wasl.ae000001.png", matches[2].awayLogo)

        // Verify local time shifts accurately in a different timezone (America/New_York EST = UTC-5)
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val nyMatches = BeinArabicEpgRepository.buildDirectSportMatches(entries, logoIndex, nowMs)
        assertEquals("07:30", nyMatches.first { it.homeName == "Crystal Palace" }.localTimeText)
        assertEquals("14:00", nyMatches.first { it.homeName == "Al Nassr Club" }.localTimeText)
    }

    @Test
    fun `settings manager and player adapter expose experimental toggle defaulting off and hiding unmatched row`() {
        val sm = SettingsManager(context)
        assertFalse(sm.isExperimentalBeinEpgEnabled())
        sm.setExperimentalBeinEpgEnabled(true)
        assertTrue(sm.isExperimentalBeinEpgEnabled())
        sm.setExperimentalBeinEpgEnabled(false)

        var toggledTo: Boolean? = null
        val adapter = PlayerAdapter(
            onPlayerSelected = {},
            onExperimentalBeinEpgToggle = { toggledTo = it }
        )
        adapter.submitData(
            newList = emptyList(),
            currentPrefPackage = "",
            matchSourceMode = MatchSourceMode.BEIN_SPORTS_AR,
            experimentalBeinEpgEnabled = false
        )
        assertTrue(adapter.findPositionByRowTag(PlayerAdapter.TAG_EXPERIMENTAL_BEIN_EPG) >= 0)
        assertTrue(adapter.findPositionByRowTag(PlayerAdapter.TAG_HIDE_UNMATCHED_BEIN) >= 0)

        // When experimental direct beIN EPG is enabled, the redundant Hide unmatched row hides cleanly
        adapter.updateExperimentalBeinEpg(true)
        assertTrue(adapter.findPositionByRowTag(PlayerAdapter.TAG_EXPERIMENTAL_BEIN_EPG) >= 0)
        assertEquals(RecyclerView.NO_POSITION, adapter.findPositionByRowTag(PlayerAdapter.TAG_HIDE_UNMATCHED_BEIN))

        val parent = FrameLayout(context)
        val pos = adapter.findPositionByRowTag(PlayerAdapter.TAG_EXPERIMENTAL_BEIN_EPG)
        val vh = adapter.onCreateViewHolder(parent, adapter.getItemViewType(pos))
        adapter.onBindViewHolder(vh, pos)
        val title = vh.itemView.findViewById<TextView>(R.id.tv_player_name)
        assertEquals(context.getString(R.string.setting_experimental_bein_epg_title), title.text.toString())
        val sw = vh.itemView.findViewById<View>(R.id.sw_setting_toggle)
        assertNotNull(sw)
        sw.performClick()
        assertEquals(false, toggledTo)
    }

    @Test
    fun `matches adapter binds direct bein match card with local kickoff time`() {
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+02:00"))
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 28, 18, 0, 0) // 20:00 GMT+2
            set(Calendar.MILLISECOND, 0)
        }
        val kickoffMs = cal.timeInMillis
        val entry = BeinArabicEpgRepository.DirectBeinMatchEntry(
            homeName = "Arsenal",
            awayName = "Chelsea",
            rawHomeName = "Arsenal",
            rawAwayName = "Chelsea",
            channelNumber = 1,
            startEpochMs = kickoffMs,
            stopEpochMs = kickoffMs + 135L * 60_000L,
            leagueName = "English Premier League 2026/2027"
        )
        val match = entry.toSportMatch(
            nowMs = kickoffMs - 60L * 60_000L,
            homeLogo = "https://assets.football-logos.cc/logos/england/512x512/arsenal.02d595b0.png",
            awayLogo = "https://assets.football-logos.cc/logos/england/512x512/chelsea.1111aaaa.png"
        )
        val adapter = MatchesAdapter { _, _ -> }
        val parent = FrameLayout(context)
        val vh = adapter.onCreateViewHolder(parent, 0)
        adapter.submitMatches(listOf(match))
        vh.bind(match, nowMs = kickoffMs - 60L * 60_000L, tier = MatchesAdapter.LayoutTier.STANDARD)
        val sub = vh.itemView.findViewById<TextView>(R.id.tv_match_status)
        assertEquals("20:00", sub.text.toString())
        assertNull(vh.itemView.findViewById<android.widget.ImageView>(R.id.iv_match_home_logo).colorFilter)
    }

    @Test
    fun `direct opta parser rejects all replays non football and nfl while keeping live soccer`() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 28, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nowMs = cal.timeInMillis
        val (dayStartMs, dayEndMs) = BeinArabicEpgRepository.computeLocalDayBounds(nowMs)

        // Mirrors real Dec 28, 2026 beinsports.com/api/opta/tv-event rows (all replays live=false + NBA/NFL live=true)
        val dec28Json = """
            {
              "count": 6,
              "rows": [
                {
                  "title": "Coventry City vs Chelsea - English Premier League 2026/2027 - Week 17",
                  "startDate": "2026-12-28T10:00:00.000Z",
                  "endDate": "2026-12-28T12:58:00.000Z",
                  "live": false,
                  "replay": false,
                  "category": "English Premier League",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "False"}
                },
                {
                  "title": "Crystal Palace vs Arsenal - English Premier League 2026/2027 - Week 17",
                  "startDate": "2026-12-28T15:18:00.000Z",
                  "endDate": "2026-12-28T18:00:00.000Z",
                  "live": false,
                  "replay": false,
                  "category": "English Premier League",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "False"}
                },
                {
                  "title": "Barcelona vs Real Madrid - Spanish LaLiga 2026/2027",
                  "startDate": "2026-12-28T11:00:00.000Z",
                  "endDate": "2026-12-28T12:50:00.000Z",
                  "live": false,
                  "replay": false,
                  "category": "Spanish LaLiga",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "False"}
                },
                {
                  "title": "Real Betis vs Barcelona - Spanish LaLiga 2026/2027 - Week 9",
                  "startDate": "2026-12-28T21:00:00.000Z",
                  "endDate": "2026-12-28T22:45:00.000Z",
                  "live": false,
                  "replay": false,
                  "category": "Spanish LaLiga",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "False"}
                },
                {
                  "title": "Elche vs Real Madrid - Spanish LaLiga 2026/2027 - Week 6",
                  "startDate": "2026-12-28T19:16:00.000Z",
                  "endDate": "2026-12-28T21:00:00.000Z",
                  "live": false,
                  "replay": false,
                  "category": "Spanish LaLiga",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "False"}
                },
                {
                  "title": "San Francisco 49ers at Kansas City Chiefs - NFL -National Football League - 2026/27",
                  "startDate": "2026-12-28T21:30:00.000Z",
                  "endDate": "2026-12-29T00:45:00.000Z",
                  "live": true,
                  "replay": false,
                  "category": "NFL- National Football League",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "True"}
                }
              ]
            }
        """.trimIndent()
        val dec28Entries = BeinArabicEpgRepository.parseDirectOptaEventsJson(dec28Json, 1, dayStartMs, dayEndMs, nowMs)
        assertTrue("Expected 0 live soccer matches on Dec 28, got: $dec28Entries", dec28Entries.isEmpty())

        // Verify Dec 29 genuine live soccer matches pass & refine kickoff from ESPN
        val dec29Cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 29, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val dec29Now = dec29Cal.timeInMillis
        val (d29Start, d29End) = BeinArabicEpgRepository.computeLocalDayBounds(dec29Now)
        val dec29Json = """
            {
              "count": 3,
              "rows": [
                {
                  "title": "Everton vs Manchester City - English Premier League 2026/2027 - Week 18",
                  "startDate": "2026-12-29T19:30:00.000Z",
                  "endDate": "2026-12-29T22:45:00.000Z",
                  "live": true,
                  "replay": false,
                  "category": "English Premier League",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "True"}
                },
                {
                  "title": "Tottenham Hotspur vs Brighton & Hove Albion - English Premier League 2026/2027 - Week 18",
                  "startDate": "2026-12-29T19:20:00.000Z",
                  "endDate": "2026-12-29T21:45:00.000Z",
                  "live": true,
                  "replay": false,
                  "category": "English Premier League",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "True"}
                },
                {
                  "title": "Newcastle United vs Manchester City - English Premier League 2026/2027 - Week 17",
                  "startDate": "2026-12-29T09:30:00.000Z",
                  "endDate": "2026-12-29T11:30:00.000Z",
                  "live": false,
                  "replay": false,
                  "category": "English Premier League",
                  "sportType": {"name": "Football"},
                  "data": {"Live": "False"}
                }
              ]
            }
        """.trimIndent()
        val dec29Entries = BeinArabicEpgRepository.parseDirectOptaEventsJson(dec29Json, 1, d29Start, d29End, dec29Now)
        assertEquals(2, dec29Entries.size)

        val espnJson = """
            {
              "events": [
                {
                  "date": "2026-12-29T20:15Z",
                  "status": {"type": {"state": "pre", "name": "STATUS_SCHEDULED", "description": "Scheduled"}},
                  "competitions": [{
                    "competitors": [
                      {"homeAway": "home", "team": {"displayName": "Everton"}},
                      {"homeAway": "away", "team": {"displayName": "Manchester City"}}
                    ]
                  }]
                },
                {
                  "date": "2026-12-29T19:30Z",
                  "status": {"type": {"state": "pre", "name": "STATUS_SCHEDULED", "description": "Scheduled"}},
                  "competitions": [{
                    "competitors": [
                      {"homeAway": "home", "team": {"displayName": "Tottenham Hotspur"}},
                      {"homeAway": "away", "team": {"displayName": "Brighton & Hove Albion"}}
                    ]
                  }]
                }
              ]
            }
        """.trimIndent()
        val espnFixtures = BeinArabicEpgRepository.parseEspnScoreboardJson(espnJson)
        assertEquals(2, espnFixtures.size)

        // Refine Opta pre-match studio timestamps to real ESPN kickoff times
        val refined = BeinArabicEpgRepository.refineDirectEntriesWithEspn(
            entries = dec29Entries,
            espnFixtures = espnFixtures,
            requireEspnMatch = false,
            dayStartMs = d29Start,
            dayEndMs = d29End,
            nowMs = dec29Now
        )
        val logoIndex = FootballLogosCcRepository.loadCatalogFromJson(sampleCatalogJson())
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+03:00"))
        val sportMatches = BeinArabicEpgRepository.buildDirectSportMatches(refined, logoIndex, dec29Now)
        assertEquals(2, sportMatches.size)
        // Spurs vs Brighton real KO = 19:30Z -> 22:30 GMT+3; Everton vs Man City real KO = 20:15Z -> 23:15 GMT+3
        assertEquals("22:30", sportMatches.first { it.homeName == "Tottenham Hotspur" }.localTimeText)
        assertEquals("23:15", sportMatches.first { it.homeName == "Everton" }.localTimeText)
    }

    @Test
    fun `xmltv fallback strictly drops replays not matching real espn kickoff window`() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val dec28Cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 28, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val dec28Now = dec28Cal.timeInMillis
        val (d28Start, d28End) = BeinArabicEpgRepository.computeLocalDayBounds(dec28Now)

        val replayEntry = BeinArabicEpgRepository.DirectBeinMatchEntry(
            homeName = "Coventry City",
            awayName = "Chelsea",
            rawHomeName = "Coventry City",
            rawAwayName = "Chelsea",
            channelNumber = 1,
            startEpochMs = d28Start + 10L * 3600_000L, // Mon Dec 28 10:00Z replay
            stopEpochMs = d28Start + 13L * 3600_000L,
            leagueName = "English Premier League 2026/2027 - Week 17"
        )
        val yesterdayEspnFixture = BeinArabicEpgRepository.EspnFixture(
            homeName = "Coventry City",
            awayName = "Chelsea",
            kickoffMs = d28Start - 10L * 3600_000L, // Sun Dec 27 14:00Z
            state = "post",
            isPostponedOrCanceled = false
        )
        val filtered = BeinArabicEpgRepository.refineDirectEntriesWithEspn(
            entries = listOf(replayEntry),
            espnFixtures = listOf(yesterdayEspnFixture),
            requireEspnMatch = true,
            dayStartMs = d28Start,
            dayEndMs = d28End,
            nowMs = dec28Now
        )
        assertTrue("Yesterday's replay MUST be dropped even when teams match!", filtered.isEmpty())
    }

    @Test
    fun `buildDirectSportMatches drops any match missing home or away logo`() {
        val logoIndex = FootballLogosCcRepository.loadCatalogFromJson(sampleCatalogJson())
        val nowMs = System.currentTimeMillis()
        val withBothLogos = BeinArabicEpgRepository.DirectBeinMatchEntry(
            homeName = "Arsenal",
            awayName = "Chelsea",
            rawHomeName = "Arsenal",
            rawAwayName = "Chelsea",
            channelNumber = 1,
            startEpochMs = nowMs + 3600_000L,
            stopEpochMs = nowMs + 10800_000L,
            leagueName = "English Premier League 2026/2027"
        )
        val missingHomeLogo = BeinArabicEpgRepository.DirectBeinMatchEntry(
            homeName = "Unknown Lower League FC",
            awayName = "Chelsea",
            rawHomeName = "Unknown Lower League FC",
            rawAwayName = "Chelsea",
            channelNumber = 2,
            startEpochMs = nowMs + 3600_000L,
            stopEpochMs = nowMs + 10800_000L,
            leagueName = "Unknown League"
        )
        val missingAwayLogo = BeinArabicEpgRepository.DirectBeinMatchEntry(
            homeName = "Arsenal",
            awayName = "Mystery Village United",
            rawHomeName = "Arsenal",
            rawAwayName = "Mystery Village United",
            channelNumber = 3,
            startEpochMs = nowMs + 3600_000L,
            stopEpochMs = nowMs + 10800_000L,
            leagueName = "Unknown League"
        )
        val matches = BeinArabicEpgRepository.buildDirectSportMatches(
            entries = listOf(withBothLogos, missingHomeLogo, missingAwayLogo),
            logoIndex = logoIndex,
            nowMs = nowMs
        )
        assertEquals(1, matches.size)
        assertEquals("Arsenal", matches[0].homeName)
        assertEquals("Chelsea", matches[0].awayName)
        assertTrue(matches[0].homeLogo.isNotBlank() && matches[0].awayLogo.isNotBlank())
    }
}
