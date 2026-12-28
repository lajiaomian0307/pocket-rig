package com.gameconnector.ui

import androidx.lifecycle.lifecycleScope
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.DeviceCredentialStore
import com.gameconnector.companion.EmbeddedP2pTunnel
import com.gameconnector.display.StreamProfile
import com.limelight.Game
import com.limelight.computers.IdentityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keep this stream in the task while the phone is locked or another app is in front. */
class ConnectorGameActivity : Game() {
    private var retry: Job? = null

    override fun prepareConnectorRetry(ready: Runnable, failed: Runnable) {
        if (!StreamProfile.usesP2p(intent)) return ready.run()
        if (retry?.isActive == true) return
        val app = applicationContext
        val hostId = intent.getStringExtra("gc.hostId")
        retry = lifecycleScope.launch {
            val verified = withContext(Dispatchers.IO) {
                runCatching {
                    val host = DeviceCredentialStore(app).read() ?: return@runCatching false
                    val api = CompanionClient(p2pTunnel = EmbeddedP2pTunnel.shared(app))
                    host.hostId == hostId && api.reensureP2p(host, IdentityManager(app).uniqueId) != null
                }.getOrDefault(false)
            }
            if (!isFinishing && !isDestroyed) {
                if (verified) ready.run() else failed.run()
            }
        }
    }
}
