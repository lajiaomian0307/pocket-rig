package com.gameconnector.display

import android.content.Intent
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.P2pLinkMode
import com.limelight.Game
import com.limelight.nvstream.StreamConfiguration
import com.limelight.preferences.PreferenceConfiguration
import kotlin.math.roundToInt

data class StabilityStep(val height: Int, val fps: Int, val bitrateMbps: Int, val label: String)

object StreamProfile {
    private const val KEY = "com.gameconnector.quality"
    private const val KEY_SCALE = "com.gameconnector.scale_mode"
    private const val KEY_ASPECT = "com.gameconnector.aspect_mode"
    private const val KEY_P2P = "gc.p2p"
    private const val KEY_ENDPOINT_KIND = "gc.endpointKind"
    private const val KEY_P2P_MODE = "gc.p2pMode"
    private const val KEY_P2P_IPV6 = "gc.p2pIpv6"
    internal const val LAN_PACKET_SIZE = 1392
    internal const val REMOTE_PACKET_SIZE = 1024
    internal const val WAN_BITRATE_MBPS = 30
    internal const val WAN_AUTO_GOOD_BITRATE_MBPS = 16
    internal const val WAN_IPV6_GOOD_BITRATE_MBPS = 20
    internal const val WAN_AUTO_STANDARD_BITRATE_MBPS = 12
    internal const val WAN_AUTO_LIMITED_BITRATE_MBPS = 10
    internal const val WAN_AUTO_GOOD_MAX_HEIGHT = 1080
    internal const val WAN_AUTO_GOOD_MAX_FPS = 60
    internal const val WAN_AUTO_STANDARD_MAX_FPS = 60
    internal const val RELAY_BITRATE_MBPS = 10
    internal const val RELAY_MANUAL_MAX_BITRATE_MBPS = 14
    internal const val MIN_BITRATE_MBPS = 8
    const val MAX_RECONNECT_ATTEMPTS = 3

    @JvmStatic fun reconnectDelayMs(attempt: Int): Long = when (attempt) {
        1 -> 1500L
        2 -> 3000L
        else -> 5000L
    }

    internal fun attachEndpoint(intent: Intent, endpoint: HostEndpoint, httpsPort: Int,
                                p2pMode: P2pLinkMode = P2pLinkMode.UNKNOWN, p2pIpv6: Boolean = false) {
        val p2p = endpoint.kind == EndpointKind.P2P
        intent.putExtra(Game.EXTRA_HOST, endpoint.address)
        intent.putExtra(Game.EXTRA_PORT, endpoint.apolloPort)
        intent.putExtra(Game.EXTRA_HTTPS_PORT, if (p2p) 47984 else httpsPort)
        intent.putExtra(KEY_P2P, p2p)
        intent.putExtra(KEY_ENDPOINT_KIND, endpoint.kind.name)
        attachP2pLink(intent, p2pMode, p2pIpv6)
    }

    internal fun attachP2pLink(intent: Intent, p2pMode: P2pLinkMode, p2pIpv6: Boolean) {
        intent.putExtra(KEY_P2P_MODE, p2pMode.name)
        intent.putExtra(KEY_P2P_IPV6, p2pIpv6)
    }

    internal fun usesP2p(intent: Intent) = intent.getBooleanExtra(KEY_P2P, false) ||
        intent.getStringExtra(KEY_ENDPOINT_KIND) == EndpointKind.P2P.name

    // EasyTier forwards through loopback even on external Wi-Fi. Use the route selected by the Hub.
    @JvmStatic fun isRemoteEndpoint(intent: Intent): Boolean =
        usesP2p(intent) || (intent.hasExtra(KEY_ENDPOINT_KIND) && intent.getStringExtra(KEY_ENDPOINT_KIND) != EndpointKind.LAN.name)

    @JvmStatic fun isRelayEndpoint(intent: Intent): Boolean =
        usesP2p(intent) && intent.getStringExtra(KEY_P2P_MODE) == P2pLinkMode.RELAY.name

    @JvmStatic fun routeBadge(intent: Intent): String = when {
        usesP2p(intent) -> preferenceEnum(intent.getStringExtra(KEY_P2P_MODE), P2pLinkMode.UNKNOWN)
            .badgeLabel(intent.getBooleanExtra(KEY_P2P_IPV6, false))
        !isRemoteEndpoint(intent) -> "局域网"
        intent.getStringExtra(KEY_ENDPOINT_KIND) == EndpointKind.IPV6.name -> "原生 IPv6 直连"
        intent.getStringExtra(KEY_ENDPOINT_KIND) == EndpointKind.VPN.name -> "VPN"
        else -> "远程"
    }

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

    internal fun isSevere(relay: Boolean, rttMs: Double?, lossPct: Double?): Boolean =
        (rttMs ?: 0.0) >= (if (relay) 90.0 else 110.0) || (lossPct ?: 0.0) >= 3.0

    internal fun isLowLatency(rttMs: Double?, jitterMs: Double?, lossPct: Double?): Boolean =
        rttMs != null && rttMs <= 35.0 && (jitterMs ?: 0.0) <= 8.0 && (lossPct ?: 0.0) < 0.5

    internal fun goodWanBitrate(kind: EndpointKind, height: Int, fps: Int): Int =
        if (kind == EndpointKind.IPV6 && height == WAN_AUTO_GOOD_MAX_HEIGHT && fps == WAN_AUTO_GOOD_MAX_FPS)
            WAN_IPV6_GOOD_BITRATE_MBPS else WAN_AUTO_GOOD_BITRATE_MBPS

    fun effectiveFramePacing(tuning: StreamPerformanceConfig, endpointKind: EndpointKind,
                             p2pMode: P2pLinkMode, rttMs: Double?, jitterMs: Double?, lossPct: Double?): FramePacingMode {
        if (endpointKind == EndpointKind.LAN || !tuning.autoMax || tuning.framePacing != FramePacingMode.MIN_LATENCY)
            return tuning.framePacing
        return if (p2pMode != P2pLinkMode.RELAY && isLowLatency(rttMs, jitterMs, lossPct))
            FramePacingMode.BALANCED else FramePacingMode.SMOOTH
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

    internal fun quality(intent: Intent) = intent.getIntArrayExtra(KEY)?.takeIf { q ->
        q.size == 5 && q[0] in 640..3840 && q[1] in 360..2160 && q[2] in 30..240 &&
            q[3] in 5..150 && q[4] in 0..1
    }

    @JvmStatic fun applyReconnectedEndpoint(
        intent: Intent, endpoint: HostEndpoint, httpsPort: Int, device: DeviceCapabilities,
        p2pMode: P2pLinkMode = P2pLinkMode.UNKNOWN, p2pIpv6: Boolean = false,
        rttMs: Double? = null, jitterMs: Double? = null, lossPct: Double? = null,
    ): Intent = Intent(intent).apply {
        attachEndpoint(this, endpoint, httpsPort, p2pMode, p2pIpv6)
        if (!isRemoteEndpoint(intent) && endpoint.kind != EndpointKind.LAN) {
            val aspect = DisplayAspectMode.fromId(intent.getStringExtra(KEY_ASPECT))
            val tuning = StreamPerformanceConfig(autoMax = true, aspect = aspect)
            val wan = aspect.resolve(tuning.resolve(device, endpoint.kind, p2pMode, rttMs, jitterMs, lossPct))
            // A handoff may lower quality, but must never raise a player's existing limits.
            val q = quality(intent)
            val smaller = q?.takeIf { it[0] <= wan.width && it[1] <= wan.height }
            attach(this, wan.copy(
                width = smaller?.get(0) ?: wan.width,
                height = smaller?.get(1) ?: wan.height,
                fps = minOf(q?.get(2) ?: wan.fps, wan.fps),
                bitrateMbps = minOf(q?.get(3) ?: wan.bitrateMbps, wan.bitrateMbps),
            ), aspect)
            putExtra("gc.framePacing", effectiveFramePacing(tuning, endpoint.kind, p2pMode, rttMs, jitterMs, lossPct).name)
            putExtra("gc.forceHdr", false)
        }
    }

    @JvmStatic fun nextStabilityStep(intent: Intent): StabilityStep? {
        if (!isRemoteEndpoint(intent)) return null
        val (_, height, fps, bitrate) = quality(intent) ?: return null
        return when {
            height > 1080 || fps > 60 || bitrate > 14 -> StabilityStep(1080, 60, 14, "1080p 60Hz · 14M")
            height > 900 || bitrate > 10 -> StabilityStep(900, 60, 10, "900p 60Hz · 10M")
            height > 720 || bitrate > 8 -> StabilityStep(720, 60, 8, "720p 60Hz · 8M")
            else -> null
        }
    }

    @JvmStatic fun buildSteppedDownIntent(intent: Intent, device: DeviceCapabilities): Intent? {
        val step = nextStabilityStep(intent) ?: return null
        val aspectId = intent.getStringExtra(KEY_ASPECT)
        val aspect = DisplayAspectMode.fromId(aspectId).takeIf { it.id == aspectId }
        val width = when (aspect) {
            DisplayAspectMode.RATIO_16_9, DisplayAspectMode.FULL_STRETCH ->
                DisplayAspectMode.standard16By9Width(step.height)
            DisplayAspectMode.NATIVE_WIDE -> device.widthForHeight(step.height)
            null -> {
                // Older launches carried only the resolved dimensions.
                val (w, h) = quality(intent) ?: return null
                ((step.height.toDouble() * w / h).roundToInt() and -2).coerceIn(640, 3840)
            }
        }
        return Intent(intent).apply {
            putExtra(KEY, intArrayOf(width, step.height, step.fps, step.bitrateMbps, 0))
            putExtra("gc.forceHdr", false)
            putExtra("gc.framePacing", FramePacingMode.SMOOTH.name)
            putExtra("gc.reconnectCount", 0)
            removeExtra("gc.reconnectAttempt")
        }
    }

    /** Session-scoped overrides. Preserve the original Artemis preference profiles. */
    @JvmStatic fun apply(intent: Intent, config: PreferenceConfiguration): Boolean {
        val q = quality(intent) ?: return false
        if (isRemoteEndpoint(intent)) config.enableUltraLowLatency = false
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
