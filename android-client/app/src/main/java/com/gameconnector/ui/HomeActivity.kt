package com.gameconnector.ui

import android.animation.ValueAnimator
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gameconnector.companion.CompanionDiscovery
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostSession
import com.gameconnector.companion.LibraryGame
import com.gameconnector.companion.NetworkMonitor
import com.gameconnector.companion.P2pLinkMode
import com.gameconnector.companion.QrScannerActivity
import com.gameconnector.display.NetworkPlayability
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.display.StreamNetworkAdvisor
import com.gameconnector.display.StreamPerformanceConfig
import com.gameconnector.display.StreamRecommendation
import com.gameconnector.display.badgeLabel
import com.gameconnector.display.metricText
import com.gameconnector.gamepad.ControllerNavigation
import com.gameconnector.gamepad.conflictDialog
import com.gameconnector.gamepad.dialog
import com.gameconnector.ui.ConnectorDesign.installPressScale
import com.google.android.material.button.MaterialButton
import com.limelight.R
import com.limelight.preferences.StreamSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HomeActivity : AppCompatActivity() {
    private val model by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))[HomeModel::class.java]
    }
    private val discovery by lazy { CompanionDiscovery(applicationContext) }
    private val networkMonitor by lazy { NetworkMonitor(applicationContext, model::onNetworkChanged) }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) it.data?.getStringExtra("pair")?.let(model::claim)
    }
    private lateinit var updateDialog: UpdateDialog

    private val wide get() = resources.configuration.screenWidthDp >= 640

    private lateinit var statusDot: View
    private lateinit var statusGlow: View
    private lateinit var hostNameText: TextView
    private lateinit var hostMetaText: TextView
    private lateinit var endpointBadge: TextView
    private lateinit var scanBtn: ImageButton
    private lateinit var refreshBtn: ImageButton
    private lateinit var settingsBtn: ImageButton
    private lateinit var bannerArea: LinearLayout
    private lateinit var nearbyBanner: LinearLayout
    private lateinit var nearbyText: TextView
    private lateinit var modeBadge: TextView
    private lateinit var aspectBadge: TextView
    private lateinit var legend: TextView
    private lateinit var librarySection: LinearLayout
    private lateinit var advice: RecommendationCard
    private var guardDialog: AlertDialog? = null
    private lateinit var summary: TextView
    private var pulseAnimator: ValueAnimator? = null
    private var previous: HomeState? = null
    private lateinit var controllerRoot: ViewGroup
    private val navigationStick = ControllerNavigation.Stick()
    private val gameActions = mutableMapOf<View, LibraryGame>()

    private var gallery: GameGallery? = null
    private var selectedHostId: String? = null
    private var selectedGameId: String? = null
    private val iconJobs = mutableListOf<Job>()

    private fun dp(value: Int) = ConnectorDesign.dp(this, value)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        updateDialog = UpdateDialog(this, model)
        selectedHostId = state?.getString("selectedHost")
        selectedGameId = state?.getString("selectedGame")

        val scroll = ScrollView(this).apply {
            setBackgroundColor(ConnectorDesign.BG_OBSIDIAN)
            clipToPadding = true
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val body = column().apply {
            layoutParams = ViewGroup.LayoutParams(-1, -2)
        }

        // 1. Top Handheld Status Capsule Bar
        body.addView(buildTopStatusCapsule())

        // Dynamic status / warning / rebind / nearby mDNS banners
        bannerArea = column()
        body.addView(bannerArea)

        nearbyBanner = row().apply {
            background = ConnectorDesign.cardDrawable(
                this@HomeActivity,
                ConnectorDesign.BG_SURFACE,
                ConnectorDesign.BORDER_ELEVATED,
                16
            )
            setPadding(dp(14), dp(11), dp(14), dp(11))
            visibility = View.GONE
            addView(ImageView(this@HomeActivity).apply {
                setImageResource(R.drawable.ic_gc_qr)
                setColorFilter(ConnectorDesign.TEXT_PRIMARY)
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            nearbyText = label("", 13f, ConnectorDesign.TEXT_PRIMARY, false).apply {
                setPadding(dp(10), 0, dp(8), 0)
            }
            addView(nearbyText, flex())
            installPressScale()
            setOnClickListener { openScanner() }
        }
        body.addView(nearbyBanner, spaced(10))

        librarySection = column()
        body.addView(librarySection, spaced(12))
        advice = RecommendationCard()
        body.addView(advice.view, spaced(12))
        body.addView(buildDisplayControlDeck(), spaced(12))
        body.addView(Space(this), LinearLayout.LayoutParams(-1, 0, 1f))
        legend = label("", 11.5f, ConnectorDesign.TEXT_MUTED).apply { gravity = Gravity.CENTER }
        body.addView(legend, spaced(16))

        scroll.addView(body)
        setContentView(scroll)
        controllerRoot = scroll
        ControllerNavigation.prepare(controllerRoot)

        val padH = dp(if (wide) 24 else 14)
        SafeAreaInsetsHelper.applyEdgeToEdge(this, scroll, padH, dp(10), padH, dp(16))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.ui.collect { render(it) } }
                launch { model.intents.collect { startActivity(it) } }
                launch { model.updates.collect(updateDialog::render) }
                launch {
                    while (isActive) {
                        model.sampleHost()
                        delay(if (model.ui.value.connected) 4000 else 700)
                    }
                }
                launch {
                    model.layoutConflicts.collect { repo ->
                        conflictDialog { overwrite -> model.resolveLayout(repo, overwrite) }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selectedHost", selectedHostId)
        outState.putString("selectedGame", selectedGameId)
        super.onSaveInstanceState(outState)
    }

    private fun buildTopStatusCapsule(): LinearLayout {
        return row().apply {
            background = ConnectorDesign.cardDrawable(context, radiusDp = 16, strokeDp = 0)
            setPadding(dp(10), dp(6), dp(6), dp(6))

            val indicatorFrame = FrameLayout(this@HomeActivity)
            statusGlow = View(this@HomeActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ConnectorDesign.EMERALD_SOFT)
                }
            }
            statusDot = View(this@HomeActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ConnectorDesign.TEXT_MUTED)
                }
            }
            indicatorFrame.addView(statusGlow, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            indicatorFrame.addView(statusDot, FrameLayout.LayoutParams(dp(9), dp(9), Gravity.CENTER))
            addView(indicatorFrame, LinearLayout.LayoutParams(dp(22), dp(22)))

            addView(column().apply {
                setPadding(dp(6), 0, dp(6), 0)
                hostNameText = singleLine("", 15f, ConnectorDesign.TEXT_PRIMARY, true)
                endpointBadge = chip("", active = true)
                addView(row().apply {
                    addView(hostNameText, flex())
                    if (!wide) addView(endpointBadge)
                })
                hostMetaText = singleLine("", 11.5f, ConnectorDesign.TEXT_MUTED)
                addView(hostMetaText, spaced(1))
            }, flex())

            if (wide) addView(endpointBadge, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            fun actionSize() = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(4) }
            scanBtn = buildIconActionButton(R.drawable.ic_gc_qr, "扫码配对", ::openScanner)
            addView(scanBtn, actionSize())
            refreshBtn = buildIconActionButton(R.drawable.ic_gc_refresh, "刷新", model::refresh)
            addView(refreshBtn, actionSize())
            settingsBtn = buildIconActionButton(R.drawable.ic_gc_settings, "设置") {
                val state = model.ui.value
                PopupMenu(this@HomeActivity, settingsBtn).apply {
                    menu.add("检查更新").setOnMenuItemClickListener {
                        model.checkUpdates(manual = true)
                        true
                    }
                    state.host?.let { host ->
                        menu.add("远程地址").setOnMenuItemClickListener {
                            this@HomeActivity.showRemoteEndpointDialog(host) { model.setCustomEndpoint(host.hostId, it) }
                            true
                        }
                    }
                    menu.add("Artemis 高级设置").setOnMenuItemClickListener {
                        startActivity(Intent(this@HomeActivity, StreamSettings::class.java))
                        true
                    }
                    show()
                }
            }
            addView(settingsBtn, actionSize())
        }
    }

    private fun buildIconActionButton(iconRes: Int, description: String, onClick: () -> Unit): ImageButton {
        return ImageButton(this).apply {
            contentDescription = description
            setImageResource(iconRes)
            setColorFilter(ConnectorDesign.TEXT_PRIMARY)
            background = ConnectorDesign.pillDrawable(context, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_SUBTLE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            installPressScale()
            setOnClickListener { onClick() }
        }
    }

    private val StreamRecommendation.summaryText get() =
        "${targetHeight}p · ${targetFps}Hz · $targetBitrateMbps Mbps · HEVC · ${recommendedConfig.framePacing.title}"

    private inner class RecommendationCard {
        var current: StreamRecommendation? = null
            private set
        private val grade = chip("")
        private val headline = label("", 14f, ConnectorDesign.TEXT_PRIMARY, true)
        private val settings = label("", 13f, ConnectorDesign.TEXT_PRIMARY)
        private val reason = label("", 12f, ConnectorDesign.TEXT_MUTED)
        private val applyButton = action("一键应用推荐") {
            val recommendation = current ?: return@action
            val game = gallery?.game
            val profile = model.profile(game)
            model.configure(game, profile.copy(performance = recommendation.recommendedConfig))
            Toast.makeText(this@HomeActivity, "已应用推荐设置：${recommendation.summaryText}", Toast.LENGTH_SHORT).show()
        }.apply {
            minHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val view = column().apply {
            visibility = View.GONE
            setPadding(dp(14), dp(10), dp(14), dp(12))
            addView(row().apply {
                addView(grade)
                addView(if (wide) headline else Space(context), flex(true))
                addView(applyButton, afterGap())
            })
            if (!wide) addView(headline, spaced(4))
            addView(settings, spaced(4))
            addView(reason, spaced(4))
        }

        fun render(state: HomeState) {
            val kind = state.host?.activeEndpoint?.kind
            val config = if (state.connected && kind != null) model.profile(gallery?.game).performance else null
            val recommendation = if (config != null && kind != null)
                StreamNetworkAdvisor.evaluate(model.device, kind, state.ping, state.link, config.aspect, config.audioMode)
            else null
            current = recommendation
            if (recommendation == null || config == null || kind == null) {
                view.visibility = View.GONE
                return
            }
            val matched = recommendation.matches(config, model.device, kind, state.linkMode,
                state.rttMs, state.ping?.jitterMs, state.link?.lossPct)
            val accent = when (recommendation.playability) {
                NetworkPlayability.OPTIMAL -> ConnectorDesign.EMERALD
                NetworkPlayability.GOOD -> ConnectorDesign.ACCENT_BLUE
                NetworkPlayability.LIMITED -> ConnectorDesign.WARNING_AMBER
                NetworkPlayability.UNPLAYABLE -> ConnectorDesign.DANGER_RED
            }
            view.visibility = View.VISIBLE
            view.background = ConnectorDesign.cardDrawable(this@HomeActivity, radiusDp = 16,
                strokeColor = if (recommendation.isMinimumFallback) ConnectorDesign.DANGER_BORDER else ConnectorDesign.BORDER_SUBTLE)
            grade.text = recommendation.gradeLabel
            grade.setTextColor(accent)
            grade.background = ConnectorDesign.pillDrawable(this@HomeActivity, ColorUtils.setAlphaComponent(accent, 36))
            headline.text = recommendation.headline
            settings.text = "推荐 ${recommendation.summaryText}"
            reason.text = recommendation.reason
            applyButton.text = if (matched) "已匹配推荐" else "一键应用推荐"
            applyButton.isEnabled = !matched
            applyButton.isFocusable = !matched
            applyButton.alpha = if (matched) .6f else 1f
        }
    }

    private fun playWithNetworkGuard(game: LibraryGame) {
        val recommendation = advice.current
        if (recommendation?.playability != NetworkPlayability.UNPLAYABLE) {
            model.play(game)
            return
        }
        if (guardDialog?.isShowing == true) return
        val fallback = "${recommendation.targetHeight}p @ ${recommendation.targetFps}Hz · " +
            "${recommendation.targetBitrateMbps} Mbps · ${recommendation.recommendedConfig.framePacing.title}"
        val shown = dialog()
            .setTitle("当前网络过差，可能无法正常游玩")
            .setMessage("${recommendation.reason}\n\n最低兼容设置（仅本次）\n$fallback")
            .setPositiveButton("按最低兼容设置尝试") { _, _ ->
                model.play(game, overridePerformance = recommendation.recommendedConfig)
            }
            .setNeutralButton("仍按当前设置进入") { _, _ -> model.play(game) }
            .setNegativeButton("取消", null)
            .setOnDismissListener { guardDialog = null }
            .show()
        guardDialog = shown
        val root = shown.window?.decorView as? ViewGroup ?: return
        ControllerNavigation.prepare(root)
        val positive = shown.getButton(DialogInterface.BUTTON_POSITIVE)
        positive.requestFocus()
        shown.setOnKeyListener { _, key, event ->
            if (!ControllerNavigation.isPad(event)) return@setOnKeyListener false
            val direction = ControllerNavigation.direction(key)
            if (direction == 0 && key != KeyEvent.KEYCODE_BUTTON_A && key != KeyEvent.KEYCODE_BUTTON_B)
                return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                when (key) {
                    KeyEvent.KEYCODE_BUTTON_A -> (root.findFocus()?.takeIf { it.isClickable } ?: positive).performClick()
                    KeyEvent.KEYCODE_BUTTON_B -> shown.cancel()
                    else -> ControllerNavigation.move(root, direction)
                }
            }
            true
        }
    }

    private fun buildDisplayControlDeck() = row().apply {
        background = ConnectorDesign.cardDrawable(context, radiusDp = 16, strokeDp = 0)
        setPadding(dp(14), dp(12), dp(10), dp(12))
        addView(column().apply {
            addView(row().apply {
                modeBadge = chip("", active = true)
                aspectBadge = chip("")
                addView(modeBadge)
                addView(aspectBadge, afterGap())
            })
            summary = label("", 12f, ConnectorDesign.TEXT_MUTED)
            addView(summary, spaced(6))
        }, flex())
        addView(label("调节  ›", 14f, ConnectorDesign.TEXT_PRIMARY, true).apply {
            background = ConnectorDesign.pillDrawable(context, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_ELEVATED)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { showPerformanceSettings() }
        }, afterGap())
        installPressScale()
        setOnClickListener { showPerformanceSettings() }
    }

    private fun showPerformanceSettings(game: LibraryGame? = null) {
        PerformanceProfileSheet(this, model.device, model.profile(game), game?.name) {
            model.configure(game, it)
        }.show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!ControllerNavigation.isPad(event) || !::controllerRoot.isInitialized) return super.dispatchKeyEvent(event)
        val direction = ControllerNavigation.direction(event.keyCode)
        if (direction != 0) {
            if (event.action == KeyEvent.ACTION_DOWN) move(direction)
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1 -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    gallery?.cycle(if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1) -1 else 1)
                }
                return true
            }
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_BUTTON_A -> {
                            val focused = controllerRoot.findFocus()
                            when {
                                focused?.isClickable == true && focused.isEnabled -> focused.performClick()
                                gallery != null -> gallery?.play()
                                else -> move(View.FOCUS_DOWN)
                            }
                        }
                        KeyEvent.KEYCODE_BUTTON_X -> {
                            val focus = controllerRoot.findFocus()
                            showPerformanceSettings(if (focus == null || focus === controllerRoot) gallery?.game else gameActions[focus])
                        }
                        KeyEvent.KEYCODE_BUTTON_Y -> model.refresh()
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return super.dispatchGenericMotionEvent(event)
        val direction = navigationStick.direction(event)
        if (direction != 0) move(direction)
        return true
    }

    private fun move(direction: Int) {
        if (gallery?.move(controllerRoot.findFocus(), direction) != true) {
            ControllerNavigation.move(controllerRoot, direction)
        }
    }

    private fun openScanner() {
        scanner.launch(Intent(this, QrScannerActivity::class.java))
    }

    override fun onStart() {
        super.onStart()
        networkMonitor.start()
        startBreathingPulse()
        discovery.start { names ->
            nearbyText.text = if (names.isEmpty()) "" else "发现局域网电脑：${names.joinToString("、")} · 点此扫码连接"
            nearbyBanner.visibility = if (names.isEmpty() || model.ui.value.connected) View.GONE else View.VISIBLE
        }
    }

    override fun onStop() {
        networkMonitor.stop()
        discovery.stop()
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onStop()
    }

    override fun onDestroy() {
        guardDialog?.dismiss()
        updateDialog.clear()
        super.onDestroy()
    }

    private fun startBreathingPulse() {
        if (pulseAnimator != null) return
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                val scale = 0.82f + 0.36f * f
                statusGlow.scaleX = scale
                statusGlow.scaleY = scale
                statusGlow.alpha = 0.25f + 0.65f * f
            }
            start()
        }
    }

    internal fun render(state: HomeState) {
        val busy = state.progress.isNotEmpty()
        scanBtn.isEnabled = !busy
        refreshBtn.isEnabled = !busy
        nearbyBanner.visibility = if (state.connected || nearbyText.text.isEmpty()) View.GONE else View.VISIBLE

        renderHeaderStatus(state, busy)
        if (previous?.notice != state.notice || previous?.progress != state.progress ||
            previous?.connected != state.connected || previous?.host != state.host) {
            renderBanners(state, busy)
            ControllerNavigation.prepare(bannerArea)
        }

        val activePreset = state.resolvePreset(state.performance)
        modeBadge.text = if (state.performance.autoMax) "自动满血" else "自定义 · ${activePreset.height}p"
        aspectBadge.text = state.performance.aspect.shortTitle
        val target = state.performance.aspect.resolve(activePreset)
        val device = model.device
        val separator = if (wide) "     ·     " else "\n"
        summary.text = "${target.width}×${target.height} @ ${target.fps}Hz" + separator +
            "本机硬件上限 ${device.nativeWidth}×${device.nativeHeight} · ${device.supportedRefreshRates.last()}Hz"
        val old = previous
        previous = state
        if (old?.games != state.games || old.host != state.host || old.connected != state.connected) {
            guardDialog?.dismiss()
            renderGamesGallery(state)
        } else if (old.performance != state.performance || old.profileRevision != state.profileRevision ||
            old.link != state.link || old.ping != state.ping) {
            gallery?.updateProfile()
        }
        advice.render(state)
    }

    // A Hub may also report another client's tunnel while this phone is using its LAN endpoint.
    private val HomeState.link get() = telemetry?.p2pLink?.takeIf { host?.activeEndpoint?.kind == EndpointKind.P2P }
    private val HomeState.linkMode get() = link?.mode ?: P2pLinkMode.UNKNOWN
    private val HomeState.rttMs get() = link?.latencyMs ?: ping?.medianMs
    private fun HomeState.resolvePreset(config: StreamPerformanceConfig) =
        config.resolve(model.device, host?.activeEndpoint?.kind ?: EndpointKind.LAN, linkMode,
            rttMs, ping?.jitterMs, link?.lossPct)

    private fun renderHeaderStatus(state: HomeState, busy: Boolean) {
        val pc = state.host
        val dotColor = when {
            state.connected -> ConnectorDesign.EMERALD
            pc != null -> ConnectorDesign.WARNING_AMBER
            else -> ConnectorDesign.TEXT_MUTED
        }
        (statusDot.background as? GradientDrawable)?.setColor(dotColor)
        statusGlow.visibility = if (state.connected) View.VISIBLE else View.INVISIBLE
        val kind = pc?.activeEndpoint?.kind
        val link = state.link
        endpointBadge.text = if (kind == EndpointKind.P2P) link.badgeLabel() else kind?.shortBadge.orEmpty()
        val accent = when {
            link?.mode == P2pLinkMode.RELAY -> ConnectorDesign.WARNING_AMBER
            kind == EndpointKind.IPV6 || link?.mode == P2pLinkMode.DIRECT -> ConnectorDesign.EMERALD
            else -> null
        }
        endpointBadge.setTextColor(accent ?: ConnectorDesign.TEXT_PRIMARY)
        endpointBadge.background = ConnectorDesign.pillDrawable(this,
            accent?.let { ColorUtils.setAlphaComponent(it, 42) } ?: ConnectorDesign.BLUE_SOFT)
        endpointBadge.visibility = if (state.connected && pc != null) View.VISIBLE else View.GONE
        hostNameText.text = pc?.name ?: "PocketRig"
        hostMetaText.text = when {
            pc == null -> "尚未配对"
            !state.connected -> "主机离线"
            pc.apolloId == null -> "等待引擎授权"
            else -> {
                val gpu = state.telemetry?.gpuName?.removePrefix("NVIDIA GeForce ")?.removeSuffix(" Laptop GPU")
                listOfNotNull(
                    state.rttMs?.let { String.format(java.util.Locale.US, "%.1f ms", it) },
                    link?.lossPct?.takeIf { it > 0 }?.let { "丢包 ${it.metricText()}%" },
                    gpu?.let { state.telemetry.gpuTempC?.let { temp -> "$it $temp°C" } ?: it }
                ).joinToString(" · ").ifEmpty { "主机在线" }
            }
        }
        scanBtn.alpha = if (busy) 0.5f else 1f
        refreshBtn.alpha = scanBtn.alpha
    }

    private fun renderBanners(state: HomeState, busy: Boolean) {
        bannerArea.removeAllViews()
        val pc = state.host
        if (busy) {
            bannerArea.addView(row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ACTIVE, ConnectorDesign.BORDER_SUBTLE, 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(label("●  ${state.progress}", 13.5f, ConnectorDesign.TEXT_PRIMARY, true))
            }, spaced(10))
        }
        if (state.notice.isNotEmpty()) {
            bannerArea.addView(row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_ELEVATED, 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(label(state.notice, 13.5f, ConnectorDesign.WARNING_AMBER, false))
            }, spaced(10))
        }
        if (state.connected && pc != null && pc.apolloId == null && !busy) {
            bannerArea.addView(row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_ELEVATED, 16)
                setPadding(dp(14), dp(11), dp(12), dp(11))
                addView(label("串流引擎尚未绑定", 13f, ConnectorDesign.TEXT_PRIMARY), flex())
                addView(action("重试绑定 Apollo", primary = true, onClick = model::retry), afterGap())
            }, spaced(10))
        }
    }

    private fun renderGamesGallery(state: HomeState) {
        iconJobs.forEach { it.cancel() }
        iconJobs.clear()
        gallery = null
        gameActions.clear()
        librarySection.removeAllViews()
        val session = state.host
        if (!state.connected || session == null || state.games.isEmpty()) {
            val empty = state.connected && session != null
            librarySection.addView(buildEmptyGalleryCard(empty))
            legend.text = if (empty) "X 性能档位  ·  Y 刷新" else "A 选择  ·  X 性能档位"
            ControllerNavigation.prepare(librarySection)
            return
        }

        gallery = GameGallery(session, state.games)
        legend.text = "A 开始游玩  ·  X 性能档位  ·  Y 刷新" +
            if (state.games.size > 1) "  ·  LB/RB 切换" else ""
    }

    private fun buildEmptyGalleryCard(empty: Boolean) = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        background = ConnectorDesign.heroDrawable(context)
        val vertical = dp(if (wide) 20 else 36)
        setPadding(dp(16), vertical, dp(16), vertical)
        addView(ImageView(context).apply {
            setImageResource(if (empty) R.drawable.ic_gc_gamepad else R.drawable.ic_gc_display)
            setColorFilter(ConnectorDesign.TEXT_PRIMARY)
            background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_SURFACE_ACTIVE, ConnectorDesign.BORDER_ELEVATED)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }, LinearLayout.LayoutParams(dp(60), dp(60)))
        addView(label(if (empty) "游戏库暂时为空" else "把电脑游戏带到掌上", 21f, ConnectorDesign.TEXT_PRIMARY, true)
            .apply { gravity = Gravity.CENTER }, spaced(14))
        val hint = if (empty) "在 PC Hub 导入游戏并同步到 Apollo。" else "打开电脑端 PC Hub，选择「手机配对」。"
        addView(label(hint, 13f, ConnectorDesign.TEXT_MUTED).apply { gravity = Gravity.CENTER }, spaced(6))
        addView(action("扫码连接游戏电脑", R.drawable.ic_gc_qr, primary = true, onClick = ::openScanner),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })
        if (empty) addView(action("刷新游戏库", R.drawable.ic_gc_refresh, onClick = model::refresh),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
    }

    /** The shelf and action views survive selection changes, including gamepad focus and icon loads. */
    private inner class GameGallery(private val session: HostSession, private val games: List<LibraryGame>) {
        private val recent = games.maxBy { it.lastPlayedAt ?: 0L }
        private var index = games.indexOfFirst { session.hostId == selectedHostId && it.id == selectedGameId }
            .takeIf { it >= 0 } ?: games.indexOf(recent)
        val game get() = games[index]
        private val hero = column()
        private val art = ImageView(this@HomeActivity)
        private val heading = singleLine("", 11f, ConnectorDesign.TEXT_MUTED, true)
        private val title = label("", if (wide) 27f else 23f, ConnectorDesign.TEXT_PRIMARY, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val displayChip = chip("")
        private val quality = chip("")
        private val controllerChip = chip("")
        private val playButton = action(if (session.apolloId == null) "绑定引擎" else "立即开玩",
            R.drawable.ic_gc_play, primary = true, onClick = ::play)
        private val layoutButton = action("手柄布局", if (wide) R.drawable.ic_gc_gamepad else 0) { showLayoutPicker(game) }
        private val qualityButton = action("本游画质", if (wide) R.drawable.ic_gc_hud else 0) { showPerformanceSettings(game) }
        private val shelf = HorizontalScrollView(this@HomeActivity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        private val posters = games.mapIndexed { position, item -> Poster(position, item) }

        init {
            val pad = dp(if (wide) 18 else 14)
            hero.setPadding(pad, dp(14), pad, dp(14))
            val details = column().apply {
                addView(heading)
                addView(title, spaced(3))
                addView(row().apply {
                    addView(displayChip)
                    addView(quality, afterGap())
                    if (wide) addView(controllerChip, afterGap())
                }, spaced(7))
            }
            hero.addView(row().apply {
                val size = dp(if (wide) 118 else 76)
                art.background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_ELEVATED, 18)
                art.clipToOutline = true
                addView(art, LinearLayout.LayoutParams(size, size))
                addView(details, flex().apply { marginStart = dp(14) })
            })
            val compact = resources.configuration.screenWidthDp < 370 || resources.configuration.fontScale > 1.15f
            val actions = row()
            if (compact && !wide) hero.addView(playButton, spaced(16))
            else actions.addView(playButton, LinearLayout.LayoutParams(0, -2, 1.35f))
            actions.addView(layoutButton, flex(actions.childCount > 0))
            actions.addView(qualityButton, flex(true))
            val actionGap = when {
                wide -> 9
                compact -> 6
                else -> 14
            }
            (if (wide) details else hero).addView(actions, spaced(actionGap))
            librarySection.addView(hero)
            ControllerNavigation.prepare(hero)

            if (games.size > 1) {
                val strip = row()
                for (poster in posters) {
                    strip.addView(poster.card, LinearLayout.LayoutParams(dp(if (wide) 108 else 116), -2).apply {
                        if (strip.childCount > 0) marginStart = dp(10)
                    })
                }
                shelf.addView(strip)
                librarySection.addView(shelf, spaced(12))
            }
            select(index, animate = false)
            posters.forEach { it.load() }
            if (!hero.isInTouchMode) playButton.requestFocus()
        }

        fun play() {
            if (session.apolloId == null) model.retry() else playWithNetworkGuard(game)
        }

        fun updateProfile() {
            val settings = model.profile(game)
            controllerChip.text = if (settings.swapNintendoButtons) "手柄方案 · Nintendo" else "手柄方案 · Xbox"
            val profile = settings.performance
            val spec = profile.aspect.resolve(previous?.resolvePreset(profile) ?: return)
            quality.text = "${spec.height}p · ${spec.fps}Hz"
        }

        private fun select(position: Int, animate: Boolean = true) {
            val old = posters[index]
            index = position
            selectedGameId = game.id
            selectedHostId = session.hostId
            val poster = posters[index]
            old.card.isSelected = false
            old.decorate()
            poster.card.isSelected = true
            poster.decorate()
            updateArt(poster)
            val section = if (game == recent && game.lastPlayedAt != null) "最近游玩" else "游戏库"
            heading.text = "$section    ·    ${index + 1} / ${games.size}"
            title.text = game.name
            displayChip.text = if (game.virtualDisplay) "独立虚拟屏" else "物理主屏"
            updateProfile()
            listOf(playButton, layoutButton, qualityButton).forEach { gameActions[it] = game }
            if (animate) {
                previous?.let(advice::render)
                hero.alpha = .76f
                hero.animate().alpha(1f).setDuration(160).start()
            }
            if (games.size > 1) shelf.doOnLayout {
                val center = poster.card.left - (it.width - poster.card.width) / 2
                if (animate) shelf.smoothScrollTo(center, 0) else shelf.scrollTo(center, 0)
            }
        }

        private fun updateArt(poster: Poster) {
            hero.background = ConnectorDesign.heroDrawable(this@HomeActivity, poster.accent)
            art.showIcon(game.name, poster.bitmap, poster.accent)
        }

        @Suppress("DEPRECATION")
        private fun View.focusFromPad(): Boolean = if (isInTouchMode) requestFocusFromTouch() else requestFocus()

        fun cycle(delta: Int) {
            if (games.size < 2) return
            val next = (index + delta + games.size) % games.size
            val card = posters[next].card
            if (!card.focusFromPad() || !card.isSelected) select(next)
        }

        fun move(focus: View?, direction: Int): Boolean {
            val onShelf = shelf.hasFocus()
            val horizontal = direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT
            if (horizontal && games.size > 1 && (onShelf || focus == null || focus === controllerRoot)) {
                cycle(if (direction == View.FOCUS_LEFT) -1 else 1)
                return true
            }
            if (direction == View.FOCUS_DOWN && games.size > 1 && gameActions.containsKey(focus) && !onShelf) {
                return posters[index].card.focusFromPad()
            }
            if ((onShelf && direction == View.FOCUS_UP) || focus == null || focus === controllerRoot) {
                return playButton.focusFromPad()
            }
            return false
        }

        private inner class Poster(private val position: Int, private val item: LibraryGame) {
            var bitmap: Bitmap? = null
            var accent = ConnectorDesign.placeholderAccent(item.name)
            private val image = ImageView(this@HomeActivity)
            val card = column().apply {
                contentDescription = item.name
                gravity = Gravity.CENTER_HORIZONTAL
                val vertical = dp(if (wide) 7 else 14)
                setPadding(dp(8), vertical, dp(8), vertical)
                isFocusable = true
                val size = dp(if (wide) 62 else 90)
                image.showIcon(item.name, null, accent)
                addView(image, LinearLayout.LayoutParams(size, size))
                addView(singleLine(item.name, 12f, ConnectorDesign.TEXT_PRIMARY, true)
                    .apply { gravity = Gravity.CENTER }, spaced(7))
                background = ConnectorDesign.posterStageDrawable(context, accent)
                installPressScale()
                setOnFocusChangeListener { _, focused ->
                    if (focused && !isSelected) select(position) else decorate()
                }
                setOnClickListener { if (isSelected) play() else select(position) }
                gameActions[this] = item
            }

            fun decorate() {
                card.foreground = when {
                    card.isFocused -> ConnectorDesign.focusRingDrawable(card.context, accent)
                    card.isSelected -> ConnectorDesign.cardDrawable(card.context, 0, ConnectorDesign.ACCENT_BLUE, 16, 2)
                    else -> null
                }
            }

            fun load() {
                if (!item.hasIcon) return
                iconJobs += lifecycleScope.launch {
                    val icon = model.loadIcon(session, item) ?: return@launch
                    bitmap = icon
                    accent = ConnectorDesign.extractAmbientAccent(icon)
                    image.showIcon(item.name, icon, accent)
                    card.background = ConnectorDesign.posterStageDrawable(card.context, accent)
                    decorate()
                    if (index == position) updateArt(this@Poster)
                }
            }
        }
    }

    private fun ImageView.showIcon(name: String, icon: Bitmap?, accent: Int) {
        scaleType = ImageView.ScaleType.FIT_CENTER
        val padding = dp(5)
        setPadding(padding, padding, padding, padding)
        if (icon == null) setImageDrawable(ConnectorDesign.Monogram(name, accent)) else setImageBitmap(icon)
    }

    private fun action(text: String, iconRes: Int = 0, primary: Boolean = false, onClick: () -> Unit) =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            textSize = if (primary) 14f else 13f
            minWidth = 0
            minHeight = dp(46)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(if (primary) 12 else 7), dp(6), dp(if (primary) 12 else 7), dp(6))
            val ink = if (primary) ConnectorDesign.INK_DARK else ConnectorDesign.TEXT_PRIMARY
            setTextColor(ink)
            setTypeface(typeface, Typeface.BOLD)
            if (iconRes != 0) {
                icon = ContextCompat.getDrawable(context, iconRes)
                iconTint = ColorStateList.valueOf(ink)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconSize = dp(17)
                iconPadding = dp(4)
            }
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(if (primary) ConnectorDesign.TEXT_PRIMARY else ConnectorDesign.BG_SURFACE_ELEVATED)
            strokeWidth = if (primary) 0 else 1
            strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
            installPressScale()
            setOnClickListener { onClick() }
        }

    private fun chip(value: String, active: Boolean = false) = singleLine(value, 11f, ConnectorDesign.TEXT_PRIMARY, true).apply {
        setPadding(dp(8), dp(3), dp(8), dp(3))
        background = ConnectorDesign.pillDrawable(context, if (active) ConnectorDesign.BLUE_SOFT else ConnectorDesign.BG_SURFACE_ACTIVE)
    }

    private fun singleLine(value: String, size: Float, color: Int, bold: Boolean = false) = label(value, size, color, bold).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun afterGap() = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }

    private fun showLayoutPicker(game: LibraryGame) {
        lifecycleScope.launch {
            val options = model.templates()
            dialog().setTitle("手柄方案 · ${game.name}")
                .setItems(options.map { it.name }.toTypedArray()) { _, i ->
                    dialog().setTitle("应用「${options[i].name}」？")
                        .setMessage("将更新该游戏的虚拟手柄布局，并自动同步至 PC Hub。")
                        .setPositiveButton("切换") { _, _ -> model.chooseLayout(game, options[i].layoutId) }
                        .setNegativeButton("取消", null)
                        .show()
                }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun spaced(topDp: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(topDp) }
    private fun flex(gap: Boolean = false) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        .apply { if (gap) marginStart = dp(6) }

    private fun label(value: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
}
