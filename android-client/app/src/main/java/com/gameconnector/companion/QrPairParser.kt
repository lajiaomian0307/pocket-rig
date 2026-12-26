package com.gameconnector.companion

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okio.ByteString.Companion.decodeBase64
import java.io.StringReader

// Tokens must not appear in generated toString(), exceptions, activity extras or logs.
class PairQr(val hostId: String, val hostName: String, val ips: List<String>,
             val companionPort: Int, val apolloHttpPort: Int, val pairToken: String, val expiresAt: Long)

internal fun JsonObject.string(key: String) = get(key).asJsonPrimitive.run {
    require(isString && asString.isNotBlank()); asString
}
internal fun JsonObject.number(key: String) = get(key).asJsonPrimitive.run {
    require(isNumber); asString.toInt()
}
internal fun JsonObject.flag(key: String) = get(key).asJsonPrimitive.run {
    require(isBoolean); asBoolean
}

object QrPairParser {
    private const val PREFIX = "gc://pair?d="
    private val hostPattern = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
    internal val token = Regex("[a-f0-9]{64}")
    private val fields = setOf("v", "hostId", "hostName", "ips", "companionPort", "apolloHttpPort", "pairToken", "expiresAt")

    fun lan(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return false
        return parts[0] == "10" || parts[0] == "192" && parts[1] == "168" ||
            parts[0] == "172" && parts[1].toInt() in 16..31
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
                    require(key in fields && !obj.has(key))
                    obj.add(key, JsonParser.parseReader(reader))
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            require(obj.keySet() == fields && obj.number("v") == 1)
            val ips = obj.getAsJsonArray("ips").map {
                require(it.asJsonPrimitive.isString && lan(it.asString)); it.asString
            }
            require(ips.size in 1..32 && ips.distinct().size == ips.size)
            val expiry = obj["expiresAt"].asJsonPrimitive
            require(expiry.isNumber)
            PairQr(obj.string("hostId"), obj.string("hostName"), ips, obj.number("companionPort"),
                obj.number("apolloHttpPort"), obj.string("pairToken"), expiry.asString.toLong()).also {
                require(hostPattern.matches(it.hostId) && it.hostName.length <= 255)
                require(it.companionPort in 1..65535 && it.apolloHttpPort in 1..65535)
                require(token.matches(it.pairToken))
            }
        } catch (_: Exception) {
            throw IllegalArgumentException("配对码无效。请扫描 PC Hub 的配对二维码，并确认电脑已连接局域网。")
        }
        require(qr.expiresAt > now) { "配对码已过期，请在电脑上刷新。" }
        require(qr.expiresAt <= now + 120_000) { "有效期异常，请检查手机与电脑时间。" }
        return qr
    }
}
