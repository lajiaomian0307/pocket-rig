package com.gameconnector.companion

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.Locale

enum class EndpointKind { LAN, VPN, REMOTE }

data class HostEndpoint(
    val address: String,
    val companionPort: Int,
    val apolloPort: Int,
    val scheme: String,
    val kind: EndpointKind
) {
    init {
        require(QrPairParser.validHost(address) && companionPort in 1..65535 && apolloPort in 1..65535)
        require(scheme == "http" || scheme == "https")
    }

    internal val origin get() = "$scheme://$address:$companionPort"

    internal fun toJson() = JsonObject().apply {
        addProperty("address", address)
        addProperty("companionPort", companionPort)
        addProperty("apolloPort", apolloPort)
        addProperty("scheme", scheme)
        addProperty("kind", kind.name.lowercase(Locale.ROOT))
    }

    companion object {
        private val fields = setOf("address", "companionPort", "apolloPort", "scheme", "kind")

        internal fun fromJson(value: JsonObject): HostEndpoint {
            require(value.keySet() == fields)
            val kind = EndpointKind.entries.first { it.name.lowercase(Locale.ROOT) == value.string("kind") }
            return HostEndpoint(value.string("address").lowercase(Locale.ROOT), value.number("companionPort"),
                value.number("apolloPort"), value.string("scheme"), kind)
        }

        internal fun fromArray(array: JsonArray): List<HostEndpoint> {
            require(array.size() <= 32)
            val endpoints = array.map { fromJson(it.asJsonObject) }
            require(endpoints.distinct().size == endpoints.size)
            return endpoints
        }

        internal fun legacy(address: String, port: Int, apolloPort: Int): HostEndpoint {
            val kind = when {
                QrPairParser.lan(address) -> EndpointKind.LAN
                QrPairParser.vpn(address) -> EndpointKind.VPN
                else -> EndpointKind.REMOTE
            }
            return HostEndpoint(address, port, apolloPort, "http", kind)
        }
    }
}
