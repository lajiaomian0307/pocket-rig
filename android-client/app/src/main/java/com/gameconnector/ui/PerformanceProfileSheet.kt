package com.gameconnector.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.gameconnector.display.*
import com.gameconnector.gamepad.*
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton

internal class PerformanceProfileSheet(
    private val activity: Activity,
    private val device: DeviceCapabilities,
    initial: GameProfile,
    private val gameName: String?,
    private val apply: (GameProfile) -> Unit,
) : BottomSheetDialog(activity) {
    private var draft = initial
    private val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(activity).apply { isFillViewport = true; addView(panel) }
    private val stick = ControllerNavigation.Stick()
    private val summary = TextView(activity)
    private val renderGroups = mutableListOf<() -> Unit>()
    private val performance get() = draft.performance

    init {
        panel.setPadding(dp(18), dp(12), dp(18), dp(24))
        panel.background = ConnectorDesign.cardDrawable(activity, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_SUBTLE, 24, 0)
        panel.addView(label(gameName ?: "全局显示、性能与手柄设置", 20f).apply {
            setTypeface(typeface, Typeface.BOLD)
        })
        summary.setTextColor(ConnectorDesign.TEXT_MUTED)
        summary.textSize = 13f
        panel.addView(summary)
        val resolutionPanel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        choices(panel, "性能模式", listOf("自动满血", "自定义"), { if (performance.autoMax) 0 else 1 }) {
            tune(performance.copy(autoMax = it == 0))
            resolutionPanel.visibility = if (performance.autoMax) View.GONE else View.VISIBLE
        }
        panel.addView(resolutionPanel)
        resolutionPanel.visibility = if (performance.autoMax) View.GONE else View.VISIBLE
        choices(resolutionPanel, "清晰度", device.heights.map { "${it}p" },
            { device.heights.indexOf(performance.resolve(device).height) }) {
            tune(performance.copy(height = device.heights[it]))
        }
        choices(resolutionPanel, "帧率上限", device.supportedRefreshRates.map { "${it}Hz" },
            { device.supportedRefreshRates.indexOf(performance.resolve(device).fps) }) {
            tune(performance.copy(fps = device.supportedRefreshRates[it]))
        }
        choices(panel, "画面比例", DisplayAspectMode.entries.map { it.shortTitle }, { performance.aspect.ordinal }) {
            tune(performance.copy(aspect = DisplayAspectMode.entries[it]))
        }
        choices(panel, "帧节奏", FramePacingMode.entries.map { it.title }, { performance.framePacing.ordinal }) {
            tune(performance.copy(framePacing = FramePacingMode.entries[it]))
        }
        choices(panel, "视频编码", StreamCodecMode.entries.map { it.title }, { performance.codec.ordinal }) {
            tune(performance.copy(codec = StreamCodecMode.entries[it]))
        }
        choices(panel, "HDR", HdrMode.entries.map { it.title }, { performance.hdr.ordinal }) {
            tune(performance.copy(hdr = HdrMode.entries[it]))
        }
        choices(panel, "声音输出", StreamAudioMode.entries.map { it.title }, { performance.audioMode.ordinal }) {
            tune(performance.copy(audioMode = StreamAudioMode.entries[it]))
        }
        val bitrate = slider("手动码率", StreamProfile.MIN_BITRATE_MBPS, 150, performance.bitrateMbps, { "$it Mbps" }) {
            tune(performance.copy(bitrateMbps = it))
        }
        choices(panel, "码率", listOf("自动码率", "手动码率"), { if (performance.autoBitrate) 0 else 1 }) {
            tune(performance.copy(autoBitrate = it == 0))
            bitrate.visibility = if (performance.autoBitrate) View.GONE else View.VISIBLE
        }
        panel.addView(bitrate)
        bitrate.visibility = if (performance.autoBitrate) View.GONE else View.VISIBLE

        choices(panel, "陀螺仪瞄准", listOf("关闭", "按住 LT", "始终启用"), { draft.gyroMode.ordinal }) {
            draft = draft.copy(gyroMode = GyroMode.entries[it])
        }
        panel.addView(slider("陀螺仪灵敏度", 5, 30, (draft.gyroSensitivity * 10).toInt(), { "${it / 10f}×" }) {
            draft = draft.copy(gyroSensitivity = it / 10f)
        })
        panel.addView(slider("陀螺仪微动死区", 0, 25, (draft.gyroDeadzone * 100).toInt(),
            { "${it / 100f} rad/s" }) { draft = draft.copy(gyroDeadzone = it / 100f) })
        toggle("反转陀螺仪 X 轴", { draft.gyroInvertX }) { draft = draft.copy(gyroInvertX = it) }
        toggle("反转陀螺仪 Y 轴", { draft.gyroInvertY }) { draft = draft.copy(gyroInvertY = it) }
        choices(panel, "手机震动强度", listOf("关闭", "低", "中", "强"), { draft.rumbleStrength.ordinal }) {
            draft = draft.copy(rumbleStrength = RumbleStrength.entries[it])
        }
        toggle("无震动手柄使用手机震动", { draft.forcePhoneRumble }) { draft = draft.copy(forcePhoneRumble = it) }
        choices(panel, "摇杆曲线", listOf("线性", "精密瞄准", "快速响应"), { draft.stickCurve.ordinal }) {
            draft = draft.copy(stickCurve = StickCurve.entries[it])
        }
        panel.addView(slider("实体摇杆内死区", 0, 30, (draft.physicalDeadzone * 100).toInt(), { "$it%" }) {
            draft = draft.copy(physicalDeadzone = it / 100.0)
        })
        choices(panel, "实体按键映射", listOf("Xbox", "Nintendo"), { if (draft.swapNintendoButtons) 1 else 0 }) {
            draft = draft.copy(swapNintendoButtons = it == 1)
        }
        panel.addView(slider("虚拟手柄透明度", 10, 100, draft.gamepadOpacity, { "$it%" }) {
            draft = draft.copy(gamepadOpacity = it)
        })
        choices(panel, "串流视野", StreamViewScope.entries.map { it.label }, { draft.viewScope.ordinal }) {
            draft = draft.copy(viewScope = StreamViewScope.entries[it])
        }
        choices(panel, "配置更改", listOf("取消", "应用"), { -1 }, primaryIndex = 1) {
            if (it == 1) apply(draft)
            dismiss()
        }
        refresh()
        setContentView(scroll)
        setOnShowListener { behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED }
    }

    private fun dp(value: Int) = ConnectorDesign.dp(activity, value)
    private fun label(value: String, size: Float) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(ConnectorDesign.TEXT_PRIMARY)
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun toggle(title: String, current: () -> Boolean, choose: (Boolean) -> Unit) =
        choices(panel, title, listOf("关闭", "开启"), { if (current()) 1 else 0 }) { choose(it == 1) }

    private fun choices(parent: LinearLayout, title: String, values: List<String>, current: () -> Int,
                        primaryIndex: Int? = null, choose: (Int) -> Unit) {
        parent.addView(label(title, 14f))
        values.indices.chunked(3).forEach { group ->
            val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            for (index in group) {
                val item = MaterialButton(activity).apply {
                    text = values[index]
                    isAllCaps = false
                    textSize = 13f
                    minWidth = 0
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    minHeight = dp(44)
                    cornerRadius = dp(999)
                    insetTop = dp(2)
                    insetBottom = dp(2)
                    setOnClickListener { choose(index); refresh() }
                }
                ControllerNavigation.focusable(item)
                renderGroups += {
                    val selected = index == current()
                    item.isSelected = selected
                    item.backgroundTintList = ColorStateList.valueOf(when {
                        index == primaryIndex -> ConnectorDesign.TEXT_PRIMARY
                        selected -> ConnectorDesign.BLUE_SOFT
                        else -> ConnectorDesign.BG_SURFACE_ELEVATED
                    })
                    item.strokeWidth = if (selected) dp(1) else 1
                    item.strokeColor = ColorStateList.valueOf(
                        if (selected) ConnectorDesign.ACCENT_BLUE else ConnectorDesign.BORDER_SUBTLE)
                    item.setTextColor(if (index == primaryIndex) ConnectorDesign.INK_DARK else ConnectorDesign.TEXT_PRIMARY)
                }
                row.addView(item, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(5) })
            }
            parent.addView(row)
        }
    }

    private fun slider(title: String, min: Int, max: Int, initial: Int,
                       format: (Int) -> String, change: (Int) -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val label = label("$title · ${format(initial)}", 14f)
        addView(label)
        val bar = SeekBar(activity).apply {
            this.max = max - min
            progressTintList = ColorStateList.valueOf(ConnectorDesign.ACCENT_BLUE)
            thumbTintList = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
            progress = initial.coerceIn(min, max) - min
            contentDescription = title
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(view: SeekBar) = Unit
                override fun onStopTrackingTouch(view: SeekBar) = Unit
                override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                    label.text = "$title · ${format(value + min)}"
                    change(value + min)
                }
            })
        }
        ControllerNavigation.focusable(bar)
        addView(bar)
    }

    private fun tune(value: StreamPerformanceConfig) {
        draft = draft.copy(performance = value)
        updateSummary()
    }

    private fun refresh() {
        updateSummary()
        renderGroups.forEach { it() }
    }

    private fun updateSummary() {
        val spec = performance.aspect.resolve(performance.resolve(device))
        summary.text = "${spec.width}×${spec.height} @ ${spec.fps}Hz · ${spec.bitrateMbps} Mbps"
    }

    private fun move(direction: Int) {
        val focused = scroll.findFocus()
        if (focused is SeekBar && (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT)) {
            val step = if (direction == View.FOCUS_LEFT) -1 else 1
            focused.progress = (focused.progress + step).coerceIn(0, focused.max)
        } else ControllerNavigation.move(scroll, direction)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!ControllerNavigation.isPad(event)) return super.dispatchKeyEvent(event)
        val direction = ControllerNavigation.direction(event.keyCode)
        if (direction != 0) {
            if (event.action == KeyEvent.ACTION_DOWN) move(direction)
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_A || event.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B) dismiss()
                else scroll.findFocus()?.performClick() ?: move(View.FOCUS_DOWN)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return super.dispatchGenericMotionEvent(event)
        val direction = stick.direction(event)
        if (direction != 0) move(direction)
        return true
    }
}
