package com.gameconnector

import com.gameconnector.companion.*
import com.gameconnector.companion.AutoPairCoordinator.Stage
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

internal const val hostId = "4ece67dd-96b9-4844-8128-431d65871f3b"
internal const val ip = "192.168.1.4"
internal val token = "0a".repeat(32)
internal val secret = "ff".repeat(32)
internal fun payload(expiry: Long) = """{"v":1,"hostId":"$hostId","hostName":"客厅 PC","ips":["$ip"],"companionPort":19527,"apolloHttpPort":47989,"pairToken":"$token","expiresAt":$expiry}"""
internal fun session() = HostSession(hostId, "客厅 PC", ip, 19527, 47989, secret)

class QrPairParserTest {
    private val json = payload(120_100)
    @Test fun nativeIpv6RequiresBareGlobalUnicastAndHttps() {
        listOf("2000::", "3FFF:abcd:1:2:3:4:5:ffff", "240e::a", "2001:db8::192.0.2.1",
            "2a00:abcd:0:0::10").forEach { assertTrue(it, QrPairParser.globalIpv6(it)) }
        listOf("", "::", "::1", "fe80::1", "fc00::1", "fd00::1", "::ffff:10.0.0.1",
            "1fff::", "4000::", "ff02::1", "2001::1%wlan0", "[2001::1]", "[2001::1]:80",
            "2001::1/64", "2001::1 ", "2001::1\n", "20:a::b", "2:ab::1", "02001::1", "2001::zz",
            "2001::12345", "2001:1:2", "2001:::1", "2001:1::3::4", "2001:1:2:3:4:5:6:7:",
            "2001:1:2:3:4:5:6::7", "2001::127.0.0.256", "2001::1.02.3.4", "2001.example.org")
            .forEach { assertFalse(it, QrPairParser.globalIpv6(it)) }
        val direct = HostEndpoint("240e::a", 19528, 47989, "https", EndpointKind.IPV6)
        assertEquals("https://[240e::a]:19528", direct.origin)
        assertEquals("ipv6", direct.toJson()["kind"].asString)
        assertEquals(direct, HostEndpoint.fromJson(direct.toJson()))
        assertThrows(IllegalArgumentException::class.java) { direct.copy(scheme = "http") }
        assertThrows(IllegalArgumentException::class.java) { direct.copy(kind = EndpointKind.REMOTE) }
        assertThrows(IllegalArgumentException::class.java) { direct.copy(address = "fc00::a") }
        assertThrows(IllegalArgumentException::class.java) { HostSession(hostId, "PC", listOf(direct), direct, secret) }
    }

    @Test fun acceptsLanAndPinnedP2pOnlyAndRejectsMalformedOrRepeatedDescriptorFields() {
        val pin = "cd".repeat(32)
        val extended = json.dropLast(1) + ""","endpoints":[],"p2p":${descriptor.toJson()},"tlsCertSha256":"$pin"}"""
        assertEquals(descriptor, QrPairParser.parse(extended, 100).p2p)
        assertEquals(ip, QrPairParser.parse(extended, 100).endpoints.single().address)
        val p2pOnly = extended.replace("\"$ip\"", "")
        val qr = QrPairParser.parse(p2pOnly, 100)
        assertTrue(qr.endpoints.isEmpty())
        assertEquals(pin, qr.tlsCertSha256)
        assertEquals(descriptor, qr.p2p)
        reject(p2pOnly.replace(""","tlsCertSha256":"$pin"""", ""))
        reject(extended.replace("relay.example", "127.0.0.1"))
        reject(extended.replace("\"provider\":", "\"provider\":\"easytier\",\"provider\":"))
        reject(extended.replace(descriptor.toJson().toString(), "null"))
    }

    @Test fun loopbackAndP2pKindAreReservedForLocallySynthesizedHttpsEndpoints() {
        val local = HostEndpoint.p2p()
        assertEquals(EndpointKind.P2P, local.kind)
        assertThrows(IllegalArgumentException::class.java) { local.copy(scheme = "http") }
        assertThrows(IllegalArgumentException::class.java) { local.copy(address = ip) }
        EndpointKind.entries.filter { it != EndpointKind.P2P }.forEach { kind ->
            assertThrows(IllegalArgumentException::class.java) { local.copy(kind = kind) }
        }
        assertThrows(IllegalArgumentException::class.java) { HostEndpoint.fromJson(local.toJson()) }
        reject(json.dropLast(1) + ""","endpoints":[${local.toJson()}]}""")
    }

    @Test fun offlineQrRoundTrip() {
        val uri = "gc://pair?d=" + json.encodeUtf8().base64Url().trimEnd('=')
        val pixels = com.google.zxing.qrcode.QRCodeWriter().encode(
            uri, com.google.zxing.BarcodeFormat.QR_CODE, 768, 768
        )
        val image = IntArray(768 * 768) { if (pixels[it % 768, it / 768]) 0 else 0xffffff }
        val source = com.google.zxing.RGBLuminanceSource(768, 768, image)
        val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
        val result = com.google.zxing.qrcode.QRCodeReader().decode(bitmap)
        assertEquals(hostId, QrPairParser.parse(result.text, 100).hostId)
    }
    @Test fun acceptsRawAndUnpaddedBase64url() {
        val uri = "gc://pair?d=" + json.encodeUtf8().base64Url().trimEnd('=')
        listOf(uri, json).forEach {
            val qr = QrPairParser.parse(it, 100)
            assertEquals("客厅 PC", qr.hostName)
            assertEquals(47989, qr.apolloHttpPort)
            assertEquals(listOf(ip), qr.ips)
            assertFalse(qr.toString().contains(token))
        }
    }
    @Test fun toleratesClockSkewAroundTheHubLifetimeButStillRejectsOutliers() {
        val now = 1_000_000L
        for (offset in listOf(30_000L, 180_000L, -180_000L, 0L, -299_999L, 420_000L)) {
            assertEquals(token, QrPairParser.parse(payload(now + offset), now).pairToken)
        }
        for (offset in listOf(-360_000L, -300_000L, 420_001L, 480_000L)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                QrPairParser.parse(payload(now + offset), now)
            }
            assertTrue(error.message!!.contains(if (offset < 0) "过期" else "有效期异常"))
        }
    }
    @Test fun rejectsMalformedAndAmbiguousAddresses() {
        listOf("127.0.0.1", "10.0.0.256", "192.168.00.5", "169.254.4.2", "10.0.0.1@remote",
            "localhost", "::1", "192.168.1.4:80").forEach { reject(json.replace(ip, it)) }
        listOf("172.16.1.2","172.31.2.3","10.99.1.1").forEach { assertTrue(QrPairParser.lan(it)) }
    }
    @Test fun acceptsLanVpnPublicAndDnsNames() {
        listOf("192.168.1.4", "172.16.0.1", "100.64.0.0", "100.127.255.255", "8.8.8.8",
            "pc.tail1234.ts.net", "home.example.com", "PC01").forEach { assertTrue(it, QrPairParser.validHost(it)) }
        listOf("0.0.0.0", "127.23.3.4", "169.254.1.2", "224.0.0.1", "255.255.255.255", "01.2.3.4",
            "2130706433", "0x7f000001", "127.1", "pc.123", "localhost", "foo.localhost", "pc\n.example.com",
            " pc.example.com", "https://pc.example.com", "pc.example.com/path", "a@pc.example.com",
            "pc.example.com?query", "-host.example.com", "host..example.com", "host.example.com.",
            "${"a".repeat(64)}.example.com").forEach { assertFalse(it, QrPairParser.validHost(it)) }
    }
    @Test fun synthesizesLegacyEndpointsAndPrefersAdvertisedSchemeAndPorts() {
        val legacy = QrPairParser.parse(json.replace(ip, "$ip\",\"100.64.0.1\",\"8.8.8.8"), 100)
        assertEquals(listOf(EndpointKind.LAN, EndpointKind.VPN), legacy.endpoints.map { it.kind })
        val endpoint = """{"address":"pc.tail1234.ts.net","scheme":"https","kind":"vpn","companionPort":443,"apolloPort":47989}"""
        val extended = json.replace("\"$ip\"", "").dropLast(1) + ",\"endpoints\":[$endpoint]}"
        val qr = QrPairParser.parse(extended, 100)
        assertTrue(qr.ips.isEmpty())
        assertEquals(HostEndpoint("pc.tail1234.ts.net", 443, 47989, "https", EndpointKind.VPN), qr.endpoints.single())
        reject(extended.replace("https", "ftp"))
        reject(extended.replace("\"vpn\"", "\"local\""))
        reject(extended.replace("443", "0"))
        reject(extended.replace(endpoint, "$endpoint,$endpoint"))
    }
    @Test fun readsWaveOneFingerprintAndRejectsPublicPlaintextOrInvalidPins() {
        val fingerprint = "ab".repeat(32)
        val remote = """{"address":"example.net","scheme":"https","kind":"remote","companionPort":19528,"apolloPort":47989}"""
        val extended = json.dropLast(1) + ""","endpoints":[$remote],"tlsCertSha256":"$fingerprint"}"""
        val qr = QrPairParser.parse(extended, 100)
        assertEquals(fingerprint, qr.tlsCertSha256)
        assertEquals(EndpointKind.REMOTE, qr.endpoints.last().kind)
        assertNull(QrPairParser.parse(json, 100).tlsCertSha256)
        reject(extended.replace("https", "http"))
        reject(extended.replace(fingerprint, fingerprint.uppercase()))
        reject(extended.replace(fingerprint, fingerprint.dropLast(1)))
        assertThrows(IllegalArgumentException::class.java) {
            HostEndpoint("example.net", 19527, 47989, "http", EndpointKind.REMOTE)
        }
    }
    @Test fun rejectsMalformedTypesAndDuplicateFields() {
        listOf(json.replace("19527","0"), json.replace("47989","65536"), json.replace("19527","\"19527\""),
            json.replace(token, "xy".repeat(32)), json.replace(hostId, "host"), json.replace("\"v\":1", "\"v\":2"),
            json.replace("\"v\":1", "\"v\":1,\"v\":1"), json.replace("\"$ip\"", ""),
            json.replace(ip, "$ip\",\"$ip"), json.dropLast(1) + ",\"url\":true}", json + " true",
            "gc://pair?d=%%%", "gc://pair?d=AAAA&next=1", "a".repeat(8193)).forEach { reject(it) }
    }
    private fun reject(value: String, now: Long = 101) {
        val e = assertThrows(IllegalArgumentException::class.java) { QrPairParser.parse(value, now) }
        assertFalse(e.message.orEmpty().contains(token))
    }
}

class AutoPairCoordinatorTest {
    private val qr = QrPairParser.parse(payload(120_000), 1)
    private var saved: HostSession? = null
    private val store = object : Sessions {
        override fun read() = saved
        override fun save(s: HostSession) { saved = s }
    }
    private var claims = 0
    private var denied = false
    private var unavailable = false
    private var pinFailure = false
    private val calls = mutableListOf<String>()
    private val api = object : PairApi {
        override fun claim(qr: PairQr, deviceId: String, name: String, model: String): HostSession {
            claims++
            if (denied) throw HubFailure(401, "失效")
            return session()
        }
        override fun submitPin(session: HostSession, pin: String, name: String) {
            assertEquals(secret, session.deviceToken)
            assertEquals("GT8", name)
            calls.add(pin)
            if (pinFailure) throw HubFailure(502, "管理员")
        }
    }
    private val coordinator = AutoPairCoordinator(api, store, ApolloPairing { host, relay ->
        assertSame(saved, host)
        if (unavailable) throw java.io.IOException()
        relay("0048")
        "apollo-uuid"
    }, "GT8")

    @Test fun claimsBeforeHandshakeAndPersistsIdentityAfterPin() {
        val steps = mutableListOf<Stage>()
        val result = coordinator.claim(qr, "id", "model") { steps.add(it) }
        assertEquals(listOf(Stage.CLAIMING, Stage.SAVED, Stage.BINDING, Stage.SENDING_PIN, Stage.READY), steps)
        assertEquals(listOf("0048"), calls)
        assertNull(result.warning)
        assertEquals("apollo-uuid", saved?.apolloId)
    }
    @Test fun offlineApolloCanRetryWithoutReplayingQr() {
        unavailable = true
        val initial = coordinator.claim(qr,"id","model")
        assertTrue(initial.warning!!.contains("启动 Apollo"))
        assertEquals(secret, saved?.deviceToken)
        assertNull(saved?.apolloId)
        unavailable = false
        assertNull(coordinator.retry(saved!!).warning)
        assertEquals(1, claims)
    }
    @Test fun apolloFailuresIdentifyThePortWithoutEchoingExceptionDetails() {
        val detail = "$token $secret ${descriptor.networkSecret} 0048"
        for ((failure, reason) in listOf(
            java.net.SocketTimeoutException(detail) to "超时",
            java.net.ConnectException(detail) to "被拒绝",
            java.io.IOException(detail) to "网络",
        )) {
            val result = AutoPairCoordinator(api, store, ApolloPairing { _, _ -> throw failure }, "GT8")
                .retry(session())
            val warning = requireNotNull(result.warning)
            assertTrue(warning.startsWith("PC Hub 已配对。连接 Apollo $ip:47989 失败"))
            assertTrue(warning.contains(reason))
            assertFalse(detail.split(" ").any(warning::contains))
        }
    }
    @Test fun pinRejectionDoesNotInvalidateHubSession() {
        pinFailure = true
        val result = coordinator.claim(qr, "id", "model")
        assertTrue(result.warning!!.contains("管理员"))
        assertEquals(secret, saved!!.deviceToken)
        assertNull(saved!!.apolloId)
    }
    @Test fun rejectedQrNeverStartsPairing() {
        denied = true
        assertThrows(HubFailure::class.java) { coordinator.claim(qr,"id","model") }
        assertNull(saved)
        assertTrue(calls.isEmpty())
    }

    @Test fun sanitizesNonAsciiAndLongDeviceNamesForApolloEdidWhilePreservingFriendlyClaimName() {
        assertEquals("GT8 Pro", sanitizeApolloDeviceName("真我GT8 Pro"))
        assertEquals("GT8 Pro", sanitizeApolloDeviceName("真我 GT8 Pro"))
        assertEquals("Realme GT8 Pr", sanitizeApolloDeviceName("Realme GT8 Pro 5G"))
        assertEquals("RMX5200", sanitizeApolloDeviceName("RMX5200"))
        assertEquals("GamePhone", sanitizeApolloDeviceName("客厅手机"))
        assertEquals("GamePhone", sanitizeApolloDeviceName("   ---   "))
        assertEquals("Realme GT8-Pr", sanitizeApolloDeviceName("Realme   GT8---Pro"))

        var claimedFriendlyName = ""
        var submittedPinName = ""
        val unicodeApi = object : PairApi {
            override fun claim(qr: PairQr, deviceId: String, name: String, model: String): HostSession {
                claimedFriendlyName = name
                return session()
            }
            override fun submitPin(session: HostSession, pin: String, name: String) {
                submittedPinName = name
            }
        }
        val unicodeCoordinator = AutoPairCoordinator(
            unicodeApi,
            store,
            ApolloPairing { _, relay -> relay("1234"); "uuid-gt8" },
            "真我 GT8 Pro",
        )
        val res = unicodeCoordinator.claim(qr, "dev-1", "RMX5200")
        assertNull(res.warning)
        assertEquals("真我 GT8 Pro", claimedFriendlyName)
        assertEquals("GT8 Pro", submittedPinName)
        assertTrue(submittedPinName.length in 1..13 && submittedPinName.matches(Regex("[A-Za-z0-9 -]+")))
    }
}
