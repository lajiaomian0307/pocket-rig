package com.gameconnector

import android.content.Intent
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.display.*
import com.gameconnector.gamepad.*
import com.limelight.Game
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
        assertEquals(35000, config.bitrate)
        assertEquals(35000, config.meteredBitrate)
        StreamProfile.attachEndpoint(retry, session().activeEndpoint, 48984)
        assertFalse(StreamProfile.usesP2p(retry))
        assertEquals(48984, retry.getIntExtra(Game.EXTRA_HTTPS_PORT, 0))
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
