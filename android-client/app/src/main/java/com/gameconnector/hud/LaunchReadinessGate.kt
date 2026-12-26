package com.gameconnector.hud

data class GateDecision(
    val shouldReveal: Boolean,
    val showSkipButton: Boolean,
    val stageNumber: Int,
) {
    fun stageText(gameName: String): String = when (stageNumber) {
        1 -> "正在建立低延迟加密通道…"
        2 -> "正在匹配真我 GT8 Pro 虚拟显示器…"
        3 -> "正在启动 $gameName，等待游戏主画面就绪…"
        else -> "画面已就绪"
    }
}

/**
 * Dual-end launch readiness state machine:
 * - Waits for stable MediaCodec video output (decodedFrames >= 8)
 * - Combines with PC Hub Win32 game window readiness (pcWindowReady == true) or 9s safety cap
 * - Surfaces a manual "直接查看画面" skip escape hatch after 2.5s
 */
class LaunchReadinessGate(
    val hasGameId: Boolean,
    val useVirtualDisplay: Boolean = true,
    val minFrames: Int = 8,
    val minNoGameSplashMs: Long = 1200L,
    val skipButtonDelayMs: Long = 2500L,
    val maxWaitMs: Long = 9000L,
) {
    var decodedFrames: Int = 0
        private set
    var hasObservedRunning = false
        private set
    var pcRunning: Boolean = false
        private set
    var pcWindowReady: Boolean = false
        private set
    var connectionStarted: Boolean = false
        private set
    var manualSkipped: Boolean = false
        private set
    var revealed: Boolean = false
        private set

    fun onFrameRendered(totalFrames: Int, elapsedMs: Long): GateDecision {
        if (totalFrames > decodedFrames) decodedFrames = totalFrames
        return evaluate(elapsedMs)
    }

    fun onConnectionStarted(elapsedMs: Long): GateDecision {
        connectionStarted = true
        return evaluate(elapsedMs)
    }

    fun onPcStatus(running: Boolean, windowReady: Boolean, elapsedMs: Long): GateDecision {
        pcRunning = running || windowReady
        if (pcRunning) hasObservedRunning = true
        pcWindowReady = windowReady
        return evaluate(elapsedMs)
    }

    fun onProbeError(elapsedMs: Long): GateDecision {
        // Never stall or crash when PC Hub status endpoint is temporarily unreachable.
        return evaluate(elapsedMs)
    }

    fun onTick(elapsedMs: Long): GateDecision = evaluate(elapsedMs)

    fun onManualSkip(elapsedMs: Long = skipButtonDelayMs): GateDecision {
        manualSkipped = true
        return evaluate(elapsedMs)
    }

    fun evaluate(elapsedMs: Long): GateDecision {
        val safeElapsed = elapsedMs.coerceAtLeast(0L)
        val autoReady = decodedFrames >= minFrames && (
            if (hasGameId) (pcWindowReady || safeElapsed >= maxWaitMs)
            else safeElapsed >= minNoGameSplashMs
        )
        val ready = revealed || manualSkipped || autoReady
        if (ready) revealed = true
        val stage = when {
            ready -> 4
            connectionStarted || decodedFrames > 0 || pcRunning -> 3
            useVirtualDisplay && safeElapsed >= 450L -> 2
            else -> 1
        }
        return GateDecision(
            shouldReveal = ready,
            showSkipButton = !ready && safeElapsed >= skipButtonDelayMs,
            stageNumber = stage,
        )
    }
}
