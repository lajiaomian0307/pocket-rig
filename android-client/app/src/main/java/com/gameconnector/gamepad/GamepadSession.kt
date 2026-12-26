package com.gameconnector.gamepad

import android.hardware.input.InputManager
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.gameconnector.companion.DeviceCredentialStore
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import com.gameconnector.hud.PerformanceHud
import com.limelight.Game
import kotlinx.coroutines.*

/** One owner per GC stream. No static activity, input listener or timer. */
class GamepadSession(
    private val game: Game,
    hud: PerformanceHud,
    private val onSafeAreaChanged: ((Margins) -> Unit)? = null,
) {
    val output = GamepadOutput()
    val mouse = GamepadMouseController(output, { game.showMouseHint(it) }, { game.toggleKeyboard() })
    init { output.mouse = mouse }
    private val content = game.findViewById<FrameLayout>(android.R.id.content)
    private val pad = GamepadView(game, output)
    private var editor: LayoutEditorOverlay? = null
    val editing get() = editor != null
    private var margins = Margins(0, 0, 0, 0)
    private var repository: LayoutRepository? = null
    private var result: LayoutResult? = null
    private var connected = false
    private var resumed = false
    private var focused = game.hasWindowFocus()
    private var drawerOpen = false
    private var splashBlocking = false
    private var visible = false
    private var loading = true
    private val arbiter = InputModeArbiter { mode ->
        if (mode == InputMode.PHYSICAL_ACTIVE) pad.interactive(false)
        output.switchTo(mode)
        update()
    }

    init {
        pad.alpha = 0f
        content.addView(pad, FrameLayout.LayoutParams(-1, -1))
        hud.bindEditor({ safe ->
            margins = safe
            editor?.setSafeArea(safe)
            result?.let { pad.configure(it.layout, safe) }
            onSafeAreaChanged?.invoke(safe)
        }, ::openEditor)
        val hostId = requireNotNull(game.intent.getStringExtra("gc.hostId"))
        val gameId = requireNotNull(game.intent.getStringExtra("gc.gameId"))
        val defaultId = game.intent.getStringExtra("gc.defaultLayout")
        val context = game.applicationContext
        game.lifecycleScope.launch {
            try {
                val repo = withContext(Dispatchers.IO) {
                    val session = runCatching { DeviceCredentialStore(context).read() }.getOrNull()
                    LayoutRepository.create(context, hostId, gameId, defaultId, session?.takeIf { it.hostId == hostId })
                }
                repository = repo
                // Render the cached controls while the current PC version is in flight.
                apply(LayoutResult(withContext(Dispatchers.IO) { repo.cached() }, SyncStatus.LOCAL))
                val value = withContext(Dispatchers.IO) { repo.load() }
                apply(value)
                if (value.status != SyncStatus.SYNCED) toast(value.status.message)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { toast("无法读取手柄配置，请检查本地存储。") }
            finally { loading = false }
        }
    }

    private fun toast(text: String) = Toast.makeText(game, text, Toast.LENGTH_SHORT).show()
    private fun apply(next: LayoutResult) {
        result = next
        pad.configure(next.layout, margins)
        arbiter.autoHide = next.layout.settings.autoHideOnPhysicalGamepad
        update()
    }

    private fun update() {
        game.refreshConnectorHandle()
        val play = connected && resumed && !editing && !drawerOpen && !splashBlocking
        val active = play && focused
        output.enable(active)
        val show = play && result != null && arbiter.mode != InputMode.PHYSICAL_ACTIVE
        if (visible != show) {
            visible = show
            pad.showPad(show)
        }
        pad.interactive(show && active)
    }

    fun resume() {
        resumed = true
        arbiter.start(game.getSystemService(InputManager::class.java))
        update()
    }
    fun pause() {
        resumed = false
        update()
        arbiter.stop()
    }
    fun focus(value: Boolean) {
        focused = value
        if (value) arbiter.scan()
        update()
    }
    fun connection(value: Boolean) {
        connected = value
        update()
    }
    fun setDrawerOpen(open: Boolean) {
        if (drawerOpen == open) return
        drawerOpen = open
        update()
        if (open) game.clearConnectorButtons()
    }
    fun setSplashBlocking(blocking: Boolean) {
        if (splashBlocking == blocking) return
        splashBlocking = blocking
        update()
    }

    fun openEditor() {
        if (editing || !connected) return
        val repo = repository
        val initial = result
        if (repo == null || initial == null || loading) return toast("正在读取布局，请稍后再试。")
        val overlay = LayoutEditorOverlay(game, repo, initial, ::apply) {
            content.removeView(editor)
            editor = null
            update()
        }
        editor = overlay
        update()
        game.clearConnectorButtons()
        overlay.setSafeArea(margins)
        content.addView(overlay, ViewGroup.LayoutParams(-1, -1))
    }

    fun openTemplatePicker() {
        val repo = repository
        val current = result
        if (repo == null || current == null || loading) return toast("正在读取手柄模板，请稍候。")
        val all = repo.templates.all
        game.dialog()
            .setTitle("切换手柄方案")
            .setItems(all.map { it.name }.toTypedArray()) { _, index ->
                val chosen = all[index]
                game.lifecycleScope.launch {
                    val updated = runCatching {
                        withContext(Dispatchers.IO) {
                            repo.save(repo.templates.forGame(current.layout.gameId, chosen.layoutId, current.layout.updatedAt))
                        }
                    }.getOrNull()
                    if (updated != null) {
                        apply(updated)
                        toast("已切换为「${chosen.name}」")
                    } else {
                        toast("切换方案失败，请检查网络连接。")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun back() { editor?.requestExit() }
}
