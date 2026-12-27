package com.gameconnector

import com.gameconnector.display.WifiLatencyLock
import com.gameconnector.gamepad.*
import com.gameconnector.gamepad.ControllerChordRouter.Action
import com.gameconnector.gamepad.ControllerChordRouter.Button
import com.gameconnector.hud.PerformanceHud
import com.gameconnector.hud.RadialShortcutOverlay
import com.limelight.nvstream.input.ControllerPacket
import org.junit.Assert.*
import org.junit.Test

class Wave2InputTest {
    @Test fun wifiLeaseIsIdempotentAndToleratesUnavailableApiAndPermissions() {
        var acquires = 0
        var releases = 0
        val lock = WifiLatencyLock {
            object : WifiLatencyLock.Lease {
                override fun acquire() { acquires++ }
                override fun release() { releases++ }
            }
        }
        lock.release()
        repeat(2) { lock.acquire() }
        repeat(2) { lock.release() }
        lock.acquire()
        lock.release()
        assertEquals(2, acquires)
        assertEquals(2, releases)
        WifiLatencyLock { null }.apply { acquire(); release() }
        WifiLatencyLock { throw SecurityException() }.apply { acquire(); release() }
    }

    @Test fun allBackChordsCaptureTheirEdgesAndFireOnce() {
        for ((button, shortcut) in mapOf(Button.A to Action.SCREENSHOT, Button.X to Action.MOUSE,
            Button.Y to Action.GAME_MENU, Button.RB to Action.RADIAL, Button.UP to Action.VOLUME_UP,
            Button.DOWN to Action.VOLUME_DOWN)) {
            val engine = ControllerChordRouter()
            assertTrue(engine.key(Button.BACK, true).consume)
            assertEquals(shortcut, engine.key(button, true).action)
            val repeat = engine.key(button, true)
            assertTrue(repeat.consume)
            assertNull(repeat.action)
            assertTrue(engine.key(button, false).consume)
            assertTrue(engine.key(Button.BACK, false).consume)
        }
    }

    @Test fun shortBackStartReplaysBackDownAndPassesBothReleases() {
        val chord = ControllerChordRouter()
        assertTrue(chord.key(Button.BACK, true).consume)
        assertEquals(ControllerChordRouter.Route(false, replayBack = true), chord.key(Button.START, true))
        assertFalse(chord.key(Button.START, false).consume)
        assertFalse(chord.key(Button.BACK, false).consume)
        chord.key(Button.BACK, true)
        assertEquals(ControllerChordRouter.Route(true, replayBack = true), chord.key(Button.BACK, false))
    }

    @Test fun bumperComboAndGuideHoldOpenDrawerOnlyOnce() {
        val chord = ControllerChordRouter()
        assertFalse(chord.key(Button.LB, true).consume)
        assertFalse(chord.key(Button.RB, true).consume)
        assertEquals(Action.DRAWER, chord.key(Button.START, true).action)
        assertTrue(chord.key(Button.START, false).consume)
        assertNull(chord.guideHeld())
        chord.key(Button.GUIDE, true)
        assertEquals(Action.DRAWER, chord.guideHeld())
        assertNull(chord.guideHeld())
        assertTrue(chord.key(Button.GUIDE, false).consume)
    }

    @Test fun gyroGateAndCalibrationHandleThresholdInversionAndNoise() {
        assertEquals(0f, GyroAimController.gain(GyroMode.LT_HOLD, 89))
        assertTrue(GyroAimController.gain(GyroMode.LT_HOLD, 100) in .1f..0.9f)
        assertEquals(1f, GyroAimController.gain(GyroMode.LT_HOLD, 255))
        assertEquals(0f, GyroAimController.gain(GyroMode.OFF, 255))
        assertEquals(1f, GyroAimController.gain(GyroMode.ALWAYS_ON, 0))
        assertEquals(0f, GyroAimController.axis(.02f, 1f, false, .035f))
        val normal = GyroAimController.axis(.5f, 1f, false, .035f)
        assertEquals(-normal, GyroAimController.axis(.5f, 1f, true, .035f))
        assertEquals(1f, GyroAimController.axis(20f, 3f, false, .035f))
        assertEquals(0f, GyroAimController.axis(Float.NaN, 1f, false, 0f))
    }

    @Test fun controllerRumbleMapsUnsignedMotorsThrottlesAndCancels() {
        var now = 100L
        var cancels = 0
        val pulses = mutableListOf<Int>()
        val engine = HapticRumbleEngine(object : HapticRumbleEngine.Motor {
            override fun pulse(amplitude: Int) { pulses += amplitude }
            override fun cancel() { cancels++ }
        }) { now }
        engine.strength = RumbleStrength.STRONG
        engine.rumble(0, -1, false)
        engine.rumble(0, -1, true)
        now += 39
        engine.rumble(-1, 0, true)
        now++
        engine.strength = RumbleStrength.LOW
        engine.rumble(-1, 0, true)
        engine.rumble(0, 0, true)
        engine.stop()
        assertEquals(listOf(255, 82), pulses)
        assertEquals(1, cancels)
        assertEquals(0, HapticRumbleEngine.amplitude(-1, -1, RumbleStrength.OFF))
    }

    @Test fun radialDeadzoneAndCurvesPreserveDirectionAndEndpoints() {
        assertEquals(Point.ZERO, StickCurve.LINEAR.apply(Point(.1, .1), .2))
        val value = Point(.5, 0.0)
        assertEquals(.375, StickCurve.LINEAR.apply(value, .2).x, .0001)
        assertEquals(.25, StickCurve.PRECISION.apply(value).x, .0001)
        assertEquals(kotlin.math.sqrt(.5), StickCurve.AGGRESSIVE.apply(value).x, .0001)
        for (curve in StickCurve.entries) {
            val result = curve.apply(Point(.9, .9), .3)
            assertEquals(1.0, result.length, .0001)
            assertEquals(result.x, result.y, .0001)
        }
    }

    @Test fun swappingABXYIsReversibleAndPreservesOtherButtons() {
        val initial = ControllerPacket.A_FLAG or ControllerPacket.Y_FLAG or ControllerPacket.LB_FLAG
        val mapped = ControllerPacket.B_FLAG or ControllerPacket.X_FLAG or ControllerPacket.LB_FLAG
        assertEquals(mapped, NintendoSwap.apply(initial))
        assertEquals(initial, NintendoSwap.apply(mapped))
    }

    @Test fun calibratedPhysicalFramesUseTunedDeadzoneCurveAndButtonMapping() {
        var frame = PadFrame.ZERO
        val output = GamepadOutput { _, _, value -> frame = value }
        output.enable(true)
        output.profile = GameProfile(stickCurve = StickCurve.PRECISION,
            physicalDeadzone = .2, swapNintendoButtons = true)
        output.physical(0, 1, ControllerPacket.A_FLAG, 120, 0, 3000, 0, 16384, 0)
        assertEquals(Point.ZERO, frame.left)
        assertEquals(.375 * .375, frame.right.x, .0001)
        assertEquals(ControllerPacket.B_FLAG, frame.buttons)
        assertEquals(120, frame.lt)
    }

    @Test fun radialSelectionCoversEightSectorsAndRejectsCenter() {
        assertEquals(-1, RadialShortcutOverlay.selection(.1f, .1f, .45f))
        val directions = listOf(0f to -1f, 1f to -1f, 1f to 0f, 1f to 1f,
            0f to 1f, -1f to 1f, -1f to 0f, -1f to -1f)
        directions.forEachIndexed { index, (x, y) ->
            assertEquals(index, RadialShortcutOverlay.selection(x, y, .45f))
        }
    }

    @Test fun hudHealthUsesBothRttAndPacketLossThresholds() {
        val healthy = PerformanceHud.healthColor(10, 0.0)
        val amber = PerformanceHud.healthColor(25, 0.0)
        val coral = PerformanceHud.healthColor(60, 0.0)
        assertNotEquals(healthy, amber)
        assertNotEquals(amber, coral)
        assertEquals(amber, PerformanceHud.healthColor(0, .5))
        assertEquals(coral, PerformanceHud.healthColor(0, 2.0))
    }
}
