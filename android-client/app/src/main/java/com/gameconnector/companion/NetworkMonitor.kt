package com.gameconnector.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

internal class NetworkMonitor(context: Context, private val onChanged: (Boolean) -> Unit) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var changes: Changes? = null

    enum class Transport { WIFI, CELLULAR, VPN, OTHER }
    data class Fingerprint(val networkHandle: Long, val transport: Transport)

    // Only the main thread reads or writes the debounce state.
    internal class Changes(
        initial: Fingerprint?,
        private val schedule: (Long, Runnable) -> Unit,
        private val deliver: (Boolean) -> Unit,
    ) {
        private var last = initial
        private var observed = initial
        private var revision = 0

        fun pause() {
            revision++
            observed = last
        }

        fun observe(next: Fingerprint?) {
            if (observed == next) return
            observed = next
            val current = ++revision
            if (next == last) return
            schedule(1200L, Runnable {
                if (revision == current) {
                    last = next
                    deliver(next?.transport == Transport.WIFI)
                }
            })
        }
    }

    private fun fingerprint(): Fingerprint? {
        val network = manager.activeNetwork ?: return null
        val caps = manager.getNetworkCapabilities(network) ?: return null
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Transport.VPN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
            else -> Transport.OTHER
        }
        return Fingerprint(network.networkHandle, transport)
    }

    fun start() {
        if (callback != null) return
        runCatching {
            val active = fingerprint()
            val tracker = changes ?: Changes(active, { delay, task -> main.postDelayed(task, delay) }, onChanged)
            val listener = object : ConnectivityManager.NetworkCallback() {
                // Read the current default after callbacks unwind, including late onLost for the old network.
                private fun sample() {
                    main.post {
                        if (callback === this) runCatching { fingerprint() }.onSuccess(tracker::observe)
                    }
                }
                override fun onAvailable(network: Network) = sample()
                override fun onLost(network: Network) = sample()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = sample()
            }
            manager.registerDefaultNetworkCallback(listener)
            callback = listener
            changes = tracker
            // Also catch a switch while the scanner or a stream was in the foreground.
            tracker.observe(active)
        }
    }

    fun stop() {
        val listener = callback ?: return
        callback = null
        changes?.pause()
        main.removeCallbacksAndMessages(null)
        runCatching { manager.unregisterNetworkCallback(listener) }
    }
}
