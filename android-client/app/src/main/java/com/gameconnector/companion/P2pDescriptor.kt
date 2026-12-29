package com.gameconnector.companion

import com.google.gson.JsonArray
import com.google.gson.JsonObject

class P2pDescriptor(
    val provider: String,
    val networkName: String,
    val networkSecret: String,
    val hostIp: String = "10.126.127.1",
    val companionPort: Int,
    val apolloPort: Int,
    peers: List<String>,
) {
    val peers: List<String>

    init {
        require(provider == "easytier")
        require(networkPattern.matches(networkName) && QrPairParser.token.matches(networkSecret))
        require(QrPairParser.ipv4(hostIp) != null && QrPairParser.validHost(hostIp))
        require(companionPort in 1..65535 && apolloPort in 1..65535)
        require(peers.size in 1..8)
        this.peers = peers.map(::normalizePeer)
        require(this.peers.distinct().size == peers.size)
    }

    fun copy(provider: String = this.provider, networkName: String = this.networkName,
             networkSecret: String = this.networkSecret, hostIp: String = this.hostIp,
             companionPort: Int = this.companionPort, apolloPort: Int = this.apolloPort,
             peers: List<String> = this.peers) =
        P2pDescriptor(provider, networkName, networkSecret, hostIp, companionPort, apolloPort, peers)

    override fun equals(other: Any?) = other is P2pDescriptor && provider == other.provider &&
        networkName == other.networkName && networkSecret == other.networkSecret && hostIp == other.hostIp &&
        companionPort == other.companionPort && apolloPort == other.apolloPort && peers == other.peers

    override fun hashCode() = java.util.Objects.hash(provider, networkName, networkSecret, hostIp,
        companionPort, apolloPort, peers)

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
        private val peerPattern = Regex("(tcp|udp|wss?)://([A-Za-z0-9.-]{1,253})(?::([0-9]{1,5}))?(/[A-Za-z0-9._~/-]{0,128})?")
        private val dotSegment = Regex("/[.](?=/|$)")

        private fun normalizePeer(peer: String): String {
            val (scheme, address, portText, path) = requireNotNull(peerPattern.matchEntire(peer)).destructured
            val host = address.lowercase().removeSuffix(".")
            require(QrPairParser.validHost(host) && !QrPairParser.lan(host) && !QrPairParser.vpn(host))
            require(host.substringAfterLast('.') != "0x")
            if (scheme == "tcp" || scheme == "udp") require(portText.isNotEmpty() && path.isEmpty())
            require(".." !in path && "//" !in path)
            val port = portText.toIntOrNull() ?: if (scheme == "wss") 443 else 80
            require(port in 1..65535)
            val cleanPath = path.replace(dotSegment, "").takeUnless { it == "/" }.orEmpty()
            return "$scheme://$host:$port$cleanPath"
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
