package com.gameconnector.companion

import com.gameconnector.display.WindowRect
import com.gameconnector.display.QualityPreset
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

class HostSession(val hostId: String, val name: String, val ip: String, val port: Int,
                  val apolloPort: Int, val deviceToken: String, val apolloId: String? = null) {
    init {
        require(QrPairParser.lan(ip) && port in 1..65535 && apolloPort in 1..65535)
        require(QrPairParser.token.matches(deviceToken))
    }
    fun bound(id: String) = HostSession(hostId, name, ip, port, apolloPort, deviceToken, id)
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
data class HostTelemetry(val gpuName: String?, val gpuTempC: Int?)

class HubFailure(val code: Int, message: String) : IOException(message)

interface PairApi {
    fun claim(qr: PairQr, deviceId: String, name: String, model: String): HostSession
    fun submitPin(session: HostSession, pin: String, name: String)
}

// Only send a credential to the LAN IP and port chosen during claim. Never follow redirects
// or use arbitrary icon URLs / mDNS records as authenticated endpoints.
class CompanionClient(transport: OkHttpClient = OkHttpClient()) : PairApi {
    private val http = transport.newBuilder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).connectTimeout(2, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS).build()

    private fun request(ip: String, port: Int, path: String, token: String? = null,
                        payload: JsonObject? = null, method: String = if (payload == null) "GET" else "POST"): ByteArray {
        require(QrPairParser.lan(ip) && port in 1..65535)
        val builder = Request.Builder().url("http://$ip:$port/api/v1/$path")
        if (token != null) builder.header("Authorization", "Bearer $token")
        builder.method(method, payload?.toString()?.toRequestBody("application/json".toMediaType()))
        val timeoutMs = when {
            path == "health" || path.substringBefore('?').endsWith("/status") -> 2500L
            path == "stream/prepare" -> 1800L
            path == "stream/stop" || path.endsWith("/focus") -> 3000L
            else -> null
        }
        val client = if (timeoutMs != null) http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build() else http
        return client.newCall(builder.build()).execute().use { response ->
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

    fun health(ip: String, port: Int): String {
        val obj = JsonParser.parseString(request(ip, port, "health").decodeToString()).asJsonObject
        require(obj.string("status") == "ok")
        return obj.string("hostId")
    }

    override fun claim(qr: PairQr, deviceId: String, name: String, model: String): HostSession {
        val ip = qr.ips.firstOrNull {
            if (System.currentTimeMillis() >= qr.expiresAt) throw HubFailure(401, "请刷新配对码。")
            runCatching { health(it, qr.companionPort) == qr.hostId }.getOrDefault(false)
        } ?: throw HubFailure(0, "未找到对应电脑。请确认处于同一局域网，并检查防火墙。")
        val payload = JsonObject().apply {
            addProperty("pairToken", qr.pairToken)
            addProperty("deviceId", deviceId)
            addProperty("deviceName", name)
            addProperty("model", model)
        }
        val obj = JsonParser.parseString(request(ip, qr.companionPort, "pair/claim", payload = payload)
            .decodeToString()).asJsonObject
        val info = obj.getAsJsonObject("hostInfo")
        val apollo = obj.getAsJsonObject("apolloHost")
        require(info.string("hostId") == qr.hostId && info.number("companionPort") == qr.companionPort)
        require(apollo.number("apolloHttpPort") == qr.apolloHttpPort)
        require(listOf(info, apollo).all { it.getAsJsonArray("ips").any { item -> item.asString == ip } })
        return HostSession(qr.hostId, info.string("hostName"), ip, qr.companionPort,
            qr.apolloHttpPort, obj.string("deviceToken"))
    }

    override fun submitPin(session: HostSession, pin: String, name: String) {
        require(pin.matches(Regex("[0-9]{4}")))
        val data = JsonObject().apply { addProperty("pin", pin); addProperty("deviceName", name) }
        val result = request(session.ip, session.port, "pair/apollo-pin", session.deviceToken, data)
        if (!JsonParser.parseString(result.decodeToString()).asJsonObject.flag("apolloPaired")) {
            throw HubFailure(502, "Apollo 未接受 PIN，请检查 PC Hub 中的引擎状态。")
        }
    }

    private fun get(s: HostSession, path: String) = JsonParser.parseString(
        request(s.ip, s.port, path, s.deviceToken).decodeToString()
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
        val samples = DoubleArray(3) {
            val start = System.nanoTime()
            val response = get(s, "network/ping").asJsonObject
            require(response.flag("ok") && response.get("serverTimeMs")?.asJsonPrimitive?.isNumber == true)
            (System.nanoTime() - start) / 1_000_000.0
        }
        samples.sort()
        return LanPing(samples[1], samples[2] - samples[0])
    }

    fun hostTelemetry(s: HostSession): HostTelemetry {
        val gpu = get(s, "host/telemetry").asJsonObject.get("gpu")?.takeIf { it.isJsonObject }?.asJsonObject
        val name = gpu?.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.trim()?.take(100)?.takeIf { it.isNotBlank() }
        val temp = gpu?.get("tempC")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asInt?.takeIf { it in -20..150 }
        return HostTelemetry(name, temp)
    }

    fun icon(s: HostSession, gameId: String) = request(s.ip, s.port, "games/${id(gameId)}/icon", s.deviceToken)
    fun layout(s: HostSession, gameId: String): JsonObject = get(s, "layouts/${id(gameId)}").asJsonObject
    fun putLayout(s: HostSession, gameId: String, value: JsonObject): JsonObject {
        val response = request(s.ip, s.port, "layouts/${id(gameId)}", s.deviceToken, value, "PUT")
        return JsonParser.parseString(response.decodeToString()).asJsonObject
    }
    fun deleteLayout(s: HostSession, gameId: String, updatedAt: Long) {
        require(updatedAt >= 0)
        request(s.ip, s.port, "layouts/${id(gameId)}?updatedAt=$updatedAt", s.deviceToken, method = "DELETE")
    }
    fun presets(s: HostSession) = QualityPreset.fromHub(get(s, "presets/devices").asJsonArray)
    fun doctor(s: HostSession) = get(s, "doctor").asJsonObject.getAsJsonArray("checks").map {
        with(it.asJsonObject) { Check(string("id"), string("status"), string("summary")) }
    }

    @JvmOverloads fun stopStream(s: HostSession, gameId: String? = null): Boolean {
        val body = JsonObject().apply { gameId?.let { addProperty("gameId", id(it)) } }
        val response = request(s.ip, s.port, "stream/stop", s.deviceToken, body, "POST")
        return JsonParser.parseString(response.decodeToString()).asJsonObject.flag("stopped")
    }

    fun prepareStream(s: HostSession, gameId: String, width: Int, height: Int, fps: Int): Boolean {
        val body = JsonObject().apply {
            addProperty("gameId", id(gameId))
            addProperty("width", width)
            addProperty("height", height)
            addProperty("fps", fps)
        }
        val raw = request(s.ip, s.port, "stream/prepare", s.deviceToken, body)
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
        val raw = request(s.ip, s.port, "display/ensure-isolated", s.deviceToken, body, "POST")
        return JsonParser.parseString(raw.decodeToString()).asJsonObject.flag("ok")
    }

    fun focusGame(s: HostSession, gameId: String): Boolean {
        val cleanId = id(gameId)
        val raw = request(s.ip, s.port, "games/$cleanId/focus", s.deviceToken, JsonObject(), "POST")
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
