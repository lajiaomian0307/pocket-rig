package com.gameconnector.hud

class ThreeFingerTapDetector(density: Float) {
    private val limit = 24f * density
    private val origins = mutableMapOf<Int, Pair<Float, Float>>()
    private var start = 0L
    private var count = 0
    private var valid = false

    fun reset() {
        origins.clear()
        count = 0
        valid = false
    }

    fun down(id: Int, x: Float, y: Float, time: Long) {
        if (origins.isEmpty()) {
            reset()
            valid = true
            start = time
        }
        if (count != origins.size || ++count > 3) valid = false
        origins[id] = x to y
    }

    fun move(id: Int, x: Float, y: Float) {
        val origin = origins[id] ?: return
        val dx = x - origin.first
        val dy = y - origin.second
        if (dx * dx + dy * dy >= limit * limit) valid = false
    }

    fun up(id: Int, time: Long): Boolean {
        if (origins.remove(id) == null || origins.isNotEmpty()) return false
        val tapped = valid && count == 3 && time - start in 0L..280L
        reset()
        return tapped
    }
}
