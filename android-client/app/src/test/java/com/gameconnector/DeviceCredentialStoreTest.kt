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

    @Test fun decryptsExistingLegacyRecordAndPersistsCustomEndpointAndPromotion() {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val legacy = """{"hostId":"$hostId","ip":"$ip","port":19527,"apolloPort":47989,"name":"PC","token":"$secret","apolloId":"apollo"}"""
        file.writeBytes(cipher.iv + cipher.doFinal(legacy.toByteArray()))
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
