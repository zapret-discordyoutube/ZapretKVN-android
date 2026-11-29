package io.github.zapretkvn.android.diagnostics.pathtest

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PathTestRunnerTest {
    private val node = PathTarget("ep-node", "node.example.test", 443)
    private val control = PathTarget("ep-ctrl", "ctrl.example.test", 443, control = true)

    private fun attempt(step: PathStep, outcome: PathOutcome) = PathAttempt(step, outcome, 5)

    private fun runner(
        realFor: (PathTarget, Int) -> PathOutcome,
        dnsOutcome: PathOutcome = PathOutcome.Ok,
        counter: AtomicInteger = AtomicInteger(),
    ): PathTestRunner {
        val rounds = HashMap<String, AtomicInteger>()
        return PathTestRunner(
            dns = { attempt(PathStep.Dns, dnsOutcome) },
            tcp = { attempt(PathStep.Tcp, PathOutcome.Ok) },
            platformTls = { target -> attempt(PathStep.PlatformTls, if (target.control) PathOutcome.HandshakeOk else PathOutcome.Silent) },
            realClient = { target ->
                counter.incrementAndGet()
                val n = synchronized(rounds) { rounds.getOrPut(target.ref) { AtomicInteger() }.incrementAndGet() }
                attempt(PathStep.RealClient, realFor(target, n))
            },
            sleep = {},
            hostPauseMillis = { 0L },
        )
    }

    @Test
    fun aSilentHostGetsAllTwelveRoundsAndTheControlIsHealthy() {
        val outcome = runner(realFor = { t, _ -> if (t.control) PathOutcome.TunnelUp else PathOutcome.Silent })
            .run(listOf(node, control))
        val nodeResult = outcome.results.first { it.target == node }
        assertEquals(12, nodeResult.attempts.count { it.step == PathStep.RealClient })
        val verdict = outcome.verdicts.first { it.target == node }
        assertEquals(PathVerdict.SilentAfterTcp, verdict.verdict)
        assertEquals("0/12", "${verdict.realAnswered}/${verdict.realTotal}")
    }

    @Test
    fun aHealthyHostStopsAfterFourCleanRounds() {
        val counter = AtomicInteger()
        val healthy = PathTestRunner(
            dns = { attempt(PathStep.Dns, PathOutcome.Ok) },
            tcp = { attempt(PathStep.Tcp, PathOutcome.Ok) },
            platformTls = { attempt(PathStep.PlatformTls, PathOutcome.HandshakeOk) },
            realClient = { counter.incrementAndGet(); attempt(PathStep.RealClient, PathOutcome.TunnelUp) },
            sleep = {},
            hostPauseMillis = { 0L },
        ).run(listOf(node))
        assertEquals(4, counter.get())
        assertEquals(PathVerdict.Ok, healthy.verdicts.single().verdict)
    }

    @Test
    fun anOverloadedHostThatAnswersSometimesIsIntermittent() {
        val outcome = runner(realFor = { t, n -> if (t.control || n % 4 == 0) PathOutcome.TunnelUp else PathOutcome.Silent })
            .run(listOf(node, control))
        assertEquals(PathVerdict.Intermittent, outcome.verdicts.first { it.target == node }.verdict)
    }

    @Test
    fun unresolvedNameStopsBeforeAnyRound() {
        val counter = AtomicInteger()
        val outcome = runner(realFor = { _, _ -> PathOutcome.TunnelUp }, dnsOutcome = PathOutcome.DnsFailed, counter = counter)
            .run(listOf(node))
        assertEquals(0, counter.get())
        assertEquals(PathVerdict.DnsFailed, outcome.verdicts.single().verdict)
    }

    @Test
    fun progressReportsEveryHost() {
        val seen = mutableListOf<Int>()
        runner(realFor = { _, _ -> PathOutcome.TunnelUp }).run(listOf(node, control)) { done, total ->
            synchronized(seen) { seen += done }
            assertEquals(2, total)
        }
        assertTrue(seen.sorted() == listOf(1, 2))
    }

    /** Stealth requirement: hosts one by one, a pause between servers (none before the first, none for the control host). */
    @Test
    fun serversAreProbedOneByOneWithAPauseBetweenThem() {
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val order = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        val servers = (0..2).map { PathTarget("s$it", "s$it.example.test", 443, kind = "naive") }
        val outcome = PathTestRunner(
            dns = { attempt(PathStep.Dns, PathOutcome.Ok) },
            tcp = { attempt(PathStep.Tcp, PathOutcome.Ok) },
            platformTls = { attempt(PathStep.PlatformTls, PathOutcome.HandshakeOk) },
            realClient = { target ->
                peak.updateAndGet { maxOf(it, active.incrementAndGet()) }
                synchronized(order) { order += target.ref }
                Thread.sleep(5)
                active.decrementAndGet()
                attempt(PathStep.RealClient, PathOutcome.TunnelUp)
            },
            attempts = 4,
            sleep = { pauses += it },
            hostPauseMillis = { 12_000L },
        ).run(listOf(control) + servers)
        assertEquals("rounds of one server overlap only their own three steps", 1, peak.get())
        assertEquals(listOf("ep-ctrl", "s0", "s1", "s2"), order.filterIndexed { i, r -> i == 0 || r != order[i - 1] })
        // `sleep` also carries the 1.5 s spacing between rounds of one server: only the server pauses are counted here.
        assertEquals("two server pauses: between the three servers only", listOf(12_000L, 12_000L), pauses.filter { it == 12_000L })
        assertEquals(4, outcome.results.size)
    }

    @Test
    fun interruptingTheCallerStopsTheRunInsteadOfFinishingThePass() {
        val servers = (0..2).map { PathTarget("s$it", "s$it.example.test", 443, kind = "naive") }
        val runner = PathTestRunner(
            dns = { attempt(PathStep.Dns, PathOutcome.Ok) },
            tcp = { attempt(PathStep.Tcp, PathOutcome.Ok) },
            platformTls = { attempt(PathStep.PlatformTls, PathOutcome.HandshakeOk) },
            realClient = { attempt(PathStep.RealClient, PathOutcome.TunnelUp) },
            hostPauseMillis = { 60_000L },
        )
        var failure: Throwable? = null
        val worker = Thread { try { runner.run(servers) } catch (e: Throwable) { failure = e } }
        worker.start()
        Thread.sleep(300)
        worker.interrupt()
        worker.join(5_000)
        assertTrue("an interrupt must end the pass, not wait out a 60 s pause", !worker.isAlive)
        assertTrue(failure is InterruptedException || failure?.cause is InterruptedException)
    }
}
