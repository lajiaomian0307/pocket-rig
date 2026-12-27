package com.gameconnector.display

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build

/** Own a non-reference-counted lock for one active, foreground stream. */
class WifiLatencyLock internal constructor(private val create: () -> Lease?) {
    internal interface Lease {
        fun acquire()
        fun release()
    }

    constructor(context: Context) : this({
        if (Build.VERSION.SDK_INT < 29) null
        else context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "GameConnector:stream")
            ?.let { lock ->
                lock.setReferenceCounted(false)
                object : Lease {
                    override fun acquire() = lock.acquire()
                    override fun release() { if (lock.isHeld) lock.release() }
                }
            }
    })

    private var lease: Lease? = null

    fun acquire() {
        if (lease != null) return
        lease = runCatching { create()?.also { it.acquire() } }.getOrNull()
    }

    fun release() {
        val active = lease ?: return
        lease = null
        runCatching { active.release() }
    }
}
