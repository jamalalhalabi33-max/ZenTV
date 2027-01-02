package com.example.data.settings

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import com.example.R
import com.example.data.model.VideoPlayerApp

enum class StarterTab(val tabIndex: Int) {
    HOME(0),
    FAVORITES(1),
    MATCHES(2),
    SETTINGS(3);

    fun getDisplayName(context: Context): String = when (this) {
        HOME -> context.getString(R.string.nav_home)
        FAVORITES -> context.getString(R.string.nav_favorites)
        MATCHES -> context.getString(R.string.nav_matches)
        SETTINGS -> context.getString(R.string.nav_settings)
    }

    companion object {
        fun fromStored(value: String?): StarterTab = when (value) {
            HOME.name, "CHANNELS", "STALKER" -> HOME
            FAVORITES.name -> FAVORITES
            MATCHES.name -> MATCHES
            SETTINGS.name, "PLAYERS" -> SETTINGS
            else -> FAVORITES
        }
    }
}

enum class MatchSourceMode {
    BEIN_SPORTS_AR;

    fun getDisplayName(context: Context): String =
        context.getString(R.string.match_source_bein_name)

    companion object {
        fun fromStored(@Suppress("UNUSED_PARAMETER") value: String?): MatchSourceMode =
            BEIN_SPORTS_AR
    }
}

data class SavedBeinCategory(
    val id: String,
    val name: String
)

class SettingsManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("zentv_settings", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_PLAYER_PACKAGE = "preferred_player_package"
        private const val KEY_PLAYER_ACTIVITY = "preferred_player_activity"
        private const val KEY_PLAYER_LABEL = "preferred_player_label"
        private const val KEY_STARTER_TAB = "starter_app_tab"
        private const val KEY_MATCH_SOURCE_MODE = "matches_source_mode"
        private const val KEY_BEIN_FAV_CAT_ID = "bein_fav_category_id"
        private const val KEY_BEIN_FAV_CAT_NAME = "bein_fav_category_name"
        private const val KEY_BEIN_FAV_CATEGORIES_JSON = "bein_fav_categories_json"
        private const val KEY_FULL_HLS_MODE = "full_hls_mode"
        private const val KEY_STALKERHEK_ENABLED = "stalkerhek_enabled"
        const val PACKAGE_BUILT_IN = "zentv_built_in_player"

        private val EXT_TS_REGEX = Regex("""([?&])(extension|output|type)=ts(?=&|$|#)""", RegexOption.IGNORE_CASE)
        private val NUMERIC_TS_PATH_REGEX = Regex("""^([^?#]+/\d+)\.ts(\?.*|#.*)?$""", RegexOption.IGNORE_CASE)

        private val KNOWN_TV_PLAYERS = listOf(
            "org.videolan.vlc",
            "com.mxtech.videoplayer.ad",
            "com.mxtech.videoplayer.pro",
            "com.brouken.player",
            "org.xbmc.kodi",
            "org.courville.nova",
            "is.xyz.mpv"
        )
    }

    fun getPreferredPlayerPackage(): String? {
        val raw = prefs.getString(KEY_PLAYER_PACKAGE, PACKAGE_BUILT_IN)
        return raw?.takeIf { it.isNotEmpty() }
    }

    fun getPreferredPlayerActivity(): String? {
        val pkg = getPreferredPlayerPackage() ?: return null
        return if (pkg == PACKAGE_BUILT_IN) {
            prefs.getString(KEY_PLAYER_ACTIVITY, com.example.player.PlayerActivity::class.java.name)
        } else {
            prefs.getString(KEY_PLAYER_ACTIVITY, null)
        }
    }

    fun getPreferredPlayerLabel(): String? = prefs.getString(KEY_PLAYER_LABEL, null)
    fun isBuiltInPlayerSelected(): Boolean = getPreferredPlayerPackage() == PACKAGE_BUILT_IN

    fun getStarterTab(): StarterTab =
        StarterTab.fromStored(prefs.getString(KEY_STARTER_TAB, null))

    fun setStarterTab(tab: StarterTab) {
        prefs.edit().putString(KEY_STARTER_TAB, tab.name).commit()
    }

    fun getMatchSourceMode(): MatchSourceMode = MatchSourceMode.BEIN_SPORTS_AR

    fun setMatchSourceMode(@Suppress("UNUSED_PARAMETER") mode: MatchSourceMode) {
        prefs.edit().putString(KEY_MATCH_SOURCE_MODE, MatchSourceMode.BEIN_SPORTS_AR.name).apply()
    }

    fun getBeinFavoriteCategories(): List<SavedBeinCategory> {
        val rawJson = prefs.getString(KEY_BEIN_FAV_CATEGORIES_JSON, null)
        if (!rawJson.isNullOrBlank()) {
            val parsed = runCatching {
                val arr = org.json.JSONArray(rawJson)
                val out = ArrayList<SavedBeinCategory>(arr.length())
                val seen = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val name = obj.optString("name", "").trim()
                    if (id.isNotEmpty() && seen.add(id)) {
                        out.add(SavedBeinCategory(id, name))
                    }
                }
                out
            }.getOrNull()
            if (parsed != null) return parsed
        }
        // Migrate legacy single category selection transparently.
        val legacyId = prefs.getString(KEY_BEIN_FAV_CAT_ID, "")?.trim().orEmpty()
        if (legacyId.isNotEmpty()) {
            val legacyName = prefs.getString(KEY_BEIN_FAV_CAT_NAME, "")?.trim().orEmpty()
            return listOf(SavedBeinCategory(legacyId, legacyName))
        }
        return emptyList()
    }

    fun getBeinFavoriteCategoryIds(): List<String> =
        getBeinFavoriteCategories().map { it.id }

    fun getBeinFavoriteCategoryId(): String =
        getBeinFavoriteCategories().firstOrNull()?.id.orEmpty()

    fun getBeinFavoriteCategoryName(): String {
        val cats = getBeinFavoriteCategories()
        return when {
            cats.isEmpty() -> ""
            cats.size == 1 -> cats.first().name
            else -> "${cats.size} categories"
        }
    }

    fun setBeinFavoriteCategories(categories: List<SavedBeinCategory>) {
        val seen = HashSet<String>()
        val clean = categories.mapNotNull { cat ->
            val id = cat.id.trim()
            if (id.isEmpty() || !seen.add(id)) null else SavedBeinCategory(id, cat.name.trim())
        }
        val arr = org.json.JSONArray()
        for (cat in clean) {
            arr.put(
                org.json.JSONObject()
                    .put("id", cat.id)
                    .put("name", cat.name)
            )
        }
        val editor = prefs.edit()
            .putString(KEY_BEIN_FAV_CATEGORIES_JSON, arr.toString())
        val first = clean.firstOrNull()
        if (first != null) {
            editor.putString(KEY_BEIN_FAV_CAT_ID, first.id)
            editor.putString(KEY_BEIN_FAV_CAT_NAME, first.name)
        } else {
            editor.remove(KEY_BEIN_FAV_CAT_ID)
            editor.remove(KEY_BEIN_FAV_CAT_NAME)
        }
        editor.apply()
    }

    fun setBeinFavoriteCategory(categoryId: String, categoryName: String) {
        val id = categoryId.trim()
        if (id.isEmpty()) {
            clearBeinFavoriteCategory()
        } else {
            setBeinFavoriteCategories(listOf(SavedBeinCategory(id, categoryName.trim())))
        }
    }

    fun clearBeinFavoriteCategory() {
        prefs.edit()
            .remove(KEY_BEIN_FAV_CAT_ID)
            .remove(KEY_BEIN_FAV_CAT_NAME)
            .remove(KEY_BEIN_FAV_CATEGORIES_JSON)
            .apply()
    }

    fun getSavedMatchServerKey(channelNumber: Int): String? {
        if (channelNumber !in 1..9) return null
        return prefs.getString("bein_saved_server_ch_$channelNumber", null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun setSavedMatchServerKey(channelNumber: Int, stableKey: String) {
        if (channelNumber !in 1..9) return
        val clean = stableKey.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove("bein_saved_server_ch_$channelNumber").apply()
        } else {
            prefs.edit().putString("bein_saved_server_ch_$channelNumber", clean).apply()
        }
    }

    fun isFullHlsModeEnabled(): Boolean = prefs.getBoolean(KEY_FULL_HLS_MODE, true)

    fun setFullHlsModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FULL_HLS_MODE, enabled).apply()
    }

    fun isStalkerhekEnabled(): Boolean = prefs.getBoolean(KEY_STALKERHEK_ENABLED, true)

    fun setStalkerhekEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STALKERHEK_ENABLED, enabled).apply()
        com.example.player.StalkerHlsProxyManager.setEnabled(context, enabled)
    }

    /**
     * Central gate for all token refresh, proxy, and session-auth playback systems across
     * Live TV, Movies, and Shows.
     */
    fun isTokenHandlingEnabled(): Boolean = prefs.getBoolean(KEY_STALKERHEK_ENABLED, true)

    fun applyLiveM3u8Preference(
        url: String,
        isVod: Boolean,
        forceM3u8: Boolean = false,
        isStalker: Boolean = true
    ): String {
        val shouldPreferHls = forceM3u8 || (isStalker && isFullHlsModeEnabled())
        return com.example.player.LiveHlsUrlResolver.rewriteUrlImmediate(
            url = url,
            isVod = isVod,
            forceM3u8 = shouldPreferHls
        )
    }

    fun setPreferredPlayer(player: VideoPlayerApp) {
        if (player.isSystemDefault) {
            prefs.edit()
                .putString(KEY_PLAYER_PACKAGE, "")
                .remove(KEY_PLAYER_ACTIVITY)
                .remove(KEY_PLAYER_LABEL)
                .apply()
        } else {
            prefs.edit()
                .putString(KEY_PLAYER_PACKAGE, player.packageName)
                .putString(KEY_PLAYER_ACTIVITY, player.activityName)
                .putString(KEY_PLAYER_LABEL, player.label)
                .apply()
        }
    }

    private val playersCacheLock = Any()

    @Volatile
    private var cachedInstalledPlayers: List<VideoPlayerApp>? = null

    @JvmOverloads
    fun getInstalledVideoPlayers(forceRefresh: Boolean = false): List<VideoPlayerApp> {
        if (!forceRefresh) {
            cachedInstalledPlayers?.let { return it }
        }
        synchronized(playersCacheLock) {
            if (!forceRefresh) {
                cachedInstalledPlayers?.let { return it }
            }
            val pm = context.packageManager
            val playersMap = mutableMapOf<String, VideoPlayerApp>()

            // 1. App's Built-in ZeroStream Player option first
            val builtInPlayer = VideoPlayerApp(
                packageName = PACKAGE_BUILT_IN,
                activityName = com.example.player.PlayerActivity::class.java.name,
                label = context.getString(R.string.player_built_in),
                icon = null,
                isSystemDefault = false,
                isBuiltIn = true
            )

        // 2. System Default entry
        val defaultApp = VideoPlayerApp(
            packageName = "",
            activityName = null,
            label = context.getString(R.string.player_system_default),
            icon = null,
            isSystemDefault = true
        )

        val iconMaxPx = (context.resources.displayMetrics.density * 32f).toInt().coerceIn(48, 96)

        val isSelfOrSibling: (String) -> Boolean = { pkg ->
            pkg == context.packageName || pkg == "com.zen.tv" || pkg == "com.zen.tv.log"
        }

        // 2. Query Intent for video/*
        val videoIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("http://example.com/video.mp4"), "video/*")
        }
        val resolveInfos = pm.queryIntentActivities(videoIntent, PackageManager.MATCH_DEFAULT_ONLY)
        for (info in resolveInfos) {
            val pkg = info.activityInfo.packageName
            if (!isSelfOrSibling(pkg) && !playersMap.containsKey(pkg)) {
                val label = info.loadLabel(pm).toString()
                val icon = normalizePlayerIcon(info.loadIcon(pm), iconMaxPx)
                playersMap[pkg] = VideoPlayerApp(
                    packageName = pkg,
                    activityName = info.activityInfo.name,
                    label = label,
                    icon = icon
                )
            }
        }

        // 3. Query Intent for mpegurl / m3u8
        val m3uIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("http://example.com/stream.m3u8"), "application/x-mpegurl")
        }
        val m3uResolve = pm.queryIntentActivities(m3uIntent, PackageManager.MATCH_DEFAULT_ONLY)
        for (info in m3uResolve) {
            val pkg = info.activityInfo.packageName
            if (!isSelfOrSibling(pkg) && !playersMap.containsKey(pkg)) {
                val label = info.loadLabel(pm).toString()
                val icon = normalizePlayerIcon(info.loadIcon(pm), iconMaxPx)
                playersMap[pkg] = VideoPlayerApp(
                    packageName = pkg,
                    activityName = info.activityInfo.name,
                    label = label,
                    icon = icon
                )
            }
        }

        // 4. Check known TV players explicitly
        for (pkg in KNOWN_TV_PLAYERS) {
            if (!isSelfOrSibling(pkg) && !playersMap.containsKey(pkg)) {
                try {
                    val appInfo = pm.getApplicationInfo(pkg, 0)
                    val label = pm.getApplicationLabel(appInfo).toString()
                    val icon = normalizePlayerIcon(pm.getApplicationIcon(appInfo), iconMaxPx)
                    playersMap[pkg] = VideoPlayerApp(
                        packageName = pkg,
                        activityName = null,
                        label = label,
                        icon = icon
                    )
                } catch (_: PackageManager.NameNotFoundException) {}
            }
        }

            val result = mutableListOf<VideoPlayerApp>()
            result.add(builtInPlayer)
            result.add(defaultApp)
            result.addAll(playersMap.values.sortedBy { it.label.lowercase() })
            val immutableResult = result.toList()
            cachedInstalledPlayers = immutableResult
            return immutableResult
        }
    }

    private fun normalizePlayerIcon(icon: Drawable?, maxPx: Int): Drawable? {
        if (icon == null) return null
        if (icon is BitmapDrawable) {
            val existing = icon.bitmap
            if (existing != null && !existing.isRecycled &&
                existing.width in 1..maxPx && existing.height in 1..maxPx
            ) {
                return icon
            }
        }
        val safeMax = maxPx.coerceAtLeast(16)
        val intrW = icon.intrinsicWidth
        val intrH = icon.intrinsicHeight
        val targetW: Int
        val targetH: Int
        if (intrW > 0 && intrH > 0) {
            val scale = minOf(
                safeMax.toFloat() / intrW.toFloat(),
                safeMax.toFloat() / intrH.toFloat()
            )
            targetW = (intrW * scale).toInt().coerceIn(1, safeMax)
            targetH = (intrH * scale).toInt().coerceIn(1, safeMax)
        } else {
            targetW = safeMax
            targetH = safeMax
        }
        return try {
            val prevBounds = icon.copyBounds()
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            icon.setBounds(0, 0, targetW, targetH)
            icon.draw(canvas)
            icon.bounds = prevBounds
            BitmapDrawable(context.resources, bmp)
        } catch (_: Throwable) {
            icon
        }
    }

    fun buildStreamIntent(
        streamUrl: String,
        forceNewTask: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        isVod: Boolean = false,
        streamTitle: String? = null,
        subtitleUrl: String? = null,
        stalkerContextJson: String? = null,
        forceLiveM3u8: Boolean = false,
        fallbackTsUrl: String? = null,
        channelOpenDeadlineElapsedMs: Long = 0L,
        matchChannelNumber: Int = 0,
        matchServersJson: String? = null,
        activeMatchServerKey: String? = null
    ): Intent? {
        val cleanUrl = streamUrl.replace("\r", "").replace("\n", "").trim().replace(" ", "%20")
        if (cleanUrl.isEmpty()) return null
        val isStalkerStream = !stalkerContextJson.isNullOrBlank()
        val effectiveForceHls = !isVod && (forceLiveM3u8 || (isStalkerStream && isFullHlsModeEnabled()))
        val effectiveUrl = applyLiveM3u8Preference(
            url = cleanUrl,
            isVod = isVod,
            forceM3u8 = effectiveForceHls,
            isStalker = isStalkerStream
        )
        val uri = try {
            Uri.parse(effectiveUrl)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme.isNullOrBlank()) return null

        val cleanFallbackTs = fallbackTsUrl?.trim()
            ?.takeIf { !isVod && it.isNotEmpty() && it != effectiveUrl }
            ?: if (!isVod && effectiveUrl != cleanUrl && !com.example.player.LiveHlsUrlResolver.isLocalProxyUrl(cleanUrl)) {
                cleanUrl
            } else {
                null
            }

        val cleanHeaders = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val cleanK = k.trim().filter { it.code in 33..126 && it != ':' }
            val cleanV = v.filter { it.code in 32..126 }.trim()
            if (cleanK.isNotEmpty() && cleanV.isNotEmpty()) {
                cleanHeaders[cleanK] = cleanV
            }
        }

        if (isBuiltInPlayerSelected()) {
            return Intent(context, com.example.player.PlayerActivity::class.java).apply {
                data = uri
                if (forceNewTask || context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                putExtra(com.example.player.PlayerActivity.EXTRA_IS_VOD, isVod)
                if (!isVod && channelOpenDeadlineElapsedMs > 0L) {
                    putExtra(
                        com.example.player.PlayerActivity.EXTRA_CHANNEL_OPEN_DEADLINE_ELAPSED_MS,
                        channelOpenDeadlineElapsedMs
                    )
                }
                if (!streamTitle.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, streamTitle)
                }
                if (!subtitleUrl.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_SUBTITLE_URL, subtitleUrl)
                }
                if (!stalkerContextJson.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_STALKER_CONTEXT, stalkerContextJson)
                }
                if (effectiveForceHls) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_FORCE_M3U8, true)
                }
                if (!cleanFallbackTs.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_FALLBACK_TS_URL, cleanFallbackTs)
                }
                if (!isVod && matchChannelNumber in 1..9 && !matchServersJson.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_MATCH_CHANNEL_NUMBER, matchChannelNumber)
                    putExtra(com.example.player.PlayerActivity.EXTRA_MATCH_SERVERS_JSON, matchServersJson)
                    if (!activeMatchServerKey.isNullOrBlank()) {
                        putExtra(com.example.player.PlayerActivity.EXTRA_ACTIVE_MATCH_SERVER_KEY, activeMatchServerKey)
                    }
                }
                for ((key, value) in cleanHeaders) {
                    putExtra("header_$key", value)
                }
            }
        }
        val prefPkg = getPreferredPlayerPackage()
        val prefAct = getPreferredPlayerActivity()
        val pm = context.packageManager

        val applyExternalHeaders: (Intent) -> Unit = { intent ->
            if (cleanHeaders.isNotEmpty()) {
                val headerPairs = cleanHeaders.entries.flatMap { listOf(it.key, it.value) }.toTypedArray()
                intent.putExtra("headers", headerPairs)
                cleanHeaders["User-Agent"]?.let { intent.putExtra("user_agent", it) }
            }
        }

        if (!prefPkg.isNullOrEmpty() && prefPkg != context.packageName) {
            val targetedIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/*")
                setPackage(prefPkg)
                if (!prefAct.isNullOrEmpty()) {
                    setClassName(prefPkg, prefAct)
                }
                if (forceNewTask) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                applyExternalHeaders(this)
            }
            if (targetedIntent.resolveActivity(pm) != null) {
                return targetedIntent
            }
        }

        val genericIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            if (forceNewTask) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            applyExternalHeaders(this)
        }
        val hasOtherExternalPlayer = pm.queryIntentActivities(
            genericIntent,
            PackageManager.MATCH_DEFAULT_ONLY
        ).any { info ->
            val pkg = info.activityInfo?.packageName
            !pkg.isNullOrEmpty() && pkg != context.packageName
        }
        return if (hasOtherExternalPlayer) {
            Intent.createChooser(genericIntent, "Play channel with").apply {
                putExtra(
                    Intent.EXTRA_EXCLUDE_COMPONENTS,
                    arrayOf(
                        android.content.ComponentName(context, com.example.player.PlayerActivity::class.java),
                        android.content.ComponentName(context, com.example.MainActivity::class.java)
                    )
                )
                if (forceNewTask && context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        } else {
            null
        }
    }

    fun launchStream(streamUrl: String): Boolean {
        val intent = buildStreamIntent(streamUrl) ?: return false
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
