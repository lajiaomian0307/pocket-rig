package com.gameconnector.hud

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gameconnector.display.StreamProfile
import com.gameconnector.ui.ConnectorDesign

class ReconnectBanner(activity: Activity, retry: Runnable, cancel: Runnable) : LinearLayout(activity) {
    private val message = TextView(activity)

    fun showAttempt(attempt: Int) {
        message.text = "连接中断，正在尝试第 $attempt/${StreamProfile.MAX_RECONNECT_ATTEMPTS} 次重连…"
        visibility = View.VISIBLE
    }

    init {
        val density = resources.displayMetrics.density
        val padding = (12 * density).toInt()
        setPadding(padding, 0, padding, 0)
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        elevation = 40 * density
        background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_SURFACE,
            ConnectorDesign.BORDER_ELEVATED, 14)
        message.setTextColor(ConnectorDesign.TEXT_PRIMARY)
        addView(message)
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
