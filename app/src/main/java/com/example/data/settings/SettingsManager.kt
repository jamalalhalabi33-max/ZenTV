package com.example.data.settings

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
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
    DEFAULT,
    BEIN_SPORTS_AR;

    fun getDisplayName(context: Context): String = when (this) {
        DEFAULT -> context.getString(R.string.match_source_default_name)
        BEIN_SPORTS_AR -> context.getString(R.string.match_source_bein_name)
    }

    companion object {
        fun fromStored(value: String?): MatchSourceMode {
            return entries.firstOrNull { it.name == value } ?: DEFAULT
        }
    }
}

enum class BaseMatchSource {
    DEFAULT,
    KOORA,
    KOORA_TV;

    fun getDisplayName(context: Context): String = when (this) {
        DEFAULT -> context.getString(R.string.match_source_default_name)
        KOORA -> context.getString(R.string.match_source_koora_name)
        KOORA_TV -> context.getString(R.string.match_source_kooratv_name)
    }

    companion object {
        fun fromStored(value: String?): BaseMatchSource {
            if (value.equals("KOORA_PLUS", ignoreCase = true)) return KOORA_TV
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: DEFAULT
        }
    }
}

class SettingsManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("zentv_settings", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_PLAYER_PACKAGE = "preferred_player_package"
        private const val KEY_PLAYER_ACTIVITY = "preferred_player_activity"
        private const val KEY_PLAYER_LABEL = "preferred_player_label"
        private const val KEY_LIVE_M3U8_ENABLED = "live_tv_use_m3u8"
        private const val KEY_HLS_PROXY_ENABLED = "live_tv_hls_proxy_enabled"
        private const val KEY_FAST_RECOVERY_MODE = "live_tv_fast_recovery_mode"
        private const val KEY_STARTER_TAB = "starter_app_tab"
        private const val KEY_MATCH_SOURCE_MODE = "matches_source_mode"
        private const val KEY_BASE_MATCH_SOURCE = "base_match_source"
        private const val KEY_USE_KOORA_DEFAULT_SOURCE = "matches_use_koora_default_source"
        private const val KEY_SMOOTH_ANIMATIONS_ENABLED = "ui_smooth_animations_enabled"
        private const val KEY_BEIN_FAV_CAT_ID = "bein_fav_category_id"
        private const val KEY_BEIN_FAV_CAT_NAME = "bein_fav_category_name"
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
    fun isLiveM3u8Enabled(): Boolean = prefs.getBoolean(KEY_LIVE_M3U8_ENABLED, true)

    fun isHlsProxyEnabled(): Boolean = prefs.getBoolean(KEY_HLS_PROXY_ENABLED, true)

    fun setHlsProxyEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HLS_PROXY_ENABLED, enabled).apply()
    }

    fun isFastRecoveryModeEnabled(): Boolean = prefs.getBoolean(KEY_FAST_RECOVERY_MODE, false)

    fun setFastRecoveryModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FAST_RECOVERY_MODE, enabled).apply()
    }

    fun getStarterTab(): StarterTab =
        StarterTab.fromStored(prefs.getString(KEY_STARTER_TAB, null))

    fun setStarterTab(tab: StarterTab) {
        prefs.edit().putString(KEY_STARTER_TAB, tab.name).apply()
    }

    fun getMatchSourceMode(): MatchSourceMode =
        MatchSourceMode.fromStored(prefs.getString(KEY_MATCH_SOURCE_MODE, null))

    fun setMatchSourceMode(mode: MatchSourceMode) {
        prefs.edit().putString(KEY_MATCH_SOURCE_MODE, mode.name).apply()
    }

    fun getBaseMatchSource(): BaseMatchSource {
        val stored = prefs.getString(KEY_BASE_MATCH_SOURCE, null)
        if (!stored.isNullOrBlank()) {
            return BaseMatchSource.fromStored(stored)
        }
        return if (prefs.getBoolean(KEY_USE_KOORA_DEFAULT_SOURCE, false)) {
            BaseMatchSource.KOORA
        } else {
            BaseMatchSource.DEFAULT
        }
    }

    fun setBaseMatchSource(source: BaseMatchSource) {
        prefs.edit()
            .putString(KEY_BASE_MATCH_SOURCE, source.name)
            .putBoolean(KEY_USE_KOORA_DEFAULT_SOURCE, source == BaseMatchSource.KOORA)
            .apply()
    }

    fun isUseKooraDefaultSource(): Boolean = getBaseMatchSource() == BaseMatchSource.KOORA

    fun setUseKooraDefaultSource(enabled: Boolean) {
        setBaseMatchSource(if (enabled) BaseMatchSource.KOORA else BaseMatchSource.DEFAULT)
    }

    fun isUseKooraTvDefaultSource(): Boolean = getBaseMatchSource() == BaseMatchSource.KOORA_TV

    fun setUseKooraTvDefaultSource(enabled: Boolean) {
        setBaseMatchSource(if (enabled) BaseMatchSource.KOORA_TV else BaseMatchSource.DEFAULT)
    }

    fun isSmoothAnimationsEnabled(): Boolean = prefs.getBoolean(KEY_SMOOTH_ANIMATIONS_ENABLED, true)

    fun setSmoothAnimationsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMOOTH_ANIMATIONS_ENABLED, enabled).apply()
        com.example.ui.util.ZenMotion.setEnabled(enabled)
    }

    fun getBeinFavoriteCategoryId(): String =
        prefs.getString(KEY_BEIN_FAV_CAT_ID, "")?.trim().orEmpty()

    fun getBeinFavoriteCategoryName(): String =
        prefs.getString(KEY_BEIN_FAV_CAT_NAME, "")?.trim().orEmpty()

    fun setBeinFavoriteCategory(categoryId: String, categoryName: String) {
        prefs.edit()
            .putString(KEY_BEIN_FAV_CAT_ID, categoryId.trim())
            .putString(KEY_BEIN_FAV_CAT_NAME, categoryName.trim())
            .apply()
    }

    fun clearBeinFavoriteCategory() {
        prefs.edit()
            .remove(KEY_BEIN_FAV_CAT_ID)
            .remove(KEY_BEIN_FAV_CAT_NAME)
            .apply()
    }

    fun setLiveM3u8Enabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LIVE_M3U8_ENABLED, enabled).apply()
    }

    fun applyLiveM3u8Preference(url: String, isVod: Boolean, forceM3u8: Boolean = false): String {
        if (isVod || (!forceM3u8 && !isLiveM3u8Enabled())) return url
        val parsed = runCatching { Uri.parse(url) }.getOrNull()
        if (com.example.player.StalkerHlsProxyManager.isLocalProxyUri(parsed)) return url
        var updated = EXT_TS_REGEX.replace(url) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}=m3u8"
        }
        updated = NUMERIC_TS_PATH_REGEX.replace(updated) { match ->
            "${match.groupValues[1]}.m3u8${match.groupValues[2]}"
        }
        return updated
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

    fun getInstalledVideoPlayers(): List<VideoPlayerApp> {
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

        // 2. Query Intent for video/*
        val videoIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("http://example.com/video.mp4"), "video/*")
        }
        val resolveInfos = pm.queryIntentActivities(videoIntent, PackageManager.MATCH_DEFAULT_ONLY)
        for (info in resolveInfos) {
            val pkg = info.activityInfo.packageName
            if (pkg != context.packageName && !playersMap.containsKey(pkg)) {
                val label = info.loadLabel(pm).toString()
                val icon = info.loadIcon(pm)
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
            if (pkg != context.packageName && !playersMap.containsKey(pkg)) {
                val label = info.loadLabel(pm).toString()
                val icon = info.loadIcon(pm)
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
            if (!playersMap.containsKey(pkg)) {
                try {
                    val appInfo = pm.getApplicationInfo(pkg, 0)
                    val label = pm.getApplicationLabel(appInfo).toString()
                    val icon = pm.getApplicationIcon(appInfo)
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
        return result
    }

    fun buildStreamIntent(
        streamUrl: String,
        forceNewTask: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        isVod: Boolean = false,
        streamTitle: String? = null,
        subtitleUrl: String? = null,
        stalkerContextJson: String? = null,
        forceLiveM3u8: Boolean = false
    ): Intent? {
        val cleanUrl = streamUrl.replace("\r", "").replace("\n", "").trim().replace(" ", "%20")
        if (cleanUrl.isEmpty()) return null
        val effectiveUrl = applyLiveM3u8Preference(cleanUrl, isVod, forceM3u8 = forceLiveM3u8)
        val uri = try {
            Uri.parse(effectiveUrl)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme.isNullOrBlank()) return null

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
                if (!streamTitle.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_TITLE, streamTitle)
                }
                if (!subtitleUrl.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_SUBTITLE_URL, subtitleUrl)
                }
                if (!stalkerContextJson.isNullOrBlank()) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_STALKER_CONTEXT, stalkerContextJson)
                }
                if (forceLiveM3u8) {
                    putExtra(com.example.player.PlayerActivity.EXTRA_FORCE_M3U8, true)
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

        if (!prefPkg.isNullOrEmpty()) {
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
        return if (genericIntent.resolveActivity(pm) != null) {
            Intent.createChooser(genericIntent, "Play channel with").apply {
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
