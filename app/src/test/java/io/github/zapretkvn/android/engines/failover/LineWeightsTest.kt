package io.github.zapretkvn.android.engines.failover

import io.github.zapretkvn.android.clientreports.LineWeightStore
import io.github.zapretkvn.android.slots.SlotDefinition
import io.github.zapretkvn.android.slots.SlotServer
import io.github.zapretkvn.android.slots.SlotServerAssigner
import io.github.zapretkvn.android.vpn.runtime.FailoverPlan
import io.github.zapretkvn.android.vpn.runtime.PathSupervisor
import io.github.zapretkvn.clientreports.ServerIdHeader
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LineWeightsTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** The header exactly as the service packs it: base64url without padding of zlib JSON. */
    private fun header(json: String): String {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(json.toByteArray()) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    private val sent = header(
        """{"🇳🇱 Rusina":{"server_id":"rusina","product":"vless","weight":0},"🇩🇪 Hipge":{"server_id":"hipge","product":"vless","weight":30},
        "🇫🇮 Vdyirus":{"server_id":"vdyirus","product":"vless"},"через Россию":{"relay_of":"hipge","product":"vless","via":"0123456789","weight":0},
        "bad":{"server_id":"x","product":"vless","weight":"0"},"worse":{"server_id":"y","product":"vless","weight":101}}""",
    )

    private fun target(id: String, weight: Int?, entry: String? = id) = FailoverTarget(id, valid = true, entry = entry, weight = weight)

    private fun rank(vararg targets: FailoverTarget, hints: Map<String, LatencyHint> = emptyMap(), current: String = "current") =
        PathSupervisor.rank(FailoverPlan("proxy", current, "vless", listOf(target(current, null)) + targets), hints).map { it.id }

    @Test
    fun `the header gives weights per line and the ids are read as before`() {
        assertEquals(mapOf("🇳🇱 Rusina" to 0, "🇩🇪 Hipge" to 30, "через Россию" to 0), ServerIdHeader.weights(sent))
        assertEquals(6, ServerIdHeader.parse(sent).size)
        assertTrue(ServerIdHeader.weights("garbage").isEmpty() && ServerIdHeader.weights(null).isEmpty())
    }

    @Test
    fun `the store follows the last reply of the service and survives a restart`() {
        val file = File(temp.newFolder(), "line-weights.json")
        LineWeightStore(file).update("https://sub.example/a", true, sent)
        val store = LineWeightStore(file)
        assertEquals(0, store.of("🇳🇱 Rusina"))
        assertEquals("a repeated name", 0, store.of("🇳🇱 Rusina · 2"))
        assertNull(store.of("🇫🇮 Vdyirus"))
        assertTrue("the address is not kept", "sub.example" !in file.readText())
        store.update("https://sub.example/a", true, header("""{"🇳🇱 Rusina":{"server_id":"rusina","product":"vless"}}"""))
        assertNull(LineWeightStore(file).of("🇳🇱 Rusina"))
        store.update("https://other.example/b", false, sent)
        assertNull("a foreign subscription cannot shut lines out", store.of("🇳🇱 Rusina"))
    }

    @Test
    fun `a full line is the last one although it answers fastest and it is still taken when nothing else is left`() {
        val hints = mapOf("full" to LatencyHint(20, failed = false), "slow" to LatencyHint(300, failed = false))
        assertEquals(listOf("slow", "unknown", "full"), rank(target("full", 0), target("slow", null), target("unknown", null), hints = hints))
        assertEquals(listOf("full"), rank(target("full", 0), hints = hints))
        assertEquals(listOf("full"), rank(target("full", 0), target("slow", null), hints = mapOf("slow" to LatencyHint(null, failed = true))))
    }

    @Test
    fun `without weights the order is the old one`() {
        val hints = mapOf("b" to LatencyHint(50, failed = false), "c" to LatencyHint(40, failed = false))
        repeat(20) { assertEquals(listOf("c", "b", "a"), rank(target("a", null), target("b", null), target("c", null), hints = hints)) }
    }

    @Test
    fun `lines with weights are drawn in proportion to them`() {
        val first = HashMap<String, Int>()
        repeat(4_000) { first.merge(rank(target("big", 75), target("small", 25), target("full", 0)).first(), 1, Int::plus) }
        assertNull(first["full"])
        assertTrue(first.toString(), first.getValue("big") in 2_800..3_200)
    }

    @Test
    fun `a service slot does not start on a full line`() {
        val slot = SlotDefinition(id = "youtube", title = "YouTube")
        val picked = SlotServerAssigner.assign(listOf(slot), listOf(SlotServer("full", alive = true, full = true), SlotServer("free")))
        assertEquals("free", picked.single().serverId)
        assertEquals("full", SlotServerAssigner.assign(listOf(slot), listOf(SlotServer("full", full = true))).single().serverId)
    }
}
