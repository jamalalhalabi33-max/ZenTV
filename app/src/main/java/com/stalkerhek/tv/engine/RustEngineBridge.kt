package com.stalkerhek.tv.engine

import android.util.Log

/**
 * JNI bridge matching `zetamins/Stalkerhek-rewrite-android` native `libstalkerhek_engine.so`,
 * extended with ZenTV per-channel continuous live HLS proxy entrypoints.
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

    init {
        try {
            System.loadLibrary("stalkerhek_engine")
            isNativeLoaded = true
        } catch (t: Throwable) {
            isNativeLoaded = false
            nativeLoadError = t.message ?: t.javaClass.simpleName
            Log.i(TAG, "Native libstalkerhek_engine not loaded (${nativeLoadError}); using Kotlin HLS proxy fallback")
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

    fun safeInit(dataDir: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeInit(dataDir)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeInit failed: ${t.message}")
            null
        }
    }

    fun safeEnsureLiveProxyServer(): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeEnsureLiveProxyServer()
        } catch (t: Throwable) {
            Log.w(TAG, "nativeEnsureLiveProxyServer failed: ${t.message}")
            null
        }
    }

    fun safeRegisterLiveStream(configJson: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeRegisterLiveStream(configJson)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeRegisterLiveStream failed: ${t.message}")
            null
        }
    }

    fun safeUpdateLiveStream(sessionId: String, targetJson: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeUpdateLiveStream(sessionId, targetJson)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeUpdateLiveStream failed: ${t.message}")
            null
        }
    }

    fun safeStopLiveStream(sessionId: String): String? {
        if (!isNativeLoaded) return null
        return try {
            nativeStopLiveStream(sessionId)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeStopLiveStream failed: ${t.message}")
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
}
