package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The saved pings are bounded, but a long subscription never silently loses its numbers (report 2026-12-02). */
class ServerLatencyBoundTest {
    private val now = 1_000_000_000L

    @Test
    fun `a mass check of a long subscription keeps every number below the ceiling`() {
        val total = 2_000
        val relay = (0 until total).associate { index ->
            "s$index" to LatencyProbeState.Success(LatencySample(80 + index % 50, now - index, null))
        }
        val entries = ServerLatencyReducer.record(emptyMap(), "p", emptyMap(), relay, now)
        assertEquals(total, entries.getValue("p").size)
    }

    @Test
    fun `above the ceiling the entries without any number go first and then the oldest`() {
        val max = ServerLatencyReducer.MAX_ENTRIES_PER_PROFILE
        val numbers = (0 until max).associate { index ->
            "ok$index" to LatencyProbeState.Success(LatencySample(100, now - 1_000L - index, null))
        }
        val silentOnly = (0 until 10).associate { index ->
            "dead$index" to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, now + index)
        }
        val entries = ServerLatencyReducer.record(emptyMap(), "p", emptyMap(), numbers + silentOnly, now)
        val kept = entries.getValue("p")
        assertEquals(max, kept.size)
        assertTrue("every server that ever answered stays", (0 until max).all { "ok$it" in kept })
        assertNull(kept["dead0"])
    }

    @Test
    fun `a failure that follows an answer keeps the number so it counts as having one`() {
        val first = ServerLatencyReducer.record(
            emptyMap(), "p", emptyMap(),
            mapOf("a" to LatencyProbeState.Success(LatencySample(104, now - 20 * 60_000L, null))), now - 20 * 60_000L,
        )
        val second = ServerLatencyReducer.record(
            first, "p", emptyMap(), mapOf("a" to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, now)), now,
        )
        val relay = second.getValue("p").getValue("a").relay
        assertNotNull(relay)
        assertEquals(104, relay!!.previousMillis)
        assertNull(relay.millis)
    }
}
