package com.gameconnector.gamepad

import kotlin.math.hypot
import kotlin.math.sqrt
import com.limelight.nvstream.input.ControllerPacket

enum class StickCurve {
    LINEAR, PRECISION, AGGRESSIVE;

    fun apply(stick: Point, deadzone: Double = 0.0): Point {
        val radius = hypot(stick.x, stick.y)
        val inner = deadzone.coerceIn(0.0, 0.30)
        if (radius <= inner) return Point.ZERO
        val magnitude = ((radius - inner) / (1.0 - inner)).coerceAtMost(1.0)
        val scaled = when (this) {
            LINEAR -> magnitude
            PRECISION -> magnitude * magnitude
            AGGRESSIVE -> sqrt(magnitude)
        } / radius
        return Point(stick.x * scaled, stick.y * scaled)
    }
}

object NintendoSwap {
    fun apply(buttons: Int): Int {
        val a = ControllerPacket.A_FLAG.toInt()
        val b = ControllerPacket.B_FLAG.toInt()
        val x = ControllerPacket.X_FLAG.toInt()
        val y = ControllerPacket.Y_FLAG.toInt()
        return (buttons and (a or b or x or y).inv()) or
            (if (buttons and a != 0) b else 0) or (if (buttons and b != 0) a else 0) or
            (if (buttons and x != 0) y else 0) or (if (buttons and y != 0) x else 0)
    }
}
