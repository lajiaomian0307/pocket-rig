package com.gameconnector.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

object ConnectorDesign {
    const val BG_OBSIDIAN = 0xFF070B14.toInt()
    const val BG_SURFACE = 0xFF111A2B.toInt()
    const val BG_SURFACE_ELEVATED = 0xFF162238.toInt()
    const val BG_SURFACE_ACTIVE = 0xFF0D282C.toInt()
    const val BORDER_SUBTLE = 0x1FFFFFFF
    const val BORDER_ELEVATED = 0x2EFFFFFF
    const val BORDER_EMERALD = 0x801CE8A5.toInt()
    const val EMERALD = 0xFF1CE8A5.toInt()
    const val EMERALD_SOFT = 0x241CE8A5
    const val TEXT_PRIMARY = 0xFFF1F5F9.toInt()
    const val TEXT_MUTED = 0xFF94A3B8.toInt()
    const val WARNING_AMBER = 0xFFFFB84D.toInt()
    const val DANGER_RED = 0xFFFF5C72.toInt()
    const val DANGER_SURFACE = 0xFF28121B.toInt()
    const val DANGER_BORDER = 0x88FF5C72.toInt()
    const val INK_DARK = 0xFF04151B.toInt()

    fun dp(context: Context, value: Int): Int =
        (context.resources.displayMetrics.density * value).roundToInt()

    fun cardDrawable(
        context: Context,
        fillColor: Int = BG_SURFACE,
        strokeColor: Int = BORDER_SUBTLE,
        radiusDp: Int = 18,
        strokeDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        setStroke(dp(context, strokeDp).coerceAtLeast(1), strokeColor)
        cornerRadius = dp(context, radiusDp).toFloat()
    }

    fun heroDrawable(context: Context, accentColor: Int = EMERALD): GradientDrawable {
        val r = Color.red(accentColor)
        val g = Color.green(accentColor)
        val b = Color.blue(accentColor)
        val topTint = Color.argb(255, (14 + r / 6).coerceAtMost(72), (24 + g / 5).coerceAtMost(84), (40 + b / 5).coerceAtMost(96))
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(topTint, BG_SURFACE, 0xFF0B1322.toInt())
        ).apply {
            setStroke(dp(context, 1).coerceAtLeast(1), Color.argb(115, r, g, b))
            cornerRadius = dp(context, 22).toFloat()
        }
    }

    fun pillDrawable(
        context: Context,
        fillColor: Int,
        strokeColor: Int = 0,
        radiusDp: Int = 999
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        if (strokeColor != 0) setStroke(dp(context, 1).coerceAtLeast(1), strokeColor)
        cornerRadius = dp(context, radiusDp).toFloat()
    }

    /** Extract a rich ambient tint from a game icon without extra dependencies or blocking. */
    fun extractAmbientAccent(bitmap: Bitmap?): Int {
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return EMERALD
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var weightSum = 0L
        val stepX = (bitmap.width / 8).coerceAtLeast(1)
        val stepY = (bitmap.height / 8).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val a = Color.alpha(pixel)
                if (a > 128) {
                    val r = Color.red(pixel)
                    val g = Color.green(pixel)
                    val b = Color.blue(pixel)
                    val max = maxOf(r, g, b)
                    val min = minOf(r, g, b)
                    val sat = max - min
                    if (max in 45..245 && sat >= 24) {
                        val w = (sat + 16).toLong()
                        rSum += r * w
                        gSum += g * w
                        bSum += g * w
                        weightSum += w
                    }
                }
                x += stepX
            }
            y += stepY
        }
        if (weightSum == 0L) return EMERALD
        return Color.rgb(
            (rSum / weightSum).toInt().coerceIn(28, 235),
            (gSum / weightSum).toInt().coerceIn(48, 240),
            (bSum / weightSum).toInt().coerceIn(64, 245)
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    fun View.installPressScale(pressedScale: Float = 0.97f) {
        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate()
                    .scaleX(pressedScale).scaleY(pressedScale)
                    .setDuration(85L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(130L).start()
            }
            false
        }
    }
}
