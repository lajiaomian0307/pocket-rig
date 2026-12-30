package com.gameconnector

import com.gameconnector.display.StreamViewScope
import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.P2pLinkMode
import com.gameconnector.display.StreamProfile
import com.gameconnector.display.WindowRect
import com.gameconnector.hud.GameOcclusionBanner
import com.gameconnector.hud.HudTelemetry
import com.gameconnector.hud.OcclusionTracker
import com.gameconnector.hud.PerformanceHud
import com.gameconnector.hud.StreamControlCallbacks
import com.gameconnector.hud.StreamControlDrawer
import com.limelight.R
import com.limelight.preferences.PreferenceConfiguration.ScaleMode
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StreamControlDrawerTest {
    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    @Test fun routeIsAlwaysInTelemetryAndOnlyRemoteStreamsAboveTheFloorOfferStepDown() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.ConnectorTheme)
        activity.setContentView(View(activity))
        for ((endpoint, height, bitrate) in listOf(Triple(HostEndpoint.p2p(), 900, 10),
            Triple(HostEndpoint.p2p(), 720, 8), Triple(session().activeEndpoint, 1080, 16))) {
            val intent = Intent().putExtra("com.gameconnector.quality", intArrayOf(1600, height, 60, bitrate, 0))
            StreamProfile.attachEndpoint(intent, endpoint, 47984, P2pLinkMode.RELAY)
            val remote = StreamProfile.isRemoteEndpoint(intent)
            val route = if (remote) "5G 中继" else "局域网"
            var taps = 0
            lateinit var drawer: StreamControlDrawer
            drawer = StreamControlDrawer(activity, object : StreamControlCallbacks {
                override val gameTitle = "Rally"
                override fun routeLabel() = StreamProfile.routeBadge(intent)
                override fun stabilityStepLabel() = StreamProfile.nextStabilityStep(intent)?.label
                override fun onStabilityStepDown() {
                    assertFalse(drawer.isOpen)
                    taps++
                }
                override fun currentScaleMode() = ScaleMode.FIT
                override fun onSelectScaleMode(mode: ScaleMode) = Unit
                override fun isHudVisible() = false
                override fun onToggleHud() = true
                override fun onEditVirtualGamepad() = Unit
                override fun onSwitchGamepadTemplate() = Unit
                override fun onToggleSoftKeyboard() = Unit
                override fun onDisconnectOnly() = error("Unexpected disconnect")
                override fun onQuitGameAndDisconnect() = error("Unexpected quit")
            })
            drawer.open()
            val labels = drawer.descendants().filterIsInstance<TextView>()
            assertTrue(labels.any { it.text.contains(route) })
            drawer.updateTelemetry(HudTelemetry("60 FPS", "1 ms", "32 ms", "0.50%", "$bitrate Mbps", routeText = route))
            assertTrue(labels.any { it.text.contains("60 FPS") && it.text.contains("RTT 32 ms") })
            assertTrue(labels.any { it.text.contains(route) && it.text.contains("0.50%") && it.text.contains("$bitrate Mbps") })
            val buttons = labels.filter { it.text.startsWith("一键稳连降档") }.toList()
            if (remote && height > 720) {
                val button = buttons.single()
                assertEquals("一键稳连降档（720p 60Hz · 8M）", button.text.toString())
                assertTrue(button.isFocusable && button.requestFocus())
                drawer.activateFocused()
                assertEquals(1, taps)
                assertEquals(View.GONE, drawer.visibility)
            } else {
                assertTrue(buttons.isEmpty())
                assertEquals(0, taps)
                drawer.close(immediate = true)
            }
        }
        controller.pause().stop().destroy()
    }

    @Test fun backButtonOpensAndClosesDrawerSwitchesScaleModeTogglesHudAndStopsRemoteStream() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"stopped":true}"""))
            val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/api/v1/health") {
                    assertNull(req.header("Authorization"))
                    reply(req, """{"status":"ok","hostId":"$hostId"}""")
                } else {
                    chain.proceed(req.newBuilder().url(server.url(req.url.encodedPath)).build())
                }
            }.build())

            val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume()
            val activity = controller.get()
            activity.setTheme(R.style.ConnectorTheme)
            activity.getSharedPreferences("gc.hud", 0).edit().clear().commit()
            activity.setContentView(View(activity))

            val hud = PerformanceHud(activity, persistPreference = false)
            val prefs = activity.getSharedPreferences("gc.stream.input", 0)
            prefs.edit().clear().commit()
            assertEquals(StreamViewScope.GAME_ONLY, StreamViewScope.read(prefs))
            var activeScale = ScaleMode.FIT
            var padPausedByDrawer = false
            var disconnectedOnly = false
            var stopStreamResult = false

            val drawer = StreamControlDrawer(activity, object : StreamControlCallbacks {
                override fun scope() = StreamViewScope.read(prefs)
                override fun selectScope(value: StreamViewScope) = value.save(prefs)
                override val gameTitle = "Longshot"
                override fun currentScaleMode() = activeScale
                override fun onSelectScaleMode(mode: ScaleMode) { activeScale = mode }
                override fun isHudVisible() = hud.visibility == View.VISIBLE
                override fun onToggleHud() = hud.toggleHidden()
                override fun onEditVirtualGamepad() = Unit
                override fun onSwitchGamepadTemplate() = Unit
                override fun onToggleSoftKeyboard() = Unit
                override fun onDisconnectOnly() { disconnectedOnly = true }
                override fun onQuitGameAndDisconnect() {
                    stopStreamResult = client.stopStream(session())
                }
                override fun onDrawerVisibilityChanged(open: Boolean) {
                    padPausedByDrawer = open
                }
            })

            assertFalse(drawer.isOpen)
            assertEquals(View.GONE, drawer.visibility)
            for (scope in listOf(StreamViewScope.FULL_SCREEN, StreamViewScope.GAME_ONLY)) {
                drawer.descendants().filterIsInstance<TextView>().first { it.text == scope.label }.performClick()
                assertEquals(scope, StreamViewScope.read(prefs))
            }

            // Back key opens drawer and pauses virtual gamepad
            assertTrue(drawer.handleBackPressed())
            assertTrue(drawer.isOpen)
            assertTrue(padPausedByDrawer)
            assertEquals(View.VISIBLE, drawer.visibility)

            // Live aspect ratio switching inside drawer
            val root = activity.findViewById<FrameLayout>(android.R.id.content)
            root.descendants().first { it.contentDescription == "全屏拉伸" }.performClick()
            assertEquals(ScaleMode.STRETCH, activeScale)

            root.descendants().first { it.contentDescription == "等比铺满" }.performClick()
            assertEquals(ScaleMode.FILL, activeScale)

            // Toggle HUD visibility from drawer tile
            val hudTile = root.descendants().first { it.contentDescription == "性能浮窗" }
            assertEquals(View.GONE, hud.visibility)
            hudTile.performClick()
            assertEquals(View.VISIBLE, hud.visibility)
            hudTile.performClick()
            assertEquals(View.GONE, hud.visibility)

            // Second back press closes drawer and unpauses virtual gamepad
            assertTrue(drawer.handleBackPressed())
            assertFalse(drawer.isOpen)
            assertFalse(padPausedByDrawer)

            // Reopen and trigger "退出游戏并断开" -> confirms dialog -> calls stopStream
            drawer.open()
            root.descendants().filterIsInstance<TextView>()
                .first { it.text == "退出游戏并断开" }
                .performClick()
            val confirm = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(confirm.isShowing)
            confirm.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(disconnectedOnly)
            assertTrue(stopStreamResult)
            val recorded = server.takeRequest()
            assertEquals("/api/v1/stream/stop", recorded.path)
            assertEquals("POST", recorded.method)
            assertEquals("Bearer $secret", recorded.getHeader("Authorization"))

            controller.pause().stop().destroy()
        } finally {
            server.shutdown()
        }
    }

    @Test fun honestOcclusionStateDebouncesAutoFocusShowsTopBannerAndDrawerFocusButton() {
        val rect = WindowRect(0.1f, 0.1f, 0.9f, 0.9f, 1728, 1080, 2560, 1600, false)
        // Never falsely claim "已锁定游戏窗口" when occluded!
        assertEquals(
            "游戏窗口被电脑窗口遮挡 · 请点下方置顶",
            OcclusionTracker.formatScopeHint(isGameOnly = true, rect = rect, cropped = true, occluded = true),
        )
        assertEquals(
            "已锁定游戏窗口 · 1728×1080",
            OcclusionTracker.formatScopeHint(isGameOnly = true, rect = rect, cropped = true, occluded = false),
        )

        val tracker = OcclusionTracker(debounceMs = 6_500L)
        // First occlusion triggers background auto-focus once without immediately nagging banner
        assertTrue(tracker.onStatus(isGameOnly = true, running = true, occludedNow = true, foregroundNow = false, virtualDisplayNow = false, nowMs = 1_000L))
        assertFalse(tracker.showBanner)
        // Still occluded on next poll -> shows honest top pill banner and does NOT re-spam auto-focus
        assertFalse(tracker.onStatus(isGameOnly = true, running = true, occludedNow = true, foregroundNow = false, virtualDisplayNow = false, nowMs = 2_200L))
        assertTrue(tracker.showBanner)
        // Resolved -> hides banner; re-occluded within 6.5s debounce -> shows banner without spamming auto-focus
        assertFalse(tracker.onStatus(isGameOnly = true, running = true, occludedNow = false, foregroundNow = true, virtualDisplayNow = true, nowMs = 3_000L))
        assertFalse(tracker.showBanner)
        assertFalse(tracker.onStatus(isGameOnly = true, running = true, occludedNow = true, foregroundNow = false, virtualDisplayNow = true, nowMs = 5_000L))
        assertTrue(tracker.showBanner)
        // After >= 6.5s debounce on a fresh episode -> auto-focus allowed again
        tracker.onStatus(isGameOnly = true, running = true, occludedNow = false, foregroundNow = true, virtualDisplayNow = true, nowMs = 6_000L)
        assertTrue(tracker.onStatus(isGameOnly = true, running = true, occludedNow = true, foregroundNow = false, virtualDisplayNow = true, nowMs = 8_000L))

        val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val activity = controller.get()
        activity.setTheme(R.style.ConnectorTheme)
        activity.setContentView(View(activity))

        var bannerFocusClicks = 0
        var drawerFocusClicks = 0
        val banner = GameOcclusionBanner(activity) { bannerFocusClicks++ }
        assertEquals(View.GONE, banner.visibility)
        banner.updateVisibility(true)
        assertEquals(View.VISIBLE, banner.visibility)

        val root = activity.findViewById<FrameLayout>(android.R.id.content)
        root.descendants().first { it.contentDescription == OcclusionTracker.BANNER_TEXT }.performClick()
        assertEquals(1, bannerFocusClicks)

        val drawer = StreamControlDrawer(activity, object : StreamControlCallbacks {
            override val gameTitle = "Longshot"
            override fun scopeHint() = OcclusionTracker.formatScopeHint(true, rect, true, true)
            override fun onFocusGameWindow() { drawerFocusClicks++ }
            override fun currentScaleMode() = ScaleMode.FIT
            override fun onSelectScaleMode(mode: ScaleMode) = Unit
            override fun isHudVisible() = true
            override fun onToggleHud() = true
            override fun onEditVirtualGamepad() = Unit
            override fun onSwitchGamepadTemplate() = Unit
            override fun onToggleSoftKeyboard() = Unit
            override fun onDisconnectOnly() = Unit
            override fun onQuitGameAndDisconnect() = Unit
        })
        drawer.open()
        assertTrue(root.descendants().filterIsInstance<TextView>().any { it.text == "游戏窗口被电脑窗口遮挡 · 请点下方置顶" })
        assertFalse(root.descendants().filterIsInstance<TextView>().any { it.text.contains("已锁定游戏窗口") })
        root.descendants().filterIsInstance<TextView>().first { it.text == "拉起游戏到最前" }.performClick()
        assertEquals(1, drawerFocusClicks)
        controller.pause().stop().destroy()
    }
}
