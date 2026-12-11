package io.github.zapretkvn.android.engines.failover

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The way back to the person's own server (owner 2026-12-11), the same cases as Windows `FailbackPlanTests`. The timeline is
 * the real one of vpnbot's report: the NaiveProxy entries failed at 01:10 UTC on 2026-12-08 and answered again at 03:46; 6 of
 * 15 reporting installs stayed on the replacement. Ids are the rows of that night.
 */
class FailbackPlanTest {
    private val pick = "n228.bebebebe.lines.example"
    private val away = "v22.hipolyak.lines.example"
    private val other = "x964.rufristal.lines.example"
    private val down = Instant.parse("2026-12-08T01:10:00Z").toEpochMilli()
    private val back = Instant.parse("2026-12-08T03:46:00Z").toEpochMilli()
    private val minute = 60_000L

    private fun plan(random: Double = 0.5) = FailbackPlan { random }.also { it.personConnected(pick) }

    @Test
    fun `after the real outage the app is back on the pick two minutes after it answers having knocked only eight times`() {
        val plan = plan()
        assertTrue(plan.leftFailed(pick, away, down))
        val checks = mutableListOf<Long>()
        var t = down
        var returnedAt: Long? = null
        while (t < down + 5 * 60 * minute) {
            t += 30_000L
            if (!plan.due(t)) continue
            checks += t
            if (t >= back) {
                plan.returned(t)
                returnedAt = t
                break
            }
            plan.noAnswer(t)
        }
        assertNotNull(returnedAt)
        assertFalse(plan.pending)
        assertEquals(2L, (returnedAt!! - back) / minute)
        assertEquals(listOf(3L, 8L, 18L, 38L, 68L, 98L, 128L, 158L), checks.map { (it - down) / minute })
    }

    @Test
    fun `every wait is uneven by at most a quarter`() {
        for ((random, factor) in listOf(0.0 to 0.75, 1.0 to 1.25, 0.5 to 1.0)) {
            val plan = plan(random)
            for (n in 0 until FailbackPlan.SCHEDULE_MILLIS.size + 2) {
                val base = FailbackPlan.SCHEDULE_MILLIS[minOf(n, FailbackPlan.SCHEDULE_MILLIS.size - 1)]
                assertEquals((base * factor).toLong(), plan.waitAfter(n))
            }
        }
    }

    @Test
    fun `only a failure leave of the pick arms the way back`() {
        val plan = plan()
        plan.movedBy(away, down)
        assertFalse(plan.pending)
        assertFalse(plan.leftFailed(away, other, down))
        assertFalse(plan.pending)
        assertTrue(plan.leftFailed(pick, away, down))
        plan.leftFailed(away, other, down + minute)
        assertTrue(plan.pending)
        assertEquals(other, plan.awayOn)
        assertEquals(down, plan.since)
        plan.movedBy(pick, down + 2 * minute)
        assertFalse(plan.pending)
    }

    @Test
    fun `starting on the line the app chose keeps the wait and any other choice is a new pick`() {
        val plan = plan()
        plan.leftFailed(pick, away, down)
        assertFalse(plan.personConnected(away))
        assertTrue(plan.pending)
        assertEquals(pick, plan.pickId)
        assertTrue(plan.personConnected(other))
        assertFalse(plan.pending)
        assertEquals(other, plan.pickId)
        val again = plan()
        again.leftFailed(pick, away, down)
        assertFalse(again.personConnected(pick))
        assertFalse(again.pending)
    }

    @Test
    fun `a return that fails again within ten minutes goes on with the schedule`() {
        val plan = plan()
        plan.leftFailed(pick, away, down)
        plan.noAnswer(down + 3 * minute)
        plan.noAnswer(down + 8 * minute)
        val returned = down + 18 * minute
        plan.returned(returned)
        assertTrue(plan.leftFailed(pick, away, returned + minute))
        assertEquals(3, plan.checks)
        assertEquals(down, plan.since)
        assertEquals(returned + minute + FailbackPlan.SCHEDULE_MILLIS[3], plan.nextAt)
        val calm = plan()
        calm.leftFailed(pick, away, down)
        calm.returned(down + 3 * minute)
        calm.leftFailed(pick, away, down + 40 * minute)
        assertEquals(0, calm.checks)
        assertEquals(down + 40 * minute, calm.since)
    }

    @Test
    fun `the wait ends after a day and survives a restart within it`() {
        val plan = plan()
        plan.leftFailed(pick, away, down)
        assertFalse(plan.expired(down + 23 * 60 * minute))
        assertTrue(plan.expired(down + 24 * 60 * minute))
        assertFalse(plan.due(down + 25 * 60 * minute))
        val restarted = FailbackPlan { 0.5 }
        restarted.restore(FailbackState(pick, down, away), down + 120 * minute)
        assertTrue(restarted.pending)
        assertEquals(away, restarted.awayOn)
        assertEquals(down + 120 * minute + FailbackPlan.SCHEDULE_MILLIS[0], restarted.nextAt)
        val late = FailbackPlan()
        late.restore(FailbackState(pick, down, away), down + 25 * 60 * minute)
        assertFalse(late.pending)
        assertEquals(pick, late.pickId)
        assertEquals("", late.awayOn)
        val none = FailbackPlan()
        none.restore(null, down)
        assertFalse(none.leftFailed(pick, away, down))
    }

    @Test
    fun `the kept state round-trips and anything unreadable is nothing kept`() {
        val states = mapOf("profile-1" to FailbackState(pick, down, away), "profile-2" to FailbackState(other, null, ""))
        assertEquals(states, FailbackState.decode(FailbackState.encode(states)))
        assertEquals(emptyMap<String, FailbackState>(), FailbackState.decode("{not json"))
        assertEquals(emptyMap<String, FailbackState>(), FailbackState.decode(null))
    }
}
