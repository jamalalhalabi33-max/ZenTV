package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import com.example.data.matches.MatchStatus
import com.example.data.matches.SportMatch
import com.example.player.MatchServerOverlayController
import com.example.player.MatchServerSpec
import com.example.ui.adapter.MatchesAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MatchExitAndTvServerCircleRegressionTest {

    @Test
    fun `tv arabic rtl server circle never clips or scales container on first show and reappear`() {
        val prevLocale = Locale.getDefault()
        try {
            val arLocale = Locale("ar", "EG")
            Locale.setDefault(arLocale)
            val baseContext = ContextThemeWrapper(
                ApplicationProvider.getApplicationContext(),
                R.style.Theme_ZenTV
            )
            val arConfig = Configuration(baseContext.resources.configuration).apply {
                setLocale(arLocale)
                setLayoutDirection(arLocale)
                uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                    Configuration.UI_MODE_TYPE_TELEVISION
            }
            val arContext = baseContext.createConfigurationContext(arConfig)
            val servers = listOf(
                MatchServerSpec("m3u:1", "AR| BEIN SPORTS 1 S1", "CAT", isM3u = true, streamUrl = "http://s/1.m3u8"),
                MatchServerSpec("m3u:2", "AR| BEIN SPORTS 1 S2", "CAT", isM3u = true, streamUrl = "http://s/2.m3u8")
            )
            val controller = MatchServerOverlayController(
                context = arContext,
                isTv = true,
                channelNumber = 1,
                servers = servers,
                initialActiveKey = "m3u:1",
                onServerSelected = {}
            )
            val host = FrameLayout(arContext).apply {
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            controller.attachTo(host)
            host.measure(
                View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
            )
            host.layout(0, 0, 1280, 720)

            val card = controller.getMorphCardForTest()
            val circle = controller.getCircleContentForTest()
            val icon = controller.getCircleIconForTest()
            val cardLp = card.layoutParams as FrameLayout.LayoutParams
            val circleLp = circle.layoutParams as FrameLayout.LayoutParams

            fun assertUnclippedInvariants(stage: String) {
                assertEquals("$stage root LTR", View.LAYOUT_DIRECTION_LTR, controller.rootOverlay.layoutDirection)
                assertEquals("$stage card LTR", View.LAYOUT_DIRECTION_LTR, card.layoutDirection)
                assertEquals("$stage circle LTR", View.LAYOUT_DIRECTION_LTR, circle.layoutDirection)
                assertEquals("$stage icon LTR", View.LAYOUT_DIRECTION_LTR, icon.layoutDirection)
                assertEquals("$stage root alpha stays 1f (no offscreen HWUI layer)", 1f, controller.rootOverlay.alpha, 0.001f)
                assertEquals("$stage card scaleX stays 1f", 1f, card.scaleX, 0.001f)
                assertEquals("$stage card scaleY stays 1f", 1f, card.scaleY, 0.001f)
                assertEquals("$stage card pivotX stays 0f", 0f, card.pivotX, 0.001f)
                assertEquals("$stage card pivotY stays 0f", 0f, card.pivotY, 0.001f)
                assertFalse("$stage card clipChildren must be false", (card as FrameLayout).clipChildren)
                assertFalse("$stage card clipToOutline must be false when collapsed", card.clipToOutline)
                assertEquals("$stage gravity bottom-left", Gravity.BOTTOM or Gravity.LEFT, cardLp.gravity)
                assertTrue("$stage leftMargin > 0", cardLp.leftMargin > 0)
                assertEquals("$stage marginStart mirrors leftMargin", cardLp.leftMargin, cardLp.marginStart)
                assertEquals("$stage rightMargin == 0", 0, cardLp.rightMargin)
                assertEquals("$stage marginEnd == 0", 0, cardLp.marginEnd)
                assertEquals("$stage circle leftMargin == 0", 0, circleLp.leftMargin)
                assertEquals("$stage circle marginStart == 0", 0, circleLp.marginStart)
                assertEquals("$stage circle width == height", circleLp.width, circleLp.height)
                assertEquals("$stage circle pivotX centered", circleLp.width * 0.5f, circle.pivotX, 0.5f)
                assertEquals("$stage circle pivotY centered", circleLp.height * 0.5f, circle.pivotY, 0.5f)
            }

            // First appearance
            controller.setOverlayVisible(true, focusOnShow = true)
            shadowOf(Looper.getMainLooper()).idleFor(100L, TimeUnit.MILLISECONDS)
            assertUnclippedInvariants("first_show_mid")
            shadowOf(Looper.getMainLooper()).idleFor(400L, TimeUnit.MILLISECONDS)
            assertUnclippedInvariants("first_show_settled")
            assertEquals(1f, circle.scaleX, 0.01f)
            assertEquals(1f, circle.scaleY, 0.01f)
            assertEquals(1f, circle.alpha, 0.01f)

            // Disappear and reappear
            controller.setOverlayVisible(false, focusOnShow = false)
            shadowOf(Looper.getMainLooper()).idleFor(400L, TimeUnit.MILLISECONDS)
            assertEquals(View.GONE, controller.rootOverlay.visibility)

            controller.setOverlayVisible(true, focusOnShow = true)
            shadowOf(Looper.getMainLooper()).idleFor(80L, TimeUnit.MILLISECONDS)
            assertUnclippedInvariants("reappear_mid")
            shadowOf(Looper.getMainLooper()).idleFor(400L, TimeUnit.MILLISECONDS)
            assertUnclippedInvariants("reappear_settled")
            assertEquals(View.VISIBLE, controller.rootOverlay.visibility)
            assertEquals(1f, circle.scaleX, 0.01f)
            assertEquals(1f, circle.scaleY, 0.01f)
            assertEquals(1f, circle.alpha, 0.01f)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun `exiting match preserves cached matches across low-RAM TV onStop onTrimMemory and onResume`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val tabField = MainActivity::class.java.getDeclaredField("currentTab").apply { isAccessible = true }
            val matchesField = MainActivity::class.java.getDeclaredField("unfilteredMatches").apply { isAccessible = true }
            val renderedKeyField = MainActivity::class.java.getDeclaredField("lastRenderedMatchesKey").apply { isAccessible = true }
            val awaitingField = MainActivity::class.java.getDeclaredField("awaitingPlayerReturn").apply { isAccessible = true }
            val inMatchesField = MainActivity::class.java.getDeclaredField("lastPlayedInMatches").apply { isAccessible = true }
            val lowRamField = MainActivity::class.java.getDeclaredField("isLowRamDevice").apply { isAccessible = true }
            val adapterField = MainActivity::class.java.getDeclaredField("matchesAdapter").apply { isAccessible = true }
            val loadJobField = MainActivity::class.java.getDeclaredField("matchesLoadJob").apply { isAccessible = true }

            val sampleMatch = SportMatch(
                id = "m_test_1",
                externalMatchId = "ext_1",
                homeName = "Team A",
                awayName = "Team B",
                homeLogo = "https://example.com/a.png",
                awayLogo = "https://example.com/b.png",
                rawTimeText = "20:00",
                startEpochMs = System.currentTimeMillis() + 3_600_000L,
                localTimeText = "20:00",
                status = MatchStatus.NOT_STARTED,
                watchUrl = "https://example.com/m1",
                beinChannelNumber = 1,
                channelLabel = "beIN SPORTS 1",
                leagueName = "League"
            )
            tabField.setInt(activity, 2) // TAB_MATCHES
            lowRamField.setBoolean(activity, true)
            inMatchesField.setBoolean(activity, true)
            awaitingField.setBoolean(activity, true)
            matchesField.set(activity, listOf(sampleMatch))
            renderedKeyField.set(activity, "1|bein||12345")
            val adapter = adapterField.get(activity) as MatchesAdapter
            adapter.submitMatches(listOf(sampleMatch))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, adapter.itemCount)

            // Simulate launching a match on low-RAM Android TV
            controller.pause().stop()
            activity.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            activity.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)

            @Suppress("UNCHECKED_CAST")
            val afterTrimMatches = matchesField.get(activity) as List<SportMatch>
            assertEquals("unfilteredMatches must survive match playback", 1, afterTrimMatches.size)
            assertEquals("1|bein||12345", renderedKeyField.get(activity))

            // Simulate exiting the match back to MainActivity
            loadJobField.set(activity, null)
            controller.start().resume()
            shadowOf(Looper.getMainLooper()).idle()

            @Suppress("UNCHECKED_CAST")
            val afterResumeMatches = matchesField.get(activity) as List<SportMatch>
            assertEquals("Matches must remain populated without reload after match exit", 1, afterResumeMatches.size)
            assertEquals(1, adapter.itemCount)
            assertEquals("1|bein||12345", renderedKeyField.get(activity))
            assertNull("loadTodayMatches must not fire when returning from a match", loadJobField.get(activity))

            // Leaving TAB_MATCHES should still allow memory trim to reclaim matches list
            tabField.setInt(activity, 0) // TAB_HOME
            awaitingField.setBoolean(activity, false)
            activity.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            @Suppress("UNCHECKED_CAST")
            val afterLeaveMatches = matchesField.get(activity) as List<SportMatch>
            assertTrue("Leaving Matches tab should allow trimming cached matches", afterLeaveMatches.isEmpty())
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
