package com.example.settings

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build

data class DeviceSpecs(
    val model: String,
    val manufacturer: String,
    val androidVersion: String,
    val apiLevel: Int,
    val abi: String,
    val totalRamMb: Long,
    val isLowRamDevice: Boolean,
    val isTv: Boolean
)

data class PlayerSettings(
    val amlogicFix: Boolean,
    val autoFrameRate: Boolean,
    val useSurfaceView: Boolean,
    val hardwareVideoDecoding: Boolean,
    val hardwareAudioDecoding: Boolean,
    val zeroRefreshEngine: Boolean,
    val testStreamUrl: String
)

class SettingsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("zero_player_prefs", Context.MODE_PRIVATE)

    companion object {
        const val KEY_AMLOGIC_FIX = "amlogic_fix"
        const val KEY_AUTO_FRAME_RATE = "auto_frame_rate"
        const val KEY_USE_SURFACE_VIEW = "use_surface_view"
        const val KEY_HW_VIDEO = "hardware_video_decoding"
        const val KEY_HW_AUDIO = "hardware_audio_decoding"
        const val KEY_ZERO_REFRESH = "zero_refresh_engine"
        const val KEY_TEST_STREAM_URL = "test_stream_url"

        const val DEFAULT_TEST_STREAM =
            "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"
    }

    fun getSettings(): PlayerSettings {
        return PlayerSettings(
            amlogicFix = prefs.getBoolean(KEY_AMLOGIC_FIX, true),
            autoFrameRate = prefs.getBoolean(KEY_AUTO_FRAME_RATE, true),
            useSurfaceView = prefs.getBoolean(KEY_USE_SURFACE_VIEW, true),
            hardwareVideoDecoding = prefs.getBoolean(KEY_HW_VIDEO, true),
            hardwareAudioDecoding = prefs.getBoolean(KEY_HW_AUDIO, true),
            zeroRefreshEngine = prefs.getBoolean(KEY_ZERO_REFRESH, true),
            testStreamUrl = prefs.getString(KEY_TEST_STREAM_URL, DEFAULT_TEST_STREAM)
                ?: DEFAULT_TEST_STREAM
        )
    }

    fun setAmlogicFix(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AMLOGIC_FIX, enabled).apply()
    }

    fun setAutoFrameRate(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_FRAME_RATE, enabled).apply()
    }

    fun setUseSurfaceView(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_SURFACE_VIEW, enabled).apply()
    }

    fun setHardwareVideoDecoding(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HW_VIDEO, enabled).apply()
    }

    fun setHardwareAudioDecoding(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HW_AUDIO, enabled).apply()
    }

    fun setZeroRefreshEngine(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ZERO_REFRESH, enabled).apply()
    }

    fun setTestStreamUrl(url: String) {
        prefs.edit().putString(KEY_TEST_STREAM_URL, url).apply()
    }

    fun getDeviceSpecs(context: Context): DeviceSpecs {
        return try {
            val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            actManager.getMemoryInfo(memInfo)

            val totalRamMb = memInfo.totalMem / (1024 * 1024)
            val isLowRam = actManager.isLowRamDevice || totalRamMb <= 1500

            val uiModeManager =
                context.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
            val isTv = uiModeManager?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
                    context.packageManager.hasSystemFeature("android.software.leanback")

            val supportedAbis = Build.SUPPORTED_ABIS?.joinToString(", ") ?: "armv7a"

            DeviceSpecs(
                model = "${Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }} ${Build.MODEL.orEmpty()}".trim(),
                manufacturer = Build.MANUFACTURER ?: "Generic",
                androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                apiLevel = Build.VERSION.SDK_INT,
                abi = supportedAbis.ifEmpty { Build.CPU_ABI ?: "armv7a" },
                totalRamMb = totalRamMb,
                isLowRamDevice = isLowRam,
                isTv = isTv
            )
        } catch (e: Exception) {
            DeviceSpecs(
                model = "Android Device",
                manufacturer = "Generic",
                androidVersion = "Android",
                apiLevel = Build.VERSION.SDK_INT,
                abi = "armv7a",
                totalRamMb = 1024,
                isLowRamDevice = true,
                isTv = false
            )
        }
    }
}
