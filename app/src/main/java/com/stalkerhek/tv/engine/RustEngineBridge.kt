package com.stalkerhek.tv.engine

import android.util.Log
import com.example.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * JNI bridge matching `zetamins/Stalkerhek-rewrite-android` native `libstalkerhek_engine.so`,
 * extended with ZenTV per-channel continuous live HLS proxy and full Rust backend modules.
 *
 * Loading is guarded so JVM Robolectric tests and non-NDK local builds never crash on class init.
 */
object RustEngineBridge {
    private const val TAG = "RustEngineBridge"

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var nativeLoadError: String? = null
        private set

    /** True only in the Rust Edition build when `libstalkerhek_engine.so` loaded cleanly. */
    val isFullRustBackendActive: Boolean
        get() = BuildConfig.RUST_BACKEND_ENABLED && isNativeLoaded

    init {
        try {
            System.loadLibrary("stalkerhek_engine")
            isNativeLoaded = true
        } catch (t: Throwable) {
            isNativeLoaded = false
            nativeLoadError = t.message ?: t.javaClass.simpleName
            safeLog("Native libstalkerhek_engine not loaded (${nativeLoadError}); using Kotlin backend fallback")
        }
    }

    private fun safeLog(msg: String) {
        try {
            Log.i(TAG, msg)
            com.example.diagnostics.ZenLogRecorder.warn(
                com.example.diagnostics.ZenLogRecorder.LogCategory.PROXY,
                TAG,
                msg
            )
        } catch (_: Throwable) {
        }
    }

    external fun nativeInit(dataDir: String): String
    external fun nativeStartProfile(profileJson: String): String
    external fun nativeStopProfile(profileId: Int): String
    external fun nativeGetChannels(profileId: Int, mediaType: String): String
    external fun nativeGetCategories(profileId: Int, mediaType: String): String
    external fun nativeGetProfiles(): String
    external fun nativeGetProfileStatus(profileId: Int): String
    external fun nativeCreateProfile(profileJson: String): String
    external fun nativeDeleteProfile(profileId: Int): String
    external fun nativeFilterUpdate(actionJson: String): String
    external fun nativeSyncFilters(snapshotJson: String): String
    external fun nativeShutdown(): String
    external fun nativeGetFilterState(profileId: Int): String

    // ZenTV Live HLS Proxy extensions
    external fun nativeEnsureLiveProxyServer(): String
    external fun nativeRegisterLiveStream(configJson: String): String
    external fun nativeUpdateLiveStream(sessionId: String, targetJson: String): String
    external fun nativeStopLiveStream(sessionId: String): String
    external fun nativeGetLiveProxyStatus(): String

    // Full Rust Backend Rewrite extensions
    external fun nativeM3uBegin(playlistId: String): Long
    external fun nativeM3uFeed(handle: Long, chunk: ByteArray, length: Int): ByteArray?
    external fun nativeM3uFinish(handle: Long): ByteArray?
    external fun nativeSearchNormalize(raw: String): String
    external fun nativeSearchScore(query: String, target: String): Int
    external fun nativeSearchFilterIndices(query: String, packedNames: ByteArray): IntArray?
    external fun nativeResolveHostIps(hostname: String): String
    external fun nativeHttpGetJson(url: String, headersJson: String, timeoutMs: Int): String
    external fun nativeFetchTodayMatches(baseUrl: String): String
    external fun nativeResolveMatchStreams(watchUrl: String, externalMatchId: String): String
    external fun nativeParseYallakoraMatches(html: String, nowMs: Long): String
    external fun nativeFetchAndParseBeinXmltv(urlsJson: String, dayStartMs: Long, dayEndMs: Long): String
    external fun nativeFindBeinChannelForMatch(matchJson: String, scheduleJson: String): Int
    external fun nativeAnnotateMatchesForBeinMode(matchesJson: String, scheduleJson: String): String
    external fun nativeIsSameTeam(nameA: String, nameB: String): Boolean
    external fun nativeComputeMatchSimilarity(matchJson: String, entryJson: String): Int
    external fun nativeNormalizeTeamName(raw: String): String
    external fun nativeComputeStreamCadence(renderedFrames: Int, elapsedMs: Long, maxGapMs: Long): String
    external fun nativeEvaluateStreamHealth(
        nowMs: Long,
        channelOpenMs: Long,
        playWhenReady: Boolean,
        playbackState: Int,
        hasVideoSignal: Boolean,
        lastVideoFrameMs: Long,
        lastAdvanceMs: Long,
        lastActionMs: Long,
        activeStuckThresholdMs: Long,
        bufferedAheadMs: Long,
        consecutiveFixCount: Int,
        ultraFastEnabled: Boolean
    ): String
    external fun nativeInspectHlsPlaylist(content: String, prevSeq: Long): String
    external fun nativeTrimMemory(level: Int): String
    external fun nativeGetMemoryStats(): String
    external fun nativeDataStoreInsertPacked(playlistId: String, packed: ByteArray): Int
    external fun nativeDataStoreGetCategories(playlistId: String): String
    external fun nativeDataStoreQueryChannels(
        playlistId: String,
        category: String,
        query: String,
        offset: Int,
        limit: Int
    ): String
    external fun nativeDataStoreSaveBinary(playlistId: String, filePath: String): Boolean
    external fun nativeDataStoreLoadBinary(playlistId: String, filePath: String): Boolean
    external fun nativeDataStoreClear(playlistId: String)

    fun safeInit(dataDir: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeInit(dataDir)
        } catch (t: Throwable) {
            safeLog("nativeInit failed: ${t.message}")
            null
        }
    }

    fun safeEnsureLiveProxyServer(): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeEnsureLiveProxyServer()
        } catch (t: Throwable) {
            safeLog("nativeEnsureLiveProxyServer failed: ${t.message}")
            null
        }
    }

    fun safeRegisterLiveStream(configJson: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeRegisterLiveStream(configJson)
        } catch (t: Throwable) {
            safeLog("nativeRegisterLiveStream failed: ${t.message}")
            null
        }
    }

    fun safeUpdateLiveStream(sessionId: String, targetJson: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeUpdateLiveStream(sessionId, targetJson)
        } catch (t: Throwable) {
            safeLog("nativeUpdateLiveStream failed: ${t.message}")
            null
        }
    }

    fun safeStopLiveStream(sessionId: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeStopLiveStream(sessionId)
        } catch (t: Throwable) {
            safeLog("nativeStopLiveStream failed: ${t.message}")
            null
        }
    }

    fun safeGetLiveProxyStatus(): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeGetLiveProxyStatus()
        } catch (t: Throwable) {
            safeLog("nativeGetLiveProxyStatus failed: ${t.message}")
            null
        }
    }

    fun safeShutdown() {
        if (!isNativeLoaded) return
        try {
            nativeShutdown()
        } catch (_: Throwable) {
        }
    }

    fun safeM3uBegin(playlistId: String): Long? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeM3uBegin(playlistId).takeIf { it > 0L }
        } catch (t: Throwable) {
            safeLog("nativeM3uBegin failed: ${t.message}")
            null
        }
    }

    fun safeM3uFeed(handle: Long, chunk: ByteArray, length: Int): ByteArray? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeM3uFeed(handle, chunk, length)
        } catch (t: Throwable) {
            safeLog("nativeM3uFeed failed: ${t.message}")
            null
        }
    }

    fun safeM3uFinish(handle: Long): ByteArray? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeM3uFinish(handle)
        } catch (t: Throwable) {
            safeLog("nativeM3uFinish failed: ${t.message}")
            null
        }
    }

    inline fun decodeM3uPackedFrame(
        frame: ByteArray,
        groupPool: HashMap<String, String>,
        onChannel: (
            id: String,
            name: String,
            logoUrl: String?,
            groupTitle: String,
            streamUrl: String
        ) -> Unit
    ): Int {
        if (frame.size < 4) return 0
        val buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        val count = buf.int
        if (count <= 0) return 0
        var emitted = 0
        for (i in 0 until count) {
            if (buf.remaining() < 4) break
            val id = readLenPrefixedUtf8(buf)
            val name = readLenPrefixedUtf8(buf)
            val rawLogo = readLenPrefixedUtf8(buf)
            val rawGroup = readLenPrefixedUtf8(buf)
            val streamUrl = readLenPrefixedUtf8(buf)
            val logoUrl = if (rawLogo.isEmpty()) null else rawLogo
            val groupTitle = if (rawGroup.isEmpty()) "" else groupPool.getOrPut(rawGroup) { rawGroup }
            onChannel(id, name, logoUrl, groupTitle, streamUrl)
            emitted++
        }
        return emitted
    }

    fun readLenPrefixedUtf8(buf: ByteBuffer): String {
        if (buf.remaining() < 4) return ""
        val len = buf.int
        if (len <= 0 || len > buf.remaining()) return ""
        val pos = buf.position()
        val s = String(buf.array(), pos, len, Charsets.UTF_8)
        buf.position(pos + len)
        return s
    }

    fun safeSearchNormalize(raw: String): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeSearchNormalize(raw)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeSearchScore(query: String, target: String): Int? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeSearchScore(query, target)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeSearchFilterIndices(query: String, packedNames: ByteArray): IntArray? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeSearchFilterIndices(query, packedNames)
        } catch (_: Throwable) {
            null
        }
    }

    inline fun <T> buildPackedUtf8Names(
        items: List<T>,
        crossinline nameSelector: (T) -> String?
    ): ByteArray {
        val baos = ByteArrayOutputStream(items.size.coerceAtLeast(16) * 24)
        val dos = DataOutputStream(baos)
        dos.writeInt(items.size)
        for (i in items.indices) {
            val s = nameSelector(items[i]).orEmpty()
            val bytes = s.toByteArray(Charsets.UTF_8)
            dos.writeInt(bytes.size)
            dos.write(bytes)
        }
        dos.flush()
        return baos.toByteArray()
    }

    fun safeResolveHostIps(hostname: String): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeResolveHostIps(hostname)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeHttpGetJson(url: String, headersJson: String, timeoutMs: Int): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeHttpGetJson(url, headersJson, timeoutMs)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeFetchTodayMatches(baseUrl: String): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeFetchTodayMatches(baseUrl)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeResolveMatchStreams(watchUrl: String, externalMatchId: String): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeResolveMatchStreams(watchUrl, externalMatchId)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeParseYallakoraMatches(html: String, nowMs: Long): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeParseYallakoraMatches(html, nowMs)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeFetchAndParseBeinXmltv(urlsJson: String, dayStartMs: Long, dayEndMs: Long): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeFetchAndParseBeinXmltv(urlsJson, dayStartMs, dayEndMs)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeFindBeinChannelForMatch(matchJson: String, scheduleJson: String): Int? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeFindBeinChannelForMatch(matchJson, scheduleJson)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeAnnotateMatchesForBeinMode(matchesJson: String, scheduleJson: String): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeAnnotateMatchesForBeinMode(matchesJson, scheduleJson)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeIsSameTeam(nameA: String, nameB: String): Boolean? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeIsSameTeam(nameA, nameB)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeComputeMatchSimilarity(matchJson: String, entryJson: String): Int? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeComputeMatchSimilarity(matchJson, entryJson)
        } catch (_: Throwable) {
            null
        }
    }

    fun safeNormalizeTeamName(raw: String): String? {
        if (!isFullRustBackendActive) return null
        return try {
            nativeNormalizeTeamName(raw)
        } catch (_: Throwable) {
            null
        }
    }

    data class StreamCadence(
        val rawFps: Double,
        val clampedFps: Double,
        val unitMs: Double,
        val framePeriodMs: Double,
        val stuckThresholdMs: Long
    )

    fun safeComputeStreamCadence(
        renderedFrames: Int,
        elapsedMs: Long,
        maxGapMs: Long
    ): StreamCadence? {
        if (!isFullRustBackendActive) return null
        return try {
            val raw = nativeComputeStreamCadence(renderedFrames, elapsedMs, maxGapMs)
            if (raw.isBlank() || raw == "{}") return null
            val obj = org.json.JSONObject(raw)
            if (!obj.has("clampedFps")) return null
            StreamCadence(
                rawFps = obj.optDouble("rawFps", 0.0),
                clampedFps = obj.optDouble("clampedFps", 0.0),
                unitMs = obj.optDouble("unitMs", 0.0),
                framePeriodMs = obj.optDouble("framePeriodMs", 0.0),
                stuckThresholdMs = obj.optLong("stuckThresholdMs", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    data class StreamHealth(
        val shouldAct: Boolean,
        val actionType: Int, // 0 = none, 1 = seek_to_live, 2 = seamless_refresh
        val stuckDurationMs: Long,
        val reason: String
    )

    fun safeEvaluateStreamHealth(
        nowMs: Long,
        channelOpenMs: Long,
        playWhenReady: Boolean,
        playbackState: Int,
        hasVideoSignal: Boolean,
        lastVideoFrameMs: Long,
        lastAdvanceMs: Long,
        lastActionMs: Long,
        activeStuckThresholdMs: Long,
        bufferedAheadMs: Long,
        consecutiveFixCount: Int,
        ultraFastEnabled: Boolean
    ): StreamHealth? {
        if (!isFullRustBackendActive) return null
        return try {
            val raw = nativeEvaluateStreamHealth(
                nowMs,
                channelOpenMs,
                playWhenReady,
                playbackState,
                hasVideoSignal,
                lastVideoFrameMs,
                lastAdvanceMs,
                lastActionMs,
                activeStuckThresholdMs,
                bufferedAheadMs,
                consecutiveFixCount,
                ultraFastEnabled
            )
            if (raw.isBlank() || raw == "{}") return null
            val obj = org.json.JSONObject(raw)
            StreamHealth(
                shouldAct = obj.optBoolean("shouldAct", false),
                actionType = obj.optInt("actionType", 0),
                stuckDurationMs = obj.optLong("stuckDurationMs", 0L),
                reason = obj.optString("reason", "")
            )
        } catch (_: Throwable) {
            null
        }
    }

    data class HlsInspection(
        val isValid: Boolean,
        val mediaSequence: Long,
        val segmentCount: Int,
        val targetDurationSec: Float,
        val hasEndList: Boolean,
        val isStale: Boolean
    )

    fun safeInspectHlsPlaylist(content: String, prevSeq: Long): HlsInspection? {
        if (!isFullRustBackendActive) return null
        return try {
            val raw = nativeInspectHlsPlaylist(content, prevSeq)
            if (raw.isBlank() || raw == "{}") return null
            val obj = org.json.JSONObject(raw)
            HlsInspection(
                isValid = obj.optBoolean("isValid", false),
                mediaSequence = obj.optLong("mediaSequence", -1L),
                segmentCount = obj.optInt("segmentCount", 0),
                targetDurationSec = obj.optDouble("targetDurationSec", 0.0).toFloat(),
                hasEndList = obj.optBoolean("hasEndList", false),
                isStale = obj.optBoolean("isStale", false)
            )
        } catch (_: Throwable) {
            null
        }
    }

    data class NativeMemoryStats(
        val cachedChannelsCount: Int,
        val cachedCategoriesCount: Int,
        val liveSessionsCount: Int,
        val trimEventsCount: Int,
        val lastTrimLevel: Int,
        val approximateAllocatedBytes: Long
    )

    fun safeTrimMemory(level: Int): NativeMemoryStats? {
        if (!isNativeLoaded) return null
        return try {
            val raw = nativeTrimMemory(level)
            if (raw.isBlank() || raw == "{}") return null
            val obj = org.json.JSONObject(raw)
            NativeMemoryStats(
                cachedChannelsCount = obj.optInt("cachedChannelsCount", 0),
                cachedCategoriesCount = obj.optInt("cachedCategoriesCount", 0),
                liveSessionsCount = obj.optInt("liveSessionsCount", 0),
                trimEventsCount = obj.optInt("trimEventsCount", 0),
                lastTrimLevel = obj.optInt("lastTrimLevel", level),
                approximateAllocatedBytes = obj.optLong("approximateAllocatedBytes", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun safeGetMemoryStats(): NativeMemoryStats? {
        if (!isNativeLoaded) return null
        return try {
            val raw = nativeGetMemoryStats()
            if (raw.isBlank() || raw == "{}") return null
            val obj = org.json.JSONObject(raw)
            NativeMemoryStats(
                cachedChannelsCount = obj.optInt("cachedChannelsCount", 0),
                cachedCategoriesCount = obj.optInt("cachedCategoriesCount", 0),
                liveSessionsCount = obj.optInt("liveSessionsCount", 0),
                trimEventsCount = obj.optInt("trimEventsCount", 0),
                lastTrimLevel = obj.optInt("lastTrimLevel", 0),
                approximateAllocatedBytes = obj.optLong("approximateAllocatedBytes", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun safeDataStoreInsertPacked(playlistId: String, packed: ByteArray): Int {
        if (!isFullRustBackendActive) return 0
        return try {
            nativeDataStoreInsertPacked(playlistId, packed)
        } catch (_: Throwable) {
            0
        }
    }

    fun safeDataStoreGetCategories(playlistId: String): List<com.example.data.model.CategorySummary>? {
        if (!isFullRustBackendActive) return null
        return try {
            val raw = nativeDataStoreGetCategories(playlistId)
            if (raw.isBlank() || raw == "[]") return emptyList()
            val arr = org.json.JSONArray(raw)
            val list = ArrayList<com.example.data.model.CategorySummary>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(
                    com.example.data.model.CategorySummary(
                        name = o.optString("categoryName", ""),
                        count = o.optInt("channelCount", 0)
                    )
                )
            }
            list
        } catch (_: Throwable) {
            null
        }
    }

    data class DataStoreQueryResult(
        val channels: List<com.example.data.model.Channel>,
        val totalMatches: Int,
        val offset: Int,
        val limit: Int
    )

    fun safeDataStoreQueryChannels(
        playlistId: String,
        category: String,
        query: String,
        offset: Int,
        limit: Int
    ): DataStoreQueryResult? {
        if (!isFullRustBackendActive) return null
        return try {
            val raw = nativeDataStoreQueryChannels(playlistId, category, query, offset, limit)
            if (raw.isBlank() || raw == "{}") return null
            val obj = org.json.JSONObject(raw)
            val arr = obj.optJSONArray("channels")
            val channels = ArrayList<com.example.data.model.Channel>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    channels.add(
                        com.example.data.model.Channel(
                            id = o.optString("id", ""),
                            playlistId = playlistId,
                            playlistName = "",
                            name = o.optString("name", ""),
                            logoUrl = if (o.isNull("logoUrl")) null else o.optString("logoUrl").takeIf { it.isNotBlank() },
                            groupTitle = o.optString("groupTitle", ""),
                            streamUrl = o.optString("streamUrl", "")
                        )
                    )
                }
            }
            DataStoreQueryResult(
                channels = channels,
                totalMatches = obj.optInt("totalMatches", channels.size),
                offset = obj.optInt("offset", offset),
                limit = obj.optInt("limit", limit)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun safeDataStoreSaveBinary(playlistId: String, filePath: String): Boolean {
        if (!isFullRustBackendActive) return false
        return try {
            nativeDataStoreSaveBinary(playlistId, filePath)
        } catch (_: Throwable) {
            false
        }
    }

    fun safeDataStoreLoadBinary(playlistId: String, filePath: String): Boolean {
        if (!isFullRustBackendActive) return false
        return try {
            nativeDataStoreLoadBinary(playlistId, filePath)
        } catch (_: Throwable) {
            false
        }
    }

    fun safeDataStoreClear(playlistId: String) {
        if (!isFullRustBackendActive) return
        try {
            nativeDataStoreClear(playlistId)
        } catch (_: Throwable) {
        }
    }
}


