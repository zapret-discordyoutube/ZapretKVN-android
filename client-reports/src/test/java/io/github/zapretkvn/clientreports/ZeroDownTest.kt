package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `zero_down` record and networks in the intake's shape (schema 1, m0ioo 2026-12-17), the same as Windows `ZeroDownTests`. */
class ZeroDownTest {
    @Test
    fun `only the network leaves the device`() {
        assertEquals("8.8.8.0/24", ZeroDownTracker.netOf("8.8.8.8"))
        assertEquals("2001:4860:4860::/48", ZeroDownTracker.netOf("2001:4860:4860::8888"))
        // the intake refuses the whole batch for these: never reported
        for (special in listOf("203.0.113.77", "192.0.2.10", "10.1.2.3", "192.168.1.2", "172.20.0.1", "100.68.221.46", "127.0.0.1", "169.254.1.1", "198.18.0.1", "224.0.0.1", "2001:db8:1:2::5", "fd00::1", "fe80::1", "::1"))
            assertEquals(special, "", ZeroDownTracker.netOf(special))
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

    @Test
    fun `seen_flows goes next to flows only when it is known and never below it`() {
        fun record(fact: ZeroDownFact) = ZeroDownRecord(
            reportId = "0123456789abcdef0123456789abcdef", line = ServerRef("srv_0123456789ab", "vless"), keyFp = "0123456789ab",
            observedAtMillis = 1_797_500_000_000, windowSeconds = 60, aliveDests = 2, dests = listOf(fact), appVersion = "0.6.114",
        )
        // m0ioo 18.12: Telegram 149.154.167.0/24, 3 silent flows among many answered ones
        val telegram = record(ZeroDownFact("149.154.167.0/24", 443, 3, 15, seenFlows = 412))
        assertTrue(telegram.valid)
        assertEquals("""{"net":"149.154.167.0/24","port":443,"flows":3,"silent_s":15,"seen_flows":412}""",
            telegram.json("i_0123456789abcdef0123456789abcdef", "zapret-kvn", "android", "direct", 0)["dests"].toString().removeSurrounding("[", "]"))
        assertTrue(!record(ZeroDownFact("149.154.167.0/24", 443, 3, 15, seenFlows = 2)).valid)
        assertTrue(!record(ZeroDownFact("149.154.167.0/24", 443, 3, 15, seenFlows = 100_001)).valid)
    }
}
