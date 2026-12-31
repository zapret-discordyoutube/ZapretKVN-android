package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.AppsFamilyPolicy
import io.github.zapretkvn.android.diagnostics.RuntimeErrors
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.diagnostics.VpnFailureStates
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.engines.failover.FailbackPlan
import io.github.zapretkvn.android.engines.failover.LatencyHint
import io.github.zapretkvn.android.engines.failover.LineScopes
import io.github.zapretkvn.android.engines.failover.PlannedRestart
import io.github.zapretkvn.android.engines.failover.SlowServerSwitchEngine
import io.github.zapretkvn.android.engines.failover.SlowServerSwitchPolicy
import io.github.zapretkvn.android.engines.failover.SlowSwitchGate
import io.github.zapretkvn.android.engines.failover.SlowSwitchSnapshot
import io.github.zapretkvn.android.engines.failover.YoutubeSwitchEngine
import io.github.zapretkvn.android.engines.failover.YoutubeSwitchGate
import io.github.zapretkvn.android.engines.failover.YoutubeSwitchOutcome
import io.github.zapretkvn.android.engines.failover.YoutubeSwitchPolicy
import io.github.zapretkvn.android.engines.failover.YoutubeWedgeNotice
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import io.github.zapretkvn.android.network.probes.LivenessResult
import io.github.zapretkvn.android.slots.SlotIds
import io.github.zapretkvn.android.slots.SlotPlanner
import io.github.zapretkvn.android.slots.ForeignServers
import io.github.zapretkvn.android.slots.SlotServerHealth
import io.github.zapretkvn.android.slots.slotServerHealth
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.slots.runtime.SlotCoordinator
import io.github.zapretkvn.android.slots.runtime.SlotRuntimeHost
import io.github.zapretkvn.android.slots.youtube.YoutubeSlotSwitchHost
import io.github.zapretkvn.android.slots.SlotTraffic
import io.github.zapretkvn.networkbootstrap.ServerNameRegistry
import io.github.zapretkvn.android.vpn.PathStatus
import io.github.zapretkvn.android.vpn.VpnController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import io.github.zapretkvn.outage.LineVerdict
import io.github.zapretkvn.outage.OutageStep
import io.github.zapretkvn.outage.OutageWatch
import io.github.zapretkvn.outage.ServerCheck
import io.github.zapretkvn.runtimelog.SlowVideoDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Операции актора, нужные смене сервера работающей сессии. */
internal interface ServerSwitchOps : RuntimeActorOps {
    /** Отказ работающей сессии, который автоматика исправить не может. */
    fun terminateSession(session: CoreSession, code: HysteriaFailureCode, message: String)

    /** Команда пришла, когда VPN выключен: сервис, поднятый ради неё, завершается. */
    fun stopIfIdle(startId: Int)

    /** Ручной выбор отменяет отложенную замену сервера после отказа запуска. */
    fun clearPendingReplacement()

    /** Ядро не приняло команду выбора: полный перезапуск с тем же профилем. */
    fun relaunchAfterSelectFailure(session: CoreSession, startId: Int)

    /** Жизненный цикл занят: не Running, идёт восстановление или дебаунс сети. */
    fun lifecycleBusy(): Boolean
}

/**
 * Смена сервера работающей сессии: ручной выбор, failover по подсказкам ядра с
 * проверкой связи и «умная проверка» скорости. Все три идут через один
 * [ServerSwitcher] и одну очередь операций.
 *
 * Состояние (текущая операция, код пробы, антифлап «умной проверки») меняется
 * только в акторе. Из потоков libbox/Android читаются лишь volatile-флаги
 * настройки и экрана. Фоновые операции возвращают результат в актор через
 * [postToActor].
 */
internal class ServerSwitchCoordinator(
    private val scope: CoroutineScope,
    private val container: AppContainer,
    private val sessions: SessionSlot,
    private val controller: VpnController,
    private val host: RuntimeHost,
    private val ops: ServerSwitchOps,
    private val switcher: ServerSwitcher,
    private val supervisor: PathSupervisor,
    private val log: RuntimeTimeline,
    private val onExitChanged: (CoreSession) -> Unit,
    private val postToActor: (() -> Unit) -> Unit,
    private val clock: () -> Long,
    /**
     * EPOCH time for everything that is saved or shown as a measurement: the latency store judges a failure's age against
     * System.currentTimeMillis, while [clock] is the actor's monotonic one (a failure stamped with it never counted as recent,
     * 2026-11-30: manual pick, slots, and the startup fallback of 0.6.81 first).
     */
    private val epochClock: () -> Long = { System.currentTimeMillis() },
    /** The way back to the home computer (HomeLanTracker.returnIfHomeAnswers): on the sampling step, only while the screen is on. */
    private val homeReturnTick: (suspend (CoreSession) -> Unit)? = null,
    /**
     * The running session's server is confirmed dead and has no spare line. When that server is the home computer, the ordinary
     * subscription takes over at once (HomeLanTracker.fallbackFromSilentHome), not only at the next start: on 2026-12-22 the
     * computer lost its own server and the phone stayed on it for three minutes until the person reconnected by hand.
     */
    private val onDeadWithoutSpare: (suspend (CoreSession) -> Unit)? = null,
    /**
     * The server of a WORKING connection is confirmed dead (owner 2026-12-22: the service must see such a line in the reports, until
     * then only a failed start was reported): the session, the server's tag, its outbound type and the code of the failure. Once per silence.
     */
    private val onServerDied: ((CoreSession, String, String?, HysteriaFailureCode, Boolean) -> Unit)? = null,
    /** The server told of by [onServerDied] answers again in the same session. */
    private val onServerReturned: ((String) -> Unit)? = null,
) {
    private enum class Operation { Select, Probe, Failover, Smart }

    private var operationJob: Job? = null
    private var operationKind: Operation? = null
    private var probeCode = HysteriaFailureCode.TARGET_NETWORK_TIMEOUT
    private val healthVerifier = SessionHealthVerifier(container)

    /** Антифлап «умной проверки» переживает переподключения. */
    private val smartPolicy = SlowServerSwitchPolicy { clock() }
    private val preSelection = PreSelectionGate { clock() }

    /** Антифлап и метки «плох для YouTube»: тоже переживают переподключения. */
    private val youtubePolicy = YoutubeSwitchPolicy { clock() }

    /** Вердикты по видео для проверки кандидата после переключения (только последний нужен). */
    private val videoVerdicts = Channel<SlowVideoDetector.Verdict>(Channel.CONFLATED)

    private var videoJob: Job? = null

    /**
     * Возврат на свой сервер после автозамены (владелец 2026-12-11): выбор человека хранится отдельно от текущего, после
     * ухода с него из-за сбоя он изредка проверяется (3, 5, 10, 20, потом каждые 30 мин, не дольше суток) и, как только
     * отвечает, соединение возвращается на него. Проверки идут только на шаге цикла выборки, то есть пока экран горит:
     * своего таймера нет (I6-03). Состояние на диске по профилю: FailbackStore.
     */
    private val failback = FailbackPlan()
    private var failbackProfile: String? = null
    private var failbackJob: Job? = null

    /** A line the service calls full ([io.github.zapretkvn.android.engines.failover.LineWeights]) is left once a better one answers; see [leaveFullTick]. */
    private var leaveFullJob: Job? = null
    private var leaveFullNextAt = 0L
    private var leaveRestartingJob: Job? = null
    private var leaveRestartingNextAt = 0L
    private val restartSpread = Math.random()

    init {
        controller.onLeaveFull = { to -> postToActor { sessions.active()?.let { leaveFullServer(it, to) } } }
        controller.onLeaveDropping = { postToActor { sessions.active()?.let(::leaveDropping) } }
    }
    @Volatile private var returnToPickEnabled = true

    /** The rules of a server outage (module :outage, the same as on Windows): when it begins, when it is over, that it is told once. */
    private val outage = OutageWatch()

    /** The dead server the service has already been told about in this silence. */
    private var reportedDead: String? = null

    /** The person's pick kept although it did not answer its check: until it answers, its silence is no «stopped answering». */
    private var unansweredPick: String? = null

    /** The person picks another server while the current one is silent: if the pick fails, the silence is still there. */
    private var silentBeforeSelect = false

    /** What a failed check of the line means: does data come meanwhile, has the silence lasted long enough. */
    private val lineVerdict = LineVerdict()

    /** Пассивный детектор «подключено, но данные не идут»; без таймеров и своих запросов. */
    private val stallDetector = StallDetector()

    private var trafficJob: Job? = null

    /** The suspicion that is being checked, when a download still goes through the line ([StallKind.NewUnanswered]). */
    private var besideDownload: StallEvent.Suspected? = null

    /** Когда пользователю в последний раз предложили закрыть зависший YouTube (не чаще раза в 10 минут). */
    @Volatile private var wedgeNoticeShownAt: Long? = null

    /** Раздельные серверы: состояние слотов, их failover, закрепления (docs/SERVICE_SLOTS.md). */
    private val slots = SlotCoordinator(scope, controller, switcher, SlotHostImpl(), clock)

    /** «Сервер не отвечает» показано пользователю (только в акторе). */
    private var pathStatus = PathStatus.Ok

    // Читаются из потоков libbox/Android: только volatile-флаги.
    @Volatile private var smartSwitchEnabled = true
    @Volatile private var youtubeSwitchEnabled = false
    @Volatile private var screenInteractive = true

    // ---- Общее ----

    /** Per profile: when its subscription was last fetched because a line failed (at most once per [REFRESH_ON_FAILURE_MILLIS]). */
    private val refreshedOnFailure = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * A failed line's subscription is fetched again in the background (vpnbot coordinator 2026-12-03: apps kept dialling deleted lines). The
     * switch itself does not wait (fast failover; the actor is never blocked): when the fetch lands, the lines the service removed are put in
     * [RemovedLines] and are never picked again in this session; the next session starts from the fresh profile. Same rule as Windows 0.9.15.
     */
    private fun refreshAfterFailure(session: CoreSession) {
        val profileId = session.profileId
        val last = refreshedOnFailure[profileId]
        if (last != null && clock() - last < REFRESH_ON_FAILURE_MILLIS) return
        refreshedOnFailure[profileId] = clock()
        val before = RemovedLines.outboundTags(session.profileJson)
        scope.launch {
            val rewritten = runCatching { container.subscriptionAutoRefresher.refreshOne(profileId, REFRESH_ON_FAILURE_MILLIS) }.getOrDefault(false)
            if (!rewritten) return@launch
            val after = runCatching { RemovedLines.outboundTags(container.profileStore.read(profileId).json) }.getOrDefault(emptySet())
            val removed = if (after.isEmpty()) emptySet() else before - after
            RemovedLines.add(removed)
            timeline("Подписка обновлена после сбоя сервера: убрано серверов, которых больше нет в подписке: ${removed.size}.")
        }
    }

    fun currentPlan(session: CoreSession, serverId: String? = null): FailoverPlan? {
        return FailoverPlanner.plan(session.profileConfig, session.runtimeSelections(), session.primaryGroupTag, serverId)
    }

    fun latencyHints(profileId: String): Map<String, LatencyHint> =
        container.serverLatencyStore.failoverHints(profileId)

    private fun isCurrent(session: CoreSession): Boolean =
        sessions.active() === session && session.generation == controller.currentGeneration() && !ops.stopInProgress

    /**
     * Одна операция над селектором за раз: новая сначала отменяет предыдущую и
     * дожидается её отката. Приоритет задаёт порядок: ручной выбор и failover
     * вытесняют пробу «умной проверки», а не наоборот.
     */
    private fun runOperation(kind: Operation, block: suspend (previous: Job?) -> Unit) {
        val previous = operationJob
        previous?.cancel()
        operationKind = kind
        operationJob = scope.launch { block(previous) }
    }

    fun cancelOperation() {
        operationJob?.cancel()
        operationJob = null
        operationKind = null
    }

    private fun operationActive(): Boolean = operationJob?.isActive == true

    // ---- Ручной выбор сервера ----

    fun onSelect(profileId: String, groupTag: String, outboundTag: String, startId: Int) {
        if (ops.stopInProgress) return
        val session = sessions.active()
        // Connected публикуется стартером чуть раньше, чем актор узнаёт об итоге
        // попытки: активной сессии текущего поколения для выбора достаточно.
        if (session == null || session.profileId != profileId ||
            session.generation != controller.currentGeneration()
        ) {
            controller.publishMessage(
                if (ops.phase == RuntimePhase.Idle) "Активный VPN-профиль не найден." else "Сервер можно выбрать после подключения.",
            )
            ops.stopIfIdle(startId)
            return
        }
        supervisor.reset()
        stallDetector.reset(keepCooldown = false)
        silentBeforeSelect = pathStatus == PathStatus.Lost || (silentBeforeSelect && pathStatus == PathStatus.Switching)
        setLinkLost(session, false, "сервер выбран вручную")
        ops.clearPendingReplacement()
        session.resetThroughputWindow()
        // Ручной выбор фиксируется на 30 минут; failover это не затрагивает.
        smartPolicy.onManualSelection()
        timeline("Сервер выбран вручную: ${server(outboundTag)}.")
        setPathStatus(session, PathStatus.Switching, "сервер выбран вручную")
        runOperation(Operation.Select) { previous ->
            previous?.cancelAndJoin()
            // Сначала сервер проверяется отдельно, трафик не двигается: мёртвый сервер не замораживает связь на ~20 с
            // (решение владельца 14.11.2026). Повторный выбор того же сервера в течение 2 минут идёт без проверки.
            if (preSelection.shouldCheck(outboundTag)) {
                timeline("Сервер ${server(outboundTag)}: проверка перед переключением, трафик не двигается.")
                val verdict = session.checkServerFirst(groupTag, outboundTag)
                if (preSelection.refuses(outboundTag, verdict)) {
                    postToActor { onSelectRefused(session, groupTag, outboundTag) }
                    return@runOperation
                }
            }
            // Транзакция выбора (SelectionTransaction): выбор закрепляется после
            // проверки; мёртвый сервер возвращает прежний, сбой не по вине сервера
            // оставляет выбор с предупреждением.
            val transaction = SelectionTransaction<CoreSession>(
                outboundTag,
                verify = ::verifyCandidate,
                evidence = { current ->
                    RuntimeErrors.bestEvidence(controller.runtimeErrors.forGeneration(current.generation))
                },
                plan = { current, tag -> currentPlan(current, tag) },
            )
            val outcome = switcher.switchOrRollback(
                session,
                groupTag,
                outboundTag,
                SwitchVerifier { candidateSession, json -> transaction.check(candidateSession, json) },
            )
            postToActor { onSelectDone(session, groupTag, outboundTag, outcome, transaction.warning, startId) }
        }
    }

    /** The server did not answer the test before the switch: traffic never moved, the previous server stays. */
    private fun onSelectRefused(session: CoreSession, groupTag: String, outboundTag: String) {
        if (sessions.active() !== session || session.generation != controller.currentGeneration()) return
        val now = epochClock()
        controller.publishUnreachable(session.generation, groupTag, outboundTag, now)
        val toSilent = silentBeforeSelect
        backToPrevious(session, "прежний сервер сохранён")
        timeline("Выбранный ${server(outboundTag)} не ответил на проверку до переключения: прежний сервер не тронут.")
        controller.publishMessage(
            "Сервер ${server(outboundTag)} не ответил, соединение осталось на прежнем. " +
                "Если он точно рабочий, выберите его ещё раз: приложение попробует без предварительной проверки.",
        )
        if (!toSilent) host.showForeground(ForegroundState.Connected)
    }

    /** The pick did not work and the previous server is back: all is well, unless that server was silent itself; then it is asked now. */
    private fun backToPrevious(session: CoreSession, reason: String) {
        if (!silentBeforeSelect) {
            setPathStatus(session, PathStatus.Ok, reason)
            return
        }
        silentBeforeSelect = false
        setPathStatus(session, PathStatus.Checking, reason)
        tryServer(session)
    }

    private fun onSelectDone(
        session: CoreSession,
        groupTag: String,
        outboundTag: String,
        outcome: SwitchOutcome,
        checkError: Throwable?,
        startId: Int,
    ) {
        if (sessions.active() !== session || session.generation != controller.currentGeneration()) return
        when (outcome) {
            SwitchOutcome.Committed -> {
                notePersonConnected(session, outboundTag)
                if (checkError == null) session.recordWorked(outboundTag)
                unansweredPick = outboundTag.takeIf { checkError != null }
                silentBeforeSelect = false
                setPathStatus(session, PathStatus.Ok, "выбранный сервер подключён")
                host.showForeground(ForegroundState.Connected)
                controller.clearConnectionIdentity(session.generation)
                onExitChanged(session)
                ensureIpv4Policy(session, outboundTag)
                if (checkError != null) {
                    val failure = VpnFailureStates.from(checkError)
                    timeline("Выбранный ${server(outboundTag)} не ответил на проверку связи (${failure.code}); выбор оставлен.")
                    controller.publishMessage(
                        "Сервер ${server(outboundTag)} не ответил на проверку связи, но остаётся выбранным. " +
                            "Если сайты не открываются, выберите другой. ${failure.message}",
                    )
                }
            }
            is SwitchOutcome.RolledBack -> {
                // Прежний сервер возвращён: путь тот же, что был до выбора; профиль
                // не менялся — отказавший сервер не становился выбранным.
                val toSilent = silentBeforeSelect
                backToPrevious(session, "прежний сервер возвращён")
                val dead = generateSequence(outcome.error) { it.cause }.filterIsInstance<DeadServerException>().firstOrNull()
                val failure = VpnFailureStates.from(dead?.cause ?: outcome.error)
                if (dead != null) {
                    // The row must say why the pick did not stay: «Нет ответа» instead of the old number.
                    val now = epochClock()
                    controller.publishUnreachable(session.generation, groupTag, outboundTag, now)
                    if (!toSilent) session.recordInternetWorks() // the previous server carries the traffic again
                    session.recordUnreachable(outboundTag, now)
                }
                timeline("Выбранный ${server(outboundTag)} не прошёл проверку связи (${dead?.code?.name ?: failure.code}): прежний сервер возвращён.")
                controller.publishMessage(
                    if (dead != null) {
                        "Сервер ${server(outboundTag)} не ответил, соединение осталось на прежнем. ${dead.explanation()}"
                    } else {
                        "Сервер ${server(outboundTag)} не прошёл проверку связи, оставлен прежний. ${failure.message}"
                    },
                )
                if (!toSilent) host.showForeground(ForegroundState.Connected)
            }
            is SwitchOutcome.CoreUnreachable -> {
                // Команда в ядро не прошла: состояние селектора неизвестно — полный перезапуск.
                ops.relaunchAfterSelectFailure(session, startId)
            }
        }
    }

    // ---- Надзор за сервером работающей сессии ----

    fun onCoreHints(generation: Long, hints: List<PathHint>) {
        val session = sessions.active() ?: return
        if (session.generation != generation || !isCurrent(session)) return
        slots.onHints(session, hints, mainServerOf(session))
        // Только что выбранный сервер ещё поднимает соединения, и его таймауты в логе —
        // не повод для пробы: она отменила бы сам выбор.
        if (operationKind == Operation.Select && operationActive()) return
        // The silent server is held back and has its own checks: a complaint of the core says nothing new.
        if (waitingForServer(session)) return
        for (hint in hints) {
            val decision = supervisor.onHint(hint) { currentPlan(session, hint.outboundTag) }
            when (decision) {
                is PathDecision.Ignore -> Unit
                is PathDecision.Probe -> {
                    timeline("${server(decision.serverId)}: ${hint.code.name} в логе ядра — проверка связи.")
                    startProbe(session, decision, hint.code)
                    return
                }
                else -> {
                    apply(session, decision, hint.code)
                    return
                }
            }
        }
    }

    /**
     * Подсказки об отказе сервера, на котором сидит слот. Основной selector не затрагивается: его ведёт [supervisor].
     * Решение о переносе принимает чистая [SlotFailoverPolicy]; здесь только команда selector'а слота и строка в журнал.
     */
    /** Закрепления слотов из настроек: бегущая сессия двигает слот сразу, без перезапуска. */
    fun onSlotPins(pins: Map<String, String>) {
        slots.onPins(sessions.active(), pins)
    }

    /** Сервер основного selector'а сессии: слоты уходят от него и обходят его. */
    private fun mainServerOf(session: CoreSession): String? =
        session.primaryGroupTag?.let { session.runtimeSelections()[it] }

    private fun startProbe(session: CoreSession, decision: PathDecision.Probe, code: HysteriaFailureCode, suspected: StallEvent.Suspected? = null) {
        if (pathStatus == PathStatus.Ok) setPathStatus(session, PathStatus.Checking, "проверка связи")
        probeCode = code
        val beside = besideDownload
        runOperation(Operation.Probe) { previous ->
            previous?.cancelAndJoin()
            // A new connection to the same server ends at the same exit.
            if (suspected?.kind != StallKind.SickExit) replaceStuckConnection(session, decision.serverId, beside)
            val result = judgeLine(session, suspected)
            postToActor { onProbeDone(session, decision.episode, result) }
        }
    }

    /** The check of the line and, when it fails, what that means ([LineVerdict]). [suspected]: what started it; null = a complaint of the core. */
    private suspend fun judgeLine(session: CoreSession, suspected: StallEvent.Suspected?): LivenessResult {
        // Twice: the first check takes up to 10 s when sites are silent, so the second one asks at another moment.
        if (suspected?.kind == StallKind.SickExit) return container.vpnLivenessProbe.checkMost().let { if (it is LivenessResult.Dead) container.vpnLivenessProbe.checkMost() else it }
        val early = suspected?.kind == StallKind.Waiting
        val beside = suspected?.takeIf { it.kind == StallKind.NewUnanswered }
        val unansweredSince = clock() - (beside?.silentForMillis ?: 0)
        val unansweredSinceEpoch = epochClock() - (beside?.silentForMillis ?: 0)
        suspend fun answer() = ask {
            if (beside == null) lineVerdict.afterFailedCheck(clock(), early)
            else lineVerdict.afterFailedCheckBesideDownload(clock(), unansweredSince, session.newestAnsweredAt >= unansweredSinceEpoch)
        }
        ask { lineVerdict.checkBegins(clock()) }
        while (true) {
            val result = container.vpnLivenessProbe.check()
            if (result !is LivenessResult.Dead) return result
            when (answer()) {
                LineVerdict.Answer.Dead -> return result
                LineVerdict.Answer.Carries -> return LivenessResult.Carries(result.detail)
                LineVerdict.Answer.AskAgain -> nextSample(session)
            }
        }
    }

    /** The next sample of the traffic, which comes anyway every 1.5-5 s: no timer of its own. Without samples (the screen went off) the wait ends too. */
    private suspend fun nextSample(session: CoreSession) {
        val after = clock()
        withTimeoutOrNull(LineVerdict.SAMPLE_WAIT_MILLIS) { session.trafficSamples().first { it.elapsedRealtimeMillis > after } }
    }

    /**
     * NaiveProxy puts every request into one connection to the server; when it goes dead on a lossy path, the line looks dead although a new
     * connection works (2026-12-27). The core opens the new one first and closes only what has been silent, so the check that follows judges the server
     * and not the stuck connection.
     */
    private suspend fun replaceStuckConnection(session: CoreSession, serverId: String, suspected: StallEvent.Suspected?) {
        val beside = suspected?.kind == StallKind.NewUnanswered
        val changed = withContext(Dispatchers.IO) { session.freshConnection(serverId, beside) }
        if (changed == 0) return
        // The requests that wait in the old connection: their programs repeat them at once, in the new one.
        if (beside) session.closeFlows(suspected?.waiting.orEmpty())
        timeline("${server(serverId)}: " + if (beside) "новые запросы без ответа, для них открыто новое соединение, загрузки идут дальше." else "соединение с сервером замолчало, открыто новое.")
    }

    private fun onProbeDone(session: CoreSession, episode: Long, result: LivenessResult) {
        if (!isCurrent(session)) {
            supervisor.abandon()
            return
        }
        val probed = currentPlan(session)
        val sick = result is LivenessResult.Dead && result.detail.startsWith("sick_exit")
        val leave = !sick || probed != null && leavesSickExit(session, probed)
        val decision = supervisor.onProbeResult(
            episode = episode,
            alive = result !is LivenessResult.Dead || !leave,
            plan = currentPlan(session),
            hints = latencyHints(session.profileId),
            carries = result is LivenessResult.Carries,
        )
        when (result) {
            is LivenessResult.Alive -> {
                timeline(
                    "Сервер отвечает (${result.endpoint}, ${result.elapsedMillis} мс): ложная тревога, переключения нет.",
                )
                unansweredPick = null
                setLinkLost(session, false, "сервер ответил на проверку")
            }
            is LivenessResult.Carries -> onLineCarries(session, result)
            LivenessResult.Unknown -> {
                timeline("VPN-сеть Android недоступна для проверки; переключения нет.")
                if (pathStatus == PathStatus.Checking) setPathStatus(session, PathStatus.Ok, "проверка не выполнена")
            }
            is LivenessResult.Dead -> if (!leave) {
                timeline("Выход сервера теряет новые соединения (${result.detail}), линии с другим сервером нет: остаёмся.")
                if (pathStatus == PathStatus.Checking) setPathStatus(session, PathStatus.Ok, "замены с другим сервером нет")
            } else if (decision is PathDecision.Switch) {
                reportDead(session, decision.fromId, probed?.currentType, probeCode)
            } else if (decision is PathDecision.Ignore) {
                timeline("Сервер не отвечает (${result.detail}); подходящей замены нет, остаёмся.")
                // Сервер подтверждённо мёртв, а автоматике действовать нечем: статус не «Подключено».
                if (decision.reason in PathSupervisor.DEAD_UNRECOVERED_REASONS) {
                    onServerSilent(session, probed?.currentId, probed?.currentType, probeCode, "сервер не отвечает, замены нет")
                }
            }
        }
        apply(session, decision, probeCode, (result as? LivenessResult.Dead)?.detail)
        besideDownload = null
    }

    private fun onLineCarries(session: CoreSession, result: LivenessResult.Carries) {
        timeline("Проверка не получила ответа (${result.detail}), но через сервер идут данные: линия работает, переключения нет.")
        unansweredPick = null
        setLinkLost(session, false, "данные через сервер идут")
    }

    /**
     * Запуск закончился на резервном сервере. Сообщение приходит раньше итога
     * попытки, поэтому сверяется поколение, а не активная сессия.
     */
    fun onStartupFallback(session: CoreSession, deadIds: List<String>, toId: String, code: HysteriaFailureCode) {
        if (session.generation != controller.currentGeneration() || ops.stopInProgress) return
        supervisor.markDead(deadIds)
        // Owner 2026-11-30: a server that failed its start check is remembered between starts, not only in memory: the next
        // start within the failure TTL skips its full check (speed-up (c), StartupFallbackPolicy.isKnownDead) and goes
        // straight to a spare line. The list says «Нет ответа», as after a failed manual pick.
        val now = epochClock()
        deadIds.forEach { id ->
            session.recordUnreachable(id, now)
            session.primaryGroupTag?.let { controller.publishUnreachable(session.generation, it, id, now) }
        }
        session.recordWorked(toId)
        timeline(
            "Запуск: ${deadIds.joinToString { server(it) }} не прошли проверку (${code.name}); " +
                "подключение через ${server(toId)}, ядро не перезапускалось.",
        )
        bindFailback(session)
        // The first dead line is the profile's own selection: on an install that has no pick recorded yet it is the pick.
        if (failback.pickId.isEmpty()) deadIds.firstOrNull()?.let { failback.personConnected(it) }
        deadIds.forEach { noteLeftFailed(session, it, toId) }
    }

    fun onInjectedFailure(session: CoreSession, code: HysteriaFailureCode) {
        if (!isCurrent(session)) return
        val plan = currentPlan(session) ?: return
        val decision = if (code in PathSupervisor.SWITCHABLE_FAILURES) {
            supervisor.onConfirmedFailure(plan, latencyHints(session.profileId))
        } else {
            supervisor.onHint(PathHint(plan.currentId, plan.currentType, code)) { plan }
        }
        apply(session, decision, code)
    }

    fun onInjectedHint(session: CoreSession, code: HysteriaFailureCode) {
        val plan = currentPlan(session) ?: return
        onCoreHints(session.generation, listOf(PathHint(plan.currentId, plan.currentType, code)))
    }

    private fun apply(
        session: CoreSession,
        decision: PathDecision,
        code: HysteriaFailureCode,
        detail: String? = null,
    ) {
        when (decision) {
            is PathDecision.Ignore, is PathDecision.Probe -> Unit
            is PathDecision.Terminate -> ops.terminateSession(session, decision.code, decision.message)
            is PathDecision.Switch -> {
                refreshAfterFailure(session)
                setPathStatus(session, PathStatus.Switching, "переключение сервера")
                timeline(
                    "${server(decision.fromId)} не отвечает${detail?.let { " ($it)" }.orEmpty()}: " +
                        "переключение на ${server(decision.toId)}.",
                )
                val startedAt = clock()
                // What still comes through the line that is left ends where it began; the silent rest is closed after the move ([CoreSession.leaveDeadServer]).
                session.keepOpenConnections(decision.groupTag, KEEP_OPEN_MILLIS)
                besideDownload = null
                runOperation(Operation.Failover) { previous ->
                    previous?.cancelAndJoin()
                    val outcome = switcher.switchOrRollback(
                        session,
                        decision.groupTag,
                        decision.toId,
                        SwitchVerifier { candidateSession, json -> verifyCandidate(candidateSession, json) },
                    )
                    postToActor {
                        onSwitchDone(session, decision.episode, decision.fromId, decision.toId, code, startedAt, outcome)
                    }
                }
            }
        }
    }

    private fun onSwitchDone(
        session: CoreSession,
        episode: Long,
        fromId: String,
        toId: String,
        code: HysteriaFailureCode,
        startedAt: Long,
        outcome: SwitchOutcome,
    ) {
        if (!isCurrent(session)) {
            supervisor.abandon()
            return
        }
        when (outcome) {
            SwitchOutcome.Committed -> {
                supervisor.onSwitchResult(episode, committed = true)
                currentPlan(session)?.groupTag?.let { session.keepOpenConnections(it, 0) }
                session.leaveDeadServer(fromId)
                noteLeftFailed(session, fromId, toId)
                // From the alarm on; what the core saw of the silence before it is joined to the same break ([BreakHistory.add]).
                (clock() - startedAt).let { lasted ->
                    container.breakHistory.add(
                        io.github.zapretkvn.clientreports.LineBreak(epochClock() - lasted, lasted / 1000.0, fromId, io.github.zapretkvn.clientreports.BreakEnd.OtherServer, io.github.zapretkvn.core.uimodel.ServerName.parse(toId).title),
                    )
                }
                session.recordUnreachable(fromId, epochClock())
                session.recordWorked(toId)
                unansweredPick = null
                // Общий бюджет автоматики: «умная проверка» после автозамены выдерживает свою
                // паузу и считает переключение в часовом лимите — без второго переключения подряд.
                smartPolicy.onSwitch()
                controller.publishDiagnosticWarning(
                    "Выполнено одно автоматическое переключение сервера (${code.name}) за " +
                        "${clock() - startedAt} мс; ядро не перезапускалось.",
                )
                session.resetThroughputWindow()
                stallDetector.reset()
                setLinkLost(session, false, "переключение на ${server(toId)}")
                controller.clearConnectionIdentity(session.generation)
                onExitChanged(session)
                ensureIpv4Policy(session, toId)
            }
            is SwitchOutcome.RolledBack -> {
                supervisor.onSwitchResult(episode, committed = false)
                onServerSilent(session, fromId, null, code, "резервный сервер не прошёл проверку")
                timeline(
                    "Резервный ${server(toId)} тоже не прошёл проверку " +
                        "(${VpnFailureStates.from(outcome.error).code}): вероятно, сбой сети. " +
                        "Остаёмся на ${server(fromId)}, автоматика ждёт восстановления.",
                )
            }
            is SwitchOutcome.CoreUnreachable -> {
                supervisor.onSwitchResult(episode, committed = false)
                timeline("Ядро не приняло команду переключения; перезапуск VPN.")
                ops.restart(
                    profileId = session.profileId,
                    reason = "Перезапуск после сбоя управления ядром",
                    startId = 0,
                    updaterRouting = null,
                    expectedGeneration = session.generation,
                )
            }
        }
    }

    /**
     * A naive line became the active server while this session's DNS still hands apps IPv6 answers: the naive entries refuse
     * IPv6 destinations and an app does not fall back (field log 2026-11-29). The DNS rules are fixed when the core starts,
     * but both forms stand in it and the mode of the core chooses ([io.github.zapretkvn.android.config.AppsIpv4Mode], 0.8.3): nothing is restarted and no
     * connection is cut (owner 2026-12-31). A profile that uses the modes for its own ends still needs one restart; the other way round nothing is
     * restarted (IPv4-only is harmless).
     */
    private fun ensureIpv4Policy(session: CoreSession, toTag: String) {
        val rowHasIpv6 = AppsFamilyPolicy.rowHasIpv6(session.profileConfig.root, toTag, container.clientReporter.serverIds::lookupRunning, container.rowCaps::hasIpv6)
        // A start on a network without IPv6 already applied IPv4 only (dnsIpv4Applied, returned below), so only the row decides here.
        val needed = AppsFamilyPolicy.ipv4For(session.appsFamily, rowHasIpv6, uplinkIpv6 = true)
        if (session.dnsIpv4Applied) return
        if (session.ipv4ModeReady) {
            if (session.tellAppsFamily(needed)) timeline(if (needed) "Сервер ${server(toTag)} без IPv6: приложениям отдаются только адреса IPv4, соединения не прерваны." else "У сервера ${server(toTag)} есть IPv6: приложениям снова отдаются оба вида адресов.")
            return
        }
        if (!needed) return
        timeline("Сервер ${server(toTag)} без IPv6: приложениям отдаются только адреса IPv4, перезапуск VPN.")
        ops.restart(
            profileId = session.profileId,
            reason = RestartTriggers.NAIVE_IPV4_REASON,
            startId = 0,
            updaterRouting = null,
            expectedGeneration = session.generation,
        )
    }

    /** Проверка кандидата после команды селектора: тот же DNS/HTTPS, что при подключении. */
    private suspend fun verifyCandidate(session: CoreSession, candidateJson: String) {
        if (VpnTestHooks.consumeHysteriaReplacementFailure()) {
            throw IllegalStateException("Injected Hysteria replacement readiness failure.")
        }
        if (VpnTestHooks.consumeSwitchVerificationSuccess()) return
        val dnsServer = session.platform().internalDnsServer
            ?: throw IllegalStateException("libbox не передал внутренний DNS TUN.")
        val trigger = if (operationKind == Operation.Select) io.github.zapretkvn.clientreports.AttemptBlock.SWITCH else io.github.zapretkvn.clientreports.AttemptBlock.FAILOVER
        healthVerifier.verify(session, ParsedConfig.parse(candidateJson), dnsServer, reportStages = false, trigger = trigger)
    }

    // ---- Пассивный детектор «связь пропала при статусе Подключено» ----

    /**
     * Отсчёт счётчиков ядра (в акторе). Источник — единый поток трафика сессии,
     * см. подписку в [onSessionActivated]. Погасший экран отсчёты не принимает.
     */
    fun onTrafficSample(session: CoreSession, sample: TrafficSample) {
        if (!isCurrent(session)) return
        // replay=1 отдаёт новому подписчику последний отсчёт, он может быть старым.
        if (!screenInteractive || clock() - sample.elapsedRealtimeMillis > StallDetector.MAX_GAP_MILLIS) {
            stallDetector.reset()
            lineVerdict.reset()
            return
        }
        lineVerdict.onSample(sample.proxyView().downlinkTotal, sample.elapsedRealtimeMillis)
        onStallEvent(session, stallDetector.onSample(sample))
    }

    /** Таймауты собственного DNS слотов из лога ядра: первый признак мёртвого сервера слота (в акторе). */
    fun onSlotDnsFailures(generation: Long, slotIds: Set<String>) {
        val session = sessions.active() ?: return
        if (session.generation != generation || !isCurrent(session)) return
        slots.onSlotDnsFailures(session, slotIds, mainServerOf(session))
    }

    /** Нетегированные отказы DNS по таймауту из лога ядра (в акторе). */
    fun onDnsFailures(generation: Long, hint: DnsFailureHint) {
        val session = sessions.active() ?: return
        if (session.generation != generation || !isCurrent(session) || !screenInteractive) return
        val now = clock()
        for (name in hint.names) {
            val event = stallDetector.onDnsFailure(now, name) ?: continue
            onStallEvent(session, event)
            return
        }
    }

    /** Сеть под сессией сменилась: окна детектора начинаются заново, антифлап тревог сохраняется. */
    fun onNetworkReplaced() {
        stallDetector.reset()
        lineVerdict.reset()
        // The silence was measured on the network that is gone.
        sessions.active()?.takeIf { outage.silent && isCurrent(it) }?.let(::tryServer)
    }

    private fun onStallEvent(session: CoreSession, event: StallEvent?) {
        when (event) {
            null -> Unit
            StallEvent.Recovered -> setLinkLost(session, false, "входящий трафик снова идёт")
            is StallEvent.Suspected -> onStallSuspected(session, event)
        }
    }

    /**
     * Накопились пассивные признаки обрыва: тот же путь, что у подсказки ядра,
     * то есть одна проба [VpnLivenessProbe] через текущий сервер; мёртв — обычный
     * failover с проверкой кандидата. Никаких периодических проб и веера серверов.
     */
    private fun onStallSuspected(session: CoreSession, event: StallEvent.Suspected) {
        if (waitingForServer(session)) return
        timeline("Подозрение на обрыв связи (${event.kind.name}): ${event.detail}.")
        if (ops.lifecycleBusy() || operationKind == Operation.Select || operationKind == Operation.Failover) {
            timeline("Проверка связи отложена: уже идёт другая операция над сервером.")
            return
        }
        besideDownload = event.takeIf { it.kind == StallKind.NewUnanswered }
        val plan = currentPlan(session)
        if (plan == null) {
            // Профиль без плана замены (ручной JSON без uri у серверов): переключать
            // не на что, но та же одна проверка через текущий сервер честно покажет
            // «Сервер не отвечает» вместо молчаливого «Подключено».
            timeline("Проверка связи через текущий сервер (автоматической замены для этого профиля нет).")
            if (pathStatus == PathStatus.Ok) setPathStatus(session, PathStatus.Checking, "проверка связи")
            runOperation(Operation.Probe) { previous ->
                previous?.cancelAndJoin()
                mainServerOf(session)?.let { replaceStuckConnection(session, it, event) }
                val result = judgeLine(session, event)
                postToActor { onStandaloneProbeDone(session, result) }
            }
            return
        }
        val code = HysteriaFailureCode.TARGET_NETWORK_TIMEOUT
        val decision = supervisor.onHint(PathHint(plan.currentId, plan.currentType, code)) { plan }
        when (decision) {
            is PathDecision.Probe -> {
                timeline("${server(decision.serverId)}: проверка связи через текущий сервер.")
                startProbe(session, decision, code, event)
            }
            is PathDecision.Ignore -> timeline("Проверка связи не запущена: ${decision.reason ?: "сигнал заглушён"}.")
            else -> apply(session, decision, code)
        }
    }

    private fun onStandaloneProbeDone(session: CoreSession, result: LivenessResult) {
        if (!isCurrent(session)) return
        when (result) {
            is LivenessResult.Alive -> {
                timeline("Сервер отвечает (${result.endpoint}, ${result.elapsedMillis} мс): ложная тревога.")
                unansweredPick = null
                setLinkLost(session, false, "сервер ответил на проверку")
            }
            is LivenessResult.Carries -> onLineCarries(session, result)
            LivenessResult.Unknown -> {
                timeline("VPN-сеть Android недоступна для проверки.")
                if (outage.silent) holdAndWait(session)
                else if (pathStatus == PathStatus.Checking) setPathStatus(session, PathStatus.Ok, "проверка не выполнена")
            }
            is LivenessResult.Dead -> {
                timeline("Сервер не отвечает (${result.detail}).")
                val plan = currentPlan(session)
                onServerSilent(
                    session, plan?.currentId ?: mainServerOf(session), plan?.currentType,
                    HysteriaFailureCode.TARGET_NETWORK_TIMEOUT, "сервер не отвечает, замены нет",
                )
            }
        }
    }

    // ---- The server is silent: say so, hold the connections back, look at it, go on (module :outage) ----

    private fun waitingForServer(session: CoreSession): Boolean = outage.silent && session.serverHeld

    /**
     * The server of the running session is confirmed silent and there is nothing to go to (owner 2026-12-22: "say that the VPN does not
     * work instead of pouring errors, and wait until the server is back"). The probe has already waited its own time: no further limit.
     */
    private fun onServerSilent(session: CoreSession, tag: String?, type: String?, code: HysteriaFailureCode, reason: String) {
        if (!isCurrent(session)) return
        setLinkLost(session, true, reason)
        when (
            outage.onTunnelRequest(
                answered = false, trafficFlows = false, failingForMillis = 0, limitMillis = 0, leaving = false, held = session.serverHeld,
            )
        ) {
            OutageStep.Begin -> {
                holdAndWait(session)
                timeline("Новые соединения к серверу придержаны; сервер проверяется сам, пока не ответит.")
                if (tag != null) reportDead(session, tag, type ?: session.outboundType(tag), code)
                leaveSilentHome(session)
            }
            OutageStep.HoldAgain -> holdAndWait(session)
            OutageStep.None, OutageStep.End -> Unit
        }
    }

    private fun holdAndWait(session: CoreSession) {
        outage.planCheck(clock())
        session.holdServer(HOLD_MILLIS)
    }

    private fun reportDead(session: CoreSession, tag: String, type: String?, code: HysteriaFailureCode) {
        if (reportedDead == tag) return
        reportedDead = tag
        session.recordUnreachable(tag, epochClock())
        onServerDied?.invoke(session, tag, type, code, tag != unansweredPick)
    }

    private fun leaveSilentHome(session: CoreSession) {
        onDeadWithoutSpare?.let { leave -> scope.launch { runCatching { leave(session) } } }
    }

    /** On the sampling step, only while the screen is on (I6-03); with the screen off the hold runs out in the core by itself. */
    private fun outageTick(session: CoreSession) {
        if (!isCurrent(session) || !screenInteractive || !outage.checkDue(clock())) return
        if (ops.lifecycleBusy() || operationActive() || supervisor.busy) return
        val group = session.primaryGroupTag
        val tag = mainServerOf(session)
        runOperation(Operation.Probe) { previous ->
            previous?.cancelAndJoin()
            // A real request through the server's own outbound, past the hold: the answer is the native core's own.
            val check = if (group == null || tag == null) ServerCheck.NotPossible else when (session.checkServerFirst(group, tag)) {
                RelayVerdict.Alive -> ServerCheck.Answered
                RelayVerdict.NoResponse -> ServerCheck.NoConnection
                RelayVerdict.Unknown -> ServerCheck.NotPossible
            }
            postToActor { onOutageCheck(session, check) }
        }
    }

    private fun onOutageCheck(session: CoreSession, check: ServerCheck) {
        if (!isCurrent(session) || !outage.silent) return
        if (outage.onCheck(check, clock())) {
            tryServer(session)
            return
        }
        session.holdServer(HOLD_MILLIS)
        // A line that was out itself when the silence began may be back.
        val plan = currentPlan(session)
        val hints = latencyHints(session.profileId)
        if (plan != null && supervisor.spareReady(plan, hints)) {
            apply(session, supervisor.onConfirmedFailure(plan, hints), HysteriaFailureCode.TARGET_NETWORK_TIMEOUT, "сервер всё ещё молчит")
        } else {
            leaveSilentHome(session)
        }
    }

    /** The connections go again and the ordinary check through the tunnel decides. */
    private fun tryServer(session: CoreSession) {
        session.holdServer(0)
        runOperation(Operation.Probe) { previous ->
            previous?.cancelAndJoin()
            val result = container.vpnLivenessProbe.check()
            postToActor { onStandaloneProbeDone(session, result) }
        }
    }

    /** «Сервер не отвечает» поднимается или снимается; см. [setPathStatus]. */
    private fun setLinkLost(session: CoreSession, lost: Boolean, reason: String) =
        setPathStatus(session, if (lost) PathStatus.Lost else PathStatus.Ok, reason)

    /**
     * Единственный владелец состояния пути поверх «Подключено»: проверка, замена,
     * «нет связи». Экран и уведомление получают его отсюда, поэтому во время
     * проверки или замены сервера нельзя увидеть «Всё работает».
     */
    private fun setPathStatus(session: CoreSession, status: PathStatus, reason: String) {
        if (pathStatus == status || !isCurrent(session)) return
        if (status == PathStatus.Ok) {
            if (outage.reset()) session.holdServer(0)
            val back = mainServerOf(session)
            if (back != null && reportedDead == back) {
                session.recordWorked(back)
                onServerReturned?.invoke(back)
            }
            reportedDead = null
        }
        val previous = pathStatus
        pathStatus = status
        controller.publishPathStatus(session.generation, status)
        host.showForeground(
            when (status) {
                PathStatus.Lost -> ForegroundState.LinkLost
                PathStatus.Switching -> ForegroundState.SwitchingServer
                PathStatus.Ok, PathStatus.Checking -> ForegroundState.Connected
            },
        )
        val text = when (status) {
            PathStatus.Lost -> "VPN не работает: $reason. Приложение продолжит само, когда сервер ответит."
            PathStatus.Ok -> if (previous == PathStatus.Lost) "Сервер снова отвечает, VPN работает: $reason." else null
            PathStatus.Checking, PathStatus.Switching -> null
        }
        text?.let {
            timeline(it)
            controller.recordKeyEvent(session.generation, it)
        }
    }

    // ---- «Умная проверка» скорости ----

    fun onSmartSwitchSetting(enabled: Boolean) {
        smartSwitchEnabled = enabled
        // Выключение и включение настройки сбрасывают фиксацию ручного выбора.
        smartPolicy.resetManualHold()
        if (!enabled && operationKind == Operation.Smart) cancelOperation()
        sessions.active()?.let(::applySpeedMonitor)
    }

    /** Настройка «Возвращаться на свой сервер» (по умолчанию включена). */
    fun onReturnToPickSetting(enabled: Boolean) {
        returnToPickEnabled = enabled
    }

    // ---- Возврат на свой сервер (владелец 2026-12-11) ----

    private fun bindFailback(session: CoreSession) {
        if (failbackProfile == session.profileId) return
        failbackJob?.cancel()
        failback.restore(container.failbackStore.get(session.profileId), epochClock())
        failbackProfile = session.profileId
    }

    private fun saveFailback(session: CoreSession) {
        if (failbackProfile == session.profileId) container.failbackStore.put(session.profileId, failback.state())
    }

    private fun notePersonConnected(session: CoreSession, id: String) {
        bindFailback(session)
        val waiting = failback.pending
        failback.personConnected(id)
        if (failback.pending) {
            timeline("Подключение на ${server(id)}, куда приложение ушло само: возврат на свой ${server(failback.pickId)} ждёт его ответа.")
        } else if (waiting && id == failback.pickId) {
            timeline("Свой ${server(id)} выбран снова: возвращаться больше не нужно.")
        }
        saveFailback(session)
    }

    /**
     * The exit is sick, so every line of the same server is out for an hour (its attacks come back after 20-60 minutes), whatever entry it has.
     * False: no other server is left, and a line that carries something is better than none.
     */
    private fun leavesSickExit(session: CoreSession, plan: FailoverPlan): Boolean {
        val server = LineScopes.lineOf(plan.currentId)?.first
        val same = plan.targets.map { it.id }.filter { it == plan.currentId || server != null && LineScopes.lineOf(it)?.first == server }.toSet()
        if (supervisor.candidates(plan, latencyHints(session.profileId)).none { it.id !in same }) return false
        supervisor.markDead(same, io.github.zapretkvn.outage.SickExit.OUT_MILLIS)
        sickLeft = plan.currentId to epochClock() + io.github.zapretkvn.outage.SickExit.OUT_MILLIS
        return true
    }

    /** The line that was left for its exit, and until when it is not asked again. */
    private var sickLeft: Pair<String, Long>? = null

    private fun noteLeftFailed(session: CoreSession, fromId: String, toId: String) {
        bindFailback(session)
        val now = epochClock()
        val back = failback.leftFailed(fromId, toId, now)
        sickLeft?.takeIf { it.first == fromId }?.let { failback.postpone(it.second) }
        sickLeft = null
        if (back) {
            timeline(
                "Свой ${server(fromId)} оставлен из-за сбоя: проверю его примерно через " +
                    "${maxOf(1L, (failback.nextAt - now) / 60_000L)} мин и вернусь, когда ответит.",
            )
        }
        saveFailback(session)
    }

    /** One look at the plan: is the pick due, may it be checked now. Runs on the screen-on sampling step only. */
    private fun failbackTick(session: CoreSession) {
        if (!isCurrent(session) || !screenInteractive || failbackJob?.isActive == true || operationActive() || supervisor.busy) return
        bindFailback(session)
        if (!failback.pending) return
        val now = epochClock()
        if (!failback.expired(now) && !failback.due(now)) return   // nearly every step ends here: no plan is built until the pick is due
        val plan = currentPlan(session) ?: return
        val pick = failback.pickId
        if (failback.expired(now)) {
            failback.stop()
            saveFailback(session)
            timeline("Свой ${server(pick)} не отвечал сутки: больше не проверяется, соединение остаётся на ${server(plan.currentId)}.")
            return
        }
        if (plan.currentId == pick) {
            failback.returned(now)
            saveFailback(session)
            return
        }
        if (plan.targets.none { it.id == pick }) {
            failback.stop()
            saveFailback(session)
            timeline("Своего ${server(pick)} больше нет в профиле: возвращаться некуда.")
            return
        }
        if (!returnToPickEnabled || !failback.due(now)) return
        val out = supervisor.outRemainingMillis(pick)
        if (out > 0) {
            failback.postpone(now + out)
            return
        }
        PlannedRestart.closedUntil(PlannedRestart.of(pick), now)?.let { until ->
            failback.postpone(until)
            return
        }
        val groupTag = plan.groupTag
        failbackJob = scope.launch {
            val verdict = try {
                session.checkServerFirst(groupTag, pick)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                RelayVerdict.Unknown
            }
            postToActor { onFailbackChecked(session, groupTag, pick, verdict) }
        }
    }

    private fun onFailbackChecked(session: CoreSession, groupTag: String, pick: String, verdict: RelayVerdict) {
        if (!isCurrent(session) || !failback.pending || failback.pickId != pick) return
        val now = epochClock()
        if (verdict != RelayVerdict.Alive) {
            val wait = failback.noAnswer(now)
            saveFailback(session)
            timeline(
                "Свой ${server(pick)} пока не отвечает (проверка ${failback.checks}, ${verdict.name}); " +
                    "следующая примерно через ${maxOf(1L, wait / 60_000L)} мин.",
            )
            return
        }
        if (operationActive() || supervisor.busy) return   // another switch runs: the next sampling step looks again
        val fromId = currentPlan(session)?.currentId.orEmpty()
        // Only new connections move: a call or a download on the replacement lives on there. Until 0.7.51 the way back cut them all
        // about three minutes after the failure (91 returns of one day, 66 of 1163 installs: «3 мин. работает, потом отвал»).
        if (!session.keepOpenConnections(groupTag, KEEP_OPEN_MILLIS)) {
            failback.postpone(now + RETURN_RETRY_MILLIS)
            return
        }
        timeline("Свой ${server(pick)} снова отвечает: новые соединения пойдут через него, открытые не обрываются.")
        setPathStatus(session, PathStatus.Switching, "возврат на свой сервер")
        runOperation(Operation.Failover) { previous ->
            previous?.cancelAndJoin()
            val outcome = switcher.switchOrRollback(
                session,
                groupTag,
                pick,
                SwitchVerifier { candidateSession, json -> verifyCandidate(candidateSession, json) },
            )
            session.keepOpenConnections(groupTag, 0)   // over with the move: a server that fails is left with everything closed
            postToActor { onReturnDone(session, fromId, pick, outcome) }
        }
    }

    private fun onReturnDone(session: CoreSession, fromId: String, pick: String, outcome: SwitchOutcome) {
        if (!isCurrent(session)) return
        val now = epochClock()
        when (outcome) {
            SwitchOutcome.Committed -> {
                failback.returned(now)
                saveFailback(session)
                supervisor.recordExternalSwitch()
                smartPolicy.onSwitch()
                session.resetThroughputWindow()
                stallDetector.reset()
                setLinkLost(session, false, "возврат на ${server(pick)}")
                setPathStatus(session, PathStatus.Ok, "свой сервер снова подключён")
                controller.clearConnectionIdentity(session.generation)
                onExitChanged(session)
                ensureIpv4Policy(session, pick)
                controller.publishMessage(session.generation, "Ваш сервер ${server(pick)} снова отвечает: возвращаюсь на него.")
                host.showForeground(ForegroundState.Connected, detail = "Снова на своём сервере ${server(pick)}")
            }
            is SwitchOutcome.RolledBack -> {
                val wait = failback.noAnswer(now)
                saveFailback(session)
                setPathStatus(session, PathStatus.Ok, "свой сервер не прошёл проверку")
                timeline(
                    "Свой ${server(pick)} ответил на проверку, но не прошёл проверку после переключения " +
                        "(${VpnFailureStates.from(outcome.error).code}): остаёмся на ${server(fromId)}, " +
                        "следующая проверка примерно через ${maxOf(1L, wait / 60_000L)} мин.",
                )
            }
            is SwitchOutcome.CoreUnreachable -> {
                timeline("Ядро не приняло команду возврата на свой сервер; перезапуск VPN.")
                ops.restart(
                    profileId = session.profileId,
                    reason = "Перезапуск после сбоя управления ядром",
                    startId = 0,
                    updaterRouting = null,
                    expectedGeneration = session.generation,
                )
            }
        }
    }

    /**
     * The app itself brought the person to a line whose entry is full (weight 0) and a line with room exists: new connections go
     * there after it answered a check; the open ones live on ([CoreSession.keepOpenConnections]). The line the person connected
     * themselves (the pick) is never left for this. On the same screen-on sampling step as the way back, under the limits of the
     * smart check (a hand pick, a fresh switch, three an hour).
     */
    private fun leaveFullTick(session: CoreSession) {
        val now = clock()
        if (now < leaveFullNextAt || leaveFullJob?.isActive == true) return
        leaveFullNextAt = now + LEAVE_FULL_LOOK_MILLIS
        if (!isCurrent(session) || !screenInteractive || operationActive() || supervisor.busy || failbackJob?.isActive == true) return
        if (smartPolicy.gate(enabled = smartSwitchEnabled, busy = false) != SlowSwitchGate.Ready) return
        bindFailback(session)
        val plan = currentPlan(session) ?: return
        val from = plan.targets.firstOrNull { it.id == plan.currentId } ?: return
        if (from.weight != 0 || failback.pickId.isEmpty() || failback.pickId == from.id) return
        val better = supervisor.candidates(plan, latencyHints(session.profileId)).firstOrNull { it.weight != 0 } ?: return
        leaveFullNextAt = now + LEAVE_FULL_RETRY_MILLIS
        leaveFullJob = scope.launch {
            val verdict = try {
                session.checkServerFirst(plan.groupTag, better.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                RelayVerdict.Unknown
            }
            postToActor { onLeaveFullChecked(session, plan.groupTag, from.id, better.id, verdict) }
        }
    }

    private fun onLeaveFullChecked(session: CoreSession, groupTag: String, fromId: String, toId: String, verdict: RelayVerdict) {
        if (!isCurrent(session) || operationActive() || supervisor.busy || currentPlan(session)?.currentId != fromId) return
        if (verdict != RelayVerdict.Alive) {
            timeline("Сервис просит разгрузить ${server(fromId)}; ${server(toId)} не ответил на проверку (${verdict.name}), остаёмся.")
            return
        }
        if (!session.keepOpenConnections(groupTag, KEEP_OPEN_MILLIS)) return   // without it the move would cut what works
        runOperation(Operation.Smart) { previous ->
            previous?.cancelAndJoin()
            val outcome = switcher.switchOrRollback(session, groupTag, toId, SwitchVerifier { candidate, json -> verifyCandidate(candidate, json) })
            postToActor {
                if (!isCurrent(session)) return@postToActor
                if (outcome != SwitchOutcome.Committed) {
                    timeline("Сервис просит разгрузить ${server(fromId)}; переход на ${server(toId)} не прошёл проверку, остаёмся.")
                    return@postToActor
                }
                timeline("Сервис просит разгрузить ${server(fromId)}: новые соединения идут через ${server(toId)}, открытые не обрываются.")
                failback.movedBy(toId, epochClock())
                saveFailback(session)
                supervisor.recordExternalSwitch()
                smartPolicy.onSwitch()
                session.resetThroughputWindow()
                stallDetector.reset()
                controller.clearConnectionIdentity(session.generation)
                onExitChanged(session)
                ensureIpv4Policy(session, toId)
                host.showForeground(ForegroundState.Connected, detail = "Сервер ${server(toId)}: прежний был перегружен")
            }
        }
    }

    /**
     * The entry of this line restarts in a few minutes ([PlannedRestart]): new connections go to a spare line that answered a check, the open
     * ones live on until the machine really goes. Also from a line chosen by hand (owner 2026-12-31, «Да»): the choice is kept and the way back
     * opens after the restart. A line with a Russian exit has no spare of its kind. On the same screen-on step as the way back: with the screen
     * off the alarms of the core lead away from a line that went silent.
     */
    private fun leaveRestartingTick(session: CoreSession) {
        val now = epochClock()
        if (now < leaveRestartingNextAt || leaveRestartingJob?.isActive == true) return
        leaveRestartingNextAt = now + LEAVE_RESTARTING_LOOK_MILLIS
        if (!isCurrent(session) || !screenInteractive || operationActive() || supervisor.busy || failbackJob?.isActive == true || leaveFullJob?.isActive == true) return
        val plan = currentPlan(session) ?: return
        val from = plan.currentId
        if (!PlannedRestart.leaveNow(PlannedRestart.of(from), now, restartSpread) || LineScopes.onlyByHand(from)) return
        moveToSpare(session, plan, SpareReason.Restart)
    }

    private enum class SpareReason(val words: String, val shown: String) {
        Restart("скоро перезапустится", "прежний скоро перезапустится"),
        Drops("временами теряет связь", "прежний терял связь"),
        Full("переполнен", "прежний был переполнен"),
    }

    private var fullOfferNextAt = 0L
    private var fullOfferJob: Job? = null

    /**
     * The service says that the server the person chose has no room ([io.github.zapretkvn.android.engines.failover.FullHint]): the servers it names are asked
     * one after another, and the first that answers is offered. Nothing moves before the person says yes. A server the app took itself is left by [leaveFullTick].
     */
    private fun fullOfferTick(session: CoreSession) {
        val now = epochClock()
        if (now < fullOfferNextAt || fullOfferJob?.isActive == true) return
        fullOfferNextAt = now + LEAVE_RESTARTING_LOOK_MILLIS
        if (!isCurrent(session)) return
        val plan = currentPlan(session) ?: return
        val from = plan.currentId
        val full = LineScopes.fullOf(from)
        val hint = container.fullHint
        hint.settle(from, full?.at ?: 0)
        if (full == null || !screenInteractive || operationActive() || supervisor.busy || leaveRestartingJob?.isActive == true) return
        bindFailback(session)
        if (failback.pickId.isNotEmpty() && failback.pickId != from || !hint.mayAsk(from, full.at, now)) return
        val lines = supervisor.candidates(plan, latencyHints(session.profileId))
            .filterNot { PlannedRestart.noSpare(PlannedRestart.of(it.id), now) || LineScopes.dropsConnections(it.id) || LineScopes.onlyByHand(it.id) || LineScopes.fullOf(it.id) != null }
        val spares = full.to.flatMap { id -> lines.filter { LineScopes.lineOf(it.id)?.first == id }.sortedBy { FailoverPlanner.typeOf(session.profileConfig, it.id) != plan.currentType }.take(2) }
        if (spares.isEmpty()) return
        fullOfferJob = scope.launch {
            val answered = spares.firstOrNull { spare ->
                try {
                    session.checkServerFirst(plan.groupTag, spare.id) == RelayVerdict.Alive
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
            }
            postToActor {
                if (answered == null) {
                    timeline("${server(from)} переполнен, серверы с местом пока не ответили: не предлагаем.")
                } else if (isCurrent(session) && currentPlan(session)?.currentId == from) {
                    timeline("${server(from)} переполнен: предлагаем ${server(answered.id)}.")
                    hint.show(io.github.zapretkvn.android.engines.failover.FullHint.Offer(from, full.at, answered.id), epochClock())
                }
            }
        }
    }

    private fun leaveFullServer(session: CoreSession, to: String) {
        if (!isCurrent(session) || operationActive() || supervisor.busy || leaveRestartingJob?.isActive == true) {
            controller.publishMessage(session.generation, "Сейчас уже идёт переключение сервера.")
            return
        }
        currentPlan(session)?.let { moveToSpare(session, it, SpareReason.Full, to) }
    }

    /** «Перейти» of the hint about a line that loses connections ([io.github.zapretkvn.android.engines.failover.DropsHint]): the person said yes, so the other line becomes their choice. */
    private fun leaveDropping(session: CoreSession) {
        if (!isCurrent(session) || operationActive() || supervisor.busy || leaveRestartingJob?.isActive == true) {
            controller.publishMessage(session.generation, "Сейчас уже идёт переключение сервера.")
            return
        }
        currentPlan(session)?.let { moveToSpare(session, it, SpareReason.Drops) }
    }

    /** New connections go to the first of the best lines that answers a check, the open ones live on where they began. */
    private fun moveToSpare(session: CoreSession, plan: FailoverPlan, why: SpareReason, only: String? = null) {
        bindFailback(session)
        val now = epochClock()
        val spares = supervisor.candidates(plan, latencyHints(session.profileId))
            .filter { only == null || it.id == only }
            .filterNot { PlannedRestart.noSpare(PlannedRestart.of(it.id), now) || LineScopes.dropsConnections(it.id) }
            .sortedBy { it.weight == 0 }
            .take(SPARES_ASKED)
        leaveRestartingJob = scope.launch {
            val answered = spares.firstOrNull { spare ->
                try {
                    session.checkServerFirst(plan.groupTag, spare.id) == RelayVerdict.Alive
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
            }
            postToActor { onSpareChecked(session, plan.groupTag, plan.currentId, answered?.id, why) }
        }
    }

    private fun onSpareChecked(session: CoreSession, groupTag: String, fromId: String, toId: String?, why: SpareReason) {
        if (!isCurrent(session) || operationActive() || supervisor.busy || currentPlan(session)?.currentId != fromId) return
        val asked = why != SpareReason.Restart
        if (toId == null) {
            timeline("${server(fromId)} ${why.words}, запасная линия пока не ответила: остаёмся.")
            if (asked) controller.publishMessage(session.generation, "Другой сервер пока не ответил: остаёмся на этом.")
            return
        }
        if (!session.keepOpenConnections(groupTag, KEEP_OPEN_MILLIS)) return   // without it the move would cut what works
        runOperation(Operation.Failover) { previous ->
            previous?.cancelAndJoin()
            val outcome = switcher.switchOrRollback(session, groupTag, toId, SwitchVerifier { candidate, json -> verifyCandidate(candidate, json) })
            postToActor {
                if (!isCurrent(session)) return@postToActor
                if (outcome != SwitchOutcome.Committed) {
                    timeline("${server(fromId)} ${why.words}; переход на ${server(toId)} не прошёл проверку, остаёмся.")
                    if (asked) controller.publishMessage(session.generation, "Другой сервер не прошёл проверку: остаёмся на этом.")
                    return@postToActor
                }
                timeline("${server(fromId)} ${why.words}: новые соединения идут через ${server(toId)}, открытые не обрываются.")
                if (asked) {
                    failback.personConnected(toId)
                } else {
                    failback.leftFailed(fromId, toId, epochClock())
                    PlannedRestart.of(fromId)?.let { failback.postpone(it + PlannedRestart.STAY_MILLIS) }
                }
                saveFailback(session)
                supervisor.recordExternalSwitch()
                smartPolicy.onSwitch()
                session.resetThroughputWindow()
                stallDetector.reset()
                controller.clearConnectionIdentity(session.generation)
                onExitChanged(session)
                ensureIpv4Policy(session, toId)
                host.showForeground(ForegroundState.Connected, detail = "Сервер ${server(toId)}: ${why.shown}")
            }
        }
    }

    /** Настройка «переключать сервер при медленном YouTube» (по умолчанию выключена). */
    fun onYoutubeSwitchSetting(enabled: Boolean) {
        youtubeSwitchEnabled = enabled
    }

    /** Экран включился или погас: монитор скорости нужен, только пока он горит. */
    fun onScreenInteractive(interactive: Boolean) {
        screenInteractive = interactive
        postToActor {
            // Погасший экран: данные не идут, это не обрыв. Окна детектора начинаются заново.
            stallDetector.reset()
            sessions.active()?.let { session ->
                applySpeedMonitor(session)
                applyVideoLoop(session)
                if (interactive) {
                    outageTick(session)
                    failbackTick(session)
                    leaveRestartingTick(session)
                    leaveFullTick(session)
                }
            }
        }
    }

    /**
     * Цикл выборки потоков: пока экран горит, раз в [VIDEO_IDLE_MILLIS], а пока идёт видео googlevideo, каждые
     * [VIDEO_FAST_MILLIS]. С погасшим экраном цикла нет вовсе: у сервиса нет периодической работы (I6-03).
     */
    private fun applyVideoLoop(session: CoreSession) {
        if (!screenInteractive || !isCurrent(session)) {
            videoJob?.cancel()
            videoJob = null
            return
        }
        if (videoJob?.isActive == true) return
        videoJob = scope.launch {
            while (isActive) {
                delay(if (RuntimeLog.videoActive()) VIDEO_FAST_MILLIS else VIDEO_IDLE_MILLIS)
                val verdict = withContext(Dispatchers.IO) { runCatching { session.sampleFlows().verdict }.getOrNull() }
                if (verdict != null) postToActor { onVideoVerdict(session, verdict) }
                // The way back to the person's own server looks at its plan on the same step: no timer of its own, only while the screen is on.
                postToActor { outageTick(session); failbackTick(session); leaveRestartingTick(session); leaveFullTick(session); fullOfferTick(session) }
                homeReturnTick?.let { tick -> withContext(Dispatchers.IO) { runCatching { tick(session) } } }
            }
        }
    }

    /**
     * Вердикт по видео из цикла выборки. Здесь он и кормит проверку кандидата, и, при включённой настройке, запускает
     * переключение, когда видео голодает на текущем сервере.
     */
    private fun onVideoVerdict(session: CoreSession, verdict: SlowVideoDetector.Verdict) {
        if (!isCurrent(session)) {
            videoJob?.cancel()
            videoJob = null
            return
        }
        videoVerdicts.trySend(verdict)
        noteDeadCluster(verdict)
        if (!youtubeSwitchEnabled || !(verdict.starving || verdict.deadCluster)) return
        if (youtubePolicy.gate(enabled = true, busy = smartBusy() || operationActive()) != YoutubeSwitchGate.Ready) return
        // Мёртвый кластер (плеер ждёт ответ, которого нет) лечится сменой сервера так же, как голодание:
        // YouTube выбирает кластер по адресу запроса, другой сервер получит другой кластер.
        // Имя переменной не «reason»: RestartTriggersTest сканирует исходники на присваивания причин перезапуска.
        val cause = if (verdict.deadCluster) "кластер ${verdict.deadClusters.joinToString()} не отвечает" else "видео голодает"
        // Со слотом YouTube видео идёт через его selector: переключать надо слот, а не основной сервер.
        val onSlot = slots.serverOf(SlotIds.YOUTUBE) != null &&
            session.slotPlan?.specs?.any { it.slotId == SlotIds.YOUTUBE } == true
        val leftServerId = if (onSlot) slots.serverOf(SlotIds.YOUTUBE) else currentPlan(session)?.currentId
        if (!onSlot && chosenByHandOnly(leftServerId)) return
        runOperation(Operation.Smart) { previous ->
            previous?.cancelAndJoin()
            RuntimeLog.resetVideoDetector()
            val outcome = YoutubeSwitchEngine(
                policy = youtubePolicy,
                host = if (onSlot) {
                    YoutubeSlotSwitchHost(session, SlotIds.YOUTUBE, slots.switchContext(::mainServerOf), switcher, controller, videoVerdicts)
                } else {
                    YoutubeSwitchHostImpl(session, SmartContext(), switcher, controller, videoVerdicts)
                },
                youtubeAverage = RuntimeLog::youtubeAverage,
                excludedIds = supervisor::deadServerIds,
                proven = { RuntimeLog.youtubeProven(it, SlotPlanner.YOUTUBE_PROVEN_BYTES_PER_SECOND) },
            ).runEpisode(keepOnSilent = verdict.deadCluster)
            timeline(
                (if (onSlot) "Слот YouTube, переключение при медленном видео" else "Переключение при медленном YouTube") +
                    " ($cause): ${youtubeOutcomeText(outcome, if (onSlot) slots.serverOf(SlotIds.YOUTUBE) else null, ::server)}.",
            )
            // Смена сервера не вернула видео: плеер ReVanced держит мёртвые ссылки и оживает только после закрытия клиента.
            YoutubeWedgeNotice.decide(outcome, wedgeNoticeShownAt, clock())?.let { notice ->
                wedgeNoticeShownAt = clock()
                timeline("YouTube завис, смена сервера не помогла: пользователю предложено закрыть YouTube и открыть видео заново.")
                SmartContext().announce(session, notice.message, notice.detail)
            }
            val switchedAway = outcome is YoutubeSwitchOutcome.Switched || outcome is YoutubeSwitchOutcome.SwitchedUnverified
            if (verdict.deadCluster && switchedAway && leftServerId != null && !onSlot) {
                supervisor.avoidForYoutube(leftServerId)
                timeline("${server(leftServerId)}: кластер YouTube мёртв, при автоматической замене сервера он будет последним.")
            }
        }
    }

    /**
     * Один раз за эпизод пишет в журнал, что кластер мёртв, а переключение при медленном YouTube выключено:
     * иначе по журналу не понять, почему приложение бездействует. Эпизод кончается, когда мёртвых кластеров нет.
     */
    private fun noteDeadCluster(verdict: SlowVideoDetector.Verdict) {
        if (!verdict.deadCluster) {
            deadClusterNoted = false
            return
        }
        if (deadClusterNoted || youtubeSwitchEnabled) return
        deadClusterNoted = true
        timeline(
            "Кластер YouTube ${verdict.deadClusters.joinToString()} не отвечает, но «Менять сервер при медленном YouTube» " +
                "выключено: сервер не меняется.",
        )
    }

    private var deadClusterNoted = false


    /** Сессия стала активной: привязать антифлап к профилю и открыть монитор скорости. */
    fun onSessionActivated(session: CoreSession) {
        bindFailback(session)
        // The start of a session is the person's connect: the selection it starts on is the pick, unless it is the line the app moved to while it waits.
        currentPlan(session)?.currentId?.let { notePersonConnected(session, it) }
        smartPolicy.bindProfile(session.profileId)
        youtubePolicy.bindProfile(session.profileId)
        slots.onSessionActivated(session)
        applyVideoLoop(session)
        // Новая сессия: прежние окна, антифлап и «Нет связи» относились к другому подключению.
        outage.reset()
        reportedDead = null
        unansweredPick = null
        silentBeforeSelect = false
        stallDetector.reset(keepCooldown = false)
        lineVerdict.reset()
        pathStatus = PathStatus.Ok
        // Единый поток трафика сессии (CoreSession.trafficSamples) — единственный вход детектора.
        // Подписка живёт, пока сессия не сменится; отсчёты чужих сессий отсекает isCurrent.
        session.silentLineSink = { alarm ->
            val asked = "соединений без единого байта ответа: ${alarm.waiting.size} (адресов: ${alarm.destinations})"
            val seconds = alarm.silentForMillis / 1_000
            val event = if (alarm.lineCarries) {
                StallEvent.Suspected(StallKind.NewUnanswered, "$asked, за $seconds с не ответило ни одно новое, старая загрузка идёт", alarm.waiting, alarm.silentForMillis)
            } else {
                StallEvent.Suspected(StallKind.Waiting, "$asked, вниз ничего нет $seconds с", alarm.waiting, alarm.silentForMillis)
            }
            postToActor { if (isCurrent(session) && screenInteractive) onStallEvent(session, event) }
        }
        session.sickExitSink = { alarm ->
            val event = StallEvent.Suspected(
                StallKind.SickExit, "новых соединений без ответа: ${alarm.waiting.size}, разных сайтов: ${alarm.destinations}, остальное идёт", alarm.waiting, alarm.silentForMillis,
            )
            postToActor { if (isCurrent(session) && screenInteractive) onStallEvent(session, event) }
        }
        trafficJob?.cancel()
        trafficJob = scope.launch {
            session.trafficSamples().collect { sample ->
                postToActor { onTrafficSample(session, sample) }
            }
        }
        if (smartSwitchEnabled && screenInteractive) {
            session.openSpeedMonitorClient { total, connections ->
                postToActor { onSpeedSample(session, total, connections) }
            }
        }
    }

    /**
     * Монитор скорости нужен, только пока настройка включена и экран горит:
     * при погашенном экране и простое у сервиса нет периодической работы.
     */
    private fun applySpeedMonitor(session: CoreSession) {
        scope.launch {
            if (smartSwitchEnabled && screenInteractive) {
                session.openSpeedMonitorClient { total, connections ->
                    postToActor { onSpeedSample(session, total, connections) }
                }
            } else {
                session.closeSpeedMonitorClient()
            }
        }
    }

    /** The person chose a line with a Russian exit ([LineScopes]): YouTube is silent there by its nature, and speed is no reason to take the person away. */
    private fun chosenByHandOnly(serverId: String?): Boolean = serverId != null && LineScopes.onlyByHand(serverId)

    private fun onSpeedSample(session: CoreSession, total: Long, connections: Int) {
        if (!smartSwitchEnabled || !isCurrent(session)) return
        // Раздельные серверы: основной сервер судится только по своему трафику, без того, что несут слоты.
        val (own, ownConnections) = SlotTraffic.own(total, connections, session.slotTrafficOutsideDefault())
        if (!session.onThroughputSample(clock(), own, ownConnections)) return
        if (smartPolicy.gate(enabled = true, busy = false) != SlowSwitchGate.Ready) return
        if (operationActive() || supervisor.busy) return
        if (chosenByHandOnly(currentPlan(session)?.currentId)) return
        session.resetThroughputWindow()
        runOperation(Operation.Smart) { previous ->
            previous?.cancelAndJoin()
            SlowServerSwitchEngine(
                policy = smartPolicy,
                host = SmartSwitchHost(session, SmartContext(), switcher, container.vpnThroughputProbe, controller),
                enabled = { smartSwitchEnabled },
            ).runEpisode()
        }
    }

    private fun smartBusy(): Boolean = ops.lifecycleBusy() || supervisor.busy

    private companion object {
        /**
         * How long the core refuses new connections to a silent server without a word from the app: longer than the longest pause between
         * two checks with the check itself, short enough that a phone with its screen off soon tries a server that is back.
         */
        const val HOLD_MILLIS = 90_000L

        /** How often the full line is looked at (no request), and how long after a try the next one may be made. */
        const val LEAVE_FULL_LOOK_MILLIS = 60_000L
        const val LEAVE_RESTARTING_LOOK_MILLIS = 60_000L
        const val SPARES_ASKED = 3
        const val LEAVE_FULL_RETRY_MILLIS = 10L * 60 * 1000

        /** Longer than the check of the new server after the switch, so that the way back does not cut the open connections either. */
        const val KEEP_OPEN_MILLIS = 60_000L

        /** The core did not promise to keep the open connections: the way back waits this long. */
        const val RETURN_RETRY_MILLIS = 60_000L

        /** A failed line's subscription is fetched again at most this often per profile (the same 10 minutes as Windows). */
        const val REFRESH_ON_FAILURE_MILLIS = 10L * 60 * 1000

        /** Опрос потоков пока видео идёт: так медленный видеопоток узнаётся за секунды, а не за десять. */
        const val VIDEO_FAST_MILLIS = 1_500L

        /** Опрос потоков пока видео нет: история и журнал не требуют частого. */
        const val VIDEO_IDLE_MILLIS = 4_000L
    }

    /** Выполнить блок в акторе и дождаться результата (для задач «умной проверки»). */
    private suspend fun <T> ask(block: () -> T): T {
        val reply = CompletableDeferred<T>()
        postToActor { reply.complete(block()) }
        return reply.await()
    }

    /** Доступ эпизода «умной проверки» к состоянию рантайма — только через актор. */
    private inner class SmartContext : SmartSwitchContext {
        override suspend fun snapshot(session: CoreSession) = ask {
            if (!this@ServerSwitchCoordinator.isCurrent(session)) return@ask null
            val plan = currentPlan(session)
            plan to SlowSwitchSnapshot(
                currentId = plan?.currentId ?: session.selectedOutboundTag().orEmpty(),
                targets = plan?.targets.orEmpty(),
                hints = latencyHints(session.profileId),
                busy = smartBusy(),
            )
        }

        override suspend fun isCurrent(session: CoreSession) = ask { this@ServerSwitchCoordinator.isCurrent(session) }

        override suspend fun canTrial(session: CoreSession, currentId: String) = ask {
            this@ServerSwitchCoordinator.isCurrent(session) && !smartBusy() &&
                currentPlan(session)?.currentId == currentId
        }

        override suspend fun canCommit(session: CoreSession) = ask {
            this@ServerSwitchCoordinator.isCurrent(session) && operationKind == Operation.Smart && !supervisor.busy
        }

        override suspend fun onCommitted(session: CoreSession) = ask {
            // Общий бюджет автоматики: переключение «умной проверки» входит в лимит автозамены.
            supervisor.recordExternalSwitch()
            controller.clearConnectionIdentity(session.generation)
            onExitChanged(session)
            val movedTo = currentPlan(session)?.currentId
            if (movedTo != null) {
                failback.movedBy(movedTo, epochClock())
                saveFailback(session)
            }
        }

        override fun announce(session: CoreSession, message: String, notificationDetail: String) {
            controller.publishMessage(session.generation, message)
            postToActor {
                if (this@ServerSwitchCoordinator.isCurrent(session)) {
                    host.showForeground(ForegroundState.Connected, detail = notificationDetail)
                }
            }
        }

        override fun timeline(message: String) = this@ServerSwitchCoordinator.timeline(message)
    }

    /** Что слотам нужно от актора: узкая дверь, чтобы слоты не лезли во внутренности координатора. */
    private inner class SlotHostImpl : SlotRuntimeHost {
        override fun isCurrent(session: CoreSession) = this@ServerSwitchCoordinator.isCurrent(session)

        override fun postToActor(block: () -> Unit) = this@ServerSwitchCoordinator.postToActor(block)

        override suspend fun <T> ask(block: () -> T): T = this@ServerSwitchCoordinator.ask(block)

        override fun timeline(message: String) = this@ServerSwitchCoordinator.timeline(message)

        override fun serverName(tag: String) = server(tag)

        override fun mainDeadServers() = supervisor.deadServerIds()

        override fun plannedTargets(session: CoreSession) = currentPlan(session)?.targets

        override fun latencyHints(profileId: String) = this@ServerSwitchCoordinator.latencyHints(profileId)

        override fun busy() = smartBusy()

        override fun slotServerHealth(session: CoreSession): SlotServerHealth {
            val plan = session.slotPlan ?: return SlotServerHealth.Unknown
            val tags = plan.specs.flatMap { it.members }.distinct()
            return slotServerHealth(
                container.serverLatencyStore::forProfile, container.slotServerMarks.active(), session.profileId, tags, plan.foreign, clock(),
            )
        }

        override fun markSlotUnusable(session: CoreSession, serverId: String, video: Boolean) {
            val foreign = session.slotPlan?.foreign.orEmpty()
            container.slotServerMarks.mark(ForeignServers.refOf(serverId, session.profileId, foreign).encode(), video)
        }

        override fun forgiveSlotMark(session: CoreSession, serverId: String) {
            val foreign = session.slotPlan?.foreign.orEmpty()
            container.slotServerMarks.forgive(ForeignServers.refOf(serverId, session.profileId, foreign).encode())
        }

        override fun recordUnreachable(session: CoreSession, serverId: String) {
            val now = epochClock()
            val foreign = session.slotPlan?.foreign?.firstOrNull { it.runtimeTag == serverId }
            if (foreign != null) {
                container.serverLatencyStore.record(
                    foreign.ref.profileId,
                    emptyMap(),
                    mapOf(foreign.ref.tag to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, now)),
                )
            } else {
                // A slot is judged by its own service, not by a whole connection: one failure is no verdict on the line.
                session.recordUnreachable(serverId, now, connection = false)
                session.primaryGroupTag?.let { controller.publishUnreachable(session.generation, it, serverId, now) }
            }
        }

        override fun announce(session: CoreSession, message: String, notificationDetail: String) =
            SmartContext().announce(session, message, notificationDetail)
    }

    private fun timeline(message: String) = log.note(message)

    private fun server(tag: String): String = log.server(tag)
}
