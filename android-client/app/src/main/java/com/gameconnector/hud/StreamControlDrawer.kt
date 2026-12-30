package com.gameconnector.hud

import com.gameconnector.gamepad.StreamInputMode
import android.app.Activity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.DeviceCredentialStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.gameconnector.display.StreamViewScope
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.ui.ConnectorDesign
import com.gameconnector.ui.ConnectorDesign.installPressScale
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.limelight.R
import com.limelight.preferences.PreferenceConfiguration.ScaleMode

interface StreamControlCallbacks {
    val gameTitle: String
    fun routeLabel(): String = ""
    fun stabilityStepLabel(): String? = null
    fun onStabilityStepDown() {}
    fun scope(): StreamViewScope = StreamViewScope.GAME_ONLY
    fun selectScope(value: StreamViewScope) {}
    fun scopeHint(): String = "等待游戏窗口"
    fun onFocusGameWindow() {}
    fun onOpenGameMenu() {}
    fun currentScaleMode(): ScaleMode
    fun onSelectScaleMode(mode: ScaleMode)
    fun isHudVisible(): Boolean
    fun onToggleHud(): Boolean
    fun onEditVirtualGamepad()
    fun onSwitchGamepadTemplate()
    fun onToggleSoftKeyboard()
    fun inputMode(): StreamInputMode = StreamInputMode.GAME_HYBRID
    fun selectMode(mode: StreamInputMode) {}
    fun profile(): com.gameconnector.gamepad.GameProfile = com.gameconnector.gamepad.GameProfile()
    fun onOpacity(value: Int) {}
    fun onGyro() {}
    fun onRumble() {}
    fun onNintendo() {}
    fun onShortcut(value: PcShortcut) {}
    fun autoExit(): Boolean = true
    fun toggleAutoExit() {}
    fun onDisconnectOnly()
    fun onQuitGameAndDisconnect()
    fun onDrawerVisibilityChanged(open: Boolean) {}
}

/**
 * Frosted glass slide-in Stream Control Center invoked via Back gesture / HUD action.
 * Pauses & zeroes virtual gamepad inputs while open so background gameplay is never accidentally triggered.
 */
class StreamControlDrawer(
    private val activity: Activity,
    private val callbacks: StreamControlCallbacks,
) : FrameLayout(activity) {

    var isOpen: Boolean = false
        private set

    private val scrimView: View
    private val drawerPanel: LinearLayout
    private val drawerCard: LinearLayout
    private val drawerScroll: ScrollView
    private val telemetryPrimary: TextView
    private val telemetrySecondary: TextView
    private val scaleButtons = linkedMapOf<ScaleMode, LinearLayout>()
    private val scopeButtons = linkedMapOf<StreamViewScope, TextView>()
    private var displayJob: Job? = null
    private val topologyStatus = TextView(context).apply {
        setTextColor(ConnectorDesign.TEXT_PRIMARY)
        textSize = 12f
    }
    private val repair = MaterialButton(context)
    private val scopeStatus = TextView(context)
    private val modeButtons = linkedMapOf<StreamInputMode, TextView>()
    private val modeHint = TextView(context)
    private lateinit var exitBadge: TextView
    private lateinit var hudStatusBadge: TextView
    private var safeMargins = SafeAreaInsetsHelper.Margins(0, 0, 0, 0)

    private val status = TextView(context).apply {
        setTextColor(ConnectorDesign.TEXT_MUTED)
        textSize = 12f
    }
    private val opacity = android.widget.SeekBar(context).apply { max = 90 }
    private lateinit var gyroButton: TextView
    private lateinit var rumbleButton: TextView
    private lateinit var nintendoButton: TextView
    private val statusTick = object : Runnable {
        override fun run() {
            if (!isOpen) return
            val battery = context.registerReceiver(null,
                android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            val temp = battery?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
            val power = if (level >= 0 && scale > 0) "${level * 100 / scale}%" else "—"
            val heat = if (temp != Int.MIN_VALUE) "${temp / 10f}°C" else "—"
            status.text = "$power  ·  $clock  ·  $heat"
            postDelayed(this, 15000)
        }
    }

    fun navigate(direction: Int) {
        val focused = drawerScroll.findFocus()
        if (focused is android.widget.SeekBar && (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT)) {
            val delta = if (direction == View.FOCUS_LEFT) -5 else 5
            focused.progress = (focused.progress + delta).coerceIn(0, focused.max)
            callbacks.onOpacity(focused.progress + 10)
        } else com.gameconnector.gamepad.ControllerNavigation.move(drawerScroll, direction)
    }

    fun activateFocused() {
        val view = drawerScroll.findFocus()
        if (view == null) navigate(View.FOCUS_DOWN) else view.performClick()
    }

    private fun dp(v: Int) = ConnectorDesign.dp(context, v)

    init {
        visibility = GONE
        elevation = dp(28).toFloat()

        // Tapping outside the drawer closes it immediately
        scrimView = View(context).apply {
            setBackgroundColor(0x9909090B.toInt())
            alpha = 0f
            setOnClickListener { close() }
        }
        addView(scrimView, LayoutParams(-1, -1))

        // Side drawer 3-zone panel (fixed header + scrollable controls + pinned exit footer)
        drawerPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(ConnectorDesign.BG_SURFACE, ConnectorDesign.BG_OBSIDIAN)
            ).apply {
                setStroke(1, ConnectorDesign.BORDER_ELEVATED)
                cornerRadius = dp(20).toFloat()
            }
            elevation = dp(16).toFloat()
        }

        // Fixed header container
        val headerWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        // 1. Live Telemetry Header
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ConnectorDesign.EMERALD)
            }
        }
        headerRow.addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)))
        headerRow.addView(TextView(context).apply {
            text = callbacks.gameTitle.ifBlank { "串流总控中心" }
            textSize = 17f
            maxLines = 1
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))

        val closeBtn = ImageButton(context).apply {
            contentDescription = "关闭总控抽屉"
            setImageResource(R.drawable.ic_gc_close)
            setColorFilter(ConnectorDesign.TEXT_MUTED)
            background = ConnectorDesign.pillDrawable(context, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_SUBTLE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            installPressScale()
            setOnClickListener { close() }
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        headerWrap.addView(headerRow)

        val telemetryBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_OBSIDIAN, ConnectorDesign.BORDER_SUBTLE, 12)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        telemetryPrimary = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
        }
        telemetrySecondary = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(ConnectorDesign.TEXT_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        updateTelemetry(HudTelemetry())
        telemetryBox.addView(telemetryPrimary)
        telemetryBox.addView(telemetrySecondary)
        headerWrap.addView(telemetryBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        drawerPanel.addView(headerWrap, LinearLayout.LayoutParams(-1, -2))

        drawerScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            clipToPadding = false
            overScrollMode = OVER_SCROLL_NEVER
        }

        drawerCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(10))
        }

        callbacks.stabilityStepLabel()?.let { label ->
            drawerCard.addView(MaterialButton(context).apply {
                text = "一键稳连降档（$label）"
                isAllCaps = false
                isFocusable = true
                textSize = 13f
                minHeight = dp(44)
                cornerRadius = dp(999)
                backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BLUE_SOFT)
                strokeColor = ColorStateList.valueOf(ConnectorDesign.ACCENT_BLUE)
                strokeWidth = dp(1)
                setTextColor(ConnectorDesign.TEXT_PRIMARY)
                installPressScale()
                setOnClickListener {
                    close(immediate = true)
                    callbacks.onStabilityStepDown()
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }

        // 2. Display Scope (Game Window Focus vs Full PC Screen)
        drawerCard.addView(sectionLabel("显示范围"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        val scopes = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_OBSIDIAN, ConnectorDesign.BORDER_SUBTLE, 22, 0)
            val p = dp(4)
            setPadding(p, p, p, p)
        }
        StreamViewScope.values().forEachIndexed { idx, scope ->
            val button = TextView(context).apply {
                text = scope.label
                gravity = Gravity.CENTER
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    callbacks.selectScope(scope)
                    refreshScope()
                }
            }
            scopeButtons[scope] = button
            scopes.addView(button, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                if (idx > 0) marginStart = dp(4)
            })
        }
        drawerCard.addView(scopes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        scopeStatus.textSize = 11f
        scopeStatus.setTextColor(ConnectorDesign.TEXT_MUTED)
        scopeStatus.setPadding(dp(2), dp(4), 0, 0)
        drawerCard.addView(scopeStatus)
        topologyStatus.setOnClickListener { if (repair.isEnabled) repair.performClick() }
        drawerCard.addView(status)
        drawerCard.addView(topologyStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        drawerCard.addView(repair.apply {
            text = "修复独立虚拟屏"
            textSize = 12f
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ELEVATED)
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
            strokeWidth = dp(1)
            installPressScale()
            setOnClickListener { monitorDisplay(true) }
        })

        val quickActionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val focusGameBtn = MaterialButton(context).apply {
            text = "拉起游戏到最前"
            contentDescription = "拉起游戏到最前"
            isAllCaps = false
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            icon = ContextCompat.getDrawable(context, R.drawable.ic_gc_play)
            iconTint = ColorStateList.valueOf(ConnectorDesign.INK_DARK)
            iconSize = dp(13)
            iconPadding = dp(4)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(999)
            minHeight = dp(34)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(8), 0, dp(8), 0)
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
            setTextColor(ConnectorDesign.INK_DARK)
            installPressScale()
            setOnClickListener {
                callbacks.onFocusGameWindow()
                refreshScope()
            }
        }
        val gameMenuBtn = MaterialButton(context).apply {
            text = "游戏设置 (F1)"
            contentDescription = "打开游戏内置设置"
            isAllCaps = false
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            icon = ContextCompat.getDrawable(context, R.drawable.ic_gc_settings)
            iconTint = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
            iconSize = dp(13)
            iconPadding = dp(4)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(999)
            minHeight = dp(34)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(8), 0, dp(8), 0)
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ELEVATED)
            strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
            strokeWidth = dp(1)
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            installPressScale()
            setOnClickListener {
                close(immediate = true)
                callbacks.onOpenGameMenu()
            }
        }
        quickActionRow.addView(focusGameBtn, LinearLayout.LayoutParams(0, dp(34), 1f))
        quickActionRow.addView(gameMenuBtn, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(6) })
        drawerCard.addView(quickActionRow, LinearLayout.LayoutParams(-1, dp(34)).apply { topMargin = dp(6) })

        // 3. Instant Aspect Ratio Switcher
        drawerCard.addView(sectionLabel("画面比例快切 · 零重连即时生效"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val aspectRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_OBSIDIAN, ConnectorDesign.BORDER_SUBTLE, 22, 0)
            val p = dp(4)
            setPadding(p, p, p, p)
        }
        val aspectSpecs = listOf(
            Triple(ScaleMode.FIT, "16:9 适配", R.drawable.ic_gc_aspect_16_9),
            Triple(ScaleMode.STRETCH, "全屏拉伸", R.drawable.ic_gc_aspect_stretch),
            Triple(ScaleMode.FILL, "等比铺满", R.drawable.ic_gc_aspect_wide),
        )
        aspectSpecs.forEachIndexed { idx, (mode, label, iconRes) ->
            val seg = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = label
                isClickable = true
                isFocusable = true
                setPadding(dp(6), dp(7), dp(6), dp(7))
                addView(ImageView(context).apply {
                    tag = "icon"
                    setImageResource(iconRes)
                }, LinearLayout.LayoutParams(dp(16), dp(16)))
                addView(TextView(context).apply {
                    tag = "label"
                    text = label
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, dp(3), 0, 0)
                })
                installPressScale()
                setOnClickListener {
                    callbacks.onSelectScaleMode(mode)
                    refreshScaleSelection()
                }
            }
            scaleButtons[mode] = seg
            aspectRow.addView(seg, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx > 0) marginStart = dp(4)
            })
        }
        drawerCard.addView(aspectRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // 4. Input Mode Switcher
        drawerCard.addView(sectionLabel("操控模式"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val modes = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_OBSIDIAN, ConnectorDesign.BORDER_SUBTLE, 22, 0)
            val p = dp(4)
            setPadding(p, p, p, p)
        }
        StreamInputMode.values().forEachIndexed { idx, mode ->
            val button = TextView(context).apply {
                text = mode.label
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setOnClickListener {
                    callbacks.selectMode(mode)
                    close(true)
                }
            }
            modeButtons[mode] = button
            modes.addView(button, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                if (idx > 0) marginStart = dp(4)
            })
        }
        drawerCard.addView(modes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        modeHint.textSize = 11f
        modeHint.setTextColor(ConnectorDesign.TEXT_MUTED)
        modeHint.setPadding(dp(2), dp(4), 0, 0)
        drawerCard.addView(modeHint)

        // 5. Compact 2-Column Controls & Tools Grid
        drawerCard.addView(sectionLabel("操控与辅助工具"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(buildToolTile(
            iconRes = R.drawable.ic_gc_gamepad,
            title = "编辑虚拟手柄",
            subtitle = "拖拽调整按键"
        ) {
            close(immediate = true)
            callbacks.onEditVirtualGamepad()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row1.addView(buildToolTile(
            iconRes = R.drawable.ic_gc_settings,
            title = "切换手柄方案",
            subtitle = "4 套模板快切"
        ) {
            callbacks.onSwitchGamepadTemplate()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        drawerCard.addView(row1, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val row2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val hudTile = buildToolTile(
            iconRes = R.drawable.ic_gc_hud,
            title = "性能浮窗",
            subtitle = if (callbacks.isHudVisible()) "当前：已显示" else "当前：彻底隐藏",
            subtitleViewOut = { hudStatusBadge = it }
        ) {
            val visibleNow = callbacks.onToggleHud()
            updateHudTile(visibleNow)
        }
        row2.addView(hudTile, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(buildToolTile(
            iconRes = R.drawable.ic_gc_keyboard,
            title = "软键盘",
            subtitle = "弹窗与文字输入"
        ) {
            close(true)
            callbacks.onToggleSoftKeyboard()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        drawerCard.addView(row2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val row3 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(buildToolTile(R.drawable.ic_gc_settings, "游戏退出后自动返回首页", "", { exitBadge = it }) {
            callbacks.toggleAutoExit()
            refreshModes()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        drawerCard.addView(row3, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val hardware = LinearLayout(context)
        gyroButton = quickButton(hardware, "陀螺仪") { callbacks.onGyro(); refreshAugmentation() }
        rumbleButton = quickButton(hardware, "震动") { callbacks.onRumble(); refreshAugmentation() }
        nintendoButton = quickButton(hardware, "按键映射") { callbacks.onNintendo(); refreshAugmentation() }
        drawerCard.addView(hardware)

        drawerCard.addView(sectionLabel("虚拟手柄透明度"))
        opacity.progressTintList = ColorStateList.valueOf(ConnectorDesign.ACCENT_BLUE)
        opacity.thumbTintList = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
        opacity.contentDescription = "虚拟手柄透明度"
        opacity.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
            override fun onProgressChanged(bar: android.widget.SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser) callbacks.onOpacity(value + 10)
                bar.contentDescription = "虚拟手柄透明度 ${value + 10}%"
            }
        })
        drawerCard.addView(opacity)

        val keys = LinearLayout(context)
        for (key in arrayOf(PcShortcut.F1, PcShortcut.ESC, PcShortcut.TAB,
                            PcShortcut.FULLSCREEN, PcShortcut.SCREENSHOT)) {
            quickButton(keys, when (key) {
                PcShortcut.F1 -> "F1"
                PcShortcut.FULLSCREEN -> "Alt+Enter"
                PcShortcut.SCREENSHOT -> "截图"
                else -> key.title
            }) { callbacks.onShortcut(key) }
        }
        drawerCard.addView(keys)


        drawerScroll.addView(drawerCard)
        drawerPanel.addView(drawerScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // 6. Pinned Bottom Session Exit Footer — ALWAYS visible without scrolling!
        val divider = View(context).apply { setBackgroundColor(ConnectorDesign.BORDER_ELEVATED) }
        drawerPanel.addView(divider, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))

        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(9), dp(14), dp(10))
        }
        val disconnectBtn = MaterialButton(context).apply {
            text = "仅断开"
            isAllCaps = false
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            icon = ContextCompat.getDrawable(context, R.drawable.ic_gc_disconnect)
            iconTint = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
            iconSize = dp(16)
            iconPadding = dp(5)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(999)
            minHeight = dp(42)
            insetTop = 0
            insetBottom = 0
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ELEVATED)
            strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
            strokeWidth = dp(1)
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            installPressScale()
            setOnClickListener {
                close(immediate = true)
                callbacks.onDisconnectOnly()
            }
        }
        footerRow.addView(disconnectBtn, LinearLayout.LayoutParams(0, dp(42), 0.85f))

        val quitGameBtn = MaterialButton(context).apply {
            text = "退出游戏并断开"
            isAllCaps = false
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            icon = ContextCompat.getDrawable(context, R.drawable.ic_gc_power)
            iconTint = ColorStateList.valueOf(ConnectorDesign.DANGER_RED)
            iconSize = dp(16)
            iconPadding = dp(5)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(999)
            minHeight = dp(42)
            insetTop = 0
            insetBottom = 0
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.DANGER_SURFACE)
            strokeColor = ColorStateList.valueOf(ConnectorDesign.DANGER_BORDER)
            strokeWidth = dp(1)
            setTextColor(ConnectorDesign.DANGER_RED)
            installPressScale()
            setOnClickListener { confirmQuitGameAndDisconnect() }
        }
        footerRow.addView(quitGameBtn, LinearLayout.LayoutParams(0, dp(42), 1.35f).apply { marginStart = dp(8) })
        drawerPanel.addView(footerRow, LinearLayout.LayoutParams(-1, -2))

        val drawerLp = LayoutParams(dp(384), -1, Gravity.END)
        addView(drawerPanel, drawerLp)
        applySafeMargins()
        refreshScaleSelection()

        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(this, LayoutParams(-1, -1))
    }

    private fun quickButton(row: LinearLayout, label: String, click: () -> Unit): TextView {
        val button = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12f
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            minHeight = dp(38)
            background = ConnectorDesign.pillDrawable(context, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_SUBTLE)
            installPressScale()
            setOnClickListener { click() }
        }
        row.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
            topMargin = dp(6)
            if (row.childCount > 0) marginStart = dp(4)
        })
        return button
    }

    private fun refreshAugmentation() {
        val profile = callbacks.profile()
        gyroButton.text = when (profile.gyroMode) {
            com.gameconnector.gamepad.GyroMode.OFF -> "陀螺仪关"
            com.gameconnector.gamepad.GyroMode.LT_HOLD -> "LT 瞄准"
            com.gameconnector.gamepad.GyroMode.ALWAYS_ON -> "陀螺仪常开"
        }
        rumbleButton.text = listOf("震动关", "震动低", "震动中", "震动强")[profile.rumbleStrength.ordinal]
        nintendoButton.text = if (profile.swapNintendoButtons) "Nintendo" else "Xbox"
        opacity.progress = profile.gamepadOpacity - 10
    }

    private fun sectionLabel(title: String) = TextView(context).apply {
        text = title
        textSize = 12f
        setTextColor(ConnectorDesign.TEXT_MUTED)
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun buildToolTile(
        iconRes: Int,
        title: String,
        subtitle: String,
        subtitleViewOut: ((TextView) -> Unit)? = null,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        contentDescription = title
        isClickable = true
        isFocusable = true
        background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_SUBTLE, 14)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        addView(ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(ConnectorDesign.TEXT_PRIMARY)
        }, LinearLayout.LayoutParams(dp(20), dp(20)))
        addView(TextView(context).apply {
            text = title
            textSize = 13f
            maxLines = 1
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(7), 0, 0)
        })
        val sub = TextView(context).apply {
            text = subtitle
            textSize = 11f
            maxLines = 1
            setTextColor(ConnectorDesign.TEXT_MUTED)
            setPadding(0, dp(2), 0, 0)
        }
        subtitleViewOut?.invoke(sub)
        addView(sub)
        installPressScale()
        setOnClickListener { onClick() }
    }

    private fun confirmQuitGameAndDisconnect() {
        val title = callbacks.gameTitle.ifBlank { "当前游戏" }
        val themed = ContextThemeWrapper(context, R.style.ConnectorTheme)
        MaterialAlertDialogBuilder(themed)
            .setTitle("退出电脑端游戏并断开？")
            .setMessage("将通知电脑彻底关闭正在运行的「$title」并恢复显示器状态，随后返回手机游戏库。")
            .setPositiveButton("退出游戏并断开") { _, _ ->
                close(immediate = true)
                callbacks.onQuitGameAndDisconnect()
            }
            .setNegativeButton("继续游玩", null)
            .show()
    }

    fun updateTelemetry(t: HudTelemetry) {
        telemetryPrimary.text = "${t.fpsText}   ·   解码 ${t.decodeText}   ·   RTT ${t.rttText}"
        val route = t.routeText.ifBlank { callbacks.routeLabel() }
        telemetrySecondary.text = buildString {
            if (route.isNotBlank()) append("$route · ")
            append("丢包 ${t.lossText} · ${t.bitrateText} · ${t.codecText}")
        }
    }

    fun updateSafeArea(margins: SafeAreaInsetsHelper.Margins) {
        safeMargins = margins
        applySafeMargins()
    }

    private fun applySafeMargins() {
        val lp = drawerPanel.layoutParams as? LayoutParams ?: return
        val maxWidth = (resources.displayMetrics.widthPixels - safeMargins.left - safeMargins.right - dp(20))
            .coerceAtLeast(dp(260))
        lp.width = dp(384).coerceAtMost(maxWidth)
        // Use compact vertical margins (10dp) on landscape phones instead of full rounded-corner radii
        // so the drawer uses ~93% of screen height and keeps exit controls pinned & immediately reachable.
        lp.setMargins(
            safeMargins.left + dp(10),
            dp(10),
            safeMargins.right + dp(10),
            dp(10)
        )
        drawerPanel.layoutParams = lp
    }

    fun refreshScaleSelection() {
        val active = callbacks.currentScaleMode()
        scaleButtons.forEach { (mode, container) ->
            val selected = mode == active
            container.showSelection(selected)
            val icon = container.findViewWithTag<ImageView>("icon")
            val label = container.findViewWithTag<TextView>("label")
            icon?.setColorFilter(if (selected) ConnectorDesign.TEXT_PRIMARY else ConnectorDesign.TEXT_MUTED)
            label?.setTextColor(ConnectorDesign.TEXT_PRIMARY)
        }
    }

    private fun View.showSelection(selected: Boolean) {
        isSelected = selected
        background = if (selected) ConnectorDesign.pillDrawable(context,
            ConnectorDesign.BLUE_SOFT, ConnectorDesign.ACCENT_BLUE) else null
    }

    private fun updateHudTile(visibleNow: Boolean) {
        hudStatusBadge.text = if (visibleNow) "当前：已显示" else "当前：彻底隐藏"
        hudStatusBadge.setTextColor(if (visibleNow) ConnectorDesign.EMERALD else ConnectorDesign.TEXT_MUTED)
    }

    private fun refreshModes() {
        val mode = callbacks.inputMode()
        modeHint.text = mode.hint
        modeButtons.forEach { (key, button) ->
            button.showSelection(key == mode)
            button.setTextColor(ConnectorDesign.TEXT_PRIMARY)
        }
        exitBadge.text = if (callbacks.autoExit()) "已开启" else "已关闭"
    }

    fun refreshScope() {
        val hint = callbacks.scopeHint()
        scopeStatus.text = hint
        scopeStatus.setTextColor(
            if (hint.contains("遮挡")) ConnectorDesign.WARNING_AMBER else ConnectorDesign.TEXT_MUTED
        )
        scopeButtons.forEach { (scope, button) ->
            button.showSelection(callbacks.scope() == scope)
            button.setTextColor(ConnectorDesign.TEXT_PRIMARY)
        }
    }

    private fun monitorDisplay(fix: Boolean) {
        val owner = activity as? LifecycleOwner ?: return
        val gameId = activity.intent.getStringExtra("gc.gameId") ?: return
        val hostId = activity.intent.getStringExtra("gc.hostId") ?: return
        displayJob?.cancel()
        repair.isEnabled = !fix
        topologyStatus.text = if (fix) "正在修复…" else "正在检测屏幕…"
        displayJob = owner.lifecycleScope.launch {
            val client = CompanionClient()
            var pending = fix
            while (isActive && isOpen) {
                topologyStatus.text = withContext(Dispatchers.IO) {
                    runCatching {
                        val host = requireNotNull(DeviceCredentialStore(activity).read())
                        require(host.hostId == hostId)
                        if (pending && !client.ensureIsolated(host, gameId)) "修复未完成，请检查虚拟屏"
                        else client.displayTopology(host)
                    }.getOrElse { if (pending) "修复失败，请检查 PC Hub" else "屏幕状态未知" }
                }
                pending = false
                repair.isEnabled = true
                delay(3000)
            }
        }
    }

    fun open() {
        refreshScope()
        refreshModes()
        if (isOpen) return
        isOpen = true
        monitorDisplay(false)
        refreshScaleSelection()
        updateHudTile(callbacks.isHudVisible())
        visibility = VISIBLE
        refreshAugmentation()
        statusTick.run()
        com.gameconnector.gamepad.ControllerNavigation.prepare(drawerScroll)
        navigate(View.FOCUS_DOWN)
        callbacks.onDrawerVisibilityChanged(true)

        val slideDistance = (drawerPanel.layoutParams.width.takeIf { it > 0 } ?: dp(384)).toFloat()
        drawerPanel.animate().cancel()
        scrimView.animate().cancel()
        drawerPanel.translationX = slideDistance
        scrimView.alpha = 0f
        scrimView.animate().alpha(1f).setDuration(200L).start()
        drawerPanel.animate()
            .translationX(0f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun close(immediate: Boolean = false) {
        if (!isOpen) return
        isOpen = false
        removeCallbacks(statusTick)
        displayJob?.cancel()
        callbacks.onDrawerVisibilityChanged(false)
        drawerPanel.animate().cancel()
        scrimView.animate().cancel()
        if (immediate) {
            visibility = GONE
            drawerPanel.translationX = 0f
            scrimView.alpha = 0f
            return
        }
        val slideDistance = (drawerPanel.width.takeIf { it > 0 } ?: dp(384)).toFloat()
        scrimView.animate().alpha(0f).setDuration(170L).start()
        drawerPanel.animate()
            .translationX(slideDistance)
            .setDuration(180L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                if (!isOpen) visibility = GONE
            }
            .start()
    }

    fun handleBackPressed(): Boolean {
        if (isOpen) {
            close()
        } else {
            open()
        }
        return true
    }
}
