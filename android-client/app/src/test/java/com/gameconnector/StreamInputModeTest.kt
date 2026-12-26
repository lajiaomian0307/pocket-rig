package com.gameconnector

import com.gameconnector.gamepad.StreamInputMode.*
import com.gameconnector.gamepad.StreamModes
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StreamInputModeTest {
    @Test fun guardAndRestore() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("modes", 0)
        val modes = StreamModes(prefs)
        assertEquals(GAME_HYBRID, modes.current)
        assertTrue(modes.handleEnabled)
        modes.handleEnabled = false
        for (y in listOf(0f, 44f, 955f, 999f)) assertTrue(GAME_HYBRID.blocks(y, 1000))
        for (y in listOf(45f, 500f, 954f)) assertFalse(GAME_HYBRID.blocks(y, 1000))
        for (y in 0..1000) assertTrue(GAMEPAD_LOCKED.blocks(y.toFloat(), 1000))
        for (original in listOf(GAME_HYBRID, GAMEPAD_LOCKED)) {
            modes.select(original)
            modes.mouse(true)
            assertEquals(GAMEPAD_MOUSE, modes.current)
            val restored = StreamModes(prefs)
            assertFalse(restored.handleEnabled)
            restored.mouse(false)
            assertEquals(original, restored.current)
        }
    }
}
