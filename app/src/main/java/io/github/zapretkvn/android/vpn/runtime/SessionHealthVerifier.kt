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
import io.github.zapretkvn.clientreports.AttemptFacts
import io.github.zapretkvn.networkbootstrap.CodedFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
        firstAnswerCapMillis: Long = VpnHealthPipeline.NO_FIRST_ANSWER_CAP,
    ): HealthCheckResult {
        val startedAt = System.currentTimeMillis()
        val startedElapsed = android.os.SystemClock.elapsedRealtime()
        val result = try {
            withListedServer(session, config, reportStages) { runPipeline(session, config, dnsServer, reportStages, firstAnswerCapMillis) }
        } catch (cancelled: CancellationException) {
            // Бюджет запуска кончился на проверке: сервер не дал рабочего трафика за отведённое время.
            // Это отказ, а не отмена; отмена — переключение или остановка.
            val facts = if (cancelled is StartupBudgetExhausted) {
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
            val touch = launch {
                while (isActive && !session.wireGuardAnswers.answered(target.tag)) {
                    try {
                        container.vpnHealthPipeline.touch(target.address)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        RuntimeLog.app(5, "проверка сервера WireGuard: пакет не ушёл: ${error.javaClass.simpleName}")   // the usual check says what is wrong with the VPN network
                    }
                    delay(TOUCH_AGAIN_MILLIS)
                }
            }
            try {
                val result = check()
                awaitHandshake(session, target.tag, started, reportStages)
                result
            } finally {
                touch.cancel()
            }
        }
    }

    private suspend fun awaitHandshake(session: CoreSession, tag: String, started: Long, reportStages: Boolean) {
        val controller = container.vpnController
        val stage = VpnHealthStage.WireGuardAnswer
        if (reportStages) controller.startConnectionDiagnosticStage(session.generation, stage.diagnosticKey, stage.diagnosticLabel)
        var verdict = ListedServerCheck.verdict(session.wireGuardAnswers, tag, 0)
        while (verdict == ListedServerCheck.Verdict.Waiting) {
            delay(ANSWER_POLL_MILLIS)
            verdict = ListedServerCheck.verdict(session.wireGuardAnswers, tag, android.os.SystemClock.elapsedRealtime() - started)
        }
        val asked = session.wireGuardAnswers.asked(tag)
        val waited = android.os.SystemClock.elapsedRealtime() - started
        RuntimeLog.app(4, "проверка сервера WireGuard со списком адресов: ${verdict.name.lowercase()}, запросов $asked, $waited мс")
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
        firstAnswerCapMillis: Long,
    ): HealthCheckResult {
        val controller = container.vpnController
        val token = session.generation
        // A naive line whose server already took the stream keeps the whole start window (StartRescue); other lines keep the fast failover cap.
        val rescueByAcceptance = io.github.zapretkvn.android.network.probes.StartRescue.appliesTo(selected(session, config)?.second)
        if (rescueByAcceptance && reportStages) {
            // How the naive server's answer stood when the check ended: the evidence for StartRescue in every naive attempt, whichever way it went.
            return try { verifyOnPipeline(session, config, dnsServer, reportStages, firstAnswerCapMillis, controller, token) } finally {
                controller.startConnectionDiagnosticStage(token, NAIVE_ANSWER_END_STAGE, "Ответ сервера naive к концу проверки")
                controller.finishConnectionDiagnosticStage(token, NAIVE_ANSWER_END_STAGE, DiagnosticStageStatus.Success, "answered=${session.naiveServerAnswered()}")
            }
        }
        return verifyOnPipeline(session, config, dnsServer, reportStages, firstAnswerCapMillis, controller, token)
    }

    private suspend fun verifyOnPipeline(
        session: CoreSession,
        config: ParsedConfig,
        dnsServer: String,
        reportStages: Boolean,
        firstAnswerCapMillis: Long,
        controller: io.github.zapretkvn.android.vpn.VpnController,
        token: Long,
    ): HealthCheckResult {
        val rescueByAcceptance = io.github.zapretkvn.android.network.probes.StartRescue.appliesTo(selected(session, config)?.second)
        return container.vpnHealthPipeline.verify(
            mode = session.runtimeDnsMode,
            internalDnsServer = dnsServer,
            proxyIpFamily = BootstrapConfig.selectedProxyIpFamily(config),
            strictPrivateDns = session.networkPolicyKey.strictPrivateDns,
            transportWarm = session::proxyTrafficSeen,
            serverAccepted = if (rescueByAcceptance) acceptedSignal(session, token, reportStages) else ({ false }),
            firstAnswerCapMillis = firstAnswerCapMillis,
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
    private fun acceptedSignal(session: CoreSession, token: Long, reportStages: Boolean): () -> Boolean {
        val startedElapsed = android.os.SystemClock.elapsedRealtime()
        val noted = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            val yes = session.naiveServerAnswered()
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
            val withPreflight = facts.copy(
                udpTransport = udp,
                tcpPreflightFailed = container.clientReporter.preflightFailed(session.generation, tag),
            )
            container.clientReporter.onAttempt(
                tag = tag,
                outboundType = type,
                facts = withPreflight,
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
        val trafficFailed = chain.any {
            it is VpnHealthTimeoutException || (it as? CodedFailure)?.failureCode == TRAFFIC_PROBE_CODE
        }
        return AttemptFacts(
            coreCode = evidence?.code,
            networkLost = chain.any { it is VpnNetworkLostException },
            trafficFailed = trafficFailed,
            health = if (trafficFailed) HealthCheckFact.of(error, waitedSince(startedElapsed)) else null,
        )
    }

    private fun waitedSince(startedElapsed: Long): Long = android.os.SystemClock.elapsedRealtime() - startedElapsed

    private companion object {
        const val TRAFFIC_PROBE_CODE = "VPN-200"
        const val TOUCH_AGAIN_MILLIS = 4_000L
        const val ANSWER_POLL_MILLIS = 100L
        const val SERVER_ACCEPTED_STAGE = "server_accepted"
        const val NAIVE_ANSWER_END_STAGE = "naive_answer_end"
    }
}
