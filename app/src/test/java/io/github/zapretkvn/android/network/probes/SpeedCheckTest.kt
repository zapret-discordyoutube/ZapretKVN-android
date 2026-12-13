package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * «Проверить скорость» (2026-12-13): which servers it measures, on the REAL ping outcomes of the mass check capture
 * (`real_mass_check_capture.json`, the first 8 servers of the vpnbot test person, real core, 2026-12-02: six answered, two failed),
 * and how a speed check is kept next to the ping.
 */
class SpeedCheckTest {
    private val items: List<RuntimeOutboundItem> = run {
        val capture = JsonConfig.parse(
            checkNotNull(javaClass.classLoader.getResourceAsStream("real_mass_check_capture.json")).use { String(it.readBytes()) },
        ) as JsonObject
        (capture.getValue("rows") as JsonArray).map { element ->
            val row = element as JsonObject
            val index = (row.getValue("index") as JsonPrimitive).intOrNull!!
            val state = (row.getValue("state") as JsonPrimitive).contentOrNull
            val at = (row["at"] as? JsonPrimitive)?.longOrNull ?: 0L
            val relay = if (state == "success") {
                LatencyProbeState.Success(LatencySample((row.getValue("ms") as JsonPrimitive).intOrNull!!, at, null))
            } else {
                LatencyProbeState.Failed(LatencyFailure.Failed, previous = null, failedAtEpochMillis = at)
            }
            RuntimeOutboundItem("server-$index", "vless", null, relay)
        }
    }

    @Test
    fun `the servers that answered the ping, fastest first, the failed ones skipped`() {
        // Real millis: #4 118, #2 132, #0 151, #1 218, #3 5187, #5 6029; #6 and #7 failed.
        assertEquals(
            listOf("server-4", "server-2", "server-0", "server-1", "server-3", "server-5"),
            SpeedCheckPlan.pick(items, only = null),
        )
    }

    @Test
    fun `at most the limit, and only the found servers when a search is on`() {
        assertEquals(listOf("server-4", "server-2", "server-0"), SpeedCheckPlan.pick(items, only = null, limit = 3))
        assertEquals(listOf("server-0"), SpeedCheckPlan.pick(items, only = setOf("server-0", "server-6", "server-7")))
        assertEquals(emptyList<String>(), SpeedCheckPlan.pick(items, only = setOf("server-6", "server-7")))
    }

    @Test
    fun `a speed check is stored next to the ping, and a later ping keeps it`() {
        val now = 1_797_200_000_000L
        val fingerprints = mapOf("server-4" to "fp4")
        val withPing = ServerLatencyReducer.record(emptyMap(), "p", fingerprints, mapOf("server-4" to items[4].relay), now)
        // 46.8 MB/s: the owner's real best speed check of 2026-12-13 (Windows), as bytes per second.
        val bps = (46.8 * 1024 * 1024).toLong()
        val withSpeed = ServerLatencyReducer.recordSpeed(withPing, "p", fingerprints, mapOf("server-4" to bps, "server-6" to null), now + 1)
        val again = ServerLatencyReducer.record(withSpeed, "p", fingerprints, mapOf("server-4" to items[4].relay), now + 2)
        assertEquals(bps, again.getValue("p").getValue("server-4").speed?.bytesPerSecond)
        assertEquals(118, (again.getValue("p").getValue("server-4").relay?.millis))
        assertNull(again.getValue("p").getValue("server-6").speed?.bytesPerSecond)
        val restored = ServerLatencyCodec.decode(ServerLatencyCodec.encode(again)).getValue("p")
        assertEquals(bps, restored.getValue("server-4").speed?.bytesPerSecond)
        assertEquals(now + 1, restored.getValue("server-6").speed?.measuredAtEpochMillis)
    }
}
