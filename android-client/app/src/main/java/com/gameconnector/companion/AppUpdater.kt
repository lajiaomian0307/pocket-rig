package com.gameconnector.companion

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.limelight.BuildConfig
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Response
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

internal const val DEFAULT_EXTERNAL_FEED_URL =
    "https://github.com/lajiaomian0307/pocket-rig/releases/latest/download/manifest.json"
internal const val HUB_APK_PATH = "/api/v1/app/update/apk"
internal const val MAX_APK_BYTES = 300L * 1024 * 1024
internal const val UPDATE_CHECK_INTERVAL = 6 * 60 * 60 * 1000L
private class UpdateFailure(message: String) : IOException(message)

internal sealed interface ApkSource {
    data class Hub(val hostId: String) : ApkSource
    data class External(val url: HttpUrl) : ApkSource
}

internal data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val minSupportedCode: Int,
    val sha256: String,
    val sizeBytes: Long,
    val releaseNotes: String,
    val publishedAt: String?,
    val source: String?,
    val apk: ApkSource
)

internal sealed interface UpdateCheck {
    data object Silent : UpdateCheck
    data object Current : UpdateCheck
    data class Available(val manifest: UpdateManifest) : UpdateCheck
    data class Error(val reason: String) : UpdateCheck
}

internal interface UpdatePreferences {
    var checkedAt: Long
    var skippedVersionCode: Int
    var externalFeedUrl: String
}

internal interface UpdateHttp {
    fun hubManifest(host: HostSession): JsonObject
    fun externalManifest(url: HttpUrl): JsonObject
    fun download(source: ApkSource, host: HostSession?, transfer: UpdateTransfer, consume: (InputStream) -> Unit)
}

internal class UpdateTransfer {
    @Volatile private var cancelled = false
    private var call: Call? = null

    @Synchronized fun cancel() {
        cancelled = true
        call?.cancel()
    }

    @Synchronized fun attach(value: Call) {
        checkActive()
        call = value
    }

    @Synchronized fun detach() { call = null }

    fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw CancellationException()
    }
}

internal data class ArchiveCheck(val packageName: String, val versionCode: Long, val signerMatches: Boolean)

internal class AppUpdater(
    private val http: UpdateHttp,
    private val preferences: UpdatePreferences,
    private val updateDir: File,
    private val verifyArchive: (File) -> ArchiveCheck?,
    private val versionCode: Int = BuildConfig.VERSION_CODE,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val apkFile = File(updateDir, "gameconnector-update.apk")
    private val partialFile = File(updateDir, "gameconnector-update-part.apk")

    @Synchronized fun cleanStaleFiles() {
        updateDir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
    }

    fun skip(code: Int) { preferences.skippedVersionCode = code }

    @Synchronized fun check(host: HostSession?, manual: Boolean): UpdateCheck {
        val configured = preferences.externalFeedUrl
        val now = clock()
        val last = preferences.checkedAt
        if (!manual && last >= 0 && now >= last && now - last < UPDATE_CHECK_INTERVAL) return UpdateCheck.Silent
        preferences.checkedAt = now

        val result = runCatching {
            var external = configured
            val primary = host?.let {
                val obj = try { http.hubManifest(it) } catch (_: IOException) { null }
                obj?.let { manifest ->
                    external = manifest.optionalText("externalFeedUrl").orEmpty()
                    preferences.externalFeedUrl = if (external.isEmpty()) "" else httpsUrl(external).toString()
                    parseManifest(manifest, ApkSource.Hub(it.hostId))
                }
            }
            if (primary != null && primary.versionCode > versionCode) return@runCatching primary
            val obj = http.externalManifest(httpsUrl(external.ifEmpty { DEFAULT_EXTERNAL_FEED_URL }))
            if (obj.has("available") && !obj.flag("available")) null
            else parseManifest(obj, ApkSource.External(httpsUrl(obj.string("downloadUrl"))))
        }
        result.exceptionOrNull()?.let { failure ->
            val reason = when (failure) {
                is UpdateFailure, is HubFailure -> failure.message.orEmpty()
                is IOException -> "无法连接更新服务器，请检查网络。"
                else -> "更新清单无效，请检查更新源。"
            }
            return UpdateCheck.Error(reason)
        }
        val manifest = result.getOrNull()
        if (manifest == null || manifest.versionCode <= versionCode) return UpdateCheck.Current
        if (!manual && manifest.versionCode == preferences.skippedVersionCode) return UpdateCheck.Silent
        return UpdateCheck.Available(manifest)
    }

    @Synchronized fun download(
        manifest: UpdateManifest,
        host: HostSession?,
        transfer: UpdateTransfer,
        progress: (Long, Long) -> Unit
    ): File {
        apkFile.delete()
        partialFile.delete()
        try {
            require(manifest.versionCode > versionCode)
            require(manifest.sizeBytes in 1..MAX_APK_BYTES && sha256.matches(manifest.sha256))
            require(manifest.apk !is ApkSource.Hub || manifest.apk.hostId == host?.hostId)
            transfer.checkActive()
            check(updateDir.isDirectory || updateDir.mkdirs())
            val hash = MessageDigest.getInstance("SHA-256")
            var written = 0L
            progress(written, manifest.sizeBytes)
            http.download(manifest.apk, host, transfer) { input ->
                partialFile.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        transfer.checkActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        written += count
                        if (written > manifest.sizeBytes) throw IOException("APK 长度与更新清单不符")
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        progress(written, manifest.sizeBytes)
                    }
                }
            }
            transfer.checkActive()
            if (written != manifest.sizeBytes) throw IOException("APK 长度与更新清单不符")
            val actual = hash.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(manifest.sha256, ignoreCase = true)) throw IOException("APK 的 SHA-256 校验失败")
            val archive = verifyArchive(partialFile) ?: throw IOException("无法读取 APK 安装包")
            if (archive.packageName != BuildConfig.APPLICATION_ID) throw IOException("APK 包名与 Game Connector 不符")
            if (archive.versionCode <= versionCode) throw IOException("安装包版本必须高于当前应用版本")
            if (!archive.signerMatches) throw IOException("安装包签名与当前应用不一致，无法直接覆盖升级")
            transfer.checkActive()
            if (!partialFile.renameTo(apkFile)) throw IOException("无法保存已验证的 APK")
            return apkFile
        } finally {
            partialFile.delete()
        }
    }

    private fun parseManifest(obj: JsonObject, source: ApkSource): UpdateManifest? {
        if ((source is ApkSource.Hub || obj.has("available")) && !obj.flag("available")) return null
        if (source is ApkSource.Hub) require(obj.string("downloadPath") == HUB_APK_PATH)
        val digest = obj.string("sha256").also { require(sha256.matches(it)) }
        val size = obj["sizeBytes"].asJsonPrimitive.run { require(isNumber); asString.toLong() }
        val code = obj.number("versionCode")
        val minCode = if (obj.has("minSupportedCode")) obj.number("minSupportedCode") else 0
        require(code > 0 && minCode >= 0 && size in 1..MAX_APK_BYTES)
        return UpdateManifest(code, obj.string("versionName").take(128), minCode, digest, size,
            obj.optionalText("releaseNotes").orEmpty().take(10_000), obj.optionalText("publishedAt"),
            obj.optionalText("source"), source)
    }

    companion object {
        private val sha256 = Regex("[0-9a-fA-F]{64}")

        internal fun httpsUrl(raw: String): HttpUrl {
            val failure = "外部更新清单和 APK 必须使用有效的 HTTPS 地址。"
            if (raw.length !in 1..2048 || !raw.startsWith("https://", ignoreCase = true) ||
                raw.any(::unsafeUrlChar)) throw UpdateFailure(failure)
            val uri = runCatching { URI(raw) }.getOrNull() ?: throw UpdateFailure(failure)
            val url = raw.toHttpUrlOrNull() ?: throw UpdateFailure(failure)
            if (uri.rawAuthority.isNullOrEmpty() || uri.rawUserInfo != null || !url.isHttps ||
                url.username.isNotEmpty() || url.password.isNotEmpty() ||
                !publicHost(url.host)) throw UpdateFailure(failure)
            return url
        }

        @Suppress("DEPRECATION")
        private fun checkArchive(pm: PackageManager, file: File): ArchiveCheck? {
            val modern = Build.VERSION.SDK_INT >= 28
            val flags = if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val archive = pm.getPackageArchiveInfo(file.path, flags) ?: return null
            val installed = pm.getPackageInfo(BuildConfig.APPLICATION_ID, flags)
            fun certificates(info: PackageInfo): Set<String> {
                val signers = if (modern) info.signingInfo?.apkContentsSigners else info.signatures
                return signers.orEmpty().mapTo(mutableSetOf()) {
                    MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte ->
                        "%02x".format(byte)
                    }
                }
            }
            val currentSigners = certificates(installed)
            return ArchiveCheck(archive.packageName, PackageInfoCompat.getLongVersionCode(archive),
                currentSigners.isNotEmpty() && certificates(archive) == currentSigners)
        }

        fun create(context: Context, hub: CompanionClient): AppUpdater {
            val prefs = context.getSharedPreferences("gc.updates", Context.MODE_PRIVATE)
            val settings = object : UpdatePreferences {
                override var checkedAt: Long
                    get() = prefs.getLong("checkedAt", -1L)
                    set(value) { prefs.edit().putLong("checkedAt", value).apply() }
                override var skippedVersionCode: Int
                    get() = prefs.getInt("skippedVersionCode", 0)
                    set(value) { prefs.edit().putInt("skippedVersionCode", value).apply() }
                override var externalFeedUrl: String
                    get() = prefs.getString("externalFeedUrl", "").orEmpty()
                    set(value) { prefs.edit().putString("externalFeedUrl", value).apply() }
            }
            return AppUpdater(OkHttpUpdateTransport(hub), settings, File(context.cacheDir, "updates"),
                { checkArchive(context.packageManager, it) })
        }
    }
}

private fun JsonObject.optionalText(key: String): String? =
    get(key)?.takeUnless { it.isJsonNull }?.asJsonPrimitive?.run { require(isString); asString }

private fun unsafeUrlChar(c: Char) = c.isWhitespace() || c.isISOControl() || c == '\\'

private fun publicHost(host: String) =
    QrPairParser.validHost(host) && !QrPairParser.lan(host) && !QrPairParser.vpn(host)

internal class OkHttpUpdateTransport(
    private val hub: CompanionClient,
    transport: OkHttpClient = OkHttpClient()
) : UpdateHttp {
    private val external = transport.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(4, TimeUnit.SECONDS)
        .proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                // Filter the resolved addresses used by the connection as well as the URL itself.
                transport.dns.lookup(hostname).filter {
                    if (it is Inet6Address) (it.address[0].toInt() and 0xe0) == 0x20
                    else publicHost(it.hostAddress.orEmpty())
                }.ifEmpty { throw UnknownHostException(hostname) }
        })
        .addNetworkInterceptor { chain ->
            val request = chain.request().newBuilder().removeHeader("Authorization")
                .removeHeader("Cookie").removeHeader("deviceToken").build()
            chain.proceed(request)
        }.build()

    private fun <T> externalRequest(url: HttpUrl, transfer: UpdateTransfer,
                                    timeoutMs: Long?, consume: (Response) -> T): T {
        var next = AppUpdater.httpsUrl(url.toString())
        val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
        for (hop in 0..5) {
            val call = external.newCall(Request.Builder().url(next).build())
            if (deadline != null) call.timeout().deadlineNanoTime(deadline)
            transfer.attach(call)
            try {
                call.execute().use { response ->
                    if (response.code !in listOf(301, 302, 303, 307, 308)) return consume(response)
                    if (hop == 5) throw UpdateFailure("更新源重定向超过 5 次")
                    val location = response.header("Location") ?: throw UpdateFailure("更新源重定向缺少地址")
                    if (location.length !in 1..2048 || location.any(::unsafeUrlChar)) {
                        throw UpdateFailure("更新源重定向地址无效")
                    }
                    val target = try {
                        // Validate raw authority before OkHttp normalizes userinfo or URL characters.
                        URI(next.toString()).resolve(location).toString()
                    } catch (_: IllegalArgumentException) {
                        throw UpdateFailure("更新源重定向地址无效")
                    }
                    next = AppUpdater.httpsUrl(target)
                }
            } finally {
                transfer.detach()
            }
        }
        error("Redirect loop exhausted")
    }

    override fun hubManifest(host: HostSession) = hub.updateManifest(host)

    override fun externalManifest(url: HttpUrl): JsonObject =
        externalRequest(url, UpdateTransfer(), timeoutMs = 10_000L) { response ->
            val body = response.body ?: throw IOException()
            if (!response.isSuccessful) throw UpdateFailure("更新源请求失败（HTTP ${response.code}）")
            if (body.source().request(64 * 1024L + 1)) throw UpdateFailure("外部更新清单过大。")
            JsonParser.parseString(body.string()).asJsonObject
        }

    override fun download(source: ApkSource, host: HostSession?, transfer: UpdateTransfer, consume: (InputStream) -> Unit) {
        fun read(response: Response) {
            val body = response.body ?: throw IOException("服务器没有返回 APK")
            if (!response.isSuccessful) throw IOException("下载失败（HTTP ${response.code}）")
            if (body.contentLength() > MAX_APK_BYTES) throw IOException("APK 超过 300 MB")
            body.byteStream().use(consume)
        }
        when (source) {
            is ApkSource.External -> externalRequest(source.url, transfer, timeoutMs = null, ::read)
            is ApkSource.Hub -> {
                val call = hub.updateDownload(requireNotNull(host).also { require(it.hostId == source.hostId) })
                transfer.attach(call)
                try {
                    call.execute().use(::read)
                } finally {
                    transfer.detach()
                }
            }
        }
    }
}
