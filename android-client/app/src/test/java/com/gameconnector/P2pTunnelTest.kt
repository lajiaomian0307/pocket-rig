package com.gameconnector

import com.gameconnector.companion.*
import com.gameconnector.display.DeviceCapabilities
import com.gameconnector.display.StreamPerformanceConfig
import com.gameconnector.ui.badge
import com.google.gson.JsonArray
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit

internal val descriptor = P2pDescriptor(
    "easytier", "pr-0123456789abcdef", "ab".repeat(32), "10.126.127.1", 20528, 48989,
    listOf("tcp://relay.example:11010", "udp://1.2.3.4:1234", "ws://relay.example:80", "wss://relay.example:443"),
)

class P2pTunnelTest {
    private val executable = File(System.getProperty("java.home"), "bin").resolve(
        if (File.separatorChar == '\\') "java.exe" else "java"
    )

    @Test fun readinessUsesP2pProbeTimeoutAndRetriesUntilHostMatches() {
        val tunnel = EmbeddedP2pTunnel(executable, { Child() }, { 19528 }, 2000, 1)
        val timeouts = mutableListOf<Long>()
        val resolver = EndpointResolver { _, timeout ->
            timeouts.add(timeout)
            if (timeouts.size == 1) "different" else hostId
        }
        val ready = tunnel.ensureStarted(descriptor, "phone") { resolver.verifies(hostId, it) }
        assertEquals(HostEndpoint.p2p(), ready)
        assertEquals(listOf(3500L, 3500L), timeouts)
        tunnel.stop()
    }

    @Test fun defaultReadinessWindowAllowsSlowCellularStartupAndExpiresAt25Seconds() {
        fun probeAfter(elapsedMillis: Long): HostEndpoint? {
            var now = 0L
            val tunnel = EmbeddedP2pTunnel(executable, { Child() }, { 19528 },
                pollMillis = 0, nanoTime = { TimeUnit.MILLISECONDS.toNanos(now) })
            try {
                return tunnel.ensureStarted(descriptor, "phone") {
                    val ready = now > 0
                    now = elapsedMillis
                    ready
                }
            } finally { tunnel.stop() }
        }

        assertEquals(HostEndpoint.p2p(), probeAfter(13_000L))
        assertEquals(HostEndpoint.p2p(), probeAfter(24_999L))
        assertNull(probeAfter(25_000L))
    }

    @Test fun descriptorRoundTripsAndRejectsMalformedFieldsWithoutLeakingCredentials() {
        val json = descriptor.toJson()
        assertEquals(descriptor, P2pDescriptor.fromJson(json))
        assertFalse(descriptor.toString().contains(descriptor.networkSecret))
        val invalid = json.keySet().map { json.deepCopy().apply { remove(it) } } + listOf(
            json.deepCopy().apply { addProperty("extra", true) },
            json.deepCopy().apply { addProperty("provider", "other") },
            json.deepCopy().apply { addProperty("hostIp", "127.0.0.1") },
            json.deepCopy().apply { addProperty("hostIp", "example.org") },
            json.deepCopy().apply { addProperty("networkName", "pr-abc") },
            json.deepCopy().apply { addProperty("networkSecret", "A".repeat(64)) },
            json.deepCopy().apply { addProperty("companionPort", 0) },
            json.deepCopy().apply { addProperty("apolloPort", 65536) },
            json.deepCopy().apply { addProperty("apolloPort", 40.5) },
            json.deepCopy().apply { addProperty("companionPort", "443") },
            json.deepCopy().apply { add("peers", JsonArray()) },
            json.deepCopy().apply { repeat(5) { getAsJsonArray("peers").add("tcp://a$it.example:34") } },
        )
        invalid.forEach {
            val error = assertThrows(IllegalArgumentException::class.java) { P2pDescriptor.fromJson(it) }
            assertFalse(error.message.orEmpty().contains(descriptor.networkSecret))
        }
    }

    @Test fun normalizesEightRelaysForStorageAndEasyTier() {
        val raw = listOf("wss://EDGE.example", "wss://edge.example:443/bridge", "ws://host/path",
            "ws://relay.example:8080/a_1/B-2.3/~test")
        val pool = descriptor.copy(peers = descriptor.peers + raw)
        val expected = descriptor.peers + listOf("wss://edge.example:443", "wss://edge.example:443/bridge",
            "ws://host:80/path", "ws://relay.example:8080/a_1/B-2.3/~test")
        assertEquals(expected, pool.peers)
        val json = descriptor.toJson().apply { raw.forEach { getAsJsonArray("peers").add(it) } }
        assertEquals(pool, P2pDescriptor.fromJson(json))
        assertEquals(pool, P2pDescriptor.fromJson(pool.toJson()))
        assertEquals(expected, EmbeddedP2pTunnel.arguments(pool, "phone", 19528)
            .dropWhile { it != "--peers" }.drop(1).takeWhile { it != "--port-forward" })
        assertThrows(IllegalArgumentException::class.java) {
            descriptor.copy(peers = listOf("wss://edge.example", "wss://EDGE.example:443/"))
        }
    }

    @Test fun rejectsUnsafeOrAmbiguousPeerUrls() {
        val invalid = listOf("127.0.0.1", "127.0.0.1.", "localhost", "foo.localhost", "10.0.0.1",
            "172.16.0.5", "172.31.255.255", "192.168.1.3", "0.0.0.0", "169.254.1.4", "224.0.0.1",
            "256.2.3.4", "127.1", "0x7f000001", "2130706433", "x..y", "x_y", "a@b", "[::1]")
            .map { "tcp://$it:123" } + listOf("tcp://host:0", "udp://host:65536", "ws://host:123456",
                "http://host:123", "tcp://host:80\n", "wss://ho st:80", "tcp://host:80/path",
                "udp://host:53/", "tcp://host", "udp://host", "wss://10.0.0.2/p", "ws://100.64.0.1",
                "wss://localhost/", "wss://host:0", "wss://host:65536", "wss://host:/",
                "wss://host/../../evil", "ws://host/a..b", "ws://host//path", "wss://host/path?arg",
                "ws://host/a#b", "ws://host/%2e", "ws://host/a b", "ws://host/a\t", "ws://host/\n",
                "wss://host/" + "a".repeat(129))
        invalid.forEach { peer ->
            assertThrows(peer, IllegalArgumentException::class.java) { descriptor.copy(peers = listOf(peer)) }
        }
    }

    @Test fun buildsExactCommandAndStableClientIdentity() {
        val args = EmbeddedP2pTunnel.arguments(descriptor, "phone", 22528)
        val uuid = UUID.nameUUIDFromBytes("phone".toByteArray())
        val expected = listOf(
            "--machine-id", uuid.toString(), "--network-name", descriptor.networkName,
            "--network-secret", descriptor.networkSecret, "--ipv4", "10.126.126.${Math.floorMod(uuid.hashCode(), 249) + 2}/24",
            "--no-tun", "--use-smoltcp", "--latency-first",
            "--default-protocol", "udp", "--need-p2p", "--enable-kcp-proxy",
            "--multi-thread", "--multi-thread-count", "4", "--listeners", "udp://0.0.0.0:0",
            "--relay-network-whitelist", descriptor.networkName, "--rpc-portal", "0", "--peers",
        ) + descriptor.peers + listOf(
            "--port-forward",
            "tcp://127.0.0.1:22528/10.126.127.1:20528",
            "tcp://127.0.0.1:47984/10.126.127.1:47984",
            "tcp://127.0.0.1:47989/10.126.127.1:48989",
            "tcp://127.0.0.1:48010/10.126.127.1:48010",
            "udp://127.0.0.1:47998/10.126.127.1:47998",
            "udp://127.0.0.1:47999/10.126.127.1:47999",
            "udp://127.0.0.1:48000/10.126.127.1:48000",
            "udp://127.0.0.1:48010/10.126.127.1:48010",
        )
        assertTrue(expected == args)
        assertFalse("--enable-udp-fec" in args)
        assertTrue(args.none { it in listOf("--no-listener", "--disable-ipv6", "--proxy-networks") })
        repeat(1000) {
            val identity = EmbeddedP2pTunnel.arguments(descriptor, "phone$it", 19528)
            val address = identity[identity.indexOf("--ipv4") + 1]
            assertTrue(address.substringBefore('/').substringAfterLast('.').toInt() in 2..250)
            assertTrue(identity == EmbeddedP2pTunnel.arguments(descriptor, "phone$it", 19528))
        }
    }

    private class Child(private val stubborn: Boolean = false) : Process() {
        var alive = true
        var forced = false
        override fun isAlive() = alive
        override fun destroy() { if (!stubborn) alive = false }
        override fun destroyForcibly(): Process {
            forced = true
            alive = false
            return this
        }
        override fun waitFor() = exitValue()
        override fun waitFor(timeout: Long, unit: TimeUnit) = !alive
        override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
        override fun getInputStream() = ByteArrayInputStream(ByteArray(8192))
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun getOutputStream() = ByteArrayOutputStream()
    }

    @Test fun handoffStopsTheMatchingProcessBeforeOpeningNewSockets() {
        val children = mutableListOf<Child>()
        val tunnel = EmbeddedP2pTunnel(executable, {
            assertTrue(children.none { it.alive })
            Child().also { children.add(it) }
        }, { 25000 + children.size }, 2000, 1)
        val original = tunnel.ensureStarted(descriptor, "device") { true }
        assertEquals(original, tunnel.ensureStarted(descriptor, "device") { true })
        assertEquals(1, children.size)
        val fresh = tunnel.ensureStarted(descriptor, "device", forceRestart = true) { true }
        assertEquals(HostEndpoint.p2p(25001), fresh)
        assertEquals(2, children.size)
        assertFalse(children.first().alive)
        assertTrue(children.last().alive)
        tunnel.stop()
    }

    @Test fun reusesOnlyLiveMatchingProcessAndCleansUpOnRotationOrStop() {
        val children = mutableListOf<Child>()
        val tunnel = EmbeddedP2pTunnel(executable, { args ->
            assertEquals(executable.absolutePath, args.first())
            Child().also { children.add(it) }
        }, { 25000 }, 2000, 1)
        var probes = 0
        val endpoint = HostEndpoint.p2p(25000)
        assertEquals(endpoint, tunnel.ensureStarted(descriptor, "device") { ++probes >= 2 })
        assertEquals(endpoint, tunnel.ensureStarted(descriptor.copy(), "device") { true })
        assertEquals(endpoint, tunnel.activeEndpoint())
        assertEquals(1, children.size)
        val rotated = descriptor.copy(networkSecret = "cc".repeat(32))
        assertEquals(endpoint, tunnel.ensureStarted(rotated, "device") { true })
        assertFalse(children[0].alive)
        assertNull(tunnel.activeEndpointFor(descriptor))
        children[1].destroy()
        assertNull(tunnel.activeEndpoint())
        assertEquals(endpoint, tunnel.ensureStarted(rotated, "device") { true })
        assertEquals(3, children.size)
        tunnel.stop()
        tunnel.stop()
        assertNull(tunnel.activeEndpoint())
        assertTrue(children.none { it.alive })
    }

    @Test fun failsClosedOnTimeoutExitAndMissingOrUnlaunchableBinary() {
        val child = Child(stubborn = true)
        val tunnel = EmbeddedP2pTunnel(executable, { child }, { 19528 }, 10, 1)
        assertNull(tunnel.ensureStarted(descriptor, "phone") { false })
        assertTrue(child.forced)
        assertFalse(child.alive)
        assertNull(tunnel.activeEndpoint())
        val exited = EmbeddedP2pTunnel(executable, { Child().apply { destroy() } })
        assertNull(exited.ensureStarted(descriptor, "phone") { error("unexpected probe") })
        val missing = EmbeddedP2pTunnel(File(executable, "missing"), { error("unexpected launch") })
        assertFalse(missing.isBinaryAvailable())
        assertNull(missing.ensureStarted(descriptor, "phone") { true })
        val denied = EmbeddedP2pTunnel(executable, { throw IOException() })
        assertNull(denied.ensureStarted(descriptor, "phone") { true })
    }

    @Test fun selectsAnotherLocalPortWhenDefaultIsOccupied() {
        val tunnel = EmbeddedP2pTunnel(executable, { Child() })
        val occupied = try {
            ServerSocket(19528, 1, InetAddress.getByName("127.0.0.1"))
        } catch (_: java.net.BindException) { null }
        occupied.use {
            val endpoint = requireNotNull(tunnel.ensureStarted(descriptor, "phone") { true })
            assertNotEquals(19528, endpoint.companionPort)
            assertEquals("127.0.0.1", endpoint.address)
            assertEquals(47989, endpoint.apolloPort)
            tunnel.stop()
        }
    }

    @Test fun p2pBadgeAndBitrateRespectWanCeilingAndLowerManualRate() {
        assertEquals("5G 内置穿透", EndpointKind.P2P.badge)
        val device = DeviceCapabilities(3200, 1440, listOf(60, 144))
        val config = StreamPerformanceConfig()
        assertEquals(12, config.resolve(device, EndpointKind.P2P).bitrateMbps)
        val manual = config.copy(autoBitrate = false)
        assertEquals(30, manual.resolve(device, EndpointKind.P2P).bitrateMbps)
        assertEquals(20, manual.copy(bitrateMbps = 20).resolve(device, EndpointKind.P2P).bitrateMbps)
    }
}
