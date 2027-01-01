package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.config.BootstrapConfig
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.diagnostics.DiagnosticStageStatus
import io.github.zapretkvn.android.network.probes.HealthCheckResult
import io.github.zapretkvn.android.network.probes.VpnHealthStage
import io.github.zapretkvn.android.network.probes.VpnHealthStageOutcome
import io.github.zapretkvn.android.diagnostics.RuntimeErrors
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.diagnostics.ServerAddressRedactor
import io.github.zapretkvn.android.network.VpnNetworkLostException
import io.github.zapretkvn.android.network.probes.VpnHealthPipeline
import io.github.zapretkvn.android.network.probes.VpnHealthTimeoutException
import io.github.zapretkvn.android.network.probes.VpnServerSilentException
import io.github.zapretkvn.android.clientreports.HealthCheckFact
import io.github.zapretkvn.android.clientreports.ProbeTargets
import io.github.zapretkvn.clientreports.AttemptBlock
import io.github.zapretkvn.clientreports.AttemptFacts
import io.github.zapretkvn.clientreports.ClientReportContract
import io.github.zapretkvn.clientreports.EntrySteps
import io.github.zapretkvn.clientreports.ReportChecks
import io.github.zapretkvn.clientreports.StartFacts
import io.github.zapretkvn.networkbootstrap.CodedFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Единственный вызов DNS/HTTPS-проверки работающей сессии: запуск и переключение
 * сервера проверяют одинаково. [reportStages] пишет этапы в диагностику
 * подключения; переключение в работающей сессии их не пишет, чтобы не
 * перезаписывать картину последнего запуска.
 */
internal class SessionHealthVerifier(private val container: AppContainer) {
    suspend fun verify(
        session: CoreSession,
        config: ParsedConfig,
        dnsServer: String,
        reportStages: Boolean,
        /** Who began this attempt ([AttemptBlock.trigger]). */
        trigger: String,
        /** Set by a start: nothing of this core carries yet, so its silent connections may be opened anew ([StartRelief]). Null for a check in a running session. */
        start: StartFacts? = null,
    ): HealthCheckResult {
        val around = AttemptBlock(
            trigger = trigger,
            limitMs = VpnHealthPipeline.HEALTH_TIMEOUT_MILLIS,
            networkAgeMs = session.networkMonitor.networkAgeMillis?.coerceIn(0, AttemptBlock.MAX_NETWORK_AGE_MS),
            screenOn = container.screenOn,
            tunOpen = session.startedOverOpenTun.takeIf { reportStages && io.github.zapretkvn.clientreports.ReportChecks.tunOpenLive },
        )
        val startedAt = System.currentTimeMillis()
        val startedElapsed = android.os.SystemClock.elapsedRealtime()
        val data = FirstData(startedElapsed)
        val line = runCatching { selected(session, config)?.first }.getOrNull().orEmpty()
        val target = runCatching { ProbeTargets.of(config, line) }.getOrNull()
        val entry = target?.let { if (':' in it.host) "[${it.host}]:${it.port}" else "${it.host}:${it.port}" }.orEmpty()
        session.watchEntry(line, entry)
        val before = session.proxyDownlink() ?: 0L
        val relief = start?.let { StartRelief(startedElapsed) }
        fun reportAttempt(session: CoreSession, config: ParsedConfig, startedAt: Long, startedElapsed: Long, facts: AttemptFacts) {
            val answered = session.entryAnswerMillis(line, entry)?.coerceAtMost(ClientReportContract.MAX_ELAPSED_MS)
            RuntimeLog.app(5, "первый байт от входа: ${answered?.let { "$it мс" } ?: "не пришёл"}")
            val hello = target?.helloKind.orEmpty()
            val steps = if (hello.isEmpty()) EntrySteps.NONE else session.entrySteps(line, entry, hello)
            if (!steps.isEmpty) RuntimeLog.app(5, "шаги до входа: ${steps.say()}")
            this.reportAttempt(session, config, startedAt, startedElapsed, facts.copy(attempt = around.copy(start = startFacts(start, relief, facts.succeeded), steps = steps.takeIf { ReportChecks.entryStepsLive } ?: EntrySteps.NONE, entryAnswerMs = answered, firstDataMs = data.millis)))
        }
        val result = try {
            coroutineScope {
                val reopening = relief?.let {
                    launch {
                        it.run(carries = { (session.proxyDownlink() ?: 0L) > before }) { quiet ->
                            val closed = session.freshStart(line, entry, quiet)
                            RuntimeLog.app(4, "запуск молчит ${waitedSince(startedElapsed)} мс: соединения открыты заново, закрыто $closed")
                        }
                    }
                }
                try {
                    withListedServer(session, config, reportStages) { runPipeline(session, config, dnsServer, reportStages, data) }.also { data.seen() }
                } finally {
                    reopening?.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            // Бюджет запуска кончился на проверке: сервер не дал рабочего трафика за отведённое время.
            // Это отказ, а не отмена; отмена — переключение или остановка. Отказ и линия, которую обогнала запасная (StartRace).
            val facts = if (cancelled is StartupBudgetExhausted || cancelled is OvertakenBySpare) {
                failureFacts(session, config, cancelled, startedElapsed).let {
                    it.copy(trafficFailed = true, health = it.health ?: HealthCheckFact.of(cancelled, waitedSince(startedElapsed)))
                }
            } else {
                AttemptFacts(cancelled = true)
            }
            reportAttempt(session, config, startedAt, startedElapsed, facts)
            throw cancelled
        } catch (error: Throwable) {
            reportAttempt(session, config, startedAt, startedElapsed, failureFacts(session, config, error, startedElapsed))
            throw error
        } finally {
            session.freshStart(line, entry, 0)
        }
        reportAttempt(session, config, startedAt, startedElapsed, AttemptFacts(succeeded = true))
        return result
    }

    /**
     * A server that carries only the networks its config names has to answer a handshake too ([ListedServerCheck]): the sites of [check] go past
     * it. The byte that makes the core ask goes out at once, beside the usual check, so a server that answers costs no time.
     */
    private suspend fun withListedServer(session: CoreSession, config: ParsedConfig, reportStages: Boolean, check: suspend () -> HealthCheckResult): HealthCheckResult {
        val target = runCatching { ListedServerCheck.target(config, selected(session, config)) }.getOrNull() ?: return check()
        val started = android.os.SystemClock.elapsedRealtime()
        return coroutineScope {
            val touch = launch { touch(target) }
            try {
                val result = check()
                awaitHandshake(session, target, started, reportStages)
                result
            } finally {
                touch.cancel()
            }
        }
    }

    /** The core repeats an unanswered handshake by itself every 5 s, so one packet is enough. */
    private suspend fun touch(target: ListedServerCheck.Target) {
        try {
            container.vpnHealthPipeline.touch(target.address)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            RuntimeLog.app(5, "проверка сервера WireGuard: пакет не ушёл: ${error.javaClass.simpleName}")   // the usual check says what is wrong with the VPN network
        }
    }

    private suspend fun awaitHandshake(session: CoreSession, target: ListedServerCheck.Target, started: Long, reportStages: Boolean) {
        val controller = container.vpnController
        val answers = session.wireGuardAnswers
        val stage = VpnHealthStage.WireGuardAnswer
        if (reportStages) controller.startConnectionDiagnosticStage(session.generation, stage.diagnosticKey, stage.diagnosticLabel)
        if (answers.asked(target.tag) == 0 && !answers.answered(target.tag)) touch(target)   // the first one came before the core was ready
        val verdict = ListedServerCheck.await(answers, target.tag, ListedServerCheck.WAIT_MILLIS - (android.os.SystemClock.elapsedRealtime() - started))
        val asked = answers.asked(target.tag)
        RuntimeLog.app(4, "проверка сервера WireGuard со списком адресов: ${verdict.name.lowercase()}, запросов $asked, ${android.os.SystemClock.elapsedRealtime() - started} мс")
        val silent = verdict == ListedServerCheck.Verdict.Silent
        if (reportStages) {
            controller.finishConnectionDiagnosticStage(
                session.generation, stage.diagnosticKey, if (silent) DiagnosticStageStatus.Failed else DiagnosticStageStatus.Success, "${verdict.name.lowercase()} asked=$asked",
            )
        }
        if (silent) throw VpnServerSilentException(asked)
    }

    private suspend fun runPipeline(
        session: CoreSession,
        config: ParsedConfig,
        dnsServer: String,
        reportStages: Boolean,
        data: FirstData,
    ): HealthCheckResult {
        val controller = container.vpnController
        val token = session.generation
        // A naive line whose server already took the stream keeps the whole start window (StartRescue).
        val rescueByAcceptance = io.github.zapretkvn.android.network.probes.StartRescue.appliesTo(selected(session, config)?.second)
        if (rescueByAcceptance && reportStages) {
            // How the naive server's answer stood when the check ended: the evidence for StartRescue in every naive attempt, whichever way it went.
            return try { verifyOnPipeline(session, config, dnsServer, reportStages, controller, token, data) } finally {
                controller.startConnectionDiagnosticStage(token, NAIVE_ANSWER_END_STAGE, "Ответ сервера naive к концу проверки")
                controller.finishConnectionDiagnosticStage(token, NAIVE_ANSWER_END_STAGE, DiagnosticStageStatus.Success, "answered=${session.naiveServerAnswered(selected(session, config)?.first.orEmpty())}")
            }
        }
        return verifyOnPipeline(session, config, dnsServer, reportStages, controller, token, data)
    }

    private suspend fun verifyOnPipeline(
        session: CoreSession,
        config: ParsedConfig,
        dnsServer: String,
        reportStages: Boolean,
        controller: io.github.zapretkvn.android.vpn.VpnController,
        token: Long,
        data: FirstData,
    ): HealthCheckResult {
        val rescueByAcceptance = io.github.zapretkvn.android.network.probes.StartRescue.appliesTo(selected(session, config)?.second)
        // The warmth of THIS line: until 0.7.40 any byte of the session counted, so a line taken after another one had worked got a single
        // DNS question instead of its 14.5 s, and was dropped cold (field: 46-67 % of the changes failed, 27 % of the repeats).
        val before = session.proxyDownlink() ?: 0L
        return container.vpnHealthPipeline.verify(
            mode = session.runtimeDnsMode,
            internalDnsServer = dnsServer,
            proxyIpFamily = BootstrapConfig.selectedProxyIpFamily(config),
            strictPrivateDns = session.networkPolicyKey.strictPrivateDns,
            transportWarm = { session.proxyDownlink().let { now -> (now == null || now > before).also { if (now != null && it) data.seen() } } },
            serverAccepted = if (rescueByAcceptance) acceptedSignal(session, selected(session, config)?.first.orEmpty(), token, reportStages) else ({ false }),
            onNetworkLease = { identity -> controller.recordConnectionVpnNetwork(token, identity.toString()) },
            onNetworkLost = { controller.recordConnectionVpnNetwork(token, lost = true) },
            onStageStarted = { stage ->
                if (reportStages) {
                    controller.startConnectionDiagnosticStage(token, stage.diagnosticKey, stage.diagnosticLabel)
                }
            },
            onStageFinished = { stage, outcome, detail ->
                if (reportStages) {
                    controller.finishConnectionDiagnosticStage(
                        generation = token,
                        key = stage.diagnosticKey,
                        status = when (outcome) {
                            VpnHealthStageOutcome.Success -> DiagnosticStageStatus.Success
                            VpnHealthStageOutcome.Recovered -> DiagnosticStageStatus.Recovered
                            VpnHealthStageOutcome.Failed -> DiagnosticStageStatus.Failed
                        },
                        detail = detail,
                    )
                }
            },
        )
    }

    /**
     * The StartRescue signal of a naive line, and the evidence that it acted: the first time a decision finds the server has taken a
     * stream, the attempt gets a `server_accepted` stage with the moment it was seen (diagnostics and the reports read the stages).
     */
    private fun acceptedSignal(session: CoreSession, tag: String, token: Long, reportStages: Boolean): () -> Boolean {
        val startedElapsed = android.os.SystemClock.elapsedRealtime()
        val noted = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            val yes = session.naiveServerAnswered(tag)
            // The first time a decision asks, the answer goes into the attempt either way: «answered» explains a rescue, «silent» a fast failover.
            if (reportStages && noted.compareAndSet(false, true)) {
                val controller = container.vpnController
                controller.startConnectionDiagnosticStage(token, SERVER_ACCEPTED_STAGE, "Ответ сервера naive")
                controller.finishConnectionDiagnosticStage(
                    generation = token,
                    key = SERVER_ACCEPTED_STAGE,
                    status = if (yes) DiagnosticStageStatus.Success else DiagnosticStageStatus.Failed,
                    detail = "asked_at=${android.os.SystemClock.elapsedRealtime() - startedElapsed}ms " + if (yes) "answered rescue=start_window" else "silent fast_failover",
                )
            }
            yes
        }
    }

    /** Выбранный в проверке сервер: тег и тип outbound; null — профиль не говорит, какой сервер пробовался. */
    private fun selected(session: CoreSession, config: ParsedConfig): Pair<String, String>? =
        runCatching {
            FailoverPlanner.reportedServer(config, session.runtimeSelections(), session.primaryGroupTag)
        }.getOrNull()

    /** Отчёт о попытке для status.zapret.moe ([io.github.zapretkvn.android.clientreports.ClientReporter]). */
    private fun reportAttempt(
        session: CoreSession,
        config: ParsedConfig,
        startedAt: Long,
        startedElapsed: Long,
        facts: AttemptFacts,
    ) {
        runCatching {
            val (tag, type) = selected(session, config) ?: return
            val udp = type.lowercase() in ProbeTargets.UDP_TYPES
            val known = facts.copy(udpTransport = udp)
            container.clientReporter.onAttempt(
                tag = tag,
                outboundType = type,
                facts = known,
                elapsedMs = android.os.SystemClock.elapsedRealtime() - startedElapsed,
                attemptedAtMillis = startedAt,
                generation = session.generation,
                target = ProbeTargets.of(config, tag),
                keyFp = io.github.zapretkvn.android.clientreports.KeyCredential.fingerprint(config, tag),
                // Пробы «нет данных» идут через туннель: только пока он тот же и обслуживает этот же сервер.
                stillServing = {
                    session.generation == container.vpnController.currentGeneration() && selected(session, config)?.first == tag
                },
            )
        }
    }

    /** Факты отказа: свидетельство ядра именно об этом сервере, потеря сети, провал трафика. */
    private fun failureFacts(session: CoreSession, config: ParsedConfig, error: Throwable, startedElapsed: Long): AttemptFacts {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val tag = selected(session, config)?.first
        val targets = listOfNotNull(tag, tag?.let(ServerAddressRedactor::redact))
        val evidence = RuntimeErrors.bestEvidence(container.vpnController.runtimeErrors.forGeneration(session.generation))
            ?.takeIf { it.targetId.isNotBlank() && it.targetId in targets }
        // Asked and not answered is not the same as «answered, but no data came»: until 2026-12-27 a report of a dead AmneziaWG line could not tell them apart.
        val handshakeSilent = selected(session, config)?.takeIf { it.second == "wireguard" }?.first
            ?.let { session.wireGuardAnswers.asked(it) >= ListedServerCheck.MIN_ASKED && !session.wireGuardAnswers.answered(it) } == true
        val trafficFailed = chain.any {
            it is VpnHealthTimeoutException || (it as? CodedFailure)?.failureCode == TRAFFIC_PROBE_CODE
        }
        return AttemptFacts(
            coreCode = evidence?.code,
            networkLost = chain.any { it is VpnNetworkLostException },
            trafficFailed = trafficFailed,
            handshakeSilent = handshakeSilent,
            health = if (trafficFailed) HealthCheckFact.of(error, waitedSince(startedElapsed)) else null,
        )
    }

    /** When something first came back through this line ([AttemptBlock.firstDataMs]): a byte seen by a decision of the check, or its answer. */
    private class FirstData(private val from: Long) {
        @Volatile
        var millis: Long? = null
            private set

        fun seen() {
            if (millis == null) millis = (android.os.SystemClock.elapsedRealtime() - from).coerceAtLeast(0)
        }
    }

    private fun startFacts(start: StartFacts?, relief: StartRelief?, succeeded: Boolean): StartFacts {
        if (start == null || relief == null || !ReportChecks.startFactsLive) return StartFacts.NONE
        return start.copy(fresh = relief.times, freshMs = relief.firstMillis, freshWon = if (relief.times > 0) succeeded else null)
    }

    private fun waitedSince(startedElapsed: Long): Long = android.os.SystemClock.elapsedRealtime() - startedElapsed

    private companion object {
        const val TRAFFIC_PROBE_CODE = "VPN-200"
        const val SERVER_ACCEPTED_STAGE = "server_accepted"
        const val NAIVE_ANSWER_END_STAGE = "naive_answer_end"
    }
}
