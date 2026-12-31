package com.gameconnector.companion

import com.gameconnector.display.WindowRect
import com.gameconnector.display.QualityPreset
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okio.ByteString.Companion.decodeHex
import java.util.concurrent.TimeUnit

class HostSession(
    val hostId: String,
    val name: String,
    endpoints: List<HostEndpoint>,
    val activeEndpoint: HostEndpoint,
    val deviceToken: String,
    val apolloId: String? = null,
    val customEndpoint: HostEndpoint? = null,
    val tlsCertSha256: String? = null,
    val p2p: P2pDescriptor? = null,
) {
    constructor(hostId: String, name: String, ip: String, port: Int, apolloPort: Int,
                deviceToken: String, apolloId: String? = null) : this(
        hostId, name, listOf(requireNotNull(HostEndpoint.legacy(ip, port, apolloPort))),
        requireNotNull(HostEndpoint.legacy(ip, port, apolloPort)), deviceToken, apolloId
    )

    internal val knownEndpoints = endpoints.filterNot { it.kind == EndpointKind.P2P }
    val endpoints: List<HostEndpoint> = (knownEndpoints +
        listOfNotNull(customEndpoint, activeEndpoint.takeIf { it.kind == EndpointKind.P2P })).distinct()
    val ip get() = activeEndpoint.address
    val port get() = activeEndpoint.companionPort
    val apolloPort get() = activeEndpoint.apolloPort

    init {
        require(knownEndpoints.size <= 32 && activeEndpoint in this.endpoints)
        require(knownEndpoints.isNotEmpty() || p2p != null)
        require(activeEndpoint.kind != EndpointKind.P2P || (p2p != null && tlsCertSha256 != null))
        require(activeEndpoint.kind != EndpointKind.IPV6 || tlsCertSha256 != null)
        require(customEndpoint == null || customEndpoint.kind in listOf(EndpointKind.VPN, EndpointKind.REMOTE))
        require(QrPairParser.token.matches(deviceToken))
        require(tlsCertSha256 == null || QrPairParser.token.matches(tlsCertSha256))
    }
    fun bound(id: String) = HostSession(hostId, name, knownEndpoints, activeEndpoint, deviceToken, id, customEndpoint, tlsCertSha256, p2p)

    internal fun connected(endpoint: HostEndpoint, synced: List<HostEndpoint> = emptyList(),
                           advertisedPin: String? = null, advertisedP2p: P2pDescriptor? = null,
                           refreshIpv6: Boolean = false): HostSession {
        val pin = tlsCertSha256 ?: advertisedPin
        val active = customEndpoint?.takeIf { it.origin == endpoint.origin }
            ?: synced.firstOrNull { it.origin == endpoint.origin }
            ?: endpoint
        val verified = listOf(active).filter { it != customEndpoint && it.kind != EndpointKind.P2P }
        // An explicit list replaces stale delegated prefixes. Older Hubs omit it.
        val cached = if (refreshIpv6) knownEndpoints.filterNot { it.kind == EndpointKind.IPV6 } else knownEndpoints
        val known = (verified + synced + cached).distinctBy { it.origin }.take(32)
        val descriptor = advertisedP2p ?: p2p
        if (active == activeEndpoint && known.toSet() == knownEndpoints.toSet() &&
            pin == tlsCertSha256 && descriptor == p2p) return this
        return HostSession(hostId, name, known, active, deviceToken, apolloId, customEndpoint, pin, descriptor)
    }

    fun withCustomEndpoint(endpoint: HostEndpoint?): HostSession {
        val active = endpoint?.takeIf { it.origin == activeEndpoint.origin }
            ?: activeEndpoint.takeIf { it in knownEndpoints || it.kind == EndpointKind.P2P }
            ?: (knownEndpoints + listOfNotNull(endpoint)).minByOrNull { it.kind }
            ?: HostEndpoint.p2p()
        return HostSession(hostId, name, knownEndpoints, active, deviceToken, apolloId, endpoint, tlsCertSha256, p2p)
    }
}

data class LibraryGame(val id: String, val name: String, val apolloAppName: String,
                       val virtualDisplay: Boolean, val hasIcon: Boolean,
                       val defaultLayoutId: String? = null, val lastPlayedAt: Long? = null)
data class Check(val id: String, val status: String, val summary: String)
data class GameWindowStatus(
    val gameId: String,
    val running: Boolean,
    val windowReady: Boolean,
    val stage: String,
    val checkedAt: Long,
    val windowRect: WindowRect? = null,
    val foregroundMatch: Boolean? = null,
    val occluded: Boolean? = null,
    val virtualDisplayActive: Boolean? = null,
)
data class LanPing(val medianMs: Double, val jitterMs: Double)
enum class P2pLinkMode { UNKNOWN, DIRECT, RELAY }
data class P2pLinkQuality(
    val mode: P2pLinkMode = P2pLinkMode.UNKNOWN,
    val latencyMs: Double? = null,
    val lossPct: Double? = null,
    val tunnelProto: String? = null,
    val ipv6: Boolean = false,
)
data class HostTelemetry(val gpuName: String?, val gpuTempC: Int?, val p2pLink: P2pLinkQuality? = null)

class HubFailure(val code: Int, message: String) : IOException(message)

interface PairApi {
    fun claim(qr: PairQr, deviceId: String, name: String, model: String): HostSession
    fun submitPin(session: HostSession, pin: String, name: String)
}

class CompanionClient internal constructor(
    transport: OkHttpClient,
    systemTrustOverride: X509TrustManager?,
    private val p2pTunnel: P2pTunnel?,
    private val nanoTime: () -> Long = System::nanoTime,
) : PairApi {
    internal constructor(transport: OkHttpClient, systemTrustOverride: X509TrustManager) :
        this(transport, systemTrustOverride, null)
    @JvmOverloads constructor(transport: OkHttpClient = OkHttpClient(), p2pTunnel: P2pTunnel? = null) :
        this(transport, null, p2pTunnel)
    private val http = transport.newBuilder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).connectTimeout(2, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS).build()

    private val systemTrust by lazy {
        systemTrustOverride ?: TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
            init(null as KeyStore?)
            trustManagers.filterIsInstance<X509TrustManager>().single()
        }
    }
    private var pinnedTransport: Pair<Pair<String, Boolean>, OkHttpClient>? = null

    private fun transport(endpoint: HostEndpoint, pin: String?): OkHttpClient = when {
        endpoint.kind == EndpointKind.P2P || endpoint.kind == EndpointKind.IPV6 ->
            pinnedTransport(requireNotNull(pin), strict = true)
        endpoint.scheme == "https" && pin != null -> pinnedTransport(pin, strict = false)
        else -> http
    }

    @Synchronized private fun pinnedTransport(pin: String, strict: Boolean): OkHttpClient {
        val key = pin to strict
        pinnedTransport?.takeIf { it.first == key }?.let { return it.second }
        val expected = pin.decodeHex().toByteArray()
        fun matches(leaf: X509Certificate): Boolean =
            MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(leaf.encoded))

        val trust = object : X509TrustManager by systemTrust {
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (strict) {
                    if (chain.isEmpty() || !matches(chain.first())) throw CertificateException("Unexpected Hub certificate")
                    chain.first().checkValidity()
                    return
                }
                try {
                    systemTrust.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    if (chain.isEmpty() || !matches(chain.first())) throw e
                    chain.first().checkValidity()
                }
            }
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val client = http.newBuilder().sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { hostname, session ->
                if (strict) {
                    (session.peerCertificates.firstOrNull() as? X509Certificate)?.let(::matches) == true
                } else if (http.hostnameVerifier.verify(hostname, session)) {
                    true
                } else {
                    // The Hub's self-signed cert may not name the public IP or DDNS alias.
                    val chain = session.peerCertificates.filterIsInstance<X509Certificate>().toTypedArray()
                    val leaf = chain.firstOrNull()
                    leaf != null && matches(leaf) && try {
                        systemTrust.checkServerTrusted(chain, leaf.publicKey.algorithm)
                        false
                    } catch (_: CertificateException) {
                        true
                    }
                }
            }.build()
        pinnedTransport = key to client
        return client
    }

    private data class VerificationKey(val hostId: String, val origin: String, val pin: String?)
    private val verifications = mutableMapOf<VerificationKey, Long>()
    private val verificationTtl = TimeUnit.SECONDS.toNanos(20)

    @Synchronized private fun forget(endpoint: HostEndpoint) {
        verifications.keys.removeAll { it.origin == endpoint.origin }
    }

    @Synchronized private fun remember(hostId: String, endpoint: HostEndpoint, pin: String?) {
        val now = nanoTime()
        verifications.entries.removeAll { it.key.origin == endpoint.origin || now - it.value >= verificationTtl }
        verifications[VerificationKey(hostId, endpoint.origin, pin)] = now
    }

    @Synchronized private fun recentlyVerified(s: HostSession): Boolean {
        val at = verifications[VerificationKey(s.hostId, s.activeEndpoint.origin, s.tlsCertSha256)] ?: return false
        return nanoTime() - at in 0 until verificationTtl
    }

    private fun resolver(hostId: String, pin: String?) = EndpointResolver { endpoint, timeout ->
        val actual = health(endpoint, timeout, pin)
        if (actual != hostId) forget(endpoint)
        else if (!Thread.currentThread().isInterrupted) remember(hostId, endpoint, pin)
        actual
    }

    private inline fun <T> invalidateOnFailure(endpoint: HostEndpoint, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        forget(endpoint)
        throw e
    }

    private fun request(endpoint: HostEndpoint, path: String, token: String? = null,
                        payload: JsonObject? = null, method: String = if (payload == null) "GET" else "POST",
                        probeTimeout: Long? = null, pin: String? = null): ByteArray = invalidateOnFailure(endpoint) {
        val builder = Request.Builder().url("${endpoint.origin}/api/v1/$path")
        if (token != null) builder.header("Authorization", "Bearer $token")
        builder.method(method, payload?.toString()?.toRequestBody("application/json".toMediaType()))
        val timeoutMs = when {
            probeTimeout != null -> probeTimeout
            path.substringBefore('?').endsWith("/status") -> 2500L
            path == "stream/prepare" || path == "host/telemetry" -> 1800L
            path == "stream/stop" || path.endsWith("/focus") -> 3000L
            else -> null
        }
        val base = transport(endpoint, pin)
        val client = if (timeoutMs == null) base else base.newBuilder().apply {
            callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            if (probeTimeout != null) connectTimeout(probeTimeout, TimeUnit.MILLISECONDS)
        }.build()
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                val code = response.code
                throw HubFailure(code, when {
                    code == 401 && token == null -> "配对码失效或已使用，请刷新后重新扫码。"
                    code == 401 || code == 403 -> "设备授权已失效，请重新扫码。"
                    path == "pair/apollo-pin" -> "请在 PC Hub 环境体检中初始化或绑定串流引擎，再重试。"
                    path == "stream/stop" -> "无法通知电脑端关闭游戏（$code）。"
                    else -> "PC Hub 请求失败（$code）。"
                })
            }
            if (response.code == 204 && method == "DELETE") return@use ByteArray(0)
            val body = response.body ?: throw IOException()
            val limit = 4L * 1024 * 1024
            if (body.contentLength() > limit || body.source().request(limit + 1)) throw IOException()
            if (path.endsWith("/icon") && body.contentType()?.toString()?.substringBefore(';') != "image/png") {
                throw IOException()
            }
            body.bytes()
        }
    }

    private fun health(endpoint: HostEndpoint, timeoutMs: Long, pin: String?): String = invalidateOnFailure(endpoint) {
        val obj = JsonParser.parseString(request(endpoint, "health", probeTimeout = timeoutMs, pin = pin).decodeToString()).asJsonObject
        require(obj.string("status") == "ok")
        obj.string("hostId")
    }

    fun connect(session: HostSession): HostSession = connect(session, session.hostId)

    @JvmOverloads fun connect(session: HostSession, deviceId: String, forceP2pRestart: Boolean = false): HostSession {
        val endpoint = resolve(session.hostId, listOf(session.activeEndpoint) + session.endpoints,
            session.tlsCertSha256, session.p2p, deviceId, forceP2pRestart = forceP2pRestart)
            ?: throw IOException("无法连接已配对的 PC Hub")
        return runCatching {
            val response = JsonParser.parseString(request(endpoint, "network/endpoints", session.deviceToken,
                pin = session.tlsCertSha256).decodeToString()).asJsonObject
            require(response.string("hostId") == session.hostId)
            val advertisedPin = response.readTlsFingerprint()
            val pin = session.tlsCertSha256 ?: advertisedPin
            val routes = HostEndpoint.fromArray(response.getAsJsonArray("endpoints"), dropLegacyRemote = true)
                .filter { it.kind != EndpointKind.IPV6 || pin != null }
            val ipv6 = response.get("ipv6Endpoints")?.takeIf { pin != null && it.isJsonArray }?.asJsonArray
            val direct = ipv6?.take(32)?.mapNotNull { row ->
                runCatching { HostEndpoint.fromJson(row.asJsonObject) }.getOrNull()
                    ?.takeIf { it.kind == EndpointKind.IPV6 }
            }.orEmpty()
            session.connected(endpoint, synced = routes + direct, advertisedPin = advertisedPin,
                advertisedP2p = response.getAsJsonObject("p2p")?.let(P2pDescriptor::fromJson),
                refreshIpv6 = ipv6 != null)
        }.getOrElse {
            forget(endpoint)
            session.connected(endpoint)
        }
    }

    private fun resolve(hostId: String, endpoints: List<HostEndpoint>, pin: String?, p2p: P2pDescriptor?,
                        deviceId: String, onFailure: (ProbeFailure) -> Unit = {},
                        beforeProbe: () -> Unit = {}, forceP2pRestart: Boolean = false): HostEndpoint? {
        val resolver = resolver(hostId, pin)
        val local = endpoints.filter { it.kind < EndpointKind.P2P }.sortedBy { it.kind }
        resolver.find(hostId, local, onFailure, beforeProbe)?.let {
            p2pTunnel?.stop()
            return it
        }
        if (p2p != null) {
            beforeProbe()
            ensureP2p(hostId, p2p, pin, deviceId, onFailure, forceP2pRestart)?.let { return it }
        }
        return resolver.find(hostId, endpoints.filter { it.kind == EndpointKind.REMOTE }, onFailure, beforeProbe)
    }

    internal fun reensureP2p(session: HostSession, deviceId: String): HostEndpoint? =
        ensureP2p(session.hostId, session.p2p, session.tlsCertSha256, deviceId)

    private fun ensureP2p(hostId: String, descriptor: P2pDescriptor?, pin: String?, deviceId: String,
                          onFailure: (ProbeFailure) -> Unit = {}, forceP2pRestart: Boolean = false): HostEndpoint? {
        if (descriptor == null) return null
        var lastFailure = ProbeFailure(null, "未连通")
        if (pin != null) {
            val resolver = resolver(hostId, pin)
            p2pTunnel?.ensureStarted(descriptor, deviceId, forceRestart = forceP2pRestart) { endpoint ->
                resolver.find(hostId, listOf(endpoint), { lastFailure = it }) != null
            }?.let { return it }
        }
        onFailure(lastFailure)
        return null
    }

    private fun requireVerified(s: HostSession) {
        if (!recentlyVerified(s) && !resolver(s.hostId, s.tlsCertSha256).verifies(s.hostId, s.activeEndpoint)) {
            throw IOException("无法验证已配对的 PC Hub")
        }
    }

    private fun request(s: HostSession, path: String, payload: JsonObject? = null,
                        method: String = if (payload == null) "GET" else "POST"): ByteArray {
        requireVerified(s)
        return request(s.activeEndpoint, path, s.deviceToken, payload, method, pin = s.tlsCertSha256)
    }

    internal fun updateManifest(s: HostSession) = get(s, "app/update/manifest").asJsonObject

    internal fun updateDownload(s: HostSession): Call {
        requireVerified(s)
        val client = transport(s.activeEndpoint, s.tlsCertSha256).newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
            .apply {
                interceptors().add(0) { chain ->
                    invalidateOnFailure(s.activeEndpoint) {
                        chain.proceed(chain.request()).also { if (!it.isSuccessful) forget(s.activeEndpoint) }
                    }
                }
            }.build()
        return client.newCall(
            Request.Builder().url(s.activeEndpoint.origin + HUB_APK_PATH)
                .header("Authorization", "Bearer ${s.deviceToken}").build()
        )
    }

    override fun claim(qr: PairQr, deviceId: String, name: String, model: String): HostSession {
        fun requireFresh() {
            if (qr.expiresAt <= System.currentTimeMillis() - QrPairParser.CLOCK_SKEW_MS) {
                throw HubFailure(401, "配对码已过期，请在电脑上刷新。")
            }
        }
        val failures = mutableListOf<ProbeFailure>()
        val endpoint = resolve(qr.hostId, qr.endpoints, qr.tlsCertSha256, qr.p2p, deviceId,
            failures::add, ::requireFresh) ?: throw HubFailure(0,
            "无法连接电脑（${failures.joinToString("；") { it.summary() }}）。请确认电脑和手机在同一 Wi-Fi，检查防火墙或组网状态后重试。")
        return try {
            requireFresh()
            claimAt(endpoint, qr, deviceId, name, model)
        } catch (e: Exception) {
            forget(endpoint)
            if (endpoint.kind == EndpointKind.P2P) p2pTunnel?.stop()
            // The Hub may already have consumed this one-time code. Never replay the POST.
            if (e is IOException && e !is HubFailure) {
                val detail = ProbeFailure(endpoint, connectionReason(e)).summary()
                throw HubFailure(0, "提交配对码失败（$detail）。请检查网络，在电脑上刷新配对码后重试。")
            }
            throw e
        }
    }

    private fun claimAt(endpoint: HostEndpoint, qr: PairQr, deviceId: String, name: String, model: String): HostSession {
        val payload = JsonObject().apply {
            addProperty("pairToken", qr.pairToken)
            addProperty("deviceId", deviceId)
            addProperty("deviceName", name)
            addProperty("model", model)
        }
        val obj = JsonParser.parseString(request(endpoint, "pair/claim", payload = payload, pin = qr.tlsCertSha256)
            .decodeToString()).asJsonObject
        val info = obj.getAsJsonObject("hostInfo")
        val apollo = obj.getAsJsonObject("apolloHost")
        val advertisedPin = info.readTlsFingerprint()
        val advertisedP2p = info.getAsJsonObject("p2p")?.let(P2pDescriptor::fromJson)
        require(qr.tlsCertSha256 == null || advertisedPin == null || qr.tlsCertSha256 == advertisedPin)
        if (endpoint.kind == EndpointKind.P2P) {
            require(advertisedPin == qr.tlsCertSha256 && (advertisedP2p != null || qr.p2p != null))
        }
        require(info.string("hostId") == qr.hostId && info.number("companionPort") == qr.companionPort)
        require(apollo.number("apolloHttpPort") == qr.apolloHttpPort)
        val advertised = listOf(info, apollo).map { row ->
            val endpoints = row.getAsJsonArray("endpoints")?.let { HostEndpoint.fromArray(it, dropLegacyRemote = true) }.orEmpty()
            require(endpoint.kind == EndpointKind.P2P || endpoint in endpoints ||
                endpoint.scheme == "http" && endpoint.companionPort == qr.companionPort &&
                endpoint.apolloPort == qr.apolloHttpPort &&
                row.getAsJsonArray("ips").any { it.asString == endpoint.address })
            endpoints
        }
        return HostSession(qr.hostId, info.string("hostName"),
            (listOf(endpoint) + qr.endpoints + advertised.flatten()).filterNot { it.kind == EndpointKind.P2P }
                .distinct().take(32),
            endpoint, obj.string("deviceToken"), tlsCertSha256 = qr.tlsCertSha256 ?: advertisedPin,
            p2p = advertisedP2p ?: qr.p2p)
    }

    override fun submitPin(session: HostSession, pin: String, name: String) {
        require(pin.matches(Regex("[0-9]{4}")))
        val data = JsonObject().apply { addProperty("pin", pin); addProperty("deviceName", name) }
        val result = request(session, "pair/apollo-pin", data)
        if (!JsonParser.parseString(result.decodeToString()).asJsonObject.flag("apolloPaired")) {
            throw HubFailure(502, "Apollo 未接受 PIN，请检查 PC Hub 中的引擎状态。")
        }
    }

    private fun get(s: HostSession, path: String) = JsonParser.parseString(
        request(s, path).decodeToString()
    )
    private fun id(value: String) = value.also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,100}"))) }

    fun games(s: HostSession) = get(s, "games").asJsonArray.map {
        val row = it.asJsonObject
        LibraryGame(id(row.string("id")), row.string("name"), row.string("apolloAppName"),
            row.flag("useVirtualDisplay"), row.get("iconUrl")?.isJsonNull == false,
            row.get("defaultLayoutId")?.takeIf { it.isJsonPrimitive }?.asString,
            row.get("lastPlayedAt")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                ?.takeIf { it > 0 })
    }
    fun ping(s: HostSession): LanPing {
        requireVerified(s)
        val samples = DoubleArray(3) {
            val start = System.nanoTime()
            val response = JsonParser.parseString(request(s.activeEndpoint, "network/ping", s.deviceToken, pin = s.tlsCertSha256)
                .decodeToString()).asJsonObject
            require(response.flag("ok") && response.get("serverTimeMs")?.asJsonPrimitive?.isNumber == true)
            (System.nanoTime() - start) / 1_000_000.0
        }
        samples.sort()
        return LanPing(samples[1], samples[2] - samples[0])
    }

    fun hostTelemetry(s: HostSession): HostTelemetry {
        val data = get(s, "host/telemetry").asJsonObject
        val gpu = data.get("gpu")?.takeIf { it.isJsonObject }?.asJsonObject
        val name = gpu?.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.trim()?.take(100)?.takeIf { it.isNotBlank() }
        val temp = gpu?.get("tempC")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asInt?.takeIf { it in -20..150 }
        val link = data.get("p2pLink")?.takeIf { it.isJsonObject }?.asJsonObject?.let { row ->
            fun text(key: String) = row.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            fun metric(key: String, limit: Double) = row.get(key)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asDouble?.takeIf { it.isFinite() && it in 0.0..limit }
            val mode = when (text("mode")) {
                "direct" -> P2pLinkMode.DIRECT
                "relay" -> P2pLinkMode.RELAY
                else -> P2pLinkMode.UNKNOWN
            }
            val proto = text("tunnelProto")?.takeIf { it.matches(Regex("[a-z0-9,_-]{1,24}")) }
            P2pLinkQuality(mode, metric("latencyMs", 60_000.0), metric("lossPct", 100.0), proto,
                optionalBool(row, "ipv6") == true || proto?.contains('6') == true)
        }
        return HostTelemetry(name, temp, link)
    }

    fun icon(s: HostSession, gameId: String) = request(s, "games/${id(gameId)}/icon")
    fun layout(s: HostSession, gameId: String): JsonObject = get(s, "layouts/${id(gameId)}").asJsonObject
    fun putLayout(s: HostSession, gameId: String, value: JsonObject): JsonObject {
        val response = request(s, "layouts/${id(gameId)}", value, "PUT")
        return JsonParser.parseString(response.decodeToString()).asJsonObject
    }
    fun deleteLayout(s: HostSession, gameId: String, updatedAt: Long) {
        require(updatedAt >= 0)
        request(s, "layouts/${id(gameId)}?updatedAt=$updatedAt", method = "DELETE")
    }
    fun presets(s: HostSession) = QualityPreset.fromHub(get(s, "presets/devices").asJsonArray)
    fun doctor(s: HostSession) = get(s, "doctor").asJsonObject.getAsJsonArray("checks").map {
        with(it.asJsonObject) { Check(string("id"), string("status"), string("summary")) }
    }

    @JvmOverloads fun stopStream(s: HostSession, gameId: String? = null): Boolean {
        val body = JsonObject().apply { gameId?.let { addProperty("gameId", id(it)) } }
        val response = request(s, "stream/stop", body, "POST")
        return JsonParser.parseString(response.decodeToString()).asJsonObject.flag("stopped")
    }

    fun prepareStream(s: HostSession, gameId: String, width: Int, height: Int, fps: Int): Boolean {
        val body = JsonObject().apply {
            addProperty("gameId", id(gameId))
            addProperty("width", width)
            addProperty("height", height)
            addProperty("fps", fps)
        }
        val raw = request(s, "stream/prepare", body)
        return JsonParser.parseString(raw.decodeToString()).asJsonObject.flag("applied")
    }

    fun displayTopology(s: HostSession): String {
        val obj = get(s, "display/topology").asJsonObject
        return when (obj.string("topology")) {
            "extended" -> "独立扩展屏运行中 · ${obj.number("virtualDisplayWidth")}×${obj.number("virtualDisplayHeight")} @ ${obj.number("virtualDisplayHz")}Hz"
            "cloned" -> "当前为双屏镜像 · 点此修复独立屏"
            "virtual_only" -> "仅虚拟屏运行中"
            "single_physical" -> "仅电脑屏运行中"
            else -> "屏幕状态未知"
        }
    }

    fun ensureIsolated(s: HostSession, gameId: String): Boolean {
        val body = JsonObject().apply { addProperty("gameId", id(gameId)) }
        val raw = request(s, "display/ensure-isolated", body, "POST")
        return JsonParser.parseString(raw.decodeToString()).asJsonObject.flag("ok")
    }

    fun focusGame(s: HostSession, gameId: String): Boolean {
        val cleanId = id(gameId)
        val raw = request(s, "games/$cleanId/focus", JsonObject(), "POST")
        return JsonParser.parseString(raw.decodeToString()).asJsonObject.flag("focused")
    }

    private fun optionalBool(obj: JsonObject, key: String): Boolean? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    private fun parseRect(obj: JsonObject): WindowRect? = runCatching {
        val r = obj.getAsJsonObject("windowRect") ?: return null
        fun edge(key: String) = r.get(key).asJsonPrimitive.run { require(isNumber); asFloat }
        WindowRect(edge("left"), edge("top"), edge("right"), edge("bottom"),
            r.number("clientWidth"), r.number("clientHeight"), r.number("monitorWidth"),
            r.number("monitorHeight"), r.flag("fullscreen"))
    }.getOrNull()

    fun gameStatus(s: HostSession, gameId: String, launching: Boolean = false): GameWindowStatus {
        val cleanId = id(gameId)
        val obj = get(s, "games/$cleanId/status" + if (launching) "?launching=1" else "").asJsonObject
        require(obj.get("probeFailed")?.asBoolean != true && obj.string("gameId") == cleanId)
        val stage = obj.string("stage")
        require(stage in setOf("idle", "launching", "ready"))
        val checked = obj.get("checkedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        return GameWindowStatus(
            gameId = id(obj.string("gameId")),
            running = obj.flag("running"),
            windowReady = obj.flag("windowReady"),
            stage = stage,
            checkedAt = checked,
            windowRect = if (obj.flag("running")) parseRect(obj) else null,
            foregroundMatch = optionalBool(obj, "foregroundMatch"),
            occluded = optionalBool(obj, "occluded"),
            virtualDisplayActive = optionalBool(obj, "virtualDisplayActive"),
        )
    }
}
