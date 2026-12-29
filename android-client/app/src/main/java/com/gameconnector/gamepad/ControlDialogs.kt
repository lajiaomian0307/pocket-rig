package com.gameconnector.gamepad

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.*
import com.gameconnector.ui.ConnectorDesign
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.limelight.R
import java.util.UUID
import kotlin.math.roundToInt

internal fun Context.dialog() = MaterialAlertDialogBuilder(ContextThemeWrapper(this, R.style.ConnectorTheme))

/** Small, live property sheet. Dragging a slider updates the preview underneath. */
internal class Properties(private val context: Context) {
    private val column = LinearLayout(ContextThemeWrapper(context, R.style.ConnectorTheme)).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(8), dp(22), dp(8))
    }

    fun slider(name: String, value: Double, min: Int, max: Int, change: (Double) -> Unit) {
        val label = TextView(column.context).apply { textSize = 15f; setTextColor(ConnectorDesign.TEXT_PRIMARY) }
        column.addView(label)
        column.addView(SeekBar(column.context).apply {
            this.max = max - min
            progress = (value * 100).roundToInt() - min
            label.text = "$name   ${progress + min}%"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(v: SeekBar) = Unit
                override fun onStopTrackingTouch(v: SeekBar) = Unit
                override fun onProgressChanged(v: SeekBar, n: Int, user: Boolean) {
                    if (user) {
                        label.text = "$name   ${n + min}%"
                        change((n + min) / 100.0)
                    }
                }
            })
        }, LinearLayout.LayoutParams(-1, column.dp(45)))
    }

    fun toggle(name: String, checked: Boolean, change: (Boolean) -> Unit) {
        column.addView(CheckBox(column.context).apply {
            text = name
            isChecked = checked
            setOnCheckedChangeListener { _, on -> change(on) }
        })
    }

    fun mode(mode: Press?, change: (Press) -> Unit) {
        val group = RadioGroup(column.context).apply { orientation = RadioGroup.HORIZONTAL }
        listOf("按住", "锁存", "连发").forEachIndexed { i, title ->
            val item = RadioButton(column.context).apply {
                id = View.generateViewId()
                text = title
            }
            group.addView(item)
            if (i == (mode ?: Press.MOMENTARY).ordinal) item.isChecked = true
        }
        group.setOnCheckedChangeListener { _, id ->
            val index = group.indexOfChild(group.findViewById(id))
            if (index >= 0) change(Press.entries[index])
        }
        column.addView(group)
    }

    fun show(title: String, finish: (Boolean) -> Unit) {
        val dlg = context.dialog().setTitle(title).setView(ScrollView(column.context).apply { addView(column) })
            .setPositiveButton("完成") { _, _ -> finish(true) }
            .setNegativeButton("取消") { _, _ -> finish(false) }
            .setOnCancelListener { finish(false) }.show()
        dlg.window?.setDimAmount(.23f)
    }
}

internal fun globalProperties(context: Context, initial: PadSettings, preview: (PadSettings) -> Unit,
                              finish: (Boolean) -> Unit) {
    var settings = initial
    fun apply(next: PadSettings) { settings = next; preview(next) }
    Properties(context).apply {
        slider("全局透明度", initial.globalOpacity, 0, 100) { apply(settings.copy(globalOpacity = it)) }
        slider("左摇杆死区", initial.leftStickDeadzone, 0, 100) { apply(settings.copy(leftStickDeadzone = it)) }
        slider("右摇杆死区", initial.rightStickDeadzone, 0, 100) { apply(settings.copy(rightStickDeadzone = it)) }
        slider("全局视角灵敏度", initial.touchLookSensitivity, 5, 400) { apply(settings.copy(touchLookSensitivity = it)) }
        toggle("连接实体手柄时自动隐藏", initial.autoHideOnPhysicalGamepad) { apply(settings.copy(autoHideOnPhysicalGamepad = it)) }
        toggle("按键触觉微震动", initial.hapticFeedback) { apply(settings.copy(hapticFeedback = it)) }
        show("全局设置", finish)
    }
}

internal fun controlProperties(context: Context, initial: Control, preview: (Control) -> Unit,
                               finish: (Boolean) -> Unit) {
    var c = initial
    fun apply(next: Control) { c = next; preview(next) }
    Properties(context).apply {
        if (c.isPad) {
            slider("宽度", c.width!!, 5, 100) { apply(c.copy(width = it)) }
            slider("高度", c.height!!, 5, 100) { apply(c.copy(height = it)) }
            slider("视角灵敏度", c.sensitivity ?: 1.0, 5, 400) { apply(c.copy(sensitivity = it)) }
        } else slider("半径", c.radius!!, 2, 40) { apply(c.copy(radius = it)) }
        slider("控件透明度", c.opacity ?: 1.0, 0, 100) { apply(c.copy(opacity = it)) }
        if (c.type == Kind.JOYSTICK) {
            toggle("浮动圆心", c.floating == true) { apply(c.copy(floating = it)) }
            val stick = if (c.binding == "LEFT_STICK") "L3" else "R3"
            toggle("双击并按住触发 $stick", c.pressBinding != null) { apply(c.copy(pressBinding = if (it) stick else null)) }
        }
        if (c.type == Kind.BUTTON || c.type == Kind.MACRO_BUTTON) mode(c.mode) { apply(c.copy(mode = it)) }
        show("${initial.title} · 控件属性", finish)
    }
}

internal fun addControl(context: Context, add: (Control) -> Unit) {
    val names = Bindings.flags.keys.toTypedArray()
    fun id() = "ctrl_" + UUID.randomUUID().toString()
    context.dialog().setTitle("新增控件").setItems(arrayOf("按键", "组合宏键", "左摇杆", "右摇杆", "十字键", "触控视角区")) { _, option ->
        when (option) {
            0 -> context.dialog().setTitle("按键绑定").setItems(names) { _, i ->
                add(Control(id(), Kind.BUTTON, .5, .5, binding = names[i], radius = .06, mode = Press.MOMENTARY))
            }.show()
            1 -> {
                val selected = linkedSetOf<String>()
                val chooser = context.dialog().setTitle("组合宏键 · 至少选择两键")
                    .setMultiChoiceItems(names, BooleanArray(names.size)) { _, i, checked ->
                        if (checked) selected.add(names[i]) else selected.remove(names[i])
                    }.setPositiveButton("添加", null).setNegativeButton("取消", null).show()
                chooser.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                    if (selected.size < 2) Toast.makeText(context, "至少选择两键", Toast.LENGTH_SHORT).show()
                    else {
                        add(Control(id(), Kind.MACRO_BUTTON, .5, .5, bindings = selected.toList(), radius = .07))
                        chooser.dismiss()
                    }
                }
            }
            2, 3 -> add(Control(id(), Kind.JOYSTICK, .5, .5,
                binding = if (option == 2) "LEFT_STICK" else "RIGHT_STICK",
                pressBinding = if (option == 2) "L3" else "R3", radius = .12, floating = option == 2))
            4 -> add(Control(id(), Kind.DPAD, .5, .5, binding = "DPAD", radius = .11))
            5 -> add(Control(id(), Kind.TOUCH_LOOK_PAD, .5, .14, binding = "RIGHT_STICK",
                width = .45, height = .72, sensitivity = 1.4, opacity = .12))
        }
    }.show()
}
