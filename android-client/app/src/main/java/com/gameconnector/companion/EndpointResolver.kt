package com.gameconnector.companion

import java.io.IOException

class EndpointResolver(private val probe: (HostEndpoint, Long) -> String) {
    fun resolve(session: HostSession): HostEndpoint =
        find(session.hostId, listOf(session.activeEndpoint) + session.endpoints.sortedBy { it.kind })
            ?: throw IOException("无法连接已配对的 PC Hub")

    internal fun find(hostId: String, candidates: List<HostEndpoint>): HostEndpoint? =
        candidates.distinct().firstOrNull { verifies(hostId, it) }

    internal fun verifies(hostId: String, endpoint: HostEndpoint): Boolean {
        val timeoutMs = when (endpoint.kind) {
            EndpointKind.LAN -> 1500L
            EndpointKind.VPN -> 2500L
            EndpointKind.P2P -> 1500L
            EndpointKind.REMOTE -> 4000L
        }
        return runCatching { probe(endpoint, timeoutMs) == hostId }.getOrDefault(false)
    }
}
