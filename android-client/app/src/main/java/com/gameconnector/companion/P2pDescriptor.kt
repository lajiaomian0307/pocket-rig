package com.gameconnector.companion

import com.google.gson.JsonArray
import com.google.gson.JsonObject

data class P2pDescriptor(
    val provider: String,
    val networkName: String,
    val networkSecret: String,
    val hostIp: String = "10.126.127.1",
    val companionPort: Int,
    val apolloPort: Int,
    val peers: List<String>,
) {
    init {
        require(provider == "easytier")
        require(networkPattern.matches(networkName) && QrPairParser.token.matches(networkSecret))
        require(QrPairParser.ipv4(hostIp) != null && QrPairParser.validHost(hostIp))
        require(companionPort in 1..65535 && apolloPort in 1..65535)
        require(peers.size in 1..4 && peers.all(::validPeer))
    }

    override fun toString(): String = "P2pDescriptor(provider=$provider, networkSecret=[redacted])"

    fun toJson() = JsonObject().apply {
        addProperty("provider", provider)
        addProperty("networkName", networkName)
        addProperty("networkSecret", networkSecret)
        addProperty("hostIp", hostIp)
        addProperty("companionPort", companionPort)
        addProperty("apolloPort", apolloPort)
        add("peers", JsonArray().apply { peers.forEach { add(it) } })
    }

    companion object {
        private val fields = setOf("provider", "networkName", "networkSecret", "hostIp",
            "companionPort", "apolloPort", "peers")
        private val networkPattern = Regex("pr-[a-f0-9]{16,32}")
        private val peerPattern = Regex("(tcp|udp|wss?)://([A-Za-z0-9._-]{1,253}):([0-9]{1,5})")

        private fun validPeer(peer: String): Boolean {
            val match = peerPattern.matchEntire(peer) ?: return false
            val host = match.groupValues[2].removeSuffix(".")
            return match.groupValues[3].toInt() in 1..65535 &&
                QrPairParser.validHost(host) && !QrPairParser.lan(host)
        }

        fun fromJson(value: JsonObject): P2pDescriptor = try {
            require(value.keySet() == fields)
            P2pDescriptor(value.string("provider"), value.string("networkName"),
                value.string("networkSecret"), value.string("hostIp"), value.number("companionPort"),
                value.number("apolloPort"), value.getAsJsonArray("peers").map {
                    require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                    it.asString
                })
        } catch (_: RuntimeException) {
            throw IllegalArgumentException("Invalid P2P descriptor")
        }
    }
}
