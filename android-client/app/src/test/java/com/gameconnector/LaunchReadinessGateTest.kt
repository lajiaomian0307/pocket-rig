package com.gameconnector

import com.gameconnector.hud.LaunchReadinessGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchReadinessGateTest {

    @Test fun holdsSplashWhenDecodedFramesBelowThresholdEvenIfPcWindowReady() {
        val gate = LaunchReadinessGate(hasGameId = true)
        gate.onConnectionStarted(300L)
        val afterPc = gate.onPcStatus(running = true, windowReady = true, elapsedMs = 800L)
        assertFalse(afterPc.shouldReveal)
        assertEquals(3, afterPc.stageNumber)

        val sevenFrames = gate.onFrameRendered(7, 1200L)
        assertFalse(sevenFrames.shouldReveal)
    }

    @Test fun revealsImmediatelyOnceFramesReachEightAndPcWindowIsReady() {
        val gate = LaunchReadinessGate(hasGameId = true)
        assertEquals(1, gate.evaluate(0L).stageNumber)
        assertEquals(2, gate.evaluate(500L).stageNumber)

        gate.onPcStatus(running = true, windowReady = false, elapsedMs = 900L)
        val waitingWindow = gate.onFrameRendered(12, 1100L)
        assertFalse(waitingWindow.shouldReveal)
        assertEquals(3, waitingWindow.stageNumber)

        val ready = gate.onPcStatus(running = true, windowReady = true, elapsedMs = 1500L)
        assertTrue(ready.shouldReveal)
        assertFalse(ready.showSkipButton)
        assertEquals(4, ready.stageNumber)
        assertEquals("画面已就绪", ready.stageText("Longshot"))
    }

    @Test fun fallsBackToTimeoutRevealWhenPcWindowStaysUnreadyAndExposesSkipAfter2500Ms() {
        val gate = LaunchReadinessGate(hasGameId = true)
        gate.onFrameRendered(10, 2000L)
        assertFalse(gate.onTick(2499L).showSkipButton)

        val at2500 = gate.onTick(2500L)
        assertTrue(at2500.showSkipButton)
        assertFalse(at2500.shouldReveal)

        assertFalse(gate.onTick(8999L).shouldReveal)
        val timeoutReveal = gate.onTick(9000L)
        assertTrue(timeoutReveal.shouldReveal)
        assertFalse(timeoutReveal.showSkipButton)
    }

    @Test fun manualSkipRevealsImmediatelyAtAnyFrameCount() {
        val gate = LaunchReadinessGate(hasGameId = true)
        gate.onFrameRendered(1, 2600L)
        val skipped = gate.onManualSkip(2600L)
        assertTrue(skipped.shouldReveal)
        assertEquals(4, skipped.stageNumber)
    }

    @Test fun probeErrorsNeverCrashOrDeadlockAndNoGameIdModeRespectsMinimumSplashDuration() {
        val gateWithGame = LaunchReadinessGate(hasGameId = true)
        gateWithGame.onFrameRendered(9, 1000L)
        val afterErr = gateWithGame.onProbeError(3000L)
        assertFalse(afterErr.shouldReveal)
        assertTrue(afterErr.showSkipButton)
        assertTrue(gateWithGame.onProbeError(9000L).shouldReveal)

        val gateNoId = LaunchReadinessGate(hasGameId = false)
        assertFalse(gateNoId.onFrameRendered(10, 800L).shouldReveal)
        assertTrue(gateNoId.onTick(1200L).shouldReveal)
    }
}
