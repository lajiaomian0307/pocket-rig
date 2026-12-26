package com.gameconnector.gamepad

import android.content.SharedPreferences

enum class StreamInputMode(val label: String, val hint: String) {
    GAME_HYBRID("全能直点", "虚拟/实体手柄畅玩 · 点空白处可直接操控游戏与插件设置"),
    GAMEPAD_LOCKED("纯手柄锁", "仅响应虚拟与实体手柄，屏蔽空白处触控"),
    GAMEPAD_MOUSE("手柄鼠标", "左摇杆移动 · A 左键 · B 右键 · X 软键盘 · Back + Start 长按 800ms 切换");

    fun blocks(y: Float, height: Int) = this != GAME_HYBRID || isBlockedEdgeTouch(y, height)

    companion object {
        @JvmStatic fun isBlockedEdgeTouch(y: Float, height: Int) =
            height <= 0 || y < height * .045f || y >= height * .955f
    }
}

class StreamModes(private val prefs: SharedPreferences) {
    private fun read(key: String) = StreamInputMode.values().firstOrNull { it.name == prefs.getString(key, null) }
        ?: StreamInputMode.GAME_HYBRID
    var current = read("mode")
        private set
    private var previous = read("previous").takeUnless { it == StreamInputMode.GAMEPAD_MOUSE }
        ?: StreamInputMode.GAME_HYBRID
    var handleEnabled: Boolean
        get() = prefs.getBoolean("handle", true)
        set(value) { prefs.edit().putBoolean("handle", value).apply() }

    fun select(mode: StreamInputMode) {
        current = mode
        if (mode != StreamInputMode.GAMEPAD_MOUSE) previous = mode
        prefs.edit().putString("mode", mode.name).putString("previous", previous.name).apply()
    }

    fun mouse(active: Boolean) {
        if (active != (current == StreamInputMode.GAMEPAD_MOUSE))
            select(if (active) StreamInputMode.GAMEPAD_MOUSE else previous)
    }
}
