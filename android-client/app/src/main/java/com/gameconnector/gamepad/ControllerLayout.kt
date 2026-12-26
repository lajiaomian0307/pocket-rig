package com.gameconnector.gamepad

import android.content.Context
import androidx.annotation.Keep
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser

@Keep enum class Kind { JOYSTICK, DPAD, BUTTON, TOUCH_LOOK_PAD, MACRO_BUTTON }
@Keep enum class Press { MOMENTARY, TOGGLE, TURBO }

@Keep data class PadSettings(
    val globalOpacity: Double = .65,
    val autoHideOnPhysicalGamepad: Boolean = true,
    val hapticFeedback: Boolean = true,
    val leftStickDeadzone: Double = .12,
    val rightStickDeadzone: Double = .10,
    val touchLookSensitivity: Double = 1.0
)

@Keep data class Control(
    val id: String, val type: Kind, val x: Double, val y: Double,
    val binding: String? = null, val bindings: List<String>? = null, val label: String? = null,
    val pressBinding: String? = null, val radius: Double? = null,
    val width: Double? = null, val height: Double? = null, val opacity: Double? = null,
    val floating: Boolean? = null, val sensitivity: Double? = null, val mode: Press? = null
) {
    val isPad get() = type == Kind.TOUCH_LOOK_PAD
    val title get() = label ?: bindings?.joinToString("+") ?: when (binding) {
        "LEFT_STICK" -> "L"
        "RIGHT_STICK" -> if (isPad) "视角" else "R"
        else -> binding.orEmpty()
    }
}

@Keep data class ControllerLayout(
    val layoutId: String, val gameId: String, val name: String, val updatedAt: Long,
    val settings: PadSettings, val controls: List<Control>, val version: Int = 1
)

object LayoutCodec {
    private val gson = Gson()
    val id = Regex("[a-zA-Z0-9_-]{1,100}")

    fun encode(value: ControllerLayout): JsonObject {
        require(id.matches(value.layoutId) && id.matches(value.gameId) && value.name.isNotEmpty())
        require(value.version == 1 && value.updatedAt >= 0)
        with(value.settings) {
            require(globalOpacity in 0.0..1.0 && leftStickDeadzone in 0.0..1.0 &&
                rightStickDeadzone in 0.0..1.0 && touchLookSensitivity > 0)
        }
        val seen = hashSetOf<String>()
        require(value.controls.isNotEmpty())
        value.controls.forEach { c ->
            requireNotNull(c.type)
            require(id.matches(c.id) && seen.add(c.id))
            require(c.x in 0.0..1.0 && c.y in 0.0..1.0)
            require(c.opacity == null || c.opacity in 0.0..1.0)
            require(c.sensitivity == null || c.sensitivity > 0)
            require(listOfNotNull(c.radius, c.width, c.height).all { it > 0 && it <= 1 })
            require(listOfNotNull(c.binding, c.label, c.pressBinding).all { it.isNotEmpty() })
            if (c.isPad) require(c.width != null && c.height != null) else require(c.radius != null)
            if (c.type == Kind.MACRO_BUTTON) require(c.bindings != null) else require(c.binding != null)
            c.bindings?.let { require(it.size >= 2 && it.distinct().size == it.size && it.all(String::isNotEmpty)) }
        }
        return gson.toJsonTree(value).asJsonObject
    }

    fun decode(json: JsonObject): ControllerLayout {
        // Compare the typed round trip so Gson cannot silently coerce a string,
        // synthesize missing required fields, or discard unrecognized fields.
        return try {
            gson.fromJson(json, ControllerLayout::class.java).also { require(encode(it) == json) }
        } catch (_: RuntimeException) { throw IllegalArgumentException("手柄布局与协议不兼容") }
    }
}

class LayoutTemplates(json: String) {
    val all = JsonParser.parseString(json).asJsonArray.map { LayoutCodec.decode(it.asJsonObject) }
    fun forGame(gameId: String, layoutId: String?, revision: Long = 0) =
        (all.firstOrNull { it.layoutId == layoutId } ?: all.first()).copy(gameId = gameId, updatedAt = revision)

    companion object {
        fun read(context: Context) = context.assets.open("gameconnector-presets.json")
            .bufferedReader().use { LayoutTemplates(it.readText()) }
    }
}
