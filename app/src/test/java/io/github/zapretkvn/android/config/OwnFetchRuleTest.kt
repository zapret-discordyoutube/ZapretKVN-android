package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner 2026-12-03: subscriptions load THROUGH THE VPN first («it's better this way, safer»). On the REAL profile of the test
 * subscription, this app's requests to its subscription hosts are pinned to the VPN ahead of every «directly» rule, and nothing is
 * added without hosts. Same rule as Windows `OwnFetchRoute`.
 */
class OwnFetchRuleTest {
    private val own = "io.github.zapretkvn.android"

    private fun rules(hosts: List<String>): List<JsonObject> {
        val result = RuntimeConfigBuilder.build(
            ParsedConfig.parse(RealSubscription.vlessProfile),
            options = RuntimeConfigOptions(dnsMode = DnsMode.Secure, healthCheckPackageName = own, ownFetchHosts = hosts),
        )
        val ready = result as? RuntimeConfigResult.Ready ?: error("expected a runtime config, got $result")
        return ((ParsedConfig.parse(ready.json).root!!["route"] as JsonObject)["rules"] as JsonArray).map { it as JsonObject }
    }

    @Test
    fun `this app's subscription hosts go to the vpn before any direct rule of the real profile`() {
        RealSubscription.requireIt()
        val on = rules(listOf("URL.Example-Sub.ru", "203.0.113.5"))
        val at = on.indexOfFirst { r -> (r["domain"] as? JsonArray)?.any { it.jsonPrimitive.content == "url.example-sub.ru" } == true }
        assertTrue("the pin is in the runtime config", at >= 0)
        val pin = on[at]
        assertEquals(listOf(own), (pin["package_name"] as JsonArray).map { it.jsonPrimitive.content })
        assertEquals("203.0.113.5/32", (pin["ip_cidr"] as JsonArray).single().jsonPrimitive.content)
        val proxy = pin["outbound"]!!.jsonPrimitive.content
        assertFalse("to the VPN, never direct", proxy == "direct")
        val firstDirect = on.indexOfFirst { it["outbound"] == JsonPrimitive("direct") && it["package_name"] == null }
        if (firstDirect >= 0) assertTrue("ahead of every «directly» rule", at < firstDirect)
        assertFalse("no hosts, no rule", rules(emptyList()).any { it["package_name"] != null && it["domain"] != null && it["outbound"] == JsonPrimitive(proxy) && (it["port"] == null) })
    }
}
