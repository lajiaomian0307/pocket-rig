package com.gameconnector

import android.content.Intent
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.P2pLinkMode
import com.gameconnector.display.*
import com.gameconnector.gamepad.*
import com.limelight.Game
import com.limelight.nvstream.StreamConfiguration
import com.limelight.preferences.PreferenceConfiguration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Wave2ProfileTest {
    private val device = DeviceCapabilities(3136, 1440, listOf(60, 90, 120, 144), true)

    @Test fun p2pLaunchKeepsLocalApolloPortsAndWanRateAcrossRetryIntent() {
        val endpoint = HostEndpoint.p2p(53000)
        val launch = Intent()
        StreamProfile.attachEndpoint(launch, endpoint, 48984)
        StreamProfile.attach(launch, StreamPerformanceConfig().resolve(device, endpoint.kind))
        val retry = Intent(launch)
        assertTrue(StreamProfile.usesP2p(retry))
        assertEquals("127.0.0.1", retry.getStringExtra(Game.EXTRA_HOST))
        assertEquals(47989, retry.getIntExtra(Game.EXTRA_PORT, 0))
        assertEquals(47984, retry.getIntExtra(Game.EXTRA_HTTPS_PORT, 0))
        val config = PreferenceConfiguration()
        assertTrue(StreamProfile.apply(retry, config))
        assertEquals(12000, config.bitrate)
        assertEquals(12000, config.meteredBitrate)
        assertTrue(StreamProfile.isRemoteEndpoint(retry))
        StreamProfile.attachEndpoint(retry, session().activeEndpoint, 48984)
        assertFalse(StreamProfile.usesP2p(retry))
        assertFalse(StreamProfile.isRemoteEndpoint(retry))
        assertEquals(48984, retry.getIntExtra(Game.EXTRA_HTTPS_PORT, 0))
    }

    @Test fun packetNegotiationUsesTheEndpointEvenForWifiLoopbackAndLegacyIntents() {
        fun check(intent: Intent, remote: Boolean) {
            assertEquals(remote, StreamProfile.isRemoteEndpoint(intent))
            assertEquals(if (remote) 1024 else 1392, StreamProfile.maxPacketSize(intent))
            assertEquals(if (remote) StreamConfiguration.STREAM_CFG_REMOTE else StreamConfiguration.STREAM_CFG_AUTO,
                StreamProfile.remoteConfiguration(intent))
        }
        check(Intent(), false)
        check(Intent().putExtra("gc.p2p", true), true)
        val intent = Intent()
        for (kind in EndpointKind.entries) {
            val endpoint = if (kind == EndpointKind.P2P) HostEndpoint.p2p()
                else HostEndpoint(ip, 19527, 47989, "https", kind)
            val mode = if (kind == EndpointKind.P2P) P2pLinkMode.DIRECT else P2pLinkMode.UNKNOWN
            StreamProfile.attachEndpoint(intent, endpoint, 47984, mode)
            assertEquals(kind.name, intent.getStringExtra("gc.endpointKind"))
            assertEquals(mode.name, intent.getStringExtra("gc.p2pMode"))
            check(intent, kind != EndpointKind.LAN)
        }
    }

    @Test fun decoderTimeoutFollowsTheSelectedFramePacing() {
        assertEquals(500, StreamProfile.decoderDelayTimeoutUs(PreferenceConfiguration.FRAME_PACING_MIN_LATENCY))
        assertEquals(2000, StreamProfile.decoderDelayTimeoutUs(PreferenceConfiguration.FRAME_PACING_BALANCED))
        assertEquals(4000, StreamProfile.decoderDelayTimeoutUs(PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS))
        assertEquals(2000, StreamProfile.decoderDelayTimeoutUs(-1))
    }

    @Test fun routeBadgeAndUltraLowLatencyFollowTheAttachedEndpoint() {
        val intent = Intent()
        StreamProfile.attach(intent, QualityPreset.defaults.first())
        fun check(endpoint: HostEndpoint, label: String, mode: P2pLinkMode = P2pLinkMode.UNKNOWN,
                  ipv6: Boolean = false) {
            StreamProfile.attachEndpoint(intent, endpoint, 47984, mode, ipv6)
            assertEquals(label, StreamProfile.routeBadge(intent))
            assertEquals(label == "5G 中继", StreamProfile.isRelayEndpoint(intent))
            val prefs = PreferenceConfiguration().apply { enableUltraLowLatency = true }
            assertTrue(StreamProfile.apply(intent, prefs))
            assertEquals(endpoint.kind == EndpointKind.LAN, prefs.enableUltraLowLatency)
        }
        check(HostEndpoint.p2p(), "IPv6 直连", P2pLinkMode.DIRECT, ipv6 = true)
        check(HostEndpoint.p2p(), "5G 直连", P2pLinkMode.DIRECT)
        check(HostEndpoint.p2p(), "5G 中继", P2pLinkMode.RELAY, ipv6 = true)
        check(HostEndpoint.p2p(), "5G P2P")
        check(HostEndpoint(ip, 19527, 47989, "https", EndpointKind.VPN), "VPN")
        check(HostEndpoint(ip, 19527, 47989, "https", EndpointKind.REMOTE), "远程")
        check(session().activeEndpoint, "局域网")
        assertEquals("5G P2P", StreamProfile.routeBadge(Intent().putExtra("gc.p2p", true)))
    }

    @Test fun stabilityStepsCloneOnlyTheSessionAndKeepRouteAspectAndScale() {
        val original = Intent().putExtra("gc.gameId", "rally").putExtra("gc.hostId", "pc")
        val aspect = DisplayAspectMode.FULL_STRETCH
        StreamProfile.attachEndpoint(original, HostEndpoint.p2p(), 48984, P2pLinkMode.DIRECT, p2pIpv6 = true)
        StreamProfile.attach(original, QualityPreset.defaults.first().copy(fps = 90, bitrateMbps = 22, hdr = true), aspect)
        StreamProfile.attachTuning(original, StreamPerformanceConfig(hdr = HdrMode.ON, audioMode = StreamAudioMode.BOTH))
        var current = original
        for ((width, step) in listOf(
            1920 to StabilityStep(1080, 60, 14, "1080p 60Hz · 14M"),
            1600 to StabilityStep(900, 60, 10, "900p 60Hz · 10M"),
            1280 to StabilityStep(720, 60, 8, "720p 60Hz · 8M"),
        )) {
            assertEquals(step, StreamProfile.nextStabilityStep(current))
            val retry = requireNotNull(StreamProfile.buildSteppedDownIntent(current, device))
            assertNotSame(current, retry)
            assertEquals(step, StreamProfile.nextStabilityStep(current))
            assertArrayEquals(intArrayOf(width, step.height, 60, step.bitrateMbps, 0),
                retry.getIntArrayExtra("com.gameconnector.quality"))
            assertTrue(retry.getBooleanExtra("gc.reconnectAttempt", false))
            assertFalse(retry.getBooleanExtra("gc.forceHdr", true))
            assertEquals("IPv6 直连", StreamProfile.routeBadge(retry))
            assertEquals(47984, retry.getIntExtra(Game.EXTRA_HTTPS_PORT, 0))
            assertEquals("pc", retry.getStringExtra("gc.hostId"))
            assertEquals("rally", retry.getStringExtra("gc.gameId"))
            assertEquals(aspect.id, retry.getStringExtra("com.gameconnector.aspect_mode"))
            val prefs = PreferenceConfiguration()
            assertTrue(StreamProfile.apply(retry, prefs))
            assertEquals(PreferenceConfiguration.ScaleMode.STRETCH, prefs.videoScaleMode)
            assertEquals(PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS, prefs.framePacing)
            assertFalse(prefs.enableHdr)
            assertTrue(prefs.playHostAudio)
            current = retry
        }
        assertNull(StreamProfile.nextStabilityStep(current))
        assertNull(StreamProfile.buildSteppedDownIntent(current, device))
        assertFalse(original.hasExtra("gc.reconnectAttempt"))
        assertTrue(original.getBooleanExtra("gc.forceHdr", false))
        assertArrayEquals(intArrayOf(1920, 1080, 90, 22, 1), original.getIntArrayExtra("com.gameconnector.quality"))
    }

    @Test fun stepDownResolvesNativeAndLegacyWidthsAndHonorsEachIndependentThreshold() {
        val intent = Intent().putExtra("gc.p2p", true)
        fun width(w: Int, h: Int, fps: Int, bitrate: Int): Int {
            intent.putExtra("com.gameconnector.quality", intArrayOf(w, h, fps, bitrate, 0))
            return requireNotNull(StreamProfile.buildSteppedDownIntent(intent, device))
                .getIntArrayExtra("com.gameconnector.quality")!![0]
        }
        assertEquals(2400, width(2400, 1080, 90, 14))
        assertEquals(1920, width(1920, 1080, 60, 16))
        assertEquals(1920, width(2560, 1440, 60, 14))
        assertEquals(2000, width(2401, 1080, 60, 10))
        assertEquals(640, width(640, 2160, 60, 10))
        assertEquals(3840, width(3840, 360, 60, 15))
        intent.putExtra("com.gameconnector.aspect_mode", "unknown")
        assertEquals(1560, width(1560, 720, 60, 9))
        intent.putExtra("com.gameconnector.aspect_mode", DisplayAspectMode.NATIVE_WIDE.id)
        assertEquals(2352, width(1920, 1080, 60, 16))
        assertEquals(1960, width(1920, 1080, 60, 14))
        assertEquals(1568, width(1600, 900, 60, 10))
    }

    @Test fun lanAndMalformedStreamsCannotTriggerAStabilityReconnect() {
        val intent = Intent()
        fun unavailable() {
            assertNull(StreamProfile.nextStabilityStep(intent))
            assertNull(StreamProfile.buildSteppedDownIntent(intent, device))
        }
        StreamProfile.attachEndpoint(intent, HostEndpoint.p2p(), 47984)
        unavailable()
        for (q in listOf(intArrayOf(1920, 1080), intArrayOf(1920, 0, 60, 22, 0),
            intArrayOf(0, 1080, 60, 22, 0), intArrayOf(1920, 1080, 0, 22, 0),
            intArrayOf(1920, 1080, 60, 0, 0), intArrayOf(1920, 1080, 60, 22, 2))) {
            intent.putExtra("com.gameconnector.quality", q)
            unavailable()
        }
        StreamProfile.attachEndpoint(intent, session().activeEndpoint, 47984)
        StreamProfile.attach(intent, QualityPreset.defaults.first())
        unavailable()
    }

    @Test fun autoPacingOnlyAdjustsMinimumLatencyOnNonLanStreams() {
        val auto = StreamPerformanceConfig()
        fun pacing(kind: EndpointKind, config: StreamPerformanceConfig = auto,
                   mode: P2pLinkMode = P2pLinkMode.UNKNOWN, rtt: Double? = null,
                   jitter: Double? = null, loss: Double? = null) =
            StreamProfile.effectiveFramePacing(config, kind, mode, rtt, jitter, loss)
        for (choice in FramePacingMode.entries) {
            assertEquals(choice, pacing(EndpointKind.LAN, auto.copy(framePacing = choice), rtt = 120.0))
        }
        for (kind in EndpointKind.entries - EndpointKind.LAN) {
            assertEquals(FramePacingMode.SMOOTH, pacing(kind))
            assertEquals(FramePacingMode.BALANCED, pacing(kind, rtt = 35.0))
            assertEquals(FramePacingMode.BALANCED, pacing(kind, rtt = 35.0, jitter = 8.0, loss = .49))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, rtt = 35.01))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, rtt = 20.0, jitter = 8.01))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, rtt = 20.0, loss = .5))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, rtt = 75.0))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, jitter = 25.0))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, loss = 1.5))
            assertEquals(FramePacingMode.MIN_LATENCY, pacing(kind, auto.copy(autoMax = false), loss = 5.0))
            assertEquals(FramePacingMode.BALANCED, pacing(kind, auto.copy(framePacing = FramePacingMode.BALANCED), rtt = 90.0))
            assertEquals(FramePacingMode.SMOOTH, pacing(kind, auto.copy(framePacing = FramePacingMode.SMOOTH)))
        }
        assertEquals(FramePacingMode.SMOOTH, pacing(EndpointKind.P2P, mode = P2pLinkMode.RELAY, rtt = 5.0))
    }

    @Test fun streamIntentAppliesCodecPacingHdrAudioAndManualBitrate() {
        val default = StreamPerformanceConfig()
        val defaultSpec = default.aspect.resolve(default.resolve(device))
        assertEquals(2560, defaultSpec.width)
        assertEquals(1440, defaultSpec.height)
        assertEquals(144, defaultSpec.fps)
        assertEquals(120, defaultSpec.bitrateMbps)
        assertFalse(defaultSpec.hdr)
        val custom = default.copy(framePacing = FramePacingMode.SMOOTH, codec = StreamCodecMode.AV1,
            hdr = HdrMode.AUTO, autoBitrate = false, bitrateMbps = 190, audioMode = StreamAudioMode.BOTH)
        val intent = Intent()
        StreamProfile.attach(intent, custom.aspect.resolve(custom.resolve(device)), custom.aspect)
        StreamProfile.attachTuning(intent, custom)
        val preferences = PreferenceConfiguration()
        assertTrue(StreamProfile.apply(intent, preferences))
        assertEquals(PreferenceConfiguration.FormatOption.FORCE_AV1, preferences.videoFormat)
        assertEquals(PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS, preferences.framePacing)
        assertEquals(150000, preferences.bitrate)
        assertTrue(preferences.enableHdr)
        assertTrue(preferences.playHostAudio)
        assertFalse(custom.resolve(device.copy(hdr = false)).hdr)
        assertTrue(custom.copy(hdr = HdrMode.ON).resolve(device.copy(hdr = false)).hdr)
        assertEquals(15, custom.copy(bitrateMbps = 0).resolve(device).bitrateMbps)
    }

    @Test fun invalidTuningFallsBackToLegacyLaunchDefaults() {
        val intent = Intent().putExtra("gc.codec", "invalid").putExtra("gc.framePacing", "invalid")
        StreamProfile.attach(intent, QualityPreset.defaults.first())
        val preferences = PreferenceConfiguration()
        assertTrue(StreamProfile.apply(intent, preferences))
        assertEquals(PreferenceConfiguration.FormatOption.FORCE_HEVC, preferences.videoFormat)
        assertEquals(PreferenceConfiguration.FRAME_PACING_MIN_LATENCY, preferences.framePacing)
        assertFalse(preferences.playHostAudio)
    }

    @Test fun perGameProfilesPersistIndependentlyAndFallBackOnMissingOrBadData() {
        val context = RuntimeEnvironment.getApplication()
        val store = PerGameProfileStore(context)
        val global = GameProfile(performance = StreamPerformanceConfig(codec = StreamCodecMode.H264))
        store.save(null, global)
        assertEquals(global, store.read("unconfigured"))
        val profile = GameProfile(
            performance = StreamPerformanceConfig(false, 1080, 120, DisplayAspectMode.NATIVE_WIDE,
                FramePacingMode.BALANCED, StreamCodecMode.AV1, HdrMode.AUTO, false, 65, StreamAudioMode.BOTH),
            gyroMode = GyroMode.LT_HOLD, gyroSensitivity = 2.2f, gyroInvertX = true, gyroInvertY = true,
            gyroDeadzone = .08f, rumbleStrength = RumbleStrength.STRONG, forcePhoneRumble = true,
            stickCurve = StickCurve.PRECISION, physicalDeadzone = .19, swapNintendoButtons = true,
            gamepadOpacity = 42, viewScope = StreamViewScope.entries.last()
        )
        store.save("gameA", profile)
        val recreated = PerGameProfileStore(context)
        assertEquals(profile, recreated.read("gameA"))
        assertEquals(global, recreated.read("gameB"))
        context.getSharedPreferences("gc.gameProfiles.v1", 0).edit().putString("game:gameA", "{invalid").apply()
        assertEquals(global, recreated.read("gameA"))
    }
}
