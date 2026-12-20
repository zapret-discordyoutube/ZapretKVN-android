package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The scheduling rules of the parallel mass check. The endpoint strings have the shapes the runtime config really carries
 * (`host:port`, `[v6]:port`); the real proof of the round is the run on the phone (158 NaiveProxy servers, 2026-12-19).
 */
class ParallelProbePlanTest {
    private fun item(tag: String, endpoint: String?) = RuntimeOutboundItem(tag = tag, type = "vless", endpoint = endpoint)

    @Test
    fun host_is_taken_from_every_endpoint_shape() {
        assertEquals("entry.example", ParallelProbePlan.hostOf("Entry.Example:443"))
        assertEquals("2a01:4f8::1", ParallelProbePlan.hostOf("[2a01:4f8::1]:8443"))
        assertEquals("2a01:4f8::1", ParallelProbePlan.hostOf("2a01:4f8::1"))
        assertEquals("203.0.113.7", ParallelProbePlan.hostOf("203.0.113.7:443"))
        assertNull(ParallelProbePlan.hostOf(null))
        assertNull(ParallelProbePlan.hostOf("  "))
    }

    @Test
    fun a_busy_host_is_skipped_and_an_unknown_endpoint_never_waits() {
        val queue = listOf(item("a", "one.example:443"), item("b", "one.example:8443"), item("c", "two.example:443"), item("d", null))
        assertEquals(0, ParallelProbePlan.nextStartable(queue, emptySet()))
        assertEquals(2, ParallelProbePlan.nextStartable(queue, setOf("one.example")))
        assertEquals(3, ParallelProbePlan.nextStartable(queue, setOf("one.example", "two.example")))
        assertEquals(-1, ParallelProbePlan.nextStartable(queue.take(2), setOf("one.example")))
    }

    @Test
    fun the_order_is_random_and_keeps_every_server_once() {
        val items = (1..40).map { item("s$it", "h$it.example:443") }
        val first = ParallelProbePlan.order(items, Random(1))
        val second = ParallelProbePlan.order(items, Random(2))
        assertEquals(items.toSet(), first.toSet())
        assertEquals(items.size, first.size)
        assertTrue("a shuffled order differs from the list", first != items && first != second)
    }

    @Test
    fun the_stagger_stays_within_its_bounds() {
        val random = Random(7)
        repeat(1_000) {
            val pause = ParallelProbePlan.stagger(random)
            assertTrue(pause in ParallelProbePlan.STAGGER_MIN_MILLIS..ParallelProbePlan.STAGGER_MAX_MILLIS)
        }
    }

    @Test
    fun the_publish_window_grows_with_the_run_up_to_two_seconds() {
        // 584 servers (the owner's VLESS profile) and 160 (the NaiveProxy one) are the real group sizes of the 2026-12-20 measurements.
        assertEquals(200L, ParallelProbePlan.publishWindowMillis(10))
        assertEquals(640L, ParallelProbePlan.publishWindowMillis(160))
        assertEquals(2_000L, ParallelProbePlan.publishWindowMillis(584))
        assertEquals(2_000L, ParallelProbePlan.publishWindowMillis(5_000))
    }
}
