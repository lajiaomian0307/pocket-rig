package com.gameconnector.gamepad

/** Routes physical button edges before Nintendo remapping or mouse conversion. */
class ControllerChordRouter {
    enum class Button { BACK, START, LB, RB, A, X, Y, UP, DOWN, GUIDE }
    enum class Action { SCREENSHOT, MOUSE, GAME_MENU, RADIAL, VOLUME_UP, VOLUME_DOWN, DRAWER }
    data class Route(val consume: Boolean, val replayBack: Boolean = false, val action: Action? = null)

    private val held = java.util.EnumSet.noneOf(Button::class.java)
    private val captured = java.util.EnumSet.noneOf(Button::class.java)
    private var pendingBack = false

    fun key(button: Button, down: Boolean): Route {
        if (!down) {
            held.remove(button)
            if (captured.remove(button)) return Route(true)
            if (button == Button.BACK && pendingBack) {
                pendingBack = false
                return Route(true, replayBack = true)
            }
            return Route(false)
        }
        if (!held.add(button)) return Route(button in captured || (button == Button.BACK && pendingBack))
        if (button == Button.BACK && Button.START !in held) {
            pendingBack = true
            return Route(true)
        }
        val action = when {
            button == Button.START && Button.LB in held && Button.RB in held -> Action.DRAWER
            pendingBack && button != Button.START -> when (button) {
                Button.A -> Action.SCREENSHOT
                Button.X -> Action.MOUSE
                Button.Y -> Action.GAME_MENU
                Button.RB -> Action.RADIAL
                Button.UP -> Action.VOLUME_UP
                Button.DOWN -> Action.VOLUME_DOWN
                else -> null
            }
            else -> null
        }
        if (action != null) {
            captured.add(button)
            if (pendingBack) captured.add(Button.BACK)
            pendingBack = false
            return Route(true, action = action)
        }
        if (button == Button.START && pendingBack) {
            pendingBack = false
            return Route(false, replayBack = true)
        }
        return Route(false)
    }

    fun guideHeld(): Action? {
        if (Button.GUIDE !in held || !captured.add(Button.GUIDE)) return null
        return Action.DRAWER
    }
}
