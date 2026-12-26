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
class GamepadSession(private val game: Game, hud: PerformanceHud) {
    val output = GamepadOutput()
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
    private var visible = false
    private var loading = true
    private val arbiter = InputModeArbiter { mode ->
        if (mode == InputMode.PHYSICAL_ACTIVE) pad.interactive(false)
        output.switchTo(mode)
        update()
    }

    init {
        pad.alpha = 0f
        content.addView(pad, FrameLayout.LayoutParams(-1,-1))
        hud.bindEditor({ safe ->
            margins = safe
            editor?.setSafeArea(safe)
            result?.let { pad.configure(it.layout, safe) }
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
        val play = connected && resumed && !editing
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
        content.addView(overlay, ViewGroup.LayoutParams(-1,-1))
    }

    fun back() { editor?.requestExit() }
}
