package com.gameconnector.companion

import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okio.ByteString.Companion.decodeBase64
import java.io.StringReader

// Tokens must not appear in generated toString(), exceptions, activity extras or logs.
class PairQr(val hostId: String, val hostName: String, val ips: List<String>,
             val companionPort: Int, val apolloHttpPort: Int, val pairToken: String, val expiresAt: Long,
             val endpoints: List<HostEndpoint> = ips.mapNotNull { HostEndpoint.legacy(it, companionPort, apolloHttpPort) },
             val tlsCertSha256: String? = null, val p2p: P2pDescriptor? = null)

internal fun JsonObject.string(key: String) = get(key).asJsonPrimitive.run {
    require(isString && asString.isNotBlank()); asString
}
internal fun JsonObject.number(key: String) = get(key).asJsonPrimitive.run {
    require(isNumber); asString.toInt()
}
internal fun JsonObject.readTlsFingerprint(): String? =
    if (!has("tlsCertSha256")) null else string("tlsCertSha256").also {
        require(QrPairParser.token.matches(it))
    }

internal fun JsonObject.flag(key: String) = get(key).asJsonPrimitive.run {
    require(isBoolean); asBoolean
}

object QrPairParser {
    internal const val CLOCK_SKEW_MS = 300_000L
    private const val PREFIX = "gc://pair?d="
    private val hostPattern = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
    internal val token = Regex("[a-f0-9]{64}")
    private val fields = setOf("v", "hostId", "hostName", "ips", "companionPort", "apolloHttpPort", "pairToken", "expiresAt")

    private val label = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
    private val numeric = Regex("(?i)(?:[0-9]+|0x[0-9a-f]+)")
    private val hextet = Regex("[0-9a-fA-F]{1,4}")

    // Parse only literals in 2000::/3. Never resolve user-supplied text through DNS.
    fun globalIpv6(host: String): Boolean {
        if (host.length !in 6..45 || host[0] !in '2'..'3' || host.indexOf(':') != 4) return false
        val literal = if ('.' in host) {
            if (ipv4(host.substringAfterLast(':')) == null) return false
            host.substringBeforeLast(':') + ":0:0"
        } else host
        val halves = literal.split("::")
        if (halves.size > 2) return false
        val groups = halves.filter { it.isNotEmpty() }.flatMap { it.split(':') }
        return groups.all(hextet::matches) && (if (halves.size == 1) groups.size == 8 else groups.size < 8)
    }

    internal fun ipv4(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        return parts.map { part ->
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255 || value.toString() != part) return null
            value
        }
    }

    fun validHost(host: String): Boolean {
        if (host.length !in 1..253) return false
        ipv4(host)?.let { return it[0] in 1..223 && it[0] != 127 && !(it[0] == 169 && it[1] == 254) }
        val labels = host.split('.')
        return !host.equals("localhost", ignoreCase = true) &&
            !labels.last().equals("localhost", ignoreCase = true) &&
            !numeric.matches(labels.last()) && labels.all(label::matches)
    }

    fun lan(ip: String): Boolean = ipv4(ip)?.let {
        it[0] == 10 || it[0] == 192 && it[1] == 168 || it[0] == 172 && it[1] in 16..31
    } ?: false

    internal fun vpn(ip: String): Boolean = ipv4(ip)?.let { it[0] == 100 && it[1] in 64..127 } ?: false

    private fun readEndpoints(reader: JsonReader): JsonArray = JsonArray().apply {
        reader.beginArray()
        while (reader.hasNext()) {
            require(size() < 32)
            add(readObject(reader))
        }
        reader.endArray()
    }

    private fun readObject(reader: JsonReader) = JsonObject().apply {
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(!has(key))
            add(key, JsonParser.parseReader(reader))
        }
        reader.endObject()
    }

    fun parse(input: String, now: Long = System.currentTimeMillis()): PairQr {
        val qr = try {
            require(input.length in 1..8192)
            val raw = input.trim()
            val json = if (raw.startsWith(PREFIX)) {
                val encoded = raw.removePrefix(PREFIX)
                require(encoded.matches(Regex("[a-zA-Z0-9_-]+")))
                val bytes = requireNotNull(encoded.decodeBase64())
                require(bytes.base64Url().trimEnd('=') == encoded)
                bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
            } else raw
            val obj = JsonObject()
            JsonReader(StringReader(json)).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require((key in fields || key in setOf("endpoints", "tlsCertSha256", "p2p")) && !obj.has(key))
                    obj.add(key, when (key) {
                        "endpoints" -> readEndpoints(reader)
                        "p2p" -> readObject(reader)
                        else -> JsonParser.parseReader(reader)
                    })
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            require(obj.keySet().containsAll(fields) && obj.number("v") == 1)
            val ips = obj.getAsJsonArray("ips").map {
                require(it.asJsonPrimitive.isString && ipv4(it.asString) != null && validHost(it.asString)); it.asString
            }
            require(ips.size <= 32 && ips.distinct().size == ips.size)
            val port = obj.number("companionPort")
            val apolloPort = obj.number("apolloHttpPort")
            val advertised = obj.getAsJsonArray("endpoints")?.let { HostEndpoint.fromArray(it) }.orEmpty()
            val endpoints = (advertised + ips.filter { ip -> advertised.none { it.address == ip } }
                .mapNotNull { HostEndpoint.legacy(it, port, apolloPort) }).sortedBy { it.kind }
            val pin = obj.readTlsFingerprint()
            val p2p = obj.getAsJsonObject("p2p")?.let(P2pDescriptor::fromJson)
            require(endpoints.isNotEmpty() || (p2p != null && pin != null))
            val expiry = obj["expiresAt"].asJsonPrimitive
            require(expiry.isNumber)
            PairQr(obj.string("hostId"), obj.string("hostName"), ips, port,
                apolloPort, obj.string("pairToken"), expiry.asString.toLong(), endpoints, pin, p2p).also {
                require(hostPattern.matches(it.hostId) && it.hostName.length <= 255)
                require(it.companionPort in 1..65535 && it.apolloHttpPort in 1..65535)
                require(token.matches(it.pairToken))
            }
        } catch (_: Exception) {
            throw IllegalArgumentException("配对码无效。请扫描 PC Hub 的配对二维码。")
        }
        require(qr.expiresAt > now - CLOCK_SKEW_MS) { "配对码已过期，请在电脑上刷新。" }
        require(qr.expiresAt <= now + 120_000L + CLOCK_SKEW_MS) { "有效期异常，请检查手机与电脑时间。" }
        return qr
    }
}
