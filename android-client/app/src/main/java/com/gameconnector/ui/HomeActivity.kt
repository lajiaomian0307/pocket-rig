package com.gameconnector.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gameconnector.companion.CompanionDiscovery
import com.gameconnector.companion.HostSession
import com.gameconnector.companion.LibraryGame
import com.gameconnector.companion.QrScannerActivity
import com.gameconnector.display.DisplayAspectMode
import com.gameconnector.display.QualityPreset
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.gamepad.conflictDialog
import com.gameconnector.gamepad.dialog
import com.gameconnector.ui.ConnectorDesign.installPressScale
import com.google.android.material.button.MaterialButton
import com.limelight.R
import com.limelight.preferences.StreamSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class HomeActivity : AppCompatActivity() {
    private val model by lazy { ViewModelProvider(this)[HomeModel::class.java] }
    private val discovery by lazy { CompanionDiscovery(applicationContext) }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) it.data?.getStringExtra("pair")?.let(model::claim)
    }

    private val wide get() = resources.configuration.screenWidthDp >= 640

    private lateinit var statusDot: View
    private lateinit var statusGlow: View
    private lateinit var hostNameText: TextView
    private lateinit var hostMetaText: TextView
    private lateinit var scanBtn: MaterialButton
    private lateinit var refreshBtn: ImageButton
    private lateinit var settingsBtn: ImageButton
    private lateinit var bannerArea: LinearLayout
    private lateinit var nearbyBanner: LinearLayout
    private lateinit var nearbyText: TextView
    private lateinit var libraryCountBadge: TextView
    private lateinit var librarySection: LinearLayout
    private lateinit var deckPresetsArea: LinearLayout
    private lateinit var aspectSegmentsArea: LinearLayout
    private lateinit var aspectDescText: TextView

    private var pulseAnimator: ValueAnimator? = null
    private var previous: HomeState? = null
    private val iconJobs = mutableListOf<Job>()

    private fun dp(value: Int) = ConnectorDesign.dp(this, value)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(ConnectorDesign.BG_OBSIDIAN)
            clipToPadding = false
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
                0x551CE8A5,
                16
            )
            setPadding(dp(14), dp(11), dp(14), dp(11))
            visibility = View.GONE
            addView(ImageView(this@HomeActivity).apply {
                setImageResource(R.drawable.ic_gc_qr)
                setColorFilter(ConnectorDesign.EMERALD)
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            nearbyText = label("", 13f, ConnectorDesign.TEXT_PRIMARY, false).apply {
                setPadding(dp(10), 0, dp(8), 0)
            }
            addView(nearbyText, flex())
            installPressScale()
            setOnClickListener { openScanner() }
        }
        body.addView(nearbyBanner, spaced(10))

        // 2. Game Showcase Gallery Section
        body.addView(row().apply {
            addView(label("掌机游戏库", 20f, ConnectorDesign.TEXT_PRIMARY, true), flex())
            libraryCountBadge = TextView(this@HomeActivity).apply {
                text = "准备就绪"
                textSize = 12f
                setTextColor(ConnectorDesign.EMERALD)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(11), dp(4), dp(11), dp(4))
                background = ConnectorDesign.pillDrawable(this@HomeActivity, ConnectorDesign.EMERALD_SOFT, 0x441CE8A5)
            }
            addView(libraryCountBadge)
        }, spaced(18))

        librarySection = column()
        body.addView(librarySection, spaced(12))

        // 3. Unified Display Quality & Aspect Ratio Console Deck
        body.addView(buildDisplayControlDeck(), spaced(20))

        scroll.addView(body)
        setContentView(scroll)

        val padH = dp(if (wide) 28 else 18)
        SafeAreaInsetsHelper.applyEdgeToEdge(this, scroll, padH, dp(14), padH, dp(26))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.ui.collect { render(it) } }
                launch { model.intents.collect { startActivity(it) } }
                launch {
                    model.layoutConflicts.collect { repo ->
                        conflictDialog { overwrite -> model.resolveLayout(repo, overwrite) }
                    }
                }
            }
        }
    }

    private fun buildTopStatusCapsule(): LinearLayout {
        return row().apply {
            background = ConnectorDesign.cardDrawable(
                this@HomeActivity,
                ConnectorDesign.BG_SURFACE,
                ConnectorDesign.BORDER_SUBTLE,
                20
            )
            setPadding(dp(14), dp(12), dp(12), dp(12))

            // Breathing indicator dot
            val indicatorFrame = FrameLayout(this@HomeActivity)
            statusGlow = View(this@HomeActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x381CE8A5)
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

            // Host info stack
            val infoCol = column().apply {
                setPadding(dp(10), 0, dp(8), 0)
                hostNameText = label("连接游戏电脑", 16f, ConnectorDesign.TEXT_PRIMARY, true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                hostMetaText = label("扫码即可自动完成局域网配对", 11.5f, ConnectorDesign.TEXT_MUTED, false).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(hostNameText)
                addView(hostMetaText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            }
            addView(infoCol, flex())

            // Right vector actions
            scanBtn = MaterialButton(this@HomeActivity).apply {
                text = "扫码配对"
                contentDescription = "扫码配对"
                isAllCaps = false
                maxLines = 1
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                icon = ContextCompat.getDrawable(this@HomeActivity, R.drawable.ic_gc_qr)
                iconSize = dp(16)
                iconPadding = dp(5)
                cornerRadius = dp(13)
                minHeight = dp(38)
                minWidth = 0
                setPadding(dp(10), 0, dp(10), 0)
                installPressScale()
                setOnClickListener { openScanner() }
            }
            addView(scanBtn)

            refreshBtn = buildIconActionButton(R.drawable.ic_gc_refresh, "刷新") { model.refresh() }
            addView(refreshBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(6) })

            settingsBtn = buildIconActionButton(R.drawable.ic_gc_settings, "Artemis 高级设置") {
                startActivity(Intent(this@HomeActivity, StreamSettings::class.java))
            }
            addView(settingsBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(6) })
        }
    }

    private fun buildIconActionButton(iconRes: Int, description: String, onClick: () -> Unit): ImageButton {
        return ImageButton(this).apply {
            contentDescription = description
            setImageResource(iconRes)
            setColorFilter(ConnectorDesign.TEXT_PRIMARY)
            background = ConnectorDesign.cardDrawable(
                this@HomeActivity,
                ConnectorDesign.BG_SURFACE_ELEVATED,
                ConnectorDesign.BORDER_SUBTLE,
                13
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            installPressScale()
            setOnClickListener { onClick() }
        }
    }

    private fun buildDisplayControlDeck(): LinearLayout {
        return column().apply {
            background = ConnectorDesign.cardDrawable(
                this@HomeActivity,
                ConnectorDesign.BG_SURFACE,
                ConnectorDesign.BORDER_SUBTLE,
                20
            )
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)

            // Deck Header
            addView(row().apply {
                addView(label("画质与画面比例", 17.5f, ConnectorDesign.TEXT_PRIMARY, true), flex())
                if (model.gt8) {
                    addView(TextView(this@HomeActivity).apply {
                        text = "真我 GT8 Pro 专属调校"
                        textSize = 11.5f
                        setTextColor(ConnectorDesign.EMERALD)
                        setTypeface(typeface, Typeface.BOLD)
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        background = ConnectorDesign.pillDrawable(this@HomeActivity, ConnectorDesign.EMERALD_SOFT, 0x441CE8A5)
                    })
                }
            })

            addView(label("画质档位", 12.5f, ConnectorDesign.TEXT_MUTED, true), spaced(14))
            deckPresetsArea = column()
            addView(deckPresetsArea, spaced(8))

            addView(label("画面比例（串流中亦可按返回键实时切换）", 12.5f, ConnectorDesign.TEXT_MUTED, true), spaced(16))
            aspectSegmentsArea = row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, 0xCC090E1A.toInt(), ConnectorDesign.BORDER_SUBTLE, 15)
                val inner = dp(4)
                setPadding(inner, inner, inner, inner)
            }
            addView(aspectSegmentsArea, spaced(8))

            aspectDescText = label("", 12.5f, ConnectorDesign.TEXT_MUTED, false)
            addView(aspectDescText, spaced(9))
        }
    }

    private fun openScanner() {
        scanner.launch(Intent(this, QrScannerActivity::class.java))
    }

    override fun onStart() {
        super.onStart()
        startBreathingPulse()
        discovery.start { names ->
            nearbyText.text = if (names.isEmpty()) "" else "发现局域网电脑：${names.joinToString("、")} · 点此扫码连接"
            nearbyBanner.visibility = if (names.isEmpty() || model.ui.value.connected) View.GONE else View.VISIBLE
        }
    }

    override fun onStop() {
        discovery.stop()
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onStop()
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

    private fun render(state: HomeState) {
        val busy = state.progress.isNotEmpty()
        scanBtn.isEnabled = !busy
        refreshBtn.isEnabled = !busy
        nearbyBanner.visibility = if (state.connected || nearbyText.text.isEmpty()) View.GONE else View.VISIBLE

        renderHeaderStatus(state, busy)
        renderBanners(state, busy)

        val activePreset = state.presets.firstOrNull { it.id == state.selected } ?: state.presets.first()
        if (previous?.presets != state.presets || previous?.selected != state.selected) {
            renderQualityPresets(state)
        }
        if (previous?.aspectMode != state.aspectMode || previous?.selected != state.selected || previous?.presets != state.presets) {
            renderAspectSelector(state, activePreset)
        }
        if (
            previous?.games != state.games ||
            previous?.host != state.host ||
            previous?.connected != state.connected ||
            previous?.selected != state.selected ||
            previous?.aspectMode != state.aspectMode
        ) {
            renderGamesGallery(state, activePreset)
        }
        previous = state
    }

    private fun renderHeaderStatus(state: HomeState, busy: Boolean) {
        val pc = state.host
        val dotColor = when {
            state.connected -> ConnectorDesign.EMERALD
            pc != null -> ConnectorDesign.WARNING_AMBER
            else -> ConnectorDesign.TEXT_MUTED
        }
        (statusDot.background as? GradientDrawable)?.setColor(dotColor)
        statusGlow.visibility = if (state.connected) View.VISIBLE else View.INVISIBLE

        if (pc == null) {
            hostNameText.text = "未配对游戏电脑"
            hostMetaText.text = "电脑打开 PC Hub → 手机配对 · 零打字扫码直连"
        } else {
            hostNameText.text = pc.name
            val gpuCheck = state.checks.firstOrNull { it.id == "gpu_nvenc" }
            val apolloCheck = state.checks.firstOrNull { it.id == "apollo_host" }
            val gpuTag = if (gpuCheck?.summary?.contains("3060") == true) "RTX 3060" else "NVIDIA"
            val engineTag = when {
                !state.connected -> "主机离线"
                pc.apolloId == null -> "待完成引擎授权"
                apolloCheck?.status == "ok" -> "引擎就绪"
                else -> "局域网在线"
            }
            hostMetaText.text = "${pc.ip}  ·  $gpuTag  ·  $engineTag"
        }

        val emphasizeScan = !state.connected
        scanBtn.text = if (emphasizeScan) "扫码配对" else "扫码"
        scanBtn.backgroundTintList = ColorStateList.valueOf(
            if (emphasizeScan) ConnectorDesign.EMERALD else ConnectorDesign.BG_SURFACE_ELEVATED
        )
        scanBtn.iconTint = ColorStateList.valueOf(
            if (emphasizeScan) ConnectorDesign.INK_DARK else ConnectorDesign.EMERALD
        )
        scanBtn.setTextColor(if (emphasizeScan) ConnectorDesign.INK_DARK else ConnectorDesign.TEXT_PRIMARY)
        scanBtn.strokeWidth = if (emphasizeScan) 0 else dp(1)
        scanBtn.strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_SUBTLE)
        scanBtn.alpha = if (busy) 0.6f else 1f
    }

    private fun renderBanners(state: HomeState, busy: Boolean) {
        bannerArea.removeAllViews()
        val pc = state.host
        if (busy) {
            bannerArea.addView(row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ACTIVE, ConnectorDesign.BORDER_EMERALD, 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(label("●  ${state.progress}", 13.5f, ConnectorDesign.EMERALD, true))
            }, spaced(10))
        }
        if (state.notice.isNotEmpty()) {
            bannerArea.addView(row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, 0xFF231C10.toInt(), 0x77FFB84D, 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(label(state.notice, 13.5f, ConnectorDesign.WARNING_AMBER, false))
            }, spaced(10))
        }
        if (state.connected && pc != null && pc.apolloId == null && !busy) {
            bannerArea.addView(row().apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_EMERALD, 16)
                setPadding(dp(14), dp(11), dp(12), dp(11))
                addView(label("串流引擎尚未完成证书绑定，点击右侧一键自动绑定", 13f, ConnectorDesign.TEXT_PRIMARY, false), flex())
                addView(MaterialButton(this@HomeActivity).apply {
                    text = "重试绑定 Apollo"
                    isAllCaps = false
                    textSize = 12.5f
                    setTypeface(typeface, Typeface.BOLD)
                    cornerRadius = dp(12)
                    minHeight = dp(38)
                    backgroundTintList = ColorStateList.valueOf(ConnectorDesign.EMERALD)
                    setTextColor(ConnectorDesign.INK_DARK)
                    installPressScale()
                    setOnClickListener { model.retry() }
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            }, spaced(10))
        }
    }

    private fun renderQualityPresets(state: HomeState) {
        deckPresetsArea.removeAllViews()
        val container = if (wide) row() else deckPresetsArea
        if (wide) deckPresetsArea.addView(container)

        state.presets.forEachIndexed { i, preset ->
            val chosen = preset.id == state.selected
            val tile = column().apply {
                background = ConnectorDesign.cardDrawable(
                    this@HomeActivity,
                    fillColor = if (chosen) ConnectorDesign.BG_SURFACE_ACTIVE else ConnectorDesign.BG_SURFACE_ELEVATED,
                    strokeColor = if (chosen) ConnectorDesign.BORDER_EMERALD else ConnectorDesign.BORDER_SUBTLE,
                    radiusDp = 15
                )
                setPadding(dp(14), dp(12), dp(14), dp(12))
                isSelected = chosen
                isFocusable = true

                val titleRow = row()
                if (chosen) {
                    titleRow.addView(ImageView(this@HomeActivity).apply {
                        setImageResource(R.drawable.ic_gc_check)
                        setColorFilter(ConnectorDesign.EMERALD)
                    }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
                }
                val badgeSuffix = if (i == 0) " · 竞技推荐" else ""
                titleRow.addView(
                    label(
                        preset.name + badgeSuffix,
                        14.5f,
                        if (chosen) ConnectorDesign.EMERALD else ConnectorDesign.TEXT_PRIMARY,
                        true
                    ),
                    flex()
                )
                addView(titleRow)

                val hdrLabel = if (preset.hdr) " · HDR10" else ""
                addView(
                    label("${preset.fps} FPS  ·  ${preset.bitrateMbps} Mbps  ·  HEVC$hdrLabel", 12.5f, ConnectorDesign.TEXT_MUTED, false),
                    spaced(4)
                )
                installPressScale()
                setOnClickListener { model.select(preset) }
            }
            if (wide) {
                container.addView(tile, flex(i > 0))
            } else {
                container.addView(tile, spaced(if (i > 0) 8 else 0))
            }
        }
    }

    private fun renderAspectSelector(state: HomeState, activePreset: QualityPreset) {
        aspectSegmentsArea.removeAllViews()
        val modes = listOf(
            DisplayAspectMode.RATIO_16_9 to R.drawable.ic_gc_aspect_16_9,
            DisplayAspectMode.FULL_STRETCH to R.drawable.ic_gc_aspect_stretch,
            DisplayAspectMode.NATIVE_WIDE to R.drawable.ic_gc_aspect_wide,
        )
        modes.forEachIndexed { idx, (mode, iconRes) ->
            val selected = state.aspectMode == mode
            val tab = column().apply {
                gravity = Gravity.CENTER
                contentDescription = mode.title
                isSelected = selected
                isClickable = true
                isFocusable = true
                setPadding(dp(8), dp(10), dp(8), dp(10))
                if (selected) {
                    background = ConnectorDesign.cardDrawable(
                        this@HomeActivity,
                        ConnectorDesign.BG_SURFACE_ACTIVE,
                        ConnectorDesign.BORDER_EMERALD,
                        12
                    )
                }
                addView(ImageView(this@HomeActivity).apply {
                    setImageResource(iconRes)
                    setColorFilter(if (selected) ConnectorDesign.EMERALD else ConnectorDesign.TEXT_MUTED)
                }, LinearLayout.LayoutParams(dp(19), dp(19)))
                addView(
                    label(
                        mode.shortTitle,
                        12.5f,
                        if (selected) ConnectorDesign.EMERALD else ConnectorDesign.TEXT_PRIMARY,
                        true
                    ).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) }
                )
                installPressScale()
                setOnClickListener { model.selectAspect(mode) }
            }
            aspectSegmentsArea.addView(tab, flex(idx > 0))
        }
        aspectDescText.text = state.aspectMode.describeFor(activePreset)
    }

    private fun renderGamesGallery(state: HomeState, activePreset: QualityPreset) {
        iconJobs.forEach { it.cancel() }
        iconJobs.clear()
        librarySection.removeAllViews()

        val session = state.host
        if (!state.connected || session == null) {
            libraryCountBadge.text = "待连接"
            librarySection.addView(buildEmptyGalleryCard(
                iconRes = R.drawable.ic_gc_qr,
                title = "扫码配对你的游戏电脑",
                subtitle = "确保手机与电脑处于同一局域网 Wi-Fi，打开电脑端 PC Hub 点击「手机配对」，扫码一次即可畅玩游戏库。",
                buttonLabel = "立即扫码连接",
                onAction = ::openScanner
            ))
            return
        }

        if (state.games.isEmpty()) {
            libraryCountBadge.text = "0 款游戏"
            librarySection.addView(buildEmptyGalleryCard(
                iconRes = R.drawable.ic_gc_gamepad,
                title = "电脑游戏库暂无托管游戏",
                subtitle = "请在电脑端 PC Hub 一键导入游戏（如 Longshot）并点击「同步到 Apollo」，引擎将自动热重载生效。",
                buttonLabel = "刷新游戏库",
                onAction = model::refresh
            ))
            return
        }

        libraryCountBadge.text = "${state.games.size} 款就绪"

        // Featured Hero Showcase Card for the primary game
        val heroGame = state.games.first()
        librarySection.addView(buildHeroGameCard(session, heroGame, activePreset, state.aspectMode))

        // Adaptive grid for remaining games
        val rest = state.games.drop(1)
        if (rest.isNotEmpty()) {
            val cols = if (wide) 3 else 2
            rest.chunked(cols).forEach { rowGames ->
                librarySection.addView(row().apply {
                    repeat(cols) { colIdx ->
                        val game = rowGames.getOrNull(colIdx)
                        if (game == null) {
                            addView(Space(context), flex(colIdx > 0))
                        } else {
                            addView(buildCompactGameCard(session, game), flex(colIdx > 0))
                        }
                    }
                }, spaced(12))
            }
        }
    }

    private fun buildEmptyGalleryCard(
        iconRes: Int,
        title: String,
        subtitle: String,
        buttonLabel: String,
        onAction: () -> Unit,
    ): LinearLayout = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_SUBTLE, 22)
        val pad = dp(24)
        setPadding(pad, dp(28), pad, dp(26))

        val badgeFrame = FrameLayout(this@HomeActivity).apply {
            background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ACTIVE, ConnectorDesign.BORDER_EMERALD, 18)
        }
        badgeFrame.addView(ImageView(this@HomeActivity).apply {
            setImageResource(iconRes)
            setColorFilter(ConnectorDesign.EMERALD)
            val p = dp(14)
            setPadding(p, p, p, p)
        }, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        addView(badgeFrame, LinearLayout.LayoutParams(dp(56), dp(56)))

        addView(label(title, 18f, ConnectorDesign.TEXT_PRIMARY, true).apply {
            gravity = Gravity.CENTER
        }, spaced(14))
        addView(label(subtitle, 13.5f, ConnectorDesign.TEXT_MUTED, false).apply {
            gravity = Gravity.CENTER
        }, spaced(6))

        addView(MaterialButton(this@HomeActivity).apply {
            text = buttonLabel
            isAllCaps = false
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            icon = ContextCompat.getDrawable(this@HomeActivity, iconRes)
            iconTint = ColorStateList.valueOf(ConnectorDesign.INK_DARK)
            iconSize = dp(18)
            iconPadding = dp(8)
            cornerRadius = dp(15)
            minHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.EMERALD)
            setTextColor(ConnectorDesign.INK_DARK)
            installPressScale()
            setOnClickListener { onAction() }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })
    }

    private fun buildHeroGameCard(
        session: HostSession,
        game: LibraryGame,
        preset: QualityPreset,
        aspect: DisplayAspectMode,
    ): LinearLayout {
        val heroCard = column().apply {
            background = ConnectorDesign.heroDrawable(this@HomeActivity, ConnectorDesign.EMERALD)
            val pad = dp(if (wide) 22 else 18)
            setPadding(pad, pad, pad, pad)
        }

        val topSection = row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconBox = FrameLayout(this).apply {
            background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ELEVATED, 0x33FFFFFF, 20)
            clipToOutline = true
        }
        val iconView = ImageView(this).apply {
            setImageResource(R.drawable.ic_gc_gamepad)
            setColorFilter(ConnectorDesign.EMERALD)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val p = dp(16)
            setPadding(p, p, p, p)
        }
        iconBox.addView(iconView, FrameLayout.LayoutParams(-1, -1))
        topSection.addView(iconBox, LinearLayout.LayoutParams(dp(76), dp(76)))

        if (game.hasIcon) {
            iconJobs += lifecycleScope.launch {
                model.loadIcon(session, game)?.let { bmp ->
                    iconView.clearColorFilter()
                    val p = dp(9)
                    iconView.setPadding(p, p, p, p)
                    iconView.setImageBitmap(bmp)
                    val ambient = ConnectorDesign.extractAmbientAccent(bmp)
                    heroCard.background = ConnectorDesign.heroDrawable(this@HomeActivity, ambient)
                }
            }
        }

        val metaCol = column().apply {
            setPadding(dp(16), 0, 0, 0)
            addView(label("FEATURED  ·  低延迟掌机直连", 11f, ConnectorDesign.EMERALD, true))
            addView(label(game.name, 23f, ConnectorDesign.TEXT_PRIMARY, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, spaced(3))

            val tagsRow = row().apply {
                addView(buildMetaPill(if (game.virtualDisplay) "专属虚拟屏" else "物理主屏", true))
                addView(
                    buildMetaPill("${preset.fps}Hz · ${aspect.shortTitle}", false),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }
                )
            }
            addView(tagsRow, spaced(8))
        }
        topSection.addView(metaCol, flex())
        heroCard.addView(topSection)

        // Hero Action Buttons
        val actionsRow = row().apply {
            val needBind = session.apolloId == null
            val playBtn = MaterialButton(this@HomeActivity).apply {
                text = if (needBind) "绑定引擎并启动" else "开始游玩"
                isAllCaps = false
                maxLines = 1
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                icon = ContextCompat.getDrawable(this@HomeActivity, R.drawable.ic_gc_play)
                iconTint = ColorStateList.valueOf(ConnectorDesign.INK_DARK)
                iconSize = dp(19)
                iconPadding = dp(7)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                cornerRadius = dp(16)
                minHeight = dp(52)
                minWidth = 0
                setPadding(dp(12), 0, dp(12), 0)
                backgroundTintList = ColorStateList.valueOf(ConnectorDesign.EMERALD)
                setTextColor(ConnectorDesign.INK_DARK)
                installPressScale()
                setOnClickListener { if (needBind) model.retry() else model.play(game) }
            }
            addView(playBtn, LinearLayout.LayoutParams(0, -2, 1.15f))

            val padBtn = MaterialButton(this@HomeActivity).apply {
                text = "手柄方案"
                isAllCaps = false
                maxLines = 1
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                icon = ContextCompat.getDrawable(this@HomeActivity, R.drawable.ic_gc_gamepad)
                iconTint = ColorStateList.valueOf(ConnectorDesign.EMERALD)
                iconSize = dp(17)
                iconPadding = dp(6)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                cornerRadius = dp(16)
                minHeight = dp(52)
                minWidth = 0
                setPadding(dp(10), 0, dp(10), 0)
                backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ELEVATED)
                strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
                strokeWidth = dp(1)
                setTextColor(ConnectorDesign.TEXT_PRIMARY)
                installPressScale()
                setOnClickListener { showLayoutPicker(game) }
            }
            addView(padBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        }
        heroCard.addView(actionsRow, spaced(18))
        return heroCard
    }

    private fun buildCompactGameCard(session: HostSession, game: LibraryGame): LinearLayout {
        return column().apply {
            background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_SUBTLE, 18)
            val pad = dp(14)
            setPadding(pad, pad, pad, pad)

            val top = row()
            val iconFrame = FrameLayout(this@HomeActivity).apply {
                background = ConnectorDesign.cardDrawable(this@HomeActivity, ConnectorDesign.BG_SURFACE_ELEVATED, ConnectorDesign.BORDER_SUBTLE, 14)
                clipToOutline = true
            }
            val img = ImageView(this@HomeActivity).apply {
                setImageResource(R.drawable.ic_gc_gamepad)
                setColorFilter(ConnectorDesign.EMERALD)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val p = dp(11)
                setPadding(p, p, p, p)
            }
            iconFrame.addView(img, FrameLayout.LayoutParams(-1, -1))
            top.addView(iconFrame, LinearLayout.LayoutParams(dp(50), dp(50)))

            if (game.hasIcon) {
                iconJobs += lifecycleScope.launch {
                    model.loadIcon(session, game)?.let { bmp ->
                        img.clearColorFilter()
                        val p = dp(6)
                        img.setPadding(p, p, p, p)
                        img.setImageBitmap(bmp)
                    }
                }
            }

            val titleStack = column().apply {
                setPadding(dp(11), 0, 0, 0)
                addView(label(game.name, 16f, ConnectorDesign.TEXT_PRIMARY, true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(label(if (game.virtualDisplay) "虚拟屏" else "物理主屏", 12f, ConnectorDesign.EMERALD, false), spaced(2))
            }
            top.addView(titleStack, flex())
            addView(top)

            val actions = row().apply {
                val needBind = session.apolloId == null
                addView(MaterialButton(this@HomeActivity).apply {
                    text = if (needBind) "绑定" else "开始游玩"
                    isAllCaps = false
                    textSize = 13.5f
                    setTypeface(typeface, Typeface.BOLD)
                    icon = ContextCompat.getDrawable(this@HomeActivity, R.drawable.ic_gc_play)
                    iconTint = ColorStateList.valueOf(ConnectorDesign.INK_DARK)
                    iconSize = dp(16)
                    iconPadding = dp(5)
                    cornerRadius = dp(13)
                    minHeight = dp(44)
                    backgroundTintList = ColorStateList.valueOf(ConnectorDesign.EMERALD)
                    setTextColor(ConnectorDesign.INK_DARK)
                    installPressScale()
                    setOnClickListener { if (needBind) model.retry() else model.play(game) }
                }, flex())

                addView(buildIconActionButton(R.drawable.ic_gc_gamepad, "手柄方案 · ${game.name}") {
                    showLayoutPicker(game)
                }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(8) })
            }
            addView(actions, spaced(12))
        }
    }

    private fun buildMetaPill(text: String, highlight: Boolean) = TextView(this).apply {
        this.text = text
        textSize = 11.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (highlight) ConnectorDesign.EMERALD else ConnectorDesign.TEXT_MUTED)
        setPadding(dp(9), dp(3), dp(9), dp(3))
        background = ConnectorDesign.pillDrawable(
            this@HomeActivity,
            if (highlight) ConnectorDesign.EMERALD_SOFT else ConnectorDesign.BG_SURFACE_ELEVATED,
            if (highlight) 0x441CE8A5 else ConnectorDesign.BORDER_SUBTLE
        )
    }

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
        .apply { if (gap) marginStart = dp(10) }

    private fun label(value: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
}
