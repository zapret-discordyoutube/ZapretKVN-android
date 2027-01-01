package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.clientreports.judgedBy
import io.github.zapretkvn.android.BuildConfig
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.OutboundDescription
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.SelectorGroup
import io.github.zapretkvn.android.config.TailscaleOverlay
import io.github.zapretkvn.android.diagnostics.CoreDiagnosticBatchCollector
import io.github.zapretkvn.android.diagnostics.VpnRuntimeMetrics
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.engines.failover.SlowThroughputDetector
import io.github.zapretkvn.android.network.DefaultNetworkMonitor
import io.github.zapretkvn.android.network.UnderlyingPolicyKey
import io.github.zapretkvn.android.network.probes.LatencyProbeCoordinator
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.network.probes.ServerLatencyFingerprint
import io.github.zapretkvn.android.network.probes.ServerLatencyReducer
import io.github.zapretkvn.android.network.probes.ServerLatencyStore
import io.github.zapretkvn.android.network.probes.ExternalIpLookup
import io.github.zapretkvn.android.network.probes.VpnExternalIpProbe
import io.github.zapretkvn.android.network.probes.services.AndroidServiceProbePaths
import io.github.zapretkvn.android.network.probes.services.ServiceAvailabilityCoordinator
import io.github.zapretkvn.android.platform.AndroidPlatformAdapter
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import io.github.zapretkvn.android.slots.SlotSelectors
import io.github.zapretkvn.android.slots.ServiceSlotRouter
import io.github.zapretkvn.android.slots.SlotCatalog
import io.github.zapretkvn.android.slots.SlotPlan
import io.github.zapretkvn.android.slots.SlotTraffic
import io.github.zapretkvn.android.tailnet.TailnetPhase
import io.github.zapretkvn.android.tailnet.TailnetState
import io.github.zapretkvn.android.tailnet.TailnetStatusReader
import io.github.zapretkvn.android.vpn.RuntimeSelectorGroup
import io.github.zapretkvn.android.vpn.VpnController
import io.github.zapretkvn.android.vpn.withRelayHistory
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TailscaleStatusHandler
import io.nekohasekai.libbox.TailscaleStatusSubscription
import io.nekohasekai.libbox.TailscaleStatusUpdate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Все ресурсы одного запуска ядра: Android-адаптер и TUN, command server,
 * клиенты libbox, наблюдатели и проверка задержек.
 *
 * Ресурс прикрепляется, только пока сессия не закрывается; иначе он сразу
 * освобождается. [close] идемпотентен, стадии остановки попадают в
 * диагностику остановки, счётчики [VpnRuntimeMetrics] всегда возвращаются к нулю.
 */
internal class CoreSession(
    val profileId: String,
    val profileName: String,
    /**
     * Профиль этой сессии, разобранный один раз при запуске: состав selector-групп
     * не меняется, пока она жива.
     */
    val profileConfig: ParsedConfig,
    val generation: Long,
    val networkMonitor: DefaultNetworkMonitor,
    networkPolicyKey: UnderlyingPolicyKey,
    val outboundDescriptions: Map<String, OutboundDescription>,
    private val selectorGroups: List<SelectorGroup>,
    val primaryGroupTag: String?,
    initialSelectedOutboundTag: String?,
    val runtimeDnsMode: DnsMode,
    val updaterRouting: Boolean,
    private val controller: VpnController,
    private val scope: CoroutineScope,
    private val externalIpProbe: VpnExternalIpProbe,
    private val latencyStore: ServerLatencyStore,
    serviceProbePaths: AndroidServiceProbePaths,
    /** Раздельные серверы этой сессии (docs/SERVICE_SLOTS.md); null — слоты не используются. */
    val slotPlan: SlotPlan? = null,
    /** The user's own «Только IPv4» switch at the start of this session. */
    val userIpv4Only: Boolean = false,
    /** «Адреса для приложений» of this session: a server switch decides with it ([AppsFamilyPolicy]) whether the DNS must be IPv4-only. */
    val appsFamily: String = "auto",
    /** Whether the DNS of this session already hands apps IPv4 answers only (the switch, or a naive line, see NaiveIpv4Policy). */
    val dnsIpv4Applied: Boolean = false,
    /** The running core can be told «IPv4 only for apps» without a restart ([io.github.zapretkvn.android.config.AppsIpv4Mode]). */
    val ipv4ModeReady: Boolean = false,
    /** The Tailscale node runs inside this core. */
    val tailnetOn: Boolean = false,
    /** Whether the network had IPv6 when the config was made. */
    val startedWithIpv6: Boolean = false,
    /** The config holds something of the network of its start ([io.github.zapretkvn.android.network.NetworkRestartPolicy.mayKeep]). */
    val networkBound: Boolean = true,
) : AutoCloseable {
    /** The network this session belongs to; another one after [adoptNetwork]. */
    @Volatile var networkPolicyKey: UnderlyingPolicyKey = networkPolicyKey
        private set

    /** The line answered over the new network: the session goes on there. */
    fun adoptNetwork(key: UnderlyingPolicyKey) {
        networkPolicyKey = key
    }

    /** JSON профиля этой сессии (текст [profileConfig]). */
    val profileJson: String get() = profileConfig.raw

    private val closing = AtomicBoolean(false)
    private val tunCloseStarted = AtomicBoolean(false)
    private val cleanupStarted = AtomicBoolean(false)
    private val cleanupComplete = CountDownLatch(1)
    private val libboxStarted = AtomicBoolean(false)
    private val resourceLock = Any()
    @Volatile private var platform: AndroidPlatformAdapter? = null
    @Volatile private var server: CommandServer? = null
    @Volatile private var groupClient: CommandClient? = null
    private var networkObserver: AutoCloseable? = null
    private var statusObserver: Job? = null
    private var diagnosticsObserver: Job? = null
    private var identityJob: Job? = null
    private var externalIpJob: Job? = null
    private var statusClient: CommandClient? = null
    private var statusClientCounted = false
    /** Отдельный поток CommandLog диагностики: нужен, только когда общий поток [coreLog] её не питает. */
    private var logClient: CommandClient? = null

    /** Потребитель core-лога диагностики учтён в [VpnRuntimeMetrics] (отдельный поток или общий). */
    private var logClientCounted = false

    /**
     * Приёмник диагностики на общем потоке [coreLog]: на старте оба
     * потребителя читают один CommandLog, отдельный поток открывается только при
     * повторном включении диагностики (ему нужен свежий backlog).
     */
    private val diagnosticLogTap = DiagnosticLogTap(controller, generation)

    /**
     * Единственный источник счётчиков трафика сессии. Его питает либо status-клиент
     * главной (1 Гц, прореживается до одного отсчёта в 5 с), либо отдельный
     * [speedMonitorClient] (5 с), но не оба сразу.
     */
    private val trafficFlow = MutableSharedFlow<TrafficSample>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val trafficLock = Any()
    private var lastTrafficEmitElapsed = Long.MIN_VALUE

    /** Экран включён: пока он горит, отсчёты идут и без главной (счётчики накопительные). */
    @Volatile private var screenInteractive = true

    /** Потребитель «умной проверки»: получает (downlinkTotal, connections) с каждым отсчётом. */
    @Volatile private var speedConsumer: ((Long, Int) -> Unit)? = null
    private var speedMonitorClient: CommandClient? = null
    @Volatile private var coreLog: CoreLogPump? = null
    private val runtimeErrorClientAvailable = AtomicBoolean(false)
    @Volatile private var runtimeErrorClientUnavailableCallback: ((String) -> Unit)? = null
    @Volatile private var selectedOutboundTag: String? = initialSelectedOutboundTag
    @Volatile private var stopDiagnosticGeneration = Long.MIN_VALUE

    /** Фактический участник каждой selector-группы по сообщениям ядра. */
    private val runtimeSelection = ConcurrentHashMap<String, String>()

    /**
     * Выбор, скомандованный приложением, и когда. Сообщение групп приходит с
     * задержкой: снимок, сделанный до команды, не должен вернуть старый сервер.
     */
    private val commandedSelection = ConcurrentHashMap<String, Pair<String, Long>>()

    /** Переключения селектора этой сессии идут строго по одному. */
    val switchLock = Mutex()

    /** Отпечатки адресов серверов профиля: ключ сохранённого пинга. */
    val serverFingerprints: Map<String, String> = ServerLatencyFingerprint.of(outboundDescriptions)
    private val latencyProbeCoordinator = LatencyProbeCoordinator(
        generation = generation,
        scope = scope,
        networkMonitor = networkMonitor,
        controller = controller,
        onResults = { relay -> latencyStore.record(profileId, serverFingerprints, relay) },
    )
    /** «Проверить скорость»: a bounded download through each server inside the core, the user's traffic stays put (2026-12-13). */
    private val speedCheckCoordinator = io.github.zapretkvn.android.network.probes.SpeedCheckCoordinator(
        scope = scope,
        lane = controller.probeLane,
        measure = { tag ->
            server?.probeOutboundSpeed(
                tag,
                io.github.zapretkvn.android.network.probes.SpeedCheckPlan.URL,
                io.github.zapretkvn.android.network.probes.SpeedCheckPlan.MAX_BYTES,
                io.github.zapretkvn.android.network.probes.SpeedCheckPlan.MAX_MILLIS,
            )?.bytesPerSecond?.takeIf { it > 0 }
        },
        onResult = { tag, bps -> latencyStore.recordSpeed(profileId, serverFingerprints, mapOf(tag to bps)) },
        onFinished = { measured, total, best ->
            controller.publishMessage(
                generation,
                if (best == null) {
                    "Скорость не измерена: ни один из $total серверов не дал числа."
                } else {
                    "Скорость измерена: $measured из $total. Быстрее всех ${best.first}: ${formatSpeed(best.second)}."
                },
            )
        },
    )

    /** Starts the speed check of [group] ([only]: one country or the search results); false = nothing to measure. */
    fun startSpeedCheck(group: RuntimeSelectorGroup, only: Set<String>?): Int {
        val tags = io.github.zapretkvn.android.network.probes.SpeedCheckPlan.pick(group.items, only)
        if (tags.isEmpty()) return 0
        speedCheckCoordinator.start(tags)
        return tags.size
    }

    fun stopSpeedCheck() = speedCheckCoordinator.stop()

    private fun formatSpeed(bytesPerSecond: Long): String {
        val mb = bytesPerSecond / (1024.0 * 1024.0)
        return if (mb >= 10) "%.0f МБ/с".format(java.util.Locale.ROOT, mb) else "%.1f МБ/с".format(java.util.Locale.ROOT, mb).replace('.', ',')
    }

    private val serviceAvailabilityCoordinator = ServiceAvailabilityCoordinator(
        generation = generation,
        scope = scope,
        networkMonitor = networkMonitor,
        controller = controller,
        paths = serviceProbePaths,
        profileJson = profileJson,
    )
    private val throughputDetector = SlowThroughputDetector()

    /** The server did not answer the check after the user picked it: the list and the saved pings say «Нет ответа». */
    fun recordUnreachable(outboundTag: String, nowEpochMillis: Long, connection: Boolean = true) {
        latencyStore.record(
            profileId,
            serverFingerprints,
            mapOf(outboundTag to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, nowEpochMillis)),
            connection = connection,
        )
    }

    /** A check through this server passed on the running core: its red mark goes (LineMarks). */
    fun recordWorked(outboundTag: String) = latencyStore.recordWorked(serverFingerprints[outboundTag], outboundTag)

    /** The connection of another server works right now: a failure of a line is the line's own. */
    fun recordInternetWorks() = latencyStore.internetWorks()

    init {
        latencyStore.onNetwork(networkMonitor.current.identity)
        controller.registerServiceCheckHandler(generation, serviceAvailabilityCoordinator::requestCheck)
        controller.registerExternalIpHandler(generation, ::requestExternalIp)
        VpnRuntimeMetrics.sessionOpened()
        selectorGroups.forEach { group -> group.default?.let { runtimeSelection[group.tag] = it } }
    }

    val isClosing: Boolean get() = closing.get()

    fun startLatencyProbe(group: RuntimeSelectorGroup, only: Set<String>? = null) =
        latencyProbeCoordinator.start(group, only)

    fun stopLatencyProbe() = latencyProbeCoordinator.stop()

    /** The server alone, before a manual pick moves traffic to it (PreSelectionGate). */
    suspend fun checkServerFirst(groupTag: String, outboundTag: String): RelayVerdict =
        latencyProbeCoordinator.checkOne(groupTag, outboundTag, PreSelectionGate.CHECK_TIMEOUT_MILLIS)

    /**
     * Группы от ядра: запоминается фактический выбор, а сохранённый пинг
     * подставляется сразу, до новой проверки.
     */
    fun onRuntimeGroups(groups: List<RuntimeSelectorGroup>): List<RuntimeSelectorGroup> {
        val now = android.os.SystemClock.elapsedRealtime()
        groups.forEach { group ->
            if (group.selected.isBlank()) return@forEach
            val commanded = commandedSelection[group.tag]
            if (commanded != null && commanded.first != group.selected &&
                now - commanded.second < COMMAND_SETTLE_MILLIS
            ) {
                return@forEach
            }
            runtimeSelection[group.tag] = group.selected
        }
        // Выбор слотов запомнен выше (по нему работает failover слотов), но в списке серверов экрана их selector'ов нет.
        val shown = groups.filterNot { SlotSelectors.isSlotSelector(it.tag) }
        return ServerLatencyReducer.hydrate(shown, latencyStore.forProfile(profileId), serverFingerprints)
    }

    /** Выбранный в ядре участник каждой группы (по последнему сообщению групп). */
    fun runtimeSelections(): Map<String, String> = HashMap(runtimeSelection)

    /** Сервер или идентичность выхода сменились: результаты проверки сервисов устарели. */
    fun markServicesStale() = serviceAvailabilityCoordinator.markStale()

    /** Выход определён: после подключения один раз сама запустится проверка сервисов. */

    /**
     * Ручной запрос внешнего IP (кнопка на главном экране). Один запрос за раз;
     * автоматически, при подключении или переключении сервера, не вызывается.
     */
    fun requestExternalIp() {
        val job = synchronized(resourceLock) {
            if (closing.get() || externalIpJob?.isActive == true) return
            scope.launch(start = CoroutineStart.LAZY) {
                controller.publishExternalIpLoading(generation)
                when (val result = externalIpProbe.lookup()) {
                    is ExternalIpLookup.Found -> controller.publishExternalIp(generation, result.address)
                    ExternalIpLookup.HiddenByServer -> controller.publishExternalIp(generation, null, hiddenByServer = true)
                    ExternalIpLookup.Failed -> controller.publishExternalIp(generation, null)
                }
            }.also { externalIpJob = it }
        }
        job.start()
    }

    /** Сервер сменился: идущий запрос относится к прежнему выходу, его ответ не нужен. */
    fun cancelExternalIpRequest() {
        val job = synchronized(resourceLock) { externalIpJob.also { externalIpJob = null } }
        job?.cancel()
    }

    fun onNetworkChanged() {
        readPauses(newNetwork = true)
        latencyStore.onNetwork(networkMonitor.current.identity)
        latencyProbeCoordinator.onNetworkChanged()
        serviceAvailabilityCoordinator.markStale()
        throughputDetector.reset()
    }

    fun onThroughputSample(nowMillis: Long, downlinkTotal: Long, connections: Int): Boolean =
        throughputDetector.onSample(nowMillis, downlinkTotal, connections)

    fun resetThroughputWindow() = throughputDetector.reset()

    fun selectedOutboundTag(): String? = selectedOutboundTag

    fun outboundType(tag: String): String? = outboundDescriptions[tag]?.type

    /** Until when (elapsed realtime) the core refuses new connections to the silent server; the core drops the hold itself after that. */
    @Volatile private var heldUntil = 0L

    /** Whether new connections to the main server are held back now. */
    val serverHeld: Boolean get() = android.os.SystemClock.elapsedRealtime() < heldUntil

    /**
     * New connections to the main server are refused by the core at once for [millis] (0 = they go again): the server is known to be
     * silent, and every program repeats a failed request. A check of the server itself ([checkServerFirst]) does not pass the hold.
     */
    fun holdServer(millis: Long) {
        val group = primaryGroupTag ?: return
        if (closing.get()) return
        val done = runCatching { server?.holdOutbound(group, millis) ?: error("no core") }
        heldUntil = if (done.isSuccess && millis > 0) android.os.SystemClock.elapsedRealtime() + millis else 0L
    }

    /** The choices of a server made within [millis] leave the open connections on the server they began on (core patch 0054). */
    fun keepOpenConnections(groupTag: String, millis: Long): Boolean =
        !closing.get() && runCatching { server?.keepConnections(groupTag, millis) ?: error("no core") }.isSuccess

    /** Селектор переключён командой приложения: учесть сразу, не дожидаясь сообщения групп. */
    fun recordCommandedSelection(groupTag: String, outboundTag: String) {
        // The core ends the hold with every choice of a server.
        if (groupTag == primaryGroupTag) heldUntil = 0L
        commandedSelection[groupTag] = outboundTag to android.os.SystemClock.elapsedRealtime()
        runtimeSelection[groupTag] = outboundTag
    }

    /** Селектор уже переключён командой и выбор сохранён: зафиксировать в сессии. */
    fun commitSelection(groupTag: String, outboundTag: String) {
        recordCommandedSelection(groupTag, outboundTag)
        if (groupTag == primaryGroupTag) selectedOutboundTag = outboundTag
    }

    /**
     * Отсчёты счётчиков ядра (CommandStatus), накопительные с начала сессии, не чаще
     * одного в ~5 с. Поток открыт, пока сессия живёт и экран включён (или открыты
     * главная/диагностика); при погашенном экране отсчёты не идут и клиент закрыт.
     * `replay = 1`: подписчик сразу получает последний отсчёт - сверяйте его
     * [TrafficSample.elapsedRealtimeMillis] с текущим временем, он может быть старым.
     * Подписка бесплатна: клиентов CommandStatus столько же, сколько без неё.
     */
    fun trafficSamples(): SharedFlow<TrafficSample> = trafficFlow.asSharedFlow()

    /** Последний отсчёт (или null, если ещё не было). */
    fun lastTrafficSample(): TrafficSample? = trafficFlow.replayCache.lastOrNull()

    /**
     * Принять отсчёт от любого из двух клиентов. [throttle] - источник чаще, чем раз в
     * 5 с (status главной): лишние отсчёты отбрасываются.
     */
    /** Сколько байт пришло через серверы за эту сессию (итоги ядра, патч 0006); null — ядро не говорит. */
    fun proxyDownlink(): Long? = runCatching { server?.proxyTraffic() }.getOrNull()?.takeIf { it.available }?.downlinkTotal

    /**
     * Прислал ли сервер naive-линии [tag] в этом запуске хоть байт (патчи ядра 0040 и 0070: forwarder naive-outbound получил его ответ TLS).
     * Это и есть «линия жива, только медленная» для [io.github.zapretkvn.android.network.probes.StartRescue]; без ядра — false.
     */
    fun naiveServerAnswered(tag: String): Boolean = runCatching { server?.naiveServerAnsweredBy(tag) }.getOrNull() == true

    /**
     * Begins to wait for the first byte from the server of the line [tag] (core patch 0077); [address] is its `host:port`, needed for the
     * protocols of sing-box itself.
     */
    fun watchEntry(tag: String, address: String) {
        runCatching { server?.watchEntry(tag, address) }
    }

    /** Opens the connections of a start anew on which the server has said nothing for [quietMillis] (core patch 0089); 0: the start is over, nothing is closed any more. */
    fun freshStart(tag: String, address: String, quietMillis: Long): Int =
        if (closing.get()) 0 else runCatching { server?.freshStart(tag, address, quietMillis) ?: 0 }.getOrDefault(0)

    /** How long after [watchEntry] that byte came; null: nothing came. */
    fun entryAnswerMillis(tag: String, address: String): Long? =
        runCatching { server?.entryAnswer(tag, address) }.getOrNull()?.takeIf { it >= 0 }

    /** How far the first connection to that server came since [watchEntry] (core patch 0088); [kind]: whose hello its client sends. */
    fun entrySteps(tag: String, address: String, kind: String): io.github.zapretkvn.clientreports.EntrySteps =
        io.github.zapretkvn.clientreports.EntrySteps.ofCore(runCatching { server?.entrySteps(tag, address) }.getOrNull().orEmpty(), kind)

    /** Who uses the VPN through one inbound of the home share: the core's JSON (core patch 0047), "" when it cannot say. */
    fun inboundDevices(inbound: String): String =
        if (closing.get()) "" else runCatching { server?.inboundDevices(inbound) }.getOrNull().orEmpty()

    /** Трафик слотов кроме `default` (docs/SERVICE_SLOTS.md); null — слотов нет. */
    private val slotTraffic: SlotTraffic? = slotPlan?.let { plan -> SlotTraffic(ServiceSlotRouter(plan.definitions.ifEmpty { SlotCatalog.builtIn() })) }

    /** Сколько загрузки и открытых потоков приходится на слоты кроме основного; null — слотов нет. */
    fun slotTrafficOutsideDefault(): Pair<Long, Int>? =
        slotTraffic?.let { it.downlinkOutsideDefault() to it.activeOutsideDefault() }

    /**
     * Выборка потоков через прокси: журнал, история, вердикт по видео и закрытие зависших потоков YouTube (плеер
     * получает сброс и открывает новое соединение, не дожидаясь своего долгого таймаута). Прямые вызовы ядра, подписки
     * на соединения нет (I6-05). Зовёт цикл координатора: редко, пока видео нет, и каждые 1,5 с, пока оно идёт.
     */
    fun sampleFlows(): RuntimeLog.FlowSample {
        if (closing.get()) return RuntimeLog.FlowSample(emptyList(), io.github.zapretkvn.runtimelog.SlowVideoDetector.Verdict.Idle)
        takeCoreLog()   // the answers of the DNS name the flows below
        val sample = RuntimeLog.flows(
            runCatching { server?.proxyFlows(RuntimeLog.flowCursor(), RuntimeLog.FLOW_LIMIT) }.getOrNull(),
        )
        slotTraffic?.onSnapshot(sample.active, sample.closed)
        noteMoving(sample.active)
        openFlows = sample.active
        if (sample.active.any { io.github.zapretkvn.android.engines.failover.TalkFlows.goesOn(it) }) controller.settingRestart.onTalk(android.os.SystemClock.elapsedRealtime())
        if (io.github.zapretkvn.clientreports.ReportChecks.zeroDownLive) runCatching { observeZeroDown(sample) }
        if (io.github.zapretkvn.clientreports.ReportChecks.videoNodesLive) runCatching { observeVideoNodes(sample) }
        if (io.github.zapretkvn.clientreports.ReportChecks.udpHourLive) runCatching { observePackets(sample) }
        if (System.currentTimeMillis() - pausesReadAt >= io.github.zapretkvn.clientreports.LinePausesTracker.READ_EVERY_MILLIS) readPauses()
        if (io.github.zapretkvn.clientreports.ReportChecks.foreignConnectedLive) runCatching { observeServerCarries(sample) }
        // Refused before the flow is closed: its next packet would only begin another one, and the program would hear nothing.
        if (sample.silentPackets.isNotEmpty()) {
            runCatching { server?.refusePackets(sample.silentPackets.joinToString("\n"), io.github.zapretkvn.runtimelog.StalledFlowPolicy.PACKETS_REFUSED_SECONDS) }
        }
        if (sample.stalledIds.isNotEmpty()) closeFlows(sample.stalledIds)
        runCatching { observeSilentLine(sample) }
        return sample
    }

    /** The main server has been silent while programs wait for their first byte; null = nowhere. */
    @Volatile var silentLineSink: ((io.github.zapretkvn.outage.SilentLine.Alarm) -> Unit)? = null
    private val silentLine = io.github.zapretkvn.outage.SilentLine()

    /** The exit of the main server loses most new connections; null = nowhere. */
    @Volatile var sickExitSink: ((io.github.zapretkvn.outage.SilentLine.Alarm) -> Unit)? = null
    private val sickExit = io.github.zapretkvn.outage.SickExit()
    private var silentLineTag = ""

    /** When the newest connection through the main server that got an answer was opened (epoch). */
    val newestAnsweredAt: Long get() = silentLine.newestAnsweredAt

    /** From the snapshot this sampling already took (I6-05), so only while the screen is on. */
    private fun observeSilentLine(sample: RuntimeLog.FlowSample) {
        val (tag, _) = FailoverPlanner.reportedServer(profileConfig, runtimeSelections(), primaryGroupTag) ?: return
        val network = networkMonitor.current.identity.toString()
        if ("$tag|$network" != silentLineTag) { silentLine.reset(); sickExit.reset(); silentLineTag = "$tag|$network" }
        val flows = (sample.active + sample.closed).filter { it.outbound == tag && it.network == "tcp" }.map {
            io.github.zapretkvn.outage.SilentLine.Flow(
                id = it.id, destination = it.domain.ifEmpty { it.destination }, createdAt = it.createdAtEpochMillis, closedAt = it.closedAtEpochMillis,
                uplink = it.uplink, downlink = it.downlink,
            )
        }
        val now = System.currentTimeMillis()
        val silent = silentLine.observe(flows, now)
        val sick = if (io.github.zapretkvn.outage.SickExit.ENABLED) sickExit.observe(flows, now) else null
        if (silent != null) silentLineSink?.invoke(silent) else sick?.let { sickExitSink?.invoke(it) }
    }

    /**
     * A new connection to the same server in place of those that have brought nothing for [SILENT_CONNECTION_MILLIS] (core patch 0063, NaiveProxy: all
     * requests live in one connection). What still carries data stays; a server that does not accept the new one changes nothing. [beside]: a download still
     * goes there, so it stays and only new requests take the new connection. 0 = nothing changed. Blocks up to 4 s.
     */
    fun freshConnection(outboundTag: String, beside: Boolean): Int =
        if (closing.get()) 0 else runCatching { server?.freshConnection(outboundTag, SILENT_CONNECTION_MILLIS, beside) ?: 0 }.getOrDefault(0)

    /** Where the windows of [observeVideoNodes] go (the client reporter); null = nowhere. */
    var videoNodesSink: ((tag: String, outboundType: String?, keyFp: String, window: io.github.zapretkvn.clientreports.VideoNodesWindow) -> Unit)? = null
    private val videoNodes = io.github.zapretkvn.clientreports.VideoNodeTracker()

    /** What the YouTube cache nodes answered on the line that carried them (a service slot has its own), from the snapshot already taken (I6-05). */
    private fun observeVideoNodes(sample: RuntimeLog.FlowSample) {
        val now = System.currentTimeMillis()
        val flows = (sample.active + sample.closed).mapNotNull { f ->
            val times = f.times ?: return@mapNotNull null
            if (f.outbound.isEmpty() || f.outbound in NOT_THROUGH_TUNNEL || f.outbound.startsWith("direct")) return@mapNotNull null
            io.github.zapretkvn.clientreports.VideoNodeFlow(
                id = f.id, line = f.outbound, domain = f.domain, closed = f.closedAtEpochMillis > 0, uplink = f.uplink,
                lifeMillis = (if (f.closedAtEpochMillis > 0) f.closedAtEpochMillis else now) - f.createdAtEpochMillis,
                handshakeMillis = times.handshakeMillis, requests = times.requests, answers = times.answers, waits = times.waitsMillis,
                bytes = times.movedBytes, activeMillis = times.activeMillis, unansweredMillis = times.unansweredMillis,
            )
        }
        videoNodes.observe(flows, sample.stalledIds, now).forEach(::tellVideoNodes)
    }

    private fun tellVideoNodes(window: io.github.zapretkvn.clientreports.VideoNodesWindow) {
        val keyFp = runCatching { io.github.zapretkvn.android.clientreports.KeyCredential.fingerprint(profileConfig, window.line) }.getOrDefault("")
        videoNodesSink?.invoke(window.line, FailoverPlanner.typeOf(profileConfig, window.line), keyFp, window)
    }

    /** Where the windows of [observePackets] go (the client reporter); null = nowhere. */
    var udpHourSink: ((tag: String, outboundType: String?, keyFp: String, window: io.github.zapretkvn.clientreports.UdpHourWindow) -> Unit)? = null
    private val udpHour = io.github.zapretkvn.clientreports.UdpHourTracker()
    private val packetLines = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var packetDownlink = emptyMap<String, Long>()
    private var packetsAt = 0L
    private val packetProbeAt = java.util.concurrent.atomic.AtomicLong()

    /**
     * The numbers of UDP over NaiveProxy (core patch 0068), read with the snapshot that is taken anyway. Only lines the service marks as taking packets are
     * asked, and only after a program has sent some there. The round trip is measured on a thread of its own, it takes up to 8 s.
     */
    private fun observePackets(sample: RuntimeLog.FlowSample) {
        val now = System.currentTimeMillis()
        val flows = sample.active + sample.closed
        flows.asSequence().filter { it.network == "udp" && it.outbound !in packetLines }.map { it.outbound }.distinct()
            .filter(io.github.zapretkvn.android.engines.failover.LineScopes::takesPackets).forEach(packetLines::add)
        val elapsed = if (packetsAt == 0L) 0 else now - packetsAt
        val came = flows.filter { it.network == "tcp" && it.outbound !in NOT_THROUGH_TUNNEL }.sumOf { (it.downlink - (packetDownlink[it.id] ?: 0)).coerceAtLeast(0) }
        packetDownlink = flows.associate { it.id to it.downlink }
        packetsAt = now
        val beside = if (elapsed > 0 && came * 1000 / elapsed >= io.github.zapretkvn.clientreports.UdpHourTracker.DOWNLOAD_BYTES_PER_SECOND) elapsed else 0
        for ((index, line) in packetLines.withIndex()) {
            val numbers = packetNumbers(line, probe = false) ?: continue
            udpHour.observe(line, numbers, if (index == 0) beside else 0, now).forEach(::tellPackets)
            val asked = packetProbeAt.get()
            if (numbers.active > 0 && now - asked >= io.github.zapretkvn.clientreports.UdpHourTracker.PROBE_EVERY_MILLIS && packetProbeAt.compareAndSet(asked, now)) {
                kotlin.concurrent.thread(isDaemon = true, name = "udp-round-trip") {
                    packetNumbers(line, probe = true)?.let { udpHour.observe(line, it, 0, System.currentTimeMillis()).forEach(::tellPackets) }
                }
            }
        }
    }

    private fun packetNumbers(line: String, probe: Boolean) =
        if (closing.get()) null else io.github.zapretkvn.clientreports.UdpNumbers.parse(runCatching { server?.packetReport(line, probe) }.getOrNull())

    private fun tellPackets(window: io.github.zapretkvn.clientreports.UdpHourWindow) {
        val keyFp = runCatching { io.github.zapretkvn.android.clientreports.KeyCredential.fingerprint(profileConfig, window.line) }.getOrDefault("")
        udpHourSink?.invoke(window.line, FailoverPlanner.typeOf(profileConfig, window.line), keyFp, window)
    }

    /** Where the windows of [readPauses] go (the client reporter); null = nowhere. */
    var linePausesSink: ((tag: String, outboundType: String?, keyFp: String, transport: String, window: io.github.zapretkvn.clientreports.LinePausesWindow) -> Unit)? = null
    private val linePauses = io.github.zapretkvn.clientreports.LinePausesTracker()

    @Volatile private var pausesReadAt = 0L

    /**
     * The short breaks of the lines (core patch 0081): the core counts them by itself while data moves, here its sums are taken once a minute with the
     * sample of the flows. [newNetwork]: a silence that is going on now belongs to the change of the network.
     */
    private fun readPauses(newNetwork: Boolean = false) {
        if (closing.get()) return
        val now = System.currentTimeMillis()
        pausesReadAt = now
        val said = io.github.zapretkvn.clientreports.LinePauses.parse(runCatching { server?.linePauses(newNetwork) }.getOrNull())
            .mapValues { (_, pauses) -> pauses.judgedBy(phoneTraffic::during) }
        said.values.filter { it.count > 0 }.forEach { p ->
            RuntimeLog.app(4, "паузы линии: 2–5 с ${p.steps[0]}, 5–10 с ${p.steps[1]}, 10–23 с ${p.steps[2]}, дольше ${p.steps[3]}, самая длинная ${p.longestMillis / 1000} с, мимо VPN тоже молчало ${p.besideDead}, не узнать ${p.besideUnknown}, не ожило ${p.broken}")
        }
        said.forEach { (line, pauses) -> runCatching { breaksSink?.invoke(line, pauses) } }
        linePauses.observe(said, now).forEach(::tellPauses)
    }

    private val phoneTraffic = io.github.zapretkvn.clientreports.PhoneTraffic()

    /** The counters of the network card and of this app, beside the sample that is taken anyway: what the phone gets past the VPN (docs/ARCHITECTURE.md). */
    private fun notePhoneTraffic() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        val card = networkMonitor.current.interfaceName ?: return
        val own = android.os.Process.myUid()
        phoneTraffic.note(
            System.currentTimeMillis(), card, android.net.TrafficStats.getTxBytes(card), android.net.TrafficStats.getRxBytes(card),
            android.net.TrafficStats.getUidTxBytes(own), android.net.TrafficStats.getUidRxBytes(own),
        )
    }

    /** Where the breaks of a line go for the person's own history; null = nowhere. */
    var breaksSink: ((line: String, pauses: io.github.zapretkvn.clientreports.LinePauses) -> Unit)? = null

    private fun tellPauses(window: io.github.zapretkvn.clientreports.LinePausesWindow) {
        if (!io.github.zapretkvn.clientreports.ReportChecks.linePausesLive) return
        val keyFp = runCatching { io.github.zapretkvn.android.clientreports.KeyCredential.fingerprint(profileConfig, window.line) }.getOrDefault("")
        val transport = io.github.zapretkvn.android.clientreports.ProbeTargets.of(profileConfig, window.line)?.transport ?: return
        linePausesSink?.invoke(window.line, FailoverPlanner.typeOf(profileConfig, window.line), keyFp, io.github.zapretkvn.clientreports.LinePausesRecord.transportOf(transport), window)
    }

    /** What the WireGuard servers of this session answered, from the stream of the core's log that is open anyway. */
    val wireGuardAnswers = WireGuardAnswers()

    /** Told once per server of this session when it has carried data; null = nowhere. */
    var serverCarriesSink: ((tag: String, outboundType: String?, protocol: String) -> Unit)? = null
    private var carriesTold = ""

    /**
     * The proof that the main server works: a flow of its own brought something back (the snapshot is already taken, I6-05). The check at the
     * start proves less: with a list of networks in the AmneziaWG config it goes past the VPN. A flow of a service on another server does not count.
     */
    private fun observeServerCarries(sample: RuntimeLog.FlowSample) {
        val (tag, type) = FailoverPlanner.reportedServer(profileConfig, runtimeSelections(), primaryGroupTag) ?: return
        if (tag == carriesTold || (sample.active + sample.closed).none { it.outbound == tag && it.downlink > 0 }) return
        carriesTold = tag
        val protocol = io.github.zapretkvn.android.clientreports.ProbeTargets.of(profileConfig, tag)?.protocol ?: return
        ServerCarriesLast.protocol = protocol
        serverCarriesSink?.invoke(tag, type, protocol)
    }

    /** Where the facts of [observeZeroDown] go (the client reporter); null = nowhere. */
    var zeroDownSink: ((tag: String, outboundType: String?, keyFp: String, facts: List<io.github.zapretkvn.clientreports.ZeroDownFact>, aliveDests: Int) -> Unit)? = null
    private val zeroDown = io.github.zapretkvn.clientreports.ZeroDownTracker()
    private var zeroDownLine = ""

    /**
     * Destination networks the current line cannot reach while it reaches others (owner 2026-12-17): from the flows
     * snapshot this sampling already took (no call of its own, I6-05). A new main server starts the tracker over.
     */
    private fun observeZeroDown(sample: RuntimeLog.FlowSample) {
        val (tag, type) = FailoverPlanner.reportedServer(profileConfig, runtimeSelections(), primaryGroupTag) ?: return
        if (tag != zeroDownLine) { zeroDown.resetLine(); zeroDownLine = tag }
        val flows = (sample.active + sample.closed).map { f ->
            io.github.zapretkvn.clientreports.ZeroDownFlow(
                id = f.id, network = f.network, destination = f.destination,
                proxied = f.outbound.isNotEmpty() && f.outbound !in NOT_THROUGH_TUNNEL && !f.outbound.startsWith("direct"),
                createdAtMillis = f.createdAtEpochMillis, closedAtMillis = f.closedAtEpochMillis, uplink = f.uplink, downlink = f.downlink,
            )
        }
        val facts = zeroDown.observe(flows, System.currentTimeMillis())
        if (facts.isEmpty()) return
        val keyFp = runCatching { io.github.zapretkvn.android.clientreports.KeyCredential.fingerprint(profileConfig, tag) }.getOrDefault("")
        val alive = zeroDown.aliveDestinations(facts.first().net)
        ZeroDownLast.facts = facts
        RuntimeLog.app(4, "zero_down: сетей без ответа на текущем сервере ${facts.size}, другие назначения отвечают: $alive")
        zeroDownSink?.invoke(tag, type, keyFp, facts, alive)
    }

    /** The open flows of the newest sample. */
    @Volatile private var openFlows = emptyList<io.github.zapretkvn.runtimelog.FlowSnap>()

    private val lastCame = HashMap<String, Long>()

    /** When every open flow got something last: a line that answers nothing new may still carry an old download or a call. */
    private fun noteMoving(active: List<io.github.zapretkvn.runtimelog.FlowSnap>) = synchronized(lastCame) {
        val before = openFlows.associate { it.id to it.downlink }
        val now = android.os.SystemClock.elapsedRealtime()
        lastCame.keys.retainAll(active.mapTo(HashSet()) { it.id })
        active.forEach { if (it.downlink > (before[it.id] ?: 0L)) lastCame[it.id] = now }
    }

    /** The app left [server] because it does not answer: what got nothing for [ALIVE_MILLIS] is closed, so that the programs ask again at once; what still comes is never cut (owner 2026-12-31). */
    fun leaveDeadServer(server: String): Int = synchronized(lastCame) {
        val since = android.os.SystemClock.elapsedRealtime() - ALIVE_MILLIS
        openFlows.filter { it.outbound == server && it.closedAtEpochMillis == 0L && (lastCame[it.id] ?: 0L) < since }.map { it.id }
    }.let(::closeFlows)

    /** The app left [server] because it is slow: its downloads are closed and asked again through the new one, a call lives on ([io.github.zapretkvn.android.engines.failover.TalkFlows]). */
    fun leaveSlowServer(server: String): Int = closeFlows(io.github.zapretkvn.android.engines.failover.TalkFlows.toClose(openFlows, server))

    /** Закрывает потоки через прокси по идентификаторам из снимка; возвращает число закрытых. */
    fun closeFlows(ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        return runCatching { server?.closeFlows(ids.joinToString("\n")) ?: 0 }.getOrDefault(0)
    }

    private fun acceptTraffic(uplinkTotal: Long, downlinkTotal: Long, connections: Int, throttle: Boolean) {
        if (closing.get()) return
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(trafficLock) {
            val minInterval = if (throttle) SAMPLE_MIN_INTERVAL_MILLIS else SAMPLE_DEDUP_MILLIS
            if (lastTrafficEmitElapsed != Long.MIN_VALUE && now - lastTrafficEmitElapsed < minInterval) return
            lastTrafficEmitElapsed = now
        }
        // Итоги только через прокси — прямой вызов в ядро в момент отсчёта (без подписки
        // на соединения, I6-05): прямой трафик иначе маскирует мёртвый прокси.
        val proxy = runCatching { server?.proxyTraffic() }.getOrNull()?.takeIf { it.available }
        trafficFlow.tryEmit(
            TrafficSample(
                now,
                uplinkTotal,
                downlinkTotal,
                connections,
                proxyUplinkTotal = proxy?.uplinkTotal,
                proxyDownlinkTotal = proxy?.downlinkTotal,
                proxyConnections = proxy?.connections,
            ),
        )
        runCatching { notePhoneTraffic() }
        // Снимок потоков через прокси: прямым вызовом в момент отсчёта, без подписки на соединения (I6-05).
        RuntimeLog.tunnelStats(runCatching { server?.tunnelStats() }.getOrNull())
        RuntimeLog.traffic(
            uplinkTotal,
            downlinkTotal,
            connections,
            proxy?.uplinkTotal,
            proxy?.downlinkTotal,
            proxy?.connections,
        )
        controller.recordSessionTraffic(
            generation,
            now,
            uplinkTotal,
            downlinkTotal,
            proxy?.uplinkTotal,
            proxy?.downlinkTotal,
            proxy?.connections,
        )
        speedConsumer?.invoke(downlinkTotal, connections)
    }

    /**
     * Экран включился или погас. Идёт из потока Android: клиент открывается/закрывается
     * в [scope], а не на вызывающем потоке.
     */
    fun onScreenInteractive(interactive: Boolean) {
        screenInteractive = interactive
        coreLog?.pace(interactive, eager = diagnosticLogTap.enabled)
        runCatching { Libbox.setProcessors(if (interactive) 0 else SCREEN_OFF_PROCESSORS) }
        // The Tailscale node asks its devices every 3 s while a program talks to them; each answer wakes a sleeping phone (core patch 0078).
        runCatching { server?.setQuiet(!interactive) }
        if (closing.get()) return
        scope.launch { reconcileTrafficClient() }
    }

    /**
     * «Умная проверка»: подписка на отсчёты потока [trafficSamples] (раз в ~5 с).
     * Отдельного клиента CommandStatus она не открывает - им управляет экран и главная.
     */
    @Synchronized
    fun openSpeedMonitorClient(onSample: (Long, Int) -> Unit) {
        if (closing.get()) return
        throughputDetector.reset()
        speedConsumer = onSample
        reconcileTrafficClient()
    }

    @Synchronized
    fun closeSpeedMonitorClient() {
        if (speedConsumer == null) return
        speedConsumer = null
        throughputDetector.reset()
    }

    /**
     * Отдельный клиент CommandStatus (5 с) нужен, пока экран горит или открыта диагностика,
     * и только если главная не держит свой status-клиент: тот питает поток сам.
     */
    @Synchronized
    private fun reconcileTrafficClient() {
        val diagnosticsObserved = logClient != null || diagnosticLogTap.enabled
        val wanted = !closing.get() && statusClient == null && (screenInteractive || diagnosticsObserved)
        if (wanted) openTrafficClientLocked() else closeTrafficClientLocked()
    }

    private fun openTrafficClientLocked() {
        if (speedMonitorClient != null) return
        throughputDetector.reset()
        val candidate = Libbox.newCommandClient(
            SpeedMonitorClientHandler(controller, generation) { up, down, connections ->
                acceptTraffic(up, down, connections, throttle = false)
            },
            CommandClientOptions().apply {
                addCommand(Libbox.CommandStatus)
                statusInterval = SPEED_MONITOR_INTERVAL_NANOS
            },
        )
        try {
            candidate.connect()
            if (closing.get()) {
                runCatching { candidate.disconnect() }
                return
            }
            speedMonitorClient = candidate
            VpnRuntimeMetrics.speedMonitorClientOpened()
        } catch (_: Throwable) {
            runCatching { candidate.disconnect() }
        }
    }

    private fun closeTrafficClientLocked() {
        val current = speedMonitorClient ?: return
        speedMonitorClient = null
        runCatching { current.disconnect() }
        VpnRuntimeMetrics.speedMonitorClientClosed()
        throughputDetector.reset()
    }

    fun attachPlatform(candidate: AndroidPlatformAdapter) {
        val accepted = synchronized(resourceLock) {
            if (closing.get()) false else {
                check(platform == null)
                platform = candidate
                true
            }
        }
        if (!accepted) {
            candidate.close()
            throw CancellationException("Запуск отменён до создания TUN.")
        }
    }

    /** This session began while the TUN of the one before was open. */
    @Volatile var startedOverOpenTun = false

    /** A TUN of this session is open. */
    val tunOpen: Boolean get() = platform?.tunOpen == true

    fun platform(): AndroidPlatformAdapter =
        platform ?: throw CancellationException("Android VPN adapter уже закрыт.")

    fun attachServer(candidate: CommandServer) {
        val accepted = synchronized(resourceLock) {
            if (closing.get()) false else {
                check(server == null)
                server = candidate
                true
            }
        }
        if (!accepted) {
            runCatching { candidate.close() }
            throw CancellationException("Запуск command server отменён.")
        }
    }

    fun attachGroupClient(candidate: CommandClient) {
        val accepted = synchronized(resourceLock) {
            if (closing.get()) false else {
                check(groupClient == null)
                groupClient = candidate
                true
            }
        }
        if (!accepted) {
            runCatching { candidate.disconnect() }
            throw CancellationException("Подключение command client отменено.")
        }
    }

    /**
     * Клиент группы: его стрим CommandGroup читает состояние, а команды
     * (`selectOutbound`) идут по тому же соединению. Отдельный клиент под команды
     * не нужен.
     */
    fun groupClient(): CommandClient? = groupClient

    @Volatile private var ipv4Wanted = false
    /** null = the core may still be in the mode of the last session. */
    private var ipv4Told: Boolean? = null
    private val ipv4Lock = kotlinx.coroutines.sync.Mutex()

    /** The active server has no IPv6 ([ipv4Only]) or has it again: one command to the core, no connection is touched. True = something changes. */
    fun tellAppsFamily(ipv4Only: Boolean): Boolean {
        if (!ipv4ModeReady || ipv4Wanted == ipv4Only) return false
        ipv4Wanted = ipv4Only
        sayAppsFamily()
        return true
    }

    /** After the group client is connected, and at every change. */
    fun sayAppsFamily() {
        if (!ipv4ModeReady) return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            ipv4Lock.lock()
            try {
                val wanted = ipv4Wanted
                if (wanted == ipv4Told) return@launch
                val client = groupClient ?: return@launch
                client.setClashMode(if (wanted) io.github.zapretkvn.android.config.AppsIpv4Mode.IPV4 else io.github.zapretkvn.android.config.AppsIpv4Mode.PLAIN)
                ipv4Told = wanted
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                RuntimeLog.app(5, "адреса для приложений: ядро не сменило режим (${error.javaClass.simpleName})")
            } finally {
                ipv4Lock.unlock()
            }
        }
    }

    fun attachNetworkObserver(candidate: AutoCloseable) {
        val accepted = synchronized(resourceLock) {
            if (closing.get()) false else {
                check(networkObserver == null)
                networkObserver = candidate
                true
            }
        }
        if (!accepted) runCatching { candidate.close() }
    }

    fun attachStatusObserver(candidate: Job) = attachJob(candidate) {
        check(statusObserver == null)
        statusObserver = candidate
    }

    fun attachDiagnosticsObserver(candidate: Job) = attachJob(candidate) {
        check(diagnosticsObserver == null)
        diagnosticsObserver = candidate
    }

    fun replaceIdentityJob(candidate: Job) {
        val previous = synchronized(resourceLock) {
            if (closing.get()) null else identityJob.also { identityJob = candidate }
        }
        previous?.cancel()
        if (closing.get()) candidate.cancel()
    }

    private inline fun attachJob(candidate: Job, crossinline attach: () -> Unit) {
        val accepted = synchronized(resourceLock) {
            if (closing.get()) false else {
                attach()
                true
            }
        }
        if (!accepted) candidate.cancel()
    }

    fun markLibboxStarted() {
        if (!closing.get() && libboxStarted.compareAndSet(false, true)) {
            VpnRuntimeMetrics.libboxOpened()
        }
    }

    fun enableStopDiagnostics(generation: Long) {
        stopDiagnosticGeneration = generation
    }

    /** Закрывает TUN немедленно; остальное освобождает [close]. */
    fun closeTun() {
        runCatching { videoNodes.take(System.currentTimeMillis()).forEach(::tellVideoNodes) }
        runCatching {
            val now = System.currentTimeMillis()
            packetLines.forEach { line -> packetNumbers(line, probe = false)?.let { udpHour.observe(line, it, 0, now).forEach(::tellPackets) } }
            udpHour.take(now).forEach(::tellPackets)
        }
        runCatching {
            readPauses()
            linePauses.take(System.currentTimeMillis()).forEach(::tellPauses)
        }
        closing.set(true)
        if (!tunCloseStarted.compareAndSet(false, true)) return
        timedStopStage("close_tun", "Закрытие Android TUN") {
            val current = synchronized(resourceLock) { platform.also { platform = null } }
            current?.close()
        }
    }

    private var tailnetStatus: TailscaleStatusSubscription? = null

    /** The words of the Tailscale node come by themselves when they change: a subscription on the group client, no asking by a timer. */
    @Synchronized
    fun openTailnet() {
        if (!tailnetOn || closing.get() || tailnetStatus != null) return
        controller.publishTailnet(generation, TailnetState(TailnetPhase.Starting))
        val handler = object : TailscaleStatusHandler {
            override fun onStatusUpdate(status: TailscaleStatusUpdate?) {
                if (closing.get()) return
                val state = status?.endpoints()?.let(TailnetStatusReader::read) ?: return
                if (state.phase != controller.tailnet.value.phase) RuntimeLog.app(4, "Tailscale: ${state.phase}, устройств ${state.devices.size}")
                controller.publishTailnet(generation, state)
            }

            override fun onError(message: String?) {
                if (!closing.get()) RuntimeLog.app(3, "Tailscale: состояние недоступно: $message")
            }
        }
        tailnetStatus = runCatching { groupClient?.subscribeTailscaleStatus(handler) }
            .onFailure { RuntimeLog.app(3, "Tailscale: подписка на состояние не открылась: ${it.message}") }.getOrNull()
    }

    /** Removes this phone from the person's tailnet; the files of the login go at the next start. */
    fun logoutTailnet() {
        if (!tailnetOn || closing.get()) return
        runCatching { groupClient?.tailscaleLogout(TailscaleOverlay.TAG) }.onFailure { RuntimeLog.app(3, "Tailscale: выход: ${it.message}") }
    }

    @Synchronized
    private fun closeTailnet() {
        if (!tailnetOn) return
        runCatching { tailnetStatus?.close() }
        tailnetStatus = null
        controller.publishTailnet(generation, TailnetState())
    }

    @Synchronized
    fun openStatusClient() {
        if (closing.get() || statusClient != null) return
        val candidate = Libbox.newCommandClient(
            StatusClientHandler(controller, generation) { up, down, connections ->
                acceptTraffic(up, down, connections, throttle = true)
            },
            CommandClientOptions().apply {
                addCommand(Libbox.CommandStatus)
                statusInterval = STATUS_INTERVAL_NANOS
            },
        )
        try {
            candidate.connect()
            if (closing.get()) {
                runCatching { candidate.disconnect() }
                return
            }
            statusClient = candidate
            statusClientCounted = true
            VpnRuntimeMetrics.statusClientOpened()
            controller.publishStatusStream(generation, true)
            // Главная питает поток сама: отдельный 5-секундный клиент больше не нужен.
            reconcileTrafficClient()
        } catch (_: Throwable) {
            runCatching { candidate.disconnect() }
            controller.publishStatusStream(generation, false)
        }
    }

    @Synchronized
    fun closeStatusClient() {
        val current = statusClient
        statusClient = null
        runCatching { current?.disconnect() }
        if (statusClientCounted) {
            statusClientCounted = false
            VpnRuntimeMetrics.statusClientClosed()
        }
        controller.publishStatusStream(generation, false)
        // Главная скрыта: если экран горит, поток продолжит отдельный 5-секундный клиент.
        if (current != null) reconcileTrafficClient()
    }

    @Synchronized
    fun openLogClient() {
        if (closing.get() || logClient != null || diagnosticLogTap.enabled) return
        val candidate = Libbox.newCommandClient(
            DiagnosticLogClientHandler(controller, generation),
            CommandClientOptions().apply { addCommand(Libbox.CommandLog) },
        )
        try {
            candidate.connect()
            if (closing.get()) {
                runCatching { candidate.disconnect() }
                return
            }
            logClient = candidate
            logClientCounted = true
            VpnRuntimeMetrics.logClientOpened()
            controller.publishDiagnosticLogStream(generation, true)
            reconcileTrafficClient()
        } catch (_: Throwable) {
            runCatching { candidate.disconnect() }
            controller.publishDiagnosticLogStream(generation, false)
        }
    }

    @Synchronized
    fun closeLogClient() {
        val current = logClient
        logClient = null
        diagnosticLogTap.enabled = false
        runCatching { current?.disconnect() }
        if (logClientCounted) {
            logClientCounted = false
            VpnRuntimeMetrics.logClientClosed()
        }
        controller.publishDiagnosticLogStream(generation, false)
        reconcileTrafficClient()
    }

    /**
     * Постоянный наблюдатель ошибок ядра. Без него сессия не публикуется как
     * подключённая: отказы серверов иначе некому было бы увидеть.
     *
     * [mirrorDiagnostics] — тот же стрим питает и журнал диагностики (вместо
     * второго CommandLog-клиента). Открывать нужно до запуска сервиса: так
     * диагностика получает стартовые строки с первой.
     */
    @Synchronized
    fun openRuntimeErrorClient(
        onLogs: (Long, List<String>) -> Unit,
        onUnavailable: (Long, String) -> Unit,
        mirrorDiagnostics: Boolean = false,
    ) {
        if (closing.get() || coreLog != null) return
        if (VpnTestHooks.consumeHysteriaFailureObserverConnectFailure()) {
            throw RuntimeErrorObserverUnavailableException()
        }
        val mirror = mirrorDiagnostics && logClient == null && !diagnosticLogTap.enabled
        if (mirror) diagnosticLogTap.enabled = true
        runtimeErrorClientUnavailableCallback = { message -> onUnavailable(generation, message) }
        val core = server ?: throw RuntimeErrorObserverUnavailableException()
        val lines = CoreLogLines(
            generation = generation,
            onLogs = onLogs,
            onEntry = { line ->
                // Подробный журнал на диске: весь поток ядра, без отбора по числу строк.
                RuntimeLog.core(line.level, line.message, line.epochMillis)
                wireGuardAnswers.note(line.message)
                controller.recordCoreFailure(generation, line.level, line.message)
                // Важные строки копятся всегда, а не только пока открыта диагностика.
                controller.recordCoreLine(generation, line.level, line.message)
            },
            diagnostics = diagnosticLogTap,
        )
        try {
            coreLog = CoreLogPump(core, lines::accept).also { it.pace(screenInteractive, eager = diagnosticLogTap.enabled) }
            RuntimeLog.takeWaiting = takeWaiting
            runtimeErrorClientAvailable.set(true)
            if (mirror) {
                logClientCounted = true
                VpnRuntimeMetrics.logClientOpened()
                controller.publishDiagnosticLogStream(generation, true)
            }
        } catch (error: Throwable) {
            if (mirror) diagnosticLogTap.enabled = false
            throw RuntimeErrorObserverUnavailableException(error)
        }
    }

    /** Lines of the core that wait in it: with the screen on they come with the other samples, with it off only what has to be acted on. */
    fun takeCoreLog() = coreLog?.drain()
    private val takeWaiting: () -> Unit = { takeCoreLog() }

    fun requireRuntimeErrorClient() {
        if (closing.get()) throw CancellationException("VPN-сессия уже закрывается.")
        if (coreLog == null || !runtimeErrorClientAvailable.get()) {
            throw RuntimeErrorObserverUnavailableException()
        }
    }

    fun simulateFailureLogDisconnect() {
        if (!BuildConfig.DEBUG || closing.get()) return
        if (runtimeErrorClientAvailable.getAndSet(false)) {
            runtimeErrorClientUnavailableCallback?.invoke("CommandLog test disconnect")
        }
    }

    override fun close() {
        closing.set(true)
        if (!cleanupStarted.compareAndSet(false, true)) {
            cleanupComplete.await()
            return
        }
        try {
            timedStopStage("close_latency_probe", "Остановка проверки задержек") {
                latencyProbeCoordinator.close()
                serviceAvailabilityCoordinator.close()
            }
            closeTun()
            timedStopStage("close_observers", "Остановка callback и фоновых задач") {
                val jobs = synchronized(resourceLock) {
                    listOfNotNull(statusObserver, diagnosticsObserver, identityJob, externalIpJob).also {
                        statusObserver = null
                        diagnosticsObserver = null
                        identityJob = null
                        externalIpJob = null
                    }
                }
                jobs.forEach(Job::cancel)
            }
            timedStopStage("close_clients", "Отключение клиентов libbox") {
                closeTailnet()
                closeStatusClient()
                closeSpeedMonitorClient()
                synchronized(this) { closeTrafficClientLocked() }
                closeLogClient()
                runtimeErrorClientAvailable.set(false)
                runtimeErrorClientUnavailableCallback = null
                runCatching { coreLog?.close() }
                coreLog = null
                if (RuntimeLog.takeWaiting === takeWaiting) RuntimeLog.takeWaiting = null
                val groups = synchronized(resourceLock) { groupClient.also { groupClient = null } }
                runCatching { groups?.disconnect() }
            }
            timedStopStage("close_libbox_service", "Остановка сервиса libbox") {
                runCatching { server?.closeService() }.getOrThrow()
            }
            if (libboxStarted.compareAndSet(true, false)) VpnRuntimeMetrics.libboxClosed()
            timedStopStage("close_command_server", "Закрытие command server") {
                val current = synchronized(resourceLock) { server.also { server = null } }
                runCatching { current?.close() }.getOrThrow()
            }
            // Монитор принадлежит рантайму и переживает сессию: его наблюдатель
            // нужен восстановлению после отказа. Сессия снимает только свою подписку.
            timedStopStage("close_network", "Отписка от мониторинга сети") {
                val observer = synchronized(resourceLock) { networkObserver.also { networkObserver = null } }
                runCatching { observer?.close() }
            }
        } finally {
            VpnRuntimeMetrics.sessionClosed()
            cleanupComplete.countDown()
        }
    }

    private inline fun timedStopStage(key: String, label: String, action: () -> Unit) {
        val diagnosticGeneration = stopDiagnosticGeneration
        if (diagnosticGeneration != Long.MIN_VALUE) {
            controller.startStopDiagnosticStage(diagnosticGeneration, key, label)
        }
        val error = runCatching(action).exceptionOrNull()
        if (diagnosticGeneration != Long.MIN_VALUE) {
            controller.finishStopDiagnosticStage(diagnosticGeneration, key, error)
        }
    }

    internal companion object {
        const val STATUS_INTERVAL_NANOS = 1_000_000_000L

        /** Outbounds that do not go through the line (zero_down counts only flows through the tunnel). */
        val NOT_THROUGH_TUNNEL = setOf("block", "dns-out", "dns", "reject", TailscaleOverlay.TAG)

        /** Отсчёт «умной проверки»: окно 20 с — это 4 отсчёта. */
        const val SPEED_MONITOR_INTERVAL_NANOS = 5_000_000_000L

        /** A connection to the server without a byte for so long is replaced when the line is suspected ([freshConnection]). */
        const val SILENT_CONNECTION_MILLIS = 5_000L

        /** The Go core with the screen off: a few packets a second need no thread on every processor of the phone. */
        const val SCREEN_OFF_PROCESSORS = 2

        /** Источник чаще 5 с (status главной, 1 Гц) прореживается до одного отсчёта в этот срок. */
        const val SAMPLE_MIN_INTERVAL_MILLIS = 4_500L

        /** A flow that got something within this time is alive. */
        const val ALIVE_MILLIS = 15_000L

        /** Два клиента не должны дать два отсчёта подряд при переключении источника. */
        const val SAMPLE_DEDUP_MILLIS = 1_500L
        const val MAX_FAILURE_LOG_BATCH_LINES = 32

        /** Столько снимок групп, противоречащий команде, считается устаревшим. */
        const val COMMAND_SETTLE_MILLIS = 3_000L
    }
}

/** Команды ядра к Android-стороне: только остановка сервиса. */
internal class CoreServerHandler(
    private val onServiceStop: () -> Unit,
) : CommandServerHandler {
    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
        available = false
        enabled = false
    }

    override fun serviceReload() = throw UnsupportedOperationException("Reload выполняет Android-сервис.")
    override fun serviceStop() = onServiceStop()
    override fun setSystemProxyEnabled(enabled: Boolean) {
        check(!enabled) { "Системный proxy не поддерживается." }
    }
    override fun writeDebugMessage(message: String) = Unit
    override fun triggerNativeCrash() = throw UnsupportedOperationException("Отладочный крэш ядра отключён.")
    override fun connectSSHAgent(): Int = throw UnsupportedOperationException("SSH-агент недоступен на Android.")
}

internal abstract class BaseClientHandler : CommandClientHandler {
    override fun connected() = Unit
    override fun disconnected(message: String) = Unit
    override fun setDefaultLogLevel(level: Int) = Unit
    override fun clearLogs() = Unit
    override fun writeLogs(messageList: LogIterator) = Unit
    override fun writeStatus(message: StatusMessage) = Unit
    override fun initializeClashMode(modeList: StringIterator, currentMode: String) = Unit
    override fun updateClashMode(newMode: String) = Unit
    override fun writeConnectionEvents(events: ConnectionEvents) = Unit
    override fun writeGroups(message: OutboundGroupIterator) = Unit
    override fun writeOutbounds(message: OutboundGroupItemIterator) = Unit
}

private class StatusClientHandler(
    private val controller: VpnController,
    private val generation: Long,
    private val onSample: (uplinkTotal: Long, downlinkTotal: Long, connections: Int) -> Unit,
) : BaseClientHandler() {
    override fun writeStatus(message: StatusMessage) {
        if (generation != controller.currentGeneration() || !message.trafficAvailable) return
        VpnRuntimeMetrics.updateTraffic(message.uplinkTotal, message.downlinkTotal)
        controller.publishTraffic(
            generation = generation,
            uploadDelta = message.uplink,
            downloadDelta = message.downlink,
            uploadTotal = message.uplinkTotal,
            downloadTotal = message.downlinkTotal,
        )
        onSample(message.uplinkTotal, message.downlinkTotal, maxOf(message.connectionsIn, message.connectionsOut))
    }
}

private class SpeedMonitorClientHandler(
    private val controller: VpnController,
    private val generation: Long,
    private val onSample: (uplinkTotal: Long, downlinkTotal: Long, connections: Int) -> Unit,
) : BaseClientHandler() {
    override fun writeStatus(message: StatusMessage) {
        if (generation != controller.currentGeneration() || !message.trafficAvailable) return
        // connectionsIn — трекеры traffic manager-а: каждое маршрутизированное
        // соединение; connectionsOut — только соединения route ConnectionManager.
        onSample(message.uplinkTotal, message.downlinkTotal, maxOf(message.connectionsIn, message.connectionsOut))
    }
}

/** Публикация строк core-лога в диагностику; общая для отдельного и для общего потока CommandLog. */
internal class DiagnosticLogTap(
    private val controller: VpnController,
    private val generation: Long,
    @Volatile var enabled: Boolean = false,
) {
    fun clearLogs() {
        if (enabled) controller.clearCoreDiagnosticLogs(generation)
    }

    /** Сборщик пачки строк или `null`, если диагностика сейчас не читает лог. */
    fun newBatch(): CoreDiagnosticBatchCollector? = if (enabled) CoreDiagnosticBatchCollector() else null

    fun publish(collector: CoreDiagnosticBatchCollector) {
        val batch = collector.result()
        controller.publishCoreDiagnosticLogs(generation, batch.entries, batch.droppedLines, batch.noise, batch.failures)
    }

    fun disconnected() {
        if (enabled) controller.publishDiagnosticLogStream(generation, false)
    }
}

private class DiagnosticLogClientHandler(
    controller: VpnController,
    generation: Long,
) : BaseClientHandler() {
    private val tap = DiagnosticLogTap(controller, generation, enabled = true)

    override fun disconnected(message: String) = tap.disconnected()

    override fun clearLogs() = tap.clearLogs()

    override fun writeLogs(messageList: LogIterator) {
        val collector = tap.newBatch() ?: return
        while (messageList.hasNext()) {
            val entry = messageList.next()
            collector.add(entry.level, entry.message)
        }
        tap.publish(collector)
    }
}

internal class GroupClientHandler(
    private val controller: VpnController,
    private val generation: Long,
    private val descriptions: Map<String, OutboundDescription>,
    private val primaryGroupTag: String?,
    private val onGroups: (List<RuntimeSelectorGroup>) -> List<RuntimeSelectorGroup>,
) : BaseClientHandler() {
    override fun writeGroups(message: OutboundGroupIterator) {
        val groups = buildList {
            while (message.hasNext()) {
                val group = message.next()
                val items = buildList {
                    val iterator = group.items
                    while (iterator.hasNext()) {
                        val item = iterator.next()
                        val description = descriptions[item.tag]
                        add(
                            RuntimeOutboundItem(
                                tag = item.tag,
                                type = item.type.ifBlank { description?.type ?: "unknown" },
                                endpoint = description?.endpoint,
                            ).withRelayHistory(item.urlTestTime, item.urlTestDelay),
                        )
                    }
                }
                add(
                    RuntimeSelectorGroup(
                        tag = group.tag,
                        type = group.type,
                        selected = group.selected,
                        selectable = group.selectable,
                        items = items,
                        primary = group.tag == primaryGroupTag,
                    ),
                )
            }
        }
        controller.publishGroups(generation, onGroups(groups))
    }
}

/** The protocol of the last server this process saw carrying data (the instrumented test reads it; nothing else). */
internal object ServerCarriesLast {
    @Volatile
    var protocol: String = ""
}

/** The last `zero_down` facts this process found (diagnostics and the instrumented test read it; nothing else). */
internal object ZeroDownLast {
    @Volatile
    var facts: List<io.github.zapretkvn.clientreports.ZeroDownFact> = emptyList()
}
