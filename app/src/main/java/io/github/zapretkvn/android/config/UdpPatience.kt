package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * How long a UDP talk may be silent (owner 2026-12-31: a live connection is never cut by us). sing-box closes a socket by the kind of its traffic: STUN after
 * 10 s, QUIC and DTLS after 30 s, the rest after 5 minutes. The beginning of a call IS STUN and DTLS, so a call where both sides were quiet for a moment lost
 * its socket, and with it the address the other side sends to. Every UDP socket gets the 5 minutes; DNS and time questions keep 10 s. The same as Windows.
 */
internal object UdpPatience {
    private val RULE = buildJsonObject {
        put("network", "udp")
        put("port_range", JsonArray(listOf("1:52", "54:122", "124:65535").map(::JsonPrimitive)))
        put("action", "route-options")
        put("udp_timeout", "5m")
    }

    fun isOwn(rule: JsonElement): Boolean = rule == RULE

    fun apply(root: JsonObject): JsonObject {
        val route = root["route"] as? JsonObject ?: return root
        val rules = route["rules"] as? JsonArray ?: return root
        if (rules.any { isOwn(it) || (it as? JsonObject)?.let { r -> (r["action"] as? JsonPrimitive)?.contentOrNull == "route-options" && "udp_timeout" in r && "network" !in r } == true }) return root
        return JsonObject(root + ("route" to JsonObject(route + ("rules" to JsonArray(listOf<JsonElement>(RULE) + rules)))))
    }
}
