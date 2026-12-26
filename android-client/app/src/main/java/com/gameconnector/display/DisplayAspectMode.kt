package com.gameconnector.display

import android.content.Context
import com.limelight.preferences.PreferenceConfiguration.ScaleMode

data class ResolvedStreamSpec(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateMbps: Int,
    val hdr: Boolean,
    val scaleMode: ScaleMode,
)

enum class DisplayAspectMode(
    val id: String,
    val title: String,
    val shortTitle: String,
    val subtitle: String,
    val scaleMode: ScaleMode,
) {
    RATIO_16_9(
        id = "ratio_16_9",
        title = "16:9 原比例",
        shortTitle = "16:9 适配",
        subtitle = "零畸变原画 · 两侧黑边留作操控区",
        scaleMode = ScaleMode.FIT,
    ),
    FULL_STRETCH(
        id = "full_stretch",
        title = "全屏拉伸铺满",
        shortTitle = "全屏拉伸",
        subtitle = "无黑边不裁切 · Longshot 推荐",
        scaleMode = ScaleMode.STRETCH,
    ),
    NATIVE_WIDE(
        id = "native_wide",
        title = "原生宽屏 2.178:1",
        shortTitle = "原生宽屏",
        subtitle = "满屏点对点 · 超宽屏 3A 推荐",
        scaleMode = ScaleMode.FIT,
    );

    fun resolve(preset: QualityPreset): ResolvedStreamSpec {
        val streamWidth = when (this) {
            RATIO_16_9, FULL_STRETCH -> standard16By9Width(preset.height)
            NATIVE_WIDE -> preset.width
        }
        return ResolvedStreamSpec(
            width = streamWidth,
            height = preset.height,
            fps = preset.fps,
            bitrateMbps = preset.bitrateMbps,
            hdr = preset.hdr,
            scaleMode = scaleMode,
        )
    }

    fun describeFor(preset: QualityPreset): String {
        val spec = resolve(preset)
        return when (this) {
            RATIO_16_9 -> "虚拟屏输出 ${spec.width} × ${spec.height} · 严格 16:9 零畸变，两侧可放置虚拟按键"
            FULL_STRETCH -> "虚拟屏输出 ${spec.width} × ${spec.height} · 铺满全屏彻底消除黑边且不裁切血条 UI（Longshot 推荐）"
            NATIVE_WIDE -> "虚拟屏输出 ${spec.width} × ${spec.height} · 2.178:1 原生超宽视野（支持超宽屏的 PC 3A 游戏推荐）"
        }
    }

    companion object {
        private const val PREFS_NAME = "gc.quality"
        private const val KEY_ASPECT = "aspect_mode"

        val DEFAULT = FULL_STRETCH

        fun standard16By9Width(height: Int): Int {
            return when (height) {
                1080 -> 1920
                1440 -> 2560
                900 -> 1600
                else -> (((height * 16 + 4) / 9) and 1.inv()).coerceIn(640, 3840)
            }
        }

        fun fromId(id: String?): DisplayAspectMode =
            entries.firstOrNull { it.id == id } ?: DEFAULT

        fun read(context: Context): DisplayAspectMode =
            fromId(context.getSharedPreferences(PREFS_NAME, 0).getString(KEY_ASPECT, null))

        fun save(context: Context, mode: DisplayAspectMode) {
            context.getSharedPreferences(PREFS_NAME, 0).edit().putString(KEY_ASPECT, mode.id).apply()
        }
    }
}
