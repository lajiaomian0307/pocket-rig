package com.gameconnector.hud

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class ReconnectBanner(activity: Activity, retry: Runnable, cancel: Runnable) : LinearLayout(activity) {
    init {
        val density = resources.displayMetrics.density
        val padding = (12 * density).toInt()
        setPadding(padding, 0, padding, 0)
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        elevation = 40 * density
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xF0112030.toInt())
            cornerRadius = 14 * density
            setStroke(density.toInt().coerceAtLeast(1), 0xFF1CE8A5.toInt())
        }
        addView(TextView(activity).apply {
            text = "正在无感重连…"
            setTextColor(0xFFDAFFF2.toInt())
        })
        addView(Button(activity).apply {
            text = "重试"
            setOnClickListener { retry.run() }
        })
        addView(Button(activity).apply {
            text = "取消"
            setOnClickListener { cancel.run() }
        })
        visibility = View.GONE
        activity.findViewById<FrameLayout>(android.R.id.content).addView(this,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = padding * 2
            })
    }
}
