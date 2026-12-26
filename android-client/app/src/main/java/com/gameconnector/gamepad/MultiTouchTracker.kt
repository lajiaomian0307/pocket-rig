package com.gameconnector.gamepad

import android.view.MotionEvent

class MultiTouchTracker(private val engine: VirtualGamepadEngine, private val reset: (() -> Unit)? = null) {
    private var captured = false

    fun handle(event: MotionEvent): Boolean {
        val index = event.actionIndex
        val time = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN && captured) cancel()
                val assigned = engine.down(event.getPointerId(index), event.getX(index).toDouble(),
                    event.getY(index).toDouble(), time)
                captured = captured || assigned
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) engine.move(event.getPointerId(i),
                    event.getX(i).toDouble(), event.getY(i).toDouble(), time)
                engine.tick(time)
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                engine.up(event.getPointerId(index), time)
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    captured = false
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> { cancel(); return true }
        }
        return captured
    }

    fun cancel() {
        captured = false
        engine.cancel(reset == null)
        reset?.invoke()
    }
}
