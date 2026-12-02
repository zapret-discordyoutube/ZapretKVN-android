package io.github.zapretkvn.android.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class LatencyVerdictTest {
    private val now = 1_000_000_000L
    private val previous = LatencySample(84, now - 3_600_000, networkIdentity = null)

    @Test
    fun `fresh failure after connect stays a verdict`() {
        val failed = LatencyProbeState.Failed(LatencyFailure.NoResponse, previous, now - 60_000)
        assertEquals(failed, failed.currentVerdict(now, notBeforeEpochMillis = now - 120_000))
    }

    @Test
    fun `failure older than the current connection is superseded`() {
        val failed = LatencyProbeState.Failed(LatencyFailure.NoResponse, previous, now - 60_000)
        assertEquals(LatencyProbeState.Stale(previous), failed.currentVerdict(now, notBeforeEpochMillis = now - 30_000))
    }

    @Test
    fun `an old failure after the connection stays a failure with its age and never turns into not tested`() {
        // Field report 2026-12-02: a failure without an earlier number vanished into «Не проверено» after five minutes.
        val failed = LatencyProbeState.Failed(LatencyFailure.Failed, null, now - LATENCY_FRESHNESS_MILLIS - 1)
        assertEquals(failed, failed.currentVerdict(now))
        assertEquals(failed, failed.currentVerdict(now, notBeforeEpochMillis = now - 2 * LATENCY_FRESHNESS_MILLIS))
        assertEquals(false, failed.isFresh(now))
    }

    @Test
    fun `a failure younger than the freshness window is spoken in the present tense`() {
        val failed = LatencyProbeState.Failed(LatencyFailure.NoResponse, previous, now - LATENCY_FRESHNESS_MILLIS + 1)
        assertEquals(true, failed.isFresh(now))
        assertEquals(true, LatencyProbeState.Failed(LatencyFailure.NoResponse).isFresh(now))
    }

    @Test
    fun `failure without time and without a number has nothing to show`() {
        assertEquals(LatencyProbeState.NotTested, LatencyProbeState.Failed(LatencyFailure.Failed).currentVerdict(now))
    }

    @Test
    fun `failure without time is not trusted as a verdict`() {
        val failed = LatencyProbeState.Failed(LatencyFailure.Failed, previous)
        assertEquals(LatencyProbeState.Stale(previous), failed.currentVerdict(now))
    }

    @Test
    fun `success is unchanged`() {
        val ok = LatencyProbeState.Success(previous)
        assertEquals(ok, ok.currentVerdict(now, now))
    }
}
