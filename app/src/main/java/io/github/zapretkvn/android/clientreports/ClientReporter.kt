package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.AppError
import io.github.zapretkvn.clientreports.AppErrorRecord
import io.github.zapretkvn.clientreports.AppErrorStore
import io.github.zapretkvn.clientreports.AppErrors
import io.github.zapretkvn.clientreports.ErrorCollector
import io.github.zapretkvn.clientreports.ErrorGroupStore
import io.github.zapretkvn.clientreports.ErrorSignatures
import io.github.zapretkvn.clientreports.AppIdentity
import io.github.zapretkvn.clientreports.AttemptBlock
import io.github.zapretkvn.clientreports.AttemptFacts
import io.github.zapretkvn.clientreports.AttemptOutcome
import io.github.zapretkvn.clientreports.AttemptDetails
import io.github.zapretkvn.clientreports.AttemptRecord
import io.github.zapretkvn.clientreports.BatchDelivery
import io.github.zapretkvn.clientreports.ComplaintProblem
import io.github.zapretkvn.clientreports.ComplaintQueue
import io.github.zapretkvn.clientreports.ComplaintRecord
import io.github.zapretkvn.clientreports.ComplaintResource
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.clientreports.LineMarksBook
import io.github.zapretkvn.clientreports.LineState
import io.github.zapretkvn.clientreports.ForeignServer
import io.github.zapretkvn.clientreports.ClientReportContract
import io.github.zapretkvn.clientreports.ClientReportJson
import io.github.zapretkvn.clientreports.IngestHostCache
import io.github.zapretkvn.clientreports.IngestHosts
import io.github.zapretkvn.clientreports.IntakePath
import io.github.zapretkvn.clientreports.IntakeWay
import io.github.zapretkvn.clientreports.IntakeWays
import io.github.zapretkvn.clientreports.WayRace
import io.github.zapretkvn.clientreports.NetworkToken
import io.github.zapretkvn.clientreports.NetworkTokenCache
import io.github.zapretkvn.clientreports.ReportCheck
import io.github.zapretkvn.clientreports.ReportChecks
import io.github.zapretkvn.clientreports.ReportOutcome
import io.github.zapretkvn.clientreports.ReportClock
import io.github.zapretkvn.clientreports.ReportQueue
import io.github.zapretkvn.clientreports.ReportSendPolicy
import io.github.zapretkvn.clientreports.ReportSettings
import io.github.zapretkvn.clientreports.SendAction
import io.github.zapretkvn.clientreports.ServerRef
import io.github.zapretkvn.clientreports.ServerVerdict
import io.github.zapretkvn.android.config.WarpHopFacts
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import kotlin.random.asKotlinRandom
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray

/**
 * Отчёты о подключениях к серверам сервиса для status.zapret.moe (этап S4 «честного покрытия»,
 * решения владельца 15–19.11.2026): приложение само, без вопроса и без настройки, сообщает, дошла ли
 * попытка до сервера каталога и на каком шаге оборвалась. Без аккаунта, ключа и адреса: сеть ставит
 * приёмник. Отчёт ставится в очередь на устройстве и уходит любым рабочим путём: сначала напрямую
 * (приёмник видит сеть сам), затем через туннель (сеть подтверждает токен, взятый раньше напрямую).
 *
 * Решения — в модуле `client-reports` (контракт, классификация, очередь, токен, имена приёмника
 * [IngestHosts]); здесь только сеть и привязка к Android. Таймеров нет: отправка идёт по событиям —
 * новая попытка и подключение. Каждый запрос — своё новое соединение с телом не больше 8 КБ, имена
 * приёмника и их домены чередуются (решение владельца 19.11.2026).
 *
 * Schema 3 (vpnbot «schema 3 live» / «completion live» 19.11.2026): приложение шлёт факты, vpnbot судит и отвечает
 * вердиктом на каждый отчёт; его текст — на экране ошибки ([failureReport]). Отказ уходит сразу; если путь
 * проверяется ([BlockProbe], редко: [PATH_CHECK_PER_SERVER_MILLIS], [PATH_CHECK_PER_INSTALL_MILLIS]), тот же отчёт
 * приходит целиком после проверки. Кнопка «Отправить отчёт» — [forceReport]. После удачи раз в
 * [FLOW_CHECK_PER_SERVER_MILLIS] на сервер меряется поток через туннель.
 */
internal class ClientReporter(
    private val root: File,
    appVersion: String,
    private val scope: CoroutineScope,
    val serverIds: ServerIdStore,
    /** Соединение мимо VPN (основная сеть) или null, если её нет. */
    private val directConnection: (URL) -> HttpURLConnection?,
    /** Соединение через поднятый туннель или null, если его нет. */
    private val tunnelConnection: (URL) -> HttpURLConnection?,
    /** Ключ текущей основной сети (не адрес и не имя Wi-Fi): токен сети привязан к нему. */
    private val networkKey: () -> String?,
    private val log: (String) -> Unit,
    /** Пробы пути мимо VPN; null — без проверки (тесты). */
    private val probe: BlockProbe? = null,
    /** Сеть поднятого туннеля для замера потока. */
    private val vpnNetwork: () -> Network? = { null },
    /** The VPN is up, so a request may go through it. */
    private val tunnelUp: () -> Boolean = { vpnNetwork() != null },
    /** Туннель поднят, данных нет: тот же сервис через туннель и напрямую; null — без неё (тесты). */
    private val noDataProbe: NoDataProbe? = null,
    /** Подробности, общие для попыток (schema 2): тип сети, настройки, версии ОС и ядер. */
    private val context: suspend () -> AttemptDetails = { AttemptDetails() },
    private val now: () -> Long = System::currentTimeMillis,
    /** false — прогон тестов ([ClientReportSwitch]): ничего не пишется и не отправляется; экран и проверка пути работают. */
    private val enabled: Boolean = ClientReportSwitch.enabled(),
    /** Reports v4 `core_err`: the core's error lines of session [generation] about outbound [tag] (the runtime error journal). */
    private val coreErrors: (generation: Long, tag: String) -> List<String> = { _, _ -> emptyList() },
    /** The fingerprint of the key of the line [tag] in the profile on the screen (`key_fp` of a complaint, the same value as in the reports). */
    private val keyOf: suspend (tag: String) -> String = { "" },
) : ServiceLines {
    /** The path check of a failed line got an answer from somewhere else past the VPN: the internet of this device works, the line does not. */
    @Volatile var onInternetProven: (() -> Unit)? = null

    /** The last failed attempt: the next attempt on another line within [PREV_LINK_MILLIS] names it (`prev_report_id`). */
    private val prevLink = io.github.zapretkvn.clientreports.PrevLink(PREV_LINK_MILLIS)

    private fun lineKey(ref: ServerRef?, target: ProbeTarget?, tag: String): String =
        ref?.let { "${it.serverId}|${it.via}" } ?: "foreign|${target?.host ?: tag}"

    /** The failed attempt this one follows, if it was on another line less than [PREV_LINK_MILLIS] before; a failure becomes the one the next follows. */
    private fun prevFor(line: String, attemptedAt: Long, failedId: String? = null): String = prevLink.follow(line, attemptedAt, failedId)

    /**
     * Lines the session pins to IPv4 (NaiveIpv4Policy): they can only dial IPv4, so `ip_family` is known even where the app never saw the
     * address (naive resolves inside its own process; vpnbot 2026-12-04: ip_family was missing on every NaiveProxy row).
     */
    private val ipv4OnlyTags = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun noteIpv4Only(tags: Set<String>) {
        ipv4OnlyTags.clear()
        ipv4OnlyTags.addAll(tags)
    }

    /** The v4 facts of a record (empty while vpnbot does not admit them). */
    private fun lineOf(target: ProbeTarget?, keyFp: String, prev: String, coreErr: String, notice: io.github.zapretkvn.clientreports.Notice? = null, tag: String = "", running: Boolean = false, attempt: AttemptBlock = AttemptBlock.EMPTY): io.github.zapretkvn.clientreports.LineFacts {
        if (!ReportChecks.v4Live) return io.github.zapretkvn.clientreports.LineFacts()
        val used = target?.host?.let { host ->
            host.takeIf(ClientReportContract::isIpLiteral) ?: synchronized(addresses) { addresses[host.lowercase()] }
        }
        val family = io.github.zapretkvn.clientreports.IpFamilyOf.address(used).ifEmpty { if (tag.isNotEmpty() && tag in ipv4OnlyTags) "v4" else "" }
        return io.github.zapretkvn.clientreports.LineFacts(
            keyFp, family, prev, coreErr,
            notice?.code.orEmpty(), notice?.takeIf { it.code != io.github.zapretkvn.clientreports.FailureNotice.NONE }?.stage.orEmpty(),
            phase = when {
                !ReportChecks.phaseLive -> ""
                running -> io.github.zapretkvn.clientreports.LineFacts.RUNNING
                else -> io.github.zapretkvn.clientreports.LineFacts.START
            },
            attempt = if (ReportChecks.attemptLive) attempt else AttemptBlock.EMPTY,
        )
    }

    init {
        if (!enabled) log("client-report: выключены (debug-сборка или ${ClientReportSwitch.PROPERTY}=off), ничего не пишется и не отправляется")
    }

    /** The marks of the last run, up to a day old: without a network after a restart the list still says what was known (called once, off the window thread). */
    fun restoreMarks() {
        if (enabled && marks.restore()) marksRevision.value++
    }

    private val app = AppIdentity(APP_NAME, safeVersion(appVersion), PLATFORM)
    private val queue = ReportQueue(File(root, "queue.jsonl"))

    /** App errors not about a server (vpnbot «app_error live» 2026-11-20): counted, one send per code a day. */
    private val appErrors = AppErrorStore(File(root, "app-errors.json"), now)

    /** Error signatures (app_error schema 2, [ErrorSignatures]): grouped for 15 minutes in memory, then on disk until the intake took them. */
    private val problems = ErrorCollector(now)
    private val problemJournal = io.github.zapretkvn.clientreports.ProblemJournal(File(root, "problems.json"), now)
    private val problemChanges = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Changes when [problemList] does; the list itself is made only for a screen that looks at it. */
    val problemVersion: kotlinx.coroutines.flow.StateFlow<Int> get() = problemChanges

    /** «Ошибки и предупреждения» of the diagnostics page: the worst first (owner 2026-12-26). */
    fun problemList(): List<io.github.zapretkvn.clientreports.Problem> = problemJournal.snapshot()

    fun loadProblems() {
        scope.launch {
            problemJournal.load()
            problemChanges.value++
        }
    }

    fun clearProblems() {
        problemJournal.clear()
        problemChanges.value++
        scope.launch { problemJournal.save() }
    }
    private val errorGroups = ErrorGroupStore(File(root, "error-groups.json"), now)
    // «-2»: vpnbot's v2 (2026-11-19 19:37 UTC) no longer places a v1 value in any network, so one kept by an
    // older version is left behind and a fresh one is asked (the value itself stays opaque).
    private val tokens = NetworkTokenCache(File(root, "network-token-2"))
    private val ingest = IngestHostCache(File(root, "ingest-hosts"))
    private val random = SecureRandom().asKotlinRandom()

    private val ways = IntakeWays(File(root, "intake-way"))

    /** Путь и имя → когда не ответили; такое имя идёт на этом пути последним [IngestHosts.FAILED_FOR_MILLIS]. Закрытое напрямую имя через туннель работает. */
    private val failedHosts = HashMap<IntakeWay, Long>()

    /** The ingest's clock from its replies: `attempted_at` goes in its time (vpnbot 2026-11-20). */
    private val clock = ReportClock()

    /** report_id → the offset it was accepted with: its completion copy keeps the same `attempted_at`. */
    private val sentOffsets = LinkedHashMap<String, Long>()
    private val flushing = Mutex()
    private val preflight = object : LinkedHashMap<String, ReportCheck>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReportCheck>?) = size > 32
    }

    @Volatile
    private var stoppedUntilNextAttempt = false

    /** Имя, адрес сервера и установка → когда проверяли (см. [probeSlot]). */
    private val probedAt = HashMap<String, Long>()
    private val flowCheckedAt = HashMap<String, Long>()

    /** report_id → вердикт vpnbot для экрана (последние несколько). */
    private val verdicts = object : LinkedHashMap<String, ServerVerdict>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ServerVerdict>?) = size > 64
    }

    /** Попытки, о которых отчёт уже пишет проверка сервера: отказ запуска их не дублирует. */
    private val attemptedGenerations = object : LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 16
    }

    /** Имя сервера → адрес, к которому подключался запуск (bootstrap): `server_ip` отчёта. */
    private val addresses = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
    }

    private val failureState = MutableStateFlow<FailureReport?>(null)
    private var failure: PendingFailure? = null
    private val failureLock = Mutex()

    /** The last result of each line tried (owner order 2026-12-03: «your internet / this server / our side» at a glance), newest first. */
    private val lineResultsState = MutableStateFlow<List<LineResult>>(emptyList())
    val lineResults: StateFlow<List<LineResult>> = lineResultsState.asStateFlow()

    private fun putLineResult(result: LineResult) {
        if (result.name.isEmpty()) return
        lineResultsState.value = (listOf(result) + lineResultsState.value.filter { it.name != result.name }).take(LINE_RESULTS_KEPT)
    }

    /** Последний отказ для экрана ошибки: что нашла проверка пути и что с отчётом. */
    val failureReport: StateFlow<FailureReport?> = failureState.asStateFlow()

    /** Итог предварительного TCP-соединения к [tag] в сессии [generation] (только для его же отчёта). */
    fun notePreflight(generation: Long, tag: String, check: ReportCheck?) {
        if (check == null) return
        synchronized(preflight) { preflight["$generation|$tag"] = check }
    }

    fun preflightFailed(generation: Long, tag: String): Boolean =
        synchronized(preflight) { preflight["$generation|$tag"] }?.let { it.result != ReportChecks.ANSWERED } == true

    private fun preflightOf(generation: Long, tag: String): ReportCheck? = synchronized(preflight) { preflight["$generation|$tag"] }

    /** Адрес сервера [host], выбранный запуском (DoH, система или кэш). */
    fun noteAddress(host: String, address: String?) {
        if (address.isNullOrBlank()) return
        synchronized(addresses) { addresses[host.lowercase()] = address }
    }

    /** Новая попытка подключения: прошлый отказ с экрана снимается. */
    fun beginAttempt(generation: Long) {
        serverIds.sessionStarts()
        scope.launch {
            failureLock.lock()
            try {
                if (failure?.generation != generation) {
                    failure = null
                    failureState.value = null
                }
            } finally {
                failureLock.unlock()
            }
        }
    }

    /**
     * Конец одной проверки сервера [tag]. Отчёт пишется только о сервере из подписки сервиса и только
     * об отказе, который про сервер; проверка пути и экран — для любого сервера. Вызов дешёвый: пробы,
     * запись и отправка идут в фоне.
     */
    fun onAttempt(
        tag: String,
        outboundType: String?,
        facts: AttemptFacts,
        elapsedMs: Long,
        attemptedAtMillis: Long,
        generation: Long = 0,
        target: ProbeTarget? = null,
        /** Туннель той же попытки ещё обслуживает этот сервер: только тогда пробы «нет данных» что-то значат. */
        stillServing: (() -> Boolean)? = null,
        /** Факты входа через WARP на момент конца подключения (читаются здесь, до фонового запуска). */
        warp: WarpHopFacts = WarpHopFacts.current(),
        /** Reports v4: the fingerprint of the line's key ([io.github.zapretkvn.clientreports.KeyFingerprint]), only for a server of the service. */
        keyFp: String = "",
    ) {
        if (!facts.succeeded && !facts.cancelled) synchronized(attemptedGenerations) { attemptedGenerations[generation] = true }
        scope.launch {
            runCatching {
                val ref = serverIds.lookupRunning(tag, outboundType)
                if (facts.cancelled || facts.succeeded) {
                    // Поток меряется только у серверов сервиса: о чужом удачном отчёта нет, а 64 КБ тратятся.
                    val found = LinkedHashMap<String, ReportCheck>()
                    if (facts.succeeded && ref != null) checkFlow(target)?.let { found["flow"] = it }
                    if (facts.succeeded) found.putAll(warpChecks(warp))
                    if (facts.succeeded) clearFailure()
                    if (facts.succeeded) putLineResult(LineResult(tag, now(), SIDE_WORKS, "подключено"))
                    if (ref != null) {
                        val prev = if (facts.succeeded) prevFor(lineKey(ref, target, tag), attemptedAtMillis) else ""
                        record(
                            ref, null, AttemptOutcome.of(facts), elapsedMs, attemptedAtMillis, details(target, null, warp),
                            carrier = carrierOf(target, outboundType), coreCode = "", checks = found,
                            line = lineOf(target, keyFp, prev, "", tag = tag, attempt = facts.attempt),
                        )
                    }
                    return@runCatching
                }
                onFailure(PendingFailure(generation, tag, ref, facts, elapsedMs, attemptedAtMillis, target, outboundType, stillServing, preflightOf(generation, tag), warp = warp, keyFp = if (ref != null) keyFp else ""))
            }.onFailure { log("client-report: запись не удалась: ${it.javaClass.simpleName}") }
        }
    }

    /**
     * Отказ запуска до проверки сервера (адрес, ядро, настройки) или без неё: факты — код ошибки.
     * Если проверка этой попытки уже записала отказ, ничего не делается.
     */
    fun onStartFailure(generation: Long, tag: String, outboundType: String?, code: String, networkLost: Boolean, target: ProbeTarget?, keyFp: String = "") {
        if (synchronized(attemptedGenerations) { attemptedGenerations.containsKey(generation) }) return
        val startedAt = now()
        scope.launch {
            runCatching {
                val facts = AttemptFacts(
                    coreCode = code.takeIf(String::isNotBlank),
                    networkLost = networkLost,
                    udpTransport = target?.udp == true,
                )
                val ref = serverIds.lookupRunning(tag, outboundType)
                onFailure(PendingFailure(generation, tag, ref, facts, 0, startedAt, target, outboundType, null, preflightOf(generation, tag), keyFp = if (ref != null) keyFp else ""))
            }.onFailure { log("client-report: отказ запуска не записан: ${it.javaClass.simpleName}") }
        }
    }

    /**
     * The server [tag] of a WORKING connection died (owner 2026-12-22: "send a report so that the VPN project sees that the server does
     * not work"). It goes as an ordinary failed attempt on that line, with the path check to the server: the service marks lines by these.
     * [answered]: the server carried something in this connection before; false = a pick kept although it never answered its check.
     */
    fun onServerDied(generation: Long, tag: String, outboundType: String?, code: String, target: ProbeTarget?, keyFp: String = "", answered: Boolean = true) {
        val at = now()
        scope.launch {
            runCatching {
                val ref = serverIds.lookupRunning(tag, outboundType)
                val facts = AttemptFacts(coreCode = code.takeIf(String::isNotBlank), networkLost = false, udpTransport = target?.udp == true, attempt = AttemptBlock(trigger = AttemptBlock.SESSION))
                log("client-report: the server of the session went silent, ${if (answered) "it had answered in this connection" else "it had never answered"}")
                onFailure(PendingFailure(generation, tag, ref, facts, 0, at, target, outboundType, null, null, keyFp = if (ref != null) keyFp else "", running = answered))
            }.onFailure { log("client-report: a server that died was not recorded: ${it.javaClass.simpleName}") }
        }
    }

    /** The same server answers again without a reconnect: the home screen must not say «сервер не ответил» under «Всё работает». The report itself stays sent. */
    fun onServerReturned(tag: String) {
        scope.launch {
            if (failure?.tag != tag) return@launch
            clearFailure()
            putLineResult(LineResult(tag, now(), SIDE_WORKS, "снова отвечает"))
        }
    }

    private suspend fun onFailure(pending: PendingFailure) {
        pending.prevReportId = prevFor(lineKey(pending.ref, pending.target, pending.tag), pending.attemptedAt, pending.reportId)
        failureLock.lock()
        try {
            failure = pending
            publish(pending)
        } finally {
            failureLock.unlock()
        }
        val target = pending.target
        val probe = probe
        val coreCode = AttemptOutcome.coreCode(pending.facts)
        // Туннель поднят, данных нет: путь до сервера доказан, говорить могут только пробы «нет данных».
        val noData = pending.facts.trafficFailed && noDataProbe != null && target != null &&
            pending.stillServing?.invoke() == true && probeSlot(target)
        val path = !noData && !pending.facts.trafficFailed && target != null && probe != null &&
            ReportChecks.needsPathCheck(coreCode) && probeSlot(target)
        // The WARP hop's start is a fact the app already has too (no traffic): it goes with the first copy.
        pending.checks.putAll(warpChecks(pending.warp))
        // The app's own health check is a fact it already has (vpnbot 2026-11-20): no traffic, no rarity limit; it goes
        // with the first copy when the core gave no code.
        if (coreCode.isEmpty()) pending.facts.health?.let { pending.checks[ReportChecks.HEALTH] = it }
        // Completion (vpnbot «completion live» 19.11.2026): часть ядра уходит сразу — панель видит отказ без ожидания,
        // и попытка встаёт в сеть, из которой сделана; целиком тот же отчёт — после проверки.
        pending.record = recordFailure(pending, complete = if (noData || path) false else null)
        pending.status = statusOf(pending)
        publish(pending)
        if (noData) {
            pending.checking = true
            publish(pending)
            runCatching { noDataProbe?.run { pending.stillServing?.invoke() == true } }.getOrNull()?.let { pending.checks.putAll(it) }
        } else if (path && target != null && probe != null) {
            pending.checking = true
            publish(pending)
            val known = synchronized(addresses) { addresses[target.host.lowercase()] }
            val facts = runCatching { probe.run(target, known) }.getOrNull() ?: PathFacts()
            pending.checks.putAll(facts.checks)
            pending.probedAddress = facts.probedAddress
            if (listOf("control_front", "control_neutral").any { facts.checks[it]?.result == ReportChecks.ANSWERED }) onInternetProven?.invoke()
            facts.probedAddress?.let { takeSlot(probedAt, "ip:$it", PATH_CHECK_PER_SERVER_MILLIS) }
        } else if (!pending.facts.udpTransport && pending.preflight != null) {
            // Предпроверка TCP уже была частью запуска (не новая проба): её факт идёт, когда путь не проверялся.
            pending.checks["tcp_preflight"] = pending.preflight
        }
        if (pending.checking) {
            pending.checking = false
            pending.checked = true
            log("client-report: проверка пути → ${summary(pending.checks)}")
            // Everything that can be sent goes by itself (owner 2026-11-19: «send everything we possibly can
            // automatically, even without the button»); a server of the user's own goes in full.
            pending.record?.let { first -> pending.record = recordFailure(pending, complete = true, reportId = first.reportId) }
        }
        pending.status = statusOf(pending)
        publish(pending)
    }

    private suspend fun recordFailure(pending: PendingFailure, complete: Boolean? = null, reportId: String = "", flushNow: Boolean = true): AttemptRecord? {
        val ref = pending.ref
        val foreign = if (ref == null) foreignOf(pending) ?: return null else null
        if (foreign != null) foreignGate.failed(foreign.protocol)
        return record(
            ref, foreign, ReportOutcome.Failed, pending.elapsedMs, pending.attemptedAt, details(pending.target, pending.probedAddress, pending.warp),
            carrier = carrierOf(pending.target, pending.outboundType), coreCode = AttemptOutcome.coreCode(pending.facts),
            checks = pending.checks, complete = complete, reportId = reportId.ifEmpty { pending.reportId }, flushNow = flushNow,
            line = lineOf(
                pending.target, pending.keyFp, pending.prevReportId,
                // the core's error class: its error lines of this session about this line (the no-data check's own flow included)
                if (ReportChecks.v4Live) CoreErrClass.of(runCatching { coreErrors(pending.generation, pending.tag) }.getOrDefault(emptyList())) else "",
                if (ReportChecks.v4Live) noticeOf(pending) else null,
                tag = pending.tag,
                running = pending.running,
                attempt = pending.facts.attempt.copy(tunnelLine = if (pending.checks.keys.any { it.startsWith("tunnel_") }) AttemptBlock.SAME else ""),
            ),
        )
    }

    private fun carrierOf(target: ProbeTarget?, outboundType: String?): String = target?.carrier ?: ReportChecks.carrierOf(outboundType)

    /**
     * Не чаще одной проверки на установку за [PATH_CHECK_PER_INSTALL_MILLIS] и на имя и адрес сервера за
     * [PATH_CHECK_PER_SERVER_MILLIS] (строки на одном адресе, например «через Россию», делят его).
     */
    private fun probeSlot(target: ProbeTarget): Boolean {
        val address = BlockProbe.literalAddress(target.host)?.hostAddress ?: synchronized(addresses) { addresses[target.host.lowercase()] }
        val keys = buildList {
            add("install" to PATH_CHECK_PER_INSTALL_MILLIS)
            add("host:${target.host.lowercase()}" to PATH_CHECK_PER_SERVER_MILLIS)
            address?.let { add("ip:$it" to PATH_CHECK_PER_SERVER_MILLIS) }
        }
        synchronized(probedAt) {
            if (keys.any { (key, interval) -> probedAt[key]?.let { now() - it < interval } == true }) return false
        }
        keys.forEach { (key, interval) -> takeSlot(probedAt, key, interval) }
        return true
    }

    /**
     * Кнопка «Отправить отчёт»: отказ, о котором отчёт ещё не написан, пишется с пометкой `local_*`,
     * если он не про сервер; очередь отправляется сразу. Итог — на [failureReport].
     */
    fun forceReport() {
        scope.launch {
            runCatching {
                val pending = failure ?: return@runCatching
                // Чужой сервер — полностью (адрес, порт, протокол, имя); обычно уже записан сам, кнопка лишь отправляет сразу.
                if (pending.ref == null && foreignOf(pending) == null) return@runCatching
                pending.status = SendStatus.Sending
                publish(pending)
                if (pending.record == null) pending.record = recordFailure(pending, flushNow = false)
                stoppedUntilNextAttempt = false
                flushLocked(wait = true)
                pending.status = statusOf(pending)
                log("client-report: отчёт по кнопке — ${if (pending.status == SendStatus.Sent) "отправлен" else "в очереди"}")
                publish(pending)
            }.onFailure { log("client-report: отчёт по кнопке не записан: ${it.javaClass.simpleName}") }
        }
    }

    private fun foreignOf(pending: PendingFailure): ForeignServer? {
        val target = pending.target ?: return null
        return ForeignServer.of(target.host, target.protocol, pending.tag)
    }

    /** Подробности отчёта: общие из [context] и про этот сервер (адрес, порт, транспорт, защита). */
    private suspend fun details(target: ProbeTarget?, probedAddress: String?, warp: WarpHopFacts? = null): AttemptDetails {
        var base = runCatching { context() }.getOrDefault(AttemptDetails())
        // WARP hop: on/off and handshake retries of this connect (dropped by cleaned() until vpnbot admits them).
        if (warp != null) base = base.copy(
            settings = (base.settings ?: ReportSettings()).copy(warpEntry = warp.enabled),
            warpRetries = warp.retries.takeIf { warp.enabled },
        )
        if (target == null) return base.cleaned()
        val literal = BlockProbe.literalAddress(target.host)?.hostAddress
        val noted = synchronized(addresses) { addresses[target.host.lowercase()] }
        return base.copy(
            serverIp = literal ?: noted ?: probedAddress,
            port = target.port,
            transport = target.transport,
            security = target.security,
        ).cleaned()
    }

    /** The hop's probes from [WarpHopFacts]; the contract module owns the rules ([ReportChecks.warpChecks]). */
    private fun warpChecks(warp: WarpHopFacts?): Map<String, ReportCheck> = warp?.let {
        ReportChecks.warpChecks(
            it.enabled,
            it.register?.let { probe -> ReportCheck(probe.result, probe.ms.coerceIn(0, ReportChecks.MAX_CHECK_MS)) },
            it.tunnel?.let { probe -> ReportCheck(probe.result, probe.ms.coerceIn(0, ReportChecks.MAX_CHECK_MS)) },
        )
    }.orEmpty()

    private fun statusOf(pending: PendingFailure): SendStatus {
        val record = pending.record ?: return if (pending.ref == null && foreignOf(pending) == null) SendStatus.NotOurs else SendStatus.Available
        return if (queue.pending(now()).contains(record)) SendStatus.Queued else SendStatus.Sent
    }

    private fun publish(pending: PendingFailure) {
        if (failure !== pending) return
        val verdict = pending.record?.let { record -> synchronized(verdicts) { verdicts[record.reportId] } }
        failureState.value = FailureReport(
            generation = pending.generation,
            checking = pending.checking,
            diagnosisText = verdict?.text ?: if (pending.record != null && !pending.checking) WAITING_TEXT else null,
            detail = verdict?.detail,
            status = pending.status,
            line = pending.tag,
            running = pending.running,
            notice = noticeOf(pending, verdict?.text),
        ).also { report ->
            report.notice?.let { n -> putLineResult(LineResult(pending.tag, now(), sideOf(n.code), n.text.removePrefix("«${pending.tag}»: "))) }
        }
    }

    private fun noticeOf(pending: PendingFailure, verdictText: String? = pending.record?.let { record -> synchronized(verdicts) { verdicts[record.reportId] }?.text }) =
        io.github.zapretkvn.clientreports.FailureNotice.of(pending.tag, pending.facts, pending.checks, verdictText)

    /** Удача снимает отказ с экрана: на ошибку больше нечего показывать. */
    private suspend fun clearFailure() {
        failureLock.lock()
        try {
            failure = null
            failureState.value = null
        } finally {
            failureLock.unlock()
        }
    }

    /** `flow` после удачи: не чаще раза в [FLOW_CHECK_PER_SERVER_MILLIS] на сервер, только TCP-строки. */
    private suspend fun checkFlow(target: ProbeTarget?): ReportCheck? {
        val probe = probe
        if (target == null || target.carrier != "tcp" || probe == null || !takeSlot(flowCheckedAt, target.host, FLOW_CHECK_PER_SERVER_MILLIS)) return null
        val flow = runCatching { probe.flow(vpnNetwork()) }.getOrNull()
        log("client-report: замер потока → ${flow?.let { "${it.result}, ${it.bytes} Б, ${it.millis} мс" } ?: "не запускался"}")
        return flow
    }

    private fun takeSlot(map: HashMap<String, Long>, key: String, intervalMillis: Long): Boolean = synchronized(map) {
        val last = map[key]
        if (last != null && now() - last < intervalMillis) return false
        if (map.size > 64) map.entries.removeAll { now() - it.value >= PATH_CHECK_PER_SERVER_MILLIS }
        map[key] = now()
        true
    }

    /** Пробы одной строкой для журнала: имена, итоги и время, без адресов. */
    private fun summary(checks: Map<String, ReportCheck>): String =
        ReportChecks.ordered(checks).entries.joinToString(" ") { (probe, check) ->
            "$probe=${check.result}/${check.millis}мс" + (check.bytes?.let { "/${it}Б" } ?: "")
        }.ifEmpty { "проб нет" }

    private suspend fun record(
        ref: ServerRef?,
        foreign: ForeignServer?,
        outcome: ReportOutcome,
        elapsedMs: Long,
        attemptedAtMillis: Long,
        details: AttemptDetails,
        carrier: String,
        coreCode: String,
        checks: Map<String, ReportCheck>,
        complete: Boolean? = null,
        reportId: String = "",
        flushNow: Boolean = true,
        line: io.github.zapretkvn.clientreports.LineFacts = io.github.zapretkvn.clientreports.LineFacts(),
    ): AttemptRecord? {
        if (ref == null && foreign == null || !enabled) return null
        val key = networkKey()
        if (tokens.needsRefresh(key, now())) refreshToken(key)
        val record = AttemptRecord(
            serverId = ref?.serverId.orEmpty(),
            product = ref?.product.orEmpty(),
            outcome = outcome,
            failedStep = "",
            detail = "",
            elapsedMs = elapsedMs.coerceIn(0, ClientReportContract.MAX_ELAPSED_MS),
            attemptedAtMillis = attemptedAtMillis,
            networkToken = tokens.current(key, now()),
            foreign = foreign,
            details = details,
            reportId = reportId.ifEmpty { ClientReportContract.newReportId() },
            via = ref?.via.orEmpty(),
            carrier = carrier.takeIf { it in ReportChecks.CARRIERS } ?: "tcp",
            coreCode = ReportChecks.coreCodeOf(coreCode),
            checks = ReportChecks.ordered(checks),
            complete = complete,
            line = if (line.isEmpty) io.github.zapretkvn.clientreports.LineFacts() else line,
        )
        queue.add(record)
        val part = when (complete) { false -> ", первая копия"; true -> ", дополнение"; null -> "" }
        log(
            "client-report: ${ref?.let { "${it.product}/${it.serverId}" } ?: "чужой ${foreign?.protocol}"} ${outcome.code}" +
                (if (record.coreCode.isNotEmpty()) " ${record.coreCode}" else "") +
                ", проб ${record.checks.size}$part, в очереди ${queue.size()}",
        )
        if (flushNow) {
            stoppedUntilNextAttempt = false
            flushLocked()
        }
        return record
    }

    /** Повод отправить очередь (подключение, запуск приложения). */
    /**
     * An app error not about any server (crash, start without a server, subscription, update, permission, storage):
     * a code and, for a crash, frames — never a message, path, address or URL. Goes with the next send.
     */
    fun onAppError(error: AppError, atMillis: Long = now(), version: String = app.version) {
        if (!enabled) return
        scope.launch {
            runCatching {
                val key = networkKey()
                if (tokens.needsRefresh(key, now())) refreshToken(key)
                val details = runCatching { context() }.getOrDefault(AttemptDetails())
                val record = appErrors.add(error, version, tokens.current(key, now()), details, atMillis) ?: return@runCatching
                log("client-report: ошибка приложения ${error.code} (${error.step}), раз: ${record.count}")
                stoppedUntilNextAttempt = false
                flushLocked()
            }.onFailure { log("client-report: ошибка приложения не записана: ${it.javaClass.simpleName}") }
        }
    }

    /**
     * One problem of the app itself: a journal line of level WARN or ERROR, a crash, an ANR. A new one goes to the service at once with
     * everything gathered by then (owner 2026-12-26), repeats wait for the window. There is no timer: a window that has lasted 15 minutes is
     * closed by the next problem or the next send, and by the end of the VPN session or of the screen ([closeWindow], [saveWindow]).
     */
    fun onProblem(errorKind: String, source: String, level: String, type: String, where: List<String>, text: String, sample: String, atMillis: Long = now()) {
        val catalog = io.github.zapretkvn.clientreports.ProblemCatalog
        val problem = if (errorKind == "log") catalog.classify(level, source, text) else catalog.crash
        val urgent = problemJournal.note(problem, errorKind, source, text, atMillis)
        problemChanges.value++
        if (enabled && (problems.note(errorKind, source, level, type, where, text, sample, atMillis, problem) || urgent)) closeWindow()
    }

    /** The open window goes to the disk and to the intake (the VPN session ended, or the window is over). */
    fun closeWindow() {
        if (!enabled) return
        scope.launch {
            runCatching {
                problemJournal.save()
                val groups = problems.take()
                errorGroups.add(groups, app.version)
                if (groups.isEmpty() || !ErrorSignatures.live) return@runCatching
                stoppedUntilNextAttempt = false
                flushLocked()
            }
        }
    }

    /** The open window goes to the disk only (the app left the screen and may be killed): the next send takes it along. */
    fun saveWindow() {
        scope.launch {
            runCatching {
                problemJournal.save()
                if (enabled) errorGroups.add(problems.take(), app.version)
            }
        }
    }

    /**
     * Crashes and exits of an earlier run, turned into app errors once ([AppErrorStore.seenUntil]). [installedAtMillis]: when this version was installed;
     * what happened before goes under the version that ran then ([io.github.zapretkvn.clientreports.VersionLog]). Where that one is not known
     * (the first start with the log) only the signature goes, and its text says «before the update».
     */
    fun onPreviousRun(
        crash: Pair<Long, AppError>?,
        exit: Pair<Long, AppError>?,
        native: io.github.zapretkvn.clientreports.NativeCrash? = null,
        go: io.github.zapretkvn.clientreports.GoPanic? = null,
        installedAtMillis: Long? = null,
    ) {
        val versions = io.github.zapretkvn.clientreports.VersionLog(File(root, "versions"))
        if (installedAtMillis != null) versions.started(app.version, installedAtMillis)
        val seen = appErrors.seenUntil()
        // The core's text is taken from the disk once, so it is new even when the bare exit of the same crash was told by the version before.
        listOfNotNull(crash, exit).filter { it.first > seen || go != null && it === exit }.sortedBy { it.first }.forEach { (at, error) ->
            val ran = if (installedAtMillis == null) app.version else versions.at(at)
            if (ran != null) onAppError(error, at, ran)
            val kind = if (error.code == "crash:anr") "stall" else if (error.code == "crash:native_crash") "core" else "exception"
            // Without the place every native crash ever was one signature (5 installs of 0.7.13-0.7.17 that nobody could tell apart, 2026-12-25).
            // The core's own words come first: the tombstone of a Go panic names only the place where the process is ended (2026-12-26).
            val place = if (kind == "core") go?.let { it.text to it.sample } ?: native?.let { it.text to it.sample } else null
            val (said, sample) = place ?: (error.code to error.code + " " + error.frames.take(ErrorSignatures.MAX_WHERE).joinToString(" < "))
            if (place != null) log("прошлый запуск: $sample")
            val text = if (ran == null && BEFORE_UPDATE !in said) "$said $BEFORE_UPDATE" else said
            if (ran == app.version) onProblem(kind, "app", "ERROR", error.code, error.frames, text, sample, at) else onPastProblem(ran ?: app.version, kind, error, text, sample, at)
        }
        listOfNotNull(crash?.first, exit?.first).maxOrNull()?.let {
            appErrors.see(it)
            closeWindow()
        }
    }

    /** A problem of an earlier version: a window of its own, because a window goes under one version. */
    private fun onPastProblem(version: String, kind: String, error: AppError, text: String, sample: String, atMillis: Long) {
        val problem = io.github.zapretkvn.clientreports.ProblemCatalog.crash
        problemJournal.note(problem, kind, "app", text, atMillis)
        problemChanges.value++
        if (!enabled) return
        val past = io.github.zapretkvn.clientreports.ErrorCollector(now)
        past.note(kind, "app", "ERROR", error.code, error.frames, text, sample, atMillis, problem)
        scope.launch {
            runCatching {
                errorGroups.add(past.take(), version)
                if (ErrorSignatures.live) flushLocked()
            }
        }
    }

    fun flush() {
        if (stoppedUntilNextAttempt || !enabled) return
        scope.launch { runCatching { flushLocked() } }
    }

    private suspend fun flushLocked(wait: Boolean = false) {
        if (!enabled) return
        if (wait) flushing.lock() else if (!flushing.tryLock()) return
        try {
            while (true) {
                val installId = installId()
                val batch = IngestHosts.takeBatch(queue.pending(now()), ClientReportContract.MAX_BATCH, IngestHosts.MAX_BODY_BYTES) {
                    ClientReportJson.batch(installId, app, it, ClientReportContract.SENT_DIRECT).toByteArray(Charsets.UTF_8).size
                }
                if (batch.isEmpty()) {
                    flushAppErrors()
                    flushErrorGroups()
                    flushLineFacts()
                    flushComplaints()
                    return
                }
                // A refused batch is split until the refused reports stand alone: the good ones are never lost with them.
                val stopped = BatchDelivery.deliver(batch, ::sendCorrected, { part, action ->
                    queue.remove(part)
                    if (action == SendAction.Drop) log("client-report: приёмник отклонил ${part.size} отч., убраны")
                }) ?: continue
                stoppedUntilNextAttempt = stopped == SendAction.KeepAndStop
                return
            }
        } finally {
            flushing.unlock()
        }
    }

    private val lineFacts = ArrayList<io.github.zapretkvn.clientreports.LineFactRecord>()

    /**
     * Destination networks the current line cannot reach while it reaches others ([io.github.zapretkvn.clientreports.ZeroDownTracker],
     * owner 2026-12-17). Only a line of our service; kept in memory (an hour-old observation is not worth a file).
     */
    fun onZeroDown(tag: String, outboundType: String?, keyFp: String, facts: List<io.github.zapretkvn.clientreports.ZeroDownFact>, aliveDests: Int) {
        if (!enabled || !io.github.zapretkvn.clientreports.ReportChecks.zeroDownLive || facts.isEmpty()) return
        scope.launch {
            runCatching {
                val ref = serverIds.lookupRunning(tag, outboundType) ?: return@runCatching
                val record = io.github.zapretkvn.clientreports.ZeroDownRecord(
                    reportId = ClientReportContract.newReportId(), line = ref, keyFp = keyFp, observedAtMillis = now(), windowSeconds = 60,
                    aliveDests = aliveDests.coerceIn(1, 1000), dests = facts.take(io.github.zapretkvn.clientreports.ZeroDownTracker.MAX_FACTS),
                    appVersion = app.version, networkToken = tokens.current(networkKey(), now()),
                )
                if (!record.valid) return@runCatching
                keepLineFact(record)
                log("client-report: zero_down: сетей без ответа ${facts.size}, другие назначения отвечают: $aliveDests")
                stoppedUntilNextAttempt = false
                flush()
            }.onFailure { log("client-report: zero_down не записан: ${it.javaClass.simpleName}") }
        }
    }

    /** The speed and the answers of the YouTube cache nodes on one line during a window ([io.github.zapretkvn.clientreports.VideoNodeTracker]). */
    fun onVideoNodes(tag: String, outboundType: String?, keyFp: String, window: io.github.zapretkvn.clientreports.VideoNodesWindow) {
        if (!enabled || !io.github.zapretkvn.clientreports.ReportChecks.videoNodesLive) return
        scope.launch {
            runCatching {
                val ref = serverIds.lookupRunning(tag, outboundType) ?: return@runCatching
                val record = io.github.zapretkvn.clientreports.VideoNodesRecord(
                    reportId = ClientReportContract.newReportId(), line = ref, keyFp = keyFp, observedAtMillis = now(),
                    windowSeconds = window.windowSeconds, nodes = window.nodes, appVersion = app.version, networkToken = tokens.current(networkKey(), now()),
                )
                if (!record.valid) return@runCatching
                keepLineFact(record)
                log("client-report: video_nodes: узлов ${window.nodes.size}, запросов ${window.nodes.sumOf { it.requests }}, без ответа ${window.nodes.sumOf { it.unanswered }}")
                stoppedUntilNextAttempt = false
                flush()
            }.onFailure { log("client-report: video_nodes не записан: ${it.javaClass.simpleName}") }
        }
    }

    /** The numbers of UDP over one NaiveProxy line during a window ([io.github.zapretkvn.clientreports.UdpHourTracker]). */
    fun onUdpHour(tag: String, outboundType: String?, keyFp: String, window: io.github.zapretkvn.clientreports.UdpHourWindow) {
        if (!enabled || !io.github.zapretkvn.clientreports.ReportChecks.udpHourLive) return
        scope.launch {
            runCatching {
                val ref = serverIds.lookupRunning(tag, outboundType) ?: return@runCatching
                val record = io.github.zapretkvn.clientreports.UdpHourRecord(
                    reportId = ClientReportContract.newReportId(), line = ref, keyFp = keyFp, observedAtMillis = now(), window = window,
                    networkType = runCatching { context().cleaned().networkType }.getOrNull()?.takeIf { it in io.github.zapretkvn.clientreports.UdpHourRecord.NETWORKS } ?: "other", appVersion = app.version, networkToken = tokens.current(networkKey(), now()),
                )
                if (!record.valid) return@runCatching
                keepLineFact(record)
                log("client-report: udp_hour: потоков ${window.numbers.opened}, не открылось ${window.numbers.failed}, путь до выхода ${window.numbers.rttMillis.sorted().let { if (it.isEmpty()) "-" else it[it.size / 2].toString() }} мс")
                stoppedUntilNextAttempt = false
                flush()
            }.onFailure { log("client-report: udp_hour не записан: ${it.javaClass.simpleName}") }
        }
    }

    /** The short breaks of one line during a window ([io.github.zapretkvn.clientreports.LinePausesTracker]). */
    fun onLinePauses(tag: String, outboundType: String?, keyFp: String, transport: String, window: io.github.zapretkvn.clientreports.LinePausesWindow) {
        if (!enabled || !io.github.zapretkvn.clientreports.ReportChecks.linePausesLive) return
        scope.launch {
            runCatching {
                val ref = serverIds.lookupRunning(tag, outboundType) ?: return@runCatching
                val record = io.github.zapretkvn.clientreports.LinePausesRecord(
                    reportId = ClientReportContract.newReportId(), line = ref, keyFp = keyFp, observedAtMillis = now(), window = window, transport = transport,
                    networkType = runCatching { context().cleaned().networkType }.getOrNull()?.takeIf { it in io.github.zapretkvn.clientreports.UdpHourRecord.NETWORKS } ?: "other", appVersion = app.version, networkToken = tokens.current(networkKey(), now()),
                )
                if (!record.valid) return@runCatching
                keepLineFact(record)
                log("client-report: line_pauses: пауз ${window.pauses.count} за ${window.pauses.watchedSeconds} с работы линии")
                stoppedUntilNextAttempt = false
                flush()
            }.onFailure { log("client-report: line_pauses не записан: ${it.javaClass.simpleName}") }
        }
    }

    private val foreignGate = io.github.zapretkvn.clientreports.ForeignConnectedGate()

    /** The server [tag] carried data: for one of the person's own, the protocol and the version of the app go out, nothing about the server ([io.github.zapretkvn.clientreports.ForeignConnectedRecord]). */
    fun onServerCarries(tag: String, outboundType: String?, protocol: String) {
        if (!enabled || !io.github.zapretkvn.clientreports.ReportChecks.foreignConnectedLive) return
        scope.launch {
            runCatching {
                if (serverIds.lookupRunning(tag, outboundType) != null) return@runCatching   // a server of our service has a report of every attempt
                val record = io.github.zapretkvn.clientreports.ForeignConnectedRecord(ClientReportContract.newReportId(), protocol, now(), app.version)
                if (!record.valid || !foreignGate.take(protocol, now())) return@runCatching
                keepLineFact(record)
                log("client-report: foreign_connected: $protocol, без адреса и имени")
                stoppedUntilNextAttempt = false
                flush()
            }.onFailure { log("client-report: foreign_connected не записан: ${it.javaClass.simpleName}") }
        }
    }

    // ---- what the service says about its lines, and the person's own complaints (owner 2026-12-25) ----

    private val marks = LineMarksBook(File(root, "service-marks.json"))
    private val marksRevision = MutableStateFlow(0)
    private val asking = Mutex()
    @Volatile private var marksDueAt = 0L

    /** Moves when the marks of the lines may have changed ([lineState]). */
    override val lineMarks: StateFlow<Int> = marksRevision.asStateFlow()

    override fun isOurs(tag: String, outboundType: String?): Boolean = enabled && ReportChecks.lineMarksLive && serverIds.lookup(tag, outboundType) != null

    /** What the service says about the line [tag] now; null = nothing (a foreign server, no fresh answer). */
    override fun lineState(tag: String, outboundType: String?): LineState? = serverIds.lookup(tag, outboundType)?.let { marks.stateOf(it, now()) }

    /**
     * The server list is on the screen: the marks are asked again when the copy is older than 10 to 15 minutes. Called by events of
     * the screen (opened, returned to, a check started, a line opened), there is no timer.
     */
    override fun askLineMarks() {
        if (!enabled || !ReportChecks.lineMarksLive || now() < marksDueAt || serverIds.mappedServers() == 0) return
        scope.launch {
            if (!asking.tryLock()) return@launch
            try {
                if (runCatching { race() }.getOrNull() != null) {
                    onNetwork()
                } else {
                    // Neither our names nor the VPN: the public copy beside the feed of names, the same marks without a word about the person.
                    val copied = runCatching { getCopy() }.getOrDefault(false)
                    marksDueAt = now() + if (copied) LineMarksBook.ASK_AGAIN_MILLIS + random.nextLong(LineMarksBook.ASK_SPREAD_MILLIS) else MARKS_RETRY_MILLIS
                    log("client-report: метки серверов: ${if (copied) "из копии" else "нет ответа"}")
                    if (copied) marksRevision.value++
                    if (ingest.feedDue(now(), nothingAnswered = true)) runCatching { refreshFeed() }
                }
            } finally {
                asking.unlock()
            }
        }
    }

    private fun getCopy(): Boolean = overRoads(LineMarksBook.COPIES) { _, text -> true.takeIf { marks.onCopy(text, now()) } } ?: false

    private var wokenAt = 0L

    /**
     * A network came up, the VPN connected, or the intake answered: what waits on disk goes now, not with the next start (owner 2026-12-25).
     * Called by events, looks at two short files, and does nothing when nothing waits.
     */
    fun onNetwork() {
        if (!enabled || stoppedUntilNextAttempt || now() - wokenAt in 0 until WAKE_EVERY_MILLIS) return
        wokenAt = now()
        scope.launch {
            runCatching { if (complaints.pending(now()).isNotEmpty() || queue.pending(now()).isNotEmpty()) flushLocked() }
        }
    }

    private val complaints = ComplaintQueue(File(root, "complaints.jsonl"))
    private val complaintStates = MutableStateFlow<Map<String, ComplaintState>>(emptyMap())

    /** report_id → where the complaint is; only those made since the program started. */
    override val complaintState: StateFlow<Map<String, ComplaintState>> = complaintStates.asStateFlow()

    /**
     * The person says what is wrong with the line [tag] of our service. On disk before it is sent. Returns the id to look up in
     * [complaintState]; null = not a line of ours or not a complaint of the contract.
     */
    override fun complain(
        tag: String,
        outboundType: String?,
        problem: ComplaintProblem,
        resource: ComplaintResource?,
        words: String,
        connected: Boolean,
        pingMillis: Int?,
        speedKbit: Int?,
    ): String? {
        if (!enabled || !ReportChecks.lineMarksLive) return null
        val ref = serverIds.lookup(tag, outboundType) ?: return null
        val at = now()
        val record = ComplaintRecord(
            reportId = ClientReportContract.newReportId(), line = ref, observedAtMillis = at, problem = problem, resource = resource,
            words = if (resource == ComplaintResource.Other) ComplaintRecord.cleanWords(words) else "",
            connected = connected, pingMillis = pingMillis?.takeIf { it > 0 }, speedKbit = speedKbit?.takeIf { it > 0 }, appVersion = app.version,
        )
        return keepComplaints(listOf(tag to record), "жалоба на сервер записана: ${problem.code}${resource?.let { "/" + it.code }.orEmpty()}").singleOrNull()
    }

    override fun sendBreaks(lines: List<BreaksOfLine>): List<String> {
        if (!enabled || !ReportChecks.lineMarksLive) return emptyList()
        val at = now()
        val records = lines.mapNotNull { line ->
            val ref = serverIds.lookup(line.tag, line.outboundType) ?: return@mapNotNull null
            line.tag to ComplaintRecord(
                reportId = ClientReportContract.newReportId(), line = ref, observedAtMillis = at, problem = ComplaintProblem.Losing, connected = line.connected,
                appVersion = app.version, breaks = line.breaks.take(ComplaintRecord.MAX_BREAKS), shortPauses = line.shortPauses,
            )
        }
        return keepComplaints(records, "история обрывов записана для отправки, серверов: ${records.size}")
    }

    /** On disk first, then sent. The ids of those that fit the contract. */
    private fun keepComplaints(asked: List<Pair<String, ComplaintRecord>>, told: String): List<String> {
        val records = asked.filter { it.second.valid }
        if (records.isEmpty()) return emptyList()
        records.forEach { setComplaint(it.second.reportId, ComplaintState.Sending) }
        scope.launch {
            runCatching {
                val network = runCatching { context().cleaned().networkType }.getOrNull().orEmpty()
                records.forEach { (tag, record) ->
                    val key = runCatching { keyOf(tag) }.getOrDefault("")
                    complaints.add(record.copy(keyFp = key, networkType = network, networkToken = tokens.current(networkKey(), record.observedAtMillis)))
                }
                log("client-report: $told")
                flushing.lock()
                try {
                    flushComplaints()
                } finally {
                    flushing.unlock()
                }
            }.onFailure { log("client-report: жалоба не отправлена: ${it.javaClass.simpleName}") }
            // Still waiting: it is on disk and goes with the next connection.
            records.forEach { (_, record) -> if (complaintStates.value[record.reportId] == ComplaintState.Sending) setComplaint(record.reportId, ComplaintState.Waiting) }
        }
        return records.map { it.second.reportId }
    }

    private fun setComplaint(id: String, state: ComplaintState) = complaintStates.update { all -> (all + (id to state)).entries.toList().takeLast(32).associate { it.toPair() } }

    private fun flushComplaints() {
        if (!ReportChecks.lineMarksLive) return
        val waiting = complaints.pending(now()).take(APP_ERRORS_PER_BATCH)
        if (waiting.isEmpty()) return
        BatchDelivery.deliver(waiting, { part -> sendCorrected(part, ::sendLineFactsOnce) }, { part, action ->
            complaints.remove(part.map { it.reportId }.toSet())
            part.forEach { setComplaint(it.reportId, if (action == SendAction.Drop) ComplaintState.Refused else ComplaintState.Accepted) }
            if (action == SendAction.Drop) log("client-report: приёмник отклонил жалоб: ${part.size}, убраны")
        })
    }

    private fun keepLineFact(record: io.github.zapretkvn.clientreports.LineFactRecord) =
        synchronized(lineFacts) { lineFacts += record; while (lineFacts.size > 32) lineFacts.removeAt(0) }

    private fun flushLineFacts() {
        // a record older than the intake takes (7 days) would refuse the whole batch: dropped here, with margin
        val waiting = synchronized(lineFacts) { lineFacts.removeAll { now() - it.observedAtMillis > 6L * 24 * 3600 * 1000 }; lineFacts.toList() }
        for ((kind, records) in waiting.groupBy { it.kind }) {
            val stopped = BatchDelivery.deliver(records.take(APP_ERRORS_PER_BATCH), { part -> sendCorrected(part, ::sendLineFactsOnce) }, { part, action ->
                synchronized(lineFacts) { lineFacts.removeAll(part.toSet()) }
                if (action == SendAction.Drop) log("client-report: приёмник отклонил ${part.size} $kind, убраны")
            })
            if (stopped != null) stoppedUntilNextAttempt = stopped == SendAction.KeepAndStop
        }
    }

    private fun sendLineFactsOnce(batch: List<io.github.zapretkvn.clientreports.LineFactRecord>): SendAction? =
        sendAppRecords(batch.first().kind, batch.size) { installId, via, offset -> batch.map { it.json(installId, APP_NAME, PLATFORM, via, offset) } }

    /** App errors after the reports, through the same names, clock and split; a stop leaves them for the next send. */
    private fun flushAppErrors() {
        while (true) {
            val due = appErrors.due(APP_ERRORS_PER_BATCH)
            if (due.isEmpty()) return
            val stopped = BatchDelivery.deliver(due, { part -> sendCorrected(part, ::sendAppErrorsOnce) }, { part, action ->
                appErrors.sent(part)
                if (action == SendAction.Drop) log("client-report: приёмник отклонил ${part.size} ош. приложения, убраны")
            }) ?: continue
            stoppedUntilNextAttempt = stopped == SendAction.KeepAndStop
            return
        }
    }

    private fun flushErrorGroups() {
        if (!ErrorSignatures.live) return
        if (problems.isOver()) errorGroups.add(problems.take(), app.version)
        while (true) {
            val due = ErrorSignatures.takeBatch(errorGroups.due(ErrorSignatures.PER_BATCH), installId(), APP_NAME, PLATFORM)
            if (due.isEmpty()) return
            val stopped = BatchDelivery.deliver(due, { part -> sendCorrected(part, ::sendErrorGroupsOnce) }, { part, action ->
                errorGroups.sent(part)
                if (action == SendAction.Drop) log("client-report: приёмник отклонил ${part.size} подп. ошибок, убраны")
            }) ?: continue
            stoppedUntilNextAttempt = stopped == SendAction.KeepAndStop
            return
        }
    }

    private fun sendErrorGroupsOnce(batch: List<ErrorGroupStore.Pending>): SendAction? {
        val token = tokens.current(networkKey(), now())
        return sendAppRecords("подписи ошибок", batch.size, gzip = true) { installId, via, offset ->
            batch.map { ErrorSignatures.json(installId, APP_NAME, PLATFORM, it, via, token, offset) }
        }
    }

    private fun sendAppErrorsOnce(batch: List<AppErrorRecord>): SendAction? = sendAppRecords("ошибки приложения", batch.size) { installId, via, offset ->
        batch.map { AppErrors.json(installId, APP_NAME, PLATFORM, it, via, offset) }
    }

    /** One batch of records about the app over the ways and the names of the intake. */
    private fun sendAppRecords(what: String, count: Int, gzip: Boolean = false, records: (installId: String, via: String, offset: Long) -> List<JsonObject>): SendAction? {
        val installId = installId()
        return overWays { (path, host) ->
            val all = records(installId, path.sentVia, clock.applied())
            val body = if (gzip) {
                ErrorSignatures.gzipBody(all)
            } else {
                buildJsonObject { put("reports", buildJsonArray { all.forEach { add(it) } }) }.toString().toByteArray(Charsets.UTF_8)
            }
            val (status, _) = post(path, host, body, gzip) ?: return@overWays null
            val action = ReportSendPolicy.afterResponse(status)
            if (action == SendAction.TryOtherPath) return@overWays null
            log("client-report: $what $count, ${body.size} Б (${path.sentVia}, ${IngestHosts.domainOf(host)}) → HTTP $status")
            action
        }
    }

    /** A refusal right after the ingest's clock was first learnt is sent once more in its time. */
    private fun sendCorrected(batch: List<AttemptRecord>): SendAction = sendCorrected(batch, ::sendOnce)

    private fun <T> sendCorrected(batch: List<T>, once: (List<T>) -> SendAction?): SendAction {
        val used = clock.applied()
        val action = send(batch, once)
        if (action != SendAction.Drop || clock.applied() == used) return action
        log("client-report: часы устройства расходятся с приёмником на ${clock.applied() / 1000} с — повтор во времени приёмника")
        return send(batch, once)
    }

    private fun <T> send(batch: List<T>, once: (List<T>) -> SendAction?): SendAction {
        val action = once(batch) ?: if (ingest.feedDue(now(), nothingAnswered = true) && refreshFeed()) once(batch) else null
        // The names of the day are learnt after the send, never before it.
        if (ingest.feedDue(now(), nothingAnswered = false)) refreshFeed()
        if (action != null) return action
        log("client-report: пакет ${batch.size} не ушёл: приёмник не ответил ни по одному имени")
        return SendAction.TryOtherPath
    }

    private fun sendOnce(batch: List<AttemptRecord>): SendAction? {
        val installId = installId()
        return overWays { (path, host) ->
            val offset = clock.applied()
            val sent = synchronized(sentOffsets) { HashMap(sentOffsets) }
            val body = ClientReportJson.batch(installId, app, batch, path.sentVia, offset, sent).toByteArray(Charsets.UTF_8)
            val (status, reply) = post(path, host, body) ?: return@overWays null
            val action = ReportSendPolicy.afterResponse(status)
            if (action == SendAction.TryOtherPath) return@overWays null
            log("client-report: пакет ${batch.size}, ${body.size} Б (${path.sentVia}, ${IngestHosts.domainOf(host)}) → HTTP $status")
            if (action == SendAction.Remove) {
                noteSentOffsets(batch, offset, sent)
                noteVerdicts(batch, ClientReportJson.parseReply(reply, batch.size))
            }
            action
        }
    }

    private fun noteSentOffsets(batch: List<AttemptRecord>, offset: Long, sent: Map<String, Long>) {
        synchronized(sentOffsets) {
            batch.filter { it.reportId.isNotEmpty() }.forEach { sentOffsets[it.reportId] = sent[it.reportId] ?: offset }
            while (sentOffsets.size > 256) sentOffsets.remove(sentOffsets.keys.first())
        }
    }

    /** Вердикты vpnbot по report_id; вердикт отказа на экране — сразу. */
    private fun noteVerdicts(batch: List<AttemptRecord>, found: List<ServerVerdict?>) {
        synchronized(verdicts) {
            batch.zip(found).forEach { (record, verdict) ->
                if (verdict != null && record.reportId.isNotEmpty()) verdicts[record.reportId] = verdict
            }
        }
        val pending = failure ?: return
        val verdict = pending.record?.let { record -> synchronized(verdicts) { verdicts[record.reportId] } } ?: return
        log("client-report: вердикт ${verdict.detail} (${verdict.level}, ${verdict.confidence})")
        pending.status = statusOf(pending)
        publish(pending)
    }

    /**
     * The one place every send to the intake goes through (reports, complaints, facts, diagnostics): by the way that answered a moment ago,
     * or by the winner of a new race ([race]). The body itself is never raced, so nothing arrives twice. [step] returns null when the way
     * did not take it; then one more race. Null = nobody answered.
     */
    private fun <T : Any> overWays(step: (IntakeWay) -> T?): T? {
        val network = networkKey()
        repeat(2) { round ->
            val way = (if (round == 0) ways.proven(tunnelUp(), network, now()) else null) ?: race()?.way ?: return null
            step(way)?.let {
                ways.answered(way, network, now())
                return it
            }
            ways.failed(way)
            noteFailed(way)
        }
        return null
    }

    private class LinesReply(val status: Int, val body: String?, val etag: String?, val way: IntakeWay)

    /** The small question all the ways are raced with: the marks of the lines, usually «not changed» in under a kilobyte. The answer is kept. */
    private fun race(): LinesReply? {
        val network = networkKey()
        val starts = ways.starts(tunnelUp(), network, now(), ::hostOrder)
        val etag = marks.etag
        val began = System.nanoTime()
        val reply = WayRace.first(starts.map { it.atMillis }, IntakeWays.RACE_MILLIS, onFailed = { noteFailed(starts[it].way) }) { number, closeLater ->
            getLines(starts[number].way, etag, closeLater)
        }?.second ?: return null
        ways.answered(reply.way, network, now())
        val changed = marks.onReply(reply.status, reply.body, reply.etag, now())
        marksDueAt = now() + LineMarksBook.ASK_AGAIN_MILLIS + random.nextLong(LineMarksBook.ASK_SPREAD_MILLIS)
        log("client-report: метки серверов: HTTP ${reply.status} (${reply.way.path.sentVia}, ${IngestHosts.domainOf(reply.way.host)}, ${(System.nanoTime() - began) / 1_000_000} мс)")
        if (changed) marksRevision.value++
        return reply
    }

    private fun getLines(way: IntakeWay, etag: String?, closeLater: (AutoCloseable) -> Unit): LinesReply? {
        val connection = open(way.path, "https://${way.host}${LineMarksBook.PATH}") ?: return null
        var answered = false
        closeLater(AutoCloseable { if (!answered) connection.disconnect() })
        try {
            if (etag != null) connection.setRequestProperty("If-None-Match", etag)
            val status = connection.responseCode
            // 503 is the service's own «I do not know now»; any other 5xx is a door in front of it.
            if (status >= 500 && status != 503) return null
            val body = if (status == 200) {
                connection.inputStream.use { it.readNBytesCompat(LineMarksBook.MAX_BYTES + 1) }.takeIf { it.size <= LineMarksBook.MAX_BYTES }?.toString(Charsets.UTF_8)
            } else {
                null
            }
            return LinesReply(status, body, connection.getHeaderField("ETag"), way).also { answered = true }
        } finally {
            done(way.path, connection, answered)
        }
    }

    /** A page that is not ours (the feed of names, the public copy): both roads overlap too, [read] says whether it is the right one. */
    private fun <T : Any> overRoads(urls: List<String>, read: (url: String, text: String?) -> T?): T? {
        val roads = if (tunnelUp()) listOf(IntakePath.Direct, IntakePath.Tunnel) else listOf(IntakePath.Direct)
        val tries = urls.flatMapIndexed { i, url -> roads.mapIndexed { road, path -> Triple(i * 2 * IntakeWays.OTHER_PATH_MILLIS + road * IntakeWays.OTHER_PATH_MILLIS, path, url) } }.sortedBy { it.first }
        return WayRace.first(tries.map { it.first }, IntakeWays.RACE_MILLIS) { number, _ ->
            val (_, path, url) = tries[number]
            read(url, get(path, url, IngestHosts.MAX_FEED_BYTES))
        }?.second
    }

    /** A connection on [path]; null = there is no such road now. */
    private fun open(path: IntakePath, url: String): HttpURLConnection? {
        val connection = (if (path == IntakePath.Direct) directConnection else tunnelConnection)(URL(url)) ?: return null
        connection.connectTimeout = IntakeWays.CONNECT_MILLIS
        connection.readTimeout = IntakeWays.READ_MILLIS
        connection.useCaches = false
        // Straight every request has its own connection: the filter counts packets per connection ([IngestHosts.MAX_BODY_BYTES]). Through the VPN
        // the connection stays for the next request: the report goes right after the question that found the way.
        if (path == IntakePath.Direct) connection.setRequestProperty("Connection", "close")
        return connection
    }

    /** The answer is read whole: a straight connection ends, one through the VPN goes back for the next request. */
    private fun done(path: IntakePath, connection: HttpURLConnection, answered: Boolean) {
        if (path == IntakePath.Direct || !answered) connection.disconnect()
    }

    private fun hostOrder(path: IntakePath): List<String> {
        val failed = synchronized(failedHosts) {
            val cutoff = now() - IngestHosts.FAILED_FOR_MILLIS
            failedHosts.entries.removeAll { it.value < cutoff }
            failedHosts.keys.filter { it.path == path }.mapTo(HashSet()) { it.host }
        }
        val names = IngestHosts.order(ingest.hosts(), failed, random)
        // Inside the VPN nobody cuts by name: the fixed one answers there best (measured 2026-12-25: 1 s, the pool names 3 s on the same line).
        return if (path == IntakePath.Tunnel && IngestHosts.FIXED !in failed) listOf(IngestHosts.FIXED) + (names - IngestHosts.FIXED) else names
    }

    private fun noteFailed(way: IntakeWay) {
        synchronized(failedHosts) { failedHosts[way] = now() }
    }

    /** Одно короткое соединение на запрос: без повторного использования, тело фиксированной длины. Код и ответ (вердикты). */
    private fun post(path: IntakePath, host: String, body: ByteArray, gzip: Boolean = false): Pair<Int, String?>? = runCatching {
        val connection = open(path, "https://$host/v1/reports") ?: return null
        var answered = false
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            if (gzip) connection.setRequestProperty("Content-Encoding", "gzip")
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            clock.learn(connection.getHeaderFieldDate("Date", 0), now())
            val reply = if (status == 202 || status == 200) {
                runCatching { connection.inputStream.use { it.readNBytesCompat(MAX_REPLY_BYTES).toString(Charsets.UTF_8) } }.getOrNull()
            } else {
                null
            }
            answered = status == 202 || status == 200
            status to reply
        } finally {
            done(path, connection, answered)
        }
    }.getOrNull()

    /**
     * Имена приёмника из ленты zapret-links (входные страницы script.google.com и gist), напрямую,
     * затем через туннель. true — узнали хотя бы одно имя.
     */
    private fun refreshFeed(): Boolean {
        ingest.noteFeedAttempt(now())
        val learned = overRoads(IngestHosts.FEEDS) { feed, text -> text?.let(IngestHosts::parseFeed)?.takeIf { it.isNotEmpty() }?.let { feed to it } }
        if (learned == null) {
            log("client-report: лента имён приёмника не ответила")
            return false
        }
        ingest.store(learned.second, now())
        log("client-report: имена приёмника из ленты ${URL(learned.first).host}: ${learned.second.size}")
        return true
    }

    private fun get(path: IntakePath, url: String, maxBytes: Int): String? = runCatching {
        val connection = open(path, url) ?: return null
        try {
            if (connection.responseCode != 200) return null
            connection.inputStream.use { stream ->
                val bytes = stream.readNBytesCompat(maxBytes + 1)
                if (bytes.size > maxBytes) null else bytes.toString(Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    /** `GET /v1/network` только напрямую: через туннель приёмник увидел бы сеть VPN-сервера. */
    private fun refreshToken(key: String?) {
        if (key == null) return
        // A report never waits for a silent straight road (up to 15 s a name until 0.7.20): the race finds the way first, and when the
        // straight one is closed the token is asked beside the report, for the next one.
        if (ways.proven(tunnelUp(), key, now()) == null) race()
        if (ways.straightClosed(key, now())) scope.launch { runCatching { fetchToken(key) } } else fetchToken(key)
    }

    private fun fetchToken(key: String) {
        val hosts = hostOrder(IntakePath.Direct).take(IngestHosts.TRIES_PER_PATH)
        val token = WayRace.first(hosts.indices.map { it * IntakeWays.NEXT_NAME_MILLIS }, IntakeWays.TOKEN_MILLIS, onFailed = { noteFailed(IntakeWay(IntakePath.Direct, hosts[it])) }) { number, _ ->
            get(IntakePath.Direct, "https://${hosts[number]}/v1/network?install_id=${installId()}", MAX_ANSWER_BYTES)
        }?.second?.let { text ->
            runCatching { ((Json.parseToJsonElement(text) as JsonObject)["network_token"] as? JsonPrimitive)?.takeIf { it.isString }?.content }.getOrNull()
        }
        if (token != null && ClientReportContract.isNetworkToken(token)) {
            tokens.store(NetworkToken(token, now(), key))
            log("client-report: токен сети получен")
        }
    }

    /** The install's short code («KVN-3F9A-C21B-7E04»), shown in Settings and on every failure notice so a screenshot identifies the install (owner 2026-12-07). */
    val installCode: String get() = io.github.zapretkvn.clientreports.DiagnosticsUpload.shortCode(installId())

    /**
     * One part of a diagnostics upload (zapret-kvn/next docs/design/diagnostics-upload.md) over the same hosts and routes as the reports: direct first, then through the tunnel; a host
     * that does not answer, or answers 5xx, is skipped like for a batch. Status (null: nothing answered), the reply text and the Retry-After seconds of a 429.
     */
    fun sendDiagnosticsPart(gzipBody: ByteArray): Triple<Int?, String, Int?> =
        overWays { (path, host) ->
            val answer = postDiagnostics(path, host, gzipBody)?.takeIf { it.first < 500 } ?: return@overWays null
            log("diagnostics: часть ${gzipBody.size} Б (${path.sentVia}, ${IngestHosts.domainOf(host)}) → HTTP ${answer.first}")
            Triple<Int?, String, Int?>(answer.first, answer.second, answer.third)
        } ?: Triple(null, "", null)

    private fun postDiagnostics(path: IntakePath, host: String, body: ByteArray): Triple<Int, String, Int?>? = runCatching {
        val connection = open(path, "https://$host/v1/diagnostics") ?: return null
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Content-Encoding", "gzip")
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            val reply = runCatching { stream?.use { it.readNBytesCompat(MAX_REPLY_BYTES).toString(Charsets.UTF_8) } }.getOrNull().orEmpty()
            Triple(status, reply, connection.getHeaderField("Retry-After")?.trim()?.toIntOrNull())
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    @Synchronized
    fun installId(): String {
        val file = File(root, "install-id")
        runCatching { file.readText().trim() }.getOrNull()?.takeIf(ClientReportContract::isInstallId)?.let { return it }
        val bytes = ByteArray(16).also(SecureRandom()::nextBytes)
        val id = bytes.joinToString("") { "%02x".format(it) }
        root.mkdirs()
        file.writeText(id)
        return id
    }

    private fun safeVersion(version: String): String {
        val cleaned = version.filter { it.isLetterOrDigit() && it.code < 128 || it in ".+-" }.take(32)
        return cleaned.ifEmpty { "0" }
    }

    companion object {
        const val APP_NAME = "zapret-kvn"
        const val PLATFORM = "android"

        /** App errors per batch: 16 frames each keep a batch far under the ingest's body ceiling. */
        private const val APP_ERRORS_PER_BATCH = 20

        /** A crash told after an update by a version that does not know which one failed; the words of a Go panic have it already (GoPanic). */
        private const val BEFORE_UPDATE = "before the update"

        /** No answer about the lines: asked again by the next event of the screen after this. */
        private const val MARKS_RETRY_MILLIS = 60_000L

        /** Several network events come together (Wi-Fi, then the VPN over it): one look is enough. */
        private const val WAKE_EVERY_MILLIS = 5_000L
        private const val MAX_ANSWER_BYTES = 4096

        /** 50 вердиктов с текстами. */
        private const val MAX_REPLY_BYTES = 64 * 1024

        /**
         * Проверка пути редкая (владелец 19.11.2026: «check as rarely as possible and only if it's really necessary»):
         * раз в сутки на сервер (имя и адрес), раз в 10 минут на установку — перебор серверов проверяет не больше
         * одного. vpnbot складывает отчёты всех установок, поэтому редкая проверка теряет мало.
         */
        const val PATH_CHECK_PER_SERVER_MILLIS = 24L * 60 * 60 * 1000
        /** An attempt on another line this soon after a failure names it (`prev_report_id`, reports v4): the next line is the control line of the failed one. Same as Windows `ClientReporter.PrevLinkMs`. */
        const val LINE_RESULTS_KEPT = 6
        const val SIDE_WORKS = "работает"

        /** Where the cause is, in one word for the list: the person's own network, the app, the key, the service's verdict, or the server. Same words as Windows. */
        fun sideOf(code: String): String = when (code) {
            io.github.zapretkvn.clientreports.FailureNotice.NO_INTERNET -> "у вас"
            io.github.zapretkvn.clientreports.FailureNotice.CORE_FAILED -> "приложение"
            io.github.zapretkvn.clientreports.FailureNotice.KEY_REFUSED -> "ключ"
            io.github.zapretkvn.clientreports.FailureNotice.VERDICT -> "разбор сервиса"
            else -> "сервер"
        }

        const val PREV_LINK_MILLIS = io.github.zapretkvn.clientreports.PrevLink.WINDOW_MILLIS
        const val PATH_CHECK_PER_INSTALL_MILLIS = 10L * 60 * 1000

        /** Поток меряется внутри туннеля (на проводе ничего нового), но не на каждом подключении. */
        const val FLOW_CHECK_PER_SERVER_MILLIS = 6L * 60 * 60 * 1000

        /** Строка экрана, пока ответа vpnbot нет (своих правил и текстов вердиктов у приложения нет). */
        const val WAITING_TEXT = "Разбор сбоя появится, когда отчёт дойдёт до сервиса."
    }
}

/** Состояние отчёта о последнем отказе для экрана; [NotOurs] — отправлять нечего (нет адреса сервера). */
enum class SendStatus { Available, Sending, Sent, Queued, NotOurs }

/** One line's last result: its name, when, the side in one word ([ClientReporter.sideOf]) and the cause in plain words. */
data class LineResult(val name: String, val atMillis: Long, val side: String, val text: String)

data class FailureReport(
    val generation: Long,
    /** Идёт проверка пути. */
    val checking: Boolean,
    /** Текст вердикта vpnbot для этого отчёта (как есть) или [ClientReporter.WAITING_TEXT]; null — показывать нечего. */
    val diagnosisText: String?,
    /** Код этого вердикта vpnbot. */
    val detail: String?,
    val status: SendStatus,
    /** The line's name (its tag in the profile). */
    val line: String = "",
    /** The server had answered in this connection and then went silent; false = a failed start. */
    val running: Boolean = false,
    /** What the person is told ([io.github.zapretkvn.clientreports.FailureNotice]): the local causes at once, otherwise the neutral line until vpnbot's verdict replaces it. */
    val notice: io.github.zapretkvn.clientreports.Notice? = null,
)

private class PendingFailure(
    val generation: Long,
    /** Тег сервера в профиле (его имя): имя чужого сервера в отчёте. */
    val tag: String,
    val ref: ServerRef?,
    val facts: AttemptFacts,
    val elapsedMs: Long,
    val attemptedAt: Long,
    val target: ProbeTarget?,
    val outboundType: String? = null,
    /** Туннель той же попытки ещё обслуживает этот сервер (для проб «нет данных»). */
    val stillServing: (() -> Boolean)? = null,
    /** Предпроверка TCP запуска (уже сделанная, не новая проба). */
    val preflight: ReportCheck? = null,
    /** Факты входа через WARP на конец подключения. */
    val warp: WarpHopFacts? = null,
    /** Reports v4: the fingerprint of the line's key (only for a server of the service). */
    val keyFp: String = "",
    /** The server answered in this connection and then went silent ([io.github.zapretkvn.clientreports.LineFacts.RUNNING]). */
    val running: Boolean = false,
) {
    /** Made once, so the failure is named by the next line (`prev_report_id`) before its record is written. */
    val reportId: String = ClientReportContract.newReportId()
    @Volatile var prevReportId: String = ""
    @Volatile var checking = false
    @Volatile var checked = false
    val checks: MutableMap<String, ReportCheck> = java.util.concurrent.ConcurrentHashMap()
    @Volatile var probedAddress: String? = null
    @Volatile var record: AttemptRecord? = null
    @Volatile var status: SendStatus = if (ref == null && target == null) SendStatus.NotOurs else SendStatus.Available
}

/** Не больше [limit] байт из потока (InputStream.readNBytes есть только с API 33). */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
