package com.example

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.settings.SettingsManager
import com.example.ui.adapter.PlayerAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackNavigationAndPredictiveBackTest {

    @Test
    fun `predictive back preference defaults to false and persists changes`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("zentv_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = SettingsManager(ctx)
        assertFalse(settings.isPredictiveBackEnabled())
        settings.setPredictiveBackEnabled(true)
        assertTrue(settings.isPredictiveBackEnabled())
        settings.setPredictiveBackEnabled(false)
        assertFalse(settings.isPredictiveBackEnabled())
    }

    @Test
    fun `player adapter shows predictive back toggle only when enabled for supported mobile`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val hiddenAdapter = PlayerAdapter(onPlayerSelected = {}, showPredictiveBackRow = false)
        hiddenAdapter.submitData(emptyList(), SettingsManager.PACKAGE_BUILT_IN)
        assertEquals(-1, hiddenAdapter.findPositionByRowTag(PlayerAdapter.TAG_PREDICTIVE_BACK))

        var toggledTo: Boolean? = null
        val visibleAdapter = PlayerAdapter(
            onPlayerSelected = {},
            onPredictiveBackToggle = { toggledTo = it },
            showPredictiveBackRow = true
        )
        visibleAdapter.submitData(
            newList = emptyList(),
            currentPrefPackage = SettingsManager.PACKAGE_BUILT_IN,
            predictiveBackEnabled = false
        )
        val pos = visibleAdapter.findPositionByRowTag(PlayerAdapter.TAG_PREDICTIVE_BACK)
        assertTrue(pos >= 0)

        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = visibleAdapter
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1080, 2400)
        }
        val row = rv.findViewWithTag<View>(PlayerAdapter.TAG_PREDICTIVE_BACK)
        assertNotNull(row)
        val sw = row.findViewById<View>(R.id.sw_setting_toggle)
        assertNotNull(sw)
        assertTrue(sw.performClick())
        assertEquals(true, toggledTo)
    }

    @Test
    fun `manifest enables predictive back only on MainActivity`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""android:enableOnBackInvokedCallback="false""""))
        val mainBlock = manifest.substringAfter("""android:name=".MainActivity"""").substringBefore("</activity>")
        assertTrue(mainBlock.contains("""android:enableOnBackInvokedCallback="true""""))
        val playerBlock = manifest.substringAfter("""android:name=".player.PlayerActivity"""").substringBefore("</activity>")
        assertTrue(playerBlock.contains("""android:enableOnBackInvokedCallback="false""""))
        // Sanity check that MainActivity resolves in package manager
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val info = ctx.packageManager.getActivityInfo(
            android.content.ComponentName(ctx, MainActivity::class.java),
            PackageManager.GET_META_DATA
        )
        assertNotNull(info)
    }

    @Test
    fun `double back exits only on second press within window at root tab`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        // Ensure we are at a root tab (Favorites) with no active search or player-return guard.
        setField(activity, "currentTab", 1)
        setField(activity, "browseLevel", 0)
        setField(activity, "returnedFromPlayerElapsedMs", -10_000L)

        // First back press at root shows toast and does NOT finish.
        activity.onBackPressedDispatcher.onBackPressed()
        assertFalse(activity.isFinishing)

        // Wait past the 2000ms exit window -> pressing back again resets and does NOT finish.
        SystemClock.sleep(0)
        shadowOf(Looper.getMainLooper()).idleFor(2500, TimeUnit.MILLISECONDS)
        // Advance elapsedRealtime manually using shadow clock helper via reflection of lastBackExitPressMs
        setField(activity, "lastBackExitPressMs", SystemClock.elapsedRealtime() - 2500L)
        activity.onBackPressedDispatcher.onBackPressed()
        assertFalse(activity.isFinishing)

        // Second back press within 2000ms cleanly finishes the activity.
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `predictive back gesture scrubs full page only when toggle is enabled`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()
        shadowOf(Looper.getMainLooper()).idle()

        val settings = SettingsManager(activity)
        val rvCategories = activity.findViewById<RecyclerView>(R.id.rv_categories)
        rvCategories.layout(0, 0, 1080, 1920)
        val rvFavorites = activity.findViewById<RecyclerView>(R.id.rv_favorites)
        rvFavorites.layout(0, 0, 1080, 1920)

        // Put MainActivity on a full sub-page (Home M3U browseLevel = 1)
        setField(activity, "currentTab", 0)
        setField(activity, "homeMode", getEnumField(activity, "HomeMode", "M3U"))
        setField(activity, "browseLevel", 1)
        setField(activity, "latestConfig", Configuration(activity.resources.configuration).apply {
            uiMode = Configuration.UI_MODE_TYPE_NORMAL
        })

        // Toggle OFF (default): progress events must NOT scrub the view.
        settings.setPredictiveBackEnabled(false)
        activity.onBackPressedDispatcher.dispatchOnBackStarted(
            BackEventCompat(0f, 500f, 0f, BackEventCompat.EDGE_LEFT)
        )
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(
            BackEventCompat(120f, 520f, 0.5f, BackEventCompat.EDGE_LEFT)
        )
        assertEquals(0f, rvCategories.translationX, 0.01f)
        assertEquals(1f, rvCategories.scaleX, 0.01f)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()

        // Toggle ON: progress events smoothly translate, scale, and fade the full page.
        settings.setPredictiveBackEnabled(true)
        activity.onBackPressedDispatcher.dispatchOnBackStarted(
            BackEventCompat(0f, 500f, 0f, BackEventCompat.EDGE_LEFT)
        )
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(
            BackEventCompat(150f, 560f, 0.6f, BackEventCompat.EDGE_LEFT)
        )
        assertTrue(rvCategories.translationX > 0f)
        assertTrue(rvCategories.scaleX < 1f)
        assertTrue(rvCategories.alpha < 1f)

        // Cancelling resets cleanly back to resting state.
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(0f, rvCategories.translationX, 0.5f)
        assertEquals(1f, rvCategories.scaleX, 0.01f)
        assertEquals(1f, rvCategories.alpha, 0.01f)

        // Root tab (Favorites) must NOT scrub even when predictive back toggle is ON.
        setField(activity, "currentTab", 1)
        setField(activity, "browseLevel", 0)
        activity.onBackPressedDispatcher.dispatchOnBackStarted(
            BackEventCompat(0f, 500f, 0f, BackEventCompat.EDGE_LEFT)
        )
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(
            BackEventCompat(150f, 520f, 0.6f, BackEventCompat.EDGE_LEFT)
        )
        assertEquals(0f, rvFavorites.translationX, 0.01f)
        assertEquals(1f, rvFavorites.scaleX, 0.01f)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun getEnumField(target: Any, enumClassName: String, constantName: String): Any {
        val enumClass = target.javaClass.declaredClasses.first { it.simpleName == enumClassName }
        return enumClass.enumConstants!!.first { (it as Enum<*>).name == constantName }
    }
}
