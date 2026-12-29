package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpHourTest {
    /** What the core said after a talk with a public STUN server through the server program of the exits (2026-12-29). */
    private val real = """{"active":1,"opened":1,"failed":0,"reconnects":0,"ended":{"client":0,"idle":0,"removed":0},"bytes_up":800,"bytes_down":1280,"packets_up":40,"packets_down":40,"wait":[40,0,0,0],"open":[415],"rtt":[3,2,3,8,4],"rtt_asked":5}"""
    private val quiet = """{"active":0,"opened":0,"failed":0,"reconnects":0,"ended":{"client":1,"idle":0,"removed":0},"bytes_up":0,"bytes_down":0,"packets_up":0,"packets_down":0,"wait":[0,0,0,0],"open":null,"rtt":null,"rtt_asked":0}"""

    @Test
    fun anHourOfALineIsToldAsAgreed() {
        val tracker = UdpHourTracker()
        assertTrue(tracker.observe("line", UdpNumbers.parse(real)!!, 0, 1_000).isEmpty())
        assertTrue(tracker.observe("line", UdpNumbers.parse(real)!!, 90_000, 1_800_000).isEmpty())
        val window = tracker.observe("line", UdpNumbers.parse(quiet)!!, 0, 3_601_000).single()
        val record = UdpHourRecord("a".repeat(32), ServerRef("srv-1", "naive", "hop-2"), "ab12", 1_798_000_000_000, window, "wifi", "0.7.41")
        assertTrue(record.valid)
        val json = record.json("install", "zapret-kvn", "android", "direct", 0)
        assertEquals(
            setOf(
                "kind", "schema", "install_id", "report_id", "app", "sent_via", "server_id", "product", "via", "key_fp", "observed_at", "window_s", "network_type", "opened", "failed", "reconnects",
                "ended", "bytes_up", "bytes_down", "packets_up", "packets_down", "wait_ms", "download_beside_s", "open_ms_p50", "open_ms_p95", "rtt_asked", "rtt_answered", "rtt_ms_p50", "rtt_ms_p95",
            ),
            json.keys,
        )
        fun JsonObject.of(vararg keys: String) = keys.map { getValue(it).toString() }
        assertEquals(listOf("\"udp_hour\"", "1", "3600", "2", "80", "1600", "90"), json.of("kind", "schema", "window_s", "opened", "packets_up", "bytes_up", "download_beside_s"))
        assertEquals(listOf("10", "10", "3", "8", "415"), json.of("rtt_asked", "rtt_answered", "rtt_ms_p50", "rtt_ms_p95", "open_ms_p95"))
        assertEquals(listOf("1", "0", "0"), json.getValue("ended").jsonObject.of("client", "idle", "removed"))
        assertEquals(listOf("80", "0", "0", "0"), json.getValue("wait_ms").jsonObject.of("le20", "le100", "le500", "more"))
    }

    @Test
    fun aLineWithoutSocketsAndAShortSessionAreNotTold() {
        assertNull(UdpNumbers.parse(""))
        assertNull(UdpNumbers.parse(null))
        val tracker = UdpHourTracker()
        tracker.observe("line", UdpNumbers.parse(quiet)!!, 0, 1_000)
        assertTrue(tracker.take(3_700_000).isEmpty())
        tracker.observe("line", UdpNumbers.parse(real)!!, 0, 1_000)
        assertTrue("half a minute says nothing", tracker.take(31_000).isEmpty())
        val window = UdpHourWindow("line", 600, UdpNumbers.parse(real)!!, 0)
        assertFalse(UdpHourRecord("a".repeat(32), ServerRef("s", "naive", ""), "", 0, window, "vpn", "0.7.41").valid)
    }
}
