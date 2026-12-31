package com.gameconnector.companion

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

// Only fixed labels reach the UI. Exception text may contain URLs, tokens or tunnel arguments.
internal fun connectionReason(error: Throwable): String {
    val causes = generateSequence(error) { it.cause }.take(6).toList()
    return when {
        causes.any { it is InterruptedIOException || it is TimeoutException } -> "超时"
        causes.any { it is UnknownHostException } -> "无法解析地址"
        causes.any { it is SSLException || it is CertificateException } -> "TLS 证书不匹配"
        causes.any { it is NoRouteToHostException } -> "网络不可达"
        causes.any { it is ConnectException } -> "连接被拒绝"
        error is HubFailure -> "HTTP ${error.code}"
        else -> "网络不可达"
    }
}

internal data class ProbeFailure(val endpoint: HostEndpoint?, val reason: String) {
    fun summary(): String {
        val route = endpoint ?: return "内置 P2P 未连通"
        val label = when (route.kind) {
            EndpointKind.LAN -> "局域网"
            EndpointKind.IPV6 -> "原生 IPv6"
            EndpointKind.VPN -> "VPN"
            EndpointKind.REMOTE -> "远程"
            EndpointKind.P2P -> return "内置 P2P 未连通（$reason）"
        }
        return "$label ${route.origin.substringAfter("://")} $reason"
    }
}

class EndpointResolver(private val probe: (HostEndpoint, Long) -> String) {
    private fun timeoutMs(kind: EndpointKind) = when (kind) {
        EndpointKind.LAN -> 2000L
        EndpointKind.IPV6 -> 1800L
        EndpointKind.VPN -> 4500L
        EndpointKind.P2P -> 3500L
        EndpointKind.REMOTE -> 5000L
    }

    fun resolve(session: HostSession): HostEndpoint =
        find(session.hostId, listOf(session.activeEndpoint) + session.endpoints.sortedBy { it.kind })
            ?: throw IOException("无法连接已配对的 PC Hub")

    // Preserve the caller's tier order. Only the winning endpoint may receive credentials.
    internal fun find(hostId: String, candidates: List<HostEndpoint>,
                      onFailure: (ProbeFailure) -> Unit = {}, beforeTier: () -> Unit = {}): HostEndpoint? {
        for ((kind, tier) in candidates.distinct().groupBy { it.kind }) {
            beforeTier()
            val results = ExecutorCompletionService<Pair<HostEndpoint, String?>>(probeExecutor)
            // A blocked DNS lookup may outlive OkHttp's timeout. Bound the whole tier as well.
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs(kind))
            val tasks = tier.map { endpoint ->
                results.submit { endpoint to failure(hostId, endpoint) }
            }
            try {
                val failures = mutableMapOf<HostEndpoint, String>()
                while (failures.size < tasks.size) {
                    val result = results.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: break
                    val (endpoint, reason) = result.get()
                    if (reason == null) return endpoint
                    failures[endpoint] = reason
                }
                tier.forEach { onFailure(ProbeFailure(it, failures[it] ?: "超时")) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } finally {
                tasks.forEach { it.cancel(true) }
            }
        }
        return null
    }

    internal fun verifies(hostId: String, endpoint: HostEndpoint) = failure(hostId, endpoint) == null

    private fun failure(hostId: String, endpoint: HostEndpoint): String? = try {
        if (probe(endpoint, timeoutMs(endpoint.kind)) == hostId) null else "主机不匹配"
    } catch (e: Exception) {
        connectionReason(e)
    }

    private companion object {
        // Keep probes schedulable even when callers are waiting on Dispatchers.IO.
        val probeExecutor = Dispatchers.IO.limitedParallelism(64).asExecutor()
    }
}
