package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The LAN share (owner 2026-12-18): one `mixed` inbound on the home-network address with a login, and since 2026-12-21 an optional second port without one. */
class LanShareInboundTest {
    private val share = LanShareOptions("192.168.1.40", 10808, "ab12cd34", "p4ssw0rdp4ssw0rd")

    @Test
    fun `the share is a mixed inbound on the home address with one required login`() {
        val inbound = lanShareInbounds(share).single()
        assertEquals("mixed", inbound["type"]!!.jsonPrimitive.content)
        assertEquals(LanShareOptions.TAG, inbound["tag"]!!.jsonPrimitive.content)
        assertEquals("192.168.1.40", inbound["listen"]!!.jsonPrimitive.content)
        assertEquals("10808", inbound["listen_port"]!!.jsonPrimitive.content)
        val user = (inbound["users"] as JsonArray).single() as JsonObject
        assertEquals("ab12cd34", user["username"]!!.jsonPrimitive.content)
        assertEquals("p4ssw0rdp4ssw0rd", user["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the port without a password stands beside the one with a login and is guarded`() {
        val (withLogin, open) = lanShareInbounds(share.copy(openPort = 10809))
        assertEquals("10808", withLogin["listen_port"]!!.jsonPrimitive.content)
        assertEquals(LanShareOptions.OPEN_TAG, open["tag"]!!.jsonPrimitive.content)
        assertEquals("10809", open["listen_port"]!!.jsonPrimitive.content)
        assertFalse("users" in open)
        val guard = openShareGuardRule()
        assertEquals("reject", guard["action"]!!.jsonPrimitive.content)
        assertEquals("and", guard["mode"]!!.jsonPrimitive.content)
        val (whose, from) = guard["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals(LanShareOptions.OPEN_TAG, whose["inbound"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("true", from["invert"]!!.jsonPrimitive.content)
    }
}
