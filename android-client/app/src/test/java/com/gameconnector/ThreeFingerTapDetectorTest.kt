package com.gameconnector

import com.gameconnector.hud.ThreeFingerTapDetector
import org.junit.Assert.*
import org.junit.Test

class ThreeFingerTapDetectorTest {
    private fun tap(count: Int, elapsed: Long, delta: Float = 2f): Boolean {
        val detector = ThreeFingerTapDetector(2f)
        for (id in 1..count) detector.down(id, 0f, 0f, 100L + id)
        detector.move(2, delta, 0f)
        detector.move(2, 0f, 0f)
        for (id in count downTo 2) assertFalse(detector.up(id, 100L + elapsed))
        return detector.up(1, 101L + elapsed)
    }

    @Test fun quickTap() {
        assertTrue(tap(3, 130))
        assertTrue(tap(3, 280, 47f))
    }
    @Test fun hold() {
        assertFalse(tap(3, 281))
        assertFalse(tap(3, 350))
    }
    @Test fun joystick() {
        assertFalse(tap(3, 100, 48f))
        assertFalse(tap(3, 100, 90f))
    }
    @Test fun otherCounts() {
        assertFalse(tap(2, 100))
        assertFalse(tap(4, 100))
    }
}
