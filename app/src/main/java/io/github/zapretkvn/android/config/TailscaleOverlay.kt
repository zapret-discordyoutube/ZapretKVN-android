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
    /** Apps that are in the TUN for the home devices only: everything else of theirs goes straight, as outside the VPN. */
    val homeApps: Set<String> = emptySet(),
    /** The UDP port of the node, the same one at every start; 0: any. */
    val listenPort: Int = 0,
    /** Another control server; only a debug build sets it (the tests run their own one). */
    val controlUrl: String? = null,
)

/**
 * Puts the node, its name server and its rules into a finished runtime config. Pure: the config in, the config out.
 *
 * - What comes FROM the tailnet is refused by the very first rule: the core hands an incoming connection to the router with 127.0.0.1 as the
 *   address, so without it another device of the tailnet would reach the local ports of this phone.
 * - The guests of «Раздать VPN» get the internet, not the person's own computers.
 * - The ADDRESS decides the way, a name only picks the name server: a domain of the person's own DNS («split DNS») may answer with an address
 *   of the home Wi-Fi or of the internet, and the node has no way there (field report 2026-12-25). So such a name is resolved first and only
 *   tailnet addresses go to the node. A home name with a private address is opened straight in every routing mode, a VPN server cannot reach
 *   the home either; everything else keeps its way.
 * - A name of the tailnet is asked at the node from the first moment and its answer is never kept. In the first second the node has no names
 *   yet, `preferred_by` matches nothing: the question went to the public DNS, «no such name» was kept for 300 s, and a home address stayed closed
 *   for five minutes after every start of the VPN (the owner's phone, 2026-12-25). The node answers from its memory, a cache saves nothing.
 * - An app that is here for the home only ([TailnetOptions.homeApps]) keeps its own internet: its other names are asked at the DNS of the
 *   network, its other connections go straight, before the refusals of QUIC and IPv6 and before every rule that picks a server.
 * - The node itself talks to Tailscale through the selected server ([proxyTag]), like every request of this app. The packets between two
 *   devices go straight when they can.
 * - The node keeps its UDP port ([TailnetOptions.listenPort]). Another device believes the address it saw last for 6.5 s and answers only there: with
 *   a new port at every start the first connection after a change of the server or the network took 5 s, until WireGuard asked again (2026-12-25).
 * - While the apps are told IPv4 only, the node asks for IPv4 addresses only too: most servers carry no IPv6, and a server that says «connected»
 *   and then cuts held the node at one IPv6 address of Tailscale for good (a phone behind its PC, 2026-12-25).
 */
object TailscaleOverlay {
    const val TAG = "zapret-tailnet"
    const val DNS_TAG = "zapret-tailnet-dns"
    const val HOME_DNS_TAG = "zapret-tailnet-home-dns"
    const val LAN_TAG = "zapret-tailnet-lan"
    const val APPS_DNS_TAG = "zapret-tailnet-apps-dns"
    const val TAILNET_SUFFIX = "ts.net"
    val ADDRESSES = listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48")

    fun apply(root: JsonObject, options: TailnetOptions, proxyTag: String?): JsonObject {
        val next = root.toMutableMap()
        next["endpoints"] = JsonArray(root.list("endpoints").filterNot { it.tag() == TAG } + endpoint(options, proxyTag, ipv4Resolver(root)))
        next["outbounds"] = JsonArray(root.list("outbounds").filterNot { it.tag() == LAN_TAG } + buildJsonObject { put("type", "direct"); put("tag", LAN_TAG) })
        next["dns"] = dns(root["dns"] as? JsonObject ?: JsonObject(emptyMap()), options)
        next["route"] = route(root["route"] as? JsonObject ?: JsonObject(emptyMap()), options)
        return JsonObject(next)
    }

    /** The resolver of the config with the strategy of its apps; null: they may use IPv6. */
    private fun ipv4Resolver(root: JsonObject): JsonObject? {
        if ((root["dns"] as? JsonObject)?.word("strategy") != "ipv4_only") return null
        val resolver = (root["route"] as? JsonObject)?.get("default_domain_resolver")
        val server = (resolver as? JsonPrimitive)?.contentOrNull ?: resolver?.word("server") ?: return null
        return buildJsonObject { put("server", server); put("strategy", "ipv4_only") }
    }

    private fun endpoint(options: TailnetOptions, proxyTag: String?, resolver: JsonObject?) = buildJsonObject {
        put("type", "tailscale")
        put("tag", TAG)
        put("state_directory", options.stateDirectory)
        put("hostname", options.hostname)
        // The app has no screen for files sent by other devices: they would only fill the storage.
        put("taildrop_disabled", true)
        if (options.listenPort != 0) put("listen_port", options.listenPort)
        // A control server of the tests stands beside the phone: the VPN server cannot reach it.
        if (options.controlUrl != null) put("control_url", options.controlUrl) else proxyTag?.let { put("detour", it) }
        resolver?.let { put("domain_resolver", it) }
    }

    private fun dns(dns: JsonObject, options: TailnetOptions): JsonObject {
        val home = options.home()
        val servers = dns.list("servers").filterNot { it.tag() in setOf(DNS_TAG, HOME_DNS_TAG, APPS_DNS_TAG) } + listOfNotNull(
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
            options.apps()?.let { buildJsonObject { put("type", "local"); put("tag", APPS_DNS_TAG) } },
        )
        val own = listOfNotNull(
            home?.let {
                JsonObject(names(it) + buildJsonObject { put("action", "route"); put("server", HOME_DNS_TAG) })
            },
            buildJsonObject { put("domain_suffix", array(".$TAILNET_SUFFIX")); put("action", "route"); put("server", DNS_TAG); put("disable_cache", true) },
            buildJsonObject { put("preferred_by", array(DNS_TAG)); put("action", "route"); put("server", DNS_TAG); put("disable_cache", true) },
            options.apps()?.let { buildJsonObject { put("package_name", it); put("action", "route"); put("server", APPS_DNS_TAG) } },
        )
        val rules = dns.list("rules")
        // After the refusals (an app without internet stays without it), before every rule that picks a server.
        val at = rules.takeWhile(::isReject).size
        return JsonObject(dns + mapOf("servers" to JsonArray(servers), "rules" to JsonArray(rules.take(at) + own + rules.drop(at))))
    }

    private fun route(route: JsonObject, options: TailnetOptions): JsonObject {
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
            // Only a request that came with a name and no address (a local proxy) is resolved here; out of the TUN every address is known.
            buildJsonObject { put("preferred_by", array(TAG)); put("action", "resolve"); put("server", DNS_TAG) },
            buildJsonObject { put("ip_cidr", array(ADDRESSES)); put("action", "route"); put("outbound", TAG) },
        ) + listOfNotNull(buildJsonObject { put("preferred_by", array(TAG)) }, options.home()?.let(::names)).map(::lan) +
            listOfNotNull(options.apps()?.let { buildJsonObject { put("package_name", it); put("action", "route"); put("outbound", LAN_TAG) } })
        return JsonObject(route + ("rules" to JsonArray(listOf(fromTailnet) + rules.take(at) + own + rules.drop(at))))
    }

    /** A home name that points into the Wi-Fi. The two conditions stand in rules of their own: inside one rule a name and an address mean «or». */
    private fun lan(name: JsonObject) = buildJsonObject {
        put("type", "logical")
        put("mode", "and")
        put("rules", JsonArray(listOf(name, buildJsonObject { put("ip_is_private", true) })))
        put("action", "route")
        put("outbound", LAN_TAG)
    }

    private fun TailnetOptions.apps() = homeApps.sorted().takeIf { it.isNotEmpty() }?.let(::array)
    private fun TailnetOptions.home() = homeDomain?.takeIf { homeDns != null }
    private fun names(domain: String) = buildJsonObject { put("domain", array(domain)); put("domain_suffix", array(".$domain")) }

    private fun isReject(rule: JsonElement): Boolean = rule.word("action") == "reject"
    private fun JsonObject.list(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()
    private fun JsonElement.tag(): String? = word("tag")
    private fun JsonElement.word(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull
    private fun array(vararg values: String) = array(values.toList())
    private fun array(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
}
