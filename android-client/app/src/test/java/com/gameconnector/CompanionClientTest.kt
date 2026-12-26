package com.gameconnector

import com.gameconnector.companion.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CompanionClientTest {
    private val server = MockWebServer().apply { start() }
    private val api = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        assertEquals(ip, request.url.host)
        assertEquals(19527, request.url.port)
        chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
    }.build())
    private val qr = QrPairParser.parse(payload(System.currentTimeMillis() + 100_000))
    private fun respond(body: String, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    private fun health() = respond("""{"status":"ok","hostId":"$hostId"}""")
    private fun claim() = api.claim(qr, "phone", "客厅手机", "GT8")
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
    @Test fun mismatchedHostNeverReceivesPairToken() {
        respond("""{"status":"ok","hostId":"different"}""")
        assertThrows(HubFailure::class.java) { claim() }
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
}
