package com.gameconnector

import com.gameconnector.companion.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class AppUpdaterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val archive = "test APK content".toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(archive).joinToString("") { "%02x".format(it) }
    private var time = 1000L
    private var packageMatches = true
    private var hubResult: JsonObject? = hubManifest()
    private var externalResult = externalManifest()
    private var body = archive
    private var checks = 0
    private val externalUrls = mutableListOf<HttpUrl>()
    private val settings = object : UpdatePreferences {
        override var checkedAt = -1L
        override var skippedVersionCode = 0
        override var externalFeedUrl = ""
    }
    private val fake = object : UpdateHttp {
        override fun hubManifest(host: HostSession): JsonObject {
            checks++
            return hubResult ?: throw IOException()
        }

        override fun externalManifest(url: HttpUrl): JsonObject {
            externalUrls.add(url)
            return externalResult
        }

        override fun download(source: ApkSource, host: HostSession?, transfer: UpdateTransfer, consume: (InputStream) -> Unit) {
            consume(body.inputStream())
        }
    }

    private fun engine(directory: File, transport: UpdateHttp = fake) =
        AppUpdater(transport, settings, directory, { packageMatches }, 58) { time }

    private fun hubManifest(code: Int = 59): JsonObject = json(
        """{"available":true,"versionCode":$code,"versionName":"20.4.0","minSupportedCode":57,"sha256":"$digest",
           "sizeBytes":${archive.size},"releaseNotes":"Test release","publishedAt":"2026-12-28T00:00:00Z","source":"hosted",
           "downloadPath":"$HUB_APK_PATH","externalFeedUrl":"https://feed.example.com/manifest.json"}"""
    )

    private fun externalManifest(): JsonObject = hubManifest().apply {
        addProperty("downloadUrl", "https://files.example.com/app.apk")
    }

    private fun json(text: String) = JsonParser.parseString(text).asJsonObject
    private fun UpdateCheck.offer() = (this as UpdateCheck.Available).manifest

    @Test fun throttlesAutomaticChecksAndManualBypassesBothThrottleAndSkip() {
        val updater = engine(temporary.root)
        val update = updater.check(session(), false).offer()
        assertEquals("20.4.0", update.versionName)
        assertEquals(57, update.minSupportedCode)
        assertEquals("hosted", update.source)
        assertEquals("2026-12-28T00:00:00Z", update.publishedAt)
        assertEquals("Test release", update.releaseNotes)
        assertEquals(UpdateCheck.Silent, updater.check(session(), false))
        assertEquals(1, checks)
        updater.skip(59)
        time += UPDATE_CHECK_INTERVAL - 1
        assertEquals(UpdateCheck.Silent, updater.check(session(), false))
        assertEquals(1, checks)
        time++
        assertEquals(UpdateCheck.Silent, updater.check(session(), false))
        assertEquals(2, checks)
        assertEquals(update, updater.check(session(), true).offer())
        assertEquals(3, checks)
        assertTrue(externalUrls.isEmpty())
    }

    @Test fun validCurrentHubReturnsCurrentWhenNoExternalFeedExists() {
        hubResult = hubManifest(58).apply { addProperty("externalFeedUrl", "") }
        assertEquals(UpdateCheck.Current, engine(temporary.root).check(session(), true))
    }

    @Test fun fallbackCanCheckWithoutBoundHostAfterFeedWasLearned() {
        hubResult!!.addProperty("available", false)
        val updater = engine(temporary.root)
        assertTrue(updater.check(session(), true).offer().apk is ApkSource.External)
        assertEquals("https://feed.example.com/manifest.json", settings.externalFeedUrl)
        hubResult = null
        time += UPDATE_CHECK_INTERVAL
        assertTrue(updater.check(null, false).offer().apk is ApkSource.External)
        assertEquals(1, checks)
        assertEquals(2, externalUrls.size)
    }

    @Test fun rejectsHttpFeedAndArchiveAndUntrustedHubDownloadPath() {
        val updater = engine(temporary.root)
        hubResult!!.apply {
            addProperty("available", false)
            addProperty("externalFeedUrl", "http://feed.example.com/manifest.json")
        }
        assertTrue(updater.check(session(), true) is UpdateCheck.Error)
        assertTrue(externalUrls.isEmpty())
        hubResult = null
        settings.externalFeedUrl = "https://feed.example.com/manifest.json"
        externalResult.addProperty("downloadUrl", "http://files.example.com/app.apk")
        assertTrue(updater.check(session(), true) is UpdateCheck.Error)
        externalResult.addProperty("downloadUrl", "https://files.example.com/app.apk")
        externalResult.addProperty("sha256", "bad")
        assertTrue(updater.check(session(), true) is UpdateCheck.Error)
        hubResult = hubManifest().apply {
            addProperty("downloadPath", "https://files.example.com/app.apk")
            addProperty("externalFeedUrl", "")
        }
        assertTrue(updater.check(session(), true) is UpdateCheck.Error)
    }

    @Test fun verifiesExactLengthSha256AndPackageBeforePublishingApk() {
        val updater = engine(temporary.root)
        val update = updater.check(session(), true).offer()
        val progress = mutableListOf<Long>()
        val file = updater.download(update, session(), UpdateTransfer()) { written, size ->
            assertEquals(archive.size.toLong(), size)
            progress.add(written)
        }
        assertEquals("gameconnector-update.apk", file.name)
        assertArrayEquals(archive, file.readBytes())
        assertEquals(listOf(0L, archive.size.toLong()), progress)
        updater.cleanStaleFiles()
        assertFalse(file.exists())
    }

    @Test fun deletesArtifactsOnLengthHashPackageAndCancellationFailures() {
        val updater = engine(temporary.root)
        val update = updater.check(session(), true).offer()
        listOf(update.copy(sizeBytes = update.sizeBytes + 1), update.copy(sizeBytes = update.sizeBytes - 1),
            update.copy(sha256 = "0".repeat(64))).forEach {
            assertThrows(IOException::class.java) { updater.download(it, session(), UpdateTransfer()) { _, _ -> } }
            assertTrue(temporary.root.listFiles()!!.isEmpty())
        }
        packageMatches = false
        assertThrows(IOException::class.java) { updater.download(update, session(), UpdateTransfer()) { _, _ -> } }
        assertTrue(temporary.root.listFiles()!!.isEmpty())
        val transfer = UpdateTransfer()
        assertThrows(CancellationException::class.java) {
            updater.download(update, session(), transfer) { written, _ -> if (written > 0) transfer.cancel() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            updater.download(update.copy(sizeBytes = MAX_APK_BYTES + 1), session(), UpdateTransfer()) { _, _ -> }
        }
        assertTrue(temporary.root.listFiles()!!.isEmpty())
    }

    @Test fun productionTransportNeverSendsDeviceBearerToExternalFeedOrArchiveAndRejectsRedirects() {
        val requests = mutableListOf<Request>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            when (req.url.encodedPath) {
                "/api/v1/health" -> reply(req, """{"status":"ok","hostId":"$hostId"}""")
                "/api/v1/app/update/manifest" -> reply(req, hubManifest(58).toString())
                "/manifest.json" -> reply(req, externalManifest().toString())
                "/app.apk" -> reply(req, archive.decodeToString())
                "/redirect" -> reply(req, "", 302)
                HUB_APK_PATH -> reply(req, archive.decodeToString())
                else -> throw AssertionError(req.url)
            }
        }.build()
        val http = OkHttpUpdateTransport(CompanionClient(transport), transport)
        val updater = engine(temporary.root, http)
        val update = updater.check(session(), true).offer()
        updater.download(update, session(), UpdateTransfer()) { _, _ -> }
        assertEquals(listOf(null, "Bearer $secret", null, null), requests.map { it.header("Authorization") })
        assertTrue(requests.takeLast(2).all { it.url.isHttps })
        updater.download(update.copy(apk = ApkSource.Hub(hostId)), session(), UpdateTransfer()) { _, _ -> }
        assertEquals(listOf(null, "Bearer $secret"), requests.takeLast(2).map { it.header("Authorization") })
        val redirect = ApkSource.External(AppUpdater.httpsUrl("https://files.example.com/redirect"))
        assertThrows(IOException::class.java) {
            updater.download(update.copy(apk = redirect), session(), UpdateTransfer()) { _, _ -> }
        }
        assertNull(requests.last().header("Authorization"))
        assertEquals("/redirect", requests.last().url.encodedPath)
        assertTrue(temporary.root.listFiles()!!.isEmpty())
    }
}
