package com.gameconnector.display

import android.content.Intent
import com.limelight.preferences.PreferenceConfiguration

object StreamProfile {
    private const val KEY = "com.gameconnector.quality"

    fun attach(intent: Intent, preset: QualityPreset) {
        intent.putExtra(KEY, intArrayOf(preset.width, preset.height, preset.fps, preset.bitrateMbps,
            if (preset.hdr) 1 else 0))
    }

    /** Session-scoped overrides. Preserve the original Artemis preference profiles. */
    @JvmStatic fun apply(intent: Intent, config: PreferenceConfiguration): Boolean {
        val q = intent.getIntArrayExtra(KEY) ?: return false
        if (q.size != 5 || q[0] !in 640..3840 || q[1] !in 360..2160 || q[2] !in 30..165 ||
            q[3] !in 5..150) return false
        config.width = q[0]
        config.height = q[1]
        config.fps = q[2].toFloat()
        config.bitrate = q[3] * 1000
        config.meteredBitrate = config.bitrate
        config.enableHdr = q[4] == 1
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
