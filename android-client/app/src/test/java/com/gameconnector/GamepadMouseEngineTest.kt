package com.gameconnector

import org.junit.Assert.*
import org.junit.Test
import com.gameconnector.gamepad.*
import com.limelight.nvstream.input.ControllerPacket.*

class GamepadMouseEngineTest {
    @Test fun radialDeadzoneAccelerationAndScroll() {
        val engine = GamepadMouseEngine()
        fun tick(x: Double, y: Double): GamepadMouseEngine.Delta {
            engine.accept(PadFrame(left = Point(x, 0.0), right = Point(0.0, y)))
            return engine.tick()
        }
        assertEquals(GamepadMouseEngine.Delta(0, 0, 0), tick(0.14, 0.20))
        val half = tick(0.57, -1.0)
        assertTrue(half.scroll < 0)
        val full = tick(1.0, 1.0)
        assertTrue(full.x > half.x * 3 && full.scroll > 0)
    }

    @Test fun edgesAndRelease() {
        val engine = GamepadMouseEngine()
        val held = PadFrame(A_FLAG or B_FLAG or X_FLAG)
        assertEquals(GamepadMouseEngine.Edges(true, true, true), engine.accept(held))
        assertEquals(GamepadMouseEngine.Edges(null, null, false), engine.accept(held))
        assertEquals(GamepadMouseEngine.Edges(false, false, false), engine.release())
        assertTrue(engine.accept(held).keyboard)
        assertEquals(GamepadMouseEngine.Edges(false, false, false), engine.accept(PadFrame.ZERO))
    }

    @Test fun chordLatchesUntilRelease() {
        val engine = GamepadMouseEngine()
        val both = BACK_FLAG or PLAY_FLAG
        assertFalse(engine.chord(both, 0))
        assertFalse(engine.chord(both, 799))
        assertTrue(engine.chord(both, 800))
        assertFalse(engine.chord(both, 1600))
        assertFalse(engine.chord(PLAY_FLAG, 1700))
        assertFalse(engine.chord(both, 1800))
        assertTrue(engine.chord(both, 2600))
    }
}
