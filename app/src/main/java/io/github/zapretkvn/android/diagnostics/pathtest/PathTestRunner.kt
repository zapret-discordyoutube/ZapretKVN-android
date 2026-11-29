package io.github.zapretkvn.android.diagnostics.pathtest

import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Runs the path test: per host one DNS lookup, then [attempts] rounds; in each round TCP, the platform TLS control and
 * the real client run side by side (a round costs the slowest step, not the sum).
 *
 * Probe rule of the project (stealth requirement): by a button, one server at a time, a random pause between the servers of
 * one pass, cancellable. A pack of simultaneous handshakes to different addresses would show the whole subscription list to
 * the provider's equipment, so hosts run ONE BY ONE here (only the three steps of one round to the same server overlap).
 * Cancellation is the thread interrupt of the caller's coroutine (`runInterruptible`): it ends sleeps, joins and sockets.
 *
 * A host that is clearly healthy (the first [EARLY_STOP_ROUNDS] rounds all answered by the real client and the
 * control) stops early. A host that is not clean always gets all rounds: the 12 attempts are the evidence that tells an
 * overloaded front ("3 of 12") from a fixed rule ("0 of 12").
 *
 * Steps are injected so the whole run is testable without a network; production wires [PathTestSteps] and
 * [NaiveClientProbe], which are the real client code (owner rule: no code of the test's own).
 */
internal class PathTestRunner(
    private val dns: (PathTarget) -> PathAttempt,
    private val tcp: (PathTarget) -> PathAttempt,
    private val platformTls: (PathTarget) -> PathAttempt,
    private val realClient: (PathTarget) -> PathAttempt,
    private val attempts: Int = ATTEMPTS,
    private val spacingMillis: Long = SPACING_MILLIS,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** Pause between two servers of one pass, in milliseconds (random 10-20 s in production, 0 in tests). */
    private val hostPauseMillis: () -> Long = { java.util.concurrent.ThreadLocalRandom.current().nextLong(10_000L, 20_001L) },
) {
    fun interface Progress {
        fun onProgress(finishedHosts: Int, totalHosts: Int)
    }

    class Outcome(val results: List<PathTargetResult>, val verdicts: List<PathHostVerdict>)

    fun run(targets: List<PathTarget>, progress: Progress = Progress { _, _ -> }): Outcome {
        val ordered = targets.sortedByDescending { it.control }
        val results = mutableListOf<PathTargetResult>()
        var probedServers = 0
        ordered.forEachIndexed { index, target ->
            if (!target.control) {
                if (probedServers > 0) sleep(hostPauseMillis())
                probedServers++
            }
            results += runHost(target)
            progress.onProgress(index + 1, ordered.size)
        }
        val control = results.firstOrNull { it.target.control }
        val verdicts = results.map { PathTestVerdicts.judge(it, control.takeIf { c -> c !== it }) }
        return Outcome(results, verdicts)
    }

    private fun runHost(target: PathTarget): PathTargetResult {
        val collected = CopyOnWriteArrayList<PathAttempt>()
        val lookup = dns(target)
        collected += lookup
        if (!lookup.outcome.answered) return PathTargetResult(target, collected.toList())
        val stepPool = Executors.newFixedThreadPool(3) { Thread(it, "path-test-step").apply { isDaemon = true } }
        try {
            var cleanRounds = 0
            for (round in 1..attempts) {
                val tcpF = stepPool.submit(Callable { tcp(target) })
                val tlsF = stepPool.submit(Callable { platformTls(target) })
                val realF = stepPool.submit(Callable { realClient(target) })
                val t = tcpF.get()
                val p = tlsF.get()
                val r = realF.get()
                collected += listOf(t, p, r)
                fun ok(a: PathAttempt) = a.outcome.answered || a.outcome == PathOutcome.NotRun
                val clean = t.outcome.answered && ok(p) && ok(r)
                cleanRounds = if (clean) cleanRounds + 1 else 0
                if (cleanRounds >= EARLY_STOP_ROUNDS && round == cleanRounds) break
                if (round < attempts) sleep(spacingMillis)
            }
        } finally {
            stepPool.shutdownNow()
        }
        return PathTargetResult(target, collected.toList())
    }

    companion object {
        const val ATTEMPTS = 12
        const val SPACING_MILLIS = 1_500L
        const val EARLY_STOP_ROUNDS = 4
    }
}
