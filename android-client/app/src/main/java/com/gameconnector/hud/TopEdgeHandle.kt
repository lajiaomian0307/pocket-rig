package com.gameconnector.hud

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.gameconnector.ui.ConnectorDesign

class TopEdgeHandle(activity: Activity, open: Runnable) : FrameLayout(activity) {
    private fun dp(n: Int) = ConnectorDesign.dp(context, n)
    private var start = 0f
    private var armed = false

    init {
        contentDescription = "打开串流总控"
        elevation = dp(20).toFloat()
        visibility = GONE
        addView(View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(0x38e5fff8)
            }
        }, LayoutParams(dp(32), dp(4), Gravity.CENTER))
        setOnClickListener { open.run() }
        activity.addContentView(this, LayoutParams(dp(72), dp(26), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    }

    fun update(enabled: Boolean, blocked: Boolean) {
        visibility = if (enabled && !blocked) VISIBLE else GONE
        if (blocked || !enabled) armed = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { start = event.y; armed = true }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> armed = false
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (armed && (event.y - start >= dp(16) || event.actionMasked == MotionEvent.ACTION_UP)) {
                    armed = false
                    performClick()
                }
            }
        }
        return true
    }
}
