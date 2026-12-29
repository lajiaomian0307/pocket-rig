package com.gameconnector.companion

fun sanitizeApolloDeviceName(raw: String): String {
    val cleaned = raw
        .replace(Regex("[\\t\\r\\n]+"), " ")
        .replace(Regex("[^A-Za-z0-9 -]"), "")
        .replace(Regex("-+"), "-")
        .replace(Regex(" +"), " ")
        .trim(' ', '-')
        .take(13)
        .trimEnd(' ', '-')
    return cleaned.ifEmpty { "GamePhone" }
}

fun interface ApolloPairing {
    fun bind(host: HostSession, sendPin: (String) -> Unit): String
}

class AutoPairCoordinator(
    private val api: PairApi,
    private val sessions: Sessions,
    private val apollo: ApolloPairing,
    private val deviceName: String,
    private val apolloDeviceName: String = sanitizeApolloDeviceName(deviceName),
) {
    enum class Stage { CLAIMING, SAVED, BINDING, SENDING_PIN, READY, RETRY }
    class Result(val session: HostSession, val warning: String? = null)

    fun claim(qr: PairQr, deviceId: String, model: String, stage: (Stage) -> Unit = {}): Result {
        stage(Stage.CLAIMING)
        val session = api.claim(qr, deviceId, deviceName, model)
        sessions.save(session)
        stage(Stage.SAVED)
        return retry(session, stage)
    }

    fun retry(session: HostSession, stage: (Stage) -> Unit = {}): Result {
        stage(Stage.BINDING)
        val safePinName = sanitizeApolloDeviceName(apolloDeviceName)
        val bound = try {
            val uuid = apollo.bind(session) { pin ->
                stage(Stage.SENDING_PIN)
                api.submitPin(session, pin, safePinName)
            }
            session.bound(uuid.also { require(it.isNotBlank()) })
        } catch (e: Exception) {
            stage(Stage.RETRY)
            val endpoint = session.activeEndpoint
            val message = (e as? HubFailure)?.message
                ?: "连接 Apollo ${endpoint.address}:${endpoint.apolloPort} 失败（${connectionReason(e)}）。" +
                    "请在电脑上启动 Apollo，检查端口、防火墙和 PC Hub 中的管理员绑定后重试。"
            return Result(session, "PC Hub 已配对。$message")
        }
        sessions.save(bound)
        stage(Stage.READY)
        return Result(bound)
    }
}
