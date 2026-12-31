package com.gameconnector.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gameconnector.companion.*
import com.gameconnector.display.DeviceCapabilities
import com.gameconnector.display.StreamPerformanceConfig
import com.gameconnector.display.StreamProfile
import com.gameconnector.gamepad.GameProfile
import com.gameconnector.gamepad.PerGameProfileStore
import com.gameconnector.gamepad.LayoutRepository
import com.gameconnector.gamepad.LayoutTemplates
import com.gameconnector.gamepad.SyncStatus
import com.limelight.computers.IdentityManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class HomeState(
    val host: HostSession? = null,
    val connected: Boolean = false,
    val games: List<LibraryGame> = emptyList(),
    val performance: StreamPerformanceConfig,
    val checks: List<Check> = emptyList(),
    val profileRevision: Int = 0,
    val ping: LanPing? = null,
    val telemetry: HostTelemetry? = null,
    val progress: String = "",
    val notice: String = ""
)

internal sealed interface UpdateUi {
    data object Hidden : UpdateUi
    data object Checking : UpdateUi
    data class Checked(val result: UpdateCheck) : UpdateUi
    data class Downloading(val written: Long, val total: Long) : UpdateUi
    data class Ready(val file: File) : UpdateUi
}

class HomeModel internal constructor(
    private val app: Application,
    private val api: CompanionClient,
    private val sessions: Sessions,
    apollo: ApolloPairing? = null,
    private val artemis: ArtemisBridge = ArtemisBridge(app),
    private val p2pWarmupChecks: Int = 3,
    private val p2pWarmupDelayMs: Long = 1000L,
) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, CompanionClient(p2pTunnel = EmbeddedP2pTunnel.shared(app)),
        DeviceCredentialStore(app))

    private val deviceId by lazy { IdentityManager(app).uniqueId }
    private val name = runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()
        ?.takeIf { it.isNotBlank() }?.take(90) ?: Build.MODEL
    private val apolloName = sanitizeApolloDeviceName(name).let {
        if (it == "GamePhone") sanitizeApolloDeviceName(Build.MODEL) else it
    }
    private val pairing = AutoPairCoordinator(api, sessions, apollo ?: artemis, name, apolloName)
    private val profiles = PerGameProfileStore(app)
    val device = DeviceCapabilities.detect(app)
    private val state = MutableStateFlow(HomeState(performance = StreamPerformanceConfig.read(app)))
    val ui = state.asStateFlow()
    private val launches = Channel<Intent>(Channel.BUFFERED)
    val intents = launches.receiveAsFlow()
    private val conflicts = Channel<LayoutRepository>(Channel.BUFFERED)
    val layoutConflicts = conflicts.receiveAsFlow()
    private enum class Operation { NORMAL, REFRESH, CLAIM }
    private var operation: Job? = null
    private var operationKind = Operation.NORMAL
    private var offlineRetryAt = 0L
    private val updater = AppUpdater.create(app, api)
    private val updateState = MutableStateFlow<UpdateUi>(UpdateUi.Hidden)
    internal val updates = updateState.asStateFlow()
    private var updateCheck: Job? = null
    private var transfer: UpdateTransfer? = null

    init {
        viewModelScope.launch(Dispatchers.IO) { updater.cleanStaleFiles() }
        refresh()
    }

    private fun runJob(text: String, kind: Operation = Operation.NORMAL, restartRefresh: Boolean = false,
                       task: suspend () -> Unit) {
        val previous = operation?.takeIf { it.isActive }
        if (previous != null) {
            if (operationKind == Operation.CLAIM) return
            if (kind != Operation.CLAIM && !(restartRefresh && operationKind == Operation.REFRESH)) return
        }
        operationKind = kind
        operation = viewModelScope.launch(Dispatchers.IO) {
            // The previous job's finally block must finish before publishing new progress.
            previous?.cancelAndJoin()
            state.update { it.copy(progress = text, notice = "") }
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val notice = when (e) {
                    is HubFailure -> e.message
                    is java.security.GeneralSecurityException -> "无法解密设备授权，请重新扫码。"
                    is java.io.IOException -> "连接失败。请检查网络、远程地址、PC Hub 和 Apollo 服务。"
                    else -> "无法读取配对数据，请刷新或重新扫码。"
                }
                state.update { it.copy(notice = notice.orEmpty(),
                    connected = it.connected && !(e is HubFailure && e.code in listOf(401, 403))) }
            } finally {
                state.update { it.copy(progress = "") }
            }
        }
    }

    private fun stage(stage: AutoPairCoordinator.Stage) {
        val label = when (stage) {
            AutoPairCoordinator.Stage.CLAIMING -> "正在连接电脑（跨网穿透约 5–15 秒）…"
            AutoPairCoordinator.Stage.SAVED -> "PC Hub 已配对"
            AutoPairCoordinator.Stage.BINDING -> "正在连接串流引擎…"
            AutoPairCoordinator.Stage.SENDING_PIN -> "正在自动完成证书授权…"
            else -> "正在读取游戏库…"
        }
        state.update { it.copy(progress = label) }
    }

    fun claim(raw: String) = runJob("正在验证配对码…", Operation.CLAIM) {
        val qr = try { QrPairParser.parse(raw) } catch (e: IllegalArgumentException) {
            throw HubFailure(400, e.message.orEmpty())
        }
        val result = pairing.claim(qr, deviceId, Build.MODEL, ::stage)
        load(result.session, result.warning, alreadyConnected = true)
    }

    fun retry() = runJob("正在绑定串流引擎…") {
        val host = connect(sessions.read() ?: return@runJob)
        // Check revocation before attempting a new native handshake.
        api.games(host)
        val result = pairing.retry(host, ::stage)
        load(result.session, result.warning)
    }

    fun onNetworkChanged(onWifi: Boolean) {
        if (operationKind == Operation.CLAIM && operation?.isActive == true) return
        val snapshot = state.value
        val kind = snapshot.host?.activeEndpoint?.kind
        if (!snapshot.connected) {
            offlineRetryAt = 0L
        } else if (!(kind == EndpointKind.P2P && onWifi || kind == EndpointKind.LAN && !onWifi)) return
        // A probe on the old network can still be waiting for the tunnel's readiness timeout.
        refresh(restart = true)
    }

    fun refresh() = refresh(restart = false)

    private fun refresh(restart: Boolean) = runJob("正在同步主机与游戏库…", Operation.REFRESH, restart) {
        try {
            val host = sessions.read()
            if (host != null) load(host, null)
        } finally {
            withContext(Dispatchers.Main.immediate) { checkUpdates(manual = false) }
        }
    }

    private suspend fun connect(host: HostSession): HostSession {
        val connected = runInterruptible { api.connect(host, deviceId) }
        if (connected !== host) sessions.save(connected)
        return connected
    }

    private suspend fun load(host: HostSession, warning: String?, alreadyConnected: Boolean = false) {
        state.update {
            HomeState(
                host = host,
                performance = it.performance,
                profileRevision = it.profileRevision,
                progress = "正在读取游戏库…",
            )
        }
        val resolved = if (alreadyConnected) host else connect(host)
        val games = runInterruptible { api.games(resolved) }.sortedByDescending { it.lastPlayedAt ?: 0L }
        state.update { it.copy(host = resolved, connected = true, games = games, notice = warning.orEmpty()) }
        withContext(Dispatchers.Main.immediate) { checkUpdates(manual = false) }
        val checks = runInterruptible { runCatching { api.doctor(resolved) }.getOrDefault(emptyList()) }
        state.update { it.copy(checks = checks) }
    }

    fun setCustomEndpoint(hostId: String, endpoint: HostEndpoint?) {
        viewModelScope.launch {
            while (operation?.isActive == true) operation?.join()
            runJob("正在保存远程地址…") {
                val host = sessions.read()?.takeIf { it.hostId == hostId } ?: return@runJob
                val updated = host.withCustomEndpoint(endpoint)
                sessions.save(updated)
                load(updated, null)
            }
        }
    }

    internal fun checkUpdates(manual: Boolean) {
        if (transfer != null || updateState.value is UpdateUi.Ready) return
        if (updateCheck?.isActive == true) {
            if (!manual) return
            updateCheck?.cancel()
        }
        if (!manual && updateState.value != UpdateUi.Hidden) return
        if (manual) updateState.value = UpdateUi.Checking
        val snapshot = state.value
        updateCheck = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val connected = snapshot.host?.takeIf { snapshot.connected }
                val host = if (manual && connected == null) snapshot.host?.let { runCatching { api.connect(it, deviceId) }.getOrNull() }
                    else connected
                updater.check(host, manual)
            }
            if (manual || result is UpdateCheck.Available) updateState.value = UpdateUi.Checked(result)
        }
    }

    internal fun downloadUpdate(manifest: UpdateManifest) {
        if (transfer != null) return
        val download = UpdateTransfer()
        transfer = download
        val host = state.value.host
        updateState.value = UpdateUi.Downloading(0, manifest.sizeBytes)
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val resolved = if (manifest.apk is ApkSource.Hub && host?.hostId == manifest.apk.hostId) api.connect(host, deviceId)
                        else null
                    updater.download(manifest, resolved, download) { bytes, total ->
                        updateState.update { if (it is UpdateUi.Downloading) UpdateUi.Downloading(bytes, total) else it }
                    }
                }
                download.checkActive()
                updateState.value = UpdateUi.Ready(file)
            } catch (e: Exception) {
                if (!isActive) throw e
                updateState.value = try {
                    download.checkActive()
                    UpdateUi.Checked(UpdateCheck.Error((e as? java.io.IOException)?.message ?: "无法验证或保存 APK。"))
                } catch (_: java.util.concurrent.CancellationException) {
                    UpdateUi.Hidden
                }
            } finally {
                transfer = null
            }
        }
    }

    internal fun dismissUpdate() {
        transfer?.cancel()
        updateCheck?.cancel()
        updateState.value = UpdateUi.Hidden
    }

    internal fun skipUpdate(code: Int) {
        updater.skip(code)
        dismissUpdate()
    }

    override fun onCleared() {
        transfer?.cancel()
        super.onCleared()
    }

    fun profile(game: LibraryGame?): GameProfile = profiles.read(game?.id)

    fun configure(game: LibraryGame?, profile: GameProfile) {
        profiles.save(game?.id, profile)
        state.update {
            it.copy(performance = if (game == null) profile.performance else it.performance,
                profileRevision = it.profileRevision + 1)
        }
    }

    suspend fun sampleHost() {
        val snapshot = state.value
        val host = snapshot.host ?: return
        if (!snapshot.connected) {
            val now = SystemClock.elapsedRealtime()
            if (operation?.isActive != true && now >= offlineRetryAt) {
                offlineRetryAt = now + 15_000L
                refresh()
            }
            return
        }
        coroutineScope {
            val ping = async(Dispatchers.IO) { runCatching { api.ping(host) }.getOrNull() }
            val telemetry = async(Dispatchers.IO) { runCatching { api.hostTelemetry(host) }.getOrNull() }
            val sample = ping.await()
            val metrics = telemetry.await()
            state.update {
                if (it.connected && it.host == host) it.copy(ping = sample, telemetry = metrics) else it
            }
            if (sample == null) withContext(Dispatchers.Main.immediate) {
                if (state.value.host === host && operation?.isActive != true) {
                    offlineRetryAt = SystemClock.elapsedRealtime() + 15_000L
                    refresh()
                }
            }
        }
    }

    suspend fun templates() = withContext(Dispatchers.IO) { LayoutTemplates.read(app).all }

    fun chooseLayout(game: LibraryGame, layoutId: String) = runJob("正在切换手柄布局…") {
        val host = requireNotNull(state.value.host)
        val repo = LayoutRepository.create(app, host.hostId, game.id, game.defaultLayoutId, host, api)
        val current = repo.load()
        val result = repo.save(repo.templates.forGame(game.id, layoutId, current.layout.updatedAt))
        state.update { it.copy(notice = game.name + " · " + result.layout.name + " · " + result.status.message) }
        if (result.status == SyncStatus.CONFLICT) conflicts.send(repo)
    }

    fun resolveLayout(repo: LayoutRepository, overwrite: Boolean) = runJob("正在同步手柄布局…") {
        if (state.value.host == null) return@runJob
        val result = if (overwrite) repo.overwrite() else repo.pull()
        state.update { it.copy(notice = result.layout.name + " · " + result.status.message) }
        if (result.status == SyncStatus.CONFLICT) conflicts.send(repo)
    }

    fun play(game: LibraryGame, overridePerformance: StreamPerformanceConfig? = null) = runJob("正在准备启动 ${game.name}…") {
        val snapshot = state.value
        val host = connect(requireNotNull(snapshot.host))
        state.update {
            if (it.host !== host) it.copy(host = host, ping = null, telemetry = null) else it
        }
        val current = api.games(host).find { it.id == game.id } ?: throw HubFailure(404, "游戏已移除，请刷新。")
        val tuning = overridePerformance ?: profile(current).performance
        val kind = host.activeEndpoint.kind
        val samples = state.value
        var link = if (kind == EndpointKind.P2P) {
            samples.telemetry?.p2pLink ?: runCatching { api.hostTelemetry(host) }.getOrNull()?.p2pLink
        } else null
        if (kind == EndpointKind.P2P && link?.mode != P2pLinkMode.DIRECT && p2pWarmupChecks > 0) {
            state.update { it.copy(progress = "正在等待 P2P 直连打洞…") }
            for (check in 1..p2pWarmupChecks) {
                delay(p2pWarmupDelayMs)
                val telemetry = runInterruptible { runCatching { api.hostTelemetry(host) }.getOrNull() }
                link = telemetry?.p2pLink ?: continue
                state.update { it.copy(telemetry = telemetry) }
                if (link.mode == P2pLinkMode.DIRECT) break
            }
            state.update { it.copy(progress = "正在准备启动 ${game.name}…") }
        }
        val p2pMode = link?.mode ?: P2pLinkMode.UNKNOWN
        val rttMs = link?.latencyMs ?: samples.ping?.medianMs
        val jitterMs = samples.ping?.jitterMs
        val quality = tuning.resolve(device, kind, p2pMode, rttMs, jitterMs, link?.lossPct)
        val effectivePacing = StreamProfile.effectiveFramePacing(tuning, kind, p2pMode, rttMs, jitterMs, link?.lossPct)
        val effectiveTuning = tuning.copy(framePacing = effectivePacing)
        val target = tuning.aspect.resolve(quality)
        val intent = artemis.stream(host, current, target, tuning.aspect, p2pMode, link?.ipv6 == true)
        StreamProfile.attachTuning(intent, effectiveTuning)
        // Older hubs and unavailable adapters must never prevent a stream.
        runCatching { api.prepareStream(host, current.id, target.width, target.height, target.fps) }
        launches.send(intent)
    }

    suspend fun loadIcon(session: HostSession, game: LibraryGame): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = api.icon(session, game.id)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth in 1..1024 && bounds.outHeight in 1..1024)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }
}
