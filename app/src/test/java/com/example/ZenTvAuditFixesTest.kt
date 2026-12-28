package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.image.TvImageLoader
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.MatchStatus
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
            watchUrl = ""
        )
        val laterMatch = matchAt1500.copy(id = "2", startEpochMs = base + 90L * 60_000L)

        // Should wake at 14:59 (29 minutes from base, +250ms jitter buffer)
        val delayToPreKickoff = BeinArabicEpgRepository.computeNextMatchRefreshDelayMs(listOf(laterMatch, matchAt1500), base)
        assertEquals(29L * 60_000L + 250L, delayToPreKickoff)

        // Inside final minute / after kickoff -> wake at kickoff + 1h45m across ALL matches (+250ms jitter buffer)
        val afterPre1 = base + 29L * 60_000L + 250L
        val delayToPostKickoff1 = BeinArabicEpgRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), afterPre1)
        val expectedPost1 = (matchAt1500.startEpochMs + 105L * 60_000L - afterPre1) + 250L
        assertEquals(expectedPost1, delayToPostKickoff1)

        // With multiple matches, wakes at the earliest pending boundary (laterMatch's -1m comes before matchAt1500's +1h45m)
        val delayToNextAcrossAll = BeinArabicEpgRepository.computeNextMatchRefreshDelayMs(
            listOf(matchAt1500, laterMatch),
            base + 35L * 60_000L
        )
        val expectedLaterPre = (laterMatch.startEpochMs - 60_000L - (base + 35L * 60_000L)) + 250L
        assertEquals(expectedLaterPre, delayToNextAcrossAll)

        // After matchAt1500's +1h45m -> returns null when no future refresh boundary remains
        assertNull(BeinArabicEpgRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), matchAt1500.startEpochMs + 105L * 60_000L))
        assertNull(BeinArabicEpgRepository.computeNextMatchRefreshDelayMs(listOf(matchAt1500), matchAt1500.startEpochMs + 110L * 60_000L))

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
}
