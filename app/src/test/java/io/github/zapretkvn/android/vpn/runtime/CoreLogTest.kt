package io.github.zapretkvn.android.vpn.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class CoreLogTest {
    /** Lines of a real core (emulator, 2026-12-29), in the shape `daemon.HostLog` gives them. */
    @Test
    fun `a batch of the core is read line by line`() {
        val lines = CoreLine.parse(
            "5 1798575576038 INFO[0002] [4175972961 1ms] outbound/naive[a]: outbound connection to 142.251.150.120:443\n" +
                "3 1798575581688 WARN[0016] outbound/naive[a]: naive: cannot reach the server: dial tcp: i/o timeout\\nsecond \\\\n line\n" +
                "6 1798575581690 DEBUG[0016] dns: exchanged www.google.com NOERROR 294",
        )
        assertEquals(listOf(5, 3, 6), lines.map { it.level })
        assertEquals(1798575576038L, lines[0].epochMillis)
        assertEquals("INFO[0002] [4175972961 1ms] outbound/naive[a]: outbound connection to 142.251.150.120:443", lines[0].message)
        assertEquals("WARN[0016] outbound/naive[a]: naive: cannot reach the server: dial tcp: i/o timeout\nsecond \\n line", lines[1].message)
    }

    @Test
    fun `nothing and broken lines are no lines`() {
        assertEquals(0, CoreLine.parse("").size)
        assertEquals(listOf("whole"), CoreLine.parse("broken\n5 x text\n5 7 whole\n").map { it.message })
    }
}
