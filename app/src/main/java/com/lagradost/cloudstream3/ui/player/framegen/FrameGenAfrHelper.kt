package com.lagradost.cloudstream3.ui.player.framegen

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Android Adaptive Screen Refresh Rate (AFR) controller mirroring SVP Player's
 * `SVPActivityBase.getDisplayModes()` / `setDisplayMode(modeId)` + `setSustainedPerformanceMode()`.
 *
 * Picks the exact or integer-multiple panel refresh mode matching the target FPS (e.g. 48 fps -> 48/96/144 Hz,
 * 60 fps -> 60/120 Hz, 90 fps -> 90 Hz) so the display hardware never suffers 3:2 pulldown judder.
 */
object FrameGenAfrHelper {
    private const val TAG = "FrameGenAfrHelper"

    @Suppress("DEPRECATION")
    fun applyForTargetFps(
        activity: Activity?,
        enabled: Boolean,
        targetFps: Int,
        activeFrameGen: Boolean,
    ): Int {
        activity ?: return 60
        val window = activity.window ?: return 60

        // Request sustained thermal clocks while GPU/Vulkan interpolation is running (API 24+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { window.setSustainedPerformanceMode(activeFrameGen && enabled) }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return FrameGenController.detectDisplayRefreshHz(activity)
        }

        val display: Display = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { activity.display }.getOrNull()
        } else null) ?: window.windowManager?.defaultDisplay ?: return 60

        val currentMode = display.mode
        val attrs = window.attributes

        if (!enabled || !activeFrameGen || targetFps <= 0) {
            if (attrs.preferredDisplayModeId != 0) {
                attrs.preferredDisplayModeId = 0
                runCatching { window.attributes = attrs }
                Log.i(TAG, "AFR restored default display mode")
            }
            return display.refreshRate.roundToInt().coerceIn(30, 240)
        }

        val sameResModes = display.supportedModes.filter {
            it.physicalWidth == currentMode.physicalWidth &&
                it.physicalHeight == currentMode.physicalHeight
        }.ifEmpty { display.supportedModes.toList() }

        val desired = targetFps.toFloat()

        // Priority 1: Exact integer multiple >= 60 Hz (e.g. 60->120 or 60, 48->144 or 96, 90->90, 120->120)
        // Preferring 2x multiple (like 120 Hz for 60 fps) prevents 1ms GPU jitter from dropping a full 16.7ms VSYNC!
        val doubleMult = sameResModes
            .firstOrNull { abs(it.refreshRate - desired * 2f) <= 1.2f && it.refreshRate <= 144.5f }

        // Priority 2: Exact match within 1.2 Hz (e.g. 48->48, 60->60, 90->90, 120->120, 144->144)
        val exact = sameResModes.minByOrNull { abs(it.refreshRate - desired) }
            ?.takeIf { abs(it.refreshRate - desired) <= 1.2f }

        // Priority 3: Any higher exact integer multiple (e.g. 48->144, 72->144)
        val integerMult = sameResModes
            .filter { it.refreshRate >= desired - 0.5f }
            .filter { m ->
                val ratio = m.refreshRate / desired
                abs(ratio - ratio.roundToInt()) < 0.03f
            }
            .minByOrNull { it.refreshRate }

        // Priority 4: Lowest refresh rate >= desired (avoids frame drops)
        val ceilMode = sameResModes.filter { it.refreshRate >= desired - 0.5f }.minByOrNull { it.refreshRate }

        val best = doubleMult ?: exact ?: integerMult ?: ceilMode ?: sameResModes.maxByOrNull { it.refreshRate } ?: currentMode

        if (attrs.preferredDisplayModeId != best.modeId) {
            attrs.preferredDisplayModeId = best.modeId
            runCatching { window.attributes = attrs }
            Log.i(
                TAG,
                "AFR switched display modeId=${best.modeId} (${best.physicalWidth}x${best.physicalHeight} @ ${"%.1f".format(best.refreshRate)} Hz) for target=${targetFps} fps"
            )
        }
        return best.refreshRate.roundToInt().coerceIn(30, 240)
    }

    fun restoreDefault(activity: Activity?) {
        applyForTargetFps(activity, enabled = false, targetFps = 0, activeFrameGen = false)
    }

    /**
     * Explicitly overrides Surface.setFrameRate() on the player's SurfaceView so Android / ColorOS
     * SurfaceFlinger votes for the post-FrameGen target FPS (e.g. 60/90/120 Hz) instead of dropping
     * the LTPO display down to the source video's 24/30 Hz!
     */
    fun applySurfaceFrameRate(root: View?, targetFps: Int, activeFrameGen: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || root == null) return
        val sv = findSurfaceView(root) ?: return
        val surface = sv.holder?.surface ?: return
        if (!surface.isValid) return
        val rate = if (activeFrameGen && targetFps > 0) targetFps.toFloat() else 0f
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    rate,
                    if (rate > 0f) Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE else Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
            } else {
                surface.setFrameRate(
                    rate,
                    if (rate > 0f) Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE else Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                )
            }
        }
    }

    private fun findSurfaceView(v: View): SurfaceView? {
        if (v is SurfaceView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findSurfaceView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
