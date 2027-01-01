package com.example.data.update

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.R
import com.example.data.network.NetworkClients
import com.example.ui.util.ZenToast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-connection HTTP Range APK downloader with adaptive concurrency and resumable `.part`/`.meta.json`
 * recovery, plus built-in Android PackageInstaller handoff via [FileProvider].
 *
 * 1. Parallel downloading: splits range-capable payloads into 8–16 byte chunks.
 * 2. Smart connection management: picks initial worker count from [ConnectivityManager] and adapts
 *    concurrent workers dynamically (2..16) based on live throughput and HTTP/socket stability.
 * 3. Resume & recovery: checkpoints each chunk's downloaded offset to `.meta.json` so paused or
 *    interrupted transfers continue seamlessly from remaining byte ranges without starting over.
 */
class ChunkedApkDownloader(
    private val context: Context,
    private val httpClient: OkHttpClient = NetworkClients.downloadClient
) {
    enum class Status {
        IDLE,
        PREPARING,
        DOWNLOADING,
        PAUSED,
        COMPLETED,
        FAILED
    }

    enum class InstallLaunchResult {
        LAUNCHED,
        NEEDS_PERMISSION,
        FAILED
    }

    enum class NetworkTier(val defaultChunks: Int, val minConcurrency: Int, val maxConcurrency: Int) {
        HIGH_SPEED_UNMETERED(defaultChunks = 16, minConcurrency = 4, maxConcurrency = 16),
        STANDARD_WIFI(defaultChunks = 12, minConcurrency = 3, maxConcurrency = 12),
        METERED_OR_CELLULAR(defaultChunks = 8, minConcurrency = 2, maxConcurrency = 8)
    }

    data class ProgressState(
        val status: Status,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val activeConnections: Int = 0,
        val speedBytesPerSec: Long = 0L,
        val targetFile: File? = null,
        val errorMessage: String? = null
    ) {
        val percent: Int
            get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
    }

    internal data class ChunkState(
        val index: Int,
        val start: Long,
        val end: Long,
        @Volatile var downloaded: Long
    ) {
        val length: Long get() = (end - start + 1L).coerceAtLeast(0L)
        val remaining: Long get() = (length - downloaded).coerceAtLeast(0L)
        val isComplete: Boolean get() = downloaded >= length
        val nextOffset: Long get() = start + downloaded
    }

    internal data class ProbeResult(
        val resolvedUrl: String,
        val totalBytes: Long,
        val supportsRanges: Boolean,
        val etag: String?,
        val lastModified: String?
    )

    internal class AdaptiveConnectionController(
        initialTier: NetworkTier,
        totalChunks: Int
    ) {
        private val lock = Any()
        private val minWorkers = minOf(initialTier.minConcurrency, totalChunks.coerceAtLeast(1))
        private val maxWorkers = minOf(initialTier.maxConcurrency, totalChunks.coerceAtLeast(1))
        private var currentTarget: Int = initialTier.defaultChunks.coerceIn(minWorkers, maxWorkers)
        private var consecutiveHealthySamples = 0
        private var consecutiveErrors = 0

        fun targetConcurrency(): Int = synchronized(lock) { currentTarget }

        fun recordSample(bytesPerSec: Long) {
            synchronized(lock) {
                if (bytesPerSec >= 1_500_000L) {
                    consecutiveHealthySamples++
                    consecutiveErrors = 0
                    if (consecutiveHealthySamples >= 2 && currentTarget < maxWorkers) {
                        currentTarget = minOf(maxWorkers, currentTarget + 2)
                        consecutiveHealthySamples = 0
                    }
                } else if (bytesPerSec in 1L until 250_000L) {
                    consecutiveHealthySamples = 0
                    if (currentTarget > minWorkers) {
                        currentTarget = maxOf(minWorkers, currentTarget - 1)
                    }
                }
            }
        }

        fun recordTransientFailure() {
            synchronized(lock) {
                consecutiveErrors++
                consecutiveHealthySamples = 0
                currentTarget = maxOf(minWorkers, (currentTarget / 2).coerceAtLeast(minWorkers))
            }
        }

        fun recordChunkSuccess() {
            synchronized(lock) {
                consecutiveErrors = 0
                consecutiveHealthySamples++
                if (consecutiveHealthySamples >= 2 && currentTarget < maxWorkers) {
                    currentTarget = minOf(maxWorkers, currentTarget + 1)
                    consecutiveHealthySamples = 0
                }
            }
        }
    }

    private val pausedOrCancelled = AtomicBoolean(false)
    private val inFlightCalls = java.util.Collections.synchronizedSet(HashSet<okhttp3.Call>())

    fun pauseOrCancel() {
        pausedOrCancelled.set(true)
        synchronized(inFlightCalls) {
            for (call in inFlightCalls.toList()) {
                runCatching { call.cancel() }
            }
            inFlightCalls.clear()
        }
    }

    fun hasPartialDownload(apkFile: File): Boolean {
        val partFile = AppUpdateStorage.getPartFile(apkFile)
        val metaFile = AppUpdateStorage.getMetaFile(apkFile)
        return partFile.exists() && metaFile.exists() && partFile.length() > 0L
    }

    fun readResumableProgress(apkFile: File): ProgressState? {
        val partFile = AppUpdateStorage.getPartFile(apkFile)
        val metaFile = AppUpdateStorage.getMetaFile(apkFile)
        if (!partFile.exists() || !metaFile.exists()) return null
        val loaded = loadMeta(metaFile) ?: return null
        val done = loaded.chunks.sumOf { it.downloaded.coerceAtMost(it.length) }
        return ProgressState(
            status = Status.PAUSED,
            downloadedBytes = done,
            totalBytes = loaded.totalBytes,
            activeConnections = 0,
            speedBytesPerSec = 0L,
            targetFile = apkFile
        )
    }

    /**
     * Downloads [downloadUrl] to [targetApkFile] synchronously on a background thread,
     * invoking [onProgress] on progress updates and returning the terminal [ProgressState].
     */
    fun download(
        downloadUrl: String,
        targetApkFile: File,
        expectedSizeBytes: Long = 0L,
        onProgress: (ProgressState) -> Unit
    ): ProgressState {
        pausedOrCancelled.set(false)
        runCatching { targetApkFile.parentFile?.mkdirs() }.onFailure { err ->
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = 0L,
                totalBytes = expectedSizeBytes,
                targetFile = targetApkFile,
                errorMessage = err.message ?: context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }

        // Fast-path if already cleanly downloaded
        if (AppUpdateStorage.isValidApkFile(targetApkFile, expectedSizeBytes) &&
            !AppUpdateStorage.getPartFile(targetApkFile).exists()
        ) {
            val size = targetApkFile.length()
            val done = ProgressState(
                status = Status.COMPLETED,
                downloadedBytes = size,
                totalBytes = size,
                targetFile = targetApkFile
            )
            onProgress(done)
            return done
        }

        val partFile = AppUpdateStorage.getPartFile(targetApkFile)
        val metaFile = AppUpdateStorage.getMetaFile(targetApkFile)
        val existingMeta = if (partFile.exists() && metaFile.exists()) loadMeta(metaFile) else null

        onProgress(
            ProgressState(
                status = Status.PREPARING,
                downloadedBytes = existingMeta?.chunks?.sumOf { it.downloaded.coerceAtMost(it.length) } ?: 0L,
                totalBytes = existingMeta?.totalBytes ?: expectedSizeBytes,
                targetFile = targetApkFile
            )
        )

        val probe = try {
            probeRemoteFile(downloadUrl, expectedSizeBytes)
        } catch (t: Throwable) {
            if (pausedOrCancelled.get()) {
                val paused = readResumableProgress(targetApkFile)
                    ?: ProgressState(status = Status.PAUSED, totalBytes = expectedSizeBytes, targetFile = targetApkFile)
                onProgress(paused)
                return paused
            }
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = existingMeta?.chunks?.sumOf { it.downloaded } ?: 0L,
                totalBytes = existingMeta?.totalBytes ?: expectedSizeBytes,
                targetFile = targetApkFile,
                errorMessage = t.message ?: context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }

        if (!probe.supportsRanges || probe.totalBytes < MIN_CHUNKED_SIZE_BYTES) {
            return downloadSingleStream(
                resolvedUrl = probe.resolvedUrl,
                targetApkFile = targetApkFile,
                partFile = partFile,
                metaFile = metaFile,
                expectedTotalBytes = probe.totalBytes,
                onProgress = onProgress
            )
        }

        val networkTier = detectNetworkTier(context)
        val chunks = try {
            resolveOrInitializeChunks(
                partFile = partFile,
                metaFile = metaFile,
                probe = probe,
                networkTier = networkTier
            )
        } catch (t: Throwable) {
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = existingMeta?.chunks?.sumOf { it.downloaded.coerceAtMost(it.length) } ?: 0L,
                totalBytes = probe.totalBytes,
                targetFile = targetApkFile,
                errorMessage = t.message ?: context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }

        val totalBytes = probe.totalBytes
        val alreadyDownloaded = chunks.sumOf { it.downloaded.coerceAtMost(it.length) }
        val totalDownloadedAtomic = AtomicLong(alreadyDownloaded)
        val activeWorkersAtomic = AtomicInteger(0)
        val currentSpeedAtomic = AtomicLong(0L)
        val controller = AdaptiveConnectionController(networkTier, chunks.size)

        val fileWriteLock = Any()
        val metaSaveLock = Any()
        var lastMetaSaveElapsed = SystemClock.elapsedRealtime()
        var lastProgressElapsed = 0L
        var speedWindowStartElapsed = SystemClock.elapsedRealtime()
        var speedWindowStartBytes = alreadyDownloaded

        fun emitProgress(force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            val done = totalDownloadedAtomic.get().coerceIn(0L, totalBytes)
            val dt = now - speedWindowStartElapsed
            if (dt >= 500L) {
                val deltaBytes = (done - speedWindowStartBytes).coerceAtLeast(0L)
                val speed = (deltaBytes * 1000L) / dt
                currentSpeedAtomic.set(speed)
                controller.recordSample(speed)
                speedWindowStartElapsed = now
                speedWindowStartBytes = done
            }
            if (force || now - lastProgressElapsed >= PROGRESS_EMIT_INTERVAL_MS) {
                lastProgressElapsed = now
                onProgress(
                    ProgressState(
                        status = Status.DOWNLOADING,
                        downloadedBytes = done,
                        totalBytes = totalBytes,
                        activeConnections = activeWorkersAtomic.get().coerceAtLeast(1),
                        speedBytesPerSec = currentSpeedAtomic.get(),
                        targetFile = targetApkFile
                    )
                )
            }
            if (now - lastMetaSaveElapsed >= META_CHECKPOINT_INTERVAL_MS) {
                synchronized(metaSaveLock) {
                    if (now - lastMetaSaveElapsed >= META_CHECKPOINT_INTERVAL_MS) {
                        lastMetaSaveElapsed = now
                        saveMeta(metaFile, probe, chunks)
                    }
                }
            }
        }

        emitProgress(force = true)

        val pendingQueue = java.util.concurrent.ConcurrentLinkedQueue<ChunkState>()
        chunks.filter { !it.isComplete }.forEach { pendingQueue.add(it) }

        val poolCap = computeMaxWorkerPoolSize(context, chunks.size)
        val maxPoolSize = minOf(poolCap, chunks.size).coerceAtLeast(1)
        val executor = try {
            Executors.newFixedThreadPool(maxPoolSize)
        } catch (t: Throwable) {
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = alreadyDownloaded,
                totalBytes = totalBytes,
                targetFile = targetApkFile,
                errorMessage = t.message ?: context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }
        val raf = try {
            RandomAccessFile(partFile, "rw")
        } catch (t: Throwable) {
            runCatching { executor.shutdownNow() }
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = alreadyDownloaded,
                totalBytes = totalBytes,
                targetFile = targetApkFile,
                errorMessage = t.message ?: context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }
        try {
            if (raf.length() != totalBytes) {
                raf.setLength(totalBytes)
            }
            saveMeta(metaFile, probe, chunks)

            val fatalError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val activeFutures = ArrayList<Future<Boolean>>(maxPoolSize)

            while (!pausedOrCancelled.get() && fatalError.get() == null) {
                // Reap finished futures
                val iter = activeFutures.iterator()
                while (iter.hasNext()) {
                    val f = iter.next()
                    if (f.isDone) {
                        runCatching { f.get() }
                        iter.remove()
                    }
                }

                if (pendingQueue.isEmpty() && activeFutures.isEmpty()) {
                    break
                }

                val targetWorkers = minOf(controller.targetConcurrency(), maxPoolSize)
                while (!pausedOrCancelled.get() &&
                    fatalError.get() == null &&
                    activeFutures.size < targetWorkers
                ) {
                    val nextChunk = pendingQueue.poll() ?: break
                    val worker = Callable<Boolean> {
                        activeWorkersAtomic.incrementAndGet()
                        try {
                            downloadChunkWithRetry(
                                url = probe.resolvedUrl,
                                chunk = nextChunk,
                                raf = raf,
                                fileWriteLock = fileWriteLock,
                                controller = controller,
                                onBytesWritten = { delta ->
                                    totalDownloadedAtomic.addAndGet(delta)
                                    emitProgress(force = false)
                                }
                            )
                            synchronized(metaSaveLock) {
                                saveMeta(metaFile, probe, chunks)
                            }
                            emitProgress(force = true)
                            true
                        } catch (t: Throwable) {
                            if (!pausedOrCancelled.get()) {
                                fatalError.compareAndSet(null, t)
                            }
                            false
                        } finally {
                            activeWorkersAtomic.decrementAndGet()
                        }
                    }
                    runCatching { activeFutures.add(executor.submit(worker)) }
                        .onFailure { t ->
                            if (!pausedOrCancelled.get()) {
                                fatalError.compareAndSet(null, t)
                            }
                        }
                }

                if (activeFutures.isNotEmpty()) {
                    Thread.sleep(60L)
                }
            }

            // Wait for any remaining workers to unwind cleanly
            for (f in activeFutures) {
                runCatching { f.get() }
            }
            synchronized(metaSaveLock) {
                saveMeta(metaFile, probe, chunks)
            }

            if (pausedOrCancelled.get()) {
                val paused = ProgressState(
                    status = Status.PAUSED,
                    downloadedBytes = totalDownloadedAtomic.get().coerceIn(0L, totalBytes),
                    totalBytes = totalBytes,
                    activeConnections = 0,
                    speedBytesPerSec = 0L,
                    targetFile = targetApkFile
                )
                onProgress(paused)
                return paused
            }

            val err = fatalError.get()
            if (err != null) {
                val failed = ProgressState(
                    status = Status.FAILED,
                    downloadedBytes = totalDownloadedAtomic.get().coerceIn(0L, totalBytes),
                    totalBytes = totalBytes,
                    targetFile = targetApkFile,
                    errorMessage = err.message ?: context.getString(R.string.update_dialog_failed)
                )
                onProgress(failed)
                return failed
            }
        } finally {
            runCatching { raf.fd.sync() }
            runCatching { raf.close() }
            executor.shutdownNow()
        }

        // Verify completion & finalize APK
        val verifiedDownloaded = chunks.sumOf { it.downloaded.coerceAtMost(it.length) }
        if (verifiedDownloaded != totalBytes || !chunks.all { it.isComplete }) {
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = verifiedDownloaded,
                totalBytes = totalBytes,
                targetFile = targetApkFile,
                errorMessage = context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }

        if (targetApkFile.exists()) targetApkFile.delete()
        if (!partFile.renameTo(targetApkFile)) {
            partFile.copyTo(targetApkFile, overwrite = true)
            partFile.delete()
        }
        metaFile.delete()

        if (!AppUpdateStorage.isValidApkFile(targetApkFile, totalBytes)) {
            targetApkFile.delete()
            val failed = ProgressState(
                status = Status.FAILED,
                downloadedBytes = 0L,
                totalBytes = totalBytes,
                targetFile = targetApkFile,
                errorMessage = context.getString(R.string.update_dialog_failed)
            )
            onProgress(failed)
            return failed
        }

        val completed = ProgressState(
            status = Status.COMPLETED,
            downloadedBytes = totalBytes,
            totalBytes = totalBytes,
            activeConnections = 0,
            speedBytesPerSec = 0L,
            targetFile = targetApkFile
        )
        onProgress(completed)
        return completed
    }

    private fun downloadChunkWithRetry(
        url: String,
        chunk: ChunkState,
        raf: RandomAccessFile,
        fileWriteLock: Any,
        controller: AdaptiveConnectionController,
        onBytesWritten: (Long) -> Unit
    ) {
        var attempt = 0
        var lastError: Throwable? = null
        while (!chunk.isComplete && !pausedOrCancelled.get() && attempt < MAX_CHUNK_RETRIES) {
            val rangeStart = chunk.nextOffset
            val rangeEnd = chunk.end
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=$rangeStart-$rangeEnd")
                .header("Accept-Encoding", "identity")
                .get()
                .build()
            val call = httpClient.newCall(req)
            inFlightCalls.add(call)
            try {
                call.execute().use { resp ->
                    val code = resp.code
                    if (code != 206 && !(code == 200 && rangeStart == 0L)) {
                        throw IOException("HTTP $code for range $rangeStart-$rangeEnd")
                    }
                    val stream = resp.body?.byteStream() ?: throw IOException("Empty chunk stream")
                    val buf = ByteArray(IO_BUFFER_BYTES)
                    var writePos = rangeStart
                    var remainingInChunk = chunk.remaining
                    while (!pausedOrCancelled.get() && remainingInChunk > 0L) {
                        val toRead = minOf(buf.size.toLong(), remainingInChunk).toInt()
                        val read = stream.read(buf, 0, toRead)
                        if (read <= 0) break
                        synchronized(fileWriteLock) {
                            raf.seek(writePos)
                            raf.write(buf, 0, read)
                        }
                        writePos += read
                        chunk.downloaded += read
                        remainingInChunk -= read
                        onBytesWritten(read.toLong())
                    }
                }
                if (chunk.isComplete) {
                    controller.recordChunkSuccess()
                    return
                }
                if (pausedOrCancelled.get()) return
                throw IOException("Incomplete chunk ${chunk.index} (${chunk.downloaded}/${chunk.length})")
            } catch (t: Throwable) {
                lastError = t
                if (pausedOrCancelled.get()) return
                controller.recordTransientFailure()
                attempt++
                if (attempt < MAX_CHUNK_RETRIES) {
                    Thread.sleep((250L * (1 shl (attempt - 1))).coerceAtMost(2_000L))
                }
            } finally {
                inFlightCalls.remove(call)
            }
        }
        if (!pausedOrCancelled.get() && !chunk.isComplete) {
            throw lastError ?: IOException("Chunk ${chunk.index} failed")
        }
    }

    private fun downloadSingleStream(
        resolvedUrl: String,
        targetApkFile: File,
        partFile: File,
        metaFile: File,
        expectedTotalBytes: Long,
        onProgress: (ProgressState) -> Unit
    ): ProgressState {
        val req = Request.Builder()
            .url(resolvedUrl)
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val call = httpClient.newCall(req)
        inFlightCalls.add(call)
        var downloaded = 0L
        var totalBytes = expectedTotalBytes
        var lastEmit = 0L
        var speedWindowAt = SystemClock.elapsedRealtime()
        var speedWindowBytes = 0L
        var speed = 0L

        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("Empty response")
                if (body.contentLength() > 0L) totalBytes = body.contentLength()
                partFile.outputStream().use { out ->
                    val buf = ByteArray(IO_BUFFER_BYTES)
                    val stream = body.byteStream()
                    while (!pausedOrCancelled.get()) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = SystemClock.elapsedRealtime()
                        val dt = now - speedWindowAt
                        if (dt >= 500L) {
                            speed = ((downloaded - speedWindowBytes).coerceAtLeast(0L) * 1000L) / dt
                            speedWindowAt = now
                            speedWindowBytes = downloaded
                        }
                        if (now - lastEmit >= PROGRESS_EMIT_INTERVAL_MS) {
                            lastEmit = now
                            onProgress(
                                ProgressState(
                                    status = Status.DOWNLOADING,
                                    downloadedBytes = downloaded,
                                    totalBytes = maxOf(totalBytes, downloaded),
                                    activeConnections = 1,
                                    speedBytesPerSec = speed,
                                    targetFile = targetApkFile
                                )
                            )
                        }
                    }
                    out.flush()
                }
            }
            if (pausedOrCancelled.get()) {
                partFile.delete()
                metaFile.delete()
                val paused = ProgressState(
                    status = Status.PAUSED,
                    downloadedBytes = 0L,
                    totalBytes = totalBytes,
                    targetFile = targetApkFile
                )
                onProgress(paused)
                return paused
            }
            if (targetApkFile.exists()) targetApkFile.delete()
            if (!partFile.renameTo(targetApkFile)) {
                partFile.copyTo(targetApkFile, overwrite = true)
                partFile.delete()
            }
            metaFile.delete()
            val finalSize = targetApkFile.length()
            if (!AppUpdateStorage.isValidApkFile(targetApkFile)) {
                targetApkFile.delete()
                throw IOException("Invalid APK payload")
            }
            val done = ProgressState(
                status = Status.COMPLETED,
                downloadedBytes = finalSize,
                totalBytes = finalSize,
                targetFile = targetApkFile
            )
            onProgress(done)
            done
        } catch (t: Throwable) {
            val status = if (pausedOrCancelled.get()) Status.PAUSED else Status.FAILED
            val res = ProgressState(
                status = status,
                downloadedBytes = downloaded,
                totalBytes = totalBytes,
                targetFile = targetApkFile,
                errorMessage = if (status == Status.FAILED) t.message ?: context.getString(R.string.update_dialog_failed) else null
            )
            onProgress(res)
            res
        } finally {
            inFlightCalls.remove(call)
        }
    }

    internal fun probeRemoteFile(url: String, fallbackSizeBytes: Long): ProbeResult {
        // First try Range GET 0-0 directly — reliably reveals resolved CDN URL, Accept-Ranges, 206 support, and total size in 1 round-trip.
        val rangeReq = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val call = httpClient.newCall(rangeReq)
        inFlightCalls.add(call)
        try {
            call.execute().use { resp ->
                if (resp.code == 403 || resp.code == 405 || resp.code == 416 || resp.code == 501) {
                    return ProbeResult(
                        resolvedUrl = resp.request.url.toString(),
                        totalBytes = fallbackSizeBytes.coerceAtLeast(0L),
                        supportsRanges = false,
                        etag = resp.header("ETag"),
                        lastModified = resp.header("Last-Modified")
                    )
                }
                if (!resp.isSuccessful && resp.code != 206) {
                    throw IOException("HTTP ${resp.code}")
                }
                val finalUrl = resp.request.url.toString()
                val etag = resp.header("ETag")
                val lastModified = resp.header("Last-Modified")
                val contentRange = resp.header("Content-Range")
                val parsedTotal = parseContentRangeTotal(contentRange)
                val acceptRanges = resp.header("Accept-Ranges")?.lowercase().orEmpty()
                val supportsRanges = resp.code == 206 || acceptRanges.contains("bytes")
                val totalBytes = when {
                    parsedTotal > 0L -> parsedTotal
                    resp.code == 200 -> resp.body?.contentLength()?.takeIf { it > 0L } ?: fallbackSizeBytes
                    else -> fallbackSizeBytes
                }
                return ProbeResult(
                    resolvedUrl = finalUrl,
                    totalBytes = totalBytes.coerceAtLeast(0L),
                    supportsRanges = supportsRanges && totalBytes > 0L,
                    etag = etag,
                    lastModified = lastModified
                )
            }
        } finally {
            inFlightCalls.remove(call)
        }
    }

    private fun resolveOrInitializeChunks(
        partFile: File,
        metaFile: File,
        probe: ProbeResult,
        networkTier: NetworkTier
    ): List<ChunkState> {
        val loaded = if (partFile.exists() && partFile.length() == probe.totalBytes && metaFile.exists()) {
            loadMeta(metaFile)
        } else {
            null
        }
        if (loaded != null &&
            loaded.totalBytes == probe.totalBytes &&
            (loaded.etag == null || probe.etag == null || loaded.etag == probe.etag) &&
            loaded.chunks.isNotEmpty()
        ) {
            return loaded.chunks
        }
        val chunkCount = computeChunkCount(probe.totalBytes, networkTier)
        return splitIntoChunks(probe.totalBytes, chunkCount)
    }

    private data class SavedMeta(
        val url: String,
        val totalBytes: Long,
        val etag: String?,
        val lastModified: String?,
        val chunks: List<ChunkState>
    )

    private fun saveMeta(metaFile: File, probe: ProbeResult, chunks: List<ChunkState>) {
        runCatching {
            val arr = JSONArray()
            for (c in chunks) {
                arr.put(JSONObject().apply {
                    put("i", c.index)
                    put("s", c.start)
                    put("e", c.end)
                    put("d", c.downloaded)
                })
            }
            val root = JSONObject().apply {
                put("url", probe.resolvedUrl)
                put("totalBytes", probe.totalBytes)
                probe.etag?.let { put("etag", it) }
                probe.lastModified?.let { put("lastModified", it) }
                put("chunks", arr)
            }
            val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
            tmp.writeText(root.toString())
            if (metaFile.exists()) metaFile.delete()
            if (!tmp.renameTo(metaFile)) {
                tmp.copyTo(metaFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun loadMeta(metaFile: File): SavedMeta? {
        return runCatching {
            val raw = metaFile.readText()
            val obj = JSONObject(raw)
            val total = obj.optLong("totalBytes", -1L)
            if (total <= 0L) return@runCatching null
            val arr = obj.optJSONArray("chunks") ?: return@runCatching null
            val list = ArrayList<ChunkState>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val start = c.optLong("s", -1L)
                val end = c.optLong("e", -1L)
                val done = c.optLong("d", 0L).coerceAtLeast(0L)
                if (start < 0L || end < start) return@runCatching null
                val len = end - start + 1L
                list.add(ChunkState(index = c.optInt("i", i), start = start, end = end, downloaded = done.coerceAtMost(len)))
            }
            SavedMeta(
                url = obj.optString("url", ""),
                totalBytes = total,
                etag = obj.optString("etag", "").takeIf { it.isNotEmpty() },
                lastModified = obj.optString("lastModified", "").takeIf { it.isNotEmpty() },
                chunks = list
            )
        }.getOrNull()
    }

    companion object {
        const val MIN_CHUNKS = 8
        const val MAX_CHUNKS = 16
        const val MIN_CHUNKED_SIZE_BYTES = 512L * 1024L
        private const val IO_BUFFER_BYTES = 32 * 1024
        private const val MAX_CHUNK_RETRIES = 4
        private const val PROGRESS_EMIT_INTERVAL_MS = 120L
        private const val META_CHECKPOINT_INTERVAL_MS = 1_200L

        internal fun computeChunkCount(totalBytes: Long, tier: NetworkTier): Int {
            if (totalBytes < MIN_CHUNKED_SIZE_BYTES) return 1
            val byFileSize = when {
                totalBytes >= 16L * 1024L * 1024L -> tier.defaultChunks
                totalBytes >= 4L * 1024L * 1024L -> minOf(tier.defaultChunks, 12)
                else -> MIN_CHUNKS
            }
            return byFileSize.coerceIn(MIN_CHUNKS, MAX_CHUNKS)
        }

        internal fun computeMaxWorkerPoolSize(context: Context, chunkCount: Int): Int {
            val isLowRam = runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                am != null && (am.isLowRamDevice || am.memoryClass <= 128)
            }.getOrDefault(false)
            val cap = if (isLowRam) 4 else MAX_CHUNKS
            return minOf(cap, chunkCount).coerceAtLeast(1)
        }

        internal fun splitIntoChunks(totalBytes: Long, chunkCount: Int): List<ChunkState> {
            val safeCount = chunkCount.coerceAtLeast(1)
            val base = totalBytes / safeCount
            val rem = totalBytes % safeCount
            val out = ArrayList<ChunkState>(safeCount)
            var cursor = 0L
            for (i in 0 until safeCount) {
                val len = base + if (i < rem) 1L else 0L
                if (len <= 0L) continue
                val start = cursor
                val end = cursor + len - 1L
                out.add(ChunkState(index = i, start = start, end = end, downloaded = 0L))
                cursor = end + 1L
            }
            return out
        }

        internal fun parseContentRangeTotal(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            val totalPart = header.substringAfter('/', "").trim()
            return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: -1L
        }

        fun detectNetworkTier(context: Context): NetworkTier {
            return runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return@runCatching NetworkTier.STANDARD_WIFI
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                    ?: return@runCatching NetworkTier.STANDARD_WIFI
                val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val highBw = caps.linkDownstreamBandwidthKbps >= 50_000
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTier.HIGH_SPEED_UNMETERED
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && unmetered && highBw ->
                        NetworkTier.HIGH_SPEED_UNMETERED
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && unmetered ->
                        NetworkTier.STANDARD_WIFI
                    else -> NetworkTier.METERED_OR_CELLULAR
                }
            }.getOrDefault(NetworkTier.STANDARD_WIFI)
        }

        fun launchApkInstaller(context: Context, apkFile: File): InstallLaunchResult {
            if (!apkFile.exists() || !AppUpdateStorage.isValidApkFile(apkFile)) {
                ZenToast.show(context, R.string.update_dialog_no_browser_toast, ZenToast.LENGTH_SHORT)
                return InstallLaunchResult.FAILED
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val canInstall = runCatching { context.packageManager.canRequestPackageInstalls() }
                    .getOrDefault(true)
                if (!canInstall) {
                    ZenToast.show(context, R.string.update_dialog_allow_install_toast, ZenToast.LENGTH_LONG)
                    val candidates = listOf(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        Intent(Settings.ACTION_SECURITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    for (permIntent in candidates) {
                        if (runCatching { context.startActivity(permIntent); true }.getOrDefault(false)) {
                            break
                        }
                    }
                    return InstallLaunchResult.NEEDS_PERMISSION
                }
            }
            return try {
                val contentUri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = runCatching {
                    context.startActivity(viewIntent)
                    true
                }.getOrDefault(false)
                if (launched) {
                    InstallLaunchResult.LAUNCHED
                } else {
                    @Suppress("DEPRECATION")
                    val installPkgIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                        data = contentUri
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                    }
                    context.startActivity(installPkgIntent)
                    InstallLaunchResult.LAUNCHED
                }
            } catch (_: Throwable) {
                ZenToast.show(context, R.string.update_dialog_no_browser_toast, ZenToast.LENGTH_SHORT)
                InstallLaunchResult.FAILED
            }
        }
    }
}
