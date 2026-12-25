package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The numbers of the flows are what the core (patch 0053) measured on real Google servers on 2026-12-25. */
class VideoNodesTest {
    private val start = 1_798_192_000_000L
    private val window = 30 * 60_000L

    private fun flow(
        id: String, node: String = "rr1---sn-5hne6nsy.googlevideo.com", handshake: Long = 609, requests: Int = 0, answers: Int = 0,
        waits: List<Long> = emptyList(), bytes: Long = 0, active: Long = 0, unanswered: Long = 0, life: Long = 20_000, closed: Boolean = false,
        line: String = "main", up: Long = 1_664,
    ) = VideoNodeFlow(id, line, node, life, closed, up, handshake, requests, answers, waits, bytes, active, unanswered)

    @Test
    fun `a download in two portions a spare connection and a dead node give one honest window`() {
        val tracker = VideoNodeTracker()
        val dead = "r1---sn-gvnuxaxjvh-n8ve.googlevideo.com"
        assertTrue(tracker.observe(listOf(flow("a", handshake = 916, requests = 1, answers = 1, waits = listOf(500), bytes = 5_990_000, active = 16_540)), emptyList(), start).isEmpty())
        tracker.observe(
            listOf(
                flow("a", handshake = 916, requests = 2, answers = 2, waits = listOf(500, 326), bytes = 12_067_724, active = 20_615),
                flow("spare", handshake = 1_238),
                flow("dead", node = dead, handshake = -1, life = 3_100, up = 1_587),
            ),
            emptyList(), start + 4_000,
        )
        // the same totals again: nothing grows
        tracker.observe(listOf(flow("a", handshake = 916, requests = 2, answers = 2, waits = listOf(500, 326), bytes = 12_067_724, active = 20_615, closed = true), flow("dead", node = dead, handshake = -1, life = 9_000, up = 1_587, closed = true)), listOf("dead"), start + 8_000)
        val got = tracker.observe(listOf(flow("spare", handshake = 1_238)), emptyList(), start + window).single()
        assertEquals("main", got.line)
        assertEquals(1_800, got.windowSeconds)
        assertEquals(
            listOf(
                VideoNodeFact("sn-5hne6nsy", flows = 2, requests = 2, unanswered = 0, bytes = 12_067_724, activeMillis = 20_615, waitP50 = 500, waitMax = 500, handshakeP50 = 1_238),
                VideoNodeFact("sn-gvnuxaxjvh-n8ve", flows = 1, requests = 1, unanswered = 1, bytes = 0, activeMillis = 0, resets = 1),
            ),
            got.nodes,
        )
        assertTrue("the next window starts empty", tracker.observe(emptyList(), emptyList(), start + 2 * window).isEmpty())
    }

    @Test
    fun `a request without an answer is counted once and every line has its own window`() {
        val tracker = VideoNodeTracker()
        for (step in 0..4) {
            tracker.observe(
                listOf(flow("hung", requests = 3, answers = 2, waits = listOf(80, 90), unanswered = step * 2_000L), flow("slot", line = "youtube-slot", requests = 1, answers = 1, waits = listOf(70))),
                emptyList(), start + step * 2_000,
            )
        }
        val got = tracker.take(start + 120_000).associateBy { it.line }
        assertEquals(1, got.getValue("main").nodes.single().unanswered)
        assertEquals(3, got.getValue("main").nodes.single().requests)
        assertEquals(0, got.getValue("youtube-slot").nodes.single().unanswered)
    }

    @Test
    fun `only cache nodes are named and a short or idle window is not told`() {
        assertEquals("sn-5hne6nsr", VideoNodeTracker.nodeOf("rr4.sn-5hne6nsr.googlevideo.com."))
        assertEquals("sn-oj5hn5-5u", VideoNodeTracker.nodeOf("RR4---SN-oj5hn5-5u.googlevideo.com"))
        assertNull(VideoNodeTracker.nodeOf("redirector.googlevideo.com"))
        assertNull(VideoNodeTracker.nodeOf("sn-secret.example.com"))
        val tracker = VideoNodeTracker()
        tracker.observe(listOf(flow("spare")), emptyList(), start)
        assertTrue("no request, no record", tracker.take(start + 600_000).isEmpty())
        tracker.observe(listOf(flow("a", requests = 1)), emptyList(), start)
        assertTrue("too short", tracker.take(start + 59_000).isEmpty())
    }

    @Test
    fun `the record has the agreed fields and nothing about sites or people`() {
        val record = VideoNodesRecord(
            reportId = "0123456789abcdef0123456789abcdef", line = ServerRef("rusina", "vless", ""), keyFp = "", observedAtMillis = start, windowSeconds = 1_800,
            nodes = listOf(VideoNodeFact("sn-5hne6nsy", 2, 2, 0, 12_067_724, 20_615, 500, 500, 1_238)), appVersion = "0.7.18",
        )
        assertTrue(record.valid)
        assertFalse(record.copy(nodes = emptyList()).valid)
        val json = record.json("fedcba9876543210fedcba9876543210", "ZapretKVN", "android", "direct", 0)
        assertEquals("video_nodes", json.getValue("kind").jsonPrimitive.content)
        val node = json.getValue("nodes").jsonArray.single().jsonObject
        assertEquals(setOf("node", "flows", "requests", "unanswered", "bytes", "active_ms", "resets", "wait_ms_p50", "wait_ms_max", "handshake_ms_p50"), node.keys)
        assertEquals(20_615L, node.getValue("active_ms").jsonPrimitive.long)
        assertEquals(setOf("kind", "schema", "install_id", "report_id", "app", "sent_via", "server_id", "product", "observed_at", "window_s", "nodes"), json.keys)
    }
}
