package com.gameconnector

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.gameconnector.companion.*
import com.gameconnector.display.DisplayAspectMode
import com.gameconnector.display.QualityPreset
import com.gameconnector.display.StreamProfile
import com.gameconnector.hud.PerformanceHud
import com.gameconnector.ui.HomeActivity
import com.gameconnector.ui.HomeModel
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.shadows.ShadowMoonBridge
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowMoonBridge::class])
class HomeTest {
    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }

    @Test fun resolvedGt8TargetSurvivesLaunchIntentForEveryAspect() {
        val device = com.gameconnector.display.DeviceCapabilities(3136, 1440, listOf(60, 90, 120, 144))
        for (aspect in DisplayAspectMode.entries) {
            val config = com.gameconnector.display.StreamPerformanceConfig(aspect = aspect)
            val spec = aspect.resolve(config.resolve(device))
            val intent = Intent()
            StreamProfile.attach(intent, spec, aspect)
            val prefs = PreferenceConfiguration()
            assertTrue(StreamProfile.apply(intent, prefs))
            assertEquals(if (aspect == DisplayAspectMode.NATIVE_WIDE) 3136 else 2560, prefs.width)
            assertEquals(1440, prefs.height)
            assertEquals(144f, prefs.fps, 0f)
            assertEquals(aspect.scaleMode, prefs.videoScaleMode)
        }
    }

    @Test fun scanPreemptsBlockedStartupRefreshAndLoadsClaimedHostExactlyOnce() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("gc.updates", 0).edit().putLong("checkedAt", System.currentTimeMillis()).commit()
        val old = "192.168.1.99"
        val store = object : Sessions {
            private var host = HostSession(hostId, "Old", old, 19527, 47989, secret)
            override fun read() = host
            override fun save(s: HostSession) { host = s }
        }
        val probing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == old) {
                probing.countDown()
                release.await(10, TimeUnit.SECONDS)
                throw SocketTimeoutException()
            }
            val path = request.url.encodedPath.removePrefix("/api/v1/")
            paths.add(path)
            reply(request, when (path) {
                "health" -> """{"status":"ok","hostId":"$hostId"}"""
                "pair/claim" -> """{"deviceToken":"$secret","hostInfo":{"hostId":"$hostId","hostName":"PC",
                    "ips":["$ip"],"companionPort":19527},"apolloHost":{"ips":["$ip"],"apolloHttpPort":47989}}"""
                "games" -> """[{"id":"game","name":"Test","apolloAppName":"Test","useVirtualDisplay":false}]"""
                "doctor" -> """{"checks":[{"id":"ok","status":"ok","summary":"OK"}]}"""
                else -> error("Unexpected request $path")
            })
        }.build())
        val model = HomeModel(app, client, store, ApolloPairing { _, _ -> "bound" })
        try {
            assertTrue(probing.await(5, TimeUnit.SECONDS))
            val raw = payload(System.currentTimeMillis() + 90_000)
            model.claim(raw)
            model.claim(raw)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (model.ui.value.checks.isEmpty() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(listOf("health", "pair/claim", "games", "doctor"), paths)
            assertEquals("bound", store.read().apolloId)
            val state = model.ui.value
            assertTrue(state.connected)
            assertEquals(ip, state.host?.ip)
            assertEquals("game", state.games.single().id)
            assertEquals("ok", state.checks.single().id)
        } finally {
            release.countDown()
        }
    }

    @Test fun scannerOffersPasteWithoutCameraPermission() {
        shadowOf(RuntimeEnvironment.getApplication().packageManager)
            .setSystemFeature(PackageManager.FEATURE_CAMERA_FLASH, false)
        val controller = Robolectric.buildActivity(QrScannerActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<View>(android.R.id.content)
        assertFalse(root.descendants().filterIsInstance<TextView>().any { it.text.contains("补光") })
        root.descendants().filterIsInstance<TextView>().first { it.text.contains("手动粘贴") }.performClick()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val edit = dialog.window!!.decorView.descendants().filterIsInstance<EditText>().first()
        edit.setText(payload(System.currentTimeMillis() + 90_000))
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun scannerResetsFlashControlOnPause() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_FLASH, true)
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        val controller = Robolectric.buildActivity(QrScannerActivity::class.java).setup()
        val root = controller.get().findViewById<View>(android.R.id.content)
        val button = root.descendants().filterIsInstance<TextView>().single { it.text == "开启补光" }
        assertTrue(button.isEnabled)
        button.performClick()
        assertEquals("关闭补光", button.text.toString())
        controller.pause()
        assertEquals("开启补光", button.text.toString())
        controller.stop().destroy()
    }

    @Test fun mainActivityAppliesEdgeToEdgeInsetsAndPersistsQualityAndAspectChoices() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val scroll = root.getChildAt(0) as ScrollView
        assertTrue(scroll.clipToPadding)
        assertTrue(root.descendants().filterIsInstance<TextView>().any { it.text.contains("本机硬件上限") && it.text.contains(" @ ") })
        val initialTop = scroll.paddingTop
        val initialBottom = scroll.paddingBottom

        // Dispatch synthetic Realme GT8 Pro status bar + navigation bar insets
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 108, 0, 48))
            .build()
        ViewCompat.dispatchApplyWindowInsets(scroll, insets)
        assertEquals(initialTop + 108, scroll.paddingTop)
        assertEquals(initialBottom + 48, scroll.paddingBottom)

        assertFalse(root.descendants().filterIsInstance<TextView>().any { it.text.contains("2K 满血原画") })
        root.descendants().filterIsInstance<TextView>().first { it.text.startsWith("调节") }.performClick()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
        fun click(title: String) = dialog.window!!.decorView.descendants().filterIsInstance<TextView>()
            .first { it.text == title }.performClick()
        click("自定义")
        click(DisplayAspectMode.RATIO_16_9.shortTitle)
        click("应用")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(DisplayAspectMode.RATIO_16_9, DisplayAspectMode.read(activity))
        assertFalse(com.gameconnector.display.StreamPerformanceConfig.read(activity).autoMax)
        controller.recreate()
        val recreatedRoot = controller.get().findViewById<ViewGroup>(android.R.id.content)
        assertTrue(recreatedRoot.descendants().filterIsInstance<TextView>().any { it.text.contains("16:9 适配") })
        controller.pause().stop().destroy()
    }

    @Test fun profileOnlyChangesExplicitLaunches() {
        val intent = Intent()
        val prefs = PreferenceConfiguration()
        assertFalse(StreamProfile.apply(intent, prefs))
        StreamProfile.attach(intent, QualityPreset.defaults[1])
        assertTrue(StreamProfile.apply(intent, prefs))
        assertEquals(3136, prefs.width)
        assertEquals(120f, prefs.fps, 0.01f)
        assertTrue(prefs.enableHdr)
        assertEquals(80000, prefs.meteredBitrate)
        assertEquals(0, prefs.renderMode)
        assertEquals(PreferenceConfiguration.FormatOption.FORCE_HEVC, prefs.videoFormat)
    }

    @Test fun hudCollapsesAndPassesOutsideTouchThrough() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.getSharedPreferences("gc.hud", 0).edit().clear().commit()
        var touched = false
        val game = View(activity).apply { setOnTouchListener { _, _ -> touched = true; true } }
        activity.setContentView(game)
        val hud = PerformanceHud(activity, persistPreference = false)
        assertEquals(View.GONE, hud.visibility)
        assertTrue(hud.toggleHidden())
        val root = activity.findViewById<FrameLayout>(android.R.id.content)
        var opened = false
        hud.bindEditor({}) { opened = true }
        val controlBtn = root.descendants().first { it.contentDescription == "打开控制面板" }
        val actionsBar = controlBtn.parent as View
        assertEquals(View.GONE, actionsBar.visibility)
        val exact = View.MeasureSpec.EXACTLY
        root.measure(View.MeasureSpec.makeMeasureSpec(1800, exact), View.MeasureSpec.makeMeasureSpec(900, exact))
        root.layout(0, 0, 1800, 900)
        hud.sample(143.9f, 2f, 5, (100L shl 32) or 2L, 53.5f, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("144 FPS", hud.text.toString())
        hud.performClick()
        assertTrue(hud.text.contains("2.00%") && hud.text.contains("53.5 Mbps"))
        assertEquals(View.VISIBLE, actionsBar.visibility)
        controlBtn.performClick()
        assertTrue(opened)
        shadowOf(Looper.getMainLooper()).idle()
        val x = game.right - 5f
        val y = game.bottom - 5f
        assertTrue(x > 0 && y > hud.bottom)
        val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, y, 0)
        root.dispatchTouchEvent(event)
        event.recycle()
        assertTrue(touched)
        assertEquals("144 FPS", hud.text.toString())
        assertEquals(View.GONE, actionsBar.visibility)
        controller.pause().stop().destroy()
    }
}
