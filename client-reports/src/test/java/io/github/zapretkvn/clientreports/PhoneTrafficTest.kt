package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneTrafficTest {
    /** Every five seconds: what the card carried and how much of it was this app's. */
    private fun phone(vararg steps: LongArray): PhoneTraffic = PhoneTraffic().also { p ->
        val sum = longArrayOf(9_000_000, 80_000_000, 7_000_000, 70_000_000)
        p.note(1_000_000, "wlan0", sum[0], sum[1], sum[2], sum[3])
        steps.forEachIndexed { n, step ->
            step.forEachIndexed { i, bytes -> sum[i] += bytes }
            p.note(1_005_000 + n * 5_000L, "wlan0", sum[0], sum[1], sum[2], sum[3])
        }
    }

    @Test
    fun whoseTroubleABreakWas() {
        val line = longArrayOf(3_000, 0, 2_500, 0)
        val others = longArrayOf(4_000, 60_000, 2_500, 0)
        val dead = longArrayOf(4_000, 0, 2_500, 0)
        val whispers = longArrayOf(4_000, 900, 2_500, 0)
        assertEquals("others got their data", 1, phone(line, others, line).during(1_000_000, 1_015_000))
        assertEquals("nothing at all came", -1, phone(dead, dead).during(1_000_000, 1_010_000))
        assertEquals("nobody else asked", 0, phone(longArrayOf(2_600, 0, 2_500, 0)).during(1_000_000, 1_005_000))
        assertEquals("a little noise proves nothing", 0, phone(whispers).during(1_000_000, 1_005_000))
        assertEquals("no whole step lies inside", 0, phone(others, others).during(1_001_000, 1_009_000))
    }

    @Test
    fun anotherCardOrAGapBeginsAnew() {
        val p = PhoneTraffic()
        p.note(1_000, "wlan0", 10, 10, 0, 0)
        p.note(6_000, "rmnet0", 90_000, 90_000, 0, 0)
        p.note(60_000, "rmnet0", 190_000, 190_000, 0, 0)
        p.note(65_000, "rmnet0", -1, -1, 0, 0)
        p.note(70_000, "rmnet0", 290_000, 290_000, 0, 0)
        assertEquals(0, p.during(0, 100_000))
    }

    @Test
    fun theSumsFollowTheJudgement() {
        val said = LinePauses(600, listOf(1, 1, 1, 0), besideUnknown = 3, longestMillis = 12_000, each = listOf(SeenBreak(1_000, 7_000, false, 0), SeenBreak(50_000, 12_000, false, 0)))
        val judged = said.judgedBy { from, _ -> if (from == 1_000L) 1 else -1 }
        assertEquals(1 to 1, judged.besideUnknown to judged.besideDead)
        assertEquals(listOf(BreakEnd.CameBack, BreakEnd.OwnNetwork), judged.each.map { it.end })
        assertEquals(said, said.judgedBy { _, _ -> 0 })
    }
}
