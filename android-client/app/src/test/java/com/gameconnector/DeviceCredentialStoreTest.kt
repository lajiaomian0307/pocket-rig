package com.gameconnector

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.gameconnector.companion.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceCredentialStoreTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val key = SecretKeySpec(ByteArray(32), "AES")
    private val file = File(app.noBackupFilesDir, "hub.bin")
    private val vpn = HostEndpoint("100.64.1.4", 443, 48100, "https", EndpointKind.VPN)

    private fun writeEncrypted(json: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        file.writeBytes(cipher.iv + cipher.doFinal(json.toByteArray()))
    }

    @Test fun dropsLegacyRemoteHttpFromKnownActiveAndCustomEntries() {
        val remote = """{"address":"example.net","companionPort":19527,"apolloPort":47989,"scheme":"http","kind":"remote"}"""
        val lan = session().activeEndpoint.toJson()
        fun stored(endpoints: String) = """{"hostId":"$hostId","name":"PC","token":"$secret",
            "endpoints":[$endpoints],"activeEndpoint":$remote,"customEndpoint":$remote}"""
        val store = DeviceCredentialStore(app) { key }
        writeEncrypted(stored("$remote,$lan"))
        val host = requireNotNull(store.read())
        assertEquals(listOf(session().activeEndpoint), host.endpoints)
        assertEquals(session().activeEndpoint, host.activeEndpoint)
        assertNull(host.customEndpoint)
        assertNull(host.tlsCertSha256)
        assertEquals(secret, host.deviceToken)

        writeEncrypted(stored(remote))
        assertNull(store.read())
    }

    @Test fun retainsPinAfterReopeningEncryptedSessionAndChangingEndpoints() {
        val base = session()
        val pin = "b0".repeat(32)
        val pinned = base.connected(base.activeEndpoint, advertisedPin = pin)
        val store = DeviceCredentialStore(app) { key }
        store.save(pinned.withCustomEndpoint(vpn).connected(vpn).bound("apollo"))
        val restored = requireNotNull(DeviceCredentialStore(app) { key }.read())
        assertEquals(pin, restored.tlsCertSha256)
        assertEquals(vpn, restored.activeEndpoint)
        assertEquals("apollo", restored.apolloId)
        assertFalse(file.readBytes().decodeToString().contains(pin))
    }

    @Test fun decryptsExistingLegacyRecordAndPersistsCustomEndpointAndPromotion() {
        val legacy = """{"hostId":"$hostId","ip":"$ip","port":19527,"apolloPort":47989,"name":"PC","token":"$secret","apolloId":"apollo"}"""
        writeEncrypted(legacy)
        val store = DeviceCredentialStore(app) { key }
        val host = requireNotNull(store.read())
        assertEquals(session().endpoints, host.endpoints)
        assertEquals("apollo", host.apolloId)
        assertEquals(secret, host.deviceToken)

        store.save(host.withCustomEndpoint(vpn).connected(vpn))
        val restored = requireNotNull(DeviceCredentialStore(app) { key }.read())
        assertEquals(vpn, restored.customEndpoint)
        assertEquals(vpn, restored.activeEndpoint)
        assertEquals(48100, restored.apolloPort)
        assertEquals("apollo", restored.apolloId)
        assertFalse(file.readBytes().decodeToString().contains(secret))

        val edited = restored.withCustomEndpoint(vpn.copy(address = "100.64.1.5"))
        assertTrue(vpn !in edited.endpoints)
        assertEquals(ip, edited.ip)
        store.save(edited.withCustomEndpoint(null))
        assertEquals(host.endpoints, store.read()?.endpoints)
        assertNull(store.read()?.customEndpoint)
    }
}
