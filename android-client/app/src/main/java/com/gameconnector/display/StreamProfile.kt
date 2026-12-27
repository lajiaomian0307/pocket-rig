package com.gameconnector.display

import android.content.Intent
import com.limelight.preferences.PreferenceConfiguration

object StreamProfile {
    private const val KEY = "com.gameconnector.quality"
    private const val KEY_SCALE = "com.gameconnector.scale_mode"
    private const val KEY_ASPECT = "com.gameconnector.aspect_mode"

    fun attach(intent: Intent, preset: QualityPreset) {
        intent.putExtra(KEY, intArrayOf(preset.width, preset.height, preset.fps, preset.bitrateMbps,
            if (preset.hdr) 1 else 0))
    }

    fun attach(intent: Intent, preset: QualityPreset, aspect: DisplayAspectMode) =
        attach(intent, aspect.resolve(preset), aspect)

    fun attach(intent: Intent, spec: ResolvedStreamSpec, aspect: DisplayAspectMode) {
        intent.putExtra(KEY, intArrayOf(spec.width, spec.height, spec.fps, spec.bitrateMbps,
            if (spec.hdr) 1 else 0))
        intent.putExtra(KEY_SCALE, spec.scaleMode.name)
        intent.putExtra(KEY_ASPECT, aspect.id)
    }

    /** Session-scoped overrides. Preserve the original Artemis preference profiles. */
    @JvmStatic fun apply(intent: Intent, config: PreferenceConfiguration): Boolean {
        val q = intent.getIntArrayExtra(KEY) ?: return false
        if (q.size != 5 || q[0] !in 640..3840 || q[1] !in 360..2160 || q[2] !in 30..240 ||
            q[3] !in 5..150) return false
        config.touchscreenTrackpad = false
        config.enableMultiTouchScreen = false
        config.width = q[0]
        config.height = q[1]
        config.fps = q[2].toFloat()
        config.bitrate = q[3] * 1000
        config.meteredBitrate = config.bitrate
        config.enableHdr = q[4] == 1
        intent.getStringExtra(KEY_SCALE)?.let { raw ->
            runCatching { PreferenceConfiguration.ScaleMode.valueOf(raw) }.getOrNull()?.let {
                config.videoScaleMode = it
            }
        }
        config.videoFormat = PreferenceConfiguration.FormatOption.FORCE_HEVC
        config.framePacing = PreferenceConfiguration.FRAME_PACING_MIN_LATENCY
        config.framePacingWarpFactor = 0
        config.renderMode = 0
        config.autoOrientation = false
        config.resolutionScaleFactor = 100
        config.fullScreen = true
        config.enforceDisplayMode = true
        config.enablePerfOverlay = false
        return true
    }
}
