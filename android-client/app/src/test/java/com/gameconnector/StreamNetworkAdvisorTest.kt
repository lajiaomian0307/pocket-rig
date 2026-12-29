package com.gameconnector

import com.gameconnector.companion.*
import com.gameconnector.display.*
import org.junit.Assert.*
import org.junit.Test

class StreamNetworkAdvisorTest {
    private val device = DeviceCapabilities(3136, 1440, listOf(60, 90, 120, 144), hdr = true)
    private val aspect = DisplayAspectMode.NATIVE_WIDE
    private val audio = StreamAudioMode.BOTH

    private fun recommend(rtt: Double, jitter: Double = 0.0, loss: Double = 0.0,
                          mode: P2pLinkMode = P2pLinkMode.DIRECT, hardware: DeviceCapabilities = device) =
        requireNotNull(StreamNetworkAdvisor.evaluate(hardware, EndpointKind.P2P, LanPing(200.0, jitter),
            P2pLinkQuality(mode, rtt, loss), aspect, audio))

    private fun checkPreset(r: StreamRecommendation, tier: NetworkPlayability, h: Int, fps: Int,
                            bitrate: Int, pacing: FramePacingMode = FramePacingMode.BALANCED) {
        assertEquals(tier, r.playability)
        assertEquals(h, r.targetHeight)
        assertEquals(fps, r.targetFps)
        assertEquals(bitrate, r.targetBitrateMbps)
        assertEquals(tier == NetworkPlayability.UNPLAYABLE, r.isMinimumFallback)
        val config = r.recommendedConfig
        assertEquals(aspect, config.aspect)
        assertEquals(audio, config.audioMode)
        assertFalse(config.autoBitrate || config.autoMax)
        assertEquals(bitrate, config.bitrateMbps)
        assertEquals(pacing, config.framePacing)
        assertEquals(StreamCodecMode.HEVC, config.codec)
        assertEquals(HdrMode.OFF, config.hdr)
    }

    @Test fun waitsForLatencyAndFallsBackToPingOnlyWhenNeeded() {
        fun evaluate(ping: LanPing?, link: P2pLinkQuality?) =
            StreamNetworkAdvisor.evaluate(device, EndpointKind.P2P, ping, link, aspect, audio)
        assertNull(evaluate(null, null))
        assertNull(evaluate(null, P2pLinkQuality(P2pLinkMode.RELAY)))
        assertEquals(NetworkPlayability.LIMITED, evaluate(null, P2pLinkQuality(latencyMs = 75.0))?.playability)
        assertEquals(NetworkPlayability.UNPLAYABLE, evaluate(LanPing(160.0, 0.0), null)?.playability)
        val r = recommend(38.9, 4.0)
        assertTrue(r.reason.contains("38.9 ms") && r.reason.contains("4 ms") && r.reason.contains("丢包 0%"))
    }

    @Test fun optimalIsLanOnlyAndPreservesAspectAudioAndHdrCapability() {
        fun lan(rtt: Double, jitter: Double, hdr: Boolean = true) =
            requireNotNull(StreamNetworkAdvisor.evaluate(device.copy(hdr = hdr), EndpointKind.LAN,
                LanPing(rtt, jitter), null, aspect, audio))
        val r = lan(24.99, 9.99)
        assertEquals(NetworkPlayability.OPTIMAL, r.playability)
        assertEquals("网络极佳", r.gradeLabel)
        assertEquals(3136, r.targetWidth)
        assertEquals(144, r.targetFps)
        assertEquals(120, r.targetBitrateMbps)
        assertEquals(StreamPerformanceConfig(aspect = aspect, audioMode = audio, hdr = HdrMode.AUTO), r.recommendedConfig)
        assertEquals(HdrMode.OFF, lan(5.0, 0.0, false).recommendedConfig.hdr)
        assertEquals(NetworkPlayability.GOOD, lan(25.0, 0.0).playability)
        assertEquals(NetworkPlayability.GOOD, lan(2.0, 10.0).playability)
        val lossOnly = StreamNetworkAdvisor.evaluate(device, EndpointKind.LAN, LanPing(2.0, 0.0),
            P2pLinkQuality(P2pLinkMode.RELAY, latencyMs = 250.0, lossPct = 1.0), aspect, audio)
        assertEquals(NetworkPlayability.GOOD, lossOnly?.playability)
        assertTrue(lossOnly!!.reason.contains("延迟 2 ms · 抖动 0 ms · 丢包 1%"))
        for (kind in listOf(EndpointKind.REMOTE, EndpointKind.VPN, EndpointKind.P2P)) {
            assertEquals(NetworkPlayability.GOOD, StreamNetworkAdvisor.evaluate(device, kind,
                LanPing(1.0, 0.0), null, aspect, audio)?.playability)
        }
    }

    @Test fun goodSelectsHighRefreshOrBalancedAtExactThresholds() {
        checkPreset(recommend(45.0, 12.0), NetworkPlayability.GOOD, 1440, 120, 35, FramePacingMode.MIN_LATENCY)
        checkPreset(recommend(45.01), NetworkPlayability.GOOD, 1080, 90, 25)
        checkPreset(recommend(40.0, 12.1), NetworkPlayability.GOOD, 1080, 90, 25)
        checkPreset(recommend(74.99, 24.99, 1.49), NetworkPlayability.GOOD, 1080, 90, 25)
    }

    @Test fun limitedIncludesEveryRelayAndStepsDownAtHighLatencyOrLoss() {
        for (r in listOf(recommend(5.0, mode = P2pLinkMode.RELAY), recommend(75.0),
            recommend(10.0, 25.0), recommend(10.0, loss = 1.5))) {
            checkPreset(r, NetworkPlayability.LIMITED, 1080, 60, 15)
        }
        for (r in listOf(recommend(110.0), recommend(159.99), recommend(20.0, loss = 3.0),
            recommend(119.99, mode = P2pLinkMode.RELAY))) {
            checkPreset(r, NetworkPlayability.LIMITED, 900, 60, 12)
        }
    }

    @Test fun eachUnplayableThresholdProducesTheMinimumAndActionableWarning() {
        for (r in listOf(recommend(20.0, loss = 5.0), recommend(160.0), recommend(10.0, 60.0),
            recommend(120.0, mode = P2pLinkMode.RELAY))) {
            checkPreset(r, NetworkPlayability.UNPLAYABLE, 900, 60, 10)
            assertEquals("当前网络过差，暂不支持正常游玩", r.headline)
            assertTrue(r.reason.contains("建议切回 5GHz Wi-Fi、更换 5G 信号位置或配置专属中继"))
        }
        assertTrue(recommend(20.0, loss = 5.1).reason.contains("丢包 5.1%"))
    }

    @Test fun snapsToSupportedModesAndReportsActualAspectWidth() {
        val small = DeviceCapabilities(1280, 720, listOf(30, 50))
        checkPreset(recommend(160.0, hardware = small), NetworkPlayability.UNPLAYABLE, 720, 50, 10)
        val panel = DeviceCapabilities(2400, 1080, listOf(90, 144))
        checkPreset(recommend(15.0, hardware = panel), NetworkPlayability.GOOD, 1080, 90, 35, FramePacingMode.MIN_LATENCY)
        checkPreset(recommend(80.0, hardware = panel), NetworkPlayability.LIMITED, 1080, 90, 15)
        val standard = StreamNetworkAdvisor.evaluate(device, EndpointKind.LAN, LanPing(2.0, 0.2),
            null, DisplayAspectMode.RATIO_16_9, audio)
        assertEquals(2560, standard?.targetWidth)
    }

    @Test fun matchesUsesResolvedOutputAndInclusiveBitrateTolerance() {
        val r = recommend(50.0)
        val c = r.recommendedConfig
        fun matches(current: StreamPerformanceConfig) =
            r.matches(current, device, EndpointKind.P2P, P2pLinkMode.DIRECT)
        assertTrue(matches(c))
        assertTrue(matches(c.copy(bitrateMbps = 20)))
        assertTrue(matches(c.copy(bitrateMbps = 30)))
        assertFalse(matches(c.copy(bitrateMbps = 31)))
        assertFalse(matches(c.copy(height = 900)))
        assertFalse(matches(c.copy(aspect = DisplayAspectMode.RATIO_16_9)))
        assertFalse(matches(c.copy(fps = 120)))
        assertFalse(matches(c.copy(framePacing = FramePacingMode.SMOOTH)))
        assertFalse(matches(c.copy(codec = StreamCodecMode.AV1)))
        assertFalse(matches(c.copy(hdr = HdrMode.AUTO)))
        val auto = requireNotNull(StreamNetworkAdvisor.evaluate(device, EndpointKind.LAN,
            LanPing(2.0, 0.2), null, aspect, audio))
        assertTrue(auto.matches(auto.recommendedConfig.copy(bitrateMbps = 10), device, EndpointKind.LAN, P2pLinkMode.UNKNOWN))
    }

    @Test fun relayCapsAutomaticOutputButOnlyLimitsBitrateForManualModes() {
        val auto = StreamPerformanceConfig()
        val manual = auto.copy(autoMax = false, height = 1440, fps = 120, autoBitrate = false, bitrateMbps = 80)
        fun relay(c: StreamPerformanceConfig) = c.resolve(device, EndpointKind.P2P, P2pLinkMode.RELAY)
        assertEquals(listOf(1080, 60, 15), relay(auto).run { listOf(height, fps, bitrateMbps) })
        assertEquals(listOf(1440, 120, 20), relay(manual).run { listOf(height, fps, bitrateMbps) })
        assertEquals(15, relay(manual.copy(autoBitrate = true)).bitrateMbps)
        assertEquals(12, relay(manual.copy(bitrateMbps = 12)).bitrateMbps)
        assertEquals(10, relay(manual.copy(bitrateMbps = 10)).bitrateMbps)
        for (kind in EndpointKind.entries) for (config in listOf(auto, manual)) {
            assertEquals(config.resolve(device, kind), config.resolve(device, kind, P2pLinkMode.DIRECT))
            if (kind != EndpointKind.P2P) {
                assertEquals(config.resolve(device, kind), config.resolve(device, kind, P2pLinkMode.RELAY))
            }
        }
    }
}
