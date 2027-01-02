package com.example.data.importer

import com.example.data.db.ZenDatabaseHelper
import com.example.data.model.SourceNameResolver
import com.example.data.network.NetworkClients
import com.example.data.parser.ZenAccountEntry
import com.example.data.parser.ZenParseResult
import com.example.data.stalker.StalkerPortal
import com.example.data.stalker.StalkerPortalClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class ZenBulkProgress(
    val completed: Int,
    val total: Int,
    val addedM3u: Int,
    val addedStalker: Int,
    val skipped: Int,
    val activeLabel: String
)

data class ZenBulkSummary(
    val totalParsed: Int,
    val addedM3u: Int,
    val addedStalker: Int,
    val skipped: Int,
    val duplicatesIgnored: Int,
    val cancelled: Boolean,
    val firstAddedPlaylistId: String? = null,
    val firstAddedPortalId: String? = null
)

/**
 * Maximum-throughput bulk importer for `.zen` files.
 *
 * Optimization highlights:
 * - Parallel multi-host downloads via [NetworkClients.bulkImportClient] (64 total, 4/host cap to avoid
 *   rate-limiting when a `.zen` file contains dozens of accounts on the same IPTV panel).
 * - Streams every M3U response to a tiny temp file in `cacheDir` (zero heap buffering -> safe on
 *   1GB TV sticks even with 200+ accounts), parses directly into SQLite through a single serialized
 *   writer mutex (zero lock contention), and deletes the temp file immediately.
 * - Multi-MAC Stalker portal blocks share a discovered endpoint URL so `portal.php` / `load.php`
 *   discovery runs once per portal host instead of once per MAC.
 * - Resumes/reserves unique names (`Host`, `Host 2`, `Host 3`, ...) atomically across ALL existing
 *   playlists and portals before inserting.
 */
object ZenBulkImporter {

    private const val USER_AGENT_DEFAULT = "ZenTV/1.0 (Android TV)"
    private const val USER_AGENT_VLC_FALLBACK = "VLC/3.0.20 LibVLC/3.0.20"
    private const val IO_BUFFER_BYTES = 256 * 1024

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun importAll(
        parseResult: ZenParseResult,
        db: ZenDatabaseHelper,
        cacheDir: File,
        isLowRamDevice: Boolean,
        httpClient: OkHttpClient = NetworkClients.bulkImportClient,
        stalkerClient: StalkerPortalClient = StalkerPortalClient(),
        onProgress: (ZenBulkProgress) -> Unit = {}
    ): ZenBulkSummary = withContext(Dispatchers.IO) {
        val entries = parseResult.entries
        val total = entries.size
        if (total == 0) {
            return@withContext ZenBulkSummary(
                totalParsed = 0,
                addedM3u = 0,
                addedStalker = 0,
                skipped = 0,
                duplicatesIgnored = parseResult.duplicateCount,
                cancelled = false
            )
        }

        val usedNamesLower = db.getAllSourceNamesLower()
        val nameMutex = Mutex()
        val dbWriteMutex = Mutex()

        val completedCount = AtomicInteger(0)
        val addedM3uCount = AtomicInteger(0)
        val addedStalkerCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0)
        var firstPlaylistId: String? = null
        var firstPortalId: String? = null
        var wasCancelled = false

        val tmpRoot = File(cacheDir, "zen_bulk_tmp_${System.nanoTime()}").apply { mkdirs() }
        val activeCalls = ConcurrentHashMap.newKeySet<Call>()

        val m3uEntries = entries.filterIsInstance<ZenAccountEntry.M3u>()
        val stalkerGroups = entries
            .filterIsInstance<ZenAccountEntry.Stalker>()
            .groupBy { StalkerPortalClient.extractPortalOrigin(it.portalUrl).ifBlank { it.portalUrl.lowercase() } }

        val maxM3uWorkers = if (isLowRamDevice) 16 else 32
        val maxStalkerHostWorkers = if (isLowRamDevice) 6 else 12
        val m3uSemaphore = Semaphore(maxM3uWorkers)
        val stalkerHostSemaphore = Semaphore(maxStalkerHostWorkers)
        val hostSemaphores = ConcurrentHashMap<String, Semaphore>()

        fun emitProgress(label: String) {
            onProgress(
                ZenBulkProgress(
                    completed = completedCount.get(),
                    total = total,
                    addedM3u = addedM3uCount.get(),
                    addedStalker = addedStalkerCount.get(),
                    skipped = skippedCount.get(),
                    activeLabel = label
                )
            )
        }

        try {
            coroutineScope {
                val m3uJobs = m3uEntries.map { entry ->
                    async(Dispatchers.IO) {
                        val hostKey = entry.suggestedName.lowercase()
                        val perHostSem = hostSemaphores.getOrPut(hostKey) { Semaphore(3) }
                        m3uSemaphore.withPermit {
                            perHostSem.withPermit {
                                var tempFile: File? = null
                                try {
                                    tempFile = File(tmpRoot, "m3u_${UUID.randomUUID()}.tmp")
                                    val ok = downloadM3uToTempFile(
                                        client = httpClient,
                                        url = entry.url,
                                        dest = tempFile,
                                        activeCalls = activeCalls
                                    )
                                    if (!ok || !tempFile.exists() || tempFile.length() == 0L) {
                                        skippedCount.incrementAndGet()
                                        return@withPermit
                                    }

                                    currentCoroutineContext().ensureActive()
                                    val finalName = nameMutex.withLock {
                                        SourceNameResolver.reserveUniqueName(
                                            desiredName = entry.suggestedName,
                                            usedNamesLower = usedNamesLower,
                                            fallback = "Playlist"
                                        )
                                    }
                                    val playlistId = UUID.randomUUID().toString()
                                    val saved = dbWriteMutex.withLock {
                                        BufferedInputStream(FileInputStream(tempFile), IO_BUFFER_BYTES).use { bis ->
                                            db.insertPlaylistStreaming(
                                                playlistId = playlistId,
                                                name = finalName,
                                                sourceType = "URL",
                                                sourcePath = entry.url,
                                                inputStream = bis,
                                                alreadyUniqueName = true
                                            )
                                        }
                                    }
                                    if (saved.channelCount > 0) {
                                        if (firstPlaylistId == null) firstPlaylistId = saved.id
                                        addedM3uCount.incrementAndGet()
                                    } else {
                                        dbWriteMutex.withLock {
                                            runCatching { db.deletePlaylist(saved.id) }
                                        }
                                        nameMutex.withLock {
                                            usedNamesLower.remove(SourceNameResolver.normalizeKey(finalName))
                                        }
                                        skippedCount.incrementAndGet()
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    skippedCount.incrementAndGet()
                                } finally {
                                    runCatching { tempFile?.delete() }
                                    completedCount.incrementAndGet()
                                    emitProgress(entry.suggestedName)
                                }
                            }
                        }
                    }
                }

                val stalkerJobs = stalkerGroups.entries.map { (_, groupEntries) ->
                    async(Dispatchers.IO) {
                        stalkerHostSemaphore.withPermit {
                            // Discover the working endpoint once for the entire multi-MAC portal group
                            var discoveredEndpoint: String? = null
                            for (entry in groupEntries) {
                                val basePortal = StalkerPortal(
                                    id = UUID.randomUUID().toString(),
                                    name = entry.suggestedName,
                                    portalUrl = entry.portalUrl,
                                    endpointUrl = discoveredEndpoint,
                                    macAddress = entry.macAddress,
                                    serialNumber = StalkerPortalClient.deriveSerialNumber(entry.macAddress),
                                    deviceId = StalkerPortalClient.deriveDeviceId(entry.macAddress, "DEV1"),
                                    lastToken = null
                                )
                                try {
                                    val hs = stalkerClient.connectAndHandshake(basePortal)
                                    currentCoroutineContext().ensureActive()
                                    discoveredEndpoint = hs.endpointUrl
                                    val finalName = nameMutex.withLock {
                                        SourceNameResolver.reserveUniqueName(
                                            desiredName = entry.suggestedName,
                                            usedNamesLower = usedNamesLower,
                                            fallback = "Stalker Portal"
                                        )
                                    }
                                    val verified = basePortal.copy(
                                        name = finalName,
                                        endpointUrl = hs.endpointUrl,
                                        lastToken = hs.token,
                                        stbModel = hs.stbModel,
                                        expirationDate = hs.expirationDate
                                    )
                                    dbWriteMutex.withLock {
                                        db.insertStalkerPortal(verified, alreadyUniqueName = true)
                                    }
                                    if (firstPortalId == null) firstPortalId = verified.id
                                    addedStalkerCount.incrementAndGet()
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    skippedCount.incrementAndGet()
                                } finally {
                                    completedCount.incrementAndGet()
                                    emitProgress(entry.suggestedName)
                                }
                            }
                        }
                    }
                }

                (m3uJobs + stalkerJobs).awaitAll()
            }
        } catch (ce: CancellationException) {
            wasCancelled = true
            activeCalls.forEach { runCatching { it.cancel() } }
            activeCalls.clear()
        } finally {
            activeCalls.forEach { runCatching { it.cancel() } }
            activeCalls.clear()
            runCatching { tmpRoot.deleteRecursively() }
        }

        ZenBulkSummary(
            totalParsed = total,
            addedM3u = addedM3uCount.get(),
            addedStalker = addedStalkerCount.get(),
            skipped = skippedCount.get(),
            duplicatesIgnored = parseResult.duplicateCount,
            cancelled = wasCancelled,
            firstAddedPlaylistId = firstPlaylistId,
            firstAddedPortalId = firstPortalId
        )
    }

    private fun downloadM3uToTempFile(
        client: OkHttpClient,
        url: String,
        dest: File,
        activeCalls: MutableSet<Call>
    ): Boolean {
        val primary = executeDownloadAttempt(client, url, USER_AGENT_DEFAULT, dest, activeCalls)
        if (primary == AttemptResult.SUCCESS) return true
        if (primary == AttemptResult.RETRY_WITH_VLC_UA) {
            return executeDownloadAttempt(client, url, USER_AGENT_VLC_FALLBACK, dest, activeCalls) ==
                AttemptResult.SUCCESS
        }
        return false
    }

    private enum class AttemptResult {
        SUCCESS,
        RETRY_WITH_VLC_UA,
        FAILED
    }

    private fun executeDownloadAttempt(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        dest: File,
        activeCalls: MutableSet<Call>
    ): AttemptResult {
        val req = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Connection", "keep-alive")
                .build()
        } catch (_: Throwable) {
            return AttemptResult.FAILED
        }
        val call = client.newCall(req)
        activeCalls.add(call)
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    return if (resp.code == 403 || resp.code == 406) {
                        AttemptResult.RETRY_WITH_VLC_UA
                    } else {
                        AttemptResult.FAILED
                    }
                }
                val body = resp.body ?: return AttemptResult.FAILED
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/html") || contentType.contains("application/json")) {
                    // Reject obvious error HTML / JSON login failures immediately
                    return AttemptResult.FAILED
                }
                var bytesWritten = 0L
                val headBuf = ByteArray(512)
                var headLen = 0
                BufferedOutputStream(FileOutputStream(dest), IO_BUFFER_BYTES).use { out ->
                    val src = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buf)
                        if (read <= 0) break
                        if (headLen < headBuf.size) {
                            val toCopy = minOf(read, headBuf.size - headLen)
                            System.arraycopy(buf, 0, headBuf, headLen, toCopy)
                            headLen += toCopy
                            if (headLen >= 32) {
                                val headStart = String(headBuf, 0, headLen, Charsets.UTF_8)
                                    .removePrefix("\uFEFF")
                                    .trimStart()
                                if (headStart.startsWith("<!DOCTYPE", ignoreCase = true) ||
                                    headStart.startsWith("<html", ignoreCase = true)
                                ) {
                                    return AttemptResult.FAILED
                                }
                            }
                        }
                        out.write(buf, 0, read)
                        bytesWritten += read
                    }
                    out.flush()
                }
                if (bytesWritten > 0L) AttemptResult.SUCCESS else AttemptResult.FAILED
            }
        } catch (_: Throwable) {
            AttemptResult.FAILED
        } finally {
            activeCalls.remove(call)
        }
    }
}
