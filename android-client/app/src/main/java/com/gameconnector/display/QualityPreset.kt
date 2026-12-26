package com.gameconnector.display

import com.gameconnector.companion.flag
import com.gameconnector.companion.number
import com.gameconnector.companion.string
import com.google.gson.JsonArray

data class QualityPreset(val id: String, val name: String, val width: Int, val height: Int,
                         val fps: Int, val bitrateMbps: Int, val hdr: Boolean) {
    val details get() = "$width × $height  ·  $fps FPS  ·  $bitrateMbps Mbps  ·  HEVC" +
        if (hdr) " 10-bit HDR" else ""
    companion object {
        val defaults = listOf(
            QualityPreset("gt8_pro_competitive", "GT8 Pro 竞技", 2352, 1080, 144, 55, false),
            QualityPreset("gt8_pro_native", "GT8 Pro 2K 满血原画", 3136, 1440, 120, 80, true),
            QualityPreset("gt8_pro_eco", "GT8 Pro 稳帧省电", 1960, 900, 60, 25, false)
        )

        fun isGt8(vararg identifiers: String) = identifiers.any {
            val normalized = it.lowercase().replace(Regex("[\\s_-]"), "")
            normalized == "rmx5210" || normalized == "rmx5200" || normalized.contains("gt8pro")
        }

        fun fromHub(items: JsonArray): List<QualityPreset> = defaults.map { fallback ->
            runCatching {
                val row = items.first { it.asJsonObject.get("id")?.asString == fallback.id }.asJsonObject
                require(row.string("codec") == "HEVC" && row.number("bitDepth") in setOf(8, 10))
                val preset = QualityPreset(fallback.id, row.string("name"), row.number("width"),
                    row.number("height"), row.number("fps"), row.number("bitrateMbps"), row.flag("hdr"))
                require(preset.width in 640..3840 && preset.height in 360..2160 && preset.fps in 30..165)
                require(preset.bitrateMbps in 5..150 && (!preset.hdr || row.number("bitDepth") == 10))
                preset
            }.getOrDefault(fallback)
        }
    }
}
