package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The live subscriptions of the test person: every TCP server passes the gate, everything else of the profile stays as it was. */
class ServerGateTest {
    private fun outbounds(profile: String) = JsonConfig.parse(profile).jsonObject.getValue("outbounds").jsonArray

    @Test
    fun `every VLESS server of the live subscription passes the gate`() {
        RealSubscription.requireIt()
        val stored = outbounds(RealSubscription.vlessProfile)
        val marked = ServerGate.mark(stored)
        val servers = marked.map { it.jsonObject }.filter { it.getValue("type").jsonPrimitive.content == "vless" }
        assertTrue("the live subscription holds servers", servers.size > 50)
        assertTrue(servers.all { it[ServerGate.FIELD] == JsonPrimitive(true) })
        assertEquals("nothing else changed", stored.toList(), marked.map { JsonObject(it.jsonObject - ServerGate.FIELD) })
        assertTrue(marked.map { it.jsonObject }.filter { it.getValue("type").jsonPrimitive.content in setOf("direct", "selector", "block") }.none { ServerGate.FIELD in it })
    }

    @Test
    fun `Hysteria keeps one UDP session and needs no gate`() {
        RealSubscription.requireIt()
        val stored = outbounds(RealSubscription.hysteriaProfile)
        assertEquals(stored, ServerGate.mark(stored))
    }
}
