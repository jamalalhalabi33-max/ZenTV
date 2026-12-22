package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.diagnostics.ZenLogRecorder
import com.example.diagnostics.ZenLogRecorder.LogCategory
import com.example.diagnostics.ZenLogRecorder.LogEntry
import com.example.diagnostics.ZenLogRecorder.LogLevel
import com.example.ui.adapter.PlayerAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ZenLogRecorderTest {

    @Test
    fun computeNextLogFileName_incrementsSafelyWithoutOverwriting() {
        assertEquals("log1.txt", ZenLogRecorder.computeNextLogFileName(emptyList()))
        assertEquals("log1.txt", ZenLogRecorder.computeNextLogFileName(listOf("notes.txt", "log.txt")))
        assertEquals("log2.txt", ZenLogRecorder.computeNextLogFileName(listOf("log1.txt")))
        assertEquals(
            "log11.txt",
            ZenLogRecorder.computeNextLogFileName(listOf("log1.txt", "log2.txt", "log10.txt", "LOG3.TXT"))
        )
    }

    @Test
    fun classifyLogcatLine_categorizesBackendProxyPlaybackServerAndUi() {
        assertEquals(
            LogCategory.PROXY,
            ZenLogRecorder.classifyLogcatLine("StalkerHlsProxy", "upstream reset", null)
        )
        assertEquals(
            LogCategory.PROXY,
            ZenLogRecorder.classifyLogcatLine("RustEngineBridge", "native failure", null)
        )
        assertEquals(
            LogCategory.PLAYBACK_VOD,
            ZenLogRecorder.classifyLogcatLine("VodExoPlayerEngine", "HTTP 403", null)
        )
        assertEquals(
            LogCategory.PLAYBACK_LIVE,
            ZenLogRecorder.classifyLogcatLine("ZeroStreamEngine", "behind live window", null)
        )
        assertEquals(
            LogCategory.PLAYBACK_MATCHES,
            ZenLogRecorder.classifyLogcatLine("MatchExoPlayerEngine", "codec stalled", null)
        )
        assertEquals(
            LogCategory.PLAYBACK_VOD,
            ZenLogRecorder.classifyLogcatLine("MediaCodec", "decoder error", LogCategory.PLAYBACK_VOD)
        )
        assertEquals(
            LogCategory.PLAYBACK_LIVE,
            ZenLogRecorder.classifyLogcatLine("AudioTrack", "underrun", LogCategory.PLAYBACK_LIVE)
        )
        assertEquals(
            LogCategory.SERVER,
            ZenLogRecorder.classifyLogcatLine("OkHttp", "SocketTimeoutException", null)
        )
        assertEquals(
            LogCategory.DATABASE,
            ZenLogRecorder.classifyLogcatLine("SQLiteDatabase", "busy", null)
        )
        assertEquals(
            LogCategory.SUBTITLES,
            ZenLogRecorder.classifyLogcatLine("SubtitleExtractor", "missing cues", null)
        )
        assertEquals(
            LogCategory.FRONTEND,
            ZenLogRecorder.classifyLogcatLine("MainActivity", "focus failed", null)
        )
        assertEquals(
            LogCategory.SYSTEM,
            ZenLogRecorder.classifyLogcatLine("AndroidRuntime", "fatal", null)
        )
    }

    @Test
    fun formatReport_includesHeaderCountsCategoriesAndDetails() {
        val entries = listOf(
            LogEntry(
                timestamp = "01:40:12.100",
                level = LogLevel.ERROR,
                category = LogCategory.PLAYBACK_VOD,
                source = "VodExoPlayerEngine",
                message = "HTTP 403 on movie.php",
                details = "java.io.IOException: Forbidden"
            ),
            LogEntry(
                timestamp = "01:40:13.200",
                level = LogLevel.WARNING,
                category = LogCategory.PROXY,
                source = "StalkerHlsProxy",
                message = "Retrying segment"
            )
        )
        val report = ZenLogRecorder.formatReport(
            startedAt = "2026-12-22 01:40:00.000",
            stoppedAt = "2026-12-22 01:41:00.000",
            deviceLine = "TestDevice | Android 13 | com.zen.tv.log v1.0",
            entries = entries
        )
        assertTrue(report.contains("ZenTV LOG Session Report"))
        assertTrue(report.contains("Total Entries: 2 (Errors: 1, Warnings: 1)"))
        assertTrue(report.contains("[01:40:12.100] [ERROR] [PLAYBACK: MOVIES & SHOWS] [VodExoPlayerEngine]"))
        assertTrue(report.contains("java.io.IOException: Forbidden"))
        assertTrue(report.contains("[01:40:13.200] [WARNING] [PROXY] [StalkerHlsProxy]"))
    }

    @Test
    fun recorder_startRecordAndStopSavesSequentialLogFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(ZenLogRecorder.startLogging(context))
        assertTrue(ZenLogRecorder.isLogging())

        ZenLogRecorder.error(LogCategory.PLAYBACK_VOD, "VodExoPlayerEngine", "Test VOD error")
        ZenLogRecorder.warn(LogCategory.PROXY, "StalkerHlsProxy", "Test proxy warning")
        assertTrue(ZenLogRecorder.getEntryCount() >= 2)

        val result = ZenLogRecorder.stopLoggingAndSave(context)
        assertFalse(ZenLogRecorder.isLogging())
        assertTrue("Expected save success, got: ${result.errorMessage}", result.success)
        assertTrue("Expected logN.txt name, got: ${result.fileName}", result.fileName.matches(Regex("log\\d+\\.txt")))
        assertTrue(result.errorCount >= 1)
        assertTrue(result.warningCount >= 1)
    }

    @Test
    fun playerAdapter_showsLoggingRowOnlyWhenEnabled() {
        val hiddenAdapter = PlayerAdapter(onPlayerSelected = {}, showLoggingRow = false)
        hiddenAdapter.submitData(emptyList(), null)
        assertEquals(-1, hiddenAdapter.findPositionByRowTag(PlayerAdapter.TAG_LOGGING))

        val visibleAdapter = PlayerAdapter(onPlayerSelected = {}, showLoggingRow = true)
        visibleAdapter.submitData(emptyList(), null)
        assertTrue(visibleAdapter.findPositionByRowTag(PlayerAdapter.TAG_LOGGING) >= 0)
    }
}
