package com.gameconnector.hud

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class PcShortcut(val title: String, val vk: Int, val alt: Boolean = false) {
    F1("F1 游戏设置", 0x70), ESC("Esc", 0x1B), TAB("Tab", 0x09), ENTER("Enter", 0x0D),
    FULLSCREEN("Alt+Enter 全屏", 0x0D, true), SAVE("F5 存档", 0x74),
    LOAD("F9 读档", 0x78), SCREENSHOT("截图保存", 0)
}

class RadialShortcutOverlay(context: Context, private val choose: (PcShortcut) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }
    private val wheel = RectF()
    private val options = PcShortcut.entries
    private val textX = FloatArray(options.size)
    private val textY = FloatArray(options.size)
    private var selected = -1
    private var cx = 0f
    private var cy = 0f
    private var radius = 0f

    init {
        visibility = GONE
        isClickable = true
        contentDescription = "PC 快捷键"
    }

    fun show() {
        selected = -1
        visibility = VISIBLE
        invalidate()
    }

    fun hide() { visibility = GONE; selected = -1 }

    fun stick(x: Float, y: Float) {
        val sector = selection(x, y, .45f)
        if (sector < 0 && selected >= 0) commit()
        else if (sector != selected) { selected = sector; invalidate() }
    }

    fun commit() { if (selected >= 0) choose(options[selected]) }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w / 2f
        cy = h / 2f
        radius = min(w, h) * .43f
        wheel.set(cx - radius, cy - radius, cx + radius, cy + radius)
        for (i in options.indices) {
            val angle = (i * 45 - 90) * PI / 180
            textX[i] = cx + (cos(angle) * radius * .72).toFloat()
            textY[i] = cy + (sin(angle) * radius * .72).toFloat() + paint.textSize / 3
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0x99050A12.toInt())
        for (i in options.indices) {
            paint.color = if (i == selected) 0xFF146B56.toInt() else 0xEC132437.toInt()
            canvas.drawArc(wheel, i * 45f - 112f, 44f, true, paint)
            paint.color = 0xFFF0F7FF.toInt()
            canvas.drawText(options[i].title, textX[i], textY[i], paint)
        }
        paint.color = 0xFF0B1728.toInt()
        canvas.drawCircle(cx, cy, radius * .43f, paint)
        paint.color = 0xFF95F2D2.toInt()
        canvas.drawText("PC 快捷键", cx, cy + paint.textSize / 3, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (radius <= 0f) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                selected = selection((event.x - cx) / radius, (event.y - cy) / radius, .43f)
                invalidate()
            }
            MotionEvent.ACTION_UP -> { performClick(); commit() }
            MotionEvent.ACTION_CANCEL -> { selected = -1; invalidate() }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    companion object {
        internal fun selection(x: Float, y: Float, threshold: Float): Int {
            if (x * x + y * y < threshold * threshold) return -1
            val degrees = atan2(y, x) * 180 / PI + 112.5
            return Math.floorMod(kotlin.math.floor(degrees / 45).toInt(), 8)
        }
    }
}
