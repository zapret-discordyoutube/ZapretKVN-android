package io.github.zapretkvn.clientreports

import java.security.MessageDigest

/**
 * Reports v4 (owner order 2026-12-03, fields agreed with the vpnbot reports chat): which key the line used
 * ([keyFp]), over which address family ([ipFamily]), the failed attempt this one followed ([prevReportId]: the next
 * line after a failure is its control line, instead of a control probe) and the core's own error class ([coreErr]).
 * Raw facts only: vpnbot alone decides the failing stage and the side (owner 2026-11-19: the apps are open source).
 * Every field is optional; an empty one is not sent. Same as Windows `LineFacts`.
 */
data class LineFacts(
    val keyFp: String = "",
    val ipFamily: String = "",
    val prevReportId: String = "",
    val coreErr: String = "",
    /** What the person was shown for this attempt ([FailureNotice] codes; second owner order 2026-12-03, same vpnbot release). */
    val notice: String = "",
    /** The stage that notice names (the contract's step words); only with a notice other than `none`. */
    val noticeStage: String = "",
    /**
     * Client-reports schema 6 (agreed with the intake 2026-12-23): [RUNNING] = the server answered in this connection and then went
     * silent, [START] = every other attempt. Before it a line that died under a working connection looked exactly like a failed start.
     */
    val phase: String = "",
    /** Client-reports schema 7: what stood around the attempt ([AttemptBlock]). */
    val attempt: AttemptBlock = AttemptBlock.EMPTY,
) {
    val isEmpty: Boolean get() = keyFp.isEmpty() && ipFamily.isEmpty() && prevReportId.isEmpty() && coreErr.isEmpty() && notice.isEmpty() && noticeStage.isEmpty() && phase.isEmpty() && attempt.isEmpty
    val isValid: Boolean
        get() = (keyFp.isEmpty() || FP.matches(keyFp)) && (ipFamily.isEmpty() || ipFamily in ReportChecks.IP_FAMILIES) &&
            (prevReportId.isEmpty() || ClientReportContract.isReportId(prevReportId)) &&
            (coreErr.isEmpty() || coreErr in ReportChecks.CORE_ERRS) &&
            (notice.isEmpty() || notice in FailureNotice.CODES) &&
            (noticeStage.isEmpty() || (noticeStage in ClientReportContract.STEPS && notice.isNotEmpty() && notice != FailureNotice.NONE)) &&
            (phase.isEmpty() || (ReportChecks.phaseLive && (phase == START || phase == RUNNING))) &&
            (attempt.isEmpty || (ReportChecks.attemptLive && attempt.isValid))

    companion object {
        const val START = "start"
        const val RUNNING = "running"
        private val FP = Regex("[0-9a-f]{12}")
    }
}

object KeyFingerprint {
    const val PREFIX = "zapret-key-fp-v1:"

    /**
     * The first 12 hex of SHA-256([PREFIX] + credential): the VLESS/VMess uuid, the Trojan/Shadowsocks/Hysteria2
     * password, the NaiveProxy "user:pass". vpnbot computes the same from its own key store; the key never leaves the
     * device. Empty for an empty credential.
     */
    fun of(credential: String): String {
        if (credential.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest((PREFIX + credential).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 12)
    }
}

object IpFamilyOf {
    /** "v6" / "v4" for the literal address the start connected to; empty when it is not known. */
    fun address(address: String?): String = when {
        address.isNullOrEmpty() || !ClientReportContract.isIpLiteral(address) -> ""
        ':' in address -> "v6"
        else -> "v4"
    }
}

/**
 * `prev_report_id` (reports v4, agreed with vpnbot 2026-12-03 instead of a control probe): an attempt on ANOTHER line
 * less than [windowMillis] after a failure names that failure; the next line is the control line of the failed one.
 * A failure becomes the one the next attempt follows. Same rule as Windows `ClientReporter.PrevFor`.
 */
class PrevLink(private val windowMillis: Long = WINDOW_MILLIS) {
    private var last: Triple<String, String, Long>? = null

    @Synchronized
    fun follow(line: String, attemptedAt: Long, failedId: String? = null): String {
        val prev = last?.takeIf { (_, failedLine, at) -> failedLine != line && attemptedAt - at in 0..windowMillis }?.first.orEmpty()
        if (failedId != null) last = Triple(failedId, line, attemptedAt)
        return prev
    }

    companion object {
        const val WINDOW_MILLIS = 120_000L
    }
}
