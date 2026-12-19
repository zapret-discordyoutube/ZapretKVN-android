package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.network.DefaultNetworkMonitor
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import io.github.zapretkvn.android.vpn.LatencyUnsupportedReason
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import io.github.zapretkvn.android.vpn.RuntimeSelectorGroup
import io.github.zapretkvn.android.vpn.VpnController
import io.github.zapretkvn.android.vpn.lastSample
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.Libbox
import io.github.zapretkvn.android.vpn.runtime.RelayVerdict
import io.nekohasekai.libbox.RelayDelayProbeHandler
import io.nekohasekai.libbox.RelayDelayProbeResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.suspendCancellableCoroutine

internal class LatencyProbeCoordinator(
    private val generation: Long,
    private val scope: CoroutineScope,
    private val networkMonitor: DefaultNetworkMonitor,
    private val controller: VpnController,
    private val probeLane: ProbeLane = controller.probeLane,
    /** Готовые результаты (успех или отказ) для сохранения между запусками. */
    private val onResults: (relay: Map<String, LatencyProbeState>) -> Unit = {},
) : AutoCloseable {
    private val lock = Any()
    private val nextRequestId = AtomicLong(0)
    private val closed = AtomicBoolean(false)
    private var active: ActiveProbe? = null

    /**
     * Запускает проверку группы — всей или только [only] (страна, результаты поиска);
     * повторный запуск во время проверки ничего не делает.
     */
    fun start(group: RuntimeSelectorGroup, only: Set<String>? = null) {
        if (synchronized(lock) { active } != null) return
        if (closed.get() || group.items.isEmpty()) return
        val underlying = networkMonitor.current
        val networkIdentity = underlying.identity
        if (underlying.network == null || networkIdentity == null) {
            controller.publishMessage(generation, "Основная сеть Android недоступна.")
            return
        }
        // Повторное нажатие не меряет заново то, что проверено меньше 10 минут назад: оно продолжает с непроверенных.
        val plan = MassCheckPolicy.plan(group.items, only, networkIdentity, System.currentTimeMillis())
        if (plan.skipped > 0 && plan.tags.isEmpty()) {
            controller.publishMessage(generation, "Проверять нечего: серверы проверены меньше 10 минут назад.")
            return
        }
        val subset = if (plan.skipped > 0) plan.tags.toSet() else only
        val requestId = nextRequestId.incrementAndGet()
        if (!controller.beginLatencyProbe(
                generation = generation,
                requestId = requestId,
                groupTag = group.tag,
                networkIdentity = networkIdentity,
                only = subset,
            )
        ) {
            return
        }
        val probe = ActiveProbe(
            requestId = requestId,
            group = group,
            networkIdentity = networkIdentity,
            only = subset,
            skippedRecent = plan.skipped,
        )
        val job = scope.launch(start = CoroutineStart.LAZY) { run(probe) }
        probe.job = job
        val accepted = synchronized(lock) {
            if (closed.get() || active != null) false else {
                active = probe
                true
            }
        }
        if (accepted) {
            job.start()
        } else {
            job.cancel()
            controller.cancelLatencyProbe(generation, requestId, group.tag, networkIdentity)
        }
    }

    /**
     * Проверка одного сервера до переключения на него (PreSelectionGate): Relay HTTPS через этот сервер, трафик не
     * переключается. Результат сохраняется как у обычной проверки. Незавершённая проверка — [RelayVerdict.Unknown].
     */
    internal suspend fun checkOne(groupTag: String, outboundTag: String, timeoutMillis: Long): RelayVerdict {
        if (closed.get()) return RelayVerdict.Unknown
        val client = Libbox.newStandaloneCommandClient()
        var verdict = RelayVerdict.Unknown
        try {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) {
                callRelay(client, groupTag, outboundTag) { result ->
                    if (result.outboundTag != outboundTag) return@callRelay
                    when (result.outcome) {
                        Libbox.RelayDelayOutcomeSuccess -> {
                            verdict = RelayVerdict.Alive
                            onResults(mapOf(outboundTag to result.toState(networkMonitor.current.identity.orEmpty(), null)))
                        }
                        // A dead Hysteria server does not end in a context deadline: QUIC reports an idle timeout, which
                        // the core classifies as FAILED (field run of 0.6.9). Both mean the server does not carry traffic.
                        Libbox.RelayDelayOutcomeTimeout, Libbox.RelayDelayOutcomeFailed -> {
                            verdict = RelayVerdict.NoResponse
                            onResults(
                                mapOf(
                                    outboundTag to LatencyProbeState.Failed(
                                        LatencyFailure.NoResponse,
                                        null,
                                        result.testedAtUnixMillis.takeIf { it > 0L } ?: System.currentTimeMillis(),
                                    ),
                                ),
                            )
                        }
                        else -> Unit
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            // The core could not run the test: no verdict.
        } finally {
            runCatching { client.disconnect() }
        }
        return verdict
    }

    /** Останавливает идущую проверку; уже полученные задержки остаются на месте. */
    fun stop() {
        val previous = synchronized(lock) { active } ?: return
        cancel(previous, stale = false)
        controller.publishMessage(generation, "Проверка задержек остановлена.")
    }

    fun onNetworkChanged() {
        synchronized(lock) { active }?.let { cancel(it, stale = true) }
        controller.markLatencyStale(generation)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) { active }?.let { cancel(it, stale = false) }
    }

    private suspend fun run(probe: ActiveProbe) {
        var laneLease: ProbeLane.Lease? = null
        try {
            // Общая полоса проб: проверка сервисов уступает, пока идёт массовая проверка серверов,
            // а сама проверка серверов уступает подключению (health-check), у которого приоритет.
            laneLease = probeLane.acquire(ProbeLane.Owner.Latency) {
                cancel(probe, stale = false)
                controller.publishMessage(generation, "Проверка задержек прервана: идёт подключение.")
            }
            val summary = runRelay(probe)
            ensureSameNetwork(probe)
            controller.completeLatencyProbe(
                generation,
                probe.requestId,
                probe.group.tag,
                probe.networkIdentity,
            )
            controller.publishMessage(generation, completionMessage(summary))
        } catch (changed: ProbeNetworkChangedException) {
            probe.staleOnCancel = true
            controller.markLatencyStale(generation)
            controller.publishMessage(generation, "Сеть изменилась — результаты помечены устаревшими.")
        } catch (cancelled: CancellationException) {
            if (probe.staleOnCancel) controller.markLatencyStale(generation)
            else controller.cancelLatencyProbe(
                generation,
                probe.requestId,
                probe.group.tag,
                probe.networkIdentity,
            )
            throw cancelled
        } finally {
            laneLease?.release()
            synchronized(lock) {
                if (active === probe) active = null
            }
        }
    }

    private suspend fun runRelay(probe: ActiveProbe): ProbeSummary {
        val probed = probe.group.items.filter { probe.only == null || it.tag in probe.only }
        val testable = probed.filterNot(RuntimeOutboundItem::isNestedGroup)
        val testableTags = testable.mapTo(mutableSetOf(), RuntimeOutboundItem::tag)
        val previousByTag = testable.associate { it.tag to it.relay.lastSample() }
        // Ядро зовёт обработчик из своих потоков.
        val seen = ConcurrentHashMap.newKeySet<String>()
        var success = 0
        var failed = 0
        var unsupported = probed.size - testable.size
        val results = Channel<Map<String, LatencyProbeState>>(Channel.UNLIMITED)
        val watch = SilentStreakWatch()

        coroutineScope {
            val publisher = launch {
                results.collectBatched(PUBLISH_WINDOW_MILLIS) { batch ->
                    for (state in batch.values) {
                        when (state) {
                            is LatencyProbeState.Success -> success++
                            is LatencyProbeState.Unsupported -> unsupported++
                            is LatencyProbeState.Stale, LatencyProbeState.NotTested -> Unit
                            else -> failed++
                        }
                    }
                    controller.publishLatencyBatch(
                        generation = generation,
                        requestId = probe.requestId,
                        groupTag = probe.group.tag,
                        networkIdentity = probe.networkIdentity,
                        relay = batch,
                    )
                    onResults(batch)
                }
            }
            // Several one-server requests at once ([ParallelProbePlan]): random order, staggered starts, never two checks to
            // one host at a time. Each request has its own client, so stopping cancels them all with this scope.
            val random = Random.Default
            val queue = ParallelProbePlan.order(testable, random).toMutableList()
            val busyHosts = mutableSetOf<String>()
            val slots = Semaphore(ParallelProbePlan.IN_FLIGHT)
            val freed = Channel<Unit>(Channel.CONFLATED)
            val silenced = AtomicBoolean(false)
            val checks = launch {
                var first = true
                while (queue.isNotEmpty() && !silenced.get()) {
                    slots.acquire()
                    val index = synchronized(busyHosts) { ParallelProbePlan.nextStartable(queue, busyHosts) }
                    if (index < 0) {
                        // Every waiting server shares a host with a running check: wait until one ends.
                        slots.release()
                        freed.receive()
                        continue
                    }
                    if (!first) delay(ParallelProbePlan.stagger(random))
                    first = false
                    if (silenced.get()) {
                        slots.release()
                        break
                    }
                    val item = queue.removeAt(index)
                    val host = ParallelProbePlan.hostOf(item.endpoint)
                    synchronized(busyHosts) { host?.let(busyHosts::add) }
                    launch {
                        val client = Libbox.newStandaloneCommandClient()
                        try {
                            callRelay(client, probe.group.tag, item.tag) { result ->
                                if (result.outboundTag != item.tag || !seen.add(result.outboundTag)) return@callRelay
                                val state = result.toState(probe.networkIdentity, previousByTag[result.outboundTag])
                                results.trySend(mapOf(result.outboundTag to state))
                                // Серия молчащих серверов: новые проверки не начинаются (остальные остаются как были,
                                // повтор продолжит с них); уже идущие доходят до конца.
                                val stop = watch.onResult(
                                    answeredNow = state is LatencyProbeState.Success,
                                    remaining = testable.size - seen.size,
                                )
                                if (stop) silenced.set(true)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            // The core did not finish this server: it stays «not checked» below.
                        } finally {
                            runCatching { client.disconnect() }
                            synchronized(busyHosts) { host?.let(busyHosts::remove) }
                            slots.release()
                            freed.trySend(Unit)
                        }
                    }
                }
            }
            checks.join()
            // Children of [checks] are joined with it; the scope is still active unless the probe was cancelled.
            currentCoroutineContext().ensureActive()
            // Ядро не вернуло результат (оборвался поток, отмена): сервер не проверен,
            // а не «не отвечает» — пачка ложных «мёртвых» после одного сбоя потока.
            // The state from before the round (the probe holds the group as it was): an old failure stays a failure with its
            // age instead of turning into «not checked» when the round is cut short.
            val missing = testable.filter { seen.add(it.tag) }.associate { item ->
                item.tag to when (val before = item.relay) {
                    is LatencyProbeState.Failed -> before
                    else -> before.lastSample()?.let(LatencyProbeState::Stale) ?: LatencyProbeState.NotTested
                }
            }
            if (missing.isNotEmpty()) results.trySend(missing)
            results.close()
            publisher.join()
        }
        return ProbeSummary(
            label = "Relay",
            success = success,
            failed = failed,
            unsupported = unsupported,
            skippedRecent = probe.skippedRecent,
            silentStop = watch.isTripped,
            answeredBeforeSilence = watch.answered,
        )
    }

    private suspend fun callRelay(
        client: CommandClient,
        groupTag: String,
        only: String?,
        onResult: (RelayDelayProbeResult) -> Unit,
    ) = suspendCancellableCoroutine { continuation ->
        val worker = scope.launch(Dispatchers.IO) {
            try {
                val handler = RelayDelayProbeHandler(onResult)
                if (only == null) {
                    client.probeOutboundRelayDelays(groupTag, handler)
                } else {
                    client.probeOutboundRelayDelaysOf(groupTag, only, handler)
                }
                if (continuation.isActive) continuation.resume(Unit)
            } catch (error: Throwable) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
        continuation.invokeOnCancellation {
            runCatching { client.disconnect() }
            worker.cancel()
        }
    }

    private fun ensureSameNetwork(probe: ActiveProbe) {
        if (networkMonitor.current.identity != probe.networkIdentity) {
            throw ProbeNetworkChangedException()
        }
    }

    private fun cancel(probe: ActiveProbe, stale: Boolean) {
        probe.staleOnCancel = stale
        probe.job?.cancel(CancellationException("Latency probe cancelled"))
        synchronized(lock) {
            if (active === probe) active = null
        }
        if (stale) controller.markLatencyStale(generation)
        else controller.cancelLatencyProbe(
            generation,
            probe.requestId,
            probe.group.tag,
            probe.networkIdentity,
        )
    }

    private fun completionMessage(summary: ProbeSummary): String {
        val base = "${summary.label}: успешно ${summary.success}, ошибок ${summary.failed}, " +
            "не поддерживается ${summary.unsupported}"
        val skipped = if (summary.skippedRecent > 0) {
            ", пропущено ${summary.skippedRecent} (проверены меньше 10 минут назад)"
        } else {
            ""
        }
        if (!summary.silentStop) return base + skipped
        val lead = if (summary.answeredBeforeSilence > 0) {
            "Проверка остановлена: ${MassCheckPolicy.SILENT_STREAK_STOPS} серверов подряд не ответили " +
                "(до этого ответили ${summary.answeredBeforeSilence})."
        } else {
            "Проверка остановлена: первые ${MassCheckPolicy.SILENT_STREAK_STOPS} серверов подряд не ответили."
        }
        return "$lead Похоже, сервер или провайдер ограничил запросы с вашего адреса, либо пропала сеть. " +
            "Подождите несколько минут: повторная проверка продолжит с непроверенных. $base$skipped"
    }

    private class ActiveProbe(
        val requestId: Long,
        val group: RuntimeSelectorGroup,
        val networkIdentity: String,
        val only: Set<String>?,
        val skippedRecent: Int = 0,
    ) {
        @Volatile var job: Job? = null
        @Volatile var staleOnCancel: Boolean = false
    }

    private data class ProbeSummary(
        val label: String,
        val success: Int,
        val failed: Int,
        val unsupported: Int,
        val skippedRecent: Int = 0,
        val silentStop: Boolean = false,
        val answeredBeforeSilence: Int = 0,
    )

    private class ProbeNetworkChangedException : Exception()

    private companion object {
        const val PUBLISH_WINDOW_MILLIS = 200L
    }
}

private fun RuntimeOutboundItem.isNestedGroup(): Boolean =
    type.equals("selector", ignoreCase = true) || type.equals("urltest", ignoreCase = true)

private fun RelayDelayProbeResult.toState(
    networkIdentity: String,
    previous: LatencySample?,
): LatencyProbeState = when (outcome) {
    Libbox.RelayDelayOutcomeSuccess -> LatencyProbeState.Success(
        LatencySample(
            millis = delayMillis.coerceAtLeast(0),
            measuredAtEpochMillis = testedAtUnixMillis.takeIf { it > 0L }
                ?: System.currentTimeMillis(),
            networkIdentity = networkIdentity,
        ),
    )
    Libbox.RelayDelayOutcomeTimeout -> LatencyProbeState.Failed(LatencyFailure.NoResponse, previous, testedAt())
    Libbox.RelayDelayOutcomeUnsupported ->
        LatencyProbeState.Unsupported(LatencyUnsupportedReason.NestedGroup)
    else -> LatencyProbeState.Failed(LatencyFailure.Failed, previous, testedAt())
}

private fun RelayDelayProbeResult.testedAt(): Long =
    testedAtUnixMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
