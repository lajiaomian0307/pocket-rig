package com.gameconnector.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gameconnector.companion.*
import com.gameconnector.gamepad.conflictDialog
import com.gameconnector.gamepad.dialog
import com.google.android.material.button.MaterialButton
import com.limelight.preferences.StreamSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class HomeActivity : AppCompatActivity() {
    private val model by lazy { ViewModelProvider(this)[HomeModel::class.java] }
    private val discovery by lazy { CompanionDiscovery(applicationContext) }
    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) it.data?.getStringExtra("pair")?.let(model::claim)
    }
    private val mint = Color.rgb(28, 232, 165)
    private val white = Color.rgb(238, 246, 255)
    private val muted = Color.rgb(156, 177, 204)
    private val navy = Color.rgb(6, 13, 26)
    private val panel = Color.rgb(16, 29, 49)
    private val wide get() = resources.configuration.screenWidthDp >= 640
    private lateinit var header: LinearLayout
    private lateinit var nearby: TextView
    private lateinit var quality: LinearLayout
    private lateinit var library: LinearLayout
    private lateinit var scan: MaterialButton
    private var previous: HomeState? = null
    private val iconJobs = mutableListOf<Job>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val body = column().apply {
            val pad = dp(if (wide) 32 else 20)
            setPadding(pad, dp(18), pad, dp(26))
        }
        body.addView(row().apply {
            addView(label("GAME  /  CONNECTOR", 17, mint, true), flex())
            scan = button("扫码配对", true) { scanner.launch(Intent(this@HomeActivity, QrScannerActivity::class.java)) }
            addView(scan)
        })
        header = column()
        body.addView(header, spaced(14))
        nearby = label("", 13, muted)
        body.addView(nearby, spaced(8))
        body.addView(label(if (model.gt8) "串流画质   /   真我 GT8 Pro" else "串流画质", 19, white, true), spaced(22))
        quality = column()
        body.addView(quality, spaced(12))
        body.addView(row().apply {
            addView(label("游戏库", 19, white, true), flex())
            addView(button("刷新") { model.refresh() })
        }, spaced(20))
        library = column()
        body.addView(library, spaced(10))
        body.addView(button("Artemis 高级设置") {
            startActivity(Intent(this, StreamSettings::class.java))
        }, spaced(24))
        setContentView(ScrollView(this).apply { addView(body) })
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

    override fun onStart() {
        super.onStart()
        discovery.start { names ->
            nearby.text = names.joinToString("\n") { "发现  ·  $it" }
            nearby.visibility = if (names.isEmpty() || model.ui.value.connected) View.GONE else View.VISIBLE
        }
    }
    override fun onStop() {
        discovery.stop()
        super.onStop()
    }

    private fun render(state: HomeState) {
        val busy = state.progress.isNotEmpty()
        scan.isEnabled = !busy
        nearby.visibility = if (state.connected || nearby.text.isEmpty()) View.GONE else View.VISIBLE
        header.apply {
            removeAllViews()
            card(true)
            val pc = state.host
            val status = when {
                state.connected -> "●  已连接    ${pc?.ip}"
                pc != null -> "○  未连接    ${pc.ip}"
                else -> "LOCAL   /   局域网串流"
            }
            addView(label(status, 13, if (state.connected) mint else muted, true))
            addView(label(pc?.name ?: "连接你的游戏电脑", 24, white, true), spaced(7))
            if (pc == null) {
                addView(label("电脑打开 PC Hub → 手机配对，连接同一 Wi-Fi 后扫码。", 14, muted), spaced(8))
            } else {
                fun check(id: String) = state.checks.firstOrNull { it.id == id }
                fun summary(id: String) = when (check(id)?.status) {
                    "ok" -> "就绪"
                    "warn" -> "待检查"
                    "error" -> "异常"
                    else -> "未检测"
                }
                val gpu = if (check("gpu_nvenc")?.summary?.contains("3060") == true) "RTX 3060" else "NVIDIA"
                addView(label("Apollo ${summary("apollo_host")}   /   $gpu ${summary("gpu_nvenc")}", 14, muted), spaced(7))
                if (state.connected && !busy) {
                    val action = if (pc.apolloId == null) "重试绑定 Apollo" else "重新绑定 Apollo"
                    addView(button(action, pc.apolloId == null) { model.retry() }, spaced(10))
                }
            }
            if (busy) addView(label(state.progress, 14, mint), spaced(8))
            if (state.notice.isNotEmpty()) addView(label(state.notice, 14, 0xffffce82.toInt()), spaced(8))
        }
        if (previous?.presets != state.presets || previous?.selected != state.selected) {
            quality.removeAllViews()
            val container = if (wide) row() else quality
            if (wide) quality.addView(container)
            state.presets.forEachIndexed { i, preset ->
                val chosen = preset.id == state.selected
                val tile = column().apply {
                    card(chosen)
                    val mark = if (chosen) "●  " else "○  "
                    val suffix = if (i == 0) " · 推荐" else ""
                    addView(label(mark + preset.name + suffix, 15, if (chosen) mint else white, true))
                    addView(label(preset.details, 13, muted), spaced(5))
                    isSelected = chosen
                    isFocusable = true
                    setOnClickListener { model.select(preset) }
                }
                container.addView(tile, if (wide) flex(i > 0) else spaced(if (i > 0) 8 else 0))
            }
        }
        if (previous?.games != state.games || previous?.host != state.host || previous?.connected != state.connected) {
            renderGames(state)
        }
        previous = state
    }

    private fun renderGames(state: HomeState) {
        iconJobs.forEach { it.cancel() }
        iconJobs.clear()
        library.removeAllViews()
        val session = state.host
        if (!state.connected || session == null || state.games.isEmpty()) {
            val text = if (state.connected) "在 PC Hub 导入游戏并同步到 Apollo，然后刷新。" else "连接电脑后，在这里选择游戏开始串流。"
            library.addView(label(text, 14, muted).apply { card(false) })
            return
        }
        val count = (resources.configuration.screenWidthDp / 175).coerceIn(2, 6)
        state.games.chunked(count).forEach { games ->
            library.addView(row().apply {
                repeat(count) { index ->
                    val game = games.getOrNull(index)
                    if (game == null) addView(Space(context), flex(index > 0))
                    else addView(column().apply {
                        card(false)
                        val image = ImageView(context).apply {
                            setImageResource(android.R.drawable.ic_media_play)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                        }
                        addView(image, LinearLayout.LayoutParams(-1, dp(76)))
                        if (game.hasIcon) iconJobs += lifecycleScope.launch {
                            model.loadIcon(session, game)?.let { image.setImageBitmap(it) }
                        }
                        addView(label(game.name, 17, white, true), spaced(12))
                        val screen = if (game.virtualDisplay) "虚拟屏" else "主屏"
                        val action = if (session.apolloId == null) "绑定" else "串流"
                        addView(label("$screen    /    ▶ $action", 13, mint, true), spaced(5))
                        addView(button("手柄方案") {
                            lifecycleScope.launch {
                                val options = model.templates()
                                dialog().setTitle("选择方案 · ${game.name}")
                                    .setItems(options.map { it.name }.toTypedArray()) { _, i ->
                                        dialog().setTitle("使用「${options[i].name}」？")
                                            .setMessage("将替换此游戏的自定义布局，并同步到 PC Hub。")
                                            .setPositiveButton("切换") { _, _ -> model.chooseLayout(game, options[i].layoutId) }
                                            .setNegativeButton("取消", null).show()
                                    }.show()
                            }
                        }, spaced(8))
                        isFocusable = true
                        setOnClickListener { if (session.apolloId == null) model.retry() else model.play(game) }
                    }, flex(index > 0))
                }
            }, spaced(9))
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun spaced(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun flex(gap: Boolean = false) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        .apply { if (gap) marginStart = dp(10) }

    private fun View.card(active: Boolean) {
        val pad = dp(15)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            setColor(if (active) 0xff102a32.toInt() else panel)
            setStroke(dp(1), if (active) 0x991ce8a5.toInt() else 0xff22344d.toInt())
            cornerRadius = dp(16).toFloat()
        }
    }
    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = MaterialButton(this).apply {
        text = value
        isAllCaps = false
        cornerRadius = dp(14)
        backgroundTintList = ColorStateList.valueOf(if (primary) mint else panel)
        setTextColor(if (primary) navy else mint)
        setOnClickListener { action() }
    }
}
