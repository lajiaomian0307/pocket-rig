package com.gameconnector

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.MotionEvent
import com.gameconnector.gamepad.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InputModeArbiterTest {
    @Test fun sourceClassAloneIsNotAGamepad() {
        with(InputModeArbiter) {
            assertTrue(qualifies(InputDevice.SOURCE_GAMEPAD, false, true, false))
            assertTrue(qualifies(InputDevice.SOURCE_JOYSTICK, false, false, true))
            for (source in listOf(InputDevice.SOURCE_KEYBOARD, InputDevice.SOURCE_DPAD,
                InputDevice.SOURCE_STYLUS, InputDevice.SOURCE_TOUCHSCREEN, InputDevice.SOURCE_MOUSE))
                assertFalse(qualifies(source, false, true, true))
            assertFalse(qualifies(InputDevice.SOURCE_GAMEPAD, true, true, true))
            // Fingerprint, volume or keyboard devices with an incidental gamepad bit.
            assertFalse(qualifies(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_KEYBOARD, false, false, false))
            assertFalse(isPhysicalGamepad(null))
        }
    }

    @Test fun scanHotPlugChangedAndPhysicalToHybrid() {
        val manager = Mockito.mock(InputManager::class.java)
        // Android 13 has no InputDevice.Builder. Use its actual motion range implementation.
        val ctor = InputDevice.MotionRange::class.java.declaredConstructors.single { it.parameterCount == 7 }
        ctor.isAccessible = true
        val axis = ctor.newInstance(MotionEvent.AXIS_X, InputDevice.SOURCE_JOYSTICK, -1f, 1f, .1f, 0f, 0f)
        val device = Mockito.mock(InputDevice::class.java)
        Mockito.doReturn(listOf(axis)).`when`(device).motionRanges
        Mockito.doReturn(InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_GAMEPAD).`when`(device).sources
        Mockito.doReturn(device).`when`(manager).getInputDevice(5)
        Mockito.doReturn(intArrayOf(5)).`when`(manager).inputDeviceIds
        val changes = mutableListOf<InputMode>()
        val arbiter = InputModeArbiter { changes.add(it) }
        arbiter.start(manager)
        assertEquals(InputMode.PHYSICAL_ACTIVE, arbiter.mode)
        Mockito.doReturn(true).`when`(device).isVirtual
        arbiter.onInputDeviceChanged(5)
        assertEquals(InputMode.VIRTUAL_ONLY, arbiter.mode)
        Mockito.doReturn(false).`when`(device).isVirtual
        arbiter.onInputDeviceAdded(5)
        arbiter.autoHide = false
        assertEquals(InputMode.HYBRID, arbiter.mode)
        Mockito.doReturn(intArrayOf()).`when`(manager).inputDeviceIds
        arbiter.onInputDeviceRemoved(5)
        assertEquals(InputMode.VIRTUAL_ONLY, arbiter.mode)
        arbiter.stop()
        Mockito.verify(manager).unregisterInputDeviceListener(arbiter)
        assertEquals(5, changes.size)
    }

    @Test fun combinedOutputNeverClearsTheOtherSourceAndStopsWhenDisabled() {
        val sent = mutableListOf<PadFrame>()
        val output = GamepadOutput { _, _, frame -> sent.add(frame) }
        output.enable(true)
        output.virtual(PadFrame(0x1000, 255))
        output.physical(0, 1, 0x2000, 0, 120, 16000, -25000, 0, 0)
        assertEquals(0x3000, sent.last().buttons)
        assertEquals(255, sent.last().lt)
        assertEquals(120, sent.last().rt)
        output.virtual(PadFrame.ZERO)
        assertEquals(0x2000, sent.last().buttons)
        assertEquals(-25000.0 / 32767, sent.last().left.y, 1e-6)
        output.enable(false)
        output.physical(0, 1, 1, 0, 0, 0, 0, 0, 0)
        output.virtual(PadFrame(0x1000))
        assertEquals(PadFrame.ZERO, sent.last())
        output.enable(true)
        output.switchTo(InputMode.PHYSICAL_ACTIVE)
        assertTrue(output.passThrough(1))
        output.enable(false)
        assertFalse(output.passThrough(1))
    }

    @Test fun unplugRestoresPlayerOneEvenAfterNativeZeroMask() {
        val sent = mutableListOf<Pair<Short,PadFrame>>()
        val output = GamepadOutput { _, mask, frame -> sent.add(mask to frame) }
        output.enable(true)
        output.switchTo(InputMode.PHYSICAL_ACTIVE)
        assertTrue(output.passThrough(0))
        output.switchTo(InputMode.VIRTUAL_ONLY)
        assertEquals(1.toShort() to PadFrame.ZERO, sent.last())
        output.virtual(PadFrame(0x1000))
        assertEquals(1.toShort() to PadFrame(0x1000), sent.last())
        output.switchTo(InputMode.HYBRID)
        output.physical(0,1,0x2000,0,0,0,0,0,0)
        output.switchTo(InputMode.VIRTUAL_ONLY)
        assertEquals(0x1000, sent.last().second.buttons)
    }
}
