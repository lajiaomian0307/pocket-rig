package com.gameconnector

import com.gameconnector.display.DisplayRefreshLocker
import com.gameconnector.display.DisplayRefreshLocker.Mode
import com.gameconnector.display.QualityPreset
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class DisplayTest {
    @Test fun modelAndOfflineTiers() {
        listOf("真我 GT8 Pro", "realme GT 8 Pro", "RMX5210").forEach { assertTrue(QualityPreset.isGt8(it)) }
        assertFalse(QualityPreset.isGt8("Realme GT8"))
        assertEquals(listOf("2352x1080@144/55", "3136x1440@120/80", "1960x900@60/25"),
            QualityPreset.defaults.map { "${it.width}x${it.height}@${it.fps}/${it.bitrateMbps}" })
        assertTrue(QualityPreset.defaults[1].hdr)
        assertTrue(QualityPreset.defaults.all { it.details.contains("HEVC") })
    }
    @Test fun importsValidOverridesAndRejectsInvalidHdr() {
        val remote = JsonParser.parseString("""[
            {"id":"gt8_pro_competitive","name":"竞技","width":2352,"height":1080,"fps":144,"bitrateMbps":56,"codec":"HEVC","bitDepth":10,"hdr":false},
            {"id":"gt8_pro_native","name":"坏数据","width":3136,"height":1440,"fps":120,"bitrateMbps":80,"codec":"HEVC","bitDepth":8,"hdr":true}
        ]""").asJsonArray
        val options = QualityPreset.fromHub(remote)
        assertEquals(56, options[0].bitrateMbps)
        assertEquals(QualityPreset.defaults.drop(1), options.drop(1))
    }

    @Test fun picksExactRefreshBeforeFallbackAndKeepsNativeDimensions() {
        val modes = listOf(Mode(1, 1440, 3136, 60f), Mode(2, 1440, 3136, 120f),
            Mode(3, 1080, 2352, 144f), Mode(4, 1440, 3136, 143.98f))
        fun pick(fps: Float, count: Int) = DisplayRefreshLocker.choose(modes.take(count), 1440, 3136, fps)?.id
        assertEquals(4, pick(144f, 4))
        assertEquals(3, pick(144f, 3))
        assertEquals(2, pick(144f, 2))
        assertEquals(2, pick(120f, 4))
        assertEquals(1, pick(60f, 4))
        assertNull(pick(144f, 0))
    }

    @Test fun appliesAsymmetricCutoutAndCornersOnce() {
        val result = SafeAreaInsetsHelper.calculate(Margins(131, 8, 0, 0), 85, 82, 76, 101, 8)
        assertEquals(Margins(139, 93, 109, 109), result)
        val none = Margins(0, 0, 0, 0)
        assertEquals(none, SafeAreaInsetsHelper.calculate(none, 0, 0, 0, 0, 0))
    }
}
