package com.gameconnector

import android.os.Looper
import com.gameconnector.companion.*
import com.gameconnector.companion.NetworkMonitor.Fingerprint
import com.gameconnector.companion.NetworkMonitor.Transport
import com.gameconnector.ui.HomeModel
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun awaitHome(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    while (!condition() && System.nanoTime() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(10)
    }
    assertTrue("Home operation did not finish", condition())
}

internal class TestSessions(@Volatile private var host: HostSession?) : Sessions {
    override fun read() = host
    override fun save(s: HostSession) { host = s }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkMonitorTest {
    private val wifi = Fingerprint(1, Transport.WIFI)
    private val cell = Fingerprint(2, Transport.CELLULAR)
    private var now = 0L
    private val pending = mutableListOf<Pair<Long, Runnable>>()
    private val events = mutableListOf<Boolean>()
    private val changes = NetworkMonitor.Changes(wifi, { delay, task -> pending.add(now + delay to task) }) {
        events.add(it)
    }

    private fun advance(ms: Long) {
        now += ms
        pending.filter { it.first <= now }.forEach { it.second.run() }
        pending.removeAll { it.first <= now }
    }

    @Test fun capabilityTicksNeitherFireNorPostponeWifiAndCellularSwitches() {
        repeat(4) { changes.observe(wifi.copy()) }
        assertTrue(pending.isEmpty())
        changes.observe(cell)
        advance(1199)
        changes.observe(cell.copy())
        assertTrue(events.isEmpty())
        advance(1)
        assertEquals(listOf(false), events)
        changes.observe(wifi)
        advance(1200)
        assertEquals(listOf(false, true), events)
        changes.observe(wifi.copy(networkHandle = 3))
        advance(1200)
        changes.observe(Fingerprint(3, Transport.VPN))
        advance(1200)
        assertEquals(listOf(false, true, true, false), events)
    }

    @Test fun transientLossAndRapidFlappingOnlyDeliverTheSettledNetwork() {
        changes.observe(null)
        advance(500)
        changes.observe(wifi)
        advance(1200)
        assertTrue(events.isEmpty())
        changes.observe(cell)
        advance(900)
        changes.observe(Fingerprint(3, Transport.OTHER))
        advance(300)
        assertTrue(events.isEmpty())
        advance(900)
        assertEquals(listOf(false), events)
    }

    @Test fun stoppingCancelsPendingWorkAndResumingComparesWithLastDeliveredNetwork() {
        changes.observe(cell)
        advance(1100)
        changes.pause()
        advance(1200)
        assertTrue(events.isEmpty())
        changes.observe(cell)
        advance(1200)
        assertEquals(listOf(false), events)
        changes.pause()
        changes.observe(cell)
        advance(1200)
        assertEquals(listOf(false), events)
    }

    private fun app() = RuntimeEnvironment.getApplication().also {
        it.getSharedPreferences("gc.updates", 0).edit().putLong("checkedAt", System.currentTimeMillis()).commit()
    }

    @Test fun returnsToLanAndStopsTheTunnelThenFallsBackToCellularAgain() {
        val lan = session().activeEndpoint
        val store = TestSessions(HostSession(hostId, "Test", listOf(lan), lan, secret, "bound",
            tlsCertSha256 = token, p2p = descriptor))
        val tunnel = TestTunnel()
        val wifiUp = AtomicBoolean(false)
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.host == ip && !wifiUp.get()) throw ConnectException()
            reply(req, when (req.url.encodedPath.substringAfter("/api/v1/")) {
                "health" -> """{"status":"ok","hostId":"$hostId"}"""
                "network/endpoints" -> """{"hostId":"$hostId","endpoints":[${lan.toJson()}]}"""
                "games" -> "[]"
                "doctor" -> """{"checks":[]}"""
                else -> error("Unexpected request")
            })
        }.build(), tunnel)
        val model = HomeModel(app(), client, store)
        fun waitFor(kind: EndpointKind) = awaitHome {
            val state = model.ui.value
            state.connected && state.progress.isEmpty() && state.host?.activeEndpoint?.kind == kind
        }
        waitFor(EndpointKind.P2P)
        assertNotNull(tunnel.activeEndpoint())
        wifiUp.set(true)
        model.onNetworkChanged(onWifi = true)
        waitFor(EndpointKind.LAN)
        assertNull(tunnel.activeEndpoint())
        assertEquals(1, tunnel.stops)
        wifiUp.set(false)
        model.onNetworkChanged(onWifi = false)
        waitFor(EndpointKind.P2P)
        assertEquals(2, tunnel.starts.size)
        assertEquals(EndpointKind.P2P, store.read()?.activeEndpoint?.kind)
    }

    @Test fun reconnectsOfflineImmediatelyWithoutWaitingForTheRetryTimer() {
        val online = AtomicBoolean(false)
        val probes = AtomicInteger()
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            reply(req, when (req.url.encodedPath.substringAfter("/api/v1/")) {
                "health" -> {
                    probes.incrementAndGet()
                    if (!online.get()) throw ConnectException()
                    """{"status":"ok","hostId":"$hostId"}"""
                }
                "network/endpoints" -> """{"hostId":"$hostId","endpoints":[]}"""
                "games" -> "[]"
                "doctor" -> """{"checks":[]}"""
                else -> error("Unexpected request")
            })
        }.build())
        val model = HomeModel(app(), client, TestSessions(session()))
        awaitHome { model.ui.value.notice.isNotEmpty() && model.ui.value.progress.isEmpty() }
        kotlinx.coroutines.runBlocking { model.sampleHost() }
        awaitHome { probes.get() == 2 && model.ui.value.progress.isEmpty() }
        online.set(true)
        model.onNetworkChanged(true)
        awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
        assertEquals(3, probes.get())
    }

    @Test fun wifiChangeNeverInterruptsOrReplaysAnActiveQrClaim() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val claims = AtomicInteger()
        val store = TestSessions(null)
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            reply(req, when (req.url.encodedPath.substringAfter("/api/v1/")) {
                "health" -> """{"status":"ok","hostId":"$hostId"}"""
                "pair/claim" -> {
                    claims.incrementAndGet()
                    entered.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                    """{"deviceToken":"$secret","hostInfo":{"hostId":"$hostId","hostName":"PC",
                        "ips":["$ip"],"companionPort":19527},"apolloHost":{"ips":["$ip"],"apolloHttpPort":47989}}"""
                }
                "games" -> "[]"
                "doctor" -> """{"checks":[]}"""
                else -> error("Unexpected request")
            })
        }.build())
        val model = HomeModel(app(), client, store, ApolloPairing { _, _ -> "bound" })
        model.claim(payload(System.currentTimeMillis() + 90_000))
        try {
            awaitHome { entered.count == 0L }
            model.onNetworkChanged(true)
            model.onNetworkChanged(false)
        } finally {
            release.countDown()
        }
        awaitHome { model.ui.value.connected && model.ui.value.progress.isEmpty() }
        assertEquals("bound", store.read()?.apolloId)
        assertEquals(1, claims.get())
    }
}
