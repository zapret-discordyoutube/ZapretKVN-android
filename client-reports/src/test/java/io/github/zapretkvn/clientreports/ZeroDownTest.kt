package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `zero_down` record and networks in the intake's shape (schema 1, m0ioo 2026-12-17), the same as Windows `ZeroDownTests`. */
class ZeroDownTest {
    @Test
    fun `only the network leaves the device`() {
        assertEquals("203.0.113.0/24", ZeroDownTracker.netOf("203.0.113.77"))
        assertEquals("2001:db8:1::/48", ZeroDownTracker.netOf("2001:db8:1:2::5"))
        assertEquals("", ZeroDownTracker.netOf("fra.download.datapacket.com"))
        assertEquals("", ZeroDownTracker.netOf(""))
    }

    @Test
    fun `the record has exactly the contract's keys`() {
        val record = ZeroDownRecord(
            reportId = "0123456789abcdef0123456789abcdef", line = ServerRef("srv_0123456789ab", "vless"), keyFp = "0123456789ab",
            observedAtMillis = 1_797_500_000_000, windowSeconds = 60, aliveDests = 2, dests = listOf(ZeroDownFact("34.230.128.0/24", 443, 3, 18)),
            appVersion = "0.6.111",
        )
        assertTrue(record.valid)
        val json = record.json("i_0123456789abcdef0123456789abcdef", "zapret-kvn", "android", "direct", 0)
        assertEquals(
            listOf("alive_dests", "app", "dests", "install_id", "key_fp", "kind", "observed_at", "product", "report_id", "schema", "sent_via", "server_id", "window_s"),
            json.keys.sorted(),
        )
        assertEquals("""{"net":"34.230.128.0/24","port":443,"flows":3,"silent_s":18}""", json["dests"].toString().removeSurrounding("[", "]"))
    }
}
