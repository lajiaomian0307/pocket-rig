package com.gameconnector

import org.junit.Assert.*
import org.junit.Test
import com.gameconnector.hud.GameExitWatcher

class GameExitWatcherTest {
    @Test fun onlyConfirmedIdleAfterLaunchExits() {
        val watcher = GameExitWatcher()
        for (status in listOf(false, false, true, false, true, false, null, false))
            assertFalse(watcher.observe(status, true))
        assertTrue(watcher.observe(false, true))
    }

    @Test fun disabledDoesNotAccumulateIdle() {
        val watcher = GameExitWatcher()
        for (status in listOf(true, false, false)) assertFalse(watcher.observe(status, false))
        assertFalse(watcher.observe(false, true))
        assertTrue(watcher.observe(false, true))
    }
}
