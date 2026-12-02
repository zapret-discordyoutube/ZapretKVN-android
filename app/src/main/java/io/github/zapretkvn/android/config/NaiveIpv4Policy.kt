package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Owner decision 2026-11-29 (after the field log of «Hiphopa · Bebepf», Android 0.6.77): while a naive line is the active
 * server, apps get IPv4 answers only, the way Windows already runs (`dns.strategy ipv4_only`).
 *
 * Why: the naive entries answered CONNECT to an IPv6 literal with 200 and a close, and now with 403 (naive 1.8.0). In
 * that log 26 of 67 outbound connections of the row were IPv6 literals, exactly the 26 `ERR_TUNNEL_CONNECTION_FAILED`
 * (Google, Facebook, Cloudflare); IPv4 destinations of the same row worked (42 clean closes). An app that was given an
 * AAAA record dials it, the tunnel refuses, and the app does not fall back to the A record.
 *
 * The rule is a CAPABILITY, not a protocol constant (owner, same day: IPv6 is being fixed on the servers): a row that
 * carries IPv6 is listed by the service in the subscription header `zapret-row-caps` (base64 of
 * `{"schema":1,"rows":{"<public host>":{"v6":true}}}`, agreed with the dual-stack session 2026-11-29; the key is the
 * lower-case public host of the row, the only stable and unambiguous one) and keeps IPv6. Until the service publishes it
 * [ipv6Hosts] is empty, which means "no naive row carries IPv6". The user's own «Только IPv4» switch is separate and wins.
 */
internal object NaiveIpv4Policy {
    private const val NAIVE = "naive"
    private val GROUPS = setOf("selector", "urltest")
    private const val MAX_DEPTH = 4

    /**
     * True when the server that is selected at [selectorTag] (a selector group, or a plain outbound) is a naive line
     * whose public host is not listed as carrying IPv6. [selectorTag] null or unknown: false, nothing is forced.
     */
    fun forced(root: JsonObject?, selectorTag: String?, ipv6Hosts: Set<String> = emptySet()): Boolean {
        val outbound = concrete(root, selectorTag) ?: return false
        return forcedFor(outbound.string("type"), outbound.string("server"), ipv6Hosts)
    }

    /** Tags of the plain naive outbounds of [root] that force IPv4 answers (for the slots, which look at many servers at once). */
    fun forcedTags(root: JsonObject?, ipv6Hosts: Set<String> = emptySet()): Set<String> =
        (root?.get("outbounds") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filter { forcedFor(it.string("type"), it.string("server"), ipv6Hosts) }
            .mapNotNullTo(mutableSetOf()) { it.string("tag") }

    /** The decision for one resolved outbound; also used after a server switch, when the new tag is known. */
    fun forcedFor(outboundType: String?, publicHost: String?, ipv6Hosts: Set<String> = emptySet()): Boolean =
        outboundType == NAIVE && publicHost?.trim()?.lowercase() !in ipv6Hosts

    /** The outbound behind [tag]: a group is followed through its default, else its first member, a few levels deep. */
    fun concrete(root: JsonObject?, tag: String?): JsonObject? {
        if (root == null || tag == null) return null
        val outbounds = (root["outbounds"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        var current = outbounds.firstOrNull { it.string("tag") == tag } ?: return null
        repeat(MAX_DEPTH) {
            if (current.string("type") !in GROUPS) return current
            val members = (current["outbounds"] as? JsonArray).orEmpty().mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            val next = (current.string("default")?.takeIf { it in members } ?: members.firstOrNull()) ?: return null
            current = outbounds.firstOrNull { it.string("tag") == next } ?: return null
        }
        return current.takeIf { it.string("type") !in GROUPS }
    }
}
