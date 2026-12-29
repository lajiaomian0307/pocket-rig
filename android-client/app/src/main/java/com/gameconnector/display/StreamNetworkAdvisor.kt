package com.gameconnector.display

import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.LanPing
import com.gameconnector.companion.P2pLinkMode
import com.gameconnector.companion.P2pLinkQuality
import java.util.Locale
import kotlin.math.abs

enum class NetworkPlayability(val label: String) {
    OPTIMAL("网络极佳"), GOOD("网络良好"), LIMITED("网络受限"), UNPLAYABLE("网络过差")
}

data class StreamRecommendation(
    val playability: NetworkPlayability,
    val gradeLabel: String,
    val headline: String,
    val reason: String,
    val recommendedConfig: StreamPerformanceConfig,
    val targetWidth: Int,
    val targetHeight: Int,
    val targetFps: Int,
    val targetBitrateMbps: Int,
    val isMinimumFallback: Boolean = false,
) {
    fun matches(current: StreamPerformanceConfig, device: DeviceCapabilities, endpointKind: EndpointKind,
                p2pMode: P2pLinkMode): Boolean {
        val spec = current.aspect.resolve(current.resolve(device, endpointKind, p2pMode))
        return spec.width == targetWidth && spec.height == targetHeight && spec.fps == targetFps &&
            current.framePacing == recommendedConfig.framePacing && current.codec == recommendedConfig.codec &&
            current.hdr == recommendedConfig.hdr && ((current.autoBitrate && recommendedConfig.autoBitrate) ||
                abs(spec.bitrateMbps - targetBitrateMbps) <= 5)
    }
}

internal fun P2pLinkQuality?.badgeLabel() = when (this?.mode) {
    P2pLinkMode.DIRECT -> if (ipv6) "IPv6 直连" else "5G 直连"
    P2pLinkMode.RELAY -> "5G 中继"
    else -> "5G P2P"
}

internal fun Double.metricText(): String =
    String.format(Locale.US, "%.2f", this).trimEnd('0').trimEnd('.')

object StreamNetworkAdvisor {
    fun evaluate(device: DeviceCapabilities, endpointKind: EndpointKind, ping: LanPing?, p2pLink: P2pLinkQuality?,
                 currentAspect: DisplayAspectMode, currentAudio: StreamAudioMode): StreamRecommendation? {
        val link = p2pLink.takeIf { endpointKind == EndpointKind.P2P }
        val rtt = link?.latencyMs ?: ping?.medianMs ?: return null
        val jitter = ping?.jitterMs ?: 0.0
        val loss = p2pLink?.lossPct ?: 0.0
        val relay = link?.mode == P2pLinkMode.RELAY
        val tier = when {
            loss >= 5 || rtt >= 160 || jitter >= 60 || (relay && rtt >= 120) -> NetworkPlayability.UNPLAYABLE
            relay || rtt >= 75 || jitter >= 25 || loss >= 1.5 -> NetworkPlayability.LIMITED
            endpointKind != EndpointKind.LAN || rtt >= 25 || jitter >= 10 || loss >= 1 -> NetworkPlayability.GOOD
            else -> NetworkPlayability.OPTIMAL
        }

        val base = StreamPerformanceConfig(aspect = currentAspect, audioMode = currentAudio)
        fun manual(height: Int, fps: Int, bitrate: Int, pacing: FramePacingMode = FramePacingMode.BALANCED) =
            base.copy(autoMax = false, height = device.heightAtMost(height), fps = device.fpsAtMost(fps),
                autoBitrate = false, bitrateMbps = bitrate, framePacing = pacing)

        val (headline, config) = when (tier) {
            NetworkPlayability.UNPLAYABLE ->
                "当前网络过差，暂不支持正常游玩" to manual(900, 60, StreamProfile.MIN_BITRATE_MBPS)
            NetworkPlayability.LIMITED -> if (rtt >= 110 || loss >= 3) {
                "降低分辨率和码率，减少卡顿" to manual(900, 60, 12)
            } else {
                "降低码率，优先保持流畅" to manual(1080, 60, 15)
            }
            NetworkPlayability.GOOD -> if (rtt <= 45 && jitter <= 12) {
                "优先高帧率和低延迟" to manual(1440, 120, 35, FramePacingMode.MIN_LATENCY)
            } else {
                "平衡画质与流畅度" to manual(1080, 90, 25)
            }
            NetworkPlayability.OPTIMAL ->
                "使用本机最高画质与帧率" to base.copy(hdr = if (device.hdr) HdrMode.AUTO else HdrMode.OFF)
        }
        val route = when (endpointKind) {
            EndpointKind.LAN -> "局域网"
            EndpointKind.P2P -> link.badgeLabel()
            EndpointKind.REMOTE -> "远程"
            EndpointKind.VPN -> "VPN"
        }
        val minimum = tier == NetworkPlayability.UNPLAYABLE
        val reason = buildString {
            append("$route · 延迟 ${rtt.metricText()} ms")
            if (ping != null) append(" · 抖动 ${jitter.metricText()} ms")
            if (p2pLink?.lossPct != null) append(" · 丢包 ${loss.metricText()}%")
            if (minimum) append("。建议切回 5GHz Wi-Fi、更换 5G 信号位置或配置专属中继")
        }
        val target = currentAspect.resolve(config.resolve(device, endpointKind, link?.mode ?: P2pLinkMode.UNKNOWN))
        return StreamRecommendation(tier, tier.label, headline, reason, config, target.width, target.height,
            target.fps, target.bitrateMbps, minimum)
    }
}
