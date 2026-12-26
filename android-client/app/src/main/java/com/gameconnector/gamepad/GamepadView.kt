package com.gameconnector.gamepad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import kotlin.math.*

internal val MINT = Color.rgb(28, 232, 165)
internal val NAVY = Color.rgb(6, 13, 26)
internal val PANEL = Color.rgb(20, 39, 59)
internal fun View.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
internal fun View.safe(margins: Margins) = SafeArea(margins.left.toDouble(), margins.top.toDouble(),
    max(1, width - margins.left - margins.right).toDouble(),
    max(1, height - margins.top - margins.bottom).toDouble())

internal class PadPainter {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    fun draw(canvas: Canvas, layout: ControllerLayout, area: SafeArea, shapes: List<Shape>,
             engine: VirtualGamepadEngine? = null, selected: String? = null) {
        canvas.save()
        canvas.clipRect(area.left.toFloat(), area.top.toFloat(), (area.left + area.width).toFloat(),
            (area.top + area.height).toFloat())
        for (s in shapes) {
            val c = s.control
            val finger = engine?.contact(c.id)
            val active = engine?.active(c) == true || selected == c.id
            val opacity = (layout.settings.globalOpacity * (c.opacity ?: 1.0)).toFloat()
                .coerceAtLeast(if (engine == null) .4f else 0f)
            if (opacity <= 0) continue
            val r = s.r.toFloat()
            val origin = finger?.center ?: s.origin
            val x = origin.x.toFloat()
            val y = origin.y.toFloat()
            val color = if (active) MINT else 0xffcfebff.toInt()
            fun ink(tint: Int, alpha: Int, line: Float = 0f) {
                p.color = tint
                p.alpha = (alpha * opacity).roundToInt()
                p.style = if (line > 0) Paint.Style.STROKE else Paint.Style.FILL
                p.strokeWidth = line
            }
            if (c.isPad) {
                val endX = x + s.w.toFloat()
                val endY = y + s.h.toFloat()
                ink(MINT, 55)
                canvas.drawRoundRect(x, y, endX, endY, 24f, 24f, p)
                ink(color, 210, if (active) 5f else 2f)
                canvas.drawRoundRect(x, y, endX, endY, 24f, 24f, p)
                if (engine == null) {
                    ink(color, 255)
                    p.textSize = (area.height * .034).toFloat()
                    canvas.drawText("视角", x + s.w.toFloat()/2, y + p.textSize * 1.5f, p)
                }
                continue
            }
            ink(if (active) 0xff125542.toInt() else NAVY, 180)
            canvas.drawCircle(x, y, r, p)
            ink(color, 250, max(1.5f, r * (if (active) .08f else .04f)))
            canvas.drawCircle(x, y, r - p.strokeWidth / 2, p)
            when (c.type) {
                Kind.JOYSTICK -> {
                    val v = finger?.vector ?: Point.ZERO
                    ink(color, 192)
                    canvas.drawCircle(x + v.x.toFloat()*r*.55f, y - v.y.toFloat()*r*.55f, r*.39f, p)
                    if (finger == null) {
                        ink(NAVY, 255)
                        p.textSize = r*.36f
                        canvas.drawText(c.title.take(3), x, y + r*.13f, p)
                    }
                }
                Kind.DPAD -> {
                    ink(color, 225)
                    canvas.drawRoundRect(x-r*.23f, y-r*.84f, x+r*.23f, y+r*.84f, r*.07f, r*.07f, p)
                    canvas.drawRoundRect(x-r*.84f, y-r*.23f, x+r*.84f, y+r*.23f, r*.07f, r*.07f, p)
                    ink(NAVY, 240)
                    canvas.drawCircle(x,y,r*.16f,p)
                }
                else -> {
                    ink(color, 255)
                    val label = c.title.take(8)
                    p.textSize = r*.88f
                    p.textSize *= min(1f, r*1.64f / p.measureText(label).coerceAtLeast(1f))
                    canvas.drawText(label, x, y - (p.ascent()+p.descent())/2, p)
                    if (c.mode == Press.TOGGLE || c.mode == Press.TURBO) {
                        p.textSize = r*.32f
                        canvas.drawText(if (c.mode == Press.TOGGLE) "锁" else "连", x, y+r*.72f,p)
                    }
                }
            }
        }
        canvas.restore()
    }
}

@Suppress("DEPRECATION")
internal class GamepadView(context: Context, private val output: GamepadOutput) : View(context) {
    private var layout: ControllerLayout? = null
    private var margins = Margins(0, 0, 0, 0)
    private val painter = PadPainter()
    private var engine: VirtualGamepadEngine? = null
    private var tracker: MultiTouchTracker? = null
    private var accepting = false
    private var scheduled = false
    private val vibrator by lazy {
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else context.getSystemService(Vibrator::class.java)
    }
    private fun tickHaptic() {
        runCatching {
            val v = vibrator ?: return
            if (!v.hasVibrator()) return
            when {
                Build.VERSION.SDK_INT >= 29 -> v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                Build.VERSION.SDK_INT >= 26 -> v.vibrate(VibrationEffect.createOneShot(12, 70))
                else -> v.vibrate(12)
            }
        }
    }

    private val timer = Runnable {
        scheduled = false
        engine?.tick(SystemClock.uptimeMillis())
        redraw()
    }
    private fun redraw() {
        invalidate()
        if (!scheduled && accepting && engine?.ticking == true) {
            scheduled = true
            postOnAnimation(timer)
        }
    }
    fun release() {
        removeCallbacks(timer)
        scheduled = false
        tracker?.cancel()
        invalidate()
    }
    fun interactive(value: Boolean) {
        if (accepting == value) return
        accepting = value
        if (!value) release()
    }
    fun showPad(show: Boolean) {
        animate().cancel()
        if (!show) interactive(false)
        if (show) visibility = VISIBLE
        animate().alpha(if (show) 1f else 0f).setDuration(170).withEndAction {
            if (!show) visibility = INVISIBLE
        }.start()
    }

    fun configure(next: ControllerLayout, insets: Margins) {
        if (next == layout && insets == margins && engine != null) return
        layout = next
        margins = insets
        rebuild()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rebuild()
    private fun rebuild() {
        val profile = layout ?: return
        if (accepting) release()
        val next = VirtualGamepadEngine(profile, safe(margins), ::tickHaptic, output::virtual)
        engine = next
        tracker = MultiTouchTracker(next, output::reset)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        engine?.let { painter.draw(canvas, it.layout, it.area, it.shapes, it) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!accepting || !event.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)) return false
        if (tracker?.handle(event) != true) return false
        redraw()
        return true
    }
    override fun onDetachedFromWindow() {
        interactive(false)
        super.onDetachedFromWindow()
    }
}
