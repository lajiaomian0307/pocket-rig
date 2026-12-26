package com.gameconnector.gamepad

import kotlin.math.hypot
import kotlin.math.round

data class Point(val x: Double, val y: Double) {
    val length get() = hypot(x, y)
    fun radial(deadzone: Double): Point {
        val distance = length
        if (distance <= deadzone || deadzone >= 1 || !distance.isFinite()) return ZERO
        val scale = ((distance.coerceAtMost(1.0) - deadzone) / (1 - deadzone)) / distance
        return Point(x * scale, y * scale)
    }
    companion object { val ZERO = Point(0.0, 0.0) }
}

data class SafeArea(val left: Double, val top: Double, val width: Double, val height: Double) {
    init { require(width > 0 && height > 0) }
    fun pixels(x: Double, y: Double) = Point(left + x * width, top + y * height)
    fun normalized(x: Double, y: Double) = Point(((x - left) / width).coerceIn(0.0, 1.0),
        ((y - top) / height).coerceIn(0.0, 1.0))

    // The PC canvas uses top-left coordinates for rectangles, centers for circles,
    // and height as the radius unit. Clamp the whole shape, not just its origin.
    fun place(c: Control, x: Double = c.x, y: Double = c.y, grid: Boolean = false): Control {
        fun snap(n: Double) = if (grid) round(n * 40) / 40 else n
        if (c.isPad) return c.copy(x = snap(x).coerceIn(0.0, 1 - c.width!!),
            y = snap(y).coerceIn(0.0, 1 - c.height!!))
        val r = minOf(c.radius!!, .5, width / (2 * height))
        val rx = (r * height / width).coerceAtMost(.5)
        return c.copy(x = snap(x).coerceIn(rx, 1 - rx), y = snap(y).coerceIn(r, 1 - r), radius = r)
    }

    fun geometry(c: Control): Shape {
        val pos = place(c)
        val origin = pixels(pos.x, pos.y)
        val r = if (pos.isPad) 0.0 else pos.radius!! * height
        return Shape(pos, origin, r, if (pos.isPad) pos.width!! * width else 2*r,
            if (pos.isPad) pos.height!! * height else 2*r)
    }
}

data class Shape(val control: Control, val origin: Point, val r: Double, val w: Double, val h: Double) {
    fun hit(x: Double, y: Double) = if (control.isPad) {
        x in origin.x..origin.x+w && y in origin.y..origin.y+h
    } else hypot(x - origin.x, y - origin.y) <= r
}

fun SafeArea.shapes(layout: ControllerLayout) = layout.controls.sortedBy { !it.isPad }.map(::geometry)
