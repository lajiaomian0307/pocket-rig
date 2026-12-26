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
            val message = (e as? HubFailure)?.message
                ?: "请在电脑上安装并启动 Apollo，完成初始化并在 PC Hub 绑定管理员账号，然后重试。"
            return Result(session, "PC Hub 已配对。$message")
        }
        sessions.save(bound)
        stage(Stage.READY)
        return Result(bound)
    }
}
