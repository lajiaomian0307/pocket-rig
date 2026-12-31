package com.gameconnector

import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.HostSession
import com.gameconnector.companion.QrPairParser
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class CompanionTlsTest {
    // Test-only identity. Its certificate names hub-test.example, while the LAN Hub may be reached via DDNS.
    private val keys = KeyStore.getInstance("PKCS12").apply {
        checkNotNull(CompanionTlsTest::class.java.getResourceAsStream("/pocketrig-test-tls.p12")).use {
            load(it, "pocketrig-test".toCharArray())
        }
    }
    private val pin = keys.getCertificate("hub-test").encoded.toByteString().sha256().hex()
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val transport = OkHttpClient.Builder().dns(object : Dns {
        override fun lookup(hostname: String) = listOf(loopback)
    }).build()

    private fun server(): MockWebServer {
        val keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keys, "pocketrig-test".toCharArray())
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(keyManager.keyManagers, null, null) }
        return MockWebServer().apply {
            useHttps(ssl.socketFactory, false)
            start(loopback, 0)
        }
    }

    private fun endpoint(server: MockWebServer, name: String = "public-hub.example") =
        HostEndpoint(name, server.port, 47989, "https", EndpointKind.REMOTE)

    private fun host(endpoint: HostEndpoint, fingerprint: String?) =
        HostSession(hostId, "PC", listOf(endpoint), endpoint, secret, tlsCertSha256 = fingerprint)

    private fun MockWebServer.health() =
        enqueue(MockResponse().setBody("""{"status":"ok","hostId":"$hostId"}"""))

    @Test fun p2pOnlyClaimAndAllPingSamplesUsePinnedLoopbackTls() {
        server().use { server ->
            val local = HostEndpoint.p2p(server.port)
            val tunnel = TestTunnel(local)
            val client = CompanionClient(transport, tunnel)
            val raw = payload(System.currentTimeMillis() + 100_000).replace("\"$ip\"", "").dropLast(1) +
                ""","endpoints":[],"p2p":${descriptor.toJson()},"tlsCertSha256":"$pin"}"""
            server.health()
            server.enqueue(MockResponse().setBody("""{"deviceToken":"$secret",
                "hostInfo":{"hostId":"$hostId","hostName":"PC","companionPort":19527,"endpoints":[],"tlsCertSha256":"$pin"},
                "apolloHost":{"apolloHttpPort":47989,"endpoints":[]}}"""))
            val paired = client.claim(QrPairParser.parse(raw), "phone", "Phone", "Test")
            assertEquals(local, paired.activeEndpoint)
            assertTrue(paired.knownEndpoints.isEmpty())
            assertEquals(descriptor, paired.p2p)
            assertNull(server.takeRequest().getHeader("Authorization"))
            assertEquals("/api/v1/pair/claim", server.takeRequest().path)
            repeat(3) { server.enqueue(MockResponse().setBody("""{"ok":true,"serverTimeMs":1}""")) }
            assertTrue(client.ping(paired).medianMs > 0)
            repeat(3) {
                val request = server.takeRequest()
                assertEquals("/api/v1/network/ping", request.path)
                assertEquals("Bearer $secret", request.getHeader("Authorization"))
            }
            val wrong = QrPairParser.parse(raw.replace(pin, "00".repeat(32)))
            assertThrows(IOException::class.java) { client.claim(wrong, "phone", "Phone", "Test") }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun matchingSelfSignedPinAllowsRemoteClaimAndBearerRequestsDespiteDifferentHostname() {
        server().use { server ->
            val endpoint = endpoint(server)
            val route = endpoint.toJson()
            val qr = QrPairParser.parse(payload(System.currentTimeMillis() + 100_000).replace("\"$ip\"", "")
                .dropLast(1) + ""","endpoints":[$route],"tlsCertSha256":"$pin"}""")
            server.health()
            server.enqueue(MockResponse().setBody("""{"deviceToken":"$secret",
                "hostInfo":{"hostId":"$hostId","hostName":"PC","companionPort":19527,"endpoints":[$route],"tlsCertSha256":"$pin"},
                "apolloHost":{"apolloHttpPort":47989,"endpoints":[$route]}}"""))
            server.enqueue(MockResponse().setBody("[]"))
            val client = CompanionClient(transport)
            val paired = client.claim(qr, "phone", "Phone", "Test")
            assertEquals(pin, paired.tlsCertSha256)
            assertEquals(endpoint, paired.activeEndpoint)
            assertTrue(client.games(paired).isEmpty())
            assertNull(server.takeRequest().getHeader("Authorization"))
            assertTrue(server.takeRequest().body.readUtf8().contains(token))
            assertEquals("Bearer $secret", server.takeRequest().getHeader("Authorization"))
        }
    }

    @Test fun wrongOrAbsentPinRejectsUntrustedSelfSignedBeforeAnyHttpRequest() {
        server().use { server ->
            val client = CompanionClient(transport)
            for (fingerprint in listOf(null, "0".repeat(64))) {
                assertThrows(IOException::class.java) { client.games(host(endpoint(server, "hub-test.example"), fingerprint)) }
            }
            assertEquals(0, server.requestCount)
        }
    }

    private fun trustedServer(): X509TrustManager {
        val anchor = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("test-ca", keys.getCertificate("hub-test"))
        }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
            init(anchor)
            trustManagers.filterIsInstance<X509TrustManager>().single()
        }
    }

    @Test fun nativeIpv6EvenRejectsATrustedMatchingHostnameWhenThePinDiffers() {
        server().use { server ->
            val native = HostEndpoint("240e::1", server.port, 47989, "https", EndpointKind.IPV6)
            // Route only this test's socket to loopback, preserving the selected TLS policy.
            val redirected = transport.newBuilder().addInterceptor { chain ->
                val req = chain.request()
                assertEquals(native.address, req.url.host)
                chain.proceed(req.newBuilder().url(req.url.newBuilder().host("hub-test.example").build()).build())
            }.build()
            val client = CompanionClient(redirected, trustedServer())
            server.health()
            server.enqueue(MockResponse().setBody("""{"hostId":"$hostId","endpoints":[]}"""))
            assertThrows(IOException::class.java) { client.connect(host(native, "0".repeat(64))) }
            assertEquals(0, server.requestCount)
            assertEquals(native, client.connect(host(native, pin)).activeEndpoint)
            assertNull(server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer $secret", server.takeRequest().getHeader("Authorization"))
        }
    }

    @Test fun systemTrustKeepsStandardHostnameVerificationWithAnExistingHubPin() {
        server().use { server ->
            val client = CompanionClient(transport, trustedServer())
            server.health()
            server.enqueue(MockResponse().setBody("[]"))
            assertTrue(client.games(host(endpoint(server, "hub-test.example"), "0".repeat(64))).isEmpty())
            assertThrows(IOException::class.java) { client.games(host(endpoint(server), pin)) }
            assertEquals(2, server.requestCount)
        }
    }
}
