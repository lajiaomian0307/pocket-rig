package com.gameconnector

import android.view.InputDevice
import android.view.MotionEvent
import com.gameconnector.gamepad.*
import com.limelight.nvstream.input.ControllerPacket.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.*

internal val testArea = SafeArea(100.0, 50.0, 2000.0, 1000.0)
internal fun layout(vararg controls: Control) = ControllerLayout("test", "game", "测试", 0,
    PadSettings(), controls.toList())
internal fun button(id: String, x: Double, mode: Press = Press.MOMENTARY) =
    Control(id, Kind.BUTTON, x, .5, binding = id, radius = .08, mode = mode)

class VirtualGamepadEngineTest {
    @Test fun roundTripAndWholeControlClamping() {
        val pt = testArea.pixels(.8, .4)
        assertEquals(Point(.8, .4), testArea.normalized(pt.x, pt.y))
        val c = testArea.place(button("A", 0.0), 0.0, 1.0)
        assertEquals(.04, c.x, 1e-9)
        assertEquals(.92, c.y, 1e-9)
        assertEquals(.3, testArea.place(c, .308, .4, true).x, 1e-9)
        val pad = testArea.place(Control("p", Kind.TOUCH_LOOK_PAD, .9, .8,
            binding = "RIGHT_STICK", width = .47, height = .76))
        assertEquals(.53, pad.x, 1e-8)
        assertEquals(.24, pad.y, 1e-8)
    }

    @Test fun smoothDeadzoneIsRadialAndBounded() {
        assertEquals(Point.ZERO, Point(.12, 0.0).radial(.12))
        assertEquals(.5, Point(.56, 0.0).radial(.12).x, 1e-7)
        assertEquals(0.0, Point(.12001, 0.0).radial(.12).x, .00002)
        assertEquals(1.0, Point(2.0, 2.0).radial(.12).length, 1e-9)
        assertEquals(Point.ZERO, Point(2.0, 1.0).radial(1.0))
    }

    @Test fun dpadSlidesThroughEightSectors() {
        val engine = VirtualGamepadEngine(layout(Control("d", Kind.DPAD, .5, .5,
            binding = "DPAD", radius = .1)), testArea) {}
        engine.down(5, 1100.0, 550.0, 0)
        assertEquals(0, engine.frame.buttons)
        val expected = listOf(RIGHT_FLAG, RIGHT_FLAG or UP_FLAG, UP_FLAG, LEFT_FLAG or UP_FLAG,
            LEFT_FLAG, LEFT_FLAG or DOWN_FLAG, DOWN_FLAG, RIGHT_FLAG or DOWN_FLAG)
        expected.forEachIndexed { i, flags ->
            engine.move(5, 1100+cos(i*PI/4)*90, 550-sin(i*PI/4)*90, 10L+i)
            engine.tick(10L+i)
            assertEquals(flags, engine.frame.buttons)
        }
    }

    @Test fun toggleAndTurboAreIndependentAndNeverRepeatAfterCancel() {
        val sent = mutableListOf<PadFrame>()
        var haptics = 0
        val e = VirtualGamepadEngine(layout(button("A", .1, Press.TOGGLE),
            button("RT", .3, Press.TURBO)), testArea, { haptics++ }) { sent.add(it) }
        e.down(2,300.0,550.0,0)
        e.up(2, 1)
        assertEquals(A_FLAG, e.frame.buttons)
        e.down(4,700.0,550.0,10)
        assertEquals(255,e.frame.rt)
        e.tick(75)
        assertEquals(0,e.frame.rt)
        e.tick(140)
        assertEquals(255,e.frame.rt)
        e.up(4, 142)
        assertFalse(e.ticking)
        e.down(2,300.0,550.0,160)
        assertEquals(PadFrame.ZERO,e.frame)
        assertEquals(3,haptics)
        e.down(4,700.0,550.0,170)
        e.cancel()
        val count = sent.size
        e.tick(270)
        assertEquals(count,sent.size)
        assertEquals(PadFrame.ZERO,sent.last())
        assertFalse(e.ticking)
    }

    @Test fun macroOverlapsOrdinaryKeyWithoutClearingHeldBits() {
        val e = VirtualGamepadEngine(layout(button("LB", .1),
            Control("combo", Kind.MACRO_BUTTON,.5,.5,bindings=listOf("LB","RB","LT"),radius=.08)),
            testArea) {}
        e.down(9,300.0,550.0,0)
        e.down(12,1100.0,550.0,5)
        assertEquals(LB_FLAG or RB_FLAG,e.frame.buttons)
        assertEquals(255,e.frame.lt)
        e.up(12, 8)
        assertEquals(LB_FLAG,e.frame.buttons)
        assertEquals(0,e.frame.lt)
        e.down(12,1100.0,550.0,12)
        e.up(9, 15)
        assertEquals(LB_FLAG or RB_FLAG,e.frame.buttons)
        e.up(12, 18)
        assertEquals(PadFrame.ZERO,e.frame)
    }

    @Test fun fixedStickAndDoubleTapClick() {
        val e = VirtualGamepadEngine(layout(Control("r", Kind.JOYSTICK, .5,.5,
            binding = "RIGHT_STICK", radius = .1, pressBinding = "R3", floating = false)), testArea) {}
        e.down(5,1160.0,550.0,0)
        assertEquals(.5/.9, e.frame.right.x, 1e-6)
        e.up(5, 10)
        e.down(7,1100.0,550.0,100)
        e.up(7, 125)
        e.down(8,1100.0,550.0,250)
        assertEquals(RS_CLK_FLAG,e.frame.buttons)
        e.up(8, 290)
        assertEquals(PadFrame.ZERO,e.frame)
    }

    @Test fun touchLookDecaysEvenWithNoMoreMoveEvents() {
        fun amount(factor: Double): Double {
            val l = layout(Control("look",Kind.TOUCH_LOOK_PAD,.5,.1,binding = "RIGHT_STICK",
                width=.45,height=.7,sensitivity=1.25)).copy(settings = PadSettings(touchLookSensitivity = factor))
            val e = VirtualGamepadEngine(l,testArea) {}
            e.down(1,1200.0,350.0,0)
            e.move(1,1215.0,350.0,16)
            e.tick(16)
            val v = e.frame.right.x
            assertTrue(v > 0 && e.ticking)
            e.tick(52)
            assertFalse(e.ticking)
            assertEquals(PadFrame.ZERO,e.frame)
            return v
        }
        assertEquals(amount(1.0)*2,amount(2.0),1e-7)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PointerIdTest {
    private class Finger(val id: Int, var x: Float, var y: Float)
    @Test fun fourReorderedPointerIdsAndCancellation() {
        val controls = layout(
            Control("look",Kind.TOUCH_LOOK_PAD,.5,.1,binding = "RIGHT_STICK",width=.47,height=.8),
            Control("left",Kind.JOYSTICK,.15,.7,binding = "LEFT_STICK",floating = true,radius=.11),
            button("A",.85), button("LT",.2).copy(y=.15)
        )
        val log = mutableListOf<PadFrame>()
        val engine = VirtualGamepadEngine(controls,testArea) {log.add(it)}
        val tracker = MultiTouchTracker(engine)
        val left = Finger(11,420f,740f)
        val look = Finger(6,1300f,550f)
        val a = Finger(22,1800f,550f)
        val lt = Finger(3,500f,200f)
        var clock = 0L
        fun event(action: Int, index: Int, vararg fingers: Finger) {
            clock += 8
            val properties = fingers.map { f -> MotionEvent.PointerProperties().apply {
                id = f.id; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }.toTypedArray()
            val points = fingers.map { f -> MotionEvent.PointerCoords().apply {
                x = f.x; y = f.y; pressure = 1f; size = 1f
            } }.toTypedArray()
            val e = MotionEvent.obtain(0, clock, action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                fingers.size, properties, points,0,0,1f,1f,0,0,InputDevice.SOURCE_TOUCHSCREEN,0)
            assertTrue(tracker.handle(e))
            e.recycle()
        }
        event(MotionEvent.ACTION_DOWN,0,left)
        assertEquals(Point.ZERO,engine.frame.left)
        event(MotionEvent.ACTION_POINTER_DOWN,0,look,left)
        event(MotionEvent.ACTION_POINTER_DOWN,1,left,a,look)
        event(MotionEvent.ACTION_POINTER_DOWN,2,look,left,lt,a)
        left.y -= 95
        look.x += 45
        event(MotionEvent.ACTION_MOVE,0,lt,left,a,look)
        assertTrue(engine.frame.left.y > .7 && engine.frame.right.x > 0)
        assertEquals(255,engine.frame.lt)
        assertEquals(A_FLAG,engine.frame.buttons)
        event(MotionEvent.ACTION_POINTER_UP,1,look,a,left,lt)
        assertEquals(0,engine.frame.buttons)
        assertEquals(255,engine.frame.lt)
        event(MotionEvent.ACTION_POINTER_UP,2,lt,left,look)
        assertEquals(Point.ZERO,engine.frame.right)
        assertTrue(engine.frame.left.y > .7)
        event(MotionEvent.ACTION_CANCEL,0,left,lt)
        assertEquals(PadFrame.ZERO,log.last())
        event(MotionEvent.ACTION_DOWN,0,a)
        event(MotionEvent.ACTION_UP,0,a)
        assertEquals(PadFrame.ZERO,log.last())
    }
}
