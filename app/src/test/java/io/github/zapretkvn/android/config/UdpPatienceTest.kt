package io.github.zapretkvn.android.config

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class UdpPatienceTest {
    @Test
    fun everyUdpTalkGetsFiveQuietMinutesAndDnsKeepsItsShortOne() {
        val root = Json.parseToJsonElement("""{"route":{"rules":[{"action":"sniff"},{"protocol":"dns","action":"hijack-dns"}],"final":"proxy"}}""") as JsonObject
        val once = UdpPatience.apply(root)
        val rules = once.getValue("route").jsonObject.getValue("rules").jsonArray
        assertEquals("""{"network":"udp","port_range":["1:52","54:122","124:65535"],"action":"route-options","udp_timeout":"5m"}""", rules.first().toString())
        assertEquals(3, rules.size)
        assertEquals("applied once", once, UdpPatience.apply(once))
    }
}
