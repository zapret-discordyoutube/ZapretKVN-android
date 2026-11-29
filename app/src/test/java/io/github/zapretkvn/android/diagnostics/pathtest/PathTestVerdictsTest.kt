package io.github.zapretkvn.android.diagnostics.pathtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PathTestVerdictsTest {
    private val node = PathTarget("ep-aaaaaaaaaaaa", "node.example.test", 443)
    private val control = PathTarget("ep-control0000", "control.example.test", 443, control = true)

    private fun attempt(step: PathStep, outcome: PathOutcome, ms: Long = 10) = PathAttempt(step, outcome, ms)

    private fun result(
        target: PathTarget,
        dns: PathOutcome = PathOutcome.Ok,
        tcp: PathOutcome = PathOutcome.Ok,
        platform: List<PathOutcome> = List(12) { PathOutcome.HandshakeOk },
        real: List<PathOutcome> = List(12) { PathOutcome.TunnelUp },
    ) = PathTargetResult(
        target,
        listOf(attempt(PathStep.Dns, dns), attempt(PathStep.Tcp, tcp)) +
            platform.map { attempt(PathStep.PlatformTls, it) } +
            real.map { attempt(PathStep.RealClient, it) },
    )

    private val healthyControl = result(control)

    @Test
    fun everythingAnsweredIsOk() {
        assertEquals(PathVerdict.Ok, PathTestVerdicts.judge(result(node), healthyControl).verdict)
    }

    /** 2026-11-29: timama/timentry accept TCP and never answer the hello, the control host answers. */
    @Test
    fun silentFrontWithWorkingControlIsSilentAfterTcp() {
        val silent = result(
            node,
            platform = List(12) { PathOutcome.Silent },
            real = List(12) { PathOutcome.Silent },
        )
        val verdict = PathTestVerdicts.judge(silent, healthyControl)
        assertEquals(PathVerdict.SilentAfterTcp, verdict.verdict)
        assertEquals(0, verdict.realAnswered)
        assertEquals(12, verdict.realTotal)
    }

    @Test
    fun failingControlMeansTheNetworkNotTheServer() {
        val silent = result(node, platform = List(12) { PathOutcome.Silent }, real = List(12) { PathOutcome.Silent })
        val brokenControl = result(
            control,
            tcp = PathOutcome.Timeout,
            platform = List(12) { PathOutcome.Silent },
            real = List(12) { PathOutcome.Silent },
        )
        assertEquals(PathVerdict.ControlAlsoFails, PathTestVerdicts.judge(silent, brokenControl).verdict)
    }

    @Test
    fun someAnsweredIsIntermittent() {
        val mixed = result(
            node,
            real = List(12) { if (it < 3) PathOutcome.TunnelUp else PathOutcome.Silent },
            platform = List(12) { PathOutcome.Silent },
        )
        val verdict = PathTestVerdicts.judge(mixed, healthyControl)
        assertEquals(PathVerdict.Intermittent, verdict.verdict)
        assertEquals(3, verdict.realAnswered)
    }

    @Test
    fun platformAnsweredButRealClientNotIsFingerprintDependent() {
        val onlyPlatform = result(node, real = List(12) { PathOutcome.Silent })
        assertEquals(PathVerdict.FingerprintDependent, PathTestVerdicts.judge(onlyPlatform, healthyControl).verdict)
    }

    @Test
    fun realClientAnsweredButPlatformNotIsFingerprintDependent() {
        val onlyReal = result(node, platform = List(12) { PathOutcome.Silent })
        assertEquals(PathVerdict.FingerprintDependent, PathTestVerdicts.judge(onlyReal, healthyControl).verdict)
    }

    @Test
    fun resetsAreNamedSeparatelyFromSilence() {
        val cut = result(
            node,
            platform = List(12) { PathOutcome.Reset },
            real = List(12) { if (it % 4 == 0) PathOutcome.Closed else PathOutcome.Reset },
        )
        assertEquals(PathVerdict.ResetAfterTcp, PathTestVerdicts.judge(cut, healthyControl).verdict)
    }

    @Test
    fun tcpNeverOpeningIsBlockedUnlessTheControlFailsToo() {
        val blocked = PathTargetResult(node, List(3) { attempt(PathStep.Tcp, PathOutcome.Timeout) } + attempt(PathStep.Dns, PathOutcome.Ok))
        assertEquals(PathVerdict.TcpBlocked, PathTestVerdicts.judge(blocked, healthyControl).verdict)
        val noNetwork = PathTargetResult(control, List(3) { attempt(PathStep.Tcp, PathOutcome.Timeout) })
        assertEquals(PathVerdict.ControlAlsoFails, PathTestVerdicts.judge(blocked, noNetwork).verdict)
    }

    @Test
    fun unresolvedNameIsDnsFailed() {
        val none = PathTargetResult(node, listOf(attempt(PathStep.Dns, PathOutcome.DnsFailed)))
        assertEquals(PathVerdict.DnsFailed, PathTestVerdicts.judge(none, healthyControl).verdict)
    }

    @Test
    fun missingRealClientIsNotRunAndNeverAnInventedAnswer() {
        val noClient = result(node, real = List(12) { PathOutcome.NotRun })
        val verdict = PathTestVerdicts.judge(noClient, healthyControl)
        assertEquals(PathVerdict.NotRun, verdict.verdict)
        assertEquals(-1, verdict.realAnswered)
    }

    @Test
    fun withoutAControlNoClaimAboutTheNetworkIsMade() {
        val silent = result(node, platform = List(12) { PathOutcome.Silent }, real = List(12) { PathOutcome.Silent })
        assertEquals(PathVerdict.SilentAfterTcp, PathTestVerdicts.judge(silent, null).verdict)
    }

    @Test
    fun logHidesHostNamesUnlessAskedAndNeverPrintsCredentialsShapes() {
        val env = PathTestEnvironment("Zapret KVN", "0.6.78", 1_000_000L, "Europe/Moscow", "wifi", false, "off", "libnaive.so")
        val results = listOf(
            result(node, real = List(12) { PathOutcome.Silent }, platform = List(12) { PathOutcome.Silent }),
            healthyControl,
        )
        val verdicts = results.map { PathTestVerdicts.judge(it, healthyControl) }

        val masked = PathTestLog.renderText(env, results, verdicts, includeHostNames = false)
        assertFalse(masked.contains("node.example.test"))
        assertTrue(masked.contains("ep-aaaaaaaaaaaa"))
        assertTrue(masked.contains("verdict=silent_after_tcp"))
        assertTrue(masked.contains("real_client=0/12"))
        assertTrue(masked.contains("DUMMY credentials"))

        val named = PathTestLog.renderText(env, results, verdicts, includeHostNames = true)
        assertTrue(named.contains("node.example.test:443"))

        val jsonl = PathTestLog.renderJsonLines(env, results, verdicts, includeHostNames = false)
        assertTrue(jsonl.first().contains("\"type\":\"environment\""))
        assertTrue(jsonl.any { it.contains("\"verdict\":\"silent_after_tcp\"") })
        assertFalse(jsonl.any { it.contains("node.example.test") })
    }
}
