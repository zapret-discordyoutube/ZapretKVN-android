package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The core's DNS has two modes, and one rule decides for all of them: a `strategy` inside ANY DNS rule turns on the old mode,
 * deprecated in sing-box 1.14 and removed in 1.16, while `query_type`, `ip_version`, `evaluate` or `match_response` in any rule
 * forbid it. Both together stop the core at the start. The general `dns.strategy` belongs to neither mode and stays.
 *
 * The builders say which family a rule wants; this pass writes it the way the new mode takes, only where the answers stay the
 * same, and leaves the rest as it was. The same rules as Windows `Kvn.Runtime.DnsRuleStrategy`.
 */
internal object DnsRuleStrategy {
    private const val IPV4_ONLY = "ipv4_only"
    private const val IPV6_ONLY = "ipv6_only"
    private const val PREFER_IPV4 = "prefer_ipv4"

    /** What a rule does, not what it matches: everything else of a rule is copied into its AAAA twin. */
    private val ACTION_KEYS = setOf(
        "action", "server", "strategy", "disable_cache", "disable_optimistic_cache", "rewrite_ttl",
        "client_subnet", "remove_client_subnet", "timeout", "speculative", "race",
    )

    fun apply(root: JsonObject): JsonObject {
        val dns = root["dns"] as? JsonObject ?: return root
        val rules = dns["rules"] as? JsonArray ?: return root
        if (rules.none { it is JsonObject && "strategy" in it }) return root
        val general = strategy(dns["strategy"])
        // The same words as the general strategy: the rule says nothing of its own.
        val trimmed = rules.map { element ->
            val rule = element as? JsonObject ?: return@map element
            val own = strategy(rule["strategy"])
            if ("strategy" in rule && (own == null || own == general)) JsonObject(rule - "strategy") else rule
        }
        val left = trimmed.filterIsInstance<JsonObject>().filter { "strategy" in it }
        // A rule of its own family needs a condition on the query, and that condition closes the old mode for every rule:
        // all of them must be able to follow.
        val pairable = general != IPV4_ONLY && general != IPV6_ONLY && left.all(::canPair) &&
            trimmed.none(::needsOldMode) && domainSetsOnly(root, trimmed)
        val next = if (!pairable) trimmed else trimmed.flatMap { element ->
            val rule = element as? JsonObject
            if (rule == null || "strategy" !in rule) listOf(element) else listOf(twin(rule), JsonObject(rule - "strategy"))
        }
        return JsonObject(root + ("dns" to JsonObject(dns + ("rules" to JsonArray(next)))))
    }

    /** No rule holds the DNS of [root] in the core's old mode: a condition on the query may be added. */
    fun newMode(root: JsonObject): Boolean {
        val rules = ((root["dns"] as? JsonObject)?.get("rules") as? JsonArray).orEmpty()
        return rules.none { it is JsonObject && "strategy" in it || needsOldMode(it) } && domainSetsOnly(root, rules)
    }

    /** True when [element] is the AAAA twin this pass put in front of [rule] (a runtime copy fed back in must not keep it). */
    fun isTwinOf(element: JsonElement, rule: JsonElement?): Boolean {
        val source = rule as? JsonObject ?: return false
        return element == twin(JsonObject(source + ("strategy" to JsonPrimitive(IPV4_ONLY))))
    }

    /**
     * Names of the VPN servers (and of direct connections by name) keep both families when the general strategy is IPv4 only:
     * that strategy speaks to the apps, and a server that has only an IPv6 address must still be found.
     */
    fun keepServerFamilies(root: JsonObject): JsonObject {
        if (strategy((root["dns"] as? JsonObject)?.get("strategy")) != IPV4_ONLY) return root
        val next = root.toMutableMap()
        for (key in listOf("outbounds", "endpoints")) (root[key] as? JsonArray)?.let { next[key] = withFamilies(it) }
        val dns = root.getValue("dns") as JsonObject
        (dns["servers"] as? JsonArray)?.let { next["dns"] = JsonObject(dns + ("servers" to withFamilies(it))) }
        (root["route"] as? JsonObject)?.let { route ->
            bothFamilies(route["default_domain_resolver"])?.let {
                next["route"] = JsonObject(route + ("default_domain_resolver" to it))
            }
        }
        return JsonObject(next)
    }

    private fun withFamilies(entries: JsonArray): JsonArray = JsonArray(
        entries.map { element ->
            val entry = element as? JsonObject ?: return@map element
            val resolver = bothFamilies(entry["domain_resolver"]) ?: return@map element
            JsonObject(entry + ("domain_resolver" to resolver))
        },
    )

    private fun bothFamilies(resolver: JsonElement?): JsonObject? = when (resolver) {
        is JsonPrimitive -> resolver.contentOrNull?.takeIf(String::isNotBlank)
            ?.let { JsonObject(mapOf("server" to JsonPrimitive(it), "strategy" to JsonPrimitive(PREFER_IPV4))) }
        is JsonObject -> resolver.takeIf { "strategy" !in it }
            ?.let { JsonObject(it + ("strategy" to JsonPrimitive(PREFER_IPV4))) }
        else -> null
    }

    private fun strategy(value: JsonElement?): String? =
        (value as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "as_is" }

    private fun canPair(rule: JsonObject): Boolean =
        strategy(rule["strategy"]).let { it == IPV4_ONLY || it == IPV6_ONLY } &&
            (rule.string("action") ?: "route") == "route" && "query_type" !in rule && "ip_version" !in rule

    /** «The other family does not exist»: an empty successful answer, exactly what the strategy gave. */
    private fun twin(rule: JsonObject): JsonObject {
        val family = JsonArray(listOf(JsonPrimitive(if (strategy(rule["strategy"]) == IPV6_ONLY) "A" else "AAAA")))
        val match = rule.filterKeys { it !in ACTION_KEYS }
        val condition: Map<String, JsonElement> = if (rule.string("type") == "logical" || "invert" in rule) {
            // Inside the rule the condition would be inverted too.
            mapOf(
                "type" to JsonPrimitive("logical"),
                "mode" to JsonPrimitive("and"),
                "rules" to JsonArray(listOf(JsonObject(mapOf("query_type" to family)), JsonObject(match))),
            )
        } else {
            match + ("query_type" to family)
        }
        return JsonObject(condition + mapOf("action" to JsonPrimitive("predefined"), "rcode" to JsonPrimitive("NOERROR")))
    }

    /** Matching a rule by the ADDRESSES of the answer without `match_response` lives in the old mode only. */
    private fun needsOldMode(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        return "rule_set_ip_cidr_accept_empty" in rule ||
            "match_response" !in rule && ("ip_cidr" in rule || "ip_is_private" in rule || "ip_accept_any" in rule) ||
            (rule["rules"] as? JsonArray).orEmpty().any(::needsOldMode)
    }

    /**
     * A rule set of addresses is refused by the new mode. What is inside a binary set cannot be read here, so a set that does not
     * say it holds names keeps the old mode.
     */
    private fun domainSetsOnly(root: JsonObject, rules: List<JsonElement>): Boolean {
        val inline = (((root["route"] as? JsonObject)?.get("rule_set") as? JsonArray).orEmpty())
            .filterIsInstance<JsonObject>()
            .filter { (it.string("type") ?: "inline") == "inline" }
            .associateBy { it.string("tag") }
        return ruleSets(rules).all { tag ->
            val set = inline[tag]
            if (set != null) (set["rules"] as? JsonArray).orEmpty().none(::hasAddresses)
            else tag.startsWith("geosite") || tag == "zapret-ru-domains"
        }
    }

    private fun hasAddresses(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        return "ip_cidr" in rule || (rule["rules"] as? JsonArray).orEmpty().any(::hasAddresses)
    }

    private fun ruleSets(rules: List<JsonElement>): List<String> = rules.filterIsInstance<JsonObject>().flatMap { rule ->
        val own = when (val sets = rule["rule_set"]) {
            is JsonArray -> sets.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(sets.contentOrNull)
            else -> emptyList()
        }
        own + (rule["rules"] as? JsonArray)?.let(::ruleSets).orEmpty()
    }
}
