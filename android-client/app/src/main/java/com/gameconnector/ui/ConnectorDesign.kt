package com.gameconnector.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

object ConnectorDesign {
    const val BG_OBSIDIAN = 0xFF09090B.toInt()
    const val BG_SURFACE = 0xFF131318.toInt()
    const val BG_SURFACE_ELEVATED = 0xFF1A1A22.toInt()
    const val BG_SURFACE_ACTIVE = 0xFF1E202B.toInt()
    const val BORDER_SUBTLE = 0x16FFFFFF
    const val BORDER_ELEVATED = 0x26FFFFFF
    const val ACCENT_BLUE = 0xFF3B82F6.toInt()
    const val BLUE_SOFT = 0x383B82F6
    const val BORDER_EMERALD = 0x7022C55E
    const val EMERALD = 0xFF22C55E.toInt()
    const val EMERALD_SOFT = 0x3022C55E
    const val TEXT_PRIMARY = 0xFFF4F4F6.toInt()
    const val TEXT_MUTED = 0xFFACADB9.toInt()
    const val WARNING_AMBER = 0xFFF59E0B.toInt()
    const val DANGER_RED = 0xFFF43F5E.toInt()
    const val DANGER_SURFACE = 0xFF271218.toInt()
    const val DANGER_BORDER = 0x88F43F5E.toInt()
    const val INK_DARK = BG_OBSIDIAN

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

    fun heroDrawable(context: Context, accentColor: Int = ACCENT_BLUE): GradientDrawable =
        ambientStage(context, accentColor, 22, context.resources.configuration.screenWidthDp.coerceIn(320, 540))

    fun posterStageDrawable(context: Context, accentColor: Int): GradientDrawable =
        ambientStage(context, accentColor, 16, 152)

    private fun ambientStage(context: Context, accent: Int, radius: Int, reach: Int) = GradientDrawable().apply {
        gradientType = GradientDrawable.RADIAL_GRADIENT
        setGradientCenter(.12f, .08f)
        gradientRadius = dp(context, reach).toFloat()
        colors = intArrayOf(
            ColorUtils.blendARGB(BG_SURFACE_ELEVATED, accent, .36f),
            ColorUtils.blendARGB(BG_SURFACE, accent, .10f),
            BG_SURFACE
        )
        setStroke(1, BORDER_ELEVATED)
        cornerRadius = dp(context, radius).toFloat()
    }

    fun focusRingDrawable(context: Context, accentColor: Int): GradientDrawable =
        cardDrawable(context, Color.TRANSPARENT, ColorUtils.blendARGB(accentColor, TEXT_PRIMARY, .62f), 16, 2)

    /** A stable cover for libraries that don't provide artwork. */
    internal fun placeholderAccent(name: String): Int {
        // Spread consecutive titles (e.g. editions 1, 2, 3) around the color wheel.
        val hue = Math.floorMod(name.hashCode() * 137, 360).toFloat()
        return Color.HSVToColor(floatArrayOf(hue, .62f, .9f))
    }

    internal class Monogram(name: String, accent: Int) : Drawable() {
        private val initial = name.trim().ifEmpty { "?" }.let { it.substring(0, it.offsetByCodePoints(0, 1)) }.uppercase()
        private val tilt = Math.floorMod(name.hashCode(), 80) - 40f
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.blendARGB(accent, TEXT_PRIMARY, .22f)
            strokeWidth = 2f
        }
        private val letter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-black", Typeface.ITALIC)
            textAlign = Paint.Align.CENTER
            textSize = if (initial.first().code > 127) 48f else 56f
            color = TEXT_PRIMARY
        }

        override fun getIntrinsicWidth() = 100
        override fun getIntrinsicHeight() = 100
        override fun draw(canvas: Canvas) {
            val checkpoint = canvas.save()
            canvas.translate(bounds.exactCenterX(), bounds.exactCenterY())
            val scale = minOf(bounds.width(), bounds.height()) / 100f
            canvas.scale(scale, scale)
            canvas.rotate(tilt)
            for (i in 0..3) {
                val radius = 34f + 4f * i
                line.alpha = letter.alpha * (4 - i) / 6
                canvas.drawArc(-radius, -radius, radius, radius, i * 18f, 128f, false, line)
                canvas.drawArc(-radius, -radius, radius, radius, i * 18f + 180f, 128f, false, line)
            }
            canvas.rotate(-tilt)
            canvas.drawText(initial, -2f, -(letter.ascent() + letter.descent()) / 2f, letter)
            canvas.restoreToCount(checkpoint)
        }

        override fun setAlpha(alpha: Int) { letter.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { letter.colorFilter = filter; invalidateSelf() }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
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

    /** Prefer one dominant hue so complementary colors don't average to grey. */
    fun extractAmbientAccent(bitmap: Bitmap?): Int {
        if (bitmap == null || bitmap.isRecycled) return ACCENT_BLUE
        val weights = FloatArray(12)
        val hsv = FloatArray(3)
        for (y in 0 until bitmap.height step (bitmap.height / 8).coerceAtLeast(1)) {
            for (x in 0 until bitmap.width step (bitmap.width / 8).coerceAtLeast(1)) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) <= 128) continue
                Color.colorToHSV(pixel, hsv)
                if (hsv[1] >= .18f && hsv[2] >= .22f) {
                    val bin = (hsv[0] / 30f).roundToInt() % weights.size
                    weights[bin] += hsv[1] * hsv[2]
                }
            }
        }
        val dominant = weights.indices.maxBy { weights[it] }
        if (weights[dominant] == 0f) return ACCENT_BLUE
        return Color.HSVToColor(floatArrayOf(dominant * 30f, .68f, .92f))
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
