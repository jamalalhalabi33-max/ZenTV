package com.example.diagnostics

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import com.example.BuildConfig
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-app diagnostic error/warning recorder used by the ZenTV LOG edition (`com.zen.tv.log`).
 *
 * Captures:
 * 1) Explicit structured ERROR/WARNING events across Playback (Movies & Shows, Live TV, Matches),
 *    Proxy (Rust/Kotlin HLS proxy), Server (Stalker/OkHttp/DNS/M3U), Database, Subtitles, Front-end, and System.
 * 2) Live process-scoped `logcat` (`--pid=<pid> *:W`) so every native Rust (`android_logger`),
 *    Media3/ExoPlayer, MediaCodec, FFmpeg, AudioTrack, OkHttp, SQLite, HWUI, and Android framework
 *    warning or error is captured and categorized automatically.
 *
 * Saves reports to the device Downloads folder as `log1.txt`, `log2.txt`, ... without overwriting.
 */
object ZenLogRecorder {
    internal const val SELF_TAG = "ZenLogRecorder"
    private const val MAX_ENTRIES = 10_000
    private val LOG_FILE_REGEX = Regex("^log(\\d+)\\.txt$", RegexOption.IGNORE_CASE)
    private val THREADTIME_REGEX = Regex(
        """^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEFA])\s+([^:]*?)\s*:\s?(.*)$"""
    )

    enum class LogLevel(val label: String) {
        WARNING("WARNING"),
        ERROR("ERROR")
    }

    enum class LogCategory(val label: String) {
        PLAYBACK_VOD("PLAYBACK: MOVIES & SHOWS"),
        PLAYBACK_LIVE("PLAYBACK: LIVE TV"),
        PLAYBACK_MATCHES("PLAYBACK: MATCHES"),
        PLAYBACK_GENERAL("PLAYBACK"),
        PROXY("PROXY"),
        SERVER("SERVER"),
        DATABASE("DATABASE"),
        SUBTITLES("SUBTITLES"),
        FRONTEND("FRONT-END"),
        SYSTEM("SYSTEM")
    }

    data class LogEntry(
        val timestamp: String,
        val level: LogLevel,
        val category: LogCategory,
        val source: String,
        val message: String,
        val details: String? = null
    )

    data class SaveResult(
        val success: Boolean,
        val fileName: String,
        val locationLabel: String,
        val entryCount: Int,
        val errorCount: Int,
        val warningCount: Int,
        val errorMessage: String? = null
    )

    private val lock = Any()
    private val loggingActive = AtomicBoolean(false)
    private val entries = ArrayList<LogEntry>(256)
    private var droppedEntries = 0
    private var startedAtMs = 0L
    private var startedAtFormatted = ""
    private var startedAtLogcatPrefix = ""
    private var logcatProcess: java.lang.Process? = null
    private var logcatThread: Thread? = null
    private var lastExplicitTimestampMs = 0L

    @Volatile
    private var activePlaybackCategory: LogCategory? = null

    @Volatile
    private var onStateChangedListener: ((Boolean) -> Unit)? = null

    fun setOnStateChangedListener(listener: ((Boolean) -> Unit)?) {
        onStateChangedListener = listener
    }

    fun isLogging(): Boolean = loggingActive.get()

    fun getEntryCount(): Int = synchronized(lock) { entries.size }

    fun setActivePlaybackCategory(category: LogCategory?) {
        activePlaybackCategory = category
    }

    fun startLogging(context: Context): Boolean {
        if (!loggingActive.compareAndSet(false, true)) {
            return true
        }
        val now = System.currentTimeMillis()
        synchronized(lock) {
            entries.clear()
            droppedEntries = 0
            startedAtMs = now
            startedAtFormatted = fullTimestampFormat().format(Date(now))
            startedAtLogcatPrefix = logcatDateFormat().format(Date(now))
            lastExplicitTimestampMs = 0L
        }
        startLogcatCapture()
        onStateChangedListener?.invoke(true)
        return true
    }

    fun warn(
        category: LogCategory,
        source: String,
        message: String,
        throwable: Throwable? = null
    ) {
        if (!loggingActive.get()) return
        val details = throwable?.let { formatThrowable(it) }
        appendEntry(LogLevel.WARNING, category, source, message, details, markExplicit = true)
    }

    fun error(
        category: LogCategory,
        source: String,
        message: String,
        throwable: Throwable? = null
    ) {
        if (!loggingActive.get()) return
        val details = throwable?.let { formatThrowable(it) }
        appendEntry(LogLevel.ERROR, category, source, message, details, markExplicit = true)
    }

    fun stopLoggingAndSave(context: Context): SaveResult {
        val wasActive = loggingActive.compareAndSet(true, false)
        stopLogcatCapture()
        val now = System.currentTimeMillis()
        val snapshot: List<LogEntry>
        val dropped: Int
        val started: String
        synchronized(lock) {
            snapshot = entries.toList()
            dropped = droppedEntries
            started = startedAtFormatted.ifBlank { fullTimestampFormat().format(Date(now)) }
            entries.clear()
            droppedEntries = 0
        }
        onStateChangedListener?.invoke(false)

        if (!wasActive && snapshot.isEmpty()) {
            return SaveResult(
                success = false,
                fileName = "",
                locationLabel = "Downloads",
                entryCount = 0,
                errorCount = 0,
                warningCount = 0,
                errorMessage = "Logging was not active."
            )
        }

        val stoppedFormatted = fullTimestampFormat().format(Date(now))
        val errorCount = snapshot.count { it.level == LogLevel.ERROR }
        val warningCount = snapshot.count { it.level == LogLevel.WARNING }
        val report = formatReport(
            startedAt = started,
            stoppedAt = stoppedFormatted,
            deviceLine = buildDeviceLine(context),
            entries = snapshot,
            droppedCount = dropped
        )

        return saveReportToDownloads(
            context = context.applicationContext,
            content = report,
            entryCount = snapshot.size,
            errorCount = errorCount,
            warningCount = warningCount
        )
    }

    internal fun appendEntry(
        level: LogLevel,
        category: LogCategory,
        source: String,
        message: String,
        details: String? = null,
        timestampOverride: String? = null,
        markExplicit: Boolean = false
    ) {
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty() && details.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        val ts = timestampOverride ?: timeOnlyFormat().format(Date(now))
        synchronized(lock) {
            if (!loggingActive.get() && markExplicit) return
            if (markExplicit) {
                lastExplicitTimestampMs = now
            } else {
                // Skip exact duplicate logcat echo if the identical explicit event was just recorded
                val tail = entries.lastOrNull()
                if (tail != null &&
                    tail.level == level &&
                    tail.source.equals(source, ignoreCase = true) &&
                    tail.message.contains(cleanMsg.take(80)) &&
                    (now - lastExplicitTimestampMs) in 0L..1500L
                ) {
                    if (details != null && tail.details.isNullOrBlank()) {
                        entries[entries.lastIndex] = tail.copy(details = details)
                    }
                    return
                }
            }
            if (entries.size >= MAX_ENTRIES) {
                droppedEntries++
                return
            }
            entries.add(
                LogEntry(
                    timestamp = ts,
                    level = level,
                    category = category,
                    source = source.ifBlank { "App" },
                    message = cleanMsg.ifEmpty { "(no message)" },
                    details = details?.trim()?.takeIf { it.isNotEmpty() }
                )
            )
        }
    }

    private fun startLogcatCapture() {
        val myPid = Process.myPid().toString()
        val startPrefix = startedAtLogcatPrefix
        val t = Thread {
            val proc = try {
                ProcessBuilder("logcat", "-v", "threadtime", "--pid=$myPid", "-T", "1", "*:W")
                    .redirectErrorStream(true)
                    .start()
            } catch (_: Throwable) {
                try {
                    ProcessBuilder("logcat", "-v", "threadtime", "--pid=$myPid", "*:W")
                        .redirectErrorStream(true)
                        .start()
                } catch (_: Throwable) {
                    return@Thread
                }
            }
            synchronized(lock) {
                if (!loggingActive.get()) {
                    runCatching { proc.destroy() }
                    return@Thread
                }
                logcatProcess = proc
            }

            try {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                    var currentGroupKey: String? = null
                    var currentDetails = StringBuilder()

                    fun flushPendingDetails() {
                        if (currentDetails.isNotEmpty()) {
                            synchronized(lock) {
                                if (entries.isNotEmpty()) {
                                    val idx = entries.lastIndex
                                    val prev = entries[idx]
                                    val merged = buildString {
                                        if (!prev.details.isNullOrBlank()) {
                                            append(prev.details)
                                            append('\n')
                                        }
                                        append(currentDetails.toString().trimEnd())
                                    }
                                    entries[idx] = prev.copy(details = merged)
                                }
                            }
                            currentDetails.clear()
                        }
                        currentGroupKey = null
                    }

                    while (loggingActive.get()) {
                        val line = reader.readLine() ?: break
                        val match = THREADTIME_REGEX.matchEntire(line) ?: continue
                        val rawDateTime = match.groupValues[1]
                        if (startPrefix.isNotEmpty() && rawDateTime < startPrefix) {
                            continue
                        }
                        val tid = match.groupValues[3]
                        val lvlChar = match.groupValues[4]
                        val tag = match.groupValues[5].trim()
                        val msg = match.groupValues[6]

                        if (tag.equals(SELF_TAG, ignoreCase = true)) continue
                        if (lvlChar != "W" && lvlChar != "E" && lvlChar != "F" && lvlChar != "A") continue

                        val groupKey = "$rawDateTime|$tid|$lvlChar|$tag"
                        val trimmed = msg.trim()
                        val isContinuation = trimmed.startsWith("at ") ||
                            trimmed.startsWith("Caused by:") ||
                            trimmed.startsWith("... ") ||
                            (groupKey == currentGroupKey && currentDetails.length < 16_000)

                        if (isContinuation && entries.isNotEmpty() && currentGroupKey == groupKey) {
                            if (currentDetails.isNotEmpty()) currentDetails.append('\n')
                            currentDetails.append(msg)
                            continue
                        }

                        flushPendingDetails()
                        val level = if (lvlChar == "W") LogLevel.WARNING else LogLevel.ERROR
                        val category = classifyLogcatLine(tag, msg, activePlaybackCategory)
                        val timeOnly = rawDateTime.substringAfter(' ', rawDateTime)
                        appendEntry(
                            level = level,
                            category = category,
                            source = tag.ifBlank { "Native" },
                            message = msg,
                            timestampOverride = timeOnly,
                            markExplicit = false
                        )
                        currentGroupKey = groupKey
                    }
                    flushPendingDetails()
                }
            } catch (_: Throwable) {
                // Stream closed when stopLoggingAndSave destroys process
            } finally {
                runCatching { proc.destroy() }
            }
        }.apply {
            name = "ZenLogcatReader"
            isDaemon = true
        }
        logcatThread = t
        t.start()
    }

    private fun stopLogcatCapture() {
        val proc: java.lang.Process?
        val thread: Thread?
        synchronized(lock) {
            proc = logcatProcess
            logcatProcess = null
            thread = logcatThread
            logcatThread = null
        }
        // Give reader a short beat to drain any final error lines before closing logcat
        if (thread != null && thread.isAlive) {
            runCatching { Thread.sleep(120L) }
        }
        runCatching { proc?.destroy() }
        if (thread != null && thread.isAlive) {
            runCatching { thread.join(350L) }
        }
    }

    internal fun classifyLogcatLine(
        tag: String,
        message: String,
        currentPlaybackCategory: LogCategory?
    ): LogCategory {
        val t = tag.lowercase(Locale.US)
        val m = message.lowercase(Locale.US)

        if (t.contains("stalkerhek") ||
            t.contains("rustengine") ||
            t.contains("proxy") ||
            t.contains("livehlsurlresolver") ||
            m.contains("127.0.0.1") && m.contains("/live/")
        ) {
            return LogCategory.PROXY
        }

        if (t.contains("vodexoplayer") || t.contains("vodplayerui")) {
            return LogCategory.PLAYBACK_VOD
        }
        if (t.contains("zerostream") ||
            t.contains("faststreamfixing") ||
            t.contains("autoframerate") ||
            t.contains("silentaudio")
        ) {
            return LogCategory.PLAYBACK_LIVE
        }
        if (t.contains("matchexoplayer") || t.contains("matchwebembed") || t.contains("chromium") || t.contains("cr_")) {
            return LogCategory.PLAYBACK_MATCHES
        }

        if (t.contains("subtitle") || t.contains("livecue") || t.contains("gemini") || t.contains("translator")) {
            return LogCategory.SUBTITLES
        }

        if (t.contains("sqlite") || t.contains("zendatabase") || t.contains("stalkerfastcatalog") || t.contains("database")) {
            return LogCategory.DATABASE
        }

        if (t.contains("stalkerportal") ||
            t.contains("okhttp") ||
            t.contains("networkclients") ||
            t.contains("fastdns") ||
            t.contains("m3uparser") ||
            t.contains("matchrepository") ||
            t.contains("bein") ||
            m.contains("sockettimeoutexception") ||
            m.contains("unknownhostexception") ||
            m.contains("connectexception") ||
            m.contains("sslhandshakeexception")
        ) {
            return LogCategory.SERVER
        }

        if (t.contains("playeractivity") ||
            t.contains("exoplayer") ||
            t.contains("mediacodec") ||
            t.contains("ccodec") ||
            t.contains("omx") ||
            t.contains("acodec") ||
            t.contains("audiotrack") ||
            t.contains("audioflinger") ||
            t.contains("ffmpeg") ||
            t.contains("mediaextractor") ||
            t.contains("mediaserver") ||
            t.contains("dmx") ||
            t.contains("amvenc") ||
            t.contains("amvdec")
        ) {
            return currentPlaybackCategory ?: LogCategory.PLAYBACK_GENERAL
        }

        if (t.contains("mainactivity") ||
            t.contains("stalkercontroller") ||
            t.contains("adapter") ||
            t.contains("recyclerview") ||
            t.contains("dialog") ||
            t.contains("choreographer") ||
            t.contains("viewrootimpl") ||
            t.contains("windowmanager") ||
            t.contains("hwui") ||
            t.contains("opengl") ||
            t.contains("tvimageloader") ||
            t.contains("coil")
        ) {
            return LogCategory.FRONTEND
        }

        return LogCategory.SYSTEM
    }

    internal fun computeNextLogFileName(existingNames: Collection<String>): String {
        var maxIndex = 0
        for (name in existingNames) {
            val m = LOG_FILE_REGEX.matchEntire(name.trim()) ?: continue
            val n = m.groupValues[1].toIntOrNull() ?: continue
            if (n > maxIndex) maxIndex = n
        }
        return "log${maxIndex + 1}.txt"
    }

    internal fun formatReport(
        startedAt: String,
        stoppedAt: String,
        deviceLine: String,
        entries: List<LogEntry>,
        droppedCount: Int = 0
    ): String {
        val errorCount = entries.count { it.level == LogLevel.ERROR }
        val warningCount = entries.count { it.level == LogLevel.WARNING }
        val divider = "================================================================================"
        val itemSep = "--------------------------------------------------------------------------------"
        val sb = StringBuilder(entries.size * 180 + 512)
        sb.appendLine(divider)
        sb.appendLine("ZenTV LOG Session Report")
        sb.appendLine("Started: $startedAt")
        sb.appendLine("Stopped: $stoppedAt")
        sb.appendLine("Device: $deviceLine")
        sb.appendLine("Total Entries: ${entries.size} (Errors: $errorCount, Warnings: $warningCount)")
        if (droppedCount > 0) {
            sb.appendLine("Dropped (buffer limit reached): $droppedCount")
        }
        sb.appendLine(divider)
        sb.appendLine()

        if (entries.isEmpty()) {
            sb.appendLine("No errors or warnings were recorded during this session.")
            return sb.toString()
        }

        for (entry in entries) {
            sb.append('[')
            sb.append(entry.timestamp)
            sb.append("] [")
            sb.append(entry.level.label)
            sb.append("] [")
            sb.append(entry.category.label)
            sb.append("] [")
            sb.append(entry.source)
            sb.appendLine(']')
            sb.append("Message: ")
            sb.appendLine(entry.message)
            if (!entry.details.isNullOrBlank()) {
                sb.appendLine("Details:")
                sb.appendLine(entry.details)
            }
            sb.appendLine(itemSep)
        }
        return sb.toString()
    }

    private fun saveReportToDownloads(
        context: Context,
        content: String,
        entryCount: Int,
        errorCount: Int,
        warningCount: Int
    ): SaveResult {
        val bytes = content.toByteArray(Charsets.UTF_8)

        // Android 10+ (API 29+): MediaStore.Downloads works with zero runtime storage permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val resolver = context.contentResolver
                val existing = ArrayList<String>()
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf("log%.txt"),
                    null
                )?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        while (cursor.moveToNext()) {
                            cursor.getString(nameIdx)?.let { existing.add(it) }
                        }
                    }
                }
                val fileName = computeNextLogFileName(existing)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore returned null URI for $fileName")
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IllegalStateException("Could not open output stream for $fileName")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return SaveResult(
                    success = true,
                    fileName = fileName,
                    locationLabel = "Downloads/$fileName",
                    entryCount = entryCount,
                    errorCount = errorCount,
                    warningCount = warningCount
                )
            } catch (t: Throwable) {
                Log.w(SELF_TAG, "MediaStore.Downloads save failed, falling back: ${t.message}")
            }
        }

        // Android 7–9 (API 24–28, including MiTV-AESP0) or fallback
        val candidateDirs = listOfNotNull(
            runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
            runCatching { context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
            context.filesDir
        )
        var lastError: Throwable? = null
        for ((idx, dir) in candidateDirs.withIndex()) {
            try {
                if (!dir.exists() && !dir.mkdirs()) {
                    continue
                }
                val existing = dir.list()?.toList().orEmpty()
                val fileName = computeNextLogFileName(existing)
                val target = File(dir, fileName)
                target.writeBytes(bytes)
                val loc = if (idx == 0) "Downloads/$fileName" else target.absolutePath
                return SaveResult(
                    success = true,
                    fileName = fileName,
                    locationLabel = loc,
                    entryCount = entryCount,
                    errorCount = errorCount,
                    warningCount = warningCount
                )
            } catch (t: Throwable) {
                lastError = t
            }
        }

        return SaveResult(
            success = false,
            fileName = "",
            locationLabel = "Downloads",
            entryCount = entryCount,
            errorCount = errorCount,
            warningCount = warningCount,
            errorMessage = lastError?.message ?: "Unable to write log file."
        )
    }

    private fun buildDeviceLine(context: Context): String {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val os = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val app = "${context.packageName} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        return "$model | $os | $app"
    }

    private fun formatThrowable(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    private fun fullTimestampFormat(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private fun timeOnlyFormat(): SimpleDateFormat =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun logcatDateFormat(): SimpleDateFormat =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
}
