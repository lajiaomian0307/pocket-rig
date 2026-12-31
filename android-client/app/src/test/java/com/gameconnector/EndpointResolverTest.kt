package com.gameconnector

import com.gameconnector.companion.*
import com.gameconnector.display.DeviceCapabilities
import com.gameconnector.display.StreamPerformanceConfig
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class EndpointResolverTest {
    private val lan = session().activeEndpoint
    private val vpn = HostEndpoint("100.64.1.4", 19527, 47989, "http", EndpointKind.VPN)
    private val remote = HostEndpoint("home.example.com", 443, 48100, "https", EndpointKind.REMOTE)
    private val custom = remote.copy(address = "custom.example.com")

    @Test fun nativeIpv6HasAFastDeadlineBetweenLanAndVpn() {
        val direct = HostEndpoint("240e::1", 19528, 47989, "https", EndpointKind.IPV6)
        val host = HostSession(hostId, "PC", listOf(remote, vpn, direct, lan), lan, secret, tlsCertSha256 = token)
        val visits = CopyOnWriteArrayList<Pair<EndpointKind, Long>>()
        val resolver = EndpointResolver { endpoint, timeout ->
            visits.add(endpoint.kind to timeout)
            if (endpoint == vpn) hostId else "wrong"
        }
        assertEquals(vpn, resolver.resolve(host))
        assertEquals(listOf(EndpointKind.LAN to 2000L, EndpointKind.IPV6 to 1800L, EndpointKind.VPN to 4500L), visits)
        assertEquals("原生 IPv6 [240e::1]:19528 超时", ProbeFailure(direct, "超时").summary())
    }

    @Test fun syncFiltersNativeRoutesWithoutLosingLegacyEntriesAndBypassesTheTunnel() {
        val direct = HostEndpoint("240e::1", 19528, 47989, "https", EndpointKind.IPV6)
        val tunnel = TestTunnel()
        val visits = CopyOnWriteArrayList<String>()
        var reachable = lan
        var extra = ""","ipv6Endpoints":[null,{},${remote.toJson()},${direct.toJson()},${direct.toJson()}]"""
        val client = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith("/health")) {
                assertNull(request.header("Authorization"))
                visits.add(request.url.host)
                val id = if (request.url.host == reachable.address) hostId else "wrong"
                reply(request, """{"status":"ok","hostId":"$id"}""")
            } else {
                assertEquals("Bearer $secret", request.header("Authorization"))
                assertEquals(reachable.address, request.url.host)
                reply(request, """{"hostId":"$hostId","endpoints":[${lan.toJson()},${vpn.toJson()}]$extra}""")
            }
        }.build(), tunnel)
        assertEquals(listOf(lan, vpn), client.connect(session()).knownEndpoints)
        val pinned = HostSession(hostId, "PC", listOf(lan), lan, secret, tlsCertSha256 = token, p2p = descriptor)
        val synced = client.connect(pinned)
        assertEquals(listOf(lan, vpn, direct), synced.knownEndpoints)
        reachable = HostEndpoint.p2p()
        visits.clear()
        val onTunnel = client.connect(synced, "phone", forceP2pRestart = true)
        assertEquals(listOf(lan.address, direct.address, vpn.address, reachable.address), visits)
        assertEquals(listOf(true), tunnel.restarts)
        assertNotNull(tunnel.activeEndpoint())
        reachable = direct
        visits.clear()
        extra = ""
        val native = client.connect(onTunnel, "phone")
        assertEquals(direct, native.activeEndpoint)
        assertEquals(listOf(lan.address, direct.address), visits)
        assertNull(tunnel.activeEndpoint())
        assertEquals(1, tunnel.starts.size)
        reachable = lan
        assertTrue(direct in client.connect(native).knownEndpoints)
        extra = ""","ipv6Endpoints":[]"""
        assertFalse(direct in client.connect(native).knownEndpoints)
    }

    @Test fun activeWinsAndUsesItsOwnTimeout() {
        val host = HostSession(hostId, "PC", listOf(lan, remote), remote, secret)
        val visits = mutableListOf<Pair<HostEndpoint, Long>>()
        val resolver = EndpointResolver { endpoint, timeout -> visits.add(endpoint to timeout); hostId }
        assertEquals(remote, resolver.resolve(host))
        assertEquals(listOf(remote to 5000L), visits)
    }

    @Test fun probesLanThenVpnThenRemoteAndRejectsWrongHost() {
        val host = HostSession(hostId, "PC", listOf(remote, vpn, lan), lan, secret)
        val visits = mutableListOf<Pair<HostEndpoint, Long>>()
        val resolver = EndpointResolver { endpoint, timeout ->
            visits.add(endpoint to timeout)
            when (endpoint) {
                vpn -> "wrong-host"
                remote -> hostId
                else -> throw IOException()
            }
        }
        assertEquals(remote, resolver.resolve(host))
        assertEquals(listOf(lan to 2000L, vpn to 4500L, remote to 5000L), visits)
        assertThrows(IOException::class.java) { EndpointResolver { _, _ -> "wrong" }.resolve(host) }
    }

    @Test fun failoverChecksHealthBeforeSyncKeepsCustomAndHonorsTheAdvertisedHttpsPort() {
        val host = HostSession(hostId, "PC", listOf(lan, remote), lan, secret, "uuid", custom)
        val requests = CopyOnWriteArrayList<Request>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            when (request.url.encodedPath) {
                "/api/v1/health" -> reply(request, """{"status":"ok","hostId":"${if (request.url.host == remote.address) hostId else "different"}"}""")
                "/api/v1/network/endpoints" -> reply(request, """{"hostId":"$hostId","hostName":"PC","endpoints":[${vpn.toJson()}]}""")
                else -> throw AssertionError(request.url.encodedPath)
            }
        }.build()
        val updated = CompanionClient(transport).connect(host)
        assertEquals(ip, requests.first().url.host)
        assertTrue(requests.filter { it.url.encodedPath.endsWith("/health") }.all { it.header("Authorization") == null })
        val sync = requests.single { it.header("Authorization") != null }
        assertEquals("https", sync.url.scheme)
        assertEquals(remote.address, sync.url.host)
        assertEquals("Bearer $secret", sync.header("Authorization"))
        assertEquals(remote.address, updated.ip)
        assertEquals(remote.companionPort, updated.port)
        assertEquals(remote.apolloPort, updated.apolloPort)
        assertTrue(vpn in updated.endpoints)
        assertEquals(custom, updated.customEndpoint)
        assertEquals("uuid", updated.apolloId)
    }

    @Test fun unhealthyAndRedirectingHostsReceiveNoBearer() {
        val host = HostSession(hostId, "PC", listOf(lan, remote), lan, secret)
        val requests = mutableListOf<Request>()
        val api = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            if (request.url.host == ip) reply(request, """{"status":"starting","hostId":"$hostId"}""")
            else reply(request, "", 302)
        }.build())
        assertThrows(IOException::class.java) { api.connect(host) }
        assertEquals(listOf(ip, remote.address), requests.map { it.url.host })
        assertTrue(requests.all { it.header("Authorization") == null && it.url.encodedPath.endsWith("/health") })
    }

    @Test fun claimsRemoteV10QrWithNoLegacyIps() {
        val expiry = System.currentTimeMillis() + 110_000
        val endpoints = "[${remote.toJson()}]"
        val qr = QrPairParser.parse(payload(expiry).replace("\"$ip\"", "").dropLast(1) +
            ",\"endpoints\":$endpoints}")
        val paths = mutableListOf<String>()
        val api = CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            paths.add(req.url.encodedPath)
            assertEquals(remote.address, req.url.host)
            assertEquals(remote.companionPort, req.url.port)
            assertTrue(req.url.isHttps)
            assertNull(req.header("Authorization"))
            if (req.url.encodedPath.endsWith("/health")) reply(req, """{"status":"ok","hostId":"$hostId"}""")
            else reply(req, """{"deviceToken":"$secret","hostInfo":{"hostId":"$hostId","hostName":"PC",
                    "ips":[],"endpoints":$endpoints,"companionPort":19527},
                    "apolloHost":{"ips":[],"endpoints":$endpoints,"apolloHttpPort":47989}}""")
        }.build())
        assertEquals(remote, api.claim(qr, "device", "Phone", "Model").activeEndpoint)
        assertEquals(listOf("/api/v1/health", "/api/v1/pair/claim"), paths)
    }

    @Test fun wanAutoBitrateIsCappedWithoutChangingManualBitrate() {
        val device = DeviceCapabilities(3200, 1440, listOf(60, 144))
        val auto = StreamPerformanceConfig()
        assertTrue(auto.resolve(device, EndpointKind.LAN).bitrateMbps > 35)
        assertEquals(12, auto.resolve(device, EndpointKind.VPN).bitrateMbps)
        assertEquals(12, auto.resolve(device, EndpointKind.REMOTE).bitrateMbps)
        val scaled = DeviceCapabilities(1280, 720, listOf(60))
        assertEquals(12, auto.resolve(scaled, EndpointKind.REMOTE).bitrateMbps)
        assertEquals(100, auto.copy(autoBitrate = false).resolve(device, EndpointKind.REMOTE).bitrateMbps)
    }
}

internal fun reply(request: Request, body: String, code: Int = 200): Response =
    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("mock")
        .header("Location", "https://redirect.example.com/").body(body.toResponseBody()).build()
