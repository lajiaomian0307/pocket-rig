package com.gameconnector.gamepad

import android.content.Context
import com.gameconnector.display.StreamPerformanceConfig
import com.gameconnector.display.StreamViewScope
import com.google.gson.Gson

data class GameProfile(
    val performance: StreamPerformanceConfig = StreamPerformanceConfig(),
    val gyroMode: GyroMode = GyroMode.OFF,
    val gyroSensitivity: Float = 1f,
    val gyroInvertX: Boolean = false,
    val gyroInvertY: Boolean = false,
    val gyroDeadzone: Float = .035f,
    val rumbleStrength: RumbleStrength = RumbleStrength.MEDIUM,
    val forcePhoneRumble: Boolean = false,
    val stickCurve: StickCurve = StickCurve.LINEAR,
    val physicalDeadzone: Double = .10,
    val swapNintendoButtons: Boolean = false,
    val gamepadOpacity: Int = 100,
    val viewScope: StreamViewScope = StreamViewScope.GAME_ONLY,
)

class PerGameProfileStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("gc.gameProfiles.v1", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun read(gameId: String?): GameProfile {
        if (gameId != null) decode("game:$gameId")?.let { return it }
        val performance = StreamPerformanceConfig.read(context)
        return decode("global")?.copy(performance = performance) ?: GameProfile(
            performance = performance,
            viewScope = StreamViewScope.read(context.getSharedPreferences("gc.stream.input", Context.MODE_PRIVATE))
        )
    }

    fun save(gameId: String?, profile: GameProfile) {
        if (gameId == null) profile.performance.save(context)
        prefs.edit().putString(if (gameId == null) "global" else "game:$gameId", gson.toJson(profile)).apply()
    }

    private fun decode(key: String): GameProfile? = runCatching {
        val raw = prefs.getString(key, null) ?: return null
        val parsed = gson.fromJson(raw, GameProfile::class.java) ?: return null
        // Reject an invalid saved record and use the global defaults.
        require(gson.toJsonTree(parsed).asJsonObject.size() == FIELD_COUNT)
        require(parsed.gyroSensitivity in .5f..3f && parsed.gyroDeadzone in 0f..0.25f &&
            parsed.physicalDeadzone in 0.0..0.30 && parsed.gamepadOpacity in 10..100)
        parsed
    }.getOrNull()

    private companion object { const val FIELD_COUNT = 13 }
}
