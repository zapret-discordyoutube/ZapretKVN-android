package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.config.JsonConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * One row of a subscription the core cannot build (a REALITY key that is not a key, an unknown fingerprint, a broken UUID) made it
 * refuse the whole profile, so the subscription could be neither added nor refreshed. The core names the place it stopped at; that
 * server is left out and the rest is checked again. Windows does the same at the start (`XrayControl.AfterRefusal`), where a list
 * with such rows kept every server from connecting (intake 2026-12-25).
 */
internal object RefusedServers {
    /** A list with more broken rows than this is refused as before: every round is a full check by the core. */
    const val MAX = 64

    /** [servers] without the one at [index] of `outbounds` in [json] (and its exact copies); null when that place is not one of them or nobody is left. */
    fun without(servers: List<ManagedServer>, json: String, index: Int): List<ManagedServer>? {
        val outbounds = (JsonConfig.parse(json) as? JsonObject)?.get("outbounds") as? JsonArray ?: return null
        val refused = (outbounds.getOrNull(index) as? JsonObject)?.withoutTag() ?: return null
        val left = servers.filterNot { it.outbound.withoutTag() == refused }
        return left.takeIf { it.isNotEmpty() && it.size < servers.size }
    }

    fun warning(dropped: List<ManagedServer>): String =
        "Пропущено серверов, которые не принимает ядро: ${dropped.size} (например, «${dropped.first().displayName}»)."

    private fun JsonObject.withoutTag(): JsonObject = JsonObject(filterKeys { it != "tag" })
}
