package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * A torrent never goes through the servers (owner 2026-12-25 23:34: torrents stay past the VPN, one that got into it anyway is refused at
 * once by its handshake, without a message, with one line in the journal; the line is written by the core, patch 0061).
 *
 * Two parts. First the programs that exist for torrents ([PROGRAMS]) go directly, as the Windows template sends them: this is what works,
 * because a torrent client hides its handshake by default (measured 2026-12-26 with aria2: an open handshake was refused 20 times of 20,
 * the client itself downloaded its file, its handshake is encrypted). Then the handshake, for a program nobody listed.
 *
 * Before every rule that sends traffic to a server stands its copy with «and it is a BitTorrent handshake» that refuses, and the same
 * before the end of the list when what is left goes to a server. So a torrent the rules send directly is not touched. Only the TCP
 * handshake counts: twenty fixed bytes. The core's test of uTP is one version digit and a length, a game or a call can look like it.
 * To see the handshake the core waits for the first bytes of the program ([PEEK] at most); that is asked only of TCP to ports from 1024
 * up, where torrent clients listen, and only of what is about to go to a server. A program that speaks first loses nothing.
 */
internal object TorrentRefusal {
    /** A client speaks at once, its first bytes only cross the phone. A server that speaks first on a high port loses this much once (300 ms before the measurement). */
    private const val PEEK = "50ms"

    /** Each name was found in Google Play or F-Droid on 2026-12-26. Remote controls of a torrent client elsewhere are not here: they carry no torrent. */
    val PROGRAMS: List<String> = listOf(
        "co.we.torrent", "com.akingi.torrent", "com.biglybt.android.client", "com.bittorrent.client", "com.bittorrent.client.pro",
        "com.delphicoder.flud", "com.delphicoder.flud.paid", "com.mediaget.android", "com.pikatorrent.PikaTorrent", "com.utorrent.client",
        "com.utorrent.client.pro", "hu.tagsoft.ttorrent.lite", "hu.tagsoft.ttorrent.noads", "intelligems.torrdroid",
        "org.proninyaroslav.libretorrent", "ru.yourok.torrserve",
    )
    private const val FIRST_PORT = 1024
    private const val PORTS = "$FIRST_PORT:65535"
    private val NAMES = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex")
    /** Beside names they are another way to match, not a narrower one. */
    private val ADDRESSES = setOf("ip_cidr", "ip_is_private", "rule_set", "geoip")
    private val ACTION = setOf(
        "action", "outbound", "override_address", "override_port", "override_gateway", "network_strategy", "fallback_delay",
        "udp_disable_domain_unmapping", "udp_connect", "udp_timeout", "tls_fragment", "tls_fragment_fallback_delay", "tls_record_fragment",
        "tls_spoof", "tls_spoof_method",
    )
    private val NOT_SERVERS = setOf("direct", "block", "dns")

    fun apply(root: JsonObject): JsonObject {
        val route = root["route"] as? JsonObject ?: return root
        val servers = (list(root["outbounds"]) + list(root["endpoints"]))
            .filter { it.word("type") !in NOT_SERVERS && it.word("type") != "tailscale" }.mapNotNull { it.word("tag") }.toSet()
        fun toServer(tag: String?) = tag != null && tag in servers
        val rules = (route["rules"] as? JsonArray).orEmpty().filterNot(::isOwn).flatMap { element ->
            val rule = element as? JsonObject
            if (rule != null && (rule.word("action") ?: "route") == "route" && toServer(rule.word("outbound")) && mayBeTorrent(rule)) {
                pair(JsonObject(rule - ACTION)) + element
            } else {
                listOf(element)
            }
        }
        val final = route.word("final") ?: list(root["outbounds"]).firstOrNull()?.word("tag")
        val judged = if (toServer(final)) rules + pair(null) else rules
        // Before the first road a torrent could take to a server; the home network, the app's own requests and the names of sites stand earlier.
        val at = judged.indexOfFirst(::isOwn)
        val hasDirect = list(root["outbounds"]).any { it.word("tag") == DIRECT.word("outbound") && it.word("type") == "direct" }
        val all = if (hasDirect && at >= 0) judged.take(at) + DIRECT + judged.drop(at) else judged
        return JsonObject(root + ("route" to JsonObject(route + ("rules" to JsonArray(all)))))
    }

    /** One of the rules made here: it says nothing about where a site goes. */
    fun isOwn(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        if (rule == DIRECT) return true
        val last = (rule["rules"] as? JsonArray)?.lastOrNull()
        return rule.word("action") in setOf("sniff", "reject") && (last == TCP || last == HANDSHAKE)
    }

    /** The peers of a torrent are addresses on high ports: a rule about names only, or about ports like 443, cannot meet one. */
    private fun mayBeTorrent(rule: JsonObject): Boolean {
        if (rule.keys.any { it in NAMES } && rule.keys.none { it in ADDRESSES }) return false
        if ("port_range" in rule) return true
        val ports = when (val port = rule["port"]) {
            is JsonArray -> port.map { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOf(port.contentOrNull)
            else -> return true
        }
        return ports.any { (it?.toIntOrNull() ?: Int.MAX_VALUE) >= FIRST_PORT }
    }

    private val TCP: JsonObject = buildJsonObject {
        put("network", "tcp")
        put("port_range", PORTS)
    }
    private val DIRECT: JsonObject = buildJsonObject {
        put("package_name", JsonArray(PROGRAMS.map(::JsonPrimitive)))
        put("action", "route")
        put("outbound", "direct")
    }
    private val HANDSHAKE: JsonObject = buildJsonObject {
        put("network", "tcp")
        put("protocol", "bittorrent")
    }

    /** Look at the first bytes, then refuse. [where]: the conditions of the rule that would send it to a server; null = everything that is left. */
    private fun pair(where: JsonObject?): List<JsonObject> = listOf(
        buildJsonObject {
            both(where, TCP)
            put("action", "sniff")
            put("sniffer", JsonArray(listOf(JsonPrimitive("bittorrent"))))
            put("timeout", PEEK)
        },
        buildJsonObject {
            both(where, HANDSHAKE)
            put("action", "reject")
        },
    )

    /** A logical rule: a port range inside the rule itself would widen its own ports instead of narrowing them. */
    private fun kotlinx.serialization.json.JsonObjectBuilder.both(where: JsonObject?, more: JsonObject) {
        put("type", "logical")
        put("mode", "and")
        put("rules", JsonArray(listOfNotNull(where, more)))
    }

    private fun list(element: JsonElement?): List<JsonObject> = (element as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    private fun JsonObject.word(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
