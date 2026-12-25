package com.example

import com.example.data.stalker.StalkerMediaType
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class StalkerCompatibilityTest {

    private fun startMockServer(
        handler: (method: String, pathAndQuery: String, headers: Map<String, String>, body: String) -> Triple<Int, Map<String, String>, String>
    ): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0)
        val thread = Thread {
            while (!server.isClosed) {
                try {
                    val sock = server.accept()
                    Thread {
                        sock.use { s ->
                            val input = s.getInputStream().bufferedReader(Charsets.UTF_8)
                            val requestLine = input.readLine() ?: return@use
                            val parts = requestLine.split(" ")
                            val method = parts.getOrNull(0).orEmpty()
                            val target = parts.getOrNull(1).orEmpty()
                            val headers = LinkedHashMap<String, String>()
                            var contentLength = 0
                            while (true) {
                                val line = input.readLine() ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    val k = line.substring(0, colon).trim().lowercase()
                                    val v = line.substring(colon + 1).trim()
                                    headers[k] = v
                                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                                }
                            }
                            val reqBody = if (contentLength > 0) {
                                val buf = CharArray(contentLength)
                                var read = 0
                                while (read < contentLength) {
                                    val n = input.read(buf, read, contentLength - read)
                                    if (n <= 0) break
                                    read += n
                                }
                                String(buf, 0, read)
                            } else {
                                ""
                            }
                            val (status, respHeaders, respBody) = handler(method, target, headers, reqBody)
                            val bytes = respBody.toByteArray(Charsets.UTF_8)
                            val reason = when (status) {
                                200 -> "OK"
                                301 -> "Moved Permanently"
                                404 -> "Not Found"
                                405 -> "Method Not Allowed"
                                429 -> "Too Many Requests"
                                503 -> "Service Unavailable"
                                else -> "Error"
                            }
                            val sb = StringBuilder()
                            sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                            sb.append("Content-Length: ").append(bytes.size).append("\r\n")
                            sb.append("Connection: close\r\n")
                            for ((hk, hv) in respHeaders) {
                                sb.append(hk).append(": ").append(hv).append("\r\n")
                            }
                            sb.append("\r\n")
                            val out = s.getOutputStream()
                            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                            out.write(bytes)
                            out.flush()
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        return server to thread
    }

    private fun testPortal(url: String, id: String = "compat_test"): StalkerPortal {
        val mac = "00:1A:79:11:22:33"
        return StalkerPortal(
            id = id,
            name = "Compat Portal",
            portalUrl = url,
            endpointUrl = null,
            macAddress = mac,
            serialNumber = StalkerPortalClient.deriveSerialNumber(mac),
            deviceId = StalkerPortalClient.deriveDeviceId(mac, "DEV1"),
            lastToken = null
        )
    }

    @Test
    fun `buildRefererUrl never produces double c path`() {
        assertEquals(
            "http://example.tv/c/",
            StalkerPortalClient.buildRefererUrl("http://example.tv/c", "http://example.tv/c/portal.php")
        )
        assertEquals(
            "http://example.tv/c/",
            StalkerPortalClient.buildRefererUrl("http://example.tv/c/", "http://example.tv/c/server/load.php")
        )
        assertEquals(
            "http://example.tv/c/",
            StalkerPortalClient.buildRefererUrl("http://example.tv/c", "http://example.tv/portal.php")
        )
        assertEquals(
            "http://example.tv/stalker_portal/c/",
            StalkerPortalClient.buildRefererUrl("http://example.tv/stalker_portal/c/", "http://example.tv/stalker_portal/server/load.php")
        )
        assertEquals(
            "http://example.tv/c/",
            StalkerPortalClient.buildRefererUrl("http://example.tv/c/index.html", "http://example.tv/c/index.html")
        )
    }

    @Test
    fun `buildEndpointCandidates puts portal_php before stalker_portal for explicit c path`() {
        val candidates = StalkerPortalClient.buildEndpointCandidates("http://example.tv/c")
        assertEquals("http://example.tv/c/portal.php", candidates[0])
        val portalPhpIdx = candidates.indexOf("http://example.tv/portal.php")
        val stalkerPortalIdx = candidates.indexOf("http://example.tv/stalker_portal/server/load.php")
        assertTrue("portal.php should be tried before stalker_portal/server/load.php", portalPhpIdx in 0 until stalkerPortalIdx)
    }

    @Test
    fun `extractAjaxLoaderFromJs ignores comments and resolves StbEmu variables`() {
        val js = """
            this.ajax_loader = '';
            // this.ajax_loader = this.portal_protocol+'://'+this.portal_ip+'/wrong_commented/load.php';
            /* this.ajax_loader = this.portal_protocol+'://'+this.portal_ip+'/block_commented/load.php'; */
            this.ajax_loader = this.portal_protocol+'://'+this.portal_ip+'/portal.php';
        """.trimIndent()
        assertEquals(
            "http://example.tv:8080/portal.php",
            StalkerPortalClient.extractAjaxLoaderFromJs(js, "http://example.tv:8080/c/")
        )

        val jsWithPath = """
            this.portal_path = 'ministra';
            this.ajax_loader = this.portal_protocol+'://'+this.portal_ip+'/' + this.portal_path + '/server/load.php';
        """.trimIndent()
        assertEquals(
            "http://example.tv/ministra/server/load.php",
            StalkerPortalClient.extractAjaxLoaderFromJs(jsWithPath, "http://example.tv/c/")
        )
    }

    @Test
    fun `connectAndHandshake discovers ajax_loader from xpcom_common_js and avoids 404 endpoints`() {
        val requests = Collections.synchronizedList(ArrayList<String>())
        val (server, _) = startMockServer { _, target, headers, _ ->
            requests.add(target)
            val path = target.substringBefore('?')
            when (path) {
                "/c" -> Triple(301, mapOf("Location" to "/c/"), "")
                "/c/" -> Triple(200, mapOf("Content-Type" to "text/html"), "<html><script>loadRequiredFiles(['xpcom.common.js']);</script></html>")
                "/c/xpcom.common.js" -> Triple(
                    200,
                    mapOf("Content-Type" to "application/javascript"),
                    "this.ajax_loader = this.portal_protocol+'://'+this.portal_ip+'/custom_api/portal.php';"
                )
                "/custom_api/portal.php" -> {
                    assertFalse("Referer must not double /c/c/", headers["referer"].orEmpty().contains("/c/c/"))
                    when {
                        target.contains("action=handshake") ->
                            Triple(200, mapOf("Content-Type" to "application/json"), """{"js":{"token":"DISCOVERED_TOK"}}""")
                        target.contains("action=get_profile") ->
                            Triple(200, mapOf("Content-Type" to "application/json"), """{"js":{"id":"9","watchdog_timeout":"30","default_timezone":"UTC"}}""")
                        else ->
                            Triple(200, mapOf("Content-Type" to "application/json"), """{"js":[{"id":"1","title":"News"}]}""")
                    }
                }
                "/stalker_portal/server/load.php" -> Triple(404, emptyMap(), "\n")
                else -> Triple(404, emptyMap(), "")
            }
        }
        try {
            val port = server.localPort
            val client = StalkerPortalClient()
            val portal = testPortal("http://127.0.0.1:$port/c", id = "disc_test")
            StalkerPortalClient.clearPortalSessionCache(portal.id, portal.portalUrl)

            val hs = client.connectAndHandshake(portal)
            assertEquals("http://127.0.0.1:$port/custom_api/portal.php", hs.endpointUrl)
            assertEquals("DISCOVERED_TOK", hs.token)
            assertFalse(
                "Discovery should hit custom_api/portal.php directly without hitting 404 stalker_portal endpoint",
                requests.any { it.startsWith("/stalker_portal/") }
            )

            val (_, catsBody) = client.fetchCategoriesRaw(
                portal.copy(endpointUrl = hs.endpointUrl, lastToken = hs.token),
                StalkerMediaType.ITV
            )
            val cats = StalkerPortalClient.parseCategoriesJson(catsBody, StalkerMediaType.ITV)
            assertEquals(1, cats.size)
            assertEquals("News", cats[0].title)
        } finally {
            server.close()
        }
    }

    @Test
    fun `connectAndHandshake retries HTTP 429 cleanly and never masks 429 with later 404`() {
        val handshakeHits = AtomicInteger(0)
        val (server, _) = startMockServer { _, target, _, _ ->
            val path = target.substringBefore('?')
            when (path) {
                "/portal.php" -> {
                    if (target.contains("action=handshake")) {
                        val hit = handshakeHits.incrementAndGet()
                        if (hit == 1) {
                            Triple(429, mapOf("Retry-After" to "1", "Content-Type" to "text/html"), "<html><h1>429 Too Many Requests</h1></html>")
                        } else {
                            Triple(200, mapOf("Content-Type" to "application/json"), """{"js":{"token":"AFTER_429_TOK"}}""")
                        }
                    } else if (target.contains("action=get_profile")) {
                        Triple(200, mapOf("Content-Type" to "application/json"), """{"js":{"id":"42"}}""")
                    } else {
                        Triple(404, emptyMap(), "")
                    }
                }
                "/c/" -> Triple(200, mapOf("Content-Type" to "text/html"), "<html></html>")
                "/c/xpcom.common.js" -> Triple(200, mapOf("Content-Type" to "application/javascript"), "this.ajax_loader = this.portal_protocol+'://'+this.portal_ip+'/portal.php';")
                else -> Triple(404, emptyMap(), "\n")
            }
        }
        try {
            val port = server.localPort
            val client = StalkerPortalClient()
            val portal = testPortal("http://127.0.0.1:$port/c", id = "rate_limit_ok")
            StalkerPortalClient.clearPortalSessionCache(portal.id, portal.portalUrl)

            val hs = client.connectAndHandshake(portal)
            assertEquals("AFTER_429_TOK", hs.token)
            assertTrue("Should retry after 429", handshakeHits.get() >= 2)
        } finally {
            server.close()
        }

        // Persistent 429 on a valid endpoint must be reported as HTTP 429, NOT overwritten by HTTP 404 from a guessed endpoint
        val (server429, _) = startMockServer { _, target, _, _ ->
            when (target.substringBefore('?')) {
                "/c/portal.php" -> Triple(429, mapOf("Retry-After" to "1"), "<html>429 Too Many Requests</html>")
                else -> Triple(404, emptyMap(), "\n")
            }
        }
        try {
            val port = server429.localPort
            val client = StalkerPortalClient()
            val portal = testPortal("http://127.0.0.1:$port/c", id = "rate_limit_fail")
            StalkerPortalClient.clearPortalSessionCache(portal.id, portal.portalUrl)

            var thrown: Throwable? = null
            try {
                client.connectAndHandshake(portal)
            } catch (e: Throwable) {
                thrown = e
            }
            assertNotNull(thrown)
            assertTrue("Expected HTTP 429 message instead of 404, got: ${thrown?.message}", thrown!!.message.orEmpty().contains("429"))
        } finally {
            server429.close()
        }
    }

    @Test
    fun `connectAndHandshake falls back to POST on 405 and minimal handshake without mac param`() {
        val sawPost = AtomicInteger(0)
        val sawMinimal = AtomicInteger(0)
        val (server, _) = startMockServer { method, target, headers, reqBody ->
            if (target.substringBefore('?') == "/portal.php") {
                if (method == "GET") {
                    Triple(405, mapOf("Content-Type" to "text/html"), "<html>405 Method Not Allowed</html>")
                } else {
                    sawPost.incrementAndGet()
                    assertTrue("Cookie must contain MAC", headers["cookie"].orEmpty().contains("00:1A:79:11:22:33"))
                    if (reqBody.contains("action=handshake") && !reqBody.contains("mac=") && !reqBody.contains("prehash=")) {
                        sawMinimal.incrementAndGet()
                        Triple(200, mapOf("Content-Type" to "application/json"), """{"js":{"token":"POST_MIN_TOK"}}""")
                    } else {
                        Triple(200, mapOf("Content-Type" to "application/json"), """{"js":false,"error":"reject"}""")
                    }
                }
            } else {
                Triple(404, emptyMap(), "")
            }
        }
        try {
            val port = server.localPort
            val client = StalkerPortalClient()
            val portal = testPortal("http://127.0.0.1:$port/portal.php", id = "post_min_test")
            StalkerPortalClient.clearPortalSessionCache(portal.id, portal.portalUrl)

            val hs = client.connectAndHandshake(portal)
            assertEquals("POST_MIN_TOK", hs.token)
            assertTrue("Expected POST fallback on 405", sawPost.get() > 0)
            assertTrue("Expected minimal handshake fallback", sawMinimal.get() > 0)
        } finally {
            server.close()
        }
    }
}
