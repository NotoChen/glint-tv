package com.glint.tv.core.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import kotlin.math.abs
import kotlin.math.round

/**
 * Cinema Auto Frame Rate (AFR) matcher inspired by jellyfin-androidtv & SmartTube.
 * Matches TV refresh rate to integer multiples of the video's native frame rate (e.g. 23.976/24fps -> 24/48/120Hz,
 * 25fps -> 50Hz, 29.97/30fps -> 60Hz) to eliminate 3:2 pulldown judder on panning shots.
 */
object FrameRateMatcher {

    private const val TAG = "FrameRateMatcher"

    data class DisplayModeCandidate(
        val modeId: Int,
        val width: Int,
        val height: Int,
        val refreshRate: Float
    )

    /**
     * Selects the best Display.Mode at the current physical resolution whose refresh rate is closest to
     * an integer multiple (1x, 2x, 3x, 4x, 5x) of `videoFps`. Returns `null` if no better mode exists.
     */
    fun chooseBestModeId(
        videoFps: Float,
        currentWidth: Int,
        currentHeight: Int,
        currentRefreshRate: Float,
        supportedModes: List<DisplayModeCandidate>
    ): Int? {
        if (videoFps !in 15f..120f || supportedModes.size <= 1) return null
        val sameRes = supportedModes.filter { it.width == currentWidth && it.height == currentHeight }
        if (sameRes.size <= 1) return null

        fun judderError(rate: Float): Float {
            if (rate <= 0f) return Float.MAX_VALUE
            val mult = round(rate / videoFps).coerceAtLeast(1f)
            return abs(rate - videoFps * mult) / mult
        }

        val currentErr = judderError(currentRefreshRate)
        val best = sameRes.minWithOrNull(
            compareBy<DisplayModeCandidate> { judderError(it.refreshRate) }
                .thenBy { abs(it.refreshRate - videoFps) }
        ) ?: return null

        val bestErr = judderError(best.refreshRate)
        // Only switch when the candidate meaningfully reduces judder (e.g. 60Hz -> 24Hz/48Hz/50Hz/120Hz)
        return if (bestErr < 0.15f && bestErr + 0.05f < currentErr) best.modeId else null
    }

    fun applyToWindow(activity: Activity, videoFps: Float, enabled: Boolean): Float? {
        if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val display: Display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay
            } ?: return null
            val active = display.mode
            val candidates = display.supportedModes.map {
                DisplayModeCandidate(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate)
            }
            val bestId = chooseBestModeId(
                videoFps = videoFps,
                currentWidth = active.physicalWidth,
                currentHeight = active.physicalHeight,
                currentRefreshRate = active.refreshRate,
                supportedModes = candidates
            ) ?: return null
            if (bestId != active.modeId) {
                val lp = activity.window.attributes
                lp.preferredDisplayModeId = bestId
                activity.window.attributes = lp
                val chosenRate = candidates.firstOrNull { it.modeId == bestId }?.refreshRate
                Log.i(TAG, "AFR switched display mode for ${videoFps}fps -> ${chosenRate}Hz (modeId=$bestId)")
                chosenRate
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AFR mode switch skipped: ${t.message}")
            null
        }
    }

    fun resetWindow(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            val lp = activity.window.attributes
            if (lp.preferredDisplayModeId != 0) {
                lp.preferredDisplayModeId = 0
                activity.window.attributes = lp
            }
        }
    }
}
