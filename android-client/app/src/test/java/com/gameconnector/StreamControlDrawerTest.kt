package com.gameconnector

import com.gameconnector.display.StreamViewScope
import android.app.Activity
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.gameconnector.companion.CompanionClient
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

    @Test fun backButtonOpensAndClosesDrawerSwitchesScaleModeTogglesHudAndStopsRemoteStream() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"stopped":true}"""))
            val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                chain.proceed(req.newBuilder().url(server.url(req.url.encodedPath)).build())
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
            hudTile.performClick()
            assertEquals(View.GONE, hud.visibility)
            hudTile.performClick()
            assertEquals(View.VISIBLE, hud.visibility)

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
}
