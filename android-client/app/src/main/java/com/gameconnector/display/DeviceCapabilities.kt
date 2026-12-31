package com.gameconnector.display

import android.content.Context
import android.view.WindowManager
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.P2pLinkMode
import kotlin.math.roundToInt

data class DeviceCapabilities(val nativeWidth: Int, val nativeHeight: Int,
                              val supportedRefreshRates: List<Int>, val hdr: Boolean = false) {
    val maxShortSide = nativeHeight
    val heights = listOf(720, 900, 1080, 1440, maxShortSide).filter { it <= maxShortSide }.distinct()

    internal fun heightAtMost(limit: Int) = heights.lastOrNull { it <= limit } ?: heights.first()
    // A 90/120 Hz-only display can still present a 60 FPS stream.
    internal fun fpsAtMost(limit: Int) =
        supportedRefreshRates.filter { it <= limit }.maxOrNull() ?: limit

    internal fun widthForHeight(height: Int) =
        ((height.toDouble() * nativeWidth / nativeHeight).roundToInt() and -2).coerceIn(640, 3840)

    companion object {
        @JvmStatic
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
            .filter { it in 30..240 }.distinct().sorted().ifEmpty { listOf(60) }
    }
}

enum class FramePacingMode(val title: String) {
    MIN_LATENCY("最低延迟"), BALANCED("丝滑防抖"), SMOOTH("极致顺滑")
}
enum class StreamCodecMode(val title: String) {
    HEVC("HEVC 10-bit 推荐"), AV1("AV1 硬解"), H264("H.264 兼容")
}
enum class HdrMode(val title: String) {
    OFF("关闭"), AUTO("自动"), ON("强制开启")
}
enum class StreamAudioMode(val title: String, val playAudioOnHost: Boolean) {
    PHONE_ONLY("仅手机发声 · 电脑静音联动", false), BOTH("电脑与手机双端发声", true)
}

data class StreamPerformanceConfig(val autoMax: Boolean = true, val height: Int = 1080,
                                   val fps: Int = 60, val aspect: DisplayAspectMode = DisplayAspectMode.DEFAULT,
                                   val framePacing: FramePacingMode = FramePacingMode.MIN_LATENCY,
                                   val codec: StreamCodecMode = StreamCodecMode.HEVC,
                                   val hdr: HdrMode = HdrMode.OFF,
                                   val autoBitrate: Boolean = true, val bitrateMbps: Int = 100,
                                   val audioMode: StreamAudioMode = StreamAudioMode.PHONE_ONLY) {
    fun resolve(
        device: DeviceCapabilities,
        endpointKind: EndpointKind = EndpointKind.LAN,
        p2pMode: P2pLinkMode = P2pLinkMode.UNKNOWN,
        rttMs: Double? = null,
        jitterMs: Double? = null,
        lossPct: Double? = null,
    ): QualityPreset {
        val relay = endpointKind == EndpointKind.P2P && p2pMode == P2pLinkMode.RELAY
        val wanAuto = autoMax && endpointKind != EndpointKind.LAN
        val limited = relay || StreamProfile.isLimited(rttMs, jitterMs, lossPct)
        val reduceHeight = StreamProfile.isSevere(relay, rttMs, lossPct)
        val great = !relay && StreamProfile.isLowLatency(rttMs, jitterMs, lossPct)
        val rate = when {
            wanAuto && great -> device.fpsAtMost(StreamProfile.WAN_AUTO_GOOD_MAX_FPS)
            wanAuto -> device.fpsAtMost(StreamProfile.WAN_AUTO_STANDARD_MAX_FPS)
            endpointKind != EndpointKind.LAN && fps == StreamProfile.WAN_AUTO_STANDARD_MAX_FPS -> device.fpsAtMost(fps)
            autoMax || fps !in device.supportedRefreshRates -> device.supportedRefreshRates.last()
            else -> fps
        }
        val h = when {
            wanAuto && reduceHeight -> device.heightAtMost(720)
            wanAuto && limited -> device.heightAtMost(900)
            wanAuto -> device.heightAtMost(StreamProfile.WAN_AUTO_GOOD_MAX_HEIGHT)
            autoMax || height !in device.heights -> device.maxShortSide
            else -> height
        }.coerceAtMost(2160) and -2
        val w = device.widthForHeight(h)
        val bitrate = if (autoBitrate) {
            // Leave room for FEC on the host uplink, even with a fast mobile downlink.
            val limit = when {
                endpointKind == EndpointKind.LAN -> 120
                !autoMax -> if (relay) StreamProfile.RELAY_BITRATE_MBPS else StreamProfile.WAN_AUTO_GOOD_BITRATE_MBPS
                reduceHeight -> StreamProfile.MIN_BITRATE_MBPS
                limited -> StreamProfile.WAN_AUTO_LIMITED_BITRATE_MBPS
                great -> StreamProfile.goodWanBitrate(endpointKind, h, rate)
                else -> StreamProfile.WAN_AUTO_STANDARD_BITRATE_MBPS
            }
            (67.5 * (h / 1080.0) * (h / 1080.0) * (0.35 + 0.65 * rate / 144))
                .roundToInt().coerceAtLeast(StreamProfile.MIN_BITRATE_MBPS).coerceAtMost(limit)
        } else {
            val limit = when {
                relay -> StreamProfile.RELAY_MANUAL_MAX_BITRATE_MBPS
                endpointKind == EndpointKind.P2P -> StreamProfile.WAN_BITRATE_MBPS
                else -> 150
            }
            // Keep the legacy fallback for invalid settings, within the route's manual cap.
            (bitrateMbps.takeIf { it >= StreamProfile.MIN_BITRATE_MBPS } ?: 15).coerceAtMost(limit)
        }
        return QualityPreset("local", if (autoMax) "自动满血" else "自定义", w, h, rate, bitrate,
            hdr == HdrMode.ON || (hdr == HdrMode.AUTO && device.hdr && !wanAuto))
    }

    fun save(context: Context) {
        context.getSharedPreferences("gc.quality", 0).edit().putBoolean("autoMax", autoMax)
            .putInt("height", height).putInt("fps", fps).putString("aspect_mode", aspect.id)
            .putString("framePacing", framePacing.name).putString("codec", codec.name)
            .putString("hdr", hdr.name).putBoolean("autoBitrate", autoBitrate)
            .putInt("bitrateMbps", bitrateMbps).putString("audioMode", audioMode.name).apply()
    }

    companion object {
        fun read(context: Context): StreamPerformanceConfig {
            val prefs = context.getSharedPreferences("gc.quality", 0)
            return StreamPerformanceConfig(prefs.getBoolean("autoMax", true), prefs.getInt("height", 1080),
                prefs.getInt("fps", 60), DisplayAspectMode.read(context),
                preferenceEnum(prefs.getString("framePacing", null), FramePacingMode.MIN_LATENCY),
                preferenceEnum(prefs.getString("codec", null), StreamCodecMode.HEVC),
                preferenceEnum(prefs.getString("hdr", null), HdrMode.OFF),
                prefs.getBoolean("autoBitrate", true), prefs.getInt("bitrateMbps", 100),
                preferenceEnum(prefs.getString("audioMode", null), StreamAudioMode.PHONE_ONLY))
        }
    }
}

internal inline fun <reified T : Enum<T>> preferenceEnum(raw: String?, fallback: T): T =
    enumValues<T>().firstOrNull { it.name == raw } ?: fallback
