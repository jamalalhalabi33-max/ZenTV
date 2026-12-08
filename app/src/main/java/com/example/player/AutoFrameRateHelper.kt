package com.example.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Surface
import kotlin.math.abs

class AutoFrameRateHelper(private val activity: Activity) {
    private val tag = "AutoFrameRateHelper"
    private var originalModeId: Int = 0
    private var lastAppliedFps: Float = -1f
    private var lastAppliedModeId: Int = -1

    init {
        originalModeId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activity.window.attributes.preferredDisplayModeId
        } else {
            0
        }
    }

    fun applyFrameRate(frameRate: Float, surface: Surface? = null) {
        if (frameRate < 23.5f || frameRate > 125f) return

        val hasValidSurface = surface != null && surface.isValid
        if (lastAppliedFps > 0f && abs(frameRate - lastAppliedFps) < 0.1f &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !hasValidSurface)
        ) {
            return
        }

        Log.d(tag, "Applying Auto Frame Rate for video fps: $frameRate (surfaceValid=$hasValidSurface)")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasValidSurface) {
                try {
                    val compatibility = Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        surface!!.setFrameRate(
                            frameRate,
                            compatibility,
                            Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                        )
                    } else {
                        surface!!.setFrameRate(frameRate, compatibility)
                    }
                    lastAppliedFps = frameRate
                } catch (e: Exception) {
                    Log.w(tag, "Failed to set surface frame rate: ${e.message}")
                }
            }
            return
        }

        lastAppliedFps = frameRate

        // Legacy Display Mode switching (for Android 6..10 TV boxes prior to Surface.setFrameRate)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                @Suppress("DEPRECATION")
                val display = activity.windowManager.defaultDisplay ?: return

                val currentMode = display.mode
                val supportedModes = display.supportedModes
                if (supportedModes.size <= 1) return

                val targetRefreshRates = when {
                    isClose(frameRate, 24f) || isClose(frameRate, 23.976f) -> listOf(48f, 120f, 60f)
                    isClose(frameRate, 25f) || isClose(frameRate, 50f) -> listOf(50f, 100f)
                    isClose(frameRate, 30f) || isClose(frameRate, 29.97f) || isClose(frameRate, 60f) || isClose(frameRate, 59.94f) -> listOf(60f, 59.94f, 120f)
                    else -> listOf(frameRate * 2f, frameRate).filter { it >= 48f }
                }

                var bestMatch: Display.Mode? = null
                var minDiff = Float.MAX_VALUE

                for (targetRate in targetRefreshRates) {
                    for (mode in supportedModes) {
                        if (mode.physicalWidth == currentMode.physicalWidth &&
                            mode.physicalHeight == currentMode.physicalHeight
                        ) {
                            val diff = abs(mode.refreshRate - targetRate)
                            if (diff < 0.2f && diff < minDiff) {
                                minDiff = diff
                                bestMatch = mode
                            }
                        }
                    }
                    if (bestMatch != null) break
                }

                if (bestMatch != null &&
                    bestMatch.modeId != currentMode.modeId &&
                    bestMatch.modeId != lastAppliedModeId
                ) {
                    lastAppliedModeId = bestMatch.modeId
                    Log.d(tag, "Switching display mode to ${bestMatch.modeId} (${bestMatch.refreshRate}Hz)")
                    val params = activity.window.attributes
                    params.preferredDisplayModeId = bestMatch.modeId
                    activity.window.attributes = params
                }
            } catch (e: Exception) {
                Log.w(tag, "Error applying display mode: ${e.message}")
            }
        }
    }

    fun restore() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && lastAppliedModeId != -1) {
            try {
                val params = activity.window.attributes
                if (params.preferredDisplayModeId != originalModeId) {
                    params.preferredDisplayModeId = originalModeId
                    activity.window.attributes = params
                }
            } catch (e: Exception) {
                Log.w(tag, "Error restoring display mode: ${e.message}")
            }
        }
    }

    private fun isClose(a: Float, b: Float): Boolean {
        return abs(a - b) < 0.25f
    }
}
