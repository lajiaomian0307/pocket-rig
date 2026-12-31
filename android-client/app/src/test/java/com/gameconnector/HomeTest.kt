package com.gameconnector

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.gameconnector.companion.*
import com.gameconnector.display.DisplayAspectMode
import com.gameconnector.display.FramePacingMode
import com.gameconnector.display.QualityPreset
import com.gameconnector.display.ResolvedStreamSpec
import com.gameconnector.display.StreamAudioMode
import com.gameconnector.display.StreamCodecMode
import com.gameconnector.display.StreamPerformanceConfig
import com.gameconnector.display.StreamProfile
import com.gameconnector.gamepad.GameProfile
import com.gameconnector.gamepad.PerGameProfileStore
import com.gameconnector.hud.PerformanceHud
import com.gameconnector.ui.ConnectorDesign
import com.gameconnector.ui.HomeActivity
import com.gameconnector.ui.HomeModel
import com.gameconnector.ui.HomeState
import com.gameconnector.ui.shortBadge
import com.limelight.nvstream.StreamConfiguration
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.shadows.ShadowMoonBridge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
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

    private fun HomeActivity.press(key: Int, repeat: Int = 0): Boolean =
        dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, repeat).apply {
            source = InputDevice.SOURCE_GAMEPAD
        })

    private val games = listOf(
        LibraryGame("a", "Rally", "Rally", true, false, lastPlayedAt = 10L),
        LibraryGame("b", "Orbit", "Orbit", false, false, lastPlayedAt = 30L),
        LibraryGame("c", "Journey", "Journey", false, false)
    )

    private fun library() = HomeState(
        host = HostSession(hostId, "Gaming PC", ip, 19527, 47989, secret, "bound"),
        connected = true, games = games, performance = com.gameconnector.display.StreamPerformanceConfig(),
        ping = LanPing(4.1, 0.2), telemetry = HostTelemetry("NVIDIA GeForce RTX 3060 Laptop GPU", 41)
    )

    private fun p2pHost() = HostSession(hostId, "Gaming PC", emptyList(), HostEndpoint.p2p(), secret,
        "bound", tlsCertSha256 = token, p2p = descriptor)

    @Test fun linkBadgeAndAdviceRespondToLiveTelemetryWithoutStaleWarnings() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        fun labels() = root.descendants().filterIsInstance<TextView>().filter { it.isShown }
            .map { it.text.toString() }.toList()
        val state = library().copy(host = p2pHost(), ping = null)
        activity.render(state)
        assertTrue("5G P2P" in labels())
        assertFalse(labels().any { it.startsWith("网络") })
        fun sample(link: P2pLinkQuality) = activity.render(state.copy(ping = LanPing(180.0, 3.0),
            telemetry = HostTelemetry("RTX 3060", 38, link)))
        val direct = P2pLinkQuality(P2pLinkMode.DIRECT, 38.9, 0.0)
        sample(direct)
        assertTrue(labels().containsAll(listOf("5G 直连", "网络良好", "38.9 ms · RTX 3060 38°C")))
        assertTrue(labels().any { it.startsWith("推荐 ") && it.contains("12 Mbps · HEVC · 极致顺滑") })
        sample(direct.copy(ipv6 = true, lossPct = 0.5))
        assertTrue(labels().containsAll(listOf("IPv6 直连", "38.9 ms · 丢包 0.5% · RTX 3060 38°C")))
        sample(direct.copy(mode = P2pLinkMode.RELAY))
        assertTrue(labels().containsAll(listOf("5G 中继", "网络受限")))
        assertTrue(labels().any { it.startsWith("推荐 ") && it.contains("10 Mbps · HEVC · 极致顺滑") })
        sample(direct.copy(lossPct = 5.0))
        assertTrue(labels().containsAll(listOf("网络过差", "当前网络过差，暂不支持正常游玩")))
        activity.render(state.copy(connected = false))
        assertFalse(labels().contains("网络过差"))
        controller.pause().stop().destroy()
    }

    @Test fun applyRecommendationFollowsSelectedGameAndPreservesItsOtherSettings() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val store = PerGameProfileStore(activity)
        val original = GameProfile(StreamPerformanceConfig(aspect = DisplayAspectMode.NATIVE_WIDE,
            audioMode = StreamAudioMode.BOTH, codec = StreamCodecMode.AV1), swapNintendoButtons = true)
        store.save("c", original)
        val global = store.read(null)
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        fun action(label: String) = root.descendants().filterIsInstance<TextView>().single { it.text == label }
        val state = library().copy(ping = LanPing(110.0, 5.0))
        activity.render(state)
        activity.press(KeyEvent.KEYCODE_BUTTON_R1)
        val apply = action("一键应用推荐")
        assertTrue(apply.isEnabled && apply.isFocusable)
        apply.performClick()
        val saved = store.read("c")
        assertTrue(saved.swapNintendoButtons)
        assertEquals(DisplayAspectMode.NATIVE_WIDE, saved.performance.aspect)
        assertEquals(StreamAudioMode.BOTH, saved.performance.audioMode)
        assertEquals(8, saved.performance.bitrateMbps)
        assertEquals(FramePacingMode.SMOOTH, saved.performance.framePacing)
        assertEquals(StreamCodecMode.HEVC, saved.performance.codec)
        assertEquals(global, store.read(null))
        assertEquals(global, store.read("b"))
        activity.render(state.copy(profileRevision = 1))
        assertFalse(action("已匹配推荐").isEnabled)
        activity.press(KeyEvent.KEYCODE_BUTTON_L1)
        assertTrue(action("一键应用推荐").isEnabled)
        activity.render(state.copy(games = emptyList()))
        action("一键应用推荐").performClick()
        assertEquals(8, store.read(null).performance.bitrateMbps)
        controller.pause().stop().destroy()
    }

    private fun launchModel(targets: MutableList<ResolvedStreamSpec>, requests: MutableList<String>,
                            legacyHub: Boolean = false, host: HostSession = p2pHost(),
                            link: String = """{"mode":"relay","latencyMs":130,"lossPct":5}""",
                            nextLink: () -> String = { link }): HomeModel {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("gc.updates", 0).edit().putLong("checkedAt", System.currentTimeMillis()).commit()
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath.substringAfter("/api/v1/")
            requests.add(path)
            if (legacyHub && path == "host/telemetry") return@addInterceptor reply(req, "{}", 404)
            reply(req, when (path) {
                "health" -> """{"status":"ok","hostId":"$hostId"}"""
                "network/endpoints" -> """{"hostId":"$hostId","endpoints":[]}"""
                "games" -> """[{"id":"a","name":"Rally","apolloAppName":"Rally","useVirtualDisplay":true}]"""
                "doctor" -> """{"checks":[]}"""
                "network/ping" -> """{"ok":true,"serverTimeMs":42}"""
                "host/telemetry" -> """{"p2pLink":${nextLink()}}"""
                "stream/prepare" -> """{"applied":true}"""
                else -> error("Unexpected request")
            })
        }.build(), TestTunnel())
        val bridge = Mockito.mock(ArtemisBridge::class.java) { call ->
            val target = call.getArgument<ResolvedStreamSpec>(2)
            targets.add(target)
            Intent(app, Activity::class.java).also {
                StreamProfile.attachEndpoint(it, call.getArgument<HostSession>(0).activeEndpoint, 47984,
                    call.getArgument(4), call.getArgument(5))
                StreamProfile.attach(it, target, call.getArgument(3))
            }
        }
        return HomeModel(app, client, TestSessions(host), artemis = bridge, p2pWarmupDelayMs = 0)
    }

    private fun checkRemoteLaunch(intent: Intent, kind: EndpointKind, mode: P2pLinkMode, pacing: FramePacingMode) {
        assertEquals(kind.name, intent.getStringExtra("gc.endpointKind"))
        assertEquals(mode.name, intent.getStringExtra("gc.p2pMode"))
        assertEquals(pacing.name, intent.getStringExtra("gc.framePacing"))
        assertEquals(1024, StreamProfile.maxPacketSize(intent))
        assertEquals(StreamConfiguration.STREAM_CFG_REMOTE, StreamProfile.remoteConfiguration(intent))
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp-port-xxhdpi")
    fun playUsesDirectRttOrUnsampledWanDefaultsWithoutPersistingAutoPacing() {
        val remote = HostEndpoint("home.example.com", 443, 48100, "https", EndpointKind.REMOTE)
        val vpn = HostEndpoint("100.64.1.4", 19527, 47989, "http", EndpointKind.VPN)
        for (endpoint in listOf(HostEndpoint.p2p(), remote, vpn)) {
            val p2p = endpoint.kind == EndpointKind.P2P
            val host = if (p2p) p2pHost() else HostSession(hostId, "PC", listOf(endpoint), endpoint, secret, "bound")
            val targets = CopyOnWriteArrayList<ResolvedStreamSpec>()
            val requests = CopyOnWriteArrayList<String>()
            val model = launchModel(targets, requests, host = host, link = """{"mode":"direct","latencyMs":35,"ipv6":true}""")
            awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
            model.play(games.first())
            awaitHome { targets.isNotEmpty() && model.ui.value.progress.isEmpty() }
            val intent = runBlocking { withTimeout(5000) { model.intents.first() } }
            checkRemoteLaunch(intent, endpoint.kind, if (p2p) P2pLinkMode.DIRECT else P2pLinkMode.UNKNOWN,
                if (p2p) FramePacingMode.BALANCED else FramePacingMode.SMOOTH)
            assertEquals(p2p, intent.getBooleanExtra("gc.p2pIpv6", false))
            if (p2p) assertEquals("IPv6 直连", StreamProfile.routeBadge(intent))
            assertEquals(if (p2p) 16 else 12, targets.single().bitrateMbps)
            assertEquals(FramePacingMode.MIN_LATENCY, model.profile(games.first()).performance.framePacing)
            assertEquals(p2p, "host/telemetry" in requests)
        }
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp-port-xxhdpi")
    fun warmupUpgradesRelayAndStopsPollingOnTheFirstDirectSample() {
        val targets = CopyOnWriteArrayList<ResolvedStreamSpec>()
        val requests = CopyOnWriteArrayList<String>()
        var samples = 0
        val model = launchModel(targets, requests) {
            if (++samples < 3) """{"mode":"relay","latencyMs":90}"""
            else """{"mode":"direct","latencyMs":25,"ipv6":true}"""
        }
        awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
        model.play(games.first())
        awaitHome { targets.isNotEmpty() && model.ui.value.progress.isEmpty() }
        assertEquals(3, samples)
        assertEquals(1080, targets.single().height)
        assertEquals(16, targets.single().bitrateMbps)
        val intent = runBlocking { withTimeout(5000) { model.intents.first() } }
        checkRemoteLaunch(intent, EndpointKind.P2P, P2pLinkMode.DIRECT, FramePacingMode.BALANCED)
        assertEquals("IPv6 直连", StreamProfile.routeBadge(intent))
    }

    @Test fun warmupSkipsLanAndNativeIpv6AndNeverWaitsOnAlreadyDirectP2p() {
        val native = HostEndpoint("240e::1", 19528, 47989, "https", EndpointKind.IPV6)
        val pinned = HostSession(hostId, "PC", listOf(native), native, secret, "bound", tlsCertSha256 = token)
        for (host in listOf(pinned, session().bound("bound"), p2pHost())) {
            val targets = CopyOnWriteArrayList<ResolvedStreamSpec>()
            val requests = CopyOnWriteArrayList<String>()
            val model = launchModel(targets, requests, host = host, link = """{"mode":"direct","latencyMs":18}""")
            awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
            model.play(games.first())
            awaitHome { targets.isNotEmpty() && model.ui.value.progress.isEmpty() }
            assertEquals(if (host.activeEndpoint.kind == EndpointKind.P2P) 1 else 0,
                requests.count { it == "host/telemetry" })
        }
    }

    @Test fun p2pPlaySamplesMissingLinkBeforeResolvingRelayCap() {
        val targets = CopyOnWriteArrayList<ResolvedStreamSpec>()
        val requests = CopyOnWriteArrayList<String>()
        val model = launchModel(targets, requests)
        awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
        assertNull(model.ui.value.telemetry)
        model.play(games.first())
        awaitHome { targets.isNotEmpty() && model.ui.value.progress.isEmpty() }
        assertEquals(8, targets.single().bitrateMbps)
        val intent = runBlocking { withTimeout(5000) { model.intents.first() } }
        checkRemoteLaunch(intent, EndpointKind.P2P, P2pLinkMode.RELAY, FramePacingMode.SMOOTH)
        assertEquals(4, requests.count { it == "host/telemetry" })
        assertTrue(requests.indexOf("host/telemetry") < requests.indexOf("stream/prepare"))
    }

    @Test fun unavailableTelemetryStillLaunchesWithTheNormalP2pLimits() {
        val targets = CopyOnWriteArrayList<ResolvedStreamSpec>()
        val requests = CopyOnWriteArrayList<String>()
        val model = launchModel(targets, requests, legacyHub = true)
        val tuning = StreamPerformanceConfig(autoBitrate = false, bitrateMbps = 80)
        model.configure(games.first(), GameProfile(tuning))
        awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
        model.play(games.first())
        awaitHome { targets.isNotEmpty() && model.ui.value.progress.isEmpty() }
        assertEquals(30, targets.single().bitrateMbps)
        assertEquals(4, requests.count { it == "host/telemetry" })
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp-port-xxhdpi")
    fun poorNetworkDialogHandlesTouchAndControllerWithoutOverwritingTheGameProfile() {
        val targets = CopyOnWriteArrayList<ResolvedStreamSpec>()
        val requests = CopyOnWriteArrayList<String>()
        val model = launchModel(targets, requests)
        val game = games.first()
        val saved = GameProfile(StreamPerformanceConfig(autoBitrate = false, bitrateMbps = 80,
            codec = StreamCodecMode.AV1, audioMode = StreamAudioMode.BOTH))
        model.configure(game, saved)
        awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
        val controller = Robolectric.buildActivity(HomeActivity::class.java)
        val activity = controller.get()
        ViewModelProvider(activity, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>) = modelClass.cast(model)!!
        })[HomeModel::class.java]
        controller.setup()
        awaitHome { model.ui.value.telemetry?.p2pLink?.lossPct == 5.0 }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val play = root.descendants().filterIsInstance<TextView>().single { it.text == "立即开玩" }
        fun dialog() = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        play.performClick()
        val warning = dialog()
        val labels = warning.window!!.decorView.descendants().filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue(labels.containsAll(listOf("当前网络过差，可能无法正常游玩", "按最低兼容设置尝试", "仍按当前设置进入", "取消")))
        assertTrue(labels.toString(), labels.any { it.contains("丢包 5%") && it.contains("720p @ 60Hz · 8 Mbps · 极致顺滑") })
        listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEUTRAL, DialogInterface.BUTTON_NEGATIVE).forEach {
            assertTrue(warning.getButton(it).isFocusable)
        }
        warning.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(targets.isEmpty())
        assertTrue(play.requestFocus())
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_A))
        val attempt = dialog()
        assertTrue(attempt.isShowing)
        attempt.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus()
        attempt.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A, 0).apply {
            source = InputDevice.SOURCE_GAMEPAD
        })
        awaitHome { targets.size == 1 && model.ui.value.progress.isEmpty() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(8, targets.single().bitrateMbps)
        assertEquals(720, targets.single().height)
        assertEquals(60, targets.single().fps)
        val prefs = PreferenceConfiguration()
        val intent = shadowOf(activity).nextStartedActivity
        assertTrue("Invalid stream target ${targets.single()}", StreamProfile.apply(intent, prefs))
        assertEquals(8_000, prefs.bitrate)
        assertEquals(PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS, prefs.framePacing)
        checkRemoteLaunch(intent, EndpointKind.P2P, P2pLinkMode.RELAY, FramePacingMode.SMOOTH)
        assertEquals(PreferenceConfiguration.FormatOption.FORCE_HEVC, prefs.videoFormat)
        assertTrue(prefs.playHostAudio)
        assertEquals(saved, model.profile(game))
        play.performClick()
        dialog().getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        awaitHome { targets.size == 2 && model.ui.value.progress.isEmpty() }
        assertEquals(14, targets.last().bitrateMbps)
        assertEquals(saved, model.profile(game))
        controller.pause().stop().destroy()
    }

    @Test fun handheldGalleryCyclesAndKeepsTheSelectedGameAcrossUpdates() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val state = library()
        fun labels() = root.descendants().filterIsInstance<TextView>().map { it.text.toString() }.toList()
        fun featured(name: String, count: Int = games.size) {
            val shelf = root.descendants().filterIsInstance<HorizontalScrollView>().single()
            val posters = shelf.descendants().filter { it.isClickable }.toList()
            assertEquals(count, posters.size)
            assertTrue(posters.all { it.isFocusable })
            assertEquals(name, posters.single { it.isSelected }.contentDescription)
            assertEquals(2, labels().count { it == name })
            assertEquals(1, labels().count { it == "立即开玩" })
        }
        activity.render(state)
        assertEquals("5G P2P", EndpointKind.P2P.shortBadge)
        assertTrue(labels().containsAll(listOf("局域网", "4.1 ms · RTX 3060 41°C", "手柄布局", "本游画质")))
        featured("Orbit")
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_R1))
        featured("Journey")
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_R1, repeat = 1))
        featured("Journey")
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_R1))
        featured("Rally")
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_L1))
        featured("Journey")
        activity.render(state.copy(profileRevision = 1, ping = null))
        featured("Journey")
        activity.render(state.copy(connected = false, games = emptyList(), progress = "同步中"))
        activity.render(state)
        featured("Journey")
        activity.render(state.copy(games = games.take(2)))
        featured("Orbit", count = 2)
        controller.pause().stop().destroy()
    }

    @Test fun posterClicksAndPadFocusUpdateHeroAndProfileTarget() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        activity.render(library())
        val shelf = root.descendants().filterIsInstance<HorizontalScrollView>().single()
        val posters = shelf.descendants().filter { it.isClickable }.toList()
        posters.first().performClick()
        assertTrue(posters.first().isSelected)
        assertTrue(root.descendants().filterIsInstance<TextView>().any { it.text == "独立虚拟屏" })
        assertTrue(posters[1].requestFocus())
        assertTrue(posters[1].isSelected)
        assertTrue(activity.press(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(posters.last().isFocused && posters.last().isSelected)
        val stick = MotionEvent.obtain(0, 0, MotionEvent.ACTION_MOVE, -1f, 0f, 0).apply {
            source = InputDevice.SOURCE_JOYSTICK
        }
        try {
            assertTrue(activity.dispatchGenericMotionEvent(stick))
            assertTrue(activity.dispatchGenericMotionEvent(stick))
            assertTrue(posters[1].isFocused && posters[1].isSelected)
        } finally {
            stick.recycle()
        }
        var activated = false
        posters[1].setOnClickListener { activated = true }
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(activated)
        assertTrue(activity.press(KeyEvent.KEYCODE_BUTTON_X))
        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        assertTrue(sheet.window!!.decorView.descendants().filterIsInstance<TextView>().any { it.text == "Orbit" })
        sheet.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun onboardingAndSingleGameHaveNoStalePosterActions() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val state = library()
        fun has(label: String) = root.descendants().filterIsInstance<TextView>().any { it.text == label }
        assertTrue(has("扫码连接游戏电脑"))
        activity.render(state)
        activity.render(state.copy(games = games.take(1)))
        activity.press(KeyEvent.KEYCODE_BUTTON_L1)
        assertTrue(has("Rally"))
        assertFalse(has("Orbit"))
        activity.render(state.copy(games = emptyList()))
        activity.press(KeyEvent.KEYCODE_BUTTON_R1)
        assertFalse(has("立即开玩"))
        assertTrue(has("刷新游戏库"))
        assertTrue(root.descendants().none { it is HorizontalScrollView })
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun landscapeHeroKeepsActionsAndShelfInView() = checkGallerySize(800, 400)

    @Test
    @Config(qualifiers = "w360dp-h740dp-port-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun portraitHeroKeepsActionsAndShelfInView() = checkGallerySize(360, 740)

    private fun checkGallerySize(width: Int, height: Int) {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val density = activity.resources.displayMetrics.density
        fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec((value * density).toInt(), View.MeasureSpec.EXACTLY)
        val library = library()
        activity.render(library.copy(games = games + (4..10).map { LibraryGame("g$it", "游戏 $it", "g$it", false, false) }))
        root.measure(exact(width), exact(height))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        val shelf = root.descendants().filterIsInstance<HorizontalScrollView>().single()
        val rect = Rect(0, 0, shelf.width, shelf.height)
        root.offsetDescendantRectToMyCoords(shelf, rect)
        assertTrue(rect.bottom <= root.height)
        assertTrue(shelf.canScrollHorizontally(1))
        val buttons = root.descendants().filterIsInstance<TextView>().filter {
            it.text in listOf("立即开玩", "手柄布局", "本游画质")
        }.toList()
        assertEquals(3, buttons.size)
        assertTrue(buttons.all { it.width > 0 && it.lineCount == 1 })
        controller.pause().stop().destroy()
    }

    @Test fun posterTintsPreferTheDominantHueAndIgnoreTransparentPixels() {
        val icon = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        assertEquals(ConnectorDesign.ACCENT_BLUE, ConnectorDesign.extractAmbientAccent(icon))
        icon.eraseColor(Color.RED)
        for (x in 0..2) for (y in 0..7) icon.setPixel(x, y, Color.CYAN)
        val accent = ConnectorDesign.extractAmbientAccent(icon)
        assertTrue(Color.red(accent) > Color.green(accent) * 2)
        assertTrue(Color.red(accent) > Color.blue(accent) * 2)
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
