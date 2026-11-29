package io.github.zapretkvn.android.diagnostics.pathtest

/**
 * Turns the attempts of one host into a plain-language verdict. Pure: no sockets, no clock, so the rules are testable
 * and the same rules apply to any log a user hands over.
 *
 * The control host (a host that answers everywhere) separates "this device's network is broken" from "this server is
 * silent": without it a dead Wi-Fi would be reported as a dead server.
 */
internal object PathTestVerdicts {
    /** Share of answered control attempts below which the network itself is judged to be the problem. */
    private const val CONTROL_MIN_SHARE = 0.5

    fun judge(result: PathTargetResult, control: PathTargetResult?): PathHostVerdict {
        val attempts = result.attempts
        fun of(step: PathStep) = attempts.filter { it.step == step }
        val dns = of(PathStep.Dns)
        val tcp = of(PathStep.Tcp)
        val platform = of(PathStep.PlatformTls).filter { it.outcome != PathOutcome.NotRun }
        val real = of(PathStep.RealClient).filter { it.outcome != PathOutcome.NotRun }
        val realRan = real.isNotEmpty()

        val realAnswered = real.count { it.outcome.answered }
        val platformAnswered = platform.count { it.outcome.answered }

        fun verdict(v: PathVerdict) = PathHostVerdict(
            target = result.target,
            verdict = v,
            realAnswered = if (realRan) realAnswered else -1,
            realTotal = real.size,
            platformAnswered = platformAnswered,
            platformTotal = platform.size,
        )

        if (dns.isNotEmpty() && dns.none { it.outcome.answered }) return verdict(PathVerdict.DnsFailed)

        if (tcp.isNotEmpty() && tcp.none { it.outcome.answered }) {
            return verdict(if (controlFails(control)) PathVerdict.ControlAlsoFails else PathVerdict.TcpBlocked)
        }
        if (!realRan) return verdict(PathVerdict.NotRun)

        if (realAnswered == real.size) {
            // The real client is served; a silent platform stack is a difference worth naming.
            return verdict(if (platform.isNotEmpty() && platformAnswered == 0) PathVerdict.FingerprintDependent else PathVerdict.Ok)
        }
        if (controlFails(control)) return verdict(PathVerdict.ControlAlsoFails)
        if (realAnswered == 0) {
            if (platform.isNotEmpty() && platformAnswered == platform.size) return verdict(PathVerdict.FingerprintDependent)
            val cut = real.count { it.outcome == PathOutcome.Reset || it.outcome == PathOutcome.Closed }
            return verdict(if (cut * 2 > real.size) PathVerdict.ResetAfterTcp else PathVerdict.SilentAfterTcp)
        }
        return verdict(PathVerdict.Intermittent)
    }

    /** True when a control host was measured and mostly did not answer. No control measured: no claim. */
    private fun controlFails(control: PathTargetResult?): Boolean {
        val steps = control?.attempts.orEmpty()
            .filter { it.step == PathStep.Tcp || it.step == PathStep.PlatformTls || it.step == PathStep.RealClient }
            .filter { it.outcome != PathOutcome.NotRun }
        if (steps.isEmpty()) return false
        return steps.count { it.outcome.answered }.toDouble() / steps.size < CONTROL_MIN_SHARE
    }
}
