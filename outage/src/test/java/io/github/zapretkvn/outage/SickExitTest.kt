package io.github.zapretkvn.outage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SickExitTest {
    private val start = 1_798_572_000_000L
    private fun flow(id: Int, site: String, at: Long, down: Long, closed: Long = 0) = SilentLine.Flow("$id", "$site:443", start + at, if (closed == 0L) 0 else start + closed, 700, down)

    /** The shape of 2026-12-29: video, Google and Cloudflare silent, one site always answers, an old download goes on. */
    private val attack = listOf(
        flow(1, "rr3---sn-gvnuxaxjvh.googlevideo.com", 1_000, 0), flow(2, "rr5---sn-gvnuxaxjvh.googlevideo.com", 1_200, 0), flow(3, "i.ytimg.com", 1_500, 0),
        flow(4, "www.google.com", 2_000, 0), flow(5, "1.1.1.1", 2_200, 0), flow(6, "9.9.9.9", 2_300, 4_000), flow(7, "9.9.9.9", 5_000, 4_000),
    )

    @Test
    fun `an exit that loses most new connections is an alarm although something is answered`() {
        val rule = SickExit()
        assertNull(rule.observe(attack, start + 5_500))
        val alarm = rule.observe(attack, start + 8_000)
        assertEquals(listOf("1", "2", "3", "4", "5"), alarm?.waiting)
        assertEquals(4, alarm?.destinations)
        assertNull("once in ten minutes", rule.observe(attack, start + 12_000))
        assertNull(SilentLine().run { observe(attack, start + 5_500); observe(attack, start + 8_000) })
    }

    @Test
    fun `one site with many names, a few losses and a dark screen are none`() {
        val oneSite = (1..8).map { flow(it, "rr$it---sn-x.googlevideo.com", 1_000L + it, 0) }
        assertNull(SickExit().run { observe(oneSite, start + 5_000); observe(oneSite, start + 9_000) })
        val mostlyFine = attack + (10..20).map { flow(it, "site$it.example", 3_000, 9_000) }
        assertNull(SickExit().run { observe(mostlyFine, start + 5_000); observe(mostlyFine, start + 9_000) })
        val rule = SickExit()
        rule.observe(attack, start + 3_000)
        assertNull("what was opened before a long gap is forgotten", rule.observe(emptyList(), start + 40_000))
        assertNotNull(rule.observe(attack.map { it.copy(createdAt = it.createdAt + 40_000) }, start + 48_000))
    }

    @Test
    fun `the site of an address`() {
        assertEquals("ytimg.com", SickExit.siteOf("i.ytimg.com:443"))
        assertEquals("142.250.1", SickExit.siteOf("142.250.1.5:443"))
        assertEquals("example.org", SickExit.siteOf("Example.org"))
    }
}
