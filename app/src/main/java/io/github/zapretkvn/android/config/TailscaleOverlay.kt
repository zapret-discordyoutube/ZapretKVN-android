package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Tailscale inside the core for one start (docs/TAILSCALE.md). Android lets one app own the VPN, so the official Tailscale app cannot run
 * beside this one: the node lives in the core instead, as an endpoint without a TUN of its own. [stateDirectory] is an absolute path in the
 * app's files, it holds the login. [homeDomain] with [homeDns] is the optional name server of the person's own network behind the tailnet.
 */
data class TailnetOptions(
    val stateDirectory: String,
    val hostname: String,
    val homeDomain: String? = null,
    val homeDns: String? = null,
    /** Another control server; only a debug build sets it (the tests run their own one). */
    val controlUrl: String? = null,
)

/**
 * Puts the node, its name server and its rules into a finished runtime config. Pure: the config in, the config out.
 *
 * - What comes FROM the tailnet is refused by the very first rule: the core hands an incoming connection to the router with 127.0.0.1 as the
 *   address, so without it another device of the tailnet would reach the local ports of this phone.
 * - The guests of «Раздать VPN» get the internet, not the person's own computers.
 * - Only tailnet addresses and names go to the node; everything else keeps its way, private addresses of the home Wi-Fi included.
 * - The node itself talks to Tailscale through the selected server ([proxyTag]), like every request of this app. The packets between two
 *   devices go straight when they can.
 */
object TailscaleOverlay {
    const val TAG = "zapret-tailnet"
    const val DNS_TAG = "zapret-tailnet-dns"
    const val HOME_DNS_TAG = "zapret-tailnet-home-dns"
    val ADDRESSES = listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48")

    fun apply(root: JsonObject, options: TailnetOptions, proxyTag: String?): JsonObject {
        val next = root.toMutableMap()
        next["endpoints"] = JsonArray(root.list("endpoints").filterNot { it.tag() == TAG } + endpoint(options, proxyTag))
        next["dns"] = dns(root["dns"] as? JsonObject ?: JsonObject(emptyMap()), options)
        next["route"] = route(root["route"] as? JsonObject ?: JsonObject(emptyMap()))
        return JsonObject(next)
    }

    private fun endpoint(options: TailnetOptions, proxyTag: String?) = buildJsonObject {
        put("type", "tailscale")
        put("tag", TAG)
        put("state_directory", options.stateDirectory)
        put("hostname", options.hostname)
        // The app has no screen for files sent by other devices: they would only fill the storage.
        put("taildrop_disabled", true)
        // A control server of the tests stands beside the phone: the VPN server cannot reach it.
        if (options.controlUrl != null) put("control_url", options.controlUrl) else proxyTag?.let { put("detour", it) }
    }

    private fun dns(dns: JsonObject, options: TailnetOptions): JsonObject {
        val home = options.homeDomain?.takeIf { options.homeDns != null }
        val servers = dns.list("servers").filterNot { it.tag() in setOf(DNS_TAG, HOME_DNS_TAG) } + listOfNotNull(
            buildJsonObject {
                put("type", "tailscale")
                put("tag", DNS_TAG)
                put("endpoint", TAG)
                // «homeserver» works like «homeserver.xxx.ts.net»; a name the tailnet does not know keeps its usual way.
                put("accept_search_domain", true)
            },
            home?.let {
                buildJsonObject {
                    put("type", "udp")
                    put("tag", HOME_DNS_TAG)
                    put("server", options.homeDns)
                    put("detour", TAG)
                }
            },
        )
        val own = listOfNotNull(
            home?.let {
                buildJsonObject {
                    put("domain", array(it))
                    put("domain_suffix", array(".$it"))
                    put("action", "route")
                    put("server", HOME_DNS_TAG)
                }
            },
            buildJsonObject {
                put("preferred_by", array(DNS_TAG))
                put("action", "route")
                put("server", DNS_TAG)
            },
        )
        val rules = dns.list("rules")
        // After the refusals (an app without internet stays without it), before every rule that picks a server.
        val at = rules.takeWhile(::isReject).size
        return JsonObject(dns + mapOf("servers" to JsonArray(servers), "rules" to JsonArray(rules.take(at) + own + rules.drop(at))))
    }

    private fun route(route: JsonObject): JsonObject {
        val rules = route.list("rules")
        val hijack = rules.indexOfFirst { it.word("action") == "hijack-dns" }
        val at = if (hijack >= 0) hijack + 1 else rules.takeWhile(::isReject).size
        val fromTailnet = buildJsonObject {
            put("inbound", array(TAG))
            put("action", "reject")
        }
        val guests = array(LanShareOptions.TAG, LanShareOptions.OPEN_TAG)
        val own = listOf(
            buildJsonObject { put("inbound", guests); put("ip_cidr", array(ADDRESSES)); put("action", "reject") },
            buildJsonObject { put("inbound", guests); put("preferred_by", array(TAG)); put("action", "reject") },
            buildJsonObject { put("ip_cidr", array(ADDRESSES)); put("action", "route"); put("outbound", TAG) },
            buildJsonObject { put("preferred_by", array(TAG)); put("action", "route"); put("outbound", TAG) },
        )
        return JsonObject(route + ("rules" to JsonArray(listOf(fromTailnet) + rules.take(at) + own + rules.drop(at))))
    }

    private fun isReject(rule: JsonElement): Boolean = rule.word("action") == "reject"
    private fun JsonObject.list(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()
    private fun JsonElement.tag(): String? = word("tag")
    private fun JsonElement.word(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull
    private fun array(vararg values: String) = array(values.toList())
    private fun array(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
}
