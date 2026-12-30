package com.gameconnector.companion

import android.content.Context
import android.content.Intent
import com.gameconnector.display.DisplayAspectMode
import com.gameconnector.display.ResolvedStreamSpec
import com.gameconnector.display.StreamProfile
import com.limelight.Game
import com.limelight.binding.PlatformBinding
import com.limelight.computers.ComputerDatabaseManager
import com.limelight.computers.IdentityManager
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvHTTP
import com.limelight.nvstream.http.PairingManager
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Called only on the IO dispatcher. Never keep the Game or Home activity alive. */
class ArtemisBridge(private val context: Context) : ApolloPairing {
    private val identity by lazy { IdentityManager(context).uniqueId }
    private fun HostSession.address() =
        ComputerDetails.AddressTuple(activeEndpoint.address, activeEndpoint.apolloPort)
    private val HostSession.isP2p get() = activeEndpoint.kind == EndpointKind.P2P
    private fun HostSession.http(cert: X509Certificate? = null) =
        NvHTTP(address(), if (isP2p) 47984 else 0, identity, cert, PlatformBinding.getCryptoProvider(context))

    private fun <T> database(block: (ComputerDatabaseManager) -> T): T {
        val db = ComputerDatabaseManager(context)
        return try { block(db) } finally { db.close() }
    }

    override fun bind(host: HostSession, sendPin: (String) -> Unit): String {
        val initial = host.http()
        val info = initial.getServerInfo(true)
        val details = initial.getComputerDetails(info)
        val old = database { it.getComputerByUUID(details.uuid) }
        val cert = old?.serverCert
        val trusted = cert?.let { host.http(it).getComputerDetails(true) }
        val pairedCert = if (trusted?.uuid == details.uuid && trusted.pairState == PairingManager.PairState.PAIRED) {
            requireNotNull(cert)
        } else {
            pair(initial, info, sendPin)
        }
        val verified = host.http(pairedCert).getComputerDetails(true)
        check(verified.uuid == details.uuid && verified.pairState == PairingManager.PairState.PAIRED)
        val entry = old ?: ComputerDetails()
        entry.update(verified)
        entry.manualAddress = host.address()
        entry.activeAddress = host.address()
        entry.serverCert = pairedCert
        check(database { it.updateComputer(entry) })
        return entry.uuid
    }

    private fun pair(http: NvHTTP, info: String, sendPin: (String) -> Unit): X509Certificate {
        val manager = http.pairingManager
        val pin = PairingManager.generatePinString()
        val executor = Executors.newSingleThreadScheduledExecutor()
        val sent = AtomicBoolean()
        val error = AtomicReference<Exception?>()
        val accepted = java.util.concurrent.CompletableFuture<Unit>()
        // Artemis blocks in getservercert until Apollo receives the PIN. Start exactly once
        // after OkHttp writes that request, never on receipt of its response.
        http.setAutomaticPinListener(object : EventListener() {
            override fun requestHeadersEnd(call: Call, request: Request) {
                if (!sent.compareAndSet(false, true)) return
                executor.schedule({
                    if (call.isCanceled()) return@schedule
                    try {
                        sendPin(pin)
                        accepted.complete(Unit)
                    } catch (e: Exception) {
                        error.set(e)
                        accepted.completeExceptionally(e)
                        call.cancel()
                    }
                }, 250, TimeUnit.MILLISECONDS)
            }
        })
        try {
            check(manager.pair(info, pin, null) == PairingManager.PairState.PAIRED)
            accepted.get(13, TimeUnit.SECONDS)
            return requireNotNull(manager.pairedCert)
        } catch (e: Exception) {
            throw error.get() ?: e
        } finally {
            http.setAutomaticPinListener(null)
            executor.shutdownNow()
        }
    }

    fun stream(
        host: HostSession,
        game: LibraryGame,
        quality: ResolvedStreamSpec,
        aspect: DisplayAspectMode,
        p2pMode: P2pLinkMode = P2pLinkMode.UNKNOWN,
        p2pIpv6: Boolean = false,
    ): Intent {
        val uuid = requireNotNull(host.apolloId)
        val cert = database { it.getComputerByUUID(uuid) }?.serverCert
            ?: throw HubFailure(0, "找不到 Apollo 证书，请重新绑定。")
        val http = host.http(cert)
        val pc = http.getComputerDetails(true)
        if (pc.uuid != uuid || pc.pairState != PairingManager.PairState.PAIRED)
            throw HubFailure(0, "Apollo 授权已改变，请重新绑定。")
        val app = http.getAppByName(game.apolloAppName)
            ?: throw HubFailure(404, "Apollo 中没有这款游戏，请先在 PC Hub 同步游戏库。")
        return Intent(context, com.gameconnector.ui.ConnectorGameActivity::class.java).apply {
            putExtra("gc.hostId", host.hostId)
            putExtra("gc.gameId", game.id)
            putExtra("gc.gameName", game.name)
            putExtra("gc.hasIcon", game.hasIcon)
            putExtra("gc.defaultLayout", game.defaultLayoutId)
            StreamProfile.attachEndpoint(this, host.activeEndpoint, pc.httpsPort, p2pMode, p2pIpv6)
            putExtra(Game.EXTRA_UNIQUEID, identity)
            putExtra(Game.EXTRA_PC_UUID, pc.uuid)
            putExtra(Game.EXTRA_PC_NAME, pc.name)
            putExtra(Game.EXTRA_SERVER_CERT, cert.encoded)
            putStringArrayListExtra(Game.EXTRA_SERVER_COMMANDS, ArrayList(pc.serverCommands.orEmpty()))
            putExtra(Game.EXTRA_APP_ID, app.appId)
            putExtra(Game.EXTRA_APP_UUID, app.appUUID)
            putExtra(Game.EXTRA_APP_NAME, app.appName)
            putExtra(Game.EXTRA_APP_HDR, app.isHdrSupported)
            putExtra(Game.EXTRA_VDISPLAY, game.virtualDisplay)
            StreamProfile.attach(this, quality, aspect)
        }
    }
}
