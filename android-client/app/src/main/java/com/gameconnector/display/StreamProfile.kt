package com.gameconnector.display

import android.content.Intent
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.P2pLinkMode
import com.limelight.Game
import com.limelight.nvstream.StreamConfiguration
import com.limelight.preferences.PreferenceConfiguration

object StreamProfile {
    private const val KEY = "com.gameconnector.quality"
    private const val KEY_SCALE = "com.gameconnector.scale_mode"
    private const val KEY_ASPECT = "com.gameconnector.aspect_mode"
    private const val KEY_P2P = "gc.p2p"
    private const val KEY_ENDPOINT_KIND = "gc.endpointKind"
    private const val KEY_P2P_MODE = "gc.p2pMode"
    internal const val LAN_PACKET_SIZE = 1392
    internal const val REMOTE_PACKET_SIZE = 1024
    internal const val WAN_BITRATE_MBPS = 35
    internal const val WAN_AUTO_GOOD_BITRATE_MBPS = 22
    internal const val WAN_AUTO_STANDARD_BITRATE_MBPS = 18
    internal const val WAN_AUTO_LIMITED_BITRATE_MBPS = 12
    internal const val WAN_AUTO_GOOD_MAX_HEIGHT = 1080
    internal const val WAN_AUTO_GOOD_MAX_FPS = 90
    internal const val WAN_AUTO_STANDARD_MAX_FPS = 60
    internal const val RELAY_BITRATE_MBPS = 15
    internal const val RELAY_MANUAL_MAX_BITRATE_MBPS = 18
    internal const val RELAY_MAX_HEIGHT = 1080
    internal const val RELAY_MAX_FPS = 60
    internal const val MIN_BITRATE_MBPS = 10

    internal fun attachEndpoint(intent: Intent, endpoint: HostEndpoint, httpsPort: Int,
                                p2pMode: P2pLinkMode = P2pLinkMode.UNKNOWN) {
        val p2p = endpoint.kind == EndpointKind.P2P
        intent.putExtra(Game.EXTRA_HOST, endpoint.address)
        intent.putExtra(Game.EXTRA_PORT, endpoint.apolloPort)
        intent.putExtra(Game.EXTRA_HTTPS_PORT, if (p2p) 47984 else httpsPort)
        intent.putExtra(KEY_P2P, p2p)
        intent.putExtra(KEY_ENDPOINT_KIND, endpoint.kind.name)
        intent.putExtra(KEY_P2P_MODE, p2pMode.name)
    }

    internal fun usesP2p(intent: Intent) = intent.getBooleanExtra(KEY_P2P, false)

    // EasyTier forwards through loopback even on external Wi-Fi. Use the route selected by the Hub.
    @JvmStatic fun isRemoteEndpoint(intent: Intent): Boolean =
        usesP2p(intent) || (intent.hasExtra(KEY_ENDPOINT_KIND) && intent.getStringExtra(KEY_ENDPOINT_KIND) != EndpointKind.LAN.name)

    @JvmStatic fun maxPacketSize(intent: Intent): Int =
        if (isRemoteEndpoint(intent)) REMOTE_PACKET_SIZE else LAN_PACKET_SIZE

    @JvmStatic fun remoteConfiguration(intent: Intent): Int =
        if (isRemoteEndpoint(intent)) StreamConfiguration.STREAM_CFG_REMOTE else StreamConfiguration.STREAM_CFG_AUTO

    @JvmStatic fun decoderDelayTimeoutUs(framePacing: Int): Int = when (framePacing) {
        PreferenceConfiguration.FRAME_PACING_MIN_LATENCY -> 500
        PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS -> 4000
        else -> 2000 // BALANCED and unknown modes
    }

    internal fun isLimited(rttMs: Double?, jitterMs: Double?, lossPct: Double?): Boolean =
        (rttMs ?: 0.0) >= 75.0 || (jitterMs ?: 0.0) >= 25.0 || (lossPct ?: 0.0) >= 1.5

    internal fun isLowLatency(rttMs: Double?, jitterMs: Double?): Boolean =
        rttMs != null && rttMs <= 35.0 && (jitterMs ?: 0.0) <= 10.0

    fun effectiveFramePacing(tuning: StreamPerformanceConfig, endpointKind: EndpointKind,
                             p2pMode: P2pLinkMode, rttMs: Double?, jitterMs: Double?, lossPct: Double?): FramePacingMode {
        if (endpointKind == EndpointKind.LAN || !tuning.autoMax || tuning.framePacing != FramePacingMode.MIN_LATENCY)
            return tuning.framePacing
        return if (p2pMode == P2pLinkMode.RELAY || isLimited(rttMs, jitterMs, lossPct))
            FramePacingMode.SMOOTH else FramePacingMode.BALANCED
    }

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

    fun attachTuning(intent: Intent, tuning: StreamPerformanceConfig) {
        intent.putExtra("gc.framePacing", tuning.framePacing.name)
        intent.putExtra("gc.codec", tuning.codec.name)
        intent.putExtra("gc.hostAudio", tuning.audioMode.playAudioOnHost)
        intent.putExtra("gc.forceHdr", tuning.hdr == HdrMode.ON)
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
        config.videoFormat = when (preferenceEnum(intent.getStringExtra("gc.codec"), StreamCodecMode.HEVC)) {
            StreamCodecMode.HEVC -> PreferenceConfiguration.FormatOption.FORCE_HEVC
            StreamCodecMode.AV1 -> PreferenceConfiguration.FormatOption.FORCE_AV1
            StreamCodecMode.H264 -> PreferenceConfiguration.FormatOption.FORCE_H264
        }
        config.framePacing = when (preferenceEnum(intent.getStringExtra("gc.framePacing"), FramePacingMode.MIN_LATENCY)) {
            FramePacingMode.MIN_LATENCY -> PreferenceConfiguration.FRAME_PACING_MIN_LATENCY
            FramePacingMode.BALANCED -> PreferenceConfiguration.FRAME_PACING_BALANCED
            FramePacingMode.SMOOTH -> PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS
        }
        config.gamepadMotionSensorsFallbackToDevice = false
        config.forceMotionSensorsFallbackToDevice = false
        config.playHostAudio = intent.getBooleanExtra("gc.hostAudio", false)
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
