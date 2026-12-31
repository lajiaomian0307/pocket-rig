package com.gameconnector.companion

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

interface P2pTunnel {
    fun ensureStarted(descriptor: P2pDescriptor, deviceId: String, forceRestart: Boolean = false,
                      verifyReady: (HostEndpoint) -> Boolean): HostEndpoint?
    fun activeEndpoint(): HostEndpoint?
    fun stop()
    fun isBinaryAvailable(): Boolean
}

class EmbeddedP2pTunnel internal constructor(
    private val binary: File,
    private val launch: (List<String>) -> Process,
    private val selectPort: () -> Int = ::freeCompanionPort,
    private val timeoutMillis: Long = 25_000L,
    private val pollMillis: Long = 400,
    private val supported: Boolean = true,
    private val nanoTime: () -> Long = System::nanoTime,
) : P2pTunnel {
    constructor(context: Context) : this(
        File(context.applicationInfo.nativeLibraryDir, "libeasytier_core.so"),
        { args ->
            ProcessBuilder(args).directory(context.noBackupFilesDir).redirectErrorStream(true).apply {
                environment().remove("RUST_LOG")
            }.start()
        },
        supported = Build.VERSION.SDK_INT >= 26,
    )

    private class Running(
        val descriptor: P2pDescriptor,
        val deviceId: String,
        val endpoint: HostEndpoint,
        val process: Process,
    )

    @Volatile private var running: Running? = null

    override fun isBinaryAvailable(): Boolean = supported && binary.isFile && binary.canExecute()

    override fun activeEndpoint(): HostEndpoint? =
        running?.takeIf { it.process.isAlive }?.endpoint

    internal fun activeEndpointFor(descriptor: P2pDescriptor): HostEndpoint? =
        running?.takeIf { it.descriptor == descriptor && it.process.isAlive }?.endpoint

    @Synchronized override fun ensureStarted(
        descriptor: P2pDescriptor,
        deviceId: String,
        forceRestart: Boolean,
        verifyReady: (HostEndpoint) -> Boolean,
    ): HostEndpoint? {
        val previous = running
        if (previous != null) {
            if (!forceRestart && previous.process.isAlive && previous.deviceId == deviceId && previous.descriptor == descriptor) {
                if (awaitReady(previous, verifyReady)) return previous.endpoint
                stop()
                return null
            }
            stop()
        }
        if (Thread.currentThread().isInterrupted || !isBinaryAvailable()) return null
        val next = try {
            val endpoint = HostEndpoint.p2p(selectPort())
            val process = launch(listOf(binary.absolutePath) + arguments(descriptor, deviceId, endpoint.companionPort))
            Running(descriptor, deviceId, endpoint, process)
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        try {
            next.process.outputStream.close()
            thread(name = "p2p-output", isDaemon = true) {
                runCatching {
                    next.process.inputStream.use { stream ->
                        val discard = ByteArray(4096)
                        while (stream.read(discard) != -1) Unit
                    }
                }
            }
            if (!awaitReady(next, verifyReady)) return null
            running = next
            return next.endpoint
        } catch (_: IOException) {
            return null
        } finally {
            if (running !== next) terminate(next.process)
        }
    }

    private fun awaitReady(core: Running, verifyReady: (HostEndpoint) -> Boolean): Boolean {
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (core.process.isAlive && !Thread.currentThread().isInterrupted) {
            if (runCatching { verifyReady(core.endpoint) }.getOrDefault(false) && core.process.isAlive) return true
            val remaining = deadline - nanoTime()
            if (remaining <= 0 || !core.process.isAlive) return false
            try {
                TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(pollMillis)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (nanoTime() >= deadline) return false
        }
        return false
    }

    @Synchronized override fun stop() {
        val process = running?.process ?: return
        running = null
        terminate(process)
    }

    private fun terminate(process: Process) {
        if (!process.isAlive) return
        process.destroy()
        try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(500, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private var instance: EmbeddedP2pTunnel? = null

        @Synchronized fun shared(context: Context): EmbeddedP2pTunnel =
            instance ?: EmbeddedP2pTunnel(context.applicationContext).also { instance = it }

        private fun freeCompanionPort(): Int {
            fun bind(port: Int) = ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", port))
                it.localPort
            }
            return try { bind(19528) } catch (_: IOException) { bind(0) }
        }

        internal fun arguments(descriptor: P2pDescriptor, deviceId: String, localPort: Int): List<String> {
            val machineId = UUID.nameUUIDFromBytes(deviceId.toByteArray())
            val octet = Math.floorMod(machineId.hashCode(), 249) + 2
            val host = descriptor.hostIp
            return listOf(
                "--machine-id", machineId.toString(),
                "--network-name", descriptor.networkName,
                "--network-secret", descriptor.networkSecret,
                "--ipv4", "10.126.126.$octet/24",
                "--no-tun", "--use-smoltcp", "--latency-first",
                "--default-protocol", "udp", "--need-p2p", "--enable-kcp-proxy",
                "--multi-thread", "--multi-thread-count", "4",
                "--listeners", "udp://0.0.0.0:0",
                "--relay-network-whitelist", descriptor.networkName,
                "--rpc-portal", "0",
                "--peers",
            ) + descriptor.peers + listOf(
                "--port-forward",
                "tcp://127.0.0.1:$localPort/$host:${descriptor.companionPort}",
                "tcp://127.0.0.1:47984/$host:47984",
                "tcp://127.0.0.1:47989/$host:${descriptor.apolloPort}",
                "tcp://127.0.0.1:48010/$host:48010",
                "udp://127.0.0.1:47998/$host:47998",
                "udp://127.0.0.1:47999/$host:47999",
                "udp://127.0.0.1:48000/$host:48000",
                "udp://127.0.0.1:48010/$host:48010",
            )
        }
    }
}
