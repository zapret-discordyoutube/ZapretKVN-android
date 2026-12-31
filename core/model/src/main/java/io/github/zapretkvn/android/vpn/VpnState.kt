package io.github.zapretkvn.android.vpn

sealed interface VpnConnectionState {
    data object Stopped : VpnConnectionState
    data class Starting(
        val profileId: String,
        val message: String,
        val updaterRouting: Boolean = false,
    ) : VpnConnectionState
    data class Connected(
        val profileId: String,
        val profileName: String,
        val connectedAtEpochMillis: Long,
        val updaterRouting: Boolean = false,
    ) : VpnConnectionState
    data class Paused(
        val profileId: String,
        val message: String,
    ) : VpnConnectionState
    data class Stopping(val profileId: String?) : VpnConnectionState

    /**
     * Попытка провалилась транзиентно, сервис жив и восстанавливается сам.
     * [code] — код провалившейся попытки, [attempt] и [maxAttempts] показывают
     * пользователю, что ожидание конечно; [maxAttempts] = 0: VPN уже работал и восстанавливается без ограничения.
     */
    data class Reconnecting(
        val profileId: String,
        val message: String,
        val code: String = "",
        val attempt: Int = 1,
        val maxAttempts: Int = 1,
        val updaterRouting: Boolean = false,
    ) : VpnConnectionState
    data class Error(
        val message: String,
        val code: String = "",
        val technicalDetail: String? = null,
    ) : VpnConnectionState
}

/**
 * A service slot of the running session (docs/SERVICE_SLOTS.md): which server its traffic leaves through now.
 * The `default` slot is not listed: it is the main selector, shown as the server card.
 */
data class SlotState(
    val slotId: String,
    val title: String,
    /** The tag the runtime knows the server by (a server of another profile carries a profile suffix). */
    val serverTag: String,
    /** The server's own name for the user, without the suffix. */
    val serverName: String = serverTag,
    /** The profile the server belongs to when it is not the active one; null for the active profile. */
    val profileName: String? = null,
    /** The slot's server in the stored form (`<profile id>|<tag>`), what a pin is compared with. */
    val serverRef: String? = null,
)

data class RuntimeSelectorGroup(
    val tag: String,
    val type: String,
    val selected: String,
    val selectable: Boolean,
    val items: List<RuntimeOutboundItem>,
    val primary: Boolean = false,
    val probeProgress: LatencyProbeProgress? = null,
) {
    val outbounds: List<String>
        get() = items.map(RuntimeOutboundItem::tag)
}

data class RuntimeOutboundItem(
    val tag: String,
    val type: String,
    val endpoint: String?,
    /** HTTPS HEAD через outbound (замер ядра); до адреса сервера напрямую ничего не отправляется. */
    val relay: LatencyProbeState = LatencyProbeState.NotTested,
)

data class LatencySample(
    val millis: Int,
    val measuredAtEpochMillis: Long,
    val networkIdentity: String?,
)

enum class LatencyFailure {
    NoResponse,
    Dns,
    Failed,
}

enum class LatencyUnsupportedReason {
    MissingEndpoint,
    NestedGroup,
}

sealed interface LatencyProbeState {
    data object NotTested : LatencyProbeState
    /**
     * [failedBefore] is the failure the row had when the round began: stopping the round must give it back, not turn the row
     * into «not checked» (a failure that vanishes is a defect, field report 2026-12-02).
     */
    data class Running(val previous: LatencySample?, val failedBefore: Failed? = null) : LatencyProbeState
    data class Success(val sample: LatencySample) : LatencyProbeState
    data class Failed(
        val reason: LatencyFailure,
        val previous: LatencySample? = null,
        /** Когда проба не удалась; известно для сохранённых между запусками результатов. */
        val failedAtEpochMillis: Long? = null,
    ) : LatencyProbeState
    data class Unsupported(val reason: LatencyUnsupportedReason) : LatencyProbeState
    data class Stale(val sample: LatencySample) : LatencyProbeState
}

data class LatencyProbeProgress(
    val requestId: Long,
    val networkIdentity: String,
    val relayCompleted: Int,
    val relayTotal: Int,
    val running: Boolean,
)

fun LatencyProbeState.lastSample(): LatencySample? = when (this) {
    LatencyProbeState.NotTested,
    is LatencyProbeState.Unsupported,
    -> null
    is LatencyProbeState.Running -> previous
    is LatencyProbeState.Success -> sample
    is LatencyProbeState.Failed -> previous
    is LatencyProbeState.Stale -> sample
}

/**
 * Провал замера задержки не должен ни пропадать, ни выдавать себя за свежий вердикт.
 * Старше [notBeforeEpochMillis] (начала текущего подключения) он перекрыт: туннель,
 * подтверждённый при старте, работает, и на карточке остаётся прошлый удачный замер как
 * «давно» (без красного «не отвечает» рядом с «Всё работает»). Провал без времени
 * ничего не доказывает. Любой другой провал остаётся провалом, сколько бы он ни лежал:
 * его возраст показывает [isFresh], а не исчезновение записи в «Не проверено»
 * (полевой отчёт 2026-12-02: «пинг пропадает через несколько минут»).
 */
fun LatencyProbeState.currentVerdict(nowEpochMillis: Long, notBeforeEpochMillis: Long? = null): LatencyProbeState {
    if (this !is LatencyProbeState.Failed) return this
    val at = failedAtEpochMillis
    val superseded = at == null || (notBeforeEpochMillis != null && at < notBeforeEpochMillis)
    return if (superseded) previous?.let(LatencyProbeState::Stale) ?: LatencyProbeState.NotTested else this
}

/** Провал моложе [LATENCY_FRESHNESS_MILLIS] (или без времени) говорится в настоящем времени: «не отвечает». */
fun LatencyProbeState.Failed.isFresh(nowEpochMillis: Long): Boolean {
    val at = failedAtEpochMillis ?: return true
    return nowEpochMillis - at < LATENCY_FRESHNESS_MILLIS
}

fun LatencyProbeState.markStale(): LatencyProbeState =
    lastSample()?.let(LatencyProbeState::Stale) ?: when (this) {
        // Проба оборвана сменой сети, прежнего замера нет: без этого строка
        // навсегда оставалась «Проверяется», хотя раунда уже не существует.
        is LatencyProbeState.Running -> LatencyProbeState.NotTested
        else -> this
    }

/**
 * Порядок «быстрые сверху»: сначала серверы с известной задержкой (Relay HTTPS)
 * по возрастанию, затем остальные в исходном порядке.
 */
fun List<RuntimeOutboundItem>.sortedByLatency(): List<RuntimeOutboundItem> =
    sortedWith(
        compareBy<RuntimeOutboundItem> { it.latencyRank() == null }
            .thenBy { it.latencyRank() ?: 0 },
    )

/** Те же серверы в порядке [tags]; не упомянутые — в конце, в исходном порядке. */
fun List<RuntimeOutboundItem>.inOrderOf(tags: List<String>): List<RuntimeOutboundItem> {
    val position = tags.withIndex().associate { (index, tag) -> tag to index }
    return sortedBy { position[it.tag] ?: Int.MAX_VALUE }
}

private fun RuntimeOutboundItem.latencyRank(): Int? = relay.knownMillis()

private fun LatencyProbeState.knownMillis(): Int? = when (this) {
    is LatencyProbeState.Success -> sample.millis
    is LatencyProbeState.Stale -> sample.millis
    is LatencyProbeState.Running -> previous?.millis
    else -> null
}

fun LatencyProbeState.restoreAfterCancellation(): LatencyProbeState = when (this) {
    is LatencyProbeState.Running -> failedBefore
        ?: previous?.let(LatencyProbeState::Success)
        ?: LatencyProbeState.NotTested
    else -> this
}

fun LatencyProbeState.withFreshness(
    nowEpochMillis: Long,
    networkIdentity: String?,
): LatencyProbeState = when (this) {
    is LatencyProbeState.Success -> if (
        nowEpochMillis - sample.measuredAtEpochMillis >= LATENCY_FRESHNESS_MILLIS ||
        sample.networkIdentity != null && sample.networkIdentity != networkIdentity
    ) {
        LatencyProbeState.Stale(sample)
    } else {
        this
    }
    else -> this
}

fun RuntimeOutboundItem.withRelayHistory(
    testedAtEpochSeconds: Long,
    delayMillis: Int,
): RuntimeOutboundItem = copy(
    relay = if (testedAtEpochSeconds > 0L && delayMillis >= 0) {
        LatencyProbeState.Success(
            LatencySample(
                millis = delayMillis,
                measuredAtEpochMillis = testedAtEpochSeconds * 1_000L,
                networkIdentity = null,
            ),
        )
    } else {
        LatencyProbeState.NotTested
    },
)

const val LATENCY_FRESHNESS_MILLIS = 5 * 60 * 1_000L

data class TrafficSample(
    val uploadBytesPerSecond: Long,
    val downloadBytesPerSecond: Long,
)

/** Ход ручного запроса внешнего IP; сам по себе приложение его не запрашивает. */
enum class ExternalIpStatus {
    NotRequested,
    Loading,
    Failed,

    /** Туннель жив, а сервис определения IP закрыт узлом: адрес «скрыт сервером». */
    HiddenByServer,
}

data class VpnSessionStats(
    val profileId: String? = null,
    val connectedAtEpochMillis: Long? = null,
    /** Только по явному запросу пользователя; сбрасывается при переподключении и смене сервера. */
    val externalIp: String? = null,
    val externalIpStatus: ExternalIpStatus = ExternalIpStatus.NotRequested,
    val uploadTotalBytes: Long = 0,
    val downloadTotalBytes: Long = 0,
    val samples: List<TrafficSample> = emptyList(),
    val statusStreamActive: Boolean = false,
)
