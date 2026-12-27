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
        // Short BACK+START tap (< 800ms) must pass through so games like Longshot open their built-in settings menu.
        physical(chord)
        advance(120)
        physical(0)
        assertTrue(modes.isEmpty())
        assertTrue(sent.any { it.buttons == chord })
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

    @Test fun sideSwipeEdgesStayAvailable() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val content = activity.findViewById<View>(android.R.id.content)
        content.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, 28, 200))
        com.gameconnector.display.SafeAreaInsetsHelper.attach(activity.window, content) {}
        assertTrue(content.systemGestureExclusionRects.isEmpty())
    }

    @Test fun tapAndPullHandle() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var opened = 0
        val handle = TopEdgeHandle(activity) { opened++ }
        fun send(action: Int, y: Float) {
            val e = MotionEvent.obtain(0, 1, action, 1f, y * activity.resources.displayMetrics.density, 0)
            handle.dispatchTouchEvent(e)
            e.recycle()
        }
        handle.update(true, false)
        send(MotionEvent.ACTION_DOWN, 0f)
        send(MotionEvent.ACTION_UP, 1f)
        assertEquals(1, opened)
        send(MotionEvent.ACTION_DOWN, 0f)
        send(MotionEvent.ACTION_MOVE, 18f)
        assertEquals(2, opened)
        send(MotionEvent.ACTION_UP, 18f)
        assertEquals(2, opened)
        handle.update(true, true)
        assertEquals(View.GONE, handle.visibility)
        handle.update(false, false)
        assertEquals(View.GONE, handle.visibility)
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
            override fun onDisconnectOnly() {}
            override fun onQuitGameAndDisconnect() {}
            override fun selectMode(mode: com.gameconnector.gamepad.StreamInputMode) { mouse = mode == com.gameconnector.gamepad.StreamInputMode.GAMEPAD_MOUSE }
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
        for (key in listOf(KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB)) {
            for (action in 0..1) assertTrue(game.dispatchKeyEvent(KeyEvent(0, 0, action, key, 0, KeyEvent.META_ALT_ON)))
        }
        // Plain ESC (without Alt) must NOT be swallowed so in-game menus like Longshot remain reachable.
        assertFalse(Game::class.java.getDeclaredMethod("consumeConnectorBack", KeyEvent::class.java).apply {
            isAccessible = true
        }.invoke(game, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)) as Boolean)
        Game::class.java.getDeclaredMethod("registerConnectorBack").apply {
            isAccessible = true
            invoke(game)
        }
        game.onBackPressedDispatcher.onBackPressed()
        assertTrue(drawer.isOpen)
        val predictive = Game::class.java.getDeclaredField("connectorBack").apply {
            isAccessible = true
        }.get(game) as android.window.OnBackInvokedCallback
        predictive.onBackInvoked()
        assertFalse(drawer.isOpen)
        game.onBackPressed()
        assertTrue(drawer.isOpen)
        game.onBackPressed()
        assertFalse(drawer.isOpen)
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
        (drawer.findLabel("手柄鼠标") as ViewGroup).getChildAt(2).performClick()
        assertTrue(mouse)
        assertFalse(drawer.isOpen)
        up.source = InputDevice.SOURCE_MOUSE
        assertTrue(Game.localBackKey(true, up))
        val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
        touch.source = InputDevice.SOURCE_TOUCHSCREEN
        assertTrue(game.handleMotionEvent(null, touch))
        assertFalse(Game.blockTouch(true, true, touch))
        assertFalse(Game.blockTouch(false, false, touch))
        touch.recycle()
        host.pause().stop().destroy()
    }
}
