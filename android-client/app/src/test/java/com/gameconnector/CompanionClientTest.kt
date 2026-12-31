package com.gameconnector

import com.gameconnector.companion.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException

internal class TestTunnel(private val local: HostEndpoint = HostEndpoint.p2p()) : P2pTunnel {
    val starts = mutableListOf<Pair<P2pDescriptor, String>>()
    var stops = 0
    private var active: HostEndpoint? = null
    val restarts = mutableListOf<Boolean>()
    override fun ensureStarted(descriptor: P2pDescriptor, deviceId: String, forceRestart: Boolean,
                               verifyReady: (HostEndpoint) -> Boolean): HostEndpoint? {
        restarts.add(forceRestart)
        starts.add(descriptor to deviceId)
        active = local.takeIf(verifyReady)
        return active
    }
    override fun activeEndpoint() = active
    override fun stop() {
        stops++
        active = null
    }
    override fun isBinaryAvailable() = true
}

class CompanionClientTest {
    private val server = MockWebServer().apply { start() }
    private var probeOnServer = 0
    private val api = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        assertEquals(ip, request.url.host)
        assertEquals(19527, request.url.port)
        if (request.url.encodedPath == "/api/v1/health" && probeOnServer == 0) {
            assertNull(request.header("Authorization"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"status":"ok","hostId":"$hostId"}""".toResponseBody()).build()
        } else {
            if (request.url.encodedPath == "/api/v1/health") probeOnServer--
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }
    }.build())
    private val qr = QrPairParser.parse(payload(System.currentTimeMillis() + 100_000))
    private fun respond(body: String, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    private fun health() {
        probeOnServer++
        respond("""{"status":"ok","hostId":"$hostId"}""")
    }
    private fun claim() = api.claim(qr, "phone", "客厅手机", "GT8")

    @Test fun hubDecidesExpiryInsideSkewWindowAndVeryOldCodesNeverLeaveThePhone() {
        val now = System.currentTimeMillis()
        health()
        respond(secret, 401)
        val skewed = QrPairParser.parse(payload(now - 180_000), now - 190_000)
        val failure = assertThrows(HubFailure::class.java) { api.claim(skewed, "phone", "Phone", "GT8") }
        assertEquals(401, failure.code)
        assertTrue(failure.message!!.contains("已使用"))
        assertEquals(2, server.requestCount)
        val old = QrPairParser.parse(payload(now - 360_000), now - 370_000)
        assertEquals(401, assertThrows(HubFailure::class.java) { api.claim(old, "phone", "Phone", "GT8") }.code)
        assertEquals(2, server.requestCount)
    }

    @Test fun fastLanAddressWinsWhileFirstProbeIsStillBlocked() {
        val slow = session().activeEndpoint
        val fast = slow.copy(address = "192.168.1.5")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.host == ip) {
                assertNull(req.header("Authorization"))
                entered.countDown()
                if (!release.await(4, TimeUnit.SECONDS)) timedOut.set(true)
                throw SocketTimeoutException()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            if (req.url.encodedPath.endsWith("/health")) reply(req, """{"status":"ok","hostId":"$hostId"}""")
            else reply(req, """{"hostId":"$hostId","endpoints":[]}""")
        }.build())
        try {
            val host = HostSession(hostId, "PC", listOf(slow, fast), slow, secret)
            assertEquals(fast, client.connect(host).activeEndpoint)
            assertFalse("resolver waited for dead interface", timedOut.get())
        } finally {
            release.countDown()
        }
    }

    @Test fun failedClaimReportsOnlyEndpointLabelsAndSafeReasons() {
        val detail = "$token $secret ${descriptor.networkSecret}"
        val lan = session().activeEndpoint
        val vpn = HostEndpoint("100.64.1.1", 19527, 47989, "http", EndpointKind.VPN)
        val dns = HostEndpoint("missing.example", 443, 47989, "https", EndpointKind.REMOTE)
        val tls = dns.copy(address = "untrusted.example")
        val wrong = lan.copy(address = "192.168.1.5")
        val qr = PairQr(hostId, "PC", listOf(ip), 19527, 47989, token, this.qr.expiresAt,
            listOf(lan, vpn, dns, tls, wrong), "cc".repeat(32), descriptor)
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("/api/v1/health", req.url.encodedPath)
            assertNull(req.header("Authorization"))
            when (req.url.host) {
                ip -> throw SocketTimeoutException(detail)
                vpn.address -> throw ConnectException(detail)
                dns.address -> throw UnknownHostException(detail)
                tls.address -> throw SSLHandshakeException(detail)
                else -> reply(req, """{"status":"ok","hostId":"$secret"}""")
            }
        }.build(), TestTunnel())
        val error = assertThrows(HubFailure::class.java) { client.claim(qr, "id", "Phone", "GT8") }
        assertEquals(0, error.code)
        val message = requireNotNull(error.message)
        for (part in listOf("局域网 $ip:19527 超时", "VPN 100.64.1.1:19527 连接被拒绝",
            "missing.example:443 无法解析地址", "untrusted.example:443 TLS 证书不匹配",
            "192.168.1.5:19527 主机不匹配", "内置 P2P 未连通", "防火墙")) {
            assertTrue(part, message.contains(part))
        }
        assertFalse(detail.split(" ").any(message::contains))
    }

    @Test fun interruptedClaimPostIsDiagnosedAndNeverReplayed() {
        val paths = mutableListOf<String>()
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths.add(request.url.encodedPath)
            if (request.url.encodedPath.endsWith("/health")) {
                reply(request, """{"status":"ok","hostId":"$hostId"}""")
            } else throw SocketTimeoutException("$token ${descriptor.networkSecret}")
        }.build())
        val error = assertThrows(HubFailure::class.java) { client.claim(qr, "id", "Phone", "GT8") }
        assertEquals(0, error.code)
        assertEquals("提交配对码失败（局域网 $ip:19527 超时）。请检查网络，在电脑上刷新配对码后重试。", error.message)
        assertEquals(listOf("/api/v1/health", "/api/v1/pair/claim"), paths)
    }

    @Test fun verificationLifetimeStartsAtHealthAndFailuresImmediatelyRequireReverification() {
        var now = 0L
        var probes = 0
        var status = 200
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            when (request.url.encodedPath) {
                "/api/v1/health" -> {
                    probes++
                    assertNull(request.header("Authorization"))
                    reply(request, """{"status":"ok","hostId":"$hostId"}""")
                }
                "/api/v1/pair/claim" -> reply(request, """{"deviceToken":"$secret",
                    "hostInfo":{"hostId":"$hostId","hostName":"PC","ips":["$ip"],"companionPort":19527},
                    "apolloHost":{"ips":["$ip"],"apolloHttpPort":47989}}""")
                "/api/v1/network/endpoints" -> reply(request, """{"hostId":"$hostId","endpoints":[]}""")
                "/api/v1/games" -> {
                    assertEquals("Bearer $secret", request.header("Authorization"))
                    if (status == 0) throw IOException()
                    reply(request, "[]", status)
                }
                else -> error("Unexpected path")
            }
        }.build()
        val client = CompanionClient(http, null, null, nanoTime = { now })
        val paired = client.claim(qr, "id", "Phone", "GT8")
        client.games(paired)
        now = TimeUnit.SECONDS.toNanos(20) - 1
        client.games(paired)
        assertEquals(1, probes)
        now++
        client.games(paired)
        assertEquals(2, probes)
        val connected = client.connect(paired)
        client.games(connected)
        assertEquals(3, probes)
        for (code in listOf(0, 401, 403, 500)) {
            val before = probes
            status = code
            assertThrows(IOException::class.java) { client.games(connected) }
            status = 200
            client.games(connected)
            assertEquals(before + 1, probes)
        }
    }

    @Test fun cachedIdentityNeverTransfersToAnotherHostOriginOrPin() {
        var probes = 0
        var authorized = 0
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.header("Authorization") == null) {
                probes++
                reply(request, """{"status":"ok","hostId":"$hostId"}""")
            } else {
                authorized++
                reply(request, "[]")
            }
        }.build())
        val lan = session().activeEndpoint
        client.games(session())
        client.games(session().bound("apollo"))
        assertEquals(1, probes)
        val other = lan.copy(companionPort = 19528)
        client.games(HostSession(hostId, "PC", listOf(other), other, secret))
        client.games(HostSession(hostId, "PC", listOf(lan), lan, secret, tlsCertSha256 = "ab".repeat(32)))
        assertEquals(3, probes)
        assertThrows(IOException::class.java) {
            client.games(HostSession("another", "PC", listOf(lan), lan, secret, tlsCertSha256 = "ab".repeat(32)))
        }
        assertEquals(4, probes)
        assertEquals(4, authorized)
    }

    @Test fun failsOverInPriorityOrderAndResyncsRotatedRoomOnReturningToLan() {
        val lan = session().activeEndpoint
        val vpn = HostEndpoint("100.64.0.1", 19527, 47989, "http", EndpointKind.VPN)
        val remote = HostEndpoint("home.example", 443, 47989, "https", EndpointKind.REMOTE)
        val local = HostEndpoint.p2p()
        val initial = HostSession(hostId, "PC", listOf(remote, vpn, lan), remote, secret,
            tlsCertSha256 = "33".repeat(32), p2p = descriptor)
        val tunnel = TestTunnel()
        val visits = mutableListOf<String>()
        val rotated = descriptor.copy(networkSecret = "ef".repeat(32))
        var reachable = remote
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath.endsWith("/health")) {
                visits.add(req.url.host)
                assertNull(req.header("Authorization"))
                val id = if (req.url.host == reachable.address) hostId else "wrong"
                reply(req, """{"status":"ok","hostId":"$id"}""")
            } else {
                assertEquals(reachable.address, req.url.host)
                assertEquals("/api/v1/network/endpoints", req.url.encodedPath)
                assertEquals("Bearer $secret", req.header("Authorization"))
                val room = if (reachable == lan) rotated else descriptor
                reply(req, """{"hostId":"$hostId","endpoints":[],"p2p":${room.toJson()}}""")
            }
        }.build(), tunnel)
        val onRemote = client.connect(initial, "phone")
        assertEquals(remote, onRemote.activeEndpoint)
        assertEquals(listOf(ip, vpn.address, local.address, remote.address), visits)
        visits.clear()
        reachable = local
        val onP2p = client.connect(onRemote, "phone")
        assertEquals(local, onP2p.activeEndpoint)
        assertEquals(listOf(ip, vpn.address, local.address), visits)
        assertEquals(descriptor to "phone", tunnel.starts.last())
        assertEquals(0, tunnel.stops)
        visits.clear()
        reachable = lan
        val home = client.connect(onP2p, "phone")
        assertEquals(listOf(ip), visits)
        assertEquals(lan, home.activeEndpoint)
        assertEquals(rotated, home.p2p)
        assertEquals(1, tunnel.stops)
        visits.clear()
        reachable = vpn
        assertEquals(vpn, client.connect(home, "phone").activeEndpoint)
        assertEquals(listOf(ip, vpn.address), visits)
        assertEquals(2, tunnel.stops)
        reachable = local
        assertEquals(local, client.reensureP2p(home, "phone"))
        assertEquals(rotated to "phone", tunnel.starts.last())
    }

    @Test fun claimUsesP2pBeforeRemoteAndAcceptsOnlyTheMatchingAdvertisedPin() {
        val pin = "bb".repeat(32)
        val remote = HostEndpoint("public.example", 443, 47989, "https", EndpointKind.REMOTE)
        val qr = PairQr(hostId, "PC", listOf(ip), 19527, 47989, token, System.currentTimeMillis() + 100_000,
            listOf(remote, session().activeEndpoint), pin, descriptor)
        val tunnel = TestTunnel()
        val visits = mutableListOf<String>()
        val updated = descriptor.copy(networkName = "pr-" + "01".repeat(12))
        var responsePin = pin
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            visits.add(req.url.host)
            if (req.url.host == ip) throw IOException()
            assertTrue(req.url.isHttps)
            assertEquals("127.0.0.1", req.url.host)
            assertNull(req.header("Authorization"))
            if (req.url.encodedPath.endsWith("/health")) {
                reply(req, """{"status":"ok","hostId":"$hostId"}""")
            } else {
                assertEquals("/api/v1/pair/claim", req.url.encodedPath)
                reply(req, """{"deviceToken":"$secret","hostInfo":{"hostId":"$hostId","hostName":"PC",
                    "ips":[],"endpoints":[],"companionPort":19527,"tlsCertSha256":"$responsePin","p2p":${updated.toJson()}},
                    "apolloHost":{"ips":[],"endpoints":[],"apolloHttpPort":47989}}""")
            }
        }.build(), tunnel)
        val paired = client.claim(qr, "phone", "Phone", "Model")
        assertEquals(listOf(ip, "127.0.0.1", "127.0.0.1"), visits)
        assertEquals(HostEndpoint.p2p(), paired.activeEndpoint)
        assertEquals(updated, paired.p2p)
        assertTrue(paired.knownEndpoints.none { it.kind == EndpointKind.P2P })
        responsePin = "aa".repeat(32)
        assertThrows(IllegalArgumentException::class.java) { client.claim(qr, "phone", "Phone", "Model") }
        assertNull(tunnel.activeEndpoint())
        assertEquals(1, tunnel.stops)
    }

    @Test fun legacySessionLearnsP2pAndPinFromAuthorizedSyncOnly() {
        val pin = "cc".repeat(32)
        respond("""{"hostId":"$hostId","endpoints":[],"tlsCertSha256":"$pin","p2p":${descriptor.toJson()}}""")
        val updated = api.connect(session())
        assertEquals(pin, updated.tlsCertSha256)
        assertEquals(descriptor, updated.p2p)
        assertEquals("Bearer $secret", server.takeRequest().getHeader("Authorization"))
        respond("""{"hostId":"other","endpoints":[],"tlsCertSha256":"$pin","p2p":${descriptor.toJson()}}""")
        assertNull(api.connect(session()).p2p)
    }
    @Test fun probesThreeAuthenticatedSamplesAndDecodesOptionalGpu() {
        repeat(3) { respond("""{"ok":true,"serverTimeMs":77}""") }
        val result = api.ping(session())
        assertTrue(result.medianMs > 0)
        assertTrue(result.jitterMs >= 0)
        repeat(3) {
            val request = server.takeRequest()
            assertEquals("/api/v1/network/ping", request.path)
            assertEquals("Bearer " + session().deviceToken, request.getHeader("Authorization"))
        }
        respond("""{"gpu":{"name":"RTX 3060","tempC":48}}""")
        assertEquals(HostTelemetry("RTX 3060", 48), api.hostTelemetry(session()))
        assertEquals("/api/v1/host/telemetry", server.takeRequest().path)
        respond("""{"gpu":null}""")
        assertEquals(HostTelemetry(null, null), api.hostTelemetry(session()))
    }

    @Test fun parsesOptionalLinkMetricsAndIpv6WithoutRequiringGpuTelemetry() {
        respond("""{"p2pLink":{"mode":"direct","latencyMs":38.9,"lossPct":0,"tunnelProto":"udp6,tcp"}}""")
        assertEquals(P2pLinkQuality(P2pLinkMode.DIRECT, 38.9, 0.0, "udp6,tcp", true),
            api.hostTelemetry(session()).p2pLink)
        respond("""{"gpu":{"name":"GPU"},"p2pLink":{"mode":"relay","latencyMs":60000,"lossPct":100,"tunnelProto":"wss","ipv6":true}}""")
        assertEquals(HostTelemetry("GPU", null, P2pLinkQuality(P2pLinkMode.RELAY, 60000.0, 100.0, "wss", true)),
            api.hostTelemetry(session()))
        respond("""{"p2pLink":{"mode":"direct","latencyMs":0,"ipv6":false}}""")
        assertEquals(P2pLinkQuality(P2pLinkMode.DIRECT, 0.0), api.hostTelemetry(session()).p2pLink)
        for (value in listOf("null", "42", "[]", "false")) {
            respond("""{"p2pLink":$value}""")
            assertNull(api.hostTelemetry(session()).p2pLink)
        }
    }

    @Test fun rejectsOutOfRangeAndMalformedLinkFieldsIndependently() {
        for (fields in listOf(
            """"latencyMs":-1,"lossPct":-0.01,"tunnelProto":"udp6\n","ipv6":"true"""",
            """"latencyMs":60000.1,"lossPct":101,"tunnelProto":"UPPER"""",
            """"latencyMs":1e999,"lossPct":1e999,"tunnelProto":"1234567890123456789012345"""",
            """"latencyMs":"10","lossPct":true,"tunnelProto":6,"ipv6":1""",
            """"latencyMs":[],"lossPct":{},"tunnelProto":null""",
        )) {
            respond("""{"p2pLink":{"mode":"unknown",$fields}}""")
            assertEquals(P2pLinkQuality(), api.hostTelemetry(session()).p2pLink)
        }
        respond("""{"p2pLink":{"mode":[],"latencyMs":2,"lossPct":null,"tunnelProto":"tcp6","ipv6":false}}""")
        assertEquals(P2pLinkQuality(latencyMs = 2.0, tunnelProto = "tcp6", ipv6 = true), api.hostTelemetry(session()).p2pLink)
    }

    @Test fun rejectsAnInvalidPingResponse() {
        respond("""{"ok":false,"serverTimeMs":77}""")
        assertThrows(IllegalArgumentException::class.java) { api.ping(session()) }
        assertEquals(1, server.requestCount)
    }

    @Test fun preparesAuthenticatedTargetAndParsesOptionalClientRect() {
        respond("""{"ok":true,"applied":true}""")
        assertTrue(api.prepareStream(session(), "game_a", 2560, 1440, 144))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/stream/prepare", req.path)
        assertEquals("Bearer $secret", req.getHeader("Authorization"))
        assertEquals("""{"gameId":"game_a","width":2560,"height":1440,"fps":144}""", req.body.readUtf8())
        fun status(right: Double) = """{"gameId":"game_a","stage":"ready","running":true,"windowReady":true,
            "windowRect":{"left":0.1,"top":0.2,"right":$right,"bottom":0.8,"clientWidth":1280,
            "clientHeight":720,"monitorWidth":1920,"monitorHeight":1080,"fullscreen":false}}"""
        respond(status(0.9))
        assertEquals(1280, api.gameStatus(session(), "game_a").windowRect!!.clientWidth)
        respond(status(0.05))
        assertNull(api.gameStatus(session(), "game_a").windowRect)
    }

    @Test fun readsLiveTopologyAndRepairsWithDeviceBearer() {
        respond("""{"topology":"cloned"}""")
        assertTrue(api.displayTopology(session()).contains("双屏镜像"))
        assertEquals("/api/v1/display/topology", server.takeRequest().path)
        respond("""{"ok":true}""")
        assertTrue(api.ensureIsolated(session(), "game_a"))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/display/ensure-isolated", req.path)
        assertEquals("Bearer $secret", req.getHeader("Authorization"))
        assertEquals("""{"gameId":"game_a"}""", req.body.readUtf8())
        respond("""{"topology":"extended","virtualDisplayWidth":2560,"virtualDisplayHeight":1440,"virtualDisplayHz":144}""")
        assertTrue(api.displayTopology(session()).contains("2560×1440 @ 144Hz"))
    }

    @After fun close() = server.shutdown()

    @Test fun claimChecksIdentityAndPinUsesOnlyDeviceBearer() {
        health()
        respond("""{"deviceToken":"$secret","hostInfo":{"hostId":"$hostId","hostName":"PC","ips":["$ip"],"companionPort":19527},"apolloHost":{"ips":["$ip"],"apolloHttpPort":47989}}""")
        respond("""{"apolloPaired":true}""")
        val host = claim()
        api.submitPin(host, "0032", "GT8")
        assertEquals("/api/v1/health", server.takeRequest().path)
        val body = server.takeRequest()
        assertNull(body.getHeader("Authorization"))
        assertEquals("/api/v1/pair/claim", body.path)
        assertTrue(body.body.readUtf8().contains(token))
        val pin = server.takeRequest()
        assertEquals("Bearer $secret", pin.getHeader("Authorization"))
        assertEquals("/api/v1/pair/apollo-pin", pin.path)
        assertTrue(pin.body.readUtf8().contains("\"0032\""))
    }
    @Test fun learnsWaveOneFingerprintOnClaimOrAuthenticatedEndpointSync() {
        val fingerprint = "01".repeat(32)
        val route = session().activeEndpoint.toJson()
        health()
        respond("""{"deviceToken":"$secret","hostInfo":{"hostId":"$hostId","hostName":"PC","ips":["$ip"],
            "companionPort":19527,"tlsCertSha256":"$fingerprint"},"apolloHost":{"ips":["$ip"],"apolloHttpPort":47989}}""")
        assertEquals(fingerprint, claim().tlsCertSha256)
        respond("""{"hostId":"$hostId","endpoints":[$route],"tlsCertSha256":"$fingerprint"}""")
        val synced = api.connect(session())
        assertEquals(fingerprint, synced.tlsCertSha256)
        respond("""{"hostId":"$hostId","endpoints":[$route],"tlsCertSha256":"${"ff".repeat(32)}"}""")
        assertEquals(fingerprint, api.connect(synced).tlsCertSha256)
    }

    @Test fun mismatchedHostNeverReceivesPairToken() {
        probeOnServer++
        respond("""{"status":"ok","hostId":"different"}""")
        assertThrows(HubFailure::class.java) { claim() }
        assertEquals(1, server.requestCount)
    }
    @Test fun authenticatedRequestStopsWhenTheAddressNowBelongsToAnotherHub() {
        probeOnServer++
        respond("""{"status":"ok","hostId":"different"}""")
        assertThrows(java.io.IOException::class.java) { api.games(session()) }
        assertEquals("/api/v1/health", server.takeRequest().also { assertNull(it.getHeader("Authorization")) }.path)
        assertEquals(1, server.requestCount)
    }
    @Test fun parsesLibraryAndNeverFollowsIconUrl() {
        respond("""[{"id":"game_1","name":"龙","apolloAppName":"Longshot","useVirtualDisplay":true,"iconUrl":"https://example.org/"}]""")
        val game = api.games(session()).single()
        assertEquals("Longshot", game.apolloAppName)
        assertTrue(game.virtualDisplay)
        server.enqueue(MockResponse().setBody("png").setHeader("Content-Type","image/png"))
        assertEquals("png", api.icon(session(), game.id).decodeToString())
        respond("""{"checks":[{"id":"gpu_nvenc","status":"ok","summary":"RTX 3060"}]}""")
        assertEquals("RTX 3060", api.doctor(session()).single().summary)
        respond("""{"updatedAt":1}""")
        assertEquals(1, api.layout(session(), game.id)["updatedAt"].asInt)
        respond("[]")
        assertEquals(3, api.presets(session()).size)
        listOf("games","games/game_1/icon","doctor","layouts/game_1","presets/devices").forEach {
            val req = server.takeRequest()
            assertEquals("/api/v1/$it", req.path)
            assertEquals("Bearer $secret", req.getHeader("Authorization"))
        }
        assertThrows(IllegalArgumentException::class.java) { api.layout(session(), "../status") }
    }
    @Test fun authFailureAndRedirectAreSanitized() {
        respond(secret, 401)
        val error = assertThrows(HubFailure::class.java) { api.games(session()) }
        assertEquals(401, error.code)
        assertFalse(error.message.orEmpty().contains(secret))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/leak"))
        assertEquals(302, assertThrows(HubFailure::class.java) { api.games(session()) }.code)
        assertEquals(2, server.requestCount)
        respond(secret, 502)
        assertEquals(502, assertThrows(HubFailure::class.java) { api.submitPin(session(),"0243","A") }.code)
    }

    @Test fun stopsStreamAndPollsGameWindowStatusWithBearerAndStrictValidation() {
        respond("""{"stopped":true}""")
        assertTrue(api.stopStream(session()))
        val stopReq = server.takeRequest()
        assertEquals("POST", stopReq.method)
        assertEquals("/api/v1/stream/stop", stopReq.path)
        assertEquals("Bearer $secret", stopReq.getHeader("Authorization"))

        respond("""{"gameId":"game_longshot_01","running":true,"windowReady":true,"stage":"ready","checkedAt":1798270000000}""")
        val status = api.gameStatus(session(), "game_longshot_01")
        assertEquals("game_longshot_01", status.gameId)
        assertTrue(status.running)
        assertTrue(status.windowReady)
        assertEquals("ready", status.stage)
        assertEquals(1798270000000L, status.checkedAt)
        val statusReq = server.takeRequest()
        assertEquals("GET", statusReq.method)
        assertEquals("/api/v1/games/game_longshot_01/status", statusReq.path)
        assertEquals("Bearer $secret", statusReq.getHeader("Authorization"))

        respond("""{"stopped":true,"gameClosed":true}""")
        assertTrue(api.stopStream(session(), "game_longshot_01"))
        assertEquals("""{"gameId":"game_longshot_01"}""", server.takeRequest().body.readUtf8())
        assertThrows(IllegalArgumentException::class.java) { api.stopStream(session(), "../evil") }
        respond("""{"gameId":"game_longshot_01","stage":"idle","probeFailed":true,"running":false,"windowReady":false}""")
        assertThrows(IllegalArgumentException::class.java) { api.gameStatus(session(), "game_longshot_01") }
        assertThrows(IllegalArgumentException::class.java) { api.gameStatus(session(), "../evil") }
        respond("""{"error":"apollo_unreachable"}""", 502)
        assertEquals(502, assertThrows(HubFailure::class.java) { api.stopStream(session()) }.code)
    }

    @Test fun parsesV7OcclusionDiagnosticsAndCallsFocusGameWithBearer() {
        respond(
            """{"gameId":"game_longshot_01","running":true,"windowReady":true,"stage":"ready","checkedAt":1798270500000,
               "foregroundMatch":false,"occluded":true,"virtualDisplayActive":true,
               "windowRect":{"left":0.05,"top":0.05,"right":0.95,"bottom":0.95,"clientWidth":1728,"clientHeight":1080,"monitorWidth":2560,"monitorHeight":1600,"fullscreen":false}}"""
        )
        val occludedStatus = api.gameStatus(session(), "game_longshot_01")
        assertEquals(false, occludedStatus.foregroundMatch)
        assertEquals(true, occludedStatus.occluded)
        assertEquals(true, occludedStatus.virtualDisplayActive)
        assertEquals(1728, occludedStatus.windowRect?.clientWidth)
        val statusReq = server.takeRequest()
        assertEquals("/api/v1/games/game_longshot_01/status", statusReq.path)

        respond("""{"focused":true,"movedToVirtualDisplay":true,"foregroundMatch":true,"occluded":false,"virtualDisplayActive":true}""")
        assertTrue(api.focusGame(session(), "game_longshot_01"))
        val focusReq = server.takeRequest()
        assertEquals("POST", focusReq.method)
        assertEquals("/api/v1/games/game_longshot_01/focus", focusReq.path)
        assertEquals("Bearer $secret", focusReq.getHeader("Authorization"))
        assertEquals("{}", focusReq.body.readUtf8())
        assertThrows(IllegalArgumentException::class.java) { api.focusGame(session(), "../evil") }
    }
}
