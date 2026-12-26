package com.gameconnector.gamepad

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.gameconnector.companion.CompanionClient
import com.gameconnector.companion.HostSession
import com.gameconnector.companion.HubFailure
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class SyncStatus(val message: String) {
    SYNCED("已同步到 PC Hub"), LOCAL("PC Hub 不可用，正在使用本地方案"),
    PENDING("已保存到手机，等待同步"), CONFLICT("电脑上的布局已更新，手机修改仍保留"),
    AUTH("已保留手机布局，请返回主页重新扫码授权")
}
data class LayoutResult(val layout: ControllerLayout, val status: SyncStatus)

/** All operations (including the shared per-process lock) run on Dispatchers.IO. */
class LayoutRepository(
    root: File, hostId: String, val gameId: String, private val defaultId: String?,
    val templates: LayoutTemplates, private val host: HostSession?, private val api: CompanionClient
) {
    private enum class Pending { NONE, PUT, DELETE }
    private data class Entry(val layout: ControllerLayout, val pending: Pending)
    private val cache: AtomicFile
    init {
        require(LayoutCodec.id.matches(hostId) && LayoutCodec.id.matches(gameId))
        require(host == null || host.hostId == hostId)
        cache = AtomicFile(File(root, "layouts/$hostId/$gameId.json"))
    }

    private fun read(): Entry? = runCatching {
        val data = JsonParser.parseString(cache.readFully().decodeToString()).asJsonObject
        val layout = LayoutCodec.decode(data.getAsJsonObject("layout"))
        require(layout.gameId == gameId)
        Entry(layout, Pending.valueOf(data["pending"].asString))
    }.getOrNull()

    private fun write(entry: Entry) {
        require(entry.layout.gameId == gameId)
        val data = JsonObject().apply {
            addProperty("pending", entry.pending.name)
            add("layout", LayoutCodec.encode(entry.layout))
        }
        val bytes = data.toString().toByteArray()
        // AtomicFile.finishWrite can silently ignore a failed rename. Use an
        // atomic replace that reports I/O errors on API 26+ and verify legacy writes.
        if (Build.VERSION.SDK_INT >= 26) {
            val target = cache.baseFile
            val dir = requireNotNull(target.parentFile)
            dir.mkdirs()
            val tmp = File.createTempFile("pad", ".tmp", dir)
            try {
                tmp.outputStream().use { it.write(bytes); it.fd.sync() }
                Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { tmp.delete() }
            return
        }
        val stream = cache.startWrite()
        try {
            stream.write(bytes)
            cache.finishWrite(stream)
        } catch (e: Exception) {
            cache.failWrite(stream)
            throw e
        }
        if (!cache.readFully().contentEquals(bytes)) throw IOException("布局写入失败")
    }

    private fun fallback() = templates.forGame(gameId, defaultId)
    private fun remote(): HostSession = host ?: throw IOException()
    private fun fetch(): ControllerLayout = LayoutCodec.decode(api.layout(remote(), gameId)).also {
        require(it.gameId == gameId)
    }
    private fun accept(value: ControllerLayout): LayoutResult {
        if (value.updatedAt == 0L) cache.delete() else write(Entry(value, Pending.NONE))
        return LayoutResult(value, SyncStatus.SYNCED)
    }

    private fun retained(entry: Entry?, failure: Exception): LayoutResult {
        val status = when ((failure as? HubFailure)?.code) {
            409 -> SyncStatus.CONFLICT
            401, 403 -> SyncStatus.AUTH
            else -> if (entry != null && entry.pending != Pending.NONE) SyncStatus.PENDING else SyncStatus.LOCAL
        }
        return LayoutResult(entry?.layout ?: fallback(), status)
    }

    fun cached(): ControllerLayout = synchronized(lock) { read()?.layout ?: fallback() }

    fun load(): LayoutResult = synchronized(lock) {
        val local = read()
        val latest = try { fetch() } catch (e: Exception) { return retained(local, e) }
        when {
            local == null || local.pending == Pending.NONE -> accept(latest)
            // A response can be lost after the server has committed the change.
            local.pending == Pending.DELETE && latest.updatedAt == 0L -> accept(latest)
            local.pending == Pending.PUT && latest.copy(updatedAt = local.layout.updatedAt) == local.layout -> accept(latest)
            latest.updatedAt != local.layout.updatedAt -> LayoutResult(local.layout, SyncStatus.CONFLICT)
            else -> sync(local)
        }
    }

    fun save(value: ControllerLayout): LayoutResult = synchronized(lock) {
        val entry = Entry(value, Pending.PUT)
        write(entry)
        sync(entry)
    }

    fun reset(revision: Long): LayoutResult = synchronized(lock) {
        val entry = Entry(fallback().copy(updatedAt = revision), Pending.DELETE)
        write(entry)
        sync(entry)
    }

    /** Pull is explicit. A failed GET must never discard pending edits. */
    fun pull(): LayoutResult = synchronized(lock) { accept(fetch()) }

    /** Retry the original operation with a fresh revision, still respecting a second race. */
    fun overwrite(): LayoutResult = synchronized(lock) {
        val entry = requireNotNull(read())
        require(entry.pending != Pending.NONE)
        val latest = fetch()
        val next = entry.copy(layout = entry.layout.copy(updatedAt = latest.updatedAt))
        write(next)
        sync(next)
    }

    private fun sync(entry: Entry): LayoutResult {
        val response = try {
            when (entry.pending) {
                Pending.DELETE -> {
                    try { api.deleteLayout(remote(), gameId, entry.layout.updatedAt) }
                    catch (e: HubFailure) { if (e.code != 404) throw e }
                    // The PC may have changed its assigned default while a custom layout was active.
                    runCatching { fetch() }.getOrElse { fallback() }
                }
                Pending.PUT -> LayoutCodec.decode(api.putLayout(remote(), gameId, LayoutCodec.encode(entry.layout)))
                    .also { require(it.gameId == gameId && it.updatedAt > entry.layout.updatedAt) }
                Pending.NONE -> error("No changes")
            }
        } catch (e: Exception) { return retained(entry, e) }
        return accept(response)
    }

    companion object {
        private val lock = Any()
        fun create(context: Context, hostId: String, gameId: String, defaultId: String?,
                   host: HostSession?, api: CompanionClient = CompanionClient()) =
            LayoutRepository(context.noBackupFilesDir, hostId, gameId, defaultId,
                LayoutTemplates.read(context), host, api)
    }
}
