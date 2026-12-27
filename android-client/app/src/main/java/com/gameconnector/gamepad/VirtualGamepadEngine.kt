package com.gameconnector.gamepad

import com.limelight.nvstream.input.ControllerPacket.*
import kotlin.math.*

object Bindings {
    val flags = linkedMapOf("A" to A_FLAG, "B" to B_FLAG, "X" to X_FLAG, "Y" to Y_FLAG,
        "LB" to LB_FLAG, "RB" to RB_FLAG, "LT" to 0, "RT" to 0, "START" to PLAY_FLAG,
        "BACK" to BACK_FLAG, "HOME" to SPECIAL_BUTTON_FLAG, "L3" to LS_CLK_FLAG, "R3" to RS_CLK_FLAG)
    private val eight = intArrayOf(RIGHT_FLAG, RIGHT_FLAG or UP_FLAG, UP_FLAG, UP_FLAG or LEFT_FLAG,
        LEFT_FLAG, LEFT_FLAG or DOWN_FLAG, DOWN_FLAG, DOWN_FLAG or RIGHT_FLAG)
    fun dpad(x: Double, y: Double): Int {
        if (hypot(x, y) < .18) return 0
        return eight[(atan2(y,x) * 4 / PI).roundToInt() and 7]
    }
}

/** Main thread state. Each pointer owns its initial control until lifted, even
 * when it crosses another button or Android compacts the pointer index array. */
class VirtualGamepadEngine(val layout: ControllerLayout, val area: SafeArea,
                           private val haptic: () -> Unit = {}, private val send: (PadFrame) -> Unit) {
    class Contact(val shape: Shape, val center: Point, val start: Long, val press: Boolean,
                  var x: Double, var y: Double) {
        var last = start
        var vector = Point.ZERO
        var direction = 0
        var tap = true
    }
    val shapes = area.shapes(layout)
    private val fingers = linkedMapOf<Int, Contact>()
    private val toggles = mutableSetOf<String>()
    private val taps = mutableMapOf<String, Pair<Long, Point>>()
    var stickCurve = StickCurve.LINEAR
    var frame = PadFrame.ZERO
        private set
    private var now = 0L
    val ticking get() = fingers.values.any {
        val c = it.shape.control
        c.mode == Press.TURBO || c.isPad && it.vector != Point.ZERO
    }

    fun contact(id: String) = fingers.values.firstOrNull { it.shape.control.id == id }
    fun active(c: Control): Boolean {
        if (c.mode == Press.TOGGLE) return c.id in toggles
        val held = contact(c.id) ?: return false
        return c.mode != Press.TURBO || (now - held.start) / 65 % 2 == 0L
    }

    fun down(pointer: Int, x: Double, y: Double, time: Long): Boolean {
        if (pointer in fingers) return false
        val shape = shapes.lastOrNull { it.hit(x, y) } ?: return false
        val c = shape.control
        if (contact(c.id) != null) return false
        val center = if (c.type == Kind.JOYSTICK && c.floating == true) Point(x,y) else shape.origin
        val tap = taps.remove(c.id)
        val press = c.pressBinding != null && tap != null && time - tap.first in 0..280 &&
            hypot(tap.second.x - x, tap.second.y - y) <= shape.r
        val finger = Contact(shape, center, time, press, x, y)
        fingers[pointer] = finger
        if (c.type == Kind.BUTTON || c.type == Kind.MACRO_BUTTON) {
            if (c.mode == Press.TOGGLE && !toggles.add(c.id)) toggles.remove(c.id)
            if (layout.settings.hapticFeedback) haptic()
        } else if (press && layout.settings.hapticFeedback) haptic()
        move(pointer, x, y, time)
        tick(time)
        return true
    }

    // Batch all pointers in ACTION_MOVE before publishing a single combined frame.
    fun move(pointer: Int, x: Double, y: Double, time: Long) {
        val f = fingers[pointer] ?: return
        val c = f.shape.control
        when (c.type) {
            Kind.JOYSTICK -> {
                val offset = Point((x - f.center.x) / f.shape.r, (f.center.y - y) / f.shape.r)
                if (offset.length > .45) f.tap = false
                val dz = if (c.binding == "LEFT_STICK") layout.settings.leftStickDeadzone
                    else layout.settings.rightStickDeadzone
                f.vector = offset.radial(dz)
            }
            Kind.DPAD -> f.direction = Bindings.dpad((x-f.center.x)/f.shape.r, (f.center.y-y)/f.shape.r)
            Kind.TOUCH_LOOK_PAD -> {
                if (f.x == x && f.y == y) {
                    f.vector = Point.ZERO
                    f.last = time
                    return
                }
                val dt = (time - f.last).coerceIn(4, 50)
                val scale = 200.0 / (area.height * dt) * (c.sensitivity ?: 1.0) * layout.settings.touchLookSensitivity
                val next = Point((x - f.x) * scale, (f.y - y) * scale).radial(0.0)
                val mix = 1 - exp(-dt / 8.0)
                f.vector = Point(f.vector.x + (next.x - f.vector.x) * mix,
                    f.vector.y + (next.y - f.vector.y) * mix)
                f.last = time
            }
            else -> Unit
        }
        f.x = x
        f.y = y
    }

    fun up(pointer: Int, time: Long) {
        val f = fingers.remove(pointer) ?: return
        val c = f.shape.control
        if (c.type == Kind.JOYSTICK && c.pressBinding != null && f.tap && !f.press && time-f.start <= 240)
            taps[c.id] = time to Point(f.x, f.y)
        tick(time)
    }

    fun tick(time: Long) {
        now = time
        var flags = 0
        var lt = 0
        var rt = 0
        var left = Point.ZERO
        var right = Point.ZERO
        var look = Point.ZERO
        fun add(binding: String?) {
            when (binding) {
                "LT" -> lt = 255
                "RT" -> rt = 255
                else -> flags = flags or (Bindings.flags[binding] ?: 0)
            }
        }
        for (c in layout.controls) {
            when (c.type) {
                Kind.BUTTON -> if (active(c)) add(c.binding)
                Kind.MACRO_BUTTON -> if (active(c)) c.bindings!!.forEach { add(it) }
                else -> {
                    val f = contact(c.id) ?: continue
                    when (c.type) {
                        Kind.DPAD -> flags = flags or f.direction
                        Kind.JOYSTICK -> {
                            if (f.press) add(c.pressBinding)
                            if (c.binding == "LEFT_STICK") left = f.vector else right = f.vector
                        }
                        Kind.TOUCH_LOOK_PAD -> {
                            if (time - f.last >= 36) f.vector = Point.ZERO
                            look = f.vector
                        }
                        else -> Unit
                    }
                }
            }
        }
        val next = PadFrame(flags, lt, rt, stickCurve.apply(left),
            if (right.length > 0) stickCurve.apply(right) else look)
        if (next != frame) {
            frame = next
            send(next)
        }
    }

    fun cancel(notify: Boolean = true) {
        fingers.clear()
        taps.clear()
        toggles.clear()
        frame = PadFrame.ZERO
        if (notify) send(frame)
    }
}
