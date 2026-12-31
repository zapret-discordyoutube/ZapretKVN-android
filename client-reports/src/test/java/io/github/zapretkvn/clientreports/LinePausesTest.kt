package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinePausesTest {
    /** The shape of the core's answer (core patch 0081) with the breaks of the probe of 2026-12-31, 18:35 MSK: 12.5 s, 6.9 s and 2.6 s. */
    private val said = """{"line":{"watched":180,"steps":[1,1,1,0],"udp_only":1,"tcp_only":1,"beside_dead":0,"beside_unknown":3,"broken":0,"longest":12500}}"""
    private val calm = """{"line":{"watched":600,"steps":[0,0,0,0],"udp_only":0,"tcp_only":0,"beside_dead":0,"beside_unknown":0,"broken":0,"longest":0}}"""

    @Test
    fun anHourOfALineIsToldAsAgreed() {
        val tracker = LinePausesTracker()
        assertTrue(tracker.observe(LinePauses.parse(said), 1_000).isEmpty())
        val window = tracker.observe(LinePauses.parse(calm), 3_601_000).single()
        val record = LinePausesRecord("a".repeat(32), ServerRef("srv-1", "vless", "hop-2"), "ab12", 1_798_731_328_000, window, "grpc", "wifi", "0.7.53", "tok")
        assertTrue(record.valid)
        val json = record.json("install", "zapret-kvn", "android", "direct", 0)
        assertEquals(
            setOf(
                "kind", "schema", "install_id", "report_id", "app", "sent_via", "network_token", "server_id", "product", "via", "key_fp", "observed_at", "window_s", "network_type",
                "transport", "watched_s", "pauses", "udp_only", "tcp_only", "beside_dead", "beside_unknown", "broken", "longest_s",
            ),
            json.keys,
        )
        assertEquals(listOf("\"line_pauses\"", "1", "3600", "780", "12", "3"), listOf("kind", "schema", "window_s", "watched_s", "longest_s", "beside_unknown").map { json.getValue(it).toString() })
        assertEquals("""{"s2":1,"s5":1,"s10":1,"s23":0}""", json.getValue("pauses").jsonObject.toString())
    }

    @Test
    fun aWindowWithoutABreakIsToldAndOneWithoutTrafficIsNot() {
        val tracker = LinePausesTracker()
        tracker.observe(LinePauses.parse(calm), 1_000)
        assertEquals(0, tracker.take(700_000).single().pauses.count)
        tracker.observe(LinePauses.parse("{}"), 1_000)
        assertTrue(tracker.take(3_700_000).isEmpty())
        tracker.observe(LinePauses.parse(said), 1_000)
        assertTrue("half a minute says nothing", tracker.take(31_000).isEmpty())
    }

    @Test
    fun aNightWithTheScreenOffStaysInsideTheRecord() {
        val tracker = LinePausesTracker()
        tracker.observe(LinePauses.parse("{}"), 1_000)
        val window = tracker.observe(mapOf("line" to LinePauses(watchedSeconds = 20_000)), 30_000_000).single()
        assertEquals(LinePausesTracker.MAX_WINDOW_SECONDS, window.windowSeconds)
        assertEquals(LinePausesTracker.MAX_WINDOW_SECONDS, window.pauses.watchedSeconds)
    }

    @Test
    fun whatIsNotThatReportIsNothing() {
        for (text in listOf(null, "", "null", "[]", """{"line":{"watched":1}}""", """{"line":{"watched":1,"steps":[1]}}""")) assertTrue(LinePauses.parse(text).isEmpty())
        val window = LinePausesWindow("line", 600, LinePauses.parse(said).getValue("line"))
        assertFalse(LinePausesRecord("a".repeat(32), ServerRef("s", "vless", ""), "", 0, window, "xhttp", "wifi", "0.7.53").valid)
        assertEquals(listOf("grpc", "ws", "tcp", "quic", "tcp"), listOf("grpc", "ws", "xhttp", "udp", "tcp").map(LinePausesRecord::transportOf))
    }
}
