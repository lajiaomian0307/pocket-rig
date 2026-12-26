package com.gameconnector.gamepad

import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

enum class InputMode { VIRTUAL_ONLY, PHYSICAL_ACTIVE, HYBRID }

class InputModeArbiter(private val changed: (InputMode) -> Unit) : InputManager.InputDeviceListener {
    private var manager: InputManager? = null
    private var physical = false
    var mode = InputMode.VIRTUAL_ONLY
        private set
    var autoHide = true
        set(value) { field = value; update(physical) }

    fun start(input: InputManager) {
        if (manager != null) return
        manager = input
        input.registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
        scan()
    }
    fun stop() {
        manager?.unregisterInputDeviceListener(this)
        manager = null
    }
    fun scan() {
        val input = manager ?: return
        update(input.inputDeviceIds.any { isPhysicalGamepad(input.getInputDevice(it)) })
    }
    override fun onInputDeviceAdded(deviceId: Int) = scan()
    override fun onInputDeviceRemoved(deviceId: Int) = scan()
    override fun onInputDeviceChanged(deviceId: Int) = scan()

    internal fun update(present: Boolean) {
        physical = present
        val next = when {
            !present -> InputMode.VIRTUAL_ONLY
            autoHide -> InputMode.PHYSICAL_ACTIVE
            else -> InputMode.HYBRID
        }
        if (next != mode) {
            mode = next
            changed(next)
        }
    }

    companion object {
        private val keys = intArrayOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_L1,
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR)
        private val sticks = setOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z,
            MotionEvent.AXIS_RZ, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        private fun padSource(source: Int) = (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

        internal fun qualifies(sources: Int, virtual: Boolean, hasKeys: Boolean, hasAxis: Boolean) =
            !virtual && padSource(sources) && (hasKeys || hasAxis)

        fun isPhysicalGamepad(device: InputDevice?): Boolean {
            if (device == null || device.isVirtual || !padSource(device.sources)) return false
            val axis = device.motionRanges.any { it.axis in sticks && it.range > 0 && padSource(it.source) }
            return qualifies(device.sources, device.isVirtual, runCatching {
                device.hasKeys(*keys).any { it }
            }.getOrDefault(false), axis)
        }
    }
}
