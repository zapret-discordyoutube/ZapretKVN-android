package io.github.zapretkvn.android.diagnostics.pathtest

import org.junit.Assert.assertEquals
import org.junit.Test

/** Classification of the stock client's output. The first line is REAL captured output from the owner's phone, 2026-11-29. */
class NaiveClientProbeClassifyTest {
    private fun classify(reply: Int?, vararg lines: String) = NaiveClientProbe.classify(reply, lines.toList())

    @Test
    fun realCapturedTimedOutPreambleIsSilent() {
        val real = "WARN[0011] outbound/naive[x]: naive: [1129/140640.839929:WARNING:net/tools/naive/naive_proxy_delegate.cc:193] " +
            "Preamble error: ERR_TIMED_OUT"
        val (outcome, detail) = classify(null, real)
        assertEquals(PathOutcome.Silent, outcome)
        assertEquals("ERR_TIMED_OUT", detail)
    }

    @Test
    fun noReplyAndNoErrorBeforeTheDeadlineIsSilent() {
        assertEquals(PathOutcome.Silent, classify(null).first)
    }

    @Test
    fun resetAndCloseAreNotSilence() {
        assertEquals(PathOutcome.Reset, classify(1, "x ERR_CONNECTION_RESET").first)
        assertEquals(PathOutcome.Closed, classify(1, "x ERR_CONNECTION_CLOSED").first)
        assertEquals(PathOutcome.Closed, classify(1, "x ERR_EMPTY_RESPONSE").first)
    }

    @Test
    fun proxyAuthErrorMeansTheTunnelCameUp() {
        assertEquals(PathOutcome.TunnelUp, classify(1, "x ERR_PROXY_AUTH_REQUESTED").first)
        assertEquals(PathOutcome.TunnelUp, classify(1, "x ERR_TUNNEL_CONNECTION_FAILED").first)
    }

    @Test
    fun certificateTroubleMeansTheServerAnswered() {
        val (outcome, _) = classify(1, "x ERR_CERT_AUTHORITY_INVALID")
        assertEquals(PathOutcome.Alert, outcome)
        assertEquals(true, outcome.answered)
    }

    @Test
    fun readinessNoiseIsNotAVerdict() {
        // Patch 0034: this line is the client's own readiness probe, not evidence about the server.
        assertEquals(PathOutcome.Silent, classify(null, "Connection 0 closed: ERR_SOCKS_CONNECTION_FAILED").first)
    }

    @Test
    fun anAnswerWithoutAnyKnownTokenIsNeverPromotedToSuccess() {
        val (outcome, detail) = classify(1)
        assertEquals(PathOutcome.Closed, outcome)
        assertEquals("socks_reply=1_no_error_token", detail)
        assertEquals(PathOutcome.TunnelUp, classify(0).first)
    }

    @Test
    fun missingBinaryIsNotRunNeverAnAnswer() {
        val attempt = NaiveClientProbe(null).attempt(PathTarget("ep-x", "h.example.test", 443))
        assertEquals(PathOutcome.NotRun, attempt.outcome)
        assertEquals("client_binary_missing", attempt.detail)
    }
}
