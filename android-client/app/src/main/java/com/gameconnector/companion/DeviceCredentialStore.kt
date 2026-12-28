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
            addProperty("ip", s.ip)
            addProperty("port", s.port)
            addProperty("apolloPort", s.apolloPort)
            addProperty("name", s.name)
            addProperty("token", s.deviceToken)
            s.tlsCertSha256?.let { addProperty("tlsCertSha256", it) }
            s.apolloId?.let { addProperty("apolloId", it) }
            add("endpoints", JsonArray().apply { s.knownEndpoints.forEach { add(it.toJson()) } })
            add("activeEndpoint", s.activeEndpoint.toJson())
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
                val active = getAsJsonObject("activeEndpoint")?.let(HostEndpoint::migrated)
                    ?: (known + listOfNotNull(custom)).minByOrNull { it.kind } ?: return null
                HostSession(string("hostId"), string("name"), known.ifEmpty { listOf(active) },
                    active, string("token"), apolloId, custom, readTlsFingerprint())
            }
        } finally { bytes.fill(0) }
    }
}
