package io.github.zapretkvn.android.vpn.runtime

import java.util.Locale

/**
 * Lines of the RUNNING session that the service has deleted since it started (vpnbot coordinator 2026-12-03: apps kept dialling deleted
 * lines, 11 fails and 0 successes). Filled when a failed line's subscription is fetched again (ServerSwitchCoordinator.refreshAfterFailure);
 * [FailoverPlanner] never picks them as a replacement. The next session starts from the fresh profile, so the set is cleared then.
 */
internal object RemovedLines {
    @Volatile
    var tags: Set<String> = emptySet()
        private set

    fun reset() {
        tags = emptySet()
    }

    fun add(removed: Set<String>) {
        if (removed.isNotEmpty()) tags = tags + removed
    }

    /** The proxy outbound tags of a profile JSON (what a session can dial). */
    fun outboundTags(json: String): Set<String> = runCatching {
        val root = io.github.zapretkvn.android.config.ParsedConfig.parse(json).root ?: return emptySet()
        (root["outbounds"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            .filter { (it["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.lowercase(Locale.ROOT) !in setOf("direct", "block", "dns", "selector", "urltest") }
            .mapNotNull { (it["tag"] as? kotlinx.serialization.json.JsonPrimitive)?.content }
            .toSet()
    }.getOrDefault(emptySet())
}
