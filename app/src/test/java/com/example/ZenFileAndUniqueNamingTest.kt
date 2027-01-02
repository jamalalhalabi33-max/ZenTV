package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.ZenDatabaseHelper
import com.example.data.importer.ZenBulkImporter
import com.example.data.model.SourceNameResolver
import com.example.data.parser.ZenAccountEntry
import com.example.data.parser.ZenFileParser
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import com.example.player.ExternalMediaIntentHelper
import com.example.ui.dialog.FilePickerDialog
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZenFileAndUniqueNamingTest {

    @Test
    fun parseText_handlesM3uSingleMacMultiMacCommentsBomAndDedup() {
        val sample = "\uFEFF" + listOf(
            "# My bulk accounts",
            "http://alpha.example.com:80//get.php?username=u1&password=p%2F1&type=m3u_plus",
            "",
            "http://alpha.example.com/get.php?username=u1&password=p%2F1&type=m3u_plus",
            "",
            "http://portal-one.example.com:8080/c/",
            "00:1a:79:11:22:33",
            "",
            "https://portal-two.example.com/stalker_portal/c/",
            "MAC: 00:1A:79:AA:BB:01",
            "00:1A:79:AA:BB:02",
            "00-1A-79-AA-BB-03",
            "00:1A:79:AA:BB:01"
        ).joinToString("\r\n")

        val result = ZenFileParser.parseText(sample)

        assertEquals(0, result.invalidLineCount)
        assertEquals(2, result.duplicateCount)
        assertEquals(1, result.m3uCount)
        assertEquals(4, result.stalkerCount)

        val m3u = result.entries.filterIsInstance<ZenAccountEntry.M3u>().single()
        assertEquals(
            "http://alpha.example.com:80/get.php?username=u1&password=p%2F1&type=m3u_plus",
            m3u.url
        )
        assertEquals("alpha.example.com", m3u.suggestedName)

        val stalker = result.entries.filterIsInstance<ZenAccountEntry.Stalker>()
        assertEquals("00:1A:79:11:22:33", stalker[0].macAddress)
        assertEquals("00:1A:79:AA:BB:01", stalker[1].macAddress)
        assertEquals("00:1A:79:AA:BB:02", stalker[2].macAddress)
        assertEquals("00:1A:79:AA:BB:03", stalker[3].macAddress)
    }

    @Test
    fun parseRealAttachedSampleFile_parsesCleanlyWithHostnameNames() {
        val candidates = listOf(
            File("public/assets/aistudio/m3u_links_only_424fcaf2.txt"),
            File("../public/assets/aistudio/m3u_links_only_424fcaf2.txt")
        )
        val sampleFile = candidates.firstOrNull { it.exists() }
        org.junit.Assume.assumeTrue(
            "External sample attachment not present in workspace",
            sampleFile != null
        )
        requireNotNull(sampleFile)

        val parsed = sampleFile.inputStream().use { ZenFileParser.parseStream(it) }

        assertEquals(0, parsed.invalidLineCount)
        assertTrue("Expected > 100 M3U entries, got ${parsed.m3uCount}", parsed.m3uCount > 100)
        assertEquals(0, parsed.stalkerCount)

        val names = parsed.entries.map { it.suggestedName }.toSet()
        assertTrue("Expected dule.host in derived names", names.contains("dule.host"))
        assertTrue("Expected planettvweb.com in derived names", names.contains("planettvweb.com"))
        assertTrue("Expected besttvbrd.shop in derived names", names.contains("besttvbrd.shop"))
        assertFalse("Generic get.php should not be used as name", names.contains("get.php"))
        assertTrue(
            "Percent-encoded parameters should remain intact",
            parsed.entries.filterIsInstance<ZenAccountEntry.M3u>().any { it.url.contains("%2F") || it.url.contains("%40") }
        )
    }

    @Test
    fun sourceNameResolver_appendsIncrementalSuffixesCaseInsensitively() {
        val used = mutableSetOf<String>()
        assertEquals("Alpha", SourceNameResolver.reserveUniqueName("Alpha", used))
        assertEquals("Alpha 2", SourceNameResolver.reserveUniqueName("Alpha", used))
        assertEquals("alpha 3", SourceNameResolver.reserveUniqueName("alpha", used))
        assertEquals("Alpha 4", SourceNameResolver.reserveUniqueName("  Alpha  ", used))
        assertEquals(
            "iptv.host",
            SourceNameResolver.deriveDefaultPlaylistName("http://www.iptv.host:8080/get.php?u=a&p=b")
        )
        assertEquals(
            "sports_list",
            SourceNameResolver.deriveDefaultPlaylistName("https://cdn.example.com/lists/sports_list.m3u8")
        )
    }

    @Test
    fun database_enforcesUniqueNamesAcrossPlaylistsAndPortals() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper(context)
        try {
            val m3uBody = "#EXTM3U\n#EXTINF:-1,Ch 1\nhttp://s.example.com/1.ts\n"
            val p1 = db.insertPlaylistStreaming(
                playlistId = UUID.randomUUID().toString(),
                name = "Shared",
                sourceType = "URL",
                sourcePath = "http://s.example.com/get.php",
                inputStream = ByteArrayInputStream(m3uBody.toByteArray())
            )
            assertEquals("Shared", p1.name)

            val portal1 = db.insertStalkerPortal(
                StalkerPortal(
                    id = UUID.randomUUID().toString(),
                    name = "Shared",
                    portalUrl = "http://portal.example.com/c/",
                    endpointUrl = null,
                    macAddress = "00:1A:79:00:00:01",
                    serialNumber = StalkerPortalClient.deriveSerialNumber("00:1A:79:00:00:01"),
                    deviceId = StalkerPortalClient.deriveDeviceId("00:1A:79:00:00:01", "DEV1"),
                    lastToken = null
                )
            )
            assertEquals("Shared 2", portal1.name)

            val p2 = db.insertPlaylistStreaming(
                playlistId = UUID.randomUUID().toString(),
                name = "shared",
                sourceType = "URL",
                sourcePath = "http://s2.example.com/get.php",
                inputStream = ByteArrayInputStream(m3uBody.toByteArray())
            )
            assertEquals("shared 3", p2.name)

            // Self-rename keeps own name unchanged
            assertEquals("Shared", db.renamePlaylist(p1.id, "Shared"))
            // Renaming portal1 to "Shared" excludes its own current name ("Shared 2"), so it reuses "Shared 2"
            assertEquals("Shared 2", db.renameStalkerPortal(portal1.id, "Shared"))
            // Renaming p2 to "Shared" when "Shared" and "Shared 2" exist gives "Shared 3" (its own slot)
            assertEquals("Shared 3", db.renamePlaylist(p2.id, "Shared"))
            // Adding a brand-new portal named "Shared" gets "Shared 4"
            val portal2 = db.insertStalkerPortal(
                StalkerPortal(
                    id = UUID.randomUUID().toString(),
                    name = "Shared",
                    portalUrl = "http://portal2.example.com/c/",
                    endpointUrl = null,
                    macAddress = "00:1A:79:00:00:02",
                    serialNumber = StalkerPortalClient.deriveSerialNumber("00:1A:79:00:00:02"),
                    deviceId = StalkerPortalClient.deriveDeviceId("00:1A:79:00:00:02", "DEV1"),
                    lastToken = null
                )
            )
            assertEquals("Shared 4", portal2.name)
        } finally {
            db.close()
            context.deleteDatabase("zentv.db")
        }
    }

    @Test
    fun zenBulkImporter_importsInParallelSkipsErrorsAndLeavesNoTempFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ZenDatabaseHelper(context)
        val tmpCache = File(context.cacheDir, "zen_test_cache_${System.nanoTime()}").apply { mkdirs() }
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.contains("html-err") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "text/html")
                        .body("<html>Login failed</html>".toResponseBody("text/html".toMediaType()))
                        .build()
                    url.contains("dead-500") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(500)
                        .message("Server Error")
                        .body("err".toResponseBody("text/plain".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "audio/x-mpegurl")
                        .body(
                            "#EXTM3U\n#EXTINF:-1 group-title=\"News\",Live 1\nhttp://stream.test/live1.ts\n"
                                .toResponseBody("audio/x-mpegurl".toMediaType())
                        )
                        .build()
                }
            }
            .build()

        try {
            val parseResult = ZenFileParser.parseText(
                listOf(
                    "http://same.host/get.php?u=1",
                    "",
                    "http://same.host/get.php?u=2",
                    "",
                    "http://same.host/get.php?u=3",
                    "",
                    "http://html-err.host/get.php?u=1",
                    "",
                    "http://dead-500.host/get.php?u=1"
                ).joinToString("\n")
            )

            val summary = ZenBulkImporter.importAll(
                parseResult = parseResult,
                db = db,
                cacheDir = tmpCache,
                isLowRamDevice = false,
                httpClient = mockClient
            )

            assertFalse(summary.cancelled)
            assertEquals(3, summary.addedM3u)
            assertEquals(0, summary.addedStalker)
            assertEquals(2, summary.skipped)

            val savedNames = db.getPlaylists().map { it.name }.sorted()
            assertEquals(listOf("same.host", "same.host 2", "same.host 3"), savedNames)
            assertTrue(
                "Expected temp files to be cleaned up, found: ${tmpCache.list()?.toList()}",
                tmpCache.list().isNullOrEmpty()
            )
        } finally {
            db.close()
            tmpCache.deleteRecursively()
            context.deleteDatabase("zentv.db")
        }
    }

    @Test
    fun filePickerAndIntentHelper_recognizeZenFiles() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "zen_picker_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val zenFile = File(tempDir, "accounts.zen").apply { writeText("http://a.test/get.php") }
            val upperZenFile = File(tempDir, "BACKUP.ZEN").apply { writeText("http://b.test/get.php") }
            val zenDir = File(tempDir, "folder.zen").apply { mkdirs() }

            assertTrue(FilePickerDialog.isPlaylistFile(zenFile))
            assertTrue(FilePickerDialog.isPlaylistFile(upperZenFile))
            assertFalse(FilePickerDialog.isPlaylistFile(zenDir))

            assertTrue(
                ExternalMediaIntentHelper.isZenFileCandidate(
                    uri = Uri.parse("content://com.android.providers.downloads/document/123"),
                    intentMimeType = "application/octet-stream",
                    displayName = "my_accounts.zen"
                )
            )
            assertTrue(
                ExternalMediaIntentHelper.isZenFileCandidate(
                    uri = Uri.parse("file:///sdcard/Download/all.ZEN"),
                    intentMimeType = null,
                    displayName = null
                )
            )
            assertEquals("my_accounts", ExternalMediaIntentHelper.stripZenExtension("my_accounts.zen"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
