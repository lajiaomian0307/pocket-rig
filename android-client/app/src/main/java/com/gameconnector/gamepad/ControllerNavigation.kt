package com.gameconnector.gamepad

import android.graphics.Color
import android.graphics.drawable.StateListDrawable
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import com.gameconnector.ui.ConnectorDesign
import com.google.android.material.button.MaterialButton
import kotlin.math.abs

object ControllerNavigation {
    @JvmStatic fun isPad(event: KeyEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            (event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.isFromSource(InputDevice.SOURCE_DPAD)) &&
            event.device?.supportsSource(InputDevice.SOURCE_GAMEPAD) == true

    fun focusable(view: View) {
        view.isFocusable = true
        view.foreground = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ConnectorDesign.focusRingDrawable(
                view.context, ConnectorDesign.ACCENT_BLUE
            ).apply {
                if (view is MaterialButton || view is ImageButton) cornerRadius = ConnectorDesign.dp(view.context, 999).toFloat()
            })
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
    }

    fun prepare(root: View) {
        if (root.isClickable && root.isEnabled && root.visibility == View.VISIBLE) focusable(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) prepare(root.getChildAt(i))
    }

    fun move(root: ViewGroup, direction: Int): Boolean {
        val current = root.findFocus()
        val next = if (current == null || current === root) root.getFocusables(direction).firstOrNull { it !== root }
            else android.view.FocusFinder.getInstance().findNextFocus(root, current, direction)
        return next?.requestFocus() == true
    }

    fun direction(key: Int) = when (key) {
        KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
        else -> 0
    }

    class Stick {
        private var previous = 0
        fun direction(event: MotionEvent): Int {
            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val x = if (hatX != 0f) hatX else event.getAxisValue(MotionEvent.AXIS_X)
            val y = if (hatY != 0f) hatY else event.getAxisValue(MotionEvent.AXIS_Y)
            val next = when {
                maxOf(abs(x), abs(y)) < .55f -> 0
                abs(y) > abs(x) -> if (y < 0) View.FOCUS_UP else View.FOCUS_DOWN
                else -> if (x < 0) View.FOCUS_LEFT else View.FOCUS_RIGHT
            }
            val result = if (next == previous) 0 else next
            previous = next
            return result
        }
    }
}
