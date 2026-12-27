package com.gameconnector.gamepad

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.roundToInt

enum class RumbleStrength(val gain: Float) { OFF(0f), LOW(.32f), MEDIUM(.65f), STRONG(1f) }

class HapticRumbleEngine internal constructor(private val motor: Motor?, private val now: () -> Long) {
    internal interface Motor {
        fun pulse(amplitude: Int)
        fun cancel()
    }

    constructor(context: Context) : this(phoneMotor(context), SystemClock::elapsedRealtime)

    var strength = RumbleStrength.MEDIUM
    private var lastPulse = Long.MIN_VALUE
    private var playing = false

    @Synchronized fun rumble(low: Short, high: Short, route: Boolean) {
        val amplitude = amplitude(low, high, strength)
        if (!route || amplitude == 0) {
            stop()
            return
        }
        val time = now()
        if (lastPulse != Long.MIN_VALUE && time - lastPulse < 40) return
        lastPulse = time
        playing = runCatching { motor?.pulse(amplitude); motor != null }.getOrDefault(false)
    }

    @Synchronized fun stop() {
        if (playing) runCatching { motor?.cancel() }
        playing = false
        lastPulse = Long.MIN_VALUE
    }

    companion object {
        internal fun amplitude(low: Short, high: Short, strength: RumbleStrength): Int {
            val signal = maxOf(low.toInt() and 65535, high.toInt() and 65535)
            return (signal / 65535f * 255f * strength.gain).roundToInt()
        }

        @Suppress("DEPRECATION")
        private fun phoneMotor(context: Context): Motor? {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else context.getSystemService(Vibrator::class.java)
            if (vibrator?.hasVibrator() != true) return null
            val amplitudeControl = Build.VERSION.SDK_INT >= 26 && vibrator.hasAmplitudeControl()
            return object : Motor {
                override fun pulse(amplitude: Int) {
                    if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createOneShot(
                        65, if (amplitudeControl) amplitude else VibrationEffect.DEFAULT_AMPLITUDE))
                    else vibrator.vibrate(65)
                }
                override fun cancel() = vibrator.cancel()
            }
        }
    }
}
