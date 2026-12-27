package com.gameconnector.gamepad

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.limelight.nvstream.input.ControllerPacket.*
import com.limelight.nvstream.input.MouseButtonPacket.*
import com.limelight.nvstream.jni.MoonBridge
import kotlin.math.abs
import kotlin.math.sign

class GamepadMouseEngine {
    data class Delta(val x: Int, val y: Int, val scroll: Int)
    data class Edges(val left: Boolean?, val right: Boolean?, val keyboard: Boolean)
    private var buttons = 0
    private var frame = PadFrame.ZERO
    private var since: Long? = null
    private var latched = false
    private var x = 0.0
    private var y = 0.0
    private var wheel = 0.0

    fun chord(flags: Int, now: Long): Boolean {
        val mask = BACK_FLAG or PLAY_FLAG
        if (flags and mask != mask) {
            since = null
            latched = false
            return false
        }
        if (since == null) since = now
        if (latched || now - since!! < 800) return false
        latched = true
        return true
    }

    fun accept(next: PadFrame): Edges {
        frame = next
        fun edge(flag: Int) = if ((buttons xor next.buttons) and flag == 0) null else next.buttons and flag != 0
        val result = Edges(edge(A_FLAG), edge(B_FLAG), edge(X_FLAG) == true)
        buttons = next.buttons
        return result
    }

    fun release(): Edges {
        x = 0.0
        y = 0.0
        wheel = 0.0
        return accept(PadFrame.ZERO)
    }

    fun tick(): Delta {
        val stick = frame.left.radial(0.14)
        val speed = 28 * stick.length
        x += speed * stick.x
        y -= speed * stick.y
        val scroll = frame.right.y
        wheel += sign(scroll) * (abs(scroll) - 0.20).coerceAtLeast(0.0) * 24
        val delta = Delta(x.toInt(), y.toInt(), wheel.toInt())
        x -= delta.x
        y -= delta.y
        wheel -= delta.scroll
        return delta
    }
}

class GamepadMouseController(private val output: GamepadOutput,
                             private val changed: (Boolean) -> Unit,
                             private val keyboard: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val engine = GamepadMouseEngine()
    private var frame = PadFrame.ZERO
    private var paused = true
    private var consumingChord = false
    @Volatile var active = false
        private set
    private val loop = object : Runnable {
        override fun run() = synchronized(output) {
            if (paused) return@synchronized
            if (engine.chord(frame.buttons, SystemClock.uptimeMillis())) {
                consumingChord = true
                output.mouseMode(!active)
            }
            if (active) {
                val delta = engine.tick()
                if (delta.x != 0 || delta.y != 0) MoonBridge.sendMouseMove(delta.x.toShort(), delta.y.toShort())
                if (delta.scroll != 0) MoonBridge.sendMouseHighResScroll(delta.scroll.toShort())
            }
            schedule()
        }
    }

    private fun schedule() {
        handler.removeCallbacks(loop)
        val mask = BACK_FLAG or PLAY_FLAG
        if (!paused && (active || frame.buttons and mask == mask)) handler.postDelayed(loop, 16)
    }

    fun setMode(value: Boolean) {
        if (active == value) return
        active = value
        dispatch(if (value) engine.accept(frame) else engine.release())
        handler.post { changed(value) }
        schedule()
    }

    fun accept(next: PadFrame): Boolean {
        val mask = BACK_FLAG or PLAY_FLAG
        val wasChord = frame.buttons and mask == mask
        frame = next
        val chord = next.buttons and mask == mask
        if (wasChord != chord) {
            engine.chord(next.buttons, SystemClock.uptimeMillis())
            schedule()
        }
        // Only suppress BACK/START once mouse mode is active or toggled by an 800ms hold;
        // short BACK+START presses pass through so games like Longshot open their built-in settings overlay.
        if (active && chord) consumingChord = true
        if (next.buttons and mask == 0) consumingChord = false
        if (active) dispatch(engine.accept(next))
        return active || consumingChord
    }

    fun pause() {
        paused = true
        consumingChord = false
        frame = PadFrame.ZERO
        engine.chord(0, 0)
        dispatch(engine.release())
        handler.removeCallbacks(loop)
    }

    fun resume() {
        paused = false
        schedule()
    }

    private fun dispatch(edges: GamepadMouseEngine.Edges) {
        edges.left?.let { MoonBridge.sendMouseButton(if (it) PRESS_EVENT else RELEASE_EVENT, BUTTON_LEFT) }
        edges.right?.let { MoonBridge.sendMouseButton(if (it) PRESS_EVENT else RELEASE_EVENT, BUTTON_RIGHT) }
        if (edges.keyboard) handler.post { if (active && !paused) keyboard() }
    }
}
