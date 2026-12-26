package com.gameconnector

import android.app.Activity
import android.view.*
import android.widget.TextView
import com.gameconnector.hud.*
import com.gameconnector.gamepad.GamepadMouseController
import com.gameconnector.gamepad.GamepadOutput
import com.gameconnector.gamepad.InputMode
import com.gameconnector.gamepad.PadFrame
import com.limelight.nvstream.input.ControllerPacket
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import com.limelight.Game
import com.limelight.preferences.PreferenceConfiguration.ScaleMode
import com.limelight.shadows.ShadowMoonBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowMoonBridge::class])
class StreamIsolationAndBackTest {
    private fun View.findLabel(label: String): View? {
        if (this is TextView && text == label) return parent as View
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findLabel(label)?.let { return it }
        return null
    }

    @Test fun physicalAndVirtualShareOneMouseToggle() {
        val sent = mutableListOf<PadFrame>()
        val output = GamepadOutput { _, _, frame -> sent.add(frame) }
        val modes = mutableListOf<Boolean>()
        output.mouse = GamepadMouseController(output, { modes.add(it) }, {})
        output.enable(true)
        output.switchTo(InputMode.PHYSICAL_ACTIVE)
        assertFalse(output.passThrough(1))
        val chord = ControllerPacket.PLAY_FLAG or ControllerPacket.BACK_FLAG
        fun physical(buttons: Int) = output.physical(0, 1, buttons, 0, 0, 0, 0, 0, 0)
        fun advance(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        physical(ControllerPacket.PLAY_FLAG)
        physical(chord)
        advance(799)
        assertTrue(modes.isEmpty())
        advance(1)
        assertEquals(listOf(true), modes)
        assertEquals(PadFrame.ZERO, sent.last())
        val count = sent.size
        physical(0)
        output.switchTo(InputMode.VIRTUAL_ONLY)
        output.virtual(PadFrame(chord))
        advance(1600)
        assertEquals(listOf(true, false), modes)
        output.virtual(PadFrame(ControllerPacket.PLAY_FLAG))
        assertEquals(count, sent.size)
        output.virtual(PadFrame.ZERO)
        output.virtual(PadFrame(chord))
        output.enable(false)
        advance(1000)
        assertEquals(listOf(true, false), modes)
    }

    @Test fun backAndTouchStayLocal() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        host.get().setTheme(com.limelight.R.style.ConnectorTheme)
        var mouse = false
        var auto = true
        val drawer = StreamControlDrawer(host.get(), object : StreamControlCallbacks {
            override val gameTitle = "Test"
            override fun currentScaleMode() = ScaleMode.FIT
            override fun onSelectScaleMode(mode: ScaleMode) {}
            override fun isHudVisible() = false
            override fun onToggleHud() = false
            override fun onEditVirtualGamepad() {}
            override fun onSwitchGamepadTemplate() {}
            override fun onToggleSoftKeyboard() {}
            override fun onSelectMouseMode() {}
            override fun onDisconnectOnly() {}
            override fun onQuitGameAndDisconnect() {}
            override fun togglePadMouse() { mouse = !mouse }
            override fun isPadMouse() = mouse
            override fun autoExit() = auto
            override fun toggleAutoExit() { auto = !auto }
        })
        val game = Robolectric.buildActivity(Game::class.java).get()
        fun set(name: String, value: Any) = Game::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(game, value)
        }
        set("connectorStream", true)
        set("connectorDrawer", drawer)
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)
        assertTrue(game.dispatchKeyEvent(down))
        assertFalse(drawer.isOpen)
        assertTrue(game.handleKeyDown(down))
        val canceled = KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED)
        assertTrue(game.handleKeyUp(canceled))
        assertFalse(drawer.isOpen)
        assertTrue(game.dispatchKeyEvent(up))
        assertTrue(drawer.isOpen)
        drawer.findLabel("游戏退出后自动返回首页")!!.performClick()
        assertFalse(auto)
        drawer.findLabel("手柄鼠标模式")!!.performClick()
        assertTrue(mouse)
        assertFalse(drawer.isOpen)
        up.source = InputDevice.SOURCE_MOUSE
        assertFalse(Game.localBackKey(true, up))
        val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
        touch.source = InputDevice.SOURCE_TOUCHSCREEN
        assertTrue(game.handleMotionEvent(null, touch))
        assertFalse(Game.blockTouch(true, true, touch))
        assertFalse(Game.blockTouch(false, false, touch))
        touch.recycle()
        host.pause().stop().destroy()
    }
}
