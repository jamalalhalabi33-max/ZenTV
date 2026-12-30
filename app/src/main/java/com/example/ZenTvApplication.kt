package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Looper
import java.util.Locale
import com.example.data.image.TvImageLoader
import com.example.data.matches.BeinArabicEpgRepository
import com.example.data.matches.FootballLogosCcRepository
import com.example.data.matches.FootballTeamLogoResolver

class ZenTvApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Locale.setDefault(Locale.Category.FORMAT, Locale.US)
        } else {
            Locale.setDefault(Locale.US)
        }
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                com.example.diagnostics.ZenLogRecorder.error(
                    category = com.example.diagnostics.ZenLogRecorder.LogCategory.SYSTEM,
                    source = "UncaughtException/${thread.name}",
                    message = throwable.message ?: throwable.javaClass.simpleName,
                    throwable = throwable
                )
            }
            if (thread !== Looper.getMainLooper().thread) {
                // Silently ignore background thread exceptions (e.g., SocketException: Broken pipe / Connection reset)
                return@setDefaultUncaughtExceptionHandler
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
        FootballTeamLogoResolver.init(this)
        BeinArabicEpgRepository.init(this)
        FootballLogosCcRepository.init(this)
        Thread {
            runCatching { TvImageLoader.get(applicationContext).purgeMatchTeamLogosIfDue() }
            runCatching { com.example.player.StalkerHlsProxyManager.ensureInitialized(applicationContext) }
        }.apply {
            name = "ZenHlsProxyInit"
            isDaemon = true
            start()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        TvImageLoader.get(this).trimMemory(level)
        if (com.example.player.StalkerHlsProxyManager.isNativeEngineInitialized()) {
            com.stalkerhek.tv.engine.RustEngineBridge.safeTrimMemory(level)
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            SQLiteDatabase.releaseMemory()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        TvImageLoader.get(this).trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        if (com.example.player.StalkerHlsProxyManager.isNativeEngineInitialized()) {
            com.stalkerhek.tv.engine.RustEngineBridge.safeTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        }
        SQLiteDatabase.releaseMemory()
    }

    companion object {
        @Volatile
        var hasShownSplashScreen: Boolean = false

        @Volatile
        var hasActiveSession: Boolean = false
    }
}
