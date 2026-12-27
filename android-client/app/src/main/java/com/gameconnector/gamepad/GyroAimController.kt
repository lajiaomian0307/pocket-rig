package com.gameconnector.gamepad

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.abs

enum class GyroMode { OFF, LT_HOLD, ALWAYS_ON }

fun interface GyroAxisSource { fun read(): Int }
fun interface GyroEligibility { fun allowed(): Boolean }

fun interface GyroOutput {
    fun aim(x: Float, y: Float)
}

class GyroAimController(context: Context, private val trigger: GyroAxisSource,
                        private val rotation: GyroAxisSource, private val eligible: GyroEligibility,
                        private val output: GyroOutput) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var registered = false
    var mode = GyroMode.OFF
    var sensitivity = 1f
    var invertX = false
    var invertY = false
    var deadzone = .035f
    private var x = 0f
    private var y = 0f

    fun active(value: Boolean) {
        val wanted = value && mode != GyroMode.OFF && sensor != null
        if (wanted && !registered) {
            registered = manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME) == true
        } else if (!wanted && registered) {
            manager?.unregisterListener(this)
            registered = false
            x = 0f
            y = 0f
            output.aim(0f, 0f)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!registered) return
        val rawX = event.values[0]
        val rawY = event.values[1]
        val rotation = rotation.read()
        val yaw = when (rotation) {
            Surface.ROTATION_90 -> rawX
            Surface.ROTATION_270 -> -rawX
            Surface.ROTATION_180 -> -rawY
            else -> rawY
        }
        val pitch = when (rotation) {
            Surface.ROTATION_90 -> -rawY
            Surface.ROTATION_270 -> rawY
            Surface.ROTATION_180 -> -rawX
            else -> rawX
        }
        val gain = if (eligible.allowed()) gain(mode, trigger.read()) else 0f
        x += .55f * (axis(yaw, sensitivity, invertX, deadzone) * gain - x)
        y += .55f * (axis(pitch, sensitivity, invertY, deadzone) * gain - y)
        if (abs(x) < .001f) x = 0f
        if (abs(y) < .001f) y = 0f
        output.aim(x, y)
    }

    companion object {
        internal fun gain(mode: GyroMode, trigger: Int) = when (mode) {
            GyroMode.OFF -> 0f
            GyroMode.ALWAYS_ON -> 1f
            GyroMode.LT_HOLD -> ((trigger / 255f - .35f) / .12f).coerceIn(0f, 1f)
        }

        internal fun axis(rate: Float, sensitivity: Float, invert: Boolean, deadzone: Float): Float {
            if (!rate.isFinite() || abs(rate) <= deadzone) return 0f
            val adjusted = if (rate > 0) rate - deadzone else rate + deadzone
            return (adjusted * .45f * sensitivity.coerceIn(.5f, 3f) *
                (if (invert) -1f else 1f)).coerceIn(-1f, 1f)
        }
    }
}
