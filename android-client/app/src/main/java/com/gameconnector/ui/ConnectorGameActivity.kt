package com.gameconnector.ui

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.DeviceCredentialStore
import com.gameconnector.companion.EmbeddedP2pTunnel
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.NetworkMonitor
import com.gameconnector.companion.P2pLinkMode
import com.gameconnector.companion.Sessions
import com.gameconnector.display.DeviceCapabilities
import com.gameconnector.display.StreamProfile
import com.gameconnector.display.badgeLabel
import com.limelight.Game
import com.limelight.binding.PlatformBinding
import com.limelight.computers.IdentityManager
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvHTTP
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.function.Consumer

/** Keep this stream in the task while the phone is locked or another app is in front. */
class ConnectorGameActivity : Game() {
    private val sessions by lazy { DeviceCredentialStore(applicationContext) }
    private val api by lazy { CompanionClient(p2pTunnel = EmbeddedP2pTunnel.shared(applicationContext)) }
    private var networkChanged = false
    private val monitor by lazy { NetworkMonitor(applicationContext) { networkChanged = true } }
    private var retry: Job? = null
    private var routeRefresh: Job? = null

    override fun onStart() {
        super.onStart()
        monitor.start()
        if (!StreamProfile.usesP2p(intent)) return
        val hostId = intent.getStringExtra("gc.hostId")
        routeRefresh = lifecycleScope.launch {
            while (isActive) {
                delay(10_000L)
                if (!isConnectorPlaying) continue
                val link = runCatching {
                    runInterruptible(Dispatchers.IO) {
                        val host = sessions.read()?.takeIf { it.hostId == hostId && it.activeEndpoint.kind == EndpointKind.P2P }
                        host?.let { api.hostTelemetry(it).p2pLink }
                    }
                }.getOrNull() ?: continue
                if (!isConnectorPlaying || link.mode == P2pLinkMode.UNKNOWN) continue
                StreamProfile.attachP2pLink(intent, link.mode, link.ipv6)
                updateConnectorRoute(link.badgeLabel(), link.mode == P2pLinkMode.RELAY)
            }
        }
    }

    override fun onStop() {
        monitor.stop()
        routeRefresh?.cancel()
        retry?.cancel()
        super.onStop()
    }

    override fun prepareConnectorRetry(ready: Consumer<Intent>, failed: Runnable) {
        if (retry?.isActive == true) return
        val original = Intent(intent)
        val restart = networkChanged || StreamProfile.usesP2p(original)
        val app = applicationContext
        retry = lifecycleScope.launch {
            val updated = runCatching {
                runInterruptible(Dispatchers.IO) {
                    val deviceId = IdentityManager(app).uniqueId
                    rerouteStream(original, sessions, api, deviceId, DeviceCapabilities.detect(app), restart) { endpoint ->
                        val address = ComputerDetails.AddressTuple(endpoint.address, endpoint.apolloPort)
                        val http = NvHTTP(address, 0, deviceId, null, PlatformBinding.getCryptoProvider(app))
                        http.getHttpsPort(http.getServerInfo(false))
                    }
                }
            }.getOrNull()
            ensureActive()
            if (isFinishing || isDestroyed) return@launch
            if (updated == null) failed.run() else ready.accept(updated)
        }
    }
}

// IO only. Never carry an old loopback forward or use a replacement pairing for this game.
internal fun rerouteStream(
    original: Intent, sessions: Sessions, api: CompanionClient, deviceId: String,
    device: DeviceCapabilities, forceP2pRestart: Boolean, queryHttpsPort: (HostEndpoint) -> Int,
): Intent {
    val saved = requireNotNull(sessions.read())
    require(saved.hostId == original.getStringExtra("gc.hostId"))
    original.getStringExtra(Game.EXTRA_PC_UUID)?.let { require(it == saved.apolloId) }
    val host = api.connect(saved, deviceId, forceP2pRestart)
    sessions.save(host)
    val endpoint = host.activeEndpoint
    val telemetry = runCatching { api.hostTelemetry(host) }.getOrNull()
    val link = telemetry?.p2pLink?.takeIf { endpoint.kind == EndpointKind.P2P }
    val ping = if (!StreamProfile.isRemoteEndpoint(original) && endpoint.kind == EndpointKind.IPV6)
        runCatching { api.ping(host) }.getOrNull() else null
    val httpsPort = if (endpoint.kind == EndpointKind.P2P) 47984 else
        runCatching { queryHttpsPort(endpoint) }.getOrNull()?.takeIf { it in 1..65535 }
            ?: original.getIntExtra(Game.EXTRA_HTTPS_PORT, 0)
    val updated = StreamProfile.applyReconnectedEndpoint(original, endpoint, httpsPort, device,
        link?.mode ?: P2pLinkMode.UNKNOWN, link?.ipv6 == true,
        link?.latencyMs ?: ping?.medianMs, ping?.jitterMs, link?.lossPct)
    val before = StreamProfile.quality(original)
    val after = StreamProfile.quality(updated)
    val gameId = original.getStringExtra("gc.gameId")
    if (gameId != null && after != null && (before == null || (0..2).any { before[it] != after[it] })) {
        runCatching { api.prepareStream(host, gameId, after[0], after[1], after[2]) }
    }
    return updated
}
