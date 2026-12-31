package io.github.zapretkvn.android.config

import io.github.zapretkvn.clientreports.ServerRef
import kotlinx.serialization.json.JsonObject

/**
 * «Адреса для приложений» (owner via main 2026-12-03, V6; the same rule as Windows `ConnectionService.AppsIpv4For`): what apps are told
 * for the selected server. "auto" follows the server's row (`zapret-row-caps`): IPv6 only where the row carries it; "v4" = IPv4 only;
 * "dual" = IPv4 and IPv6. An explicit choice always wins. IPv4 only means no AAAA answers AND public IPv6 refused at once in the core.
 *
 * "auto" also needs IPv6 on the device's own network ([uplinkIpv6]), 2026-12-20: a row with IPv6 on a network without it handed apps
 * AAAA answers and an IPv6 route into the TUN, so a site the rules send DIRECT (Yandex) was dialled over IPv6 by the direct outbound,
 * failed with «unreachable network» after the TUN had already accepted the connection, and the browser showed ERR_CONNECTION_RESET
 * without falling back to IPv4 (Windows diagnostics KVN-93DA-7F5C-6A5F: 38 such direct IPv6 dial errors). Same rule as Windows.
 */
internal object AppsFamilyPolicy {
    fun ipv4For(family: String, rowHasIpv6: Boolean, uplinkIpv6: Boolean): Boolean = when (family) {
        "v4" -> true
        "dual" -> false
        else -> !(rowHasIpv6 && uplinkIpv6)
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
        io.github.zapretkvn.android.diagnostics.VpnTestHooks.rowIpv6()?.let { return it(tag) }
        val ref = serverIdOf(tag, outbound.string("type")) ?: return false
        return rowHasIpv6(ref.serverId)
    }
}
