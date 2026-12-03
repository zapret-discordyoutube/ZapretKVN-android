package io.github.zapretkvn.android.config

import io.github.zapretkvn.clientreports.ServerRef
import kotlinx.serialization.json.JsonObject

/**
 * «Адреса для приложений» (owner via main 2026-12-03, V6; the same rule as Windows `ConnectionService.AppsIpv4For`): what apps are told
 * for the selected server. "auto" follows the server's row (`zapret-row-caps`): IPv6 only where the row carries it; "v4" = IPv4 only;
 * "dual" = IPv4 and IPv6. An explicit choice always wins. IPv4 only means no AAAA answers AND public IPv6 refused at once in the core.
 */
internal object AppsFamilyPolicy {
    fun ipv4For(family: String, rowHasIpv6: Boolean): Boolean = when (family) {
        "v4" -> true
        "dual" -> false
        else -> !rowHasIpv6
    }

    /**
     * Whether the row of the server selected at [selectorTag] carries IPv6: the concrete outbound behind the tag ([NaiveIpv4Policy.concrete]),
     * its catalogue server ([serverIdOf], from `zapret-server-ids`) and the row header ([rowHasIpv6]). Any link missing: false (IPv4 only).
     */
    fun rowHasIpv6(
        root: JsonObject?,
        selectorTag: String?,
        serverIdOf: (tag: String, outboundType: String?) -> ServerRef?,
        rowHasIpv6: (serverId: String) -> Boolean,
    ): Boolean {
        val outbound = NaiveIpv4Policy.concrete(root, selectorTag) ?: return false
        val tag = outbound.string("tag") ?: return false
        val ref = serverIdOf(tag, outbound.string("type")) ?: return false
        return rowHasIpv6(ref.serverId)
    }
}
