package com.gameconnector.gamepad

import com.limelight.nvstream.jni.MoonBridge
import kotlin.math.roundToInt

data class PadFrame(val buttons: Int = 0, val lt: Int = 0, val rt: Int = 0,
                    val left: Point = Point.ZERO, val right: Point = Point.ZERO) {
    fun merged(other: PadFrame) = PadFrame(buttons or other.buttons, maxOf(lt, other.lt), maxOf(rt, other.rt),
        if (left.length >= other.left.length) left else other.left,
        if (right.length >= other.right.length) right else other.right)
    companion object { val ZERO = PadFrame() }
}

/** Player one may be shared by Artemis and the overlay. Keep the original controller
 * numbering, trigger precision, other players' mask and rumble path intact. */
class GamepadOutput(private val send: (Short, Short, PadFrame) -> Unit = { player, mask, frame ->
    fun axis(v: Double) = (v * 32767).roundToInt().coerceIn(-32768, 32767).toShort()
    MoonBridge.sendMultiControllerInput(player, mask, frame.buttons, frame.lt.toByte(), frame.rt.toByte(),
        axis(frame.left.x), axis(frame.left.y), axis(frame.right.x), axis(frame.right.y))
}) {
    @Volatile var profile: GameProfile? = null
    private var gyroX = 0f
    private var gyroY = 0f
    private var stickX = 0.0
    private var stickY = 0.0
    private var baseFrame = PadFrame.ZERO

    @Synchronized fun leftTrigger(): Int = maxOf(physical.lt, virtual.lt)

    @Synchronized fun gyro(x: Float, y: Float) {
        if (!enabled || mouse?.active == true || (gyroX == x && gyroY == y)) return
        gyroX = x
        gyroY = y
        // Sensor callbacks update primitive axes directly, without allocating a Point or PadFrame.
        sendGyroFrame()
    }

    private fun sendGyroFrame() {
        MoonBridge.sendMultiControllerInput(0, activeMask, baseFrame.buttons,
            baseFrame.lt.toByte(), baseFrame.rt.toByte(),
            axis(baseFrame.left.x), axis(baseFrame.left.y), axis(stickX + gyroX), axis(stickY + gyroY))
    }

    private fun axis(value: Double): Short = (value.coerceIn(-1.0, 1.0) * 32767).roundToInt().toShort()

    var mouse: GamepadMouseController? = null

    @Synchronized fun mouseMode(value: Boolean) {
        if (mouse == null || mouse?.active == value) return
        if (value) {
            send(0, activeMask, PadFrame.ZERO)
            for (index in 1..15) if (activeMask.toInt() and (1 shl index) != 0)
                send(index.toShort(), activeMask, PadFrame.ZERO)
        }
        gyroX = 0f
        gyroY = 0f
        sent = PadFrame.ZERO
        mouse?.setMode(value)
        if (!enabled) mouse?.pause()
    }

    private var enabled = false
    private var physical = PadFrame.ZERO
    private var virtual = PadFrame.ZERO
    @Volatile var lastInputWasTouch = true
        private set
    private var activeMask: Short = 1
    private var sent = PadFrame.ZERO
    private var previousMask: Short = 0
    private var mode = InputMode.VIRTUAL_ONLY

    @Synchronized fun switchTo(next: InputMode) {
        if (mode == next) return
        // ControllerHandler may have just sent a zero device mask on unplug.
        // Reattach player one and drop stale physical state even if no input follows.
        if (next == InputMode.VIRTUAL_ONLY || mode == InputMode.PHYSICAL_ACTIVE) {
            activeMask = (activeMask.toInt() or 1).toShort()
            physical = PadFrame.ZERO
            if (enabled) emit(true)
        }
        mode = next
    }

    @Synchronized fun passThrough(mask: Short): Boolean {
        if (mouse != null || !enabled || mode != InputMode.PHYSICAL_ACTIVE) return false
        activeMask = mask
        return true
    }

    @Synchronized fun enable(value: Boolean) {
        if (enabled && !value) {
            reset()
            for (index in 1..15) if (activeMask.toInt() and (1 shl index) != 0)
                send(index.toShort(), activeMask, PadFrame.ZERO)
        }
        if (enabled != value) {
            if (value) mouse?.resume() else mouse?.pause()
        }
        enabled = value
    }

    @Synchronized fun reset() {
        virtual = PadFrame.ZERO
        physical = PadFrame.ZERO
        gyroX = 0f
        gyroY = 0f
        if (enabled) emit(true)
    }

    @Synchronized fun virtual(frame: PadFrame) {
        if (!enabled) return
        if (frame != PadFrame.ZERO) lastInputWasTouch = true
        virtual = frame
        emit()
    }

    @Synchronized fun physical(player: Short, mask: Short, buttons: Int, lt: Byte, rt: Byte,
                               lx: Short, ly: Short, rx: Short, ry: Short) {
        if (!enabled) return
        activeMask = (mask.toInt() or 1).toShort()
        val tuning = profile
        val left = Point(lx / 32767.0, ly / 32767.0)
        val right = Point(rx / 32767.0, ry / 32767.0)
        val frame = PadFrame(if (tuning?.swapNintendoButtons == true) NintendoSwap.apply(buttons) else buttons,
            lt.toInt() and 255, rt.toInt() and 255,
            tuning?.stickCurve?.apply(left, tuning.physicalDeadzone) ?: left,
            tuning?.stickCurve?.apply(right, tuning.physicalDeadzone) ?: right)
        if (player.toInt() != 0) {
            if (mouse?.active != true) send(player, activeMask, frame)
        } else {
            if (frame != PadFrame.ZERO) lastInputWasTouch = false
            physical = frame
            emit()
        }
    }

    private fun emit(force: Boolean = false) {
        val merged = when {
            physical == PadFrame.ZERO -> virtual
            virtual == PadFrame.ZERO -> physical
            else -> physical.merged(virtual)
        }
        baseFrame = merged
        stickX = merged.right.x
        stickY = merged.right.y
        if (mouse?.accept(merged) == true) {
            if (sent != PadFrame.ZERO) send(0, activeMask, PadFrame.ZERO)
            sent = PadFrame.ZERO
            return
        }
        if (force || sent != merged || previousMask != activeMask) {
            if (gyroX != 0f || gyroY != 0f) sendGyroFrame() else send(0, activeMask, merged)
            sent = merged
            previousMask = activeMask
        }
    }
}
