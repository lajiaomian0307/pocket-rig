package com.gameconnector.hud

import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.DeviceCredentialStore
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.ui.ConnectorDesign
import com.gameconnector.ui.ConnectorDesign.installPressScale
import com.google.android.material.button.MaterialButton
import com.limelight.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen cinematic launch veil masking Windows desktop / launcher flicker until both
 * local MediaCodec frames and PC Win32 game window are ready, then fading out over 350ms.
 */
class GameLaunchSplashOverlay(
    activity: Activity,
    private val gameName: String,
    private val hostId: String?,
    private val gameId: String?,
    private val hasIcon: Boolean,
    private val useVirtualDisplay: Boolean,
    private val onBlockingChanged: (Boolean) -> Unit = {},
) : FrameLayout(activity) {

    private val startMs = SystemClock.elapsedRealtime()
    val gate = LaunchReadinessGate(hasGameId = !gameId.isNullOrBlank(), useVirtualDisplay = useVirtualDisplay)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var tickJob: Job? = null
    private var dismissing = false

    private val haloView: View
    private val iconImage: ImageView
    private val stageLabel: TextView
    private val progressBar: ShimmerProgressView
    private val skipButton: MaterialButton
    private var haloAnimator: ValueAnimator? = null

    private fun dp(v: Int) = ConnectorDesign.dp(context, v)
    private fun elapsed() = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)

    init {
        isClickable = true
        isFocusable = true
        elevation = dp(26).toFloat()
        background = AmbientBackdropViewDrawable()

        // Center cinematic stack
        val center = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(20), dp(28), dp(20))
        }

        // Pulsing halo + game emblem container
        val emblemBox = FrameLayout(context)
        haloView = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ConnectorDesign.BLUE_SOFT)
                setStroke(dp(2).coerceAtLeast(1), ConnectorDesign.BORDER_ELEVATED)
            }
        }
        emblemBox.addView(haloView, LayoutParams(dp(116), dp(116), Gravity.CENTER))

        val iconCard = FrameLayout(context).apply {
            background = ConnectorDesign.cardDrawable(
                context,
                fillColor = ConnectorDesign.BG_SURFACE_ELEVATED,
                strokeColor = ConnectorDesign.BORDER_ELEVATED,
                radiusDp = 24
            )
            elevation = dp(8).toFloat()
            clipToOutline = true
        }
        iconImage = ImageView(context).apply {
            setImageResource(R.drawable.ic_gc_gamepad)
            setColorFilter(ConnectorDesign.TEXT_PRIMARY)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(18)
            setPadding(pad, pad, pad, pad)
        }
        iconCard.addView(iconImage, LayoutParams(-1, -1))
        emblemBox.addView(iconCard, LayoutParams(dp(84), dp(84), Gravity.CENTER))
        center.addView(emblemBox, LinearLayout.LayoutParams(dp(120), dp(120)))

        // Tag pill
        val badge = TextView(context).apply {
            text = if (useVirtualDisplay) "SudoVDA 专属虚拟屏  ·  HEVC 低延迟直连" else "物理主屏  ·  HEVC 低延迟直连"
            textSize = 11.5f
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = ConnectorDesign.pillDrawable(context, ConnectorDesign.BG_SURFACE_ACTIVE, ConnectorDesign.BORDER_ELEVATED)
        }
        center.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })

        // Game title
        center.addView(TextView(context).apply {
            text = gameName.ifBlank { "正在启动游戏" }
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })

        // Stage text
        stageLabel = TextView(context).apply {
            text = gate.evaluate(0L).stageText(gameName)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ConnectorDesign.TEXT_MUTED)
        }
        center.addView(stageLabel, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })

        // Smooth animated shimmer bar
        progressBar = ShimmerProgressView(context)
        center.addView(progressBar, LinearLayout.LayoutParams(dp(240), dp(5)).apply { topMargin = dp(20) })

        addView(center, LayoutParams(-2, -2, Gravity.CENTER))

        // Bottom-right subtle manual reveal escape button (fades in after 2.5s)
        skipButton = MaterialButton(context).apply {
            text = "直接查看画面"
            isAllCaps = false
            textSize = 13f
            icon = ContextCompat.getDrawable(context, R.drawable.ic_gc_play)
            iconTint = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
            iconSize = dp(16)
            iconPadding = dp(6)
            cornerRadius = dp(18)
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ELEVATED)
            strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
            strokeWidth = dp(1)
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            alpha = 0f
            visibility = INVISIBLE
            installPressScale()
            setOnClickListener { applyDecision(gate.onManualSkip(elapsed())) }
        }
        addView(skipButton, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(dp(20), dp(20), dp(24), dp(22))
        })

        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(this, LayoutParams(-1, -1))
        onBlockingChanged(true)
    }

    fun updateSafeArea(margins: SafeAreaInsetsHelper.Margins) {
        val lp = skipButton.layoutParams as? LayoutParams ?: return
        lp.setMargins(
            margins.left + dp(16),
            margins.top + dp(16),
            margins.right + dp(18),
            margins.bottom + dp(16)
        )
        skipButton.layoutParams = lp
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimations()
        startLoops()
    }

    override fun onDetachedFromWindow() {
        stopAll()
        super.onDetachedFromWindow()
    }

    private fun startAnimations() {
        haloAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                val scale = 0.94f + 0.14f * f
                haloView.scaleX = scale
                haloView.scaleY = scale
                haloView.alpha = 0.45f + 0.55f * (1f - f)
            }
            start()
        }
        progressBar.start()
    }

    private fun startLoops() {
        val appContext = context.applicationContext
        // Ticker updates stages, skip button appearance (2.5s) and 9s fallback ceiling
        tickJob = scope.launch {
            while (isActive && !dismissing) {
                applyDecision(gate.onTick(elapsed()))
                delay(200L)
            }
        }
        // Optional icon fetch + 500ms PC Hub game window readiness polling
        if (!hostId.isNullOrBlank() && !gameId.isNullOrBlank()) {
            pollJob = scope.launch {
                val client = CompanionClient()
                val host = withContext(Dispatchers.IO) {
                    runCatching { DeviceCredentialStore(appContext).read() }.getOrNull()
                        ?.takeIf { it.hostId == hostId }
                } ?: return@launch

                if (hasIcon) {
                    launch {
                        val bmp = withContext(Dispatchers.IO) {
                            runCatching {
                                val bytes = client.icon(host, gameId)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                        }
                        if (bmp != null && !dismissing) {
                            iconImage.clearColorFilter()
                            val pad = dp(10)
                            iconImage.setPadding(pad, pad, pad, pad)
                            iconImage.setImageBitmap(bmp)
                        }
                    }
                }

                while (isActive && !dismissing) {
                    val status = withContext(Dispatchers.IO) {
                        runCatching { client.gameStatus(host, gameId, launching = true) }
                    }
                    status.getOrNull()?.let { (context as? com.limelight.Game)?.updateGameWindowStatus(it) }
                    val decision = status.fold(
                        onSuccess = { gate.onPcStatus(it.running, it.windowReady, elapsed()) },
                        onFailure = { gate.onProbeError(elapsed()) }
                    )
                    applyDecision(decision)
                    if (decision.shouldReveal) break
                    delay(500L)
                }
            }
        }
    }

    fun notifyConnectionStarted() {
        post { if (!dismissing) applyDecision(gate.onConnectionStarted(elapsed())) }
    }

    fun notifyVideoFrameRendered(frameCount: Int) {
        post { if (!dismissing) applyDecision(gate.onFrameRendered(frameCount, elapsed())) }
    }

    fun dismissImmediately() {
        post {
            if (dismissing) return@post
            dismissing = true
            isClickable = false
            onBlockingChanged(false)
            stopAll()
            (parent as? ViewGroup)?.removeView(this)
        }
    }

    private fun applyDecision(decision: GateDecision) {
        if (dismissing) return
        stageLabel.text = decision.stageText(gameName)
        if (decision.showSkipButton && skipButton.visibility != VISIBLE) {
            skipButton.visibility = VISIBLE
            skipButton.animate().alpha(1f).setDuration(220L).start()
        }
        if (decision.shouldReveal) {
            dismissing = true
            isClickable = false
            onBlockingChanged(false)
            stopAll()
            animate()
                .alpha(0f)
                .setDuration(350L)
                .withEndAction { (parent as? ViewGroup)?.removeView(this) }
                .start()
        }
    }

    private fun stopAll() {
        haloAnimator?.cancel()
        haloAnimator = null
        progressBar.stop()
        pollJob?.cancel()
        tickJob?.cancel()
        scope.cancel()
    }

    private class AmbientBackdropViewDrawable : GradientDrawable(
        Orientation.TL_BR,
        intArrayOf(ConnectorDesign.BG_OBSIDIAN, ConnectorDesign.BG_SURFACE, ConnectorDesign.BG_OBSIDIAN)
    ) {
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var lastW = -1
        private var lastH = -1

        override fun draw(canvas: Canvas) {
            super.draw(canvas)
            val w = bounds.width()
            val h = bounds.height()
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH) {
                lastW = w
                lastH = h
                val radius = (minOf(w, h) * 0.55f).coerceAtLeast(100f)
                glowPaint.shader = RadialGradient(
                    w * 0.5f,
                    h * 0.44f,
                    radius,
                    intArrayOf(ConnectorDesign.BLUE_SOFT, 0x103B82F6, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(bounds, glowPaint)
        }
    }

    private class ShimmerProgressView(context: android.content.Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private var animator: ValueAnimator? = null

        fun start() {
            if (animator != null) return
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1250L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedFraction
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h / 2f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
            val segW = w * 0.42f
            val startX = -segW + (w + segW) * phase
            barPaint.shader = LinearGradient(
                startX, 0f, startX + segW, 0f,
                intArrayOf(Color.TRANSPARENT, ConnectorDesign.ACCENT_BLUE, Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(startX.coerceAtLeast(0f), 0f, (startX + segW).coerceAtMost(w), h, r, r, barPaint)
        }
    }
}
