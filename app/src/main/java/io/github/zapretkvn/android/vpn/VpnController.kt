package io.github.zapretkvn.android.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.zapretkvn.android.diagnostics.ConnectionFailureKey
import io.github.zapretkvn.android.diagnostics.CoreLogNoise
import io.github.zapretkvn.android.diagnostics.AppCrashRecord
import io.github.zapretkvn.android.diagnostics.AppProcessExitReader
import io.github.zapretkvn.android.diagnostics.DiagnosticAttemptOutcome
import io.github.zapretkvn.android.diagnostics.DiagnosticFailureClassifier
import io.github.zapretkvn.android.diagnostics.DiagnosticRuntimeMap
import io.github.zapretkvn.android.diagnostics.DiagnosticStageStatus
import io.github.zapretkvn.android.diagnostics.DiagnosticState
import io.github.zapretkvn.android.diagnostics.RuntimeErrorJournal
import io.github.zapretkvn.android.diagnostics.SecretRedactor
import io.github.zapretkvn.android.diagnostics.ServerAddressRedactor
import io.github.zapretkvn.android.diagnostics.SessionHistory
import io.github.zapretkvn.android.diagnostics.SessionTrafficAccumulator
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import io.github.zapretkvn.android.network.UnderlyingNetworkState
import io.github.zapretkvn.android.network.probes.ProbeLane
import io.github.zapretkvn.android.network.probes.services.ServiceAvailabilityState
import io.github.zapretkvn.android.network.probes.services.ServiceCatalog
import io.github.zapretkvn.android.network.probes.services.ServiceId
import io.github.zapretkvn.android.platform.VpnSystemPolicy
import java.util.concurrent.atomic.AtomicLong
import io.github.zapretkvn.android.tailnet.TailnetState
import io.github.zapretkvn.android.vpn.runtime.RestartTriggers
import io.github.zapretkvn.android.vpn.runtime.SettingRestart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Фасад состояния VPN для UI и сервиса: состояние подключения, статистика,
 * доступность сервисов и команды сервису. Диагностику подключения ведёт
 * [ConnectionDiagnosticsRecorder], публикацию групп и задержек — [LatencyPublisher];
 * здесь остаются только делегирующие вызовы и поколение сессии.
 */
class VpnController(
    private val context: Context,
    previousCrash: AppCrashRecord? = null,
) {
    internal val runtimeErrors = RuntimeErrorJournal()

    /**
     * Последние сессии в памяти: итог, трафик, ключевые события. Живёт с
     * контроллером, а не с экраном диагностики, поэтому момент сбоя в нём есть,
     * даже если диагностику никто не открывал. Детектор и автоматика пишут сюда
     * через [recordKeyEvent].
     */
    internal val sessionHistory = SessionHistory()
    private val mutableState = MutableStateFlow<VpnConnectionState>(VpnConnectionState.Stopped)
    private val mutableGroups = MutableStateFlow<List<RuntimeSelectorGroup>>(emptyList())
    private val mutableSlots = MutableStateFlow<List<SlotState>>(emptyList())
    private val mutableMessage = MutableStateFlow<String?>(null)
    private val mutablePathStatus = MutableStateFlow(PathStatus.Ok)
    private val mutableIpv6Offer = MutableStateFlow<Ipv6Offer?>(null)
    private val mutableHomeVisible = MutableStateFlow(false)
    private val mutableDiagnosticsVisible = MutableStateFlow(false)
    private val latestGeneration = AtomicLong(0)
    private val diagnosticsRecorder = ConnectionDiagnosticsRecorder(
        initial = DiagnosticState(
            previousCrash = previousCrash,
            previousProcessExit = AppProcessExitReader.read(context),
        ),
        currentGeneration = { latestGeneration.get() },
        runtimeErrors = runtimeErrors,
    )
    private val latencyPublisher = LatencyPublisher(mutableGroups) { latestGeneration.get() }
    private val mutableServiceAvailability = MutableStateFlow(ServiceAvailabilityState.Initial)
    private val mutableEnabledServices = MutableStateFlow(ServiceCatalog.defaultIds)
    @Volatile
    private var serviceCheckHandler: Pair<Long, () -> Unit>? = null
    @Volatile
    private var externalIpHandler: Pair<Long, () -> Unit>? = null
    private val trafficAccumulator = SessionTrafficAccumulator()
    private val mutableSessionStats = MutableStateFlow(trafficAccumulator.value)
    private val trafficLock = Any()

    val state: StateFlow<VpnConnectionState> = mutableState.asStateFlow()
    val selectorGroups: StateFlow<List<RuntimeSelectorGroup>> = mutableGroups.asStateFlow()

    /** Servers of the service slots of the running session; empty without slots (docs/SERVICE_SLOTS.md). */
    val slotStates: StateFlow<List<SlotState>> = mutableSlots.asStateFlow()
    val message: StateFlow<String?> = mutableMessage.asStateFlow()

    /**
     * «Подключено, но связи с сервером нет»: сервер подтверждённо не отвечает, а
     * заменить его автоматика не смогла. Только при [VpnConnectionState.Connected];
     * любая смена состояния и новое поколение сессии сбрасывают флаг.
     */
    val pathStatus: StateFlow<PathStatus> = mutablePathStatus.asStateFlow()

    /**
     * «У сервера есть IPv6» (владелец 2026-11-29): сервер не ответил по IPv4, а настройка «IPv6 к серверу первым» выключена
     * или у сети нет IPv6. Экран показывает текст и, при выключенной настройке, кнопку; сама настройка не меняется.
     * Новая попытка подключения сбрасывает подсказку.
     */
    val ipv6Offer: StateFlow<Ipv6Offer?> = mutableIpv6Offer.asStateFlow()

    internal fun publishIpv6Offer(offer: Ipv6Offer?) {
        mutableIpv6Offer.value = offer
    }
    val sessionStats: StateFlow<VpnSessionStats> = mutableSessionStats.asStateFlow()
    val diagnostics: StateFlow<DiagnosticState> = diagnosticsRecorder.diagnostics

    internal val homeVisible: StateFlow<Boolean> = mutableHomeVisible.asStateFlow()
    internal val serviceAvailability: StateFlow<ServiceAvailabilityState> =
        mutableServiceAvailability.asStateFlow()
    /** Сервисы, выбранные в настройках: планировщик проверок строит запросы только для них. */
    internal val enabledServices: StateFlow<Set<ServiceId>> = mutableEnabledServices.asStateFlow()
    internal val diagnosticsVisible: StateFlow<Boolean> = mutableDiagnosticsVisible.asStateFlow()

    /** Общая полоса тяжёлых проб: проверка серверов и проверка сервисов не идут вместе. */
    internal val probeLane = ProbeLane()

    fun permissionIntent(): Intent? = VpnService.prepare(context)

    fun start(profileId: String) {
        require(profileId.isNotBlank()) { "Профиль не выбран." }
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.startIntent(context, profileId),
        )
    }

    fun switchProfileIfConnected(profileId: String): Boolean {
        require(profileId.isNotBlank()) { "Профиль не выбран." }
        val currentProfileId = when (val current = mutableState.value) {
            is VpnConnectionState.Connected -> current.profileId
            is VpnConnectionState.Paused -> current.profileId
            else -> return false
        }
        if (currentProfileId == profileId) return false
        start(profileId)
        return true
    }

    fun startForUpdater(profileId: String) {
        require(profileId.isNotBlank()) { "Профиль не выбран." }
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.startIntent(context, profileId, updaterRouting = true),
        )
    }

    fun stop() {
        ContextCompat.startForegroundService(context, ZapretVpnService.stopIntent(context))
    }

    fun resumePaused() {
        if (mutableState.value !is VpnConnectionState.Paused) return
        ContextCompat.startForegroundService(context, ZapretVpnService.resumeIntent(context))
    }

    /** Asks before a setting cuts a call or a download ([SettingRestart]); the main page shows the wait. */
    internal val settingRestart = SettingRestart(::restartNow)

    /** A setting that the running core does not have yet, or a start the person asked for in so many words ([RestartTriggers.USER_REASON]). */
    fun restartIfConnected(reason: String) {
        if (mutableState.value !is VpnConnectionState.Connected) return
        val now = SystemClock.elapsedRealtime()
        when (reason) {
            RestartTriggers.USER_REASON -> restartNow(reason)
            in RestartTriggers.OWN_REASONS -> settingRestart.whenQuiet(reason, now)
            else -> settingRestart.setting(reason, now)
        }
    }

    /** Set by the runtime: the person agreed to leave a line that loses connections. */
    @Volatile
    internal var onLeaveDropping: (() -> Unit)? = null
    internal var onLeaveFull: ((to: String) -> Unit)? = null

    /** «Перейти» of the hint about a server without room. */
    internal fun leaveFullServer(to: String) {
        if (mutableState.value is VpnConnectionState.Connected) onLeaveFull?.invoke(to)
    }

    internal fun leaveDroppingLine() {
        if (mutableState.value is VpnConnectionState.Connected) onLeaveDropping?.invoke()
    }

    private fun restartNow(reason: String) {
        val connected = mutableState.value as? VpnConnectionState.Connected ?: return
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.restartIntent(context, connected.profileId, reason),
        )
    }

    /** Restarts the profile's session in any state: "Подбор" brings the tunnel back after a candidate failed. */
    fun restart(profileId: String, reason: String) {
        require(profileId.isNotBlank()) { "Профиль не выбран." }
        ContextCompat.startForegroundService(context, ZapretVpnService.restartIntent(context, profileId, reason))
    }

    fun restartUpdaterRouting(profileId: String, enabled: Boolean) {
        require(profileId.isNotBlank()) { "Профиль не выбран." }
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.restartIntent(
                context = context,
                profileId = profileId,
                reason = if (enabled) "Временный маршрут updater" else "Завершение маршрута updater",
                updaterRouting = enabled,
            ),
        )
    }

    private val mutableTailnet = MutableStateFlow(TailnetState())
    /** Tailscale inside the running VPN; Off without one. */
    val tailnet: StateFlow<TailnetState> = mutableTailnet.asStateFlow()

    private var tailnetOwner = Long.MIN_VALUE

    /** A session that closes late does not wipe the words of the one after it. */
    @Synchronized
    internal fun publishTailnet(generation: Long, state: TailnetState) {
        if (generation < tailnetOwner) return
        tailnetOwner = generation
        mutableTailnet.value = state
    }

    /** Set by the running VPN: leaves the tailnet, so that this phone goes from the person's list of devices. Blocking. */
    @Volatile
    internal var tailnetLogout: (() -> Unit)? = null

    /** The page a notification asked to open (an id of SettingsPage); the window takes it once. */
    private val mutablePageRequest = MutableStateFlow<String?>(null)
    val pageRequest: StateFlow<String?> = mutablePageRequest.asStateFlow()
    fun requestPage(id: String?) { mutablePageRequest.value = id }

    /** Set by the running VPN: who uses it through one inbound of the home share. */
    @Volatile
    internal var inboundDevicesReader: ((String) -> String)? = null

    /** The core's JSON list of devices behind [inbound], "" without a running VPN. Call it off the main thread. */
    fun inboundDevices(inbound: String): String = inboundDevicesReader?.invoke(inbound).orEmpty()

    fun clearDnsCache() {
        ContextCompat.startForegroundService(context, ZapretVpnService.clearDnsCacheIntent(context))
    }

    fun selectOutbound(profileId: String, groupTag: String, outboundTag: String) {
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.selectIntent(context, profileId, groupTag, outboundTag),
        )
    }

    /**
     * Проверка задержки группы. [only] — только эти серверы (одна страна, результаты поиска
     * или фильтра); пусто — вся группа. Серверы идут по 4 сразу (ParallelProbePlan).
     */
    fun measureGroup(groupTag: String, only: List<String> = emptyList()) {
        val connected = mutableState.value as? VpnConnectionState.Connected ?: return
        if (groupTag.isBlank()) return
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.pingGroupIntent(context, connected.profileId, groupTag, only = only),
        )
    }

    /**
     * «Проверить скорость»: up to eight servers of the group ([only]: one country or the search results), the best by ping first, each a
     * bounded download inside the core; the user's traffic is not switched (user request 2026-12-13, owner chose the core path).
     */
    fun measureSpeed(groupTag: String, only: List<String> = emptyList()) {
        val connected = mutableState.value as? VpnConnectionState.Connected ?: return
        if (groupTag.isBlank()) return
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.pingGroupIntent(context, connected.profileId, groupTag, only = only, speed = true),
        )
    }

    /** Останавливает массовую проверку группы; сервис не будится, если VPN не подключён. */
    fun stopMeasuring(groupTag: String) {
        val connected = mutableState.value as? VpnConnectionState.Connected ?: return
        if (groupTag.isBlank()) return
        ContextCompat.startForegroundService(
            context,
            ZapretVpnService.pingGroupIntent(context, connected.profileId, groupTag, stop = true),
        )
    }

    /** Нажатие на карточку «Доступность сервисов»; без подключённого VPN ничего не делает. */
    fun checkServices() {
        if (mutableState.value !is VpnConnectionState.Connected) return
        val handler = serviceCheckHandler ?: return
        if (handler.first == currentGeneration()) handler.second()
    }

    /**
     * Нажатие «Показать IP» на главном экране: единственный путь, которым приложение
     * обращается к сервису внешнего IP. Без подключённого VPN ничего не делает.
     */
    fun requestExternalIp() {
        if (mutableState.value !is VpnConnectionState.Connected) return
        val handler = externalIpHandler ?: return
        if (handler.first == currentGeneration()) handler.second()
    }

    internal fun registerExternalIpHandler(generation: Long, handler: (() -> Unit)?) {
        externalIpHandler = handler?.let { generation to it }
    }

    internal fun setEnabledServices(ids: Set<ServiceId>) {
        mutableEnabledServices.value = ids
    }

    internal fun registerServiceCheckHandler(generation: Long, handler: (() -> Unit)?) {
        serviceCheckHandler = handler?.let { generation to it }
    }

    internal fun updateServiceAvailability(
        generation: Long,
        transform: (ServiceAvailabilityState) -> ServiceAvailabilityState,
    ) {
        mutableServiceAvailability.update { current ->
            if (generation != currentGeneration()) current else transform(current)
        }
    }

    private var homeShown = false
    private var linkWatched = false

    fun setHomeVisible(visible: Boolean) = wantStatus { homeShown = visible }

    /** A paired PC looks at the live state of this phone (docs/DEVICE_LINK.md): the traffic stream runs as if Home were on the screen. */
    fun setLinkWatched(watched: Boolean) = wantStatus { linkWatched = watched }

    @Synchronized
    private fun wantStatus(change: () -> Unit) {
        change()
        val visible = homeShown || linkWatched
        mutableHomeVisible.value = visible
        if (!visible) {
            synchronized(trafficLock) {
                trafficAccumulator.setStatusStreamActive(currentGeneration(), false)?.let {
                    mutableSessionStats.value = it
                }
            }
        }
    }

    fun setDiagnosticsVisible(visible: Boolean) {
        mutableDiagnosticsVisible.value = visible
        if (!visible) diagnosticsRecorder.publishDiagnosticLogStream(currentGeneration(), false)
    }

    internal fun publish(generation: Long, state: VpnConnectionState) {
        while (true) {
            val previous = latestGeneration.get()
            if (generation < previous) return
            if (latestGeneration.compareAndSet(previous, generation)) break
        }
        val safeState = if (state is VpnConnectionState.Error) {
            val message = ServerAddressRedactor.redact(SecretRedactor.redactInline(state.message))
            val fallbackCode = DiagnosticFailureClassifier.classify(message).supportCode
            state.copy(
                message = message,
                code = VpnFailureCodeSanitizer.sanitize(state.code).ifBlank { fallbackCode },
                technicalDetail = state.technicalDetail
                    ?.let(SecretRedactor::redactInline)
                    ?.let(ServerAddressRedactor::redact)
                    ?.takeIf(String::isNotBlank),
            )
        } else {
            state
        }
        // Publish diagnostics first: StateFlow collectors may resume immediately on
        // the state write and terminal states must already have a terminal attempt.
        diagnosticsRecorder.updateDiagnosticConnectionState(generation, safeState)
        sessionHistory.onState(generation, safeState)
        mutablePathStatus.value = PathStatus.Ok
        mutableState.value = safeState
        if (safeState !is VpnConnectionState.Connected) settingRestart.ended()   // the next start has every setting
        synchronized(trafficLock) {
            when (safeState) {
                is VpnConnectionState.Connected -> {
                    mutableSessionStats.value = trafficAccumulator.start(
                        generation = generation,
                        profileId = safeState.profileId,
                        connectedAtEpochMillis = safeState.connectedAtEpochMillis,
                    )
                }
                is VpnConnectionState.Starting,
                is VpnConnectionState.Stopped,
                is VpnConnectionState.Error,
                is VpnConnectionState.Reconnecting,
                is VpnConnectionState.Paused,
                is VpnConnectionState.Stopping,
                -> mutableSessionStats.value = trafficAccumulator.stop()
            }
        }
        if (
            safeState is VpnConnectionState.Stopped ||
            safeState is VpnConnectionState.Error ||
            safeState is VpnConnectionState.Reconnecting ||
            safeState is VpnConnectionState.Paused
        ) {
            mutableGroups.value = emptyList()
            mutableSlots.value = emptyList()
            mutableServiceAvailability.value = ServiceAvailabilityState.Initial
        }
    }

    /**
     * Провал попытки, после которого сервис остаётся жив и переподключается сам.
     * Диагностика обязана зафиксировать отказ, а состоянием VPN станет
     * [VpnConnectionState.Reconnecting], а не терминальная ошибка.
     */
    internal fun publishRecoverableFailure(generation: Long, failure: VpnConnectionState.Error) =
        diagnosticsRecorder.recordRecoverableFailure(generation, failure)

    /**
     * Опубликовать состояние пути, которое ведёт надзор за путём в акторе (единственный
     * владелец); устаревшее поколение игнорируется, вне «Подключено» путь всегда Ok.
     */
    internal fun publishPathStatus(generation: Long, status: PathStatus) {
        if (generation != currentGeneration()) return
        mutablePathStatus.value = if (mutableState.value is VpnConnectionState.Connected) status else PathStatus.Ok
    }

    internal fun nextGeneration(): Long {
        val generation = latestGeneration.incrementAndGet()
        mutablePathStatus.value = PathStatus.Ok
        diagnosticsRecorder.resetRuntimeMap()
        // Clear the previous session once, before callbacks can publish data for
        // this generation. Repeated Starting progress updates must not erase the
        // initial CommandGroup snapshot when it arrives quickly.
        mutableGroups.value = emptyList()
        mutableSlots.value = emptyList()
        return generation
    }

    internal fun currentGeneration(): Long = latestGeneration.get()

    // ---- Диагностика подключения: ConnectionDiagnosticsRecorder. ----

    internal fun beginConnectionDiagnostic(
        generation: Long,
        trigger: String,
        profileId: String? = null,
    ) {
        diagnosticsRecorder.beginConnectionDiagnostic(generation, trigger, profileId)
        if (generation == currentGeneration()) {
            sessionHistory.open(
                generation,
                trigger,
                DiagnosticRuntimeMap.profileOnly(profileId)?.profile?.profileRef,
            )
        }
    }

    internal fun attachDiagnosticRuntimeMap(generation: Long, runtimeMap: DiagnosticRuntimeMap) {
        diagnosticsRecorder.attachDiagnosticRuntimeMap(generation, runtimeMap)
        // Сначала профиль, затем выбранный сервер (resolve("") даёт цель выбранного outbound).
        sessionHistory.updateTarget(generation, runtimeMap.resolve(""))
    }

    internal fun startConnectionDiagnosticStage(generation: Long, key: String, label: String) =
        diagnosticsRecorder.startConnectionDiagnosticStage(generation, key, label)

    /**
     * Записывает уже завершённую стадию, которая шла параллельно другим
     * (например, проверка конфигурации ядром рядом с созданием TUN-адаптера):
     * последовательная [startConnectionDiagnosticStage] закрыла бы её досрочно.
     * Стадия встаёт в список по времени начала.
     */
    internal fun recordConnectionDiagnosticStage(
        generation: Long,
        key: String,
        label: String,
        startedAtElapsedRealtimeMillis: Long,
        startedAtEpochMillis: Long,
        durationMillis: Long,
        status: DiagnosticStageStatus,
        detail: String? = null,
    ) = diagnosticsRecorder.recordConnectionDiagnosticStage(
        generation,
        key,
        label,
        startedAtElapsedRealtimeMillis,
        startedAtEpochMillis,
        durationMillis,
        status,
        detail,
    )

    internal fun beginConnectionCandidate(generation: Long, candidateAttemptId: Int) =
        diagnosticsRecorder.beginConnectionCandidate(generation, candidateAttemptId)

    internal fun recordConnectionVpnNetwork(
        generation: Long,
        identity: String? = null,
        lost: Boolean = false,
    ) = diagnosticsRecorder.recordConnectionVpnNetwork(generation, identity, lost)

    internal fun finishConnectionDiagnosticStage(
        generation: Long,
        key: String,
        status: DiagnosticStageStatus,
        detail: String? = null,
    ) = diagnosticsRecorder.finishConnectionDiagnosticStage(generation, key, status, detail)

    internal fun cancelCurrentConnectionDiagnostic(reason: String = "superseded") =
        diagnosticsRecorder.cancelCurrentConnectionDiagnostic(reason)

    internal fun beginStopDiagnostic(generation: Long, trigger: String) {
        sessionHistory.onStopRequested(trigger)
        diagnosticsRecorder.beginStopDiagnostic(generation, trigger)
    }

    internal fun startStopDiagnosticStage(generation: Long, key: String, label: String) =
        diagnosticsRecorder.startStopDiagnosticStage(generation, key, label)

    internal fun finishStopDiagnosticStage(generation: Long, key: String, error: Throwable? = null) =
        diagnosticsRecorder.finishStopDiagnosticStage(generation, key, error)

    internal fun completeStopDiagnostic(generation: Long) =
        diagnosticsRecorder.completeStopDiagnostic(generation)

    internal fun publishMessage(message: String) {
        mutableMessage.value = diagnosticsRecorder.logUserMessage(message)
    }

    internal fun publishMessage(generation: Long, message: String) {
        if (generation == currentGeneration()) publishMessage(message)
    }

    /** Решение автоматики без ошибки: только в диагностику, без snackbar. */
    internal fun publishDiagnosticInfo(message: String) {
        diagnosticsRecorder.publishDiagnosticInfo(message)
        sessionHistory.recordKeyEvent(currentGeneration(), message)
    }

    internal fun publishDiagnosticWarning(message: String) {
        diagnosticsRecorder.publishDiagnosticWarning(message)
        sessionHistory.recordKeyEvent(currentGeneration(), message)
    }

    /**
     * Ключевое событие текущей сессии для отчёта (тревога детектора, ручная или
     * автоматическая смена сервера и т. п.). Текст маскируется; попадает только в
     * память, на диск не пишется. [generation] - поколение сессии, к которой
     * относится событие; неизвестное поколение -> самая свежая сессия.
     */
    internal fun recordKeyEvent(generation: Long, text: String) =
        sessionHistory.recordKeyEvent(generation, text)

    /** Отсчёт счётчиков ядра (единый поток CoreSession) в историю сессий. */
    internal fun recordSessionTraffic(
        generation: Long,
        elapsedRealtimeMillis: Long,
        uplinkTotal: Long,
        downlinkTotal: Long,
        proxyUplinkTotal: Long? = null,
        proxyDownlinkTotal: Long? = null,
        proxyConnections: Int? = null,
    ) {
        if (generation == latestGeneration.get()) {
            settingRestart.onTraffic(generation, elapsedRealtimeMillis, (proxyUplinkTotal ?: uplinkTotal) + (proxyDownlinkTotal ?: downlinkTotal))
        }
        sessionHistory.recordTraffic(
            generation,
            elapsedRealtimeMillis,
            uplinkTotal,
            downlinkTotal,
            proxyUplinkTotal,
            proxyDownlinkTotal,
            proxyConnections,
        )
    }

    /** Строка core-лога: важные (уровень <= WARN и маркеры обрыва) копятся всегда, при любом экране. */
    internal fun recordCoreLine(generation: Long, level: Int, message: String) =
        sessionHistory.recordCoreLine(generation, level, message)

    internal fun publishDiagnosticNetwork(generation: Long, state: UnderlyingNetworkState) =
        diagnosticsRecorder.publishDiagnosticNetwork(generation, state)

    internal fun publishVpnSystemPolicy(generation: Long, policy: VpnSystemPolicy) =
        diagnosticsRecorder.publishVpnSystemPolicy(generation, policy)

    internal fun publishEffectiveOverlay(generation: Long, overlay: String) =
        diagnosticsRecorder.publishEffectiveOverlay(generation, overlay)

    internal fun clearCoreDiagnosticLogs(generation: Long) =
        diagnosticsRecorder.clearCoreDiagnosticLogs(generation)

    internal fun publishCoreDiagnosticLog(generation: Long, level: Int, message: String) =
        diagnosticsRecorder.publishCoreDiagnosticLog(generation, level, message)

    internal fun recordCoreFailure(generation: Long, level: Int, message: String) =
        diagnosticsRecorder.recordCoreFailure(generation, level, message)

    internal fun publishCoreDiagnosticLogs(
        generation: Long,
        entries: List<Pair<Int, String>>,
        ingressDropped: Int,
        noise: Map<CoreLogNoise, Int> = emptyMap(),
        failures: Map<ConnectionFailureKey, Int> = emptyMap(),
    ) = diagnosticsRecorder.publishCoreDiagnosticLogs(generation, entries, ingressDropped, noise, failures)

    internal fun publishDiagnosticLogStream(generation: Long, active: Boolean) =
        diagnosticsRecorder.publishDiagnosticLogStream(generation, active)

    // ---- Группы серверов и задержки: LatencyPublisher. ----

    internal fun publishSlots(generation: Long, slots: List<SlotState>) {
        if (generation == latestGeneration.get()) mutableSlots.value = slots
    }

    internal fun publishGroups(generation: Long, groups: List<RuntimeSelectorGroup>) =
        latencyPublisher.publishGroups(generation, groups)

    internal fun beginLatencyProbe(
        generation: Long,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
        only: Set<String>? = null,
    ): Boolean = latencyPublisher.beginLatencyProbe(generation, requestId, groupTag, networkIdentity, only)

    internal fun publishLatencyBatch(
        generation: Long,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
        relay: Map<String, LatencyProbeState> = emptyMap(),
    ) = latencyPublisher.publishLatencyBatch(generation, requestId, groupTag, networkIdentity, relay)

    internal fun completeLatencyProbe(
        generation: Long,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
    ) = latencyPublisher.completeLatencyProbe(generation, requestId, groupTag, networkIdentity)

    internal fun cancelLatencyProbe(
        generation: Long,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
    ) = latencyPublisher.cancelLatencyProbe(generation, requestId, groupTag, networkIdentity)

    internal fun markLatencyStale(generation: Long) = latencyPublisher.markLatencyStale(generation)

    internal fun publishUnreachable(generation: Long, groupTag: String, outboundTag: String, nowEpochMillis: Long) =
        latencyPublisher.publishUnreachable(generation, groupTag, outboundTag, nowEpochMillis)

    internal fun publishSelection(generation: Long, groupTag: String, outboundTag: String) {
        latencyPublisher.publishSelection(generation, groupTag, outboundTag)
        diagnosticsRecorder.targetFor(outboundTag)
            ?.takeIf { it.protocol !in GROUP_PROTOCOLS }
            ?.let { sessionHistory.updateTarget(generation, it) }
    }

    // ---- Трафик и статистика сессии. ----

    internal fun publishStatusStream(generation: Long, active: Boolean) {
        synchronized(trafficLock) {
            trafficAccumulator.setStatusStreamActive(generation, active)?.let {
                mutableSessionStats.value = it
            }
        }
    }

    internal fun publishTraffic(
        generation: Long,
        uploadDelta: Long,
        downloadDelta: Long,
        uploadTotal: Long,
        downloadTotal: Long,
    ) {
        synchronized(trafficLock) {
            trafficAccumulator.updateTraffic(
                generation,
                uploadDelta,
                downloadDelta,
                uploadTotal,
                downloadTotal,
            )?.let { mutableSessionStats.value = it }
        }
    }

    internal fun publishExternalIpLoading(generation: Long) {
        synchronized(trafficLock) {
            trafficAccumulator.beginExternalIp(generation)?.let { mutableSessionStats.value = it }
        }
    }

    internal fun publishExternalIp(generation: Long, externalIp: String?, hiddenByServer: Boolean = false) {
        synchronized(trafficLock) {
            trafficAccumulator.updateExternalIp(generation, externalIp, hiddenByServer)?.let {
                mutableSessionStats.value = it
            }
        }
    }

    internal fun clearConnectionIdentity(generation: Long) {
        synchronized(trafficLock) {
            trafficAccumulator.clearConnectionIdentity(generation)?.let {
                mutableSessionStats.value = it
            }
        }
    }

    fun consumeMessage() {
        mutableMessage.value = null
    }
}

private val GROUP_PROTOCOLS = setOf("selector", "urltest")

internal object VpnFailureCodeSanitizer {
    private val supportCode = Regex("[A-Z]{2,5}-\\d{3}")
    private val hysteriaCodes = HysteriaFailureCode.entries.mapTo(mutableSetOf()) { it.name }

    fun sanitize(value: String): String = value
        .trim()
        .uppercase()
        .takeIf { it.matches(supportCode) || it in hysteriaCodes }
        .orEmpty()
}
