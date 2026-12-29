package com.gameconnector.gamepad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import com.gameconnector.ui.ConnectorDesign.ACCENT_BLUE
import com.gameconnector.ui.ConnectorDesign.BG_OBSIDIAN
import com.gameconnector.ui.ConnectorDesign.BG_SURFACE
import com.gameconnector.ui.ConnectorDesign.BG_SURFACE_ACTIVE
import com.gameconnector.ui.ConnectorDesign.BG_SURFACE_ELEVATED
import com.gameconnector.ui.ConnectorDesign.TEXT_MUTED
import com.gameconnector.ui.ConnectorDesign.TEXT_PRIMARY
import com.limelight.nvstream.input.ControllerPacket
import kotlin.math.*

internal fun View.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
internal fun View.safe(margins: Margins) = SafeArea(margins.left.toDouble(), margins.top.toDouble(),
    max(1, width - margins.left - margins.right).toDouble(),
    max(1, height - margins.top - margins.bottom).toDouble())

/**
 * Zero-allocation 144Hz tactile frosted virtual gamepad renderer.
 * Reuses pre-allocated Paint, RectF and Path instances so zero heap objects are created per frame.
 */
internal class PadPainter {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val arcRect = RectF()
    private val arrowPath = Path()

    private fun ink(tint: Int, alpha: Int, opacity: Float, line: Float = 0f, cap: Paint.Cap = Paint.Cap.ROUND) {
        p.color = tint
        p.alpha = (alpha * opacity).roundToInt().coerceIn(0, 255)
        if (line > 0f) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = line
            p.strokeCap = cap
        } else {
            p.style = Paint.Style.FILL
        }
    }

    fun draw(
        canvas: Canvas,
        layout: ControllerLayout,
        area: SafeArea,
        shapes: List<Shape>,
        engine: VirtualGamepadEngine? = null,
        selected: String? = null,
        opacityScale: Float = 1f,
    ) {
        canvas.save()
        canvas.clipRect(
            area.left.toFloat(),
            area.top.toFloat(),
            (area.left + area.width).toFloat(),
            (area.top + area.height).toFloat()
        )

        for (s in shapes) {
            val c = s.control
            val finger = engine?.contact(c.id)
            val active = engine?.active(c) == true || selected == c.id
            val opacity = (layout.settings.globalOpacity * (c.opacity ?: 1.0) * opacityScale).toFloat()
                .coerceAtLeast(if (engine == null) .42f else 0f)
            if (opacity <= 0f) continue

            val baseR = s.r.toFloat()
            val origin = finger?.center ?: s.origin
            val x = origin.x.toFloat()
            val y = origin.y.toFloat()
            val rimColor = if (active) ACCENT_BLUE else TEXT_PRIMARY

            if (c.isPad) {
                drawTouchLookZone(canvas, s, x, y, active, opacity, rimColor, area, engine == null)
                continue
            }

            when (c.type) {
                Kind.JOYSTICK -> drawFrostedJoystick(canvas, c, x, y, baseR, finger?.vector ?: Point.ZERO, finger != null, active, opacity)
                Kind.DPAD -> drawSculptedDpad(canvas, x, y, baseR, active, finger?.direction ?: 0, opacity)
                else -> drawFrostedButton(canvas, c, x, y, baseR, active, opacity, rimColor)
            }
        }
        canvas.restore()
    }

    private fun drawTouchLookZone(
        canvas: Canvas,
        s: Shape,
        x: Float,
        y: Float,
        active: Boolean,
        opacity: Float,
        rimColor: Int,
        area: SafeArea,
        editorPreview: Boolean,
    ) {
        val endX = x + s.w.toFloat()
        val endY = y + s.h.toFloat()
        ink(if (active) BG_SURFACE_ACTIVE else BG_SURFACE, if (editorPreview) 75 else 36, opacity)
        canvas.drawRoundRect(x, y, endX, endY, 26f, 26f, p)
        ink(rimColor, if (active) 220 else 135, opacity, if (active) 3.5f else 1.6f)
        canvas.drawRoundRect(x, y, endX, endY, 26f, 26f, p)
        if (editorPreview) {
            ink(rimColor, 240, opacity)
            p.textSize = (area.height * .032).toFloat()
            canvas.drawText("触控视角区", x + s.w.toFloat() / 2f, y + p.textSize * 1.55f, p)
        }
    }

    private fun drawFrostedButton(
        canvas: Canvas,
        c: Control,
        x: Float,
        y: Float,
        baseR: Float,
        active: Boolean,
        opacity: Float,
        rimColor: Int,
    ) {
        // Tactile slight compression + halo bloom when pressed
        val r = if (active) baseR * 0.955f else baseR
        if (active) {
            ink(ACCENT_BLUE, 44, opacity)
            canvas.drawCircle(x, y, baseR * 1.20f, p)
            ink(ACCENT_BLUE, 84, opacity)
            canvas.drawCircle(x, y, baseR * 1.08f, p)
        } else {
            // Soft drop shadow
            ink(BG_OBSIDIAN, 115, opacity)
            canvas.drawCircle(x, y + r * 0.06f, r * 1.02f, p)
        }

        // Frosted obsidian-slate layered dome
        ink(if (active) BG_SURFACE_ACTIVE else BG_SURFACE, 210, opacity)
        canvas.drawCircle(x, y, r, p)
        ink(if (active) ACCENT_BLUE else BG_SURFACE_ELEVATED, 155, opacity)
        canvas.drawCircle(x, y - r * 0.05f, r * 0.84f, p)

        // Subtle top-lit specular sheen
        ink(0xFFFFFFFF.toInt(), if (active) 48 else 26, opacity)
        canvas.drawCircle(x, y - r * 0.19f, r * 0.62f, p)

        // Inner highlight ring & outer crisp border
        ink(0xFFFFFFFF.toInt(), if (active) 70 else 38, opacity, max(1f, r * 0.025f))
        canvas.drawCircle(x, y, r * 0.85f, p)

        val borderW = max(1.6f, r * (if (active) 0.085f else 0.045f))
        ink(rimColor, if (active) 255 else 195, opacity, borderW)
        canvas.drawCircle(x, y, r - borderW * 0.5f, p)

        // Crisp label typography
        ink(TEXT_PRIMARY, 255, opacity)
        val label = c.title.take(8)
        p.textSize = r * 0.84f
        p.textSize *= min(1f, r * 1.56f / p.measureText(label).coerceAtLeast(1f))
        canvas.drawText(label, x, y - (p.ascent() + p.descent()) * 0.5f, p)

        if (c.mode == Press.TOGGLE || c.mode == Press.TURBO) {
            ink(ACCENT_BLUE, 235, opacity)
            p.textSize = r * 0.30f
            canvas.drawText(if (c.mode == Press.TOGGLE) "锁" else "连", x, y + r * 0.70f, p)
        }
    }

    private fun drawFrostedJoystick(
        canvas: Canvas,
        c: Control,
        x: Float,
        y: Float,
        r: Float,
        v: Point,
        touched: Boolean,
        active: Boolean,
        opacity: Float,
    ) {
        // Outer recessed well + concentric calibrated dial
        ink(BG_OBSIDIAN, 110, opacity)
        canvas.drawCircle(x, y + r * 0.04f, r * 1.02f, p)

        ink(BG_OBSIDIAN, 185, opacity)
        canvas.drawCircle(x, y, r, p)

        val outerRimW = max(1.5f, r * 0.036f)
        ink(if (active) ACCENT_BLUE else TEXT_MUTED, 145, opacity, outerRimW)
        canvas.drawCircle(x, y, r - outerRimW * 0.5f, p)

        // Inner concentric calibration ring
        ink(0xFFFFFFFF.toInt(), 36, opacity, max(1f, r * 0.02f))
        canvas.drawCircle(x, y, r * 0.62f, p)

        // 4 cardinal calibration tick marks
        val tickInner = r * 0.83f
        val tickOuter = r * 0.94f
        ink(if (active) ACCENT_BLUE else TEXT_MUTED, 130, opacity, max(1.4f, r * 0.028f))
        canvas.drawLine(x, y - tickInner, x, y - tickOuter, p)
        canvas.drawLine(x, y + tickInner, x, y + tickOuter, p)
        canvas.drawLine(x - tickInner, y, x - tickOuter, y, p)
        canvas.drawLine(x + tickInner, y, x + tickOuter, y, p)

        // Directional glow arc along outer rim when stick is deflected
        val mag = hypot(v.x, v.y).toFloat()
        if (mag > 0.12f) {
            val angleDeg = Math.toDegrees(atan2(-v.y, v.x)).toFloat()
            val sweep = (42f + 38f * mag.coerceAtMost(1f))
            val pad = outerRimW
            arcRect.set(x - r + pad, y - r + pad, x + r - pad, y + r - pad)
            ink(ACCENT_BLUE, (150 + (105 * mag.coerceAtMost(1f)).toInt()), opacity, max(2.6f, r * 0.072f))
            canvas.drawArc(arcRect, angleDeg - sweep * 0.5f, sweep, false, p)
        }

        // Thumbstick cap position
        val capX = x + v.x.toFloat() * r * 0.54f
        val capY = y - v.y.toFloat() * r * 0.54f
        val capR = r * 0.41f

        if (touched) {
            ink(ACCENT_BLUE, 52, opacity)
            canvas.drawCircle(capX, capY, capR * 1.24f, p)
        }
        // Cap shadow
        ink(BG_OBSIDIAN, 145, opacity)
        canvas.drawCircle(capX, capY + capR * 0.12f, capR, p)

        // Stereoscopic frosted cap dome
        ink(if (active) BG_SURFACE_ACTIVE else BG_SURFACE_ELEVATED, 235, opacity)
        canvas.drawCircle(capX, capY, capR, p)
        ink(if (active) ACCENT_BLUE else TEXT_PRIMARY, if (active) 250 else 200, opacity, max(1.6f, capR * 0.10f))
        canvas.drawCircle(capX, capY, capR - max(0.8f, capR * 0.05f), p)

        // Inner concave thumb grip ring
        ink(if (active) ACCENT_BLUE else 0xFFFFFFFF.toInt(), if (active) 140 else 58, opacity, max(1.1f, capR * 0.06f))
        canvas.drawCircle(capX, capY, capR * 0.56f, p)

        if (!touched) {
            ink(TEXT_PRIMARY, 215, opacity)
            p.textSize = r * 0.28f
            canvas.drawText(c.title.take(3), capX, capY - (p.ascent() + p.descent()) * 0.5f, p)
        }
    }

    private fun drawSculptedDpad(
        canvas: Canvas,
        x: Float,
        y: Float,
        r: Float,
        active: Boolean,
        pressedMask: Int,
        opacity: Float,
    ) {
        // Recessed circular base housing
        ink(BG_OBSIDIAN, 115, opacity)
        canvas.drawCircle(x, y + r * 0.05f, r * 1.02f, p)
        ink(BG_OBSIDIAN, 195, opacity)
        canvas.drawCircle(x, y, r, p)
        ink(if (active) ACCENT_BLUE else TEXT_MUTED, 135, opacity, max(1.4f, r * 0.036f))
        canvas.drawCircle(x, y, r - r * 0.02f, p)

        // Unified frosted cross body
        val armHalf = r * 0.25f
        val armReach = r * 0.82f
        val corner = r * 0.11f
        ink(BG_SURFACE_ELEVATED, 230, opacity)
        canvas.drawRoundRect(x - armHalf, y - armReach, x + armHalf, y + armReach, corner, corner, p)
        canvas.drawRoundRect(x - armReach, y - armHalf, x + armReach, y + armHalf, corner, corner, p)

        // Individual active direction highlights
        val upOn = (pressedMask and ControllerPacket.UP_FLAG) != 0
        val downOn = (pressedMask and ControllerPacket.DOWN_FLAG) != 0
        val leftOn = (pressedMask and ControllerPacket.LEFT_FLAG) != 0
        val rightOn = (pressedMask and ControllerPacket.RIGHT_FLAG) != 0

        if (upOn) {
            ink(ACCENT_BLUE, 95, opacity)
            canvas.drawRoundRect(x - armHalf, y - armReach, x + armHalf, y - armHalf * 0.4f, corner, corner, p)
        }
        if (downOn) {
            ink(ACCENT_BLUE, 95, opacity)
            canvas.drawRoundRect(x - armHalf, y + armHalf * 0.4f, x + armHalf, y + armReach, corner, corner, p)
        }
        if (leftOn) {
            ink(ACCENT_BLUE, 95, opacity)
            canvas.drawRoundRect(x - armReach, y - armHalf, x - armHalf * 0.4f, y + armHalf, corner, corner, p)
        }
        if (rightOn) {
            ink(ACCENT_BLUE, 95, opacity)
            canvas.drawRoundRect(x + armHalf * 0.4f, y - armHalf, x + armReach, y + armHalf, corner, corner, p)
        }

        // Cross specular stroke
        val strokeW = max(1.3f, r * 0.032f)
        ink(if (active) ACCENT_BLUE else TEXT_PRIMARY, 175, opacity, strokeW)
        canvas.drawRoundRect(x - armHalf, y - armReach, x + armHalf, y + armReach, corner, corner, p)
        canvas.drawRoundRect(x - armReach, y - armHalf, x + armReach, y + armHalf, corner, corner, p)
        // Mask inner cross intersection lines cleanly
        ink(BG_SURFACE_ELEVATED, 235, opacity)
        canvas.drawRect(x - armHalf + strokeW, y - armHalf + strokeW, x + armHalf - strokeW, y + armHalf - strokeW, p)

        // Directional chevron triangles on each arm
        val d = r * 0.57f
        val tri = r * 0.11f
        drawDirectionTriangle(canvas, x, y - d, 0f, tri, if (upOn) ACCENT_BLUE else TEXT_PRIMARY, if (upOn) 255 else 195, opacity)
        drawDirectionTriangle(canvas, x, y + d, 180f, tri, if (downOn) ACCENT_BLUE else TEXT_PRIMARY, if (downOn) 255 else 195, opacity)
        drawDirectionTriangle(canvas, x - d, y, 270f, tri, if (leftOn) ACCENT_BLUE else TEXT_PRIMARY, if (leftOn) 255 else 195, opacity)
        drawDirectionTriangle(canvas, x + d, y, 90f, tri, if (rightOn) ACCENT_BLUE else TEXT_PRIMARY, if (rightOn) 255 else 195, opacity)

        // Center concave pivot
        ink(BG_OBSIDIAN, 235, opacity)
        canvas.drawCircle(x, y, r * 0.13f, p)
    }

    private fun drawDirectionTriangle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        rotationDeg: Float,
        size: Float,
        color: Int,
        alpha: Int,
        opacity: Float,
    ) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotationDeg)
        arrowPath.reset()
        arrowPath.moveTo(0f, -size)
        arrowPath.lineTo(size * 0.95f, size * 0.7f)
        arrowPath.lineTo(-size * 0.95f, size * 0.7f)
        arrowPath.close()
        ink(color, alpha, opacity)
        canvas.drawPath(arrowPath, p)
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
    var profileOpacity = 1f
        set(value) {
            field = value
            invalidate()
        }

    var stickCurve = StickCurve.LINEAR
        set(value) {
            field = value
            engine?.stickCurve = value
        }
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
        next.stickCurve = stickCurve
        engine = next
        tracker = MultiTouchTracker(next, output::reset)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        engine?.let { painter.draw(canvas, it.layout, it.area, it.shapes, it, opacityScale = profileOpacity) }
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
