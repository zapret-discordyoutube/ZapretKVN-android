package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A session with both address families must be able to move to a server without IPv6 while it runs (owner 2026-12-31: a live connection is never cut
 * by us; until 0.8.3 that move ended in a restart of the core). The refusal of public IPv6 and «no AAAA for apps» stand in the config from the
 * beginning and act only while the core is in the mode [IPV4]: a mode is changed by one command, closes no connection and clears the DNS cache.
 * The core keeps its mode on the disk (with a platform log it always has a cache file) and begins the next session in it: every session says its mode
 * once at the start (`CoreSession.sayAppsFamily`).
 * The same rules as Windows `Ipv6Refusal.Prepare`.
 */
internal object AppsIpv4Mode {
    const val IPV4 = "kvn-ipv4"

    /** The mode of an ordinary start: the core's own default. */
    const val PLAIN = "Rule"

    private const val KEY = "clash_mode"

    /** [RuntimeConfigBuilder.ipv6RejectRule], only in the mode [IPV4]. */
    fun rejectRule(rule: JsonObject): JsonObject =
        JsonObject(rule + ("rules" to JsonArray(listOf(buildJsonObject { put(KEY, IPV4) }) + (rule.getValue("rules") as JsonArray))))

    private val noAaaa = buildJsonObject {
        put(KEY, IPV4)
        put("query_type", JsonArray(listOf(JsonPrimitive("AAAA"))))
        put("action", "predefined")
        put("rcode", "NOERROR")
    }

    fun isOwnRule(element: JsonElement): Boolean = element == noAaaa ||
        ((element as? JsonObject)?.get("rules") as? JsonArray)?.any { (it as? JsonObject)?.string(KEY) == IPV4 } == true

    fun ready(root: JsonObject?): Boolean = rules(root, "route").any(::isOwnRule)

    /**
     * Adds the half of the DNS to a config whose route already has [rejectRule] ([ourDns]; «From JSON» keeps the DNS of the profile word for word, a restart
     * would change only the route there too), or takes that rule out again: a profile that uses the modes for its own ends, or DNS rules that need the
     * core's old mode (a condition on the query would stop such a core at the start). Then the move stays a restart.
     */
    fun prepare(root: JsonObject, ourDns: Boolean): JsonObject {
        val experimental = root["experimental"] as? JsonObject
        val foreign = listOf("dns", "route").any { part -> rules(root, part).any { !isOwnRule(it) && usesModes(it) } } ||
            "default_mode" in (experimental?.get("clash_api") as? JsonObject).orEmpty()
        val dns = root["dns"] as? JsonObject
        if (foreign || ourDns && (dns == null || !DnsRuleStrategy.newMode(root))) {
            val route = root["route"] as? JsonObject ?: return root
            return JsonObject(root + ("route" to JsonObject(route + ("rules" to JsonArray(rules(root, "route").filterNot(::isOwnRule))))))
        }
        if (!ourDns) return root
        return JsonObject(root + ("dns" to JsonObject(dns.orEmpty() + ("rules" to JsonArray(listOf(noAaaa) + rules(root, "dns").filterNot(::isOwnRule))))))
    }

    private fun rules(root: JsonObject?, part: String): List<JsonElement> = ((root?.get(part) as? JsonObject)?.get("rules") as? JsonArray).orEmpty()

    private fun usesModes(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        return KEY in rule || (rule["rules"] as? JsonArray).orEmpty().any(::usesModes)
    }
}
