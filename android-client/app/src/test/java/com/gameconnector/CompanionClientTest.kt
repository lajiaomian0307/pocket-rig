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
