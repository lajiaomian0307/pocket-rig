package com.gameconnector.hud

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.display.WindowRect
import com.gameconnector.ui.ConnectorDesign
import com.gameconnector.ui.ConnectorDesign.installPressScale

class OcclusionTracker(private val debounceMs: Long = AUTO_FOCUS_DEBOUNCE_MS) {
    var occluded: Boolean = false
        private set
    var foregroundMatch: Boolean? = null
        private set
    var virtualDisplayActive: Boolean? = null
        private set
    var showBanner: Boolean = false
        private set

    private var lastAutoFocusAtMs: Long = -debounceMs - 1L
    private var autoAttemptedInEpisode: Boolean = false

    /**
     * Updates occlusion state from a PC Hub status poll.
     * Returns true when a debounced background `focusGame` attempt should be triggered automatically.
     */
    fun onStatus(
        isGameOnly: Boolean,
        running: Boolean,
        occludedNow: Boolean?,
        foregroundNow: Boolean?,
        virtualDisplayNow: Boolean?,
        nowMs: Long,
    ): Boolean {
        foregroundMatch = if (running) foregroundNow else null
        virtualDisplayActive = if (running) virtualDisplayNow else null
        val activeOcclusion = running && occludedNow == true
        occluded = activeOcclusion
        if (!activeOcclusion) {
            autoAttemptedInEpisode = false
            showBanner = false
            return false
        }
        if (!isGameOnly) {
            showBanner = false
            return false
        }
        if (!autoAttemptedInEpisode && nowMs - lastAutoFocusAtMs >= debounceMs) {
            autoAttemptedInEpisode = true
            lastAutoFocusAtMs = nowMs
            showBanner = false
            return true
        }
        showBanner = true
        return false
    }

    fun onScopeChanged(isGameOnly: Boolean) {
        showBanner = isGameOnly && occluded && autoAttemptedInEpisode
    }

    companion object {
        const val AUTO_FOCUS_DEBOUNCE_MS = 6_500L
        const val BANNER_TEXT = "游戏窗口被电脑其他窗口遮挡 · 点此置顶游戏"
        const val DRAWER_OCCLUDED_HINT = "游戏窗口被电脑窗口遮挡 · 请点下方置顶"

        @JvmStatic
        fun formatScopeHint(
            isGameOnly: Boolean,
            rect: WindowRect?,
            cropped: Boolean,
            occluded: Boolean,
        ): String {
            if (!isGameOnly) return "当前显示完整电脑画面"
            if (occluded) return DRAWER_OCCLUDED_HINT
            if (rect == null) return "等待游戏窗口 · 暂时显示完整电脑画面"
            if (rect.coversMonitor) return "游戏已全屏 · 自动贴合"
            if (!cropped) return "窗口过小 · 暂时显示完整电脑画面"
            return "已锁定游戏窗口 · ${rect.clientWidth}×${rect.clientHeight}"
        }
    }
}

class GameOcclusionBanner(
    activity: Activity,
    onFocusRequested: Runnable,
) : FrameLayout(activity) {

    private fun dp(v: Int) = ConnectorDesign.dp(context, v)
    private val pill: LinearLayout
    private val labelView: TextView
    private var bottomSafeInset: Int = 0

    init {
        visibility = GONE
        elevation = dp(22).toFloat()

        pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = OcclusionTracker.BANNER_TEXT
            isClickable = true
            isFocusable = true
            background = ConnectorDesign.pillDrawable(
                context,
                fillColor = 0xEB1F170B.toInt(),
                strokeColor = 0xB8FFB84D.toInt(),
            )
            setPadding(dp(14), dp(7), dp(14), dp(7))

            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ConnectorDesign.WARNING_AMBER)
                }
            }
            addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)))

            labelView = TextView(context).apply {
                text = OcclusionTracker.BANNER_TEXT
                textSize = 12.5f
                maxLines = 1
                setTextColor(ConnectorDesign.WARNING_AMBER)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            addView(labelView)
            installPressScale()
            setOnClickListener { onFocusRequested.run() }
        }

        addView(pill, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(this, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(28)
        })
    }

    fun updateSafeArea(margins: SafeAreaInsetsHelper.Margins) {
        bottomSafeInset = margins.bottom
        val lp = layoutParams as? LayoutParams ?: return
        lp.bottomMargin = bottomSafeInset.coerceAtLeast(dp(6)) + dp(24)
        layoutParams = lp
    }

    fun updateVisibility(visible: Boolean) {
        visibility = if (visible) VISIBLE else GONE
    }
}
