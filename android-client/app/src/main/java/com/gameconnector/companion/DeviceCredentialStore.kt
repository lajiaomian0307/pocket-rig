package com.gameconnector.companion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface Sessions {
    fun save(s: HostSession)
    fun read(): HostSession?
}

class DeviceCredentialStore internal constructor(context: Context, private val testKey: (() -> SecretKey)?) : Sessions {
    constructor(context: Context) : this(context, null)

    private val file = AtomicFile(File(context.noBackupFilesDir, "hub.bin"))
    private val tunnel by lazy { EmbeddedP2pTunnel.shared(context.applicationContext) }
    private val alias = "com.gameconnector.companion.v1"

    private fun key(): SecretKey {
        testKey?.let { return it() }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }

    @Synchronized override fun save(s: HostSession) {
        val bytes = JsonObject().apply {
            addProperty("hostId", s.hostId)
            if (s.activeEndpoint.kind != EndpointKind.P2P) {
                addProperty("ip", s.ip)
                addProperty("port", s.port)
                addProperty("apolloPort", s.apolloPort)
                add("activeEndpoint", s.activeEndpoint.toJson())
            }
            addProperty("name", s.name)
            addProperty("token", s.deviceToken)
            s.tlsCertSha256?.let { addProperty("tlsCertSha256", it) }
            s.apolloId?.let { addProperty("apolloId", it) }
            add("endpoints", JsonArray().apply { s.knownEndpoints.forEach { add(it.toJson()) } })
            s.p2p?.let { add("p2p", it.toJson()) }
            s.customEndpoint?.let { add("customEndpoint", it.toJson()) }
        }.toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val encrypted = try { cipher.doFinal(bytes) } finally { bytes.fill(0) }
        val output = file.startWrite()
        try {
            output.write(cipher.iv)
            output.write(encrypted)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    @Synchronized override fun read(): HostSession? {
        val raw = try { file.readFully() } catch (_: java.io.FileNotFoundException) { return null }
        require(raw.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        val bytes = cipher.doFinal(raw, 12, raw.size - 12)
        return try {
            with(JsonParser.parseString(bytes.decodeToString()).asJsonObject) {
                val apolloId = get("apolloId")?.asString
                val endpoints = getAsJsonArray("endpoints")
                val known = if (endpoints == null) {
                    listOfNotNull(HostEndpoint.legacy(string("ip"), number("port"), number("apolloPort")))
                } else {
                    HostEndpoint.fromArray(endpoints, dropLegacyRemote = true)
                }
                val custom = getAsJsonObject("customEndpoint")?.let(HostEndpoint::migrated)
                val p2p = getAsJsonObject("p2p")?.let(P2pDescriptor::fromJson)
                val pin = readTlsFingerprint()
                // Gameplay reads hub.bin too. Reuse only a live, verified forward for this room.
                val active = getAsJsonObject("activeEndpoint")
                    ?.takeUnless { p2p != null && it.string("kind") == "p2p" }
                    ?.let(HostEndpoint::migrated)
                    ?: p2p?.let { tunnel.activeEndpointFor(it) }
                    ?: (known + listOfNotNull(custom)).minByOrNull { it.kind }
                    ?: if (p2p != null && pin != null) HostEndpoint.p2p() else return null
                val routes = if (p2p == null && known.isEmpty()) listOf(active) else known
                HostSession(string("hostId"), string("name"), routes, active, string("token"),
                    apolloId, custom, pin, p2p)
            }
        } finally { bytes.fill(0) }
    }
}
