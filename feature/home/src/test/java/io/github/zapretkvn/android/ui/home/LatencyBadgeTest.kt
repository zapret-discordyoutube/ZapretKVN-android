package io.github.zapretkvn.android.ui.home

import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import io.github.zapretkvn.core.designsystem.Tone
import org.junit.Assert.assertEquals
import org.junit.Test

/** The badge of the server card: a failure never disappears and never stays red forever (report 2026-12-02). */
class LatencyBadgeTest {
    private val now = 1_000_000_000L
    private val answered = LatencySample(104, now - 20 * 60_000L, networkIdentity = null)

    @Test
    fun `a fresh failure is red and still names the last good number`() {
        val badge = latencyBadge(LatencyProbeState.Failed(LatencyFailure.NoResponse, answered, now - 60_000L), now)!!
        assertEquals("не отвечает · было 104 мс", badge.text)
        assertEquals(Tone.Bad, badge.tone)
    }

    @Test
    fun `an old failure is neutral and carries its age and the last good number`() {
        val badge = latencyBadge(LatencyProbeState.Failed(LatencyFailure.NoResponse, answered, now - 12 * 60_000L), now)!!
        assertEquals("не отвечал 12 мин назад · было 104 мс", badge.text)
        assertEquals(Tone.Neutral, badge.tone)
    }

    @Test
    fun `an old failure without an earlier number still has a badge`() {
        val badge = latencyBadge(LatencyProbeState.Failed(LatencyFailure.Failed, null, now - 3 * 3_600_000L), now)!!
        assertEquals("не отвечал 3 ч назад", badge.text)
    }
}
