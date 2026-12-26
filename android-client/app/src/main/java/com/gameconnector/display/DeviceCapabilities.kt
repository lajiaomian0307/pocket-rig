package com.gameconnector.display

import android.content.Context
import android.view.WindowManager
import kotlin.math.roundToInt

data class DeviceCapabilities(val nativeWidth: Int, val nativeHeight: Int,
                              val supportedRefreshRates: List<Int>, val hdr: Boolean = false) {
    val maxShortSide = nativeHeight
    val heights = listOf(900, 1080, maxShortSide).filter { it <= maxShortSide }.distinct()

    companion object {
        @Suppress("DEPRECATION")
        fun detect(context: Context): DeviceCapabilities {
            val display = context.getSystemService(WindowManager::class.java).defaultDisplay
            val modes = display.supportedModes
            val native = modes.maxByOrNull { it.physicalWidth * it.physicalHeight } ?: display.mode
            return DeviceCapabilities(maxOf(native.physicalWidth, native.physicalHeight),
                minOf(native.physicalWidth, native.physicalHeight),
                rates(modes.map { it.refreshRate }), display.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true)
        }

        fun rates(values: List<Float>) = values.filter { it.isFinite() }.map { it.roundToInt() }
            .filter { it in 30..165 }.distinct().sorted().ifEmpty { listOf(60) }
    }
}

data class StreamPerformanceConfig(val autoMax: Boolean = true, val height: Int = 1080,
                                   val fps: Int = 60, val aspect: DisplayAspectMode = DisplayAspectMode.DEFAULT) {
    fun resolve(device: DeviceCapabilities): QualityPreset {
        val rate = if (autoMax || fps !in device.supportedRefreshRates) device.supportedRefreshRates.last() else fps
        val h = (if (autoMax) minOf(1080, device.maxShortSide)
            else height.takeIf { it in device.heights } ?: device.maxShortSide).coerceAtMost(2160) and -2
        val w = ((h.toDouble() * device.nativeWidth / device.nativeHeight).roundToInt() and -2).coerceIn(640, 3840)
        val bitrate = (55 * (h / 1080.0) * (h / 1080.0) * (0.35 + 0.65 * rate / 144)).roundToInt().coerceIn(15, 150)
        return QualityPreset("local", if (autoMax) "自动满血" else "自定义", w, h, rate, bitrate,
            device.hdr && h >= 1440)
    }

    fun save(context: Context) {
        context.getSharedPreferences("gc.quality", 0).edit().putBoolean("autoMax", autoMax)
            .putInt("height", height).putInt("fps", fps).putString("aspect_mode", aspect.id).apply()
    }

    companion object {
        fun read(context: Context): StreamPerformanceConfig {
            val prefs = context.getSharedPreferences("gc.quality", 0)
            return StreamPerformanceConfig(prefs.getBoolean("autoMax", true), prefs.getInt("height", 1080),
                prefs.getInt("fps", 60), DisplayAspectMode.read(context))
        }
    }
}
