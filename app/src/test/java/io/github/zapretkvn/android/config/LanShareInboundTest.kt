package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** The LAN share (owner 2026-12-18): one `mixed` inbound on the home-network address, the login required. */
class LanShareInboundTest {
    @Test
    fun `the share is a mixed inbound on the home address with one required login`() {
        val inbound = lanShareInbound(LanShareOptions("192.168.1.40", 10808, "ab12cd34", "p4ssw0rdp4ssw0rd"))
        assertEquals("mixed", inbound["type"]!!.jsonPrimitive.content)
        assertEquals(LanShareOptions.TAG, inbound["tag"]!!.jsonPrimitive.content)
        assertEquals("192.168.1.40", inbound["listen"]!!.jsonPrimitive.content)
        assertEquals("10808", inbound["listen_port"]!!.jsonPrimitive.content)
        val user = (inbound["users"] as JsonArray).single() as JsonObject
        assertEquals("ab12cd34", user["username"]!!.jsonPrimitive.content)
        assertEquals("p4ssw0rdp4ssw0rd", user["password"]!!.jsonPrimitive.content)
    }
}
