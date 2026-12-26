package com.gameconnector.companion

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque

/** Discovery is a hint only. Never use a TXT record to redirect an existing bearer token. */
@Suppress("DEPRECATION")
class CompanionDiscovery(context: Context) {
    private val manager = context.applicationContext.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var current: Browser? = null

    fun start(onUpdate: (List<String>) -> Unit) {
        stop()
        val browser = Browser(onUpdate)
        current = browser
        runCatching { manager.discoverServices("_gameconnector._tcp.", NsdManager.PROTOCOL_DNS_SD, browser) }
            .onFailure { stop() }
    }

    fun stop() {
        val browser = current ?: return
        current = null
        browser.notify = null
        runCatching { manager.stopServiceDiscovery(browser) }
    }

    private inner class Browser(var notify: ((List<String>) -> Unit)?) : NsdManager.DiscoveryListener {
        private val found = linkedMapOf<String, String>()
        private val pending = ArrayDeque<NsdServiceInfo>()
        private var resolving = false

        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) { main.post { if (current === this) stop() } }
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        override fun onServiceFound(info: NsdServiceInfo) {
            main.post {
                if (current === this && found.size < 32 && !found.containsKey(info.serviceName)) {
                    found[info.serviceName] = ""
                    pending.add(info)
                    next()
                }
            }
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            main.post {
                found.remove(info.serviceName)
                publish()
            }
        }
        private fun publish() = notify?.invoke(found.values.filter { it.isNotEmpty() })

        // Older Android releases permit a single resolve request at a time.
        private fun next() {
            if (resolving || current !== this) return
            val item = pending.poll() ?: return
            resolving = true
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) { done(null) }
                override fun onServiceResolved(info: NsdServiceInfo) { done(info) }
                fun done(info: NsdServiceInfo?) {
                    main.post {
                        val ip = info?.host?.hostAddress
                        if (ip != null && QrPairParser.lan(ip) && item.serviceName in found &&
                            info.attributes["v"]?.decodeToString() == "1") {
                            val name = info.attributes["name"]?.decodeToString() ?: info.serviceName
                            found[item.serviceName] = "$name  ·  $ip:${info.port}"
                            publish()
                        }
                        resolving = false
                        next()
                    }
                }
            }
            runCatching { manager.resolveService(item, listener) }.onFailure { listener.done(null) }
        }
    }
}
