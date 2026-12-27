package com.gameconnector.gamepad

import android.content.Context
import android.media.AudioManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.gameconnector.hud.PcShortcut
import com.gameconnector.hud.RadialShortcutOverlay
import com.gameconnector.hud.StreamControlDrawer
import com.limelight.Game
import kotlin.math.abs

class StreamControllerControls(private val game: Game, private val drawer: StreamControlDrawer) {
    private data class Controller(
        val router: ControllerChordRouter = ControllerChordRouter(),
        var back: KeyEvent? = null,
        var guide: KeyEvent? = null,
        var guideTimer: Runnable? = null,
        val blocked: MutableSet<Int> = mutableSetOf(),
        var hat: ControllerChordRouter.Button? = null,
        var capturingHat: Boolean = false,
    )

    private val devices = mutableMapOf<Int, Controller>()
    private val stick = ControllerNavigation.Stick()
    private val content = game.findViewById<ViewGroup>(android.R.id.content)
    private val audio = game.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val radial = RadialShortcutOverlay(game) {
        closeRadial()
        game.runPcShortcut(it)
    }.also {
        it.elevation = 30f * game.resources.displayMetrics.density
        content.addView(it, ViewGroup.LayoutParams(-1, -1))
    }
    val radialOpen get() = radial.visibility == View.VISIBLE
    private var neutralizeStick = false

    fun closeRadial() {
        if (!radialOpen) return
        radial.hide()
        neutralizeStick = true
        game.setConnectorRadialOpen(false)
    }

    fun reset() {
        for (device in devices.values) device.guideTimer?.let(content::removeCallbacks)
        devices.clear()
        closeRadial()
    }

    fun key(event: KeyEvent): Boolean {
        if (!ControllerNavigation.isPad(event)) return false
        val device = devices.getOrPut(event.deviceId, ::Controller)
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val button = button(code)
        if (!down && (device.blocked.remove(code) || radialOpen || drawer.isOpen)) {
            button?.let { device.router.key(it, false) }
            if (button == ControllerChordRouter.Button.BACK) device.back = null
            if (button == ControllerChordRouter.Button.GUIDE) {
                device.guideTimer?.let(content::removeCallbacks)
                device.guideTimer = null
                device.guide = null
            }
            return true
        }
        if (radialOpen || drawer.isOpen) {
            if (!down) return true
            device.blocked.add(code)
            val direction = ControllerNavigation.direction(code)
            if (radialOpen) {
                when (code) {
                    KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_R1 -> closeRadial()
                    KeyEvent.KEYCODE_BUTTON_A -> radial.commit()
                }
            } else when {
                code == KeyEvent.KEYCODE_BUTTON_B -> drawer.close()
                code == KeyEvent.KEYCODE_BUTTON_A && event.repeatCount == 0 -> drawer.activateFocused()
                direction != 0 -> drawer.navigate(direction)
            }
            return true
        }
        if (button == null) return false
        val route = device.router.key(button, down)
        if (button == ControllerChordRouter.Button.GUIDE) {
            if (down && event.repeatCount == 0) {
                device.guide = event
                device.guideTimer = Runnable { device.router.guideHeld()?.let(::perform) }.also {
                    content.postDelayed(it, 650)
                }
            } else if (!down) {
                device.guideTimer?.let(content::removeCallbacks)
                device.guideTimer = null
                if (!route.consume && !event.isCanceled) {
                    device.guide?.let(game::dispatchConnectorPadKey)
                    game.dispatchConnectorPadKey(event)
                }
                device.guide = null
            }
            return true
        }
        if (button == ControllerChordRouter.Button.BACK && down && event.repeatCount == 0 && route.consume) {
            device.back = event
        }
        if (route.replayBack) {
            device.back?.let(game::dispatchConnectorPadKey)
            if (!down) game.dispatchConnectorPadKey(event)
            device.back = null
        }
        route.action?.let {
            perform(it)
            if (it == ControllerChordRouter.Action.DRAWER || it == ControllerChordRouter.Action.RADIAL) {
                // Releases can arrive after the overlay closes. Do not send those edges to the game.
                device.blocked.add(code)
                if (it == ControllerChordRouter.Action.DRAWER) {
                    device.blocked.add(KeyEvent.KEYCODE_BUTTON_L1)
                    device.blocked.add(KeyEvent.KEYCODE_BUTTON_R1)
                } else device.blocked.add(KeyEvent.KEYCODE_BUTTON_SELECT)
            }
        }
        return route.consume
    }

    private fun button(code: Int): ControllerChordRouter.Button? = when (code) {
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> ControllerChordRouter.Button.BACK
            KeyEvent.KEYCODE_BUTTON_START -> ControllerChordRouter.Button.START
            KeyEvent.KEYCODE_BUTTON_L1 -> ControllerChordRouter.Button.LB
            KeyEvent.KEYCODE_BUTTON_R1 -> ControllerChordRouter.Button.RB
            KeyEvent.KEYCODE_BUTTON_A -> ControllerChordRouter.Button.A
            KeyEvent.KEYCODE_BUTTON_X -> ControllerChordRouter.Button.X
            KeyEvent.KEYCODE_BUTTON_Y -> ControllerChordRouter.Button.Y
            KeyEvent.KEYCODE_DPAD_UP -> ControllerChordRouter.Button.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> ControllerChordRouter.Button.DOWN
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_HOME -> ControllerChordRouter.Button.GUIDE
            else -> null
        }

    private fun perform(action: ControllerChordRouter.Action) {
        when (action) {
            ControllerChordRouter.Action.DRAWER -> drawer.open()
            ControllerChordRouter.Action.RADIAL -> {
                game.setConnectorRadialOpen(true)
                radial.show()
            }
            ControllerChordRouter.Action.SCREENSHOT -> game.runPcShortcut(PcShortcut.SCREENSHOT)
            ControllerChordRouter.Action.MOUSE -> game.toggleConnectorMouseMode()
            ControllerChordRouter.Action.GAME_MENU -> game.runPcShortcut(PcShortcut.F1)
            ControllerChordRouter.Action.VOLUME_UP, ControllerChordRouter.Action.VOLUME_DOWN ->
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (action == ControllerChordRouter.Action.VOLUME_UP) AudioManager.ADJUST_RAISE
                    else AudioManager.ADJUST_LOWER, 0)
        }
    }

    fun motion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        val deviceInfo = event.device
        val rightX = if (deviceInfo?.getMotionRange(MotionEvent.AXIS_Z, event.source) != null)
            MotionEvent.AXIS_Z else MotionEvent.AXIS_RX
        val rightY = if (deviceInfo?.getMotionRange(MotionEvent.AXIS_RZ, event.source) != null)
            MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY
        val rx = event.getAxisValue(rightX)
        val ry = event.getAxisValue(rightY)
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        if (radialOpen) {
            if (rx * rx + ry * ry > lx * lx + ly * ly) radial.stick(rx, ry) else radial.stick(lx, ly)
            return true
        }
        if (drawer.isOpen) {
            val direction = stick.direction(event)
            if (direction != 0) drawer.navigate(direction)
            neutralizeStick = true
            return true
        }
        val device = devices[event.deviceId]
        if (device != null) {
            val hat = when {
                hy < -.55f -> ControllerChordRouter.Button.UP
                hy > .55f -> ControllerChordRouter.Button.DOWN
                else -> null
            }
            val captured = device.capturingHat
            if (device.hat != hat) {
                device.hat?.let { device.router.key(it, false) }
                device.hat = hat
                device.capturingHat = hat?.let {
                    device.router.key(it, true).also { route -> route.action?.let(::perform) }.consume
                } ?: false
            }
            if (captured || device.capturingHat) return true
        }
        if (neutralizeStick) {
            if (maxOf(abs(lx), abs(ly), abs(rx), abs(ry), abs(hx), abs(hy)) < .25f) neutralizeStick = false
            return true
        }
        return false
    }
}
