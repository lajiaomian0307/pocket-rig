package com.gameconnector.hud

import androidx.lifecycle.lifecycleScope
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.DeviceCredentialStore
import com.limelight.Game
import kotlinx.coroutines.*

class GameExitWatcher {
    var hasObservedRunning = false
        private set
    var consecutiveIdleCount = 0
        private set
    fun observe(running: Boolean?, enabled: Boolean): Boolean {
        if (running == true) hasObservedRunning = true
        consecutiveIdleCount = if (enabled && hasObservedRunning && running == false) consecutiveIdleCount + 1 else 0
        return consecutiveIdleCount == 2
    }
}

class ExitMonitor(private val game: Game, private val hostId: String, private val gameId: String) {
    private val prefs = game.getSharedPreferences("gc.stream", 0)
    private val watcher = GameExitWatcher()
    var enabled: Boolean
        get() = prefs.getBoolean("autoExit", true)
        set(value) {
            prefs.edit().putBoolean("autoExit", value).apply()
            watcher.observe(null, value)
        }

    // The launch overlay already probes every 500 ms. Hand over to this slower
    // poller only when the overlay is gone, retaining short-lived launchers.
    fun start(observedRunning: Boolean) {
        if (observedRunning) watcher.observe(true, enabled)
        polling.start()
    }

    private val polling = game.lifecycleScope.launch(start = CoroutineStart.LAZY) {
        val client = CompanionClient()
        val host = withContext(Dispatchers.IO) {
            runCatching { DeviceCredentialStore(game).read() }.getOrNull()
        }
        if (host == null || host.hostId != hostId) return@launch
        while (isActive) {
            val started = android.os.SystemClock.elapsedRealtime()
            val status = withContext(Dispatchers.IO) {
                runCatching { client.gameStatus(host, gameId) }.getOrNull()
            }
            if (status != null) game.updateGameWindow(status.windowRect)
            if (watcher.observe(status?.running, enabled)) {
                game.quitConnectorGameAndDisconnect(hostId, gameId)
                break
            }
            val interval = if (game.isGameOnly()) 1200L else 2000L
            delay((started + interval - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(100))
        }
    }
    fun stop() = polling.cancel()
}
