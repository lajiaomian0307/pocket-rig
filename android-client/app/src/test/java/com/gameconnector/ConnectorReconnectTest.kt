package com.gameconnector

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.display.StreamProfile
import com.gameconnector.hud.PerformanceHud
import com.gameconnector.hud.ReconnectBanner
import com.gameconnector.hud.StreamControlCallbacks
import com.gameconnector.hud.StreamControlDrawer
import com.limelight.Game
import com.limelight.R
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.shadows.ShadowMoonBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowMoonBridge::class])
class ConnectorReconnectTest {
    // Exercise Game's callbacks without launching the native decoder or a live PC session.
    class TestGame : Game() {
        var probes = 0
        override fun prepareConnectorRetry(ready: Consumer<Intent>, failed: Runnable) {
            if (++probes < 3) failed.run()
            else ready.accept(Intent(intent).putExtra(EXTRA_HOST, "240e::a"))
        }
        fun refresh(badge: String, relay: Boolean) = updateConnectorRoute(badge, relay)
    }

    private fun TestGame.field(name: String, value: Any) {
        Game::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun game() = Robolectric.buildActivity(TestGame::class.java).get().apply {
        intent = Intent(this, TestGame::class.java)
            .putExtra("com.gameconnector.quality", intArrayOf(1920, 1080, 60, 16, 0))
        StreamProfile.attachEndpoint(intent, HostEndpoint.p2p(), 47984)
        field("connectorStream", true)
        field("connectorForeground", true)
        field("prefConfig", PreferenceConfiguration())
        field("notificationOverlayView", TextView(this))
    }

    @Test fun failedProbesAdvanceBackoffUntilSuccessAndRestartWithTheReroutedIntent() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val game = game()
        val banner = ReconnectBanner(controller.get(), {}, {})
        game.field("reconnectBanner", banner)
        game.connectionTerminated(-1)
        for ((index, delay) in listOf(1500L, 3000L, 5000L).withIndex()) {
            assertEquals(View.VISIBLE, banner.visibility)
            assertTrue((banner.getChildAt(0) as TextView).text.contains("${index + 1}/3"))
            shadowOf(Looper.getMainLooper()).idleFor(delay - 1, TimeUnit.MILLISECONDS)
            assertEquals(index, game.probes)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
            assertEquals(index + 1, game.probes)
        }
        val launched = shadowOf(game).nextStartedActivity
        assertEquals(3, launched.getIntExtra("gc.reconnectCount", -1))
        assertEquals("240e::a", launched.getStringExtra(Game.EXTRA_HOST))
        assertTrue(launched.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0)
        assertTrue(game.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun gracefulTerminationOrExhaustedBudgetNeverStartsAnotherActivity() {
        for (graceful in listOf(true, false)) {
            val game = game()
            if (!graceful) game.intent.putExtra("gc.reconnectCount", 3)
            game.connectionTerminated(if (graceful) MoonBridge.ML_ERROR_GRACEFUL_TERMINATION else -1)
            assertTrue(game.isFinishing)
            assertEquals(0, game.probes)
            assertNull(shadowOf(game).nextStartedActivity)
        }
    }

    @Test fun onlyTenSecondsOfContinuedPlaybackRestoresTheBudgetAndClearsTheLegacyFlag() {
        val game = game()
        game.field("timerHandler", Handler(Looper.getMainLooper()))
        game.intent.putExtra("gc.reconnectCount", 2).putExtra("gc.reconnectAttempt", true)
        val schedule = Game::class.java.getDeclaredMethod("scheduleReconnectReset").apply { isAccessible = true }
        val main = shadowOf(Looper.getMainLooper())
        game.connected = true
        schedule.invoke(game)
        game.connected = false
        main.idleFor(10, TimeUnit.SECONDS)
        assertEquals(2, game.intent.getIntExtra("gc.reconnectCount", -1))
        game.connected = true
        schedule.invoke(game)
        main.idleFor(9999, TimeUnit.MILLISECONDS)
        assertEquals(2, game.intent.getIntExtra("gc.reconnectCount", -1))
        main.idleFor(1, TimeUnit.MILLISECONDS)
        assertEquals(0, game.intent.getIntExtra("gc.reconnectCount", -1))
        assertFalse(game.intent.hasExtra("gc.reconnectAttempt"))
    }

    @Test fun hiddenHudUpdatesDrawerAndQuickStepUsesLiveRelayOnlyDuringPoorRemotePlay() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.ConnectorTheme)
        activity.setContentView(View(activity))
        val hud = PerformanceHud(activity, false, false)
        val drawer = StreamControlDrawer(activity, object : StreamControlCallbacks {
            override val gameTitle = "Rally"
            override fun currentScaleMode() = PreferenceConfiguration.ScaleMode.FIT
            override fun onSelectScaleMode(mode: PreferenceConfiguration.ScaleMode) = Unit
            override fun isHudVisible() = false
            override fun onToggleHud() = false
            override fun onEditVirtualGamepad() = Unit
            override fun onSwitchGamepadTemplate() = Unit
            override fun onToggleSoftKeyboard() = Unit
            override fun onDisconnectOnly() = Unit
            override fun onQuitGameAndDisconnect() = Unit
        })
        val secondary = StreamControlDrawer::class.java.getDeclaredField("telemetrySecondary")
            .apply { isAccessible = true }.get(drawer) as TextView
        val warning = TextView(activity).apply { visibility = View.GONE }
        val game = game()
        game.connected = true
        game.field("connectorDrawer", drawer)
        game.field("connectorHud", hud)
        game.field("notificationOverlayView", warning)
        Game::class.java.getDeclaredMethod("bindConnectorTelemetry").apply { isAccessible = true }.invoke(game)
        fun sample(lost: Long) {
            hud.sample(60f, 1f, 23, (100L shl 32) or lost, 16f, 0)
            shadowOf(Looper.getMainLooper()).idle()
        }
        sample(3)
        sample(4)
        game.refresh("5G 中继", true)
        assertEquals(2, hud.latestTelemetry.consecutiveHighLossSamples)
        assertTrue(secondary.text.contains("5G 中继"))
        assertEquals(View.GONE, warning.visibility)
        sample(3)
        assertEquals(3.0, hud.latestTelemetry.lossPct)
        assertEquals(View.VISIBLE, warning.visibility)
        assertEquals("当前为中继通道 · 点此一键稳连降档（1080p 60Hz · 14M）", warning.text.toString())
        game.refresh("IPv6 直连", false)
        assertTrue(secondary.text.contains("IPv6 直连") && secondary.text.contains("3.00%"))
        assertTrue(warning.text.startsWith("当前跨网波动较大"))
        game.connectionStatusUpdate(MoonBridge.CONN_STATUS_OKAY)
        assertTrue(warning.isClickable)
        sample(1)
        assertEquals(View.GONE, warning.visibility)
        assertFalse(warning.isClickable || warning.hasOnClickListeners())
        game.connectionStatusUpdate(MoonBridge.CONN_STATUS_POOR)
        assertTrue(warning.isClickable)
        sample(0)
        assertEquals(View.VISIBLE, warning.visibility)
        game.connectionStatusUpdate(MoonBridge.CONN_STATUS_OKAY)
        assertEquals(View.GONE, warning.visibility)
        assertFalse(warning.performClick())
        game.intent.putExtra("com.gameconnector.quality", intArrayOf(1280, 720, 60, 8, 0))
        game.connectionStatusUpdate(MoonBridge.CONN_STATUS_POOR)
        assertFalse(warning.isClickable)
        assertEquals(View.GONE, drawer.visibility)
        assertEquals(View.GONE, hud.visibility)
        game.intent.putExtra("com.gameconnector.quality", intArrayOf(1920, 1080, 60, 16, 0))
            .putExtra("gc.reconnectCount", 2)
        game.connectionStatusUpdate(MoonBridge.CONN_STATUS_POOR)
        game.connected = false // No native stream to stop in this harness.
        assertTrue(warning.performClick())
        val next = shadowOf(game).nextStartedActivity
        assertEquals(0, next.getIntExtra("gc.reconnectCount", -1))
        assertArrayEquals(intArrayOf(1920, 1080, 60, 14, 0), StreamProfile.quality(next))
        controller.pause().stop().destroy()
    }
}
