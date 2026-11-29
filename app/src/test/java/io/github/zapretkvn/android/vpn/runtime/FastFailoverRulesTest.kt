package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.engines.failover.FailoverTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner decision 2026-11-29: a failed line is out for 1, then 5, then 10 minutes and never for good; the replacement
 * prefers another entry (no retry storm against the entry that is silent). Names follow the real scheme of the rows
 * (`<id>.<entry>.<zone>`, entries rufristal, rurugogo, timama, timentry); the zone is a placeholder.
 */
class FastFailoverRulesTest {
    private var now = 1_000_000L
    private val supervisor = PathSupervisor { now }
    private val zone = "zone.example"

    private fun plan(current: String, vararg lines: Pair<String, String>) = FailoverPlan(
        "proxy", current, "naive",
        lines.map { (id, host) -> FailoverTarget(id, valid = true, entry = EntryKey.of(host)) },
    )

    @Test
    fun `the entry is the second label of a row host, an address is its own entry`() {
        assertEquals("rufristal", EntryKey.of("x964.rufristal.$zone"))
        assertEquals("timentry", EntryKey.of("x482.timentry.$zone."))
        assertEquals("203.0.113.7", EntryKey.of("203.0.113.7"))
        assertEquals("[2001:db8::1]", EntryKey.of("[2001:db8::1]"))
        assertEquals("server.example", EntryKey.of("server.example"))
        assertNull(EntryKey.of(""))
        assertNull(EntryKey.of(null))
    }

    @Test
    fun `a replacement from another entry comes first even when a line of the failed entry is listed earlier`() {
        val p = plan(
            "a",
            "a" to "x964.rufristal.$zone",
            "b" to "y111.rufristal.$zone", // the same entry as the active line, listed first
            "c" to "q573.rurugogo.$zone",
        )
        assertEquals(listOf("c", "b"), PathSupervisor.rank(p, emptyMap()).map { it.id })
    }

    @Test
    fun `the same entry is still offered when it is all that is left`() {
        val p = plan("a", "a" to "x964.rufristal.$zone", "b" to "y111.rufristal.$zone")
        assertEquals(listOf("b"), PathSupervisor.rank(p, emptyMap()).map { it.id })
    }

    @Test
    fun `the pause before a failed line is tried again grows 1, 5, 10 minutes and ends`() {
        assertEquals(60_000L, PathSupervisor.backoffMillis(1))
        assertEquals(5 * 60_000L, PathSupervisor.backoffMillis(2))
        assertEquals(10 * 60_000L, PathSupervisor.backoffMillis(3))
        assertEquals(10 * 60_000L, PathSupervisor.backoffMillis(9))

        val p = plan("a", "a" to "x964.rufristal.$zone", "b" to "q573.rurugogo.$zone")
        for (strike in 1..3) {
            val decision = supervisor.onConfirmedFailure(p, emptyMap()) as PathDecision.Switch
            supervisor.onSwitchResult(decision.episode, committed = true)
            val pause = PathSupervisor.backoffMillis(strike)
            now += pause - 1
            assertTrue("strike $strike: still out before the pause ends", "a" in supervisor.deadServerIds())
            now += 2
            assertFalse("strike $strike: back after the pause, never banned", "a" in supervisor.deadServerIds())
        }
    }
}
