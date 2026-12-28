package com.gameconnector

import com.gameconnector.companion.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.limelight.BuildConfig
import java.net.InetAddress
import okhttp3.Dns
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
    private var archiveCheck = ArchiveCheck(BuildConfig.APPLICATION_ID, 59, true)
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
        AppUpdater(transport, settings, directory, { archiveCheck }, 58) { time }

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

    @Test fun cleanInstallAndHubWithoutApkOrFeedCheckOfficialRelease() {
        hubResult = json("""{"available":false}""")
        val updater = engine(temporary.root)
        assertTrue(updater.check(null, false).offer().apk is ApkSource.External)
        assertTrue(updater.check(session(), true).offer().apk is ApkSource.External)
        assertEquals(1, checks)
        assertEquals(List(2) { DEFAULT_EXTERNAL_FEED_URL }, externalUrls.map { it.toString() })
        externalResult.addProperty("available", false)
        assertEquals(UpdateCheck.Current, updater.check(null, true))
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
        archiveCheck = archiveCheck.copy(packageName = "wrong.package")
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

    @Test fun productionTransportSeparatesHubCredentialsFromExternalFeedAndApk() {
        val requests = mutableListOf<Request>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            when (req.url.encodedPath) {
                "/api/v1/health" -> reply(req, """{"status":"ok","hostId":"$hostId"}""")
                "/api/v1/app/update/manifest" -> reply(req, hubManifest(58).toString())
                "/manifest.json" -> reply(req, externalManifest().toString())
                "/app.apk" -> reply(req, archive.decodeToString())
                "/redirect" -> reply(req, "", 302).newBuilder().removeHeader("Location").build()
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

    @Test fun archiveMustBeNewerAndSignedByInstalledAppEvenWhenManifestClaimsNewVersion() {
        val updater = engine(temporary.root)
        val update = updater.check(session(), true).offer().copy(versionCode = 100)
        for (code in listOf(57L, 58L)) {
            archiveCheck = archiveCheck.copy(versionCode = code)
            val failure = assertThrows(IOException::class.java) {
                updater.download(update, session(), UpdateTransfer()) { _, _ -> }
            }
            assertEquals("安装包版本必须高于当前应用版本", failure.message)
            assertTrue(temporary.root.listFiles()!!.isEmpty())
        }
        archiveCheck = archiveCheck.copy(versionCode = 99, signerMatches = false)
        val failure = assertThrows(IOException::class.java) {
            updater.download(update, session(), UpdateTransfer()) { _, _ -> }
        }
        assertEquals("安装包签名与当前应用不一致，无法直接覆盖升级", failure.message)
        assertTrue(temporary.root.listFiles()!!.isEmpty())
    }

    @Test fun externalManifestAndApkFollowFiveGithubStyleRedirectsWithoutCredentials() {
        val redirects = listOf(302, 301, 303, 307, 308)
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request().also(requests::add)
            val hop = req.url.encodedPath.substringAfterLast('/').toInt()
            if (hop == redirects.size) reply(req, """{"available":false}""")
            else reply(req, "", redirects[hop]).newBuilder()
                .header("Location", "https://release-assets.githubusercontent.com/blob/${hop + 1}?sig=abc").build()
        }.build()
        val http = OkHttpUpdateTransport(CompanionClient(client), client)
        val url = AppUpdater.httpsUrl("https://github.com/latest/download/0")
        assertFalse(http.externalManifest(url).get("available").asBoolean)
        http.download(ApkSource.External(url), session(), UpdateTransfer()) {
            assertEquals("""{"available":false}""", it.reader().readText())
        }
        assertEquals(12, requests.size)
        assertTrue(requests.all { req ->
            req.url.isHttps && listOf("Authorization", "Cookie", "deviceToken").none { req.header(it) != null }
        })
    }

    @Test fun externalRedirectRejectsDowngradePrivateHostsAndInvalidAuthority() {
        val locations = listOf("http://github.com/a", "https://192.168.0.1/a", "//10.0.0.1/a",
            "https://100.64.5.4/a", "https://127.0.0.1/a", "https://localhost/a", "https://[::1]/a",
            "https://user@github.com/a", "https://@github.com/a", "https://github.com/a b")
        for (location in locations) {
            var requests = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests++
                reply(chain.request(), "", 302).newBuilder().header("Location", location).build()
            }.build()
            val http = OkHttpUpdateTransport(CompanionClient(client), client)
            val url = AppUpdater.httpsUrl(DEFAULT_EXTERNAL_FEED_URL)
            assertThrows(location, IOException::class.java) { http.externalManifest(url) }
            assertEquals(location, 1, requests)
        }
    }

    @Test fun externalDnsCannotConnectToPrivateAddresses() {
        val client = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        }).build()
        val http = OkHttpUpdateTransport(CompanionClient(client), client)
        assertThrows(java.net.UnknownHostException::class.java) {
            http.externalManifest(AppUpdater.httpsUrl(DEFAULT_EXTERNAL_FEED_URL))
        }
    }

    @Test fun sixthExternalRedirectIsRejectedWithoutRequestingItsTarget() {
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req.url.encodedPath)
            reply(req, "", 302).newBuilder().header("Location", "/${requests.size}").build()
        }.build()
        val http = OkHttpUpdateTransport(CompanionClient(client), client)
        assertThrows(IOException::class.java) {
            http.externalManifest(AppUpdater.httpsUrl("https://github.com/0"))
        }
        assertEquals((0..5).map { "/$it" }, requests)
    }

    @Test fun hubApkRedirectIsRejectedBeforeAnotherRequest() {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request().also(requests::add)
            when (req.url.encodedPath) {
                "/api/v1/health" -> reply(req, """{"status":"ok","hostId":"$hostId"}""")
                HUB_APK_PATH -> reply(req, "", 302).newBuilder()
                    .header("Location", "https://github.com/app.apk").build()
                else -> throw AssertionError(req.url)
            }
        }.build()
        val http = OkHttpUpdateTransport(CompanionClient(client), client)
        assertThrows(IOException::class.java) {
            http.download(ApkSource.Hub(hostId), session(), UpdateTransfer()) { fail("Redirect returned APK") }
        }
        assertEquals(listOf("/api/v1/health", HUB_APK_PATH), requests.map { it.url.encodedPath })
        assertEquals(listOf(null, "Bearer $secret"), requests.map { it.header("Authorization") })
    }
}
