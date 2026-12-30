package com.gameconnector

import org.junit.Assert.*
import org.junit.Test
import com.gameconnector.display.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeviceCapabilitiesTest {
    @Test fun supportedRatesAndNativeSize() {
        val slow = DeviceCapabilities(1280, 720, DeviceCapabilities.rates(listOf(59.94f, 60f)))
        assertEquals(listOf(60), slow.supportedRefreshRates)
        assertEquals(60, StreamPerformanceConfig(false, 1440, 144).resolve(slow).fps)
        assertEquals(listOf(720), slow.heights)
        val gt = DeviceCapabilities(3136, 1440, DeviceCapabilities.rates(listOf(144f, 90f, 60f, 120f)))
        assertEquals(listOf(60, 90, 120, 144), gt.supportedRefreshRates)
        assertEquals(listOf(720, 900, 1080, 1440), gt.heights)
        val auto = StreamPerformanceConfig().resolve(gt)
        assertEquals(144, auto.fps)
        assertEquals(1440, auto.height)
        assertEquals(2560, DisplayAspectMode.DEFAULT.resolve(auto).width)
        assertEquals(3136, DisplayAspectMode.NATIVE_WIDE.resolve(auto).width)
        assertEquals(120, auto.bitrateMbps)
        assertFalse(auto.hdr)
        for (height in gt.heights) for (fps in gt.supportedRefreshRates) {
            val tier = StreamPerformanceConfig(false, height, fps).resolve(gt)
            assertEquals(height, tier.height)
            assertEquals(fps, tier.fps)
        }
        assertEquals(1440, StreamPerformanceConfig(false, 2160, 240).resolve(gt).height)
        val manual = StreamPerformanceConfig(false, 1440, 120, DisplayAspectMode.NATIVE_WIDE).resolve(gt)
        assertEquals(3136, manual.width)
        assertEquals(120, manual.fps)
    }

    @Test fun oversizeTiersAndOddNativeHeightsStayInsideThePanelLimits() {
        val device = DeviceCapabilities(2340, 1079, listOf(60, 90))
        for (auto in listOf(true, false)) {
            val config = StreamPerformanceConfig(auto, 1440, 144)
            val target = config.aspect.resolve(config.resolve(device))
            assertEquals(1078, target.height)
            assertEquals(90, target.fps)
            assertEquals(0, target.width % 2)
        }
    }

    @Test fun preferencesRoundTrip() {
        val app = RuntimeEnvironment.getApplication()
        for (config in listOf(StreamPerformanceConfig(false, 900, 90, DisplayAspectMode.RATIO_16_9), StreamPerformanceConfig())) {
            config.save(app)
            assertEquals(config, StreamPerformanceConfig.read(app))
        }
    }
}
