package com.gameconnector.hud

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.ui.ConnectorDesign
import com.gameconnector.ui.ConnectorDesign.installPressScale
import com.limelight.R
import com.limelight.nvstream.jni.MoonBridge
import java.util.Locale
import kotlin.math.roundToInt

enum class HudVisibility {
    HIDDEN,
    BRIEF,
    EXPANDED,
}

data class HudTelemetry(
    val fpsText: String = "— FPS",
    val decodeText: String = "— ms",
    val rttText: String = "—",
    val lossText: String = "—",
    val bitrateText: String = "— Mbps",
    val codecText: String = "HEVC",
    val hasSample: Boolean = false,
    val routeText: String = "",
    val lossPct: Double? = null,
    val consecutiveHighLossSamples: Int = 0,
)

/**
 * Three-state low-overhead performance badge (HIDDEN / BRIEF / EXPANDED).
 * When HIDDEN, both badge and floating actions are GONE — zero residual pixels on screen.
 */
class PerformanceHud @JvmOverloads constructor(
    activity: Activity,
    persistPreference: Boolean = true,
    private val showActions: Boolean = true,
) : TextView(activity) {
    private val prefs = if (persistPreference) activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) else null
    private val density = resources.displayMetrics.density
    private var brief = "— FPS"
    private var detail = "等待串流数据"
    private var insets = SafeAreaInsetsHelper.Margins(0, 0, 0, 0)
    private var safeAreaCallback: ((SafeAreaInsetsHelper.Margins) -> Unit)? = null
    private var openControlsAction: (() -> Unit)? = null
    private var actionsBar: LinearLayout? = null

    var hudVisibility: HudVisibility = readInitialVisibility(prefs)
        private set

    var latestTelemetry: HudTelemetry = HudTelemetry()
        private set

    var routeLabel: String = ""
        set(value) {
            field = value.trim()
            latestTelemetry = latestTelemetry.copy(routeText = field)
            if (hudVisibility == HudVisibility.EXPANDED) text = expandedText()
            onTelemetryUpdated?.invoke(latestTelemetry)
        }

    var onTelemetryUpdated: ((HudTelemetry) -> Unit)? = null
    var onVisibilityChanged: ((HudVisibility) -> Unit)? = null

    private fun dp(n: Int) = (n * density).roundToInt()

    init {
        text = brief
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextColor(ConnectorDesign.EMERALD)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xEB1A1A22.toInt(), 0xD909090B.toInt())
        ).apply {
            cornerRadius = dp(17).toFloat()
            setStroke(dp(1).coerceAtLeast(1), ConnectorDesign.BORDER_ELEVATED)
        }
        elevation = dp(12).toFloat()
        setOnClickListener {
            when (hudVisibility) {
                HudVisibility.BRIEF -> setHudVisibility(HudVisibility.EXPANDED, persist = false)
                HudVisibility.EXPANDED -> setHudVisibility(HudVisibility.BRIEF, persist = false)
                HudVisibility.HIDDEN -> Unit
            }
        }
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(this, FrameLayout.LayoutParams(-2, -2,
            (if (showActions) Gravity.TOP else Gravity.BOTTOM) or Gravity.LEFT))
        if (showActions) createActionsBar(content)
        applyVisibilityState()

        SafeAreaInsetsHelper.attach(activity.window, content) { margins ->
            insets = margins
            safeAreaCallback?.invoke(margins)
            updateMargins()
        }
    }

    private fun createActionsBar(content: ViewGroup) {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(12).toFloat()
            visibility = GONE
        }
        val panelChip = buildActionChip(
            iconRes = R.drawable.ic_gc_settings,
            label = "总控",
            description = "打开控制面板",
            accent = ConnectorDesign.TEXT_PRIMARY
        ) {
            setHudVisibility(HudVisibility.BRIEF, persist = false)
            openControlsAction?.invoke()
        }
        val hideChip = buildActionChip(
            iconRes = R.drawable.ic_gc_close,
            label = "隐藏",
            description = "隐藏浮窗",
            accent = ConnectorDesign.TEXT_MUTED
        ) {
            setHudVisibility(HudVisibility.HIDDEN, persist = true)
            Toast.makeText(context, "性能浮窗已隐藏，按返回键可在总控抽屉重新开启", Toast.LENGTH_SHORT).show()
        }
        bar.addView(panelChip)
        bar.addView(hideChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        actionsBar = bar
        content.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
        addOnLayoutChangeListener { _, _, top, right, _, _, _, _, _ ->
            bar.translationX = (right + dp(6)).toFloat()
            bar.translationY = top.toFloat()
        }
    }

    private fun buildActionChip(
        iconRes: Int,
        label: String,
        description: String,
        accent: Int,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = description
        isClickable = true
        isFocusable = true
        setPadding(dp(10), dp(7), dp(11), dp(7))
        background = GradientDrawable().apply {
            setColor(0xEB131318.toInt())
            setStroke(dp(1).coerceAtLeast(1), if (accent == ConnectorDesign.TEXT_PRIMARY) ConnectorDesign.BORDER_ELEVATED else ConnectorDesign.BORDER_SUBTLE)
            cornerRadius = dp(17).toFloat()
        }
        addView(ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(accent)
        }, LinearLayout.LayoutParams(dp(15), dp(15)))
        addView(TextView(context).apply {
            text = label
            textSize = 11.5f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(5), 0, 0, 0)
        })
        installPressScale()
        setOnClickListener { onClick() }
    }

    private fun updateMargins() {
        val lp = layoutParams as? FrameLayout.LayoutParams ?: return
        val rightReserve = insets.right + if (hudVisibility == HudVisibility.EXPANDED) dp(128) else 0
        if (lp.leftMargin != insets.left || lp.topMargin != insets.top ||
            lp.rightMargin != rightReserve || lp.bottomMargin != insets.bottom) {
            lp.setMargins(insets.left, insets.top, rightReserve, insets.bottom)
            layoutParams = lp
        }
    }

    private fun expandedText() = if (routeLabel.isBlank()) detail else "$detail  |  $routeLabel"

    private fun applyVisibilityState() {
        when (hudVisibility) {
            HudVisibility.HIDDEN -> {
                visibility = GONE
                actionsBar?.visibility = GONE
            }
            HudVisibility.BRIEF -> {
                text = brief
                visibility = VISIBLE
                actionsBar?.visibility = GONE
            }
            HudVisibility.EXPANDED -> {
                text = expandedText()
                visibility = VISIBLE
                actionsBar?.visibility = VISIBLE
            }
        }
        updateMargins()
    }

    fun setHudVisibility(mode: HudVisibility, persist: Boolean = true) {
        hudVisibility = mode
        if (persist) {
            val persisted = if (mode == HudVisibility.HIDDEN) MODE_HIDDEN else MODE_BRIEF
            prefs?.edit()?.putString(KEY_MODE, persisted)?.apply()
        }
        applyVisibilityState()
        onVisibilityChanged?.invoke(mode)
    }

    fun toggleHidden(): Boolean {
        val next = if (hudVisibility == HudVisibility.HIDDEN) HudVisibility.BRIEF else HudVisibility.HIDDEN
        setHudVisibility(next, persist = true)
        return hudVisibility != HudVisibility.HIDDEN
    }

    fun bindEditor(safe: (SafeAreaInsetsHelper.Margins) -> Unit, open: () -> Unit) {
        safeAreaCallback = safe
        openControlsAction = open
        safe(insets)
    }


    fun sample(fps: Float, decodeMs: Float, rtt: Int, packets: Long, mbps: Float, format: Int) {
        post {
            val total = packets ushr 32
            val lost = packets and 0xffffffffL
            val lossPct = if (total == 0L) null else lost * 100.0 / total
            val loss = lossPct?.let { String.format(Locale.US, "%.2f%%", it) } ?: "—"
            val codec = when {
                format and MoonBridge.VIDEO_FORMAT_MASK_H265 != 0 -> "HEVC"
                format and MoonBridge.VIDEO_FORMAT_MASK_AV1 != 0 -> "AV1"
                else -> "H.264"
            }
            val network = if (rtt < 0) "—" else "$rtt ms"
            val roundedFps = "${fps.roundToInt()} FPS"
            val decodeStr = String.format(Locale.US, "%.1f ms", decodeMs)
            val bitrateStr = String.format(Locale.US, "%.1f Mbps", mbps)

            setTextColor(healthColor(rtt, lossPct ?: 0.0))
            brief = roundedFps
            detail = String.format(
                Locale.US,
                "%s  |  解码 %s  |  RTT %s\n丢包 %s  |  %s  |  %s",
                brief, decodeStr, network, loss, bitrateStr, codec
            )
            latestTelemetry = HudTelemetry(
                fpsText = roundedFps,
                decodeText = decodeStr,
                rttText = network,
                lossText = loss,
                bitrateText = bitrateStr,
                codecText = codec,
                hasSample = true,
                routeText = routeLabel,
                lossPct = lossPct,
                // Label refreshes also notify the drawer. Only decoded samples count here.
                consecutiveHighLossSamples = if (lossPct != null && lossPct >= 3.0)
                    latestTelemetry.consecutiveHighLossSamples + 1 else 0,
            )
            onTelemetryUpdated?.invoke(latestTelemetry)
            if (isAttachedToWindow && hudVisibility != HudVisibility.HIDDEN) {
                text = if (hudVisibility == HudVisibility.EXPANDED) expandedText() else brief
            }
        }
    }

    companion object {
        internal fun healthColor(rtt: Int, loss: Double) = when {
            rtt >= 60 || loss >= 2.0 -> ConnectorDesign.DANGER_RED
            rtt >= 25 || loss >= 0.5 -> ConnectorDesign.WARNING_AMBER
            else -> ConnectorDesign.EMERALD
        }

        private const val PREFS_NAME = "gc.hud"
        private const val KEY_MODE = "visibility_mode"
        private const val MODE_HIDDEN = "hidden"
        private const val MODE_BRIEF = "brief"

        private fun readInitialVisibility(prefs: android.content.SharedPreferences?): HudVisibility {
            return if (prefs?.getString(KEY_MODE, MODE_HIDDEN) != MODE_BRIEF) {
                HudVisibility.HIDDEN
            } else {
                HudVisibility.BRIEF
            }
        }
    }
}
