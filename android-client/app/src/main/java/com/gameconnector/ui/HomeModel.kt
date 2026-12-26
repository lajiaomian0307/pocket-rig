package com.gameconnector.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gameconnector.companion.*
import com.gameconnector.display.DisplayAspectMode
import com.gameconnector.display.QualityPreset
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

data class HomeState(
    val host: HostSession? = null,
    val connected: Boolean = false,
    val games: List<LibraryGame> = emptyList(),
    val presets: List<QualityPreset> = QualityPreset.defaults,
    val checks: List<Check> = emptyList(),
    val selected: String,
    val aspectMode: DisplayAspectMode = DisplayAspectMode.DEFAULT,
    val progress: String = "",
    val notice: String = ""
)

class HomeModel(private val app: Application) : AndroidViewModel(app) {
    private val api = CompanionClient()
    private val sessions = DeviceCredentialStore(app)
    private val artemis = ArtemisBridge(app)
    private val name = runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()
        ?.takeIf { it.isNotBlank() }?.take(90) ?: Build.MODEL
    private val pairing = AutoPairCoordinator(api, sessions, artemis, name)
    private val prefs = app.getSharedPreferences("gc.quality", 0)
    val gt8 = QualityPreset.isGt8(name, Build.MODEL, Build.DEVICE, Build.PRODUCT)
    private val default = if (gt8) QualityPreset.defaults.first() else QualityPreset.defaults.last()
    private val state = MutableStateFlow(
        HomeState(
            selected = prefs.getString("preset", null) ?: default.id,
            aspectMode = DisplayAspectMode.read(app),
        )
    )
    val ui = state.asStateFlow()
    private val launches = Channel<Intent>(Channel.BUFFERED)
    val intents = launches.receiveAsFlow()
    private val conflicts = Channel<LayoutRepository>(Channel.BUFFERED)
    val layoutConflicts = conflicts.receiveAsFlow()
    private var operation: Job? = null

    init { refresh() }

    private fun runJob(text: String, task: suspend () -> Unit) {
        if (operation?.isActive == true) return
        state.update { it.copy(progress = text, notice = "") }
        operation = viewModelScope.launch(Dispatchers.IO) {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val notice = when (e) {
                    is HubFailure -> e.message
                    is java.security.GeneralSecurityException -> "无法解密设备授权，请重新扫码。"
                    is java.io.IOException -> "连接失败。请确认电脑与手机在同一局域网，检查 PC Hub 和 Apollo 服务。"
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
            AutoPairCoordinator.Stage.CLAIMING -> "正在确认电脑身份…"
            AutoPairCoordinator.Stage.SAVED -> "PC Hub 已配对"
            AutoPairCoordinator.Stage.BINDING -> "正在连接串流引擎…"
            AutoPairCoordinator.Stage.SENDING_PIN -> "正在自动完成证书授权…"
            else -> "正在读取游戏库…"
        }
        state.update { it.copy(progress = label) }
    }

    fun claim(raw: String) = runJob("正在验证配对码…") {
        val qr = try { QrPairParser.parse(raw) } catch (e: IllegalArgumentException) {
            throw HubFailure(400, e.message.orEmpty())
        }
        val result = pairing.claim(qr, IdentityManager(app).uniqueId, Build.MODEL, ::stage)
        load(result.session, result.warning)
    }

    fun retry() = runJob("正在绑定串流引擎…") {
        val host = sessions.read() ?: return@runJob
        checkIdentity(host)
        // Check revocation before attempting a new native handshake.
        api.games(host)
        val result = pairing.retry(host, ::stage)
        load(result.session, result.warning)
    }

    fun refresh() = runJob("正在同步主机与游戏库…") {
        val host = sessions.read() ?: return@runJob
        load(host, null)
    }

    private fun checkIdentity(host: HostSession) {
        if (api.health(host.ip, host.port) != host.hostId)
            throw HubFailure(0, "电脑地址已变化，请重新扫码。")
    }

    private fun load(host: HostSession, warning: String?) {
        state.update {
            HomeState(
                host = host,
                selected = it.selected,
                aspectMode = it.aspectMode,
                progress = "正在读取游戏库…",
            )
        }
        checkIdentity(host)
        val games = api.games(host)
        state.update { it.copy(connected = true, games = games, notice = warning.orEmpty()) }
        val presets = runCatching { api.presets(host) }.getOrDefault(QualityPreset.defaults)
        val checks = runCatching { api.doctor(host) }.getOrDefault(emptyList())
        state.update { it.copy(presets = presets, checks = checks) }
    }

    fun select(preset: QualityPreset) {
        prefs.edit().putString("preset", preset.id).apply()
        state.update { it.copy(selected = preset.id) }
    }

    fun selectAspect(mode: DisplayAspectMode) {
        DisplayAspectMode.save(app, mode)
        state.update { it.copy(aspectMode = mode) }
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

    fun play(game: LibraryGame) = runJob("正在准备启动 ${game.name}…") {
        val snapshot = state.value
        val host = requireNotNull(snapshot.host)
        checkIdentity(host)
        val current = api.games(host).find { it.id == game.id } ?: throw HubFailure(404, "游戏已移除，请刷新。")
        val quality = snapshot.presets.firstOrNull { it.id == snapshot.selected } ?: default
        launches.send(artemis.stream(host, current, quality, snapshot.aspectMode))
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
