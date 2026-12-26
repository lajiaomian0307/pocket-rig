package com.gameconnector.display

import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class StreamViewScope(val label: String) {
    GAME_ONLY("仅看游戏画面"), FULL_SCREEN("完整电脑画面");

    fun save(prefs: SharedPreferences) { prefs.edit().putString("viewScope", name).apply() }
    companion object {
        @JvmStatic fun read(prefs: SharedPreferences) =
            if (prefs.getString("viewScope", null) == FULL_SCREEN.name) FULL_SCREEN else GAME_ONLY
    }
}

data class WindowRect(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val clientWidth: Int, val clientHeight: Int, val monitorWidth: Int, val monitorHeight: Int,
    val fullscreen: Boolean,
) {
    init {
        require(left in 0f..1f && top in 0f..1f && right <= 1f && bottom <= 1f && right > left && bottom > top)
        require(clientWidth >= 320 && clientHeight >= 200 && monitorWidth > 0 && monitorHeight > 0)
    }

    val coversMonitor get() = fullscreen || (left <= .01f && top <= .01f && right >= .99f && bottom >= .99f)

    fun similar(other: WindowRect?) = other != null && coversMonitor == other.coversMonitor &&
        abs(left - other.left) < .005f && abs(top - other.top) < .005f &&
        abs(right - other.right) < .005f && abs(bottom - other.bottom) < .005f &&
        (right - left >= .08f && bottom - top >= .08f) ==
            (other.right - other.left >= .08f && other.bottom - other.top >= .08f)
}

data class Clip(val left: Int, val top: Int, val right: Int, val bottom: Int)

class GameViewportController(
    scope: StreamViewScope, aspectMode: DisplayAspectMode,
    private val sw: Int, private val sh: Int, vw: Int, vh: Int,
    private val rect: WindowRect?,
) {
    val clipBounds: Clip?
    val scaleX: Float
    val scaleY: Float
    val tx: Float
    val ty: Float
    val cropped get() = clipBounds != null

    init {
        if (scope == StreamViewScope.FULL_SCREEN || rect == null || rect.coversMonitor ||
            minOf(sw, sh, vw, vh) <= 0 || rect.right - rect.left < .08f || rect.bottom - rect.top < .08f) {
            clipBounds = null
            scaleX = 1f
            scaleY = 1f
            tx = 0f
            ty = 0f
        } else {
            val width = (rect.right - rect.left) * sw
            val height = (rect.bottom - rect.top) * sh
            val fit = min(vw / width, vh / height)
            val stretch = aspectMode == DisplayAspectMode.FULL_STRETCH
            scaleX = if (stretch) vw / width else fit
            scaleY = if (stretch) vh / height else fit
            tx = (vw - width * scaleX) / 2 - rect.left * sw * scaleX
            ty = (vh - height * scaleY) / 2 - rect.top * sh * scaleY
            clipBounds = Clip((rect.left * sw).roundToInt(), (rect.top * sh).roundToInt(),
                (rect.right * sw).roundToInt(), (rect.bottom * sh).roundToInt())
        }
    }

    fun mapScreenTouchToStreamNormalized(px: Float, py: Float): Pair<Float, Float>? {
        val x = (px - tx) / scaleX / sw
        val y = (py - ty) / scaleY / sh
        if (x !in 0f..1f || y !in 0f..1f) return null
        if (cropped && rect != null && (x !in rect.left..rect.right || y !in rect.top..rect.bottom)) return null
        return x to y
    }
}
