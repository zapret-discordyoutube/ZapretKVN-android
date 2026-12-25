package io.github.zapretkvn.clientreports

import io.github.zapretkvn.clientreports.IntakePath.Direct
import io.github.zapretkvn.clientreports.IntakePath.Tunnel
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Owner 2026-12-25: what does not work straight goes through the VPN, and fast. */
class IntakeWaysTest {
    private val now = 1_798_200_000_000L
    private val minute = 60_000L
    private val names = listOf("a.one", "b.two", "c.one", "d.two", "e.one")
    private fun IntakeWays.roads(up: Boolean, network: String, at: Long) = starts(up, network, at) { names }.map { it.way.path }.distinct()

    @Test
    fun `the straight way begins and the VPN joins after a second`() {
        val starts = IntakeWays().starts(true, "wifi", now) { names }
        assertEquals(IntakeStart(0, IntakeWay(Direct, "a.one")), starts.first())
        assertEquals(1_000L, starts.first { it.way.path == Tunnel }.atMillis)
        assertEquals(8, starts.size)
        assertEquals("no VPN: one road", listOf(Direct), IntakeWays().roads(false, "wifi", now))
    }

    @Test
    fun `the way that answered begins for half an hour of the same network and needs no race for a minute`() {
        val ways = IntakeWays()
        assertNull(ways.proven(true, "wifi", now))
        val good = IntakeWay(Tunnel, "c.one")
        ways.answered(good, "wifi", now)
        assertEquals(good, ways.proven(true, "wifi", now + 59_000))
        assertNull(ways.proven(true, "wifi", now + minute))
        assertNull("the VPN went off", ways.proven(false, "wifi", now + 1))
        assertNull("another network", ways.proven(true, "lte", now + 1))
        assertEquals(listOf(true, false, false), listOf(ways.straightClosed("wifi", now + minute), ways.straightClosed("lte", now + minute), ways.straightClosed("wifi", now + 31 * minute)))
        assertEquals(IntakeStart(0, good), ways.starts(true, "wifi", now + 29 * minute) { names }.first())
        assertEquals(listOf(Direct, Tunnel), ways.roads(true, "lte", now + minute))
        ways.answered(good, "wifi", now + 20 * minute)
        assertEquals("requests do not push the straight road away for ever", listOf(Direct, Tunnel), ways.roads(true, "wifi", now + 30 * minute))
        ways.failed(good)
        assertNull(ways.proven(true, "wifi", now + 20 * minute + 1))
    }

    @Test
    fun `the road is remembered over a restart`() {
        val file = java.io.File.createTempFile("intake", "way")
        try {
            file.delete()
            IntakeWays(file).answered(IntakeWay(Tunnel, "c.one"), "wifi", now)
            val next = IntakeWays(file)
            assertNull("a restart proves nothing about now", next.proven(true, "wifi", now + 1))
            assertEquals(IntakeStart(0, IntakeWay(Tunnel, "c.one")), next.starts(true, "wifi", now + minute) { names }.first())
            assertEquals(listOf(Direct, Tunnel), IntakeWays(file).roads(true, "wifi", now + 30 * minute))
            file.writeText("broken")
            assertEquals(listOf(Direct, Tunnel), IntakeWays(file).roads(true, "wifi", now))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `a silent attempt does not hold the next one back and is closed`() {
        val closed = AtomicBoolean(false)
        val began = System.nanoTime()
        val won = WayRace.first(listOf(0L, 200L), 5_000) { number, closeLater ->
            if (number == 0) {
                val lock = Object()
                closeLater { synchronized(lock) { closed.set(true); lock.notifyAll() } }
                synchronized(lock) { if (!closed.get()) lock.wait(4_000) }
                null
            } else {
                "vpn"
            }
        }
        val took = (System.nanoTime() - began) / 1_000_000
        assertEquals(1 to "vpn", won)
        assertTrue("$took ms", took in 200..1_500)
        repeat(50) { if (!closed.get()) Thread.sleep(20) }
        assertTrue("the loser is closed", closed.get())
    }

    @Test
    fun `refusals are passed at once and nobody is an answer too`() {
        val failed = mutableListOf<Int>()
        val began = System.nanoTime()
        assertEquals(2 to "third", WayRace.first(listOf(0L, 3_000L, 6_000L), 9_000, failed::add) { number, _ -> if (number == 2) "third" else error("reset") })
        assertEquals(listOf(0, 1), failed)
        assertNull(WayRace.first<String>(listOf(0L, 3_000L), 9_000) { _, _ -> null })
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_500)
    }
}
