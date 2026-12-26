package com.gameconnector

import android.content.Intent
import com.gameconnector.display.DisplayAspectMode
import com.gameconnector.display.QualityPreset
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import com.gameconnector.display.StreamProfile
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.preferences.PreferenceConfiguration.ScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DisplayAspectModeTest {
    private val competitive = QualityPreset.defaults[0] // 2352x1080 @ 144
    private val native2k = QualityPreset.defaults[1]    // 3136x1440 @ 120 HDR
    private val eco = QualityPreset.defaults[2]         // 1960x900  @ 60

    @Test fun ratio16By9ResolvesStandard16By9AndFitAcrossAllGt8ProTiers() {
        val specs = QualityPreset.defaults.map { DisplayAspectMode.RATIO_16_9.resolve(it) }
        assertEquals(
            listOf("1920x1080:FIT", "2560x1440:FIT", "1600x900:FIT"),
            specs.map { "${it.width}x${it.height}:${it.scaleMode}" }
        )
        assertEquals(listOf(144, 120, 60), specs.map { it.fps })
        assertEquals(listOf(false, true, false), specs.map { it.hdr })
    }

    @Test fun fullStretchUsesStandard16By9VirtualDisplayWithClientStretchToEliminateBlackBars() {
        val specs = QualityPreset.defaults.map { DisplayAspectMode.FULL_STRETCH.resolve(it) }
        assertEquals(
            listOf("1920x1080:STRETCH", "2560x1440:STRETCH", "1600x900:STRETCH"),
            specs.map { "${it.width}x${it.height}:${it.scaleMode}" }
        )
        assertTrue(DisplayAspectMode.FULL_STRETCH.describeFor(competitive).contains("1920 × 1080"))
    }

    @Test fun nativeWidePreservesGt8ProUltrawideDimensionsAndFitScaling() {
        val specs = QualityPreset.defaults.map { DisplayAspectMode.NATIVE_WIDE.resolve(it) }
        assertEquals(
            listOf("2352x1080:FIT", "3136x1440:FIT", "1960x900:FIT"),
            specs.map { "${it.width}x${it.height}:${it.scaleMode}" }
        )
    }

    @Test fun streamProfileAppliesAspectResolutionAndScaleModeCleanly() {
        for ((mode, preset, expected) in listOf(
            Triple(DisplayAspectMode.RATIO_16_9, competitive, Triple(1920, 1080, ScaleMode.FIT)),
            Triple(DisplayAspectMode.FULL_STRETCH, native2k, Triple(2560, 1440, ScaleMode.STRETCH)),
            Triple(DisplayAspectMode.NATIVE_WIDE, eco, Triple(1960, 900, ScaleMode.FIT)),
        )) {
            val intent = Intent()
            StreamProfile.attach(intent, preset, mode)
            val cfg = PreferenceConfiguration()
            assertTrue(StreamProfile.apply(intent, cfg))
            assertEquals(expected.first, cfg.width)
            assertEquals(expected.second, cfg.height)
            assertEquals(expected.third, cfg.videoScaleMode)
        }
    }

    @Test fun combinesBasePaddingAndSystemCutoutInsetsWithoutNegativeValues() {
        val combined = SafeAreaInsetsHelper.combineBaseAndSystemInsets(
            base = Margins(20, 14, 20, 26),
            systemBarsAndCutout = Margins(0, 96, 0, 44)
        )
        assertEquals(Margins(20, 110, 20, 70), combined)
    }
}
