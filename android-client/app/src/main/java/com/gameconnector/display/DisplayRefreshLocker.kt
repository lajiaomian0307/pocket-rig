package com.gameconnector.display

import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.Window
import kotlin.math.abs

object DisplayRefreshLocker {
    data class Mode(val id: Int, val width: Int, val height: Int, val hz: Float)

    fun choose(modes: List<Mode>, width: Int, height: Int, fps: Float): Mode? =
        modes.filter { it.hz.isFinite() && it.hz > 0 }.minWithOrNull(
            compareBy<Mode> {
                when {
                    abs(it.hz - fps) < 1 -> 0
                    it.hz > fps && abs(it.hz / fps - kotlin.math.round(it.hz / fps)) < 0.01 -> 1
                    else -> 2
                }
            }.thenBy { if (abs(it.hz - fps) < 1) 0f else abs(it.hz - fps) }
                .thenBy { if (it.width == width && it.height == height) 0 else 1 }
                .thenByDescending { it.width * it.height }
        )

    @JvmStatic fun request(window: Window, display: Display, fps: Float): Float {
        val active = display.mode
        val modes = display.supportedModes.map { Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val best = choose(modes, active.physicalWidth, active.physicalHeight, fps) ?: return active.refreshRate
        window.attributes = window.attributes.apply {
            preferredDisplayModeId = best.id
            preferredRefreshRate = best.hz
        }
        return best.hz
    }

    @JvmStatic fun onSurface(surface: Surface, fps: Float) {
        if (Build.VERSION.SDK_INT < 30 || !surface.isValid) return
        // A destroyed surface or a vendor refusing the hint must not abort streaming.
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS)
            } else surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
        } catch (_: IllegalStateException) {
        } catch (_: IllegalArgumentException) {
        }
    }
}
