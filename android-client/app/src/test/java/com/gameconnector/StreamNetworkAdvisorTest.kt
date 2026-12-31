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
                            bitrate: Int, pacing: FramePacingMode = FramePacingMode.SMOOTH) {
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

    @Test fun goodRequiresLowLatencyJitterAndLossForBalancedPacing() {
        checkPreset(recommend(35.0, 8.0, 0.49), NetworkPlayability.GOOD, 1080, 60, 16, FramePacingMode.BALANCED)
        checkPreset(recommend(35.01), NetworkPlayability.GOOD, 1080, 60, 12)
        checkPreset(recommend(30.0, 8.01), NetworkPlayability.GOOD, 1080, 60, 12)
        checkPreset(recommend(30.0, loss = 0.5), NetworkPlayability.GOOD, 1080, 60, 12)
        checkPreset(recommend(74.99, 24.99, 1.49), NetworkPlayability.GOOD, 1080, 60, 12)
    }

    @Test fun limitedIncludesEveryRelayAndStepsDownAtHighLatencyOrLoss() {
        for (r in listOf(recommend(89.99, mode = P2pLinkMode.RELAY), recommend(75.0),
            recommend(10.0, 25.0), recommend(10.0, loss = 1.5))) {
            checkPreset(r, NetworkPlayability.LIMITED, 900, 60, 10)
        }
        for (r in listOf(recommend(110.0), recommend(159.99), recommend(20.0, loss = 3.0),
            recommend(90.0, mode = P2pLinkMode.RELAY), recommend(119.99, mode = P2pLinkMode.RELAY))) {
            checkPreset(r, NetworkPlayability.LIMITED, 720, 60, 8)
        }
    }

    @Test fun eachUnplayableThresholdProducesTheMinimumAndActionableWarning() {
        for (r in listOf(recommend(20.0, loss = 5.0), recommend(160.0), recommend(10.0, 60.0),
            recommend(120.0, mode = P2pLinkMode.RELAY))) {
            checkPreset(r, NetworkPlayability.UNPLAYABLE, 720, 60, 8)
            assertEquals("当前网络过差，暂不支持正常游玩", r.headline)
            assertTrue(r.reason.contains("建议切回 5GHz Wi-Fi、更换 5G 信号位置或配置专属中继"))
        }
        assertTrue(recommend(20.0, loss = 5.1).reason.contains("丢包 5.1%"))
    }

    @Test fun snapsToSupportedModesAndReportsActualAspectWidth() {
        val small = DeviceCapabilities(1280, 720, listOf(30, 50))
        checkPreset(recommend(160.0, hardware = small), NetworkPlayability.UNPLAYABLE, 720, 50, 8)
        val panel = DeviceCapabilities(2400, 1080, listOf(90, 144))
        checkPreset(recommend(15.0, hardware = panel), NetworkPlayability.GOOD, 1080, 60, 16, FramePacingMode.BALANCED)
        checkPreset(recommend(80.0, hardware = panel), NetworkPlayability.LIMITED, 900, 60, 10)
        assertEquals(60, StreamPerformanceConfig().resolve(panel, EndpointKind.P2P, rttMs = 15.0).fps)
        assertEquals(144, StreamPerformanceConfig().resolve(panel, EndpointKind.LAN).fps)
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
        assertTrue(matches(c.copy(bitrateMbps = 8)))
        assertTrue(matches(c.copy(bitrateMbps = 17)))
        assertFalse(matches(c.copy(bitrateMbps = 18)))
        assertFalse(matches(c.copy(height = 900)))
        assertFalse(matches(c.copy(aspect = DisplayAspectMode.RATIO_16_9)))
        assertFalse(matches(c.copy(fps = 120)))
        assertFalse(matches(c.copy(framePacing = FramePacingMode.BALANCED)))
        assertFalse(matches(c.copy(codec = StreamCodecMode.AV1)))
        assertFalse(matches(c.copy(hdr = HdrMode.AUTO)))
        val auto = requireNotNull(StreamNetworkAdvisor.evaluate(device, EndpointKind.LAN,
            LanPing(2.0, 0.2), null, aspect, audio))
        assertTrue(auto.matches(auto.recommendedConfig.copy(bitrateMbps = 10), device, EndpointKind.LAN, P2pLinkMode.UNKNOWN))
    }

    @Test fun recommendationMatchesTheLiveAutoResolutionAndPacing() {
        val auto = StreamPerformanceConfig(aspect = aspect, audioMode = audio)
        val direct = P2pLinkMode.DIRECT
        assertTrue(recommend(35.0).matches(auto, device, EndpointKind.P2P, direct, 35.0))
        assertFalse(recommend(35.0).matches(auto, device, EndpointKind.P2P, direct, 36.0))
        assertTrue(recommend(50.0, 25.0).matches(auto, device, EndpointKind.P2P, direct, 50.0, 25.0))
        assertFalse(recommend(50.0, 25.0).matches(auto, device, EndpointKind.P2P, direct, 50.0, 0.0))
    }

    @Test fun nativeIpv6BoostsOnlyTheLowLatencyTierAndKeepsTheWanFallbacks() {
        fun native(rtt: Double, jitter: Double = 8.0) = requireNotNull(StreamNetworkAdvisor.evaluate(
            device, EndpointKind.IPV6, LanPing(rtt, jitter), null, aspect, audio))
        val fast = native(35.0)
        checkPreset(fast, NetworkPlayability.GOOD, 1080, 60, 20, FramePacingMode.BALANCED)
        assertTrue(fast.reason.startsWith("原生 IPv6 直连"))
        checkPreset(native(35.1), NetworkPlayability.GOOD, 1080, 60, 12)
        checkPreset(native(20.0, 8.1), NetworkPlayability.GOOD, 1080, 60, 12)
        checkPreset(native(75.0), NetworkPlayability.LIMITED, 900, 60, 10)
        checkPreset(native(110.0), NetworkPlayability.LIMITED, 720, 60, 8)
    }

    @Test fun automaticWanProfilesFollowRttJitterLossAndHdrWithoutChangingLan() {
        val auto = StreamPerformanceConfig(hdr = HdrMode.AUTO)
        val lan = auto.aspect.resolve(auto.resolve(device, rttMs = 200.0, jitterMs = 80.0, lossPct = 5.0))
        assertEquals(listOf(2560, 1440, 144, 120), listOf(lan.width, lan.height, lan.fps, lan.bitrateMbps))
        assertTrue(lan.hdr)
        for (kind in EndpointKind.entries - EndpointKind.LAN) {
            fun check(rtt: Double?, bitrate: Int, fps: Int = 60, height: Int = 1080,
                      jitter: Double? = null, loss: Double? = null) {
                val q = auto.resolve(device, kind, P2pLinkMode.DIRECT, rtt, jitter, loss)
                assertEquals(listOf(height, fps, bitrate), listOf(q.height, q.fps, q.bitrateMbps))
                assertFalse(q.hdr)
            }
            check(null, 12)
            check(35.0, if (kind == EndpointKind.IPV6) 20 else 16, jitter = 8.0, loss = .49)
            check(35.01, 12)
            check(10.0, 12, jitter = 8.01)
            check(25.0, 12, loss = 0.5)
            check(74.99, 12, jitter = 24.99, loss = 1.49)
            check(75.0, 10, height = 900)
            check(10.0, 10, height = 900, jitter = 25.0)
            check(null, 10, height = 900, loss = 1.5)
            check(110.0, 8, height = 720)
            check(30.0, 8, height = 720, loss = 3.0)
            assertTrue(auto.copy(hdr = HdrMode.ON).resolve(device, kind).hdr)
        }
    }

    @Test fun manualResolutionAndBitrateRemainIndependentOfNetworkQuality() {
        val manual = StreamPerformanceConfig(autoMax = false, height = 1440, fps = 120, hdr = HdrMode.AUTO)
        for (kind in EndpointKind.entries - EndpointKind.LAN) {
            val q = manual.resolve(device, kind, rttMs = 160.0)
            assertEquals(listOf(1440, 120, 16), listOf(q.height, q.fps, q.bitrateMbps))
            assertTrue(q.hdr)
            val capped = manual.copy(autoBitrate = false, bitrateMbps = 200).resolve(device, kind)
            assertEquals(if (kind == EndpointKind.P2P) 30 else 150, capped.bitrateMbps)
            assertEquals(12, manual.copy(autoBitrate = false, bitrateMbps = 12).resolve(device, kind).bitrateMbps)
        }
    }

    @Test fun relayCapsAutomaticOutputButOnlyLimitsBitrateForManualModes() {
        val auto = StreamPerformanceConfig()
        val manual = auto.copy(autoMax = false, height = 1440, fps = 120, autoBitrate = false, bitrateMbps = 80)
        fun relay(c: StreamPerformanceConfig) = c.resolve(device, EndpointKind.P2P, P2pLinkMode.RELAY)
        assertEquals(listOf(900, 60, 10), relay(auto).run { listOf(height, fps, bitrateMbps) })
        fun relayQuality(rtt: Double, loss: Double) =
            auto.resolve(device, EndpointKind.P2P, P2pLinkMode.RELAY, rtt, lossPct = loss).run { height to bitrateMbps }
        assertEquals(900 to 10, relayQuality(89.99, 2.99))
        assertEquals(720 to 8, relayQuality(90.0, 0.0))
        assertEquals(720 to 8, relayQuality(5.0, 3.0))
        assertFalse(relay(auto.copy(hdr = HdrMode.AUTO)).hdr)
        assertTrue(relay(auto.copy(hdr = HdrMode.ON)).hdr)
        assertEquals(listOf(1440, 120, 14), relay(manual).run { listOf(height, fps, bitrateMbps) })
        assertEquals(10, relay(manual.copy(autoBitrate = true)).bitrateMbps)
        assertEquals(14, relay(manual.copy(bitrateMbps = 0)).bitrateMbps)
        assertEquals(8, relay(manual.copy(bitrateMbps = 8)).bitrateMbps)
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
