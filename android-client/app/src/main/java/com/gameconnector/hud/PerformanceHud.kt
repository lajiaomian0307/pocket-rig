package com.gameconnector.hud

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import com.gameconnector.display.SafeAreaInsetsHelper
import com.limelight.nvstream.jni.MoonBridge
import java.util.Locale
import kotlin.math.roundToInt

// Only the WRAP_CONTENT badge and its expanded edit button accept HUD touches.
class PerformanceHud(activity: Activity) : TextView(activity) {
    private var expanded = false
    private var brief = "— FPS"
    private var detail = "等待串流数据"
    private val density = resources.displayMetrics.density
    private var insets = SafeAreaInsetsHelper.Margins(0, 0, 0, 0)
    private var safeArea: ((SafeAreaInsetsHelper.Margins) -> Unit)? = null
    private var edit: ImageButton? = null
    private fun dp(n: Int) = (n * density).roundToInt()

    init {
        text = brief
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextColor(Color.rgb(28, 232, 165))
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xE5213847.toInt(), 0xCF060D1A.toInt())).apply {
            cornerRadius = dp(17).toFloat()
            setStroke(dp(1), 0x551CE8A5)
        }
        elevation = dp(12).toFloat()
        setOnClickListener {
            expanded = !expanded
            text = if (expanded) detail else brief
            edit?.visibility = if (expanded) VISIBLE else GONE
        }
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
        SafeAreaInsetsHelper.attach(activity.window, content) { margins ->
            insets = margins
            safeArea?.invoke(margins)
            val lp = layoutParams as FrameLayout.LayoutParams
            val right = margins.right + if (edit == null) 0 else dp(54)
            if (lp.leftMargin != margins.left || lp.topMargin != margins.top || lp.rightMargin != right) {
                lp.setMargins(margins.left, margins.top, right, margins.bottom)
                layoutParams = lp
            }
        }
    }

    fun bindEditor(safe: (SafeAreaInsetsHelper.Margins) -> Unit, open: () -> Unit) {
        safeArea = safe
        safe(insets)
        val button = ImageButton(context).apply {
            contentDescription = "手柄编辑"
            setImageResource(android.R.drawable.ic_menu_edit)
            setColorFilter(Color.rgb(28, 232, 165))
            background = GradientDrawable().apply { setColor(0xe6060d1a.toInt()); cornerRadius = dp(22).toFloat() }
            elevation = dp(12).toFloat()
            visibility = GONE
            setOnClickListener { open() }
        }
        edit = button
        (parent as ViewGroup).addView(button, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.TOP or Gravity.LEFT))
        addOnLayoutChangeListener { _, _, top, right, _, _, _, _, _ ->
            button.translationX = (right + dp(5)).toFloat()
            button.translationY = top.toFloat()
        }
    }

    fun sample(fps: Float, decodeMs: Float, rtt: Int, packets: Long, mbps: Float, format: Int) {
        post {
            if (!isAttachedToWindow) return@post
            val total = packets ushr 32
            val lost = packets and 0xffffffffL
            val loss = if (total == 0L) "—" else String.format(Locale.US, "%.2f%%", lost * 100.0 / total)
            val codec = when {
                format and MoonBridge.VIDEO_FORMAT_MASK_H265 != 0 -> "HEVC"
                format and MoonBridge.VIDEO_FORMAT_MASK_AV1 != 0 -> "AV1"
                else -> "H.264"
            }
            val network = if (rtt < 0) "—" else "$rtt ms"
            brief = "${fps.roundToInt()} FPS"
            detail = String.format(Locale.US, "%s  |  解码 %.1f ms  |  RTT %s\n丢包 %s  |  %.1f Mbps  |  %s",
                brief, decodeMs, network, loss, mbps, codec)
            text = if (expanded) detail else brief
        }
    }
}
