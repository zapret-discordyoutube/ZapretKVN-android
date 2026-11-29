package io.github.zapretkvn.android.diagnostics.pathtest

import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.diagnostics.ServerAddressRedactor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Which hosts the path test measures. By default ONE server: the selected server of the active profile (the project's probe
 * rule: by a button, one server at a time; a pack of probes to different servers would show the whole subscription list to
 * the provider's equipment). All saved servers only on an explicit tick: deduplicated by host:port, naive first (they
 * have the real-client step), capped. The control host is not a saved server: it is one of the app's own health
 * endpoints, a host that answers everywhere.
 */
internal object PathTestTargets {
    const val MAX_SERVERS = 6

    /** A saved profile: stable id and its sing-box style JSON. */
    data class Source(val profileId: String, val rawJson: String)

    fun from(
        sources: List<Source>,
        controlHost: String,
        controlPort: Int = 443,
        max: Int = MAX_SERVERS,
        activeProfileId: String? = null,
        allServers: Boolean = false,
    ): List<PathTarget> {
        val seen = LinkedHashSet<String>()
        val found = mutableListOf<PathTarget>()
        val control = PathTarget("ep-control", controlHost, controlPort, control = true, kind = "control")
        if (!allServers) {
            val source = sources.firstOrNull { it.profileId == activeProfileId } ?: sources.firstOrNull() ?: return listOf(control)
            return listOf(control) + listOfNotNull(selectedServer(source))
        }
        for (source in sources) {
            val outbounds = (ParsedConfig.parse(source.rawJson).root?.get("outbounds") as? JsonArray).orEmpty()
            for (element in outbounds) {
                val outbound = element as? JsonObject ?: continue
                val tag = (outbound["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
                val host = (outbound["server"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                val port = (outbound["server_port"] as? JsonPrimitive)?.intOrNull ?: 443
                val kind = (outbound["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (!seen.add("${host.lowercase()}:$port")) continue
                found += PathTarget(ServerAddressRedactor.serverRef(source.profileId, tag), host, port, kind = kind)
            }
        }
        val chosen = found.sortedBy { if (it.kind == "naive") 0 else 1 }.take(max)
        return listOf(control) + chosen
    }

    /** The selector's default tag, else the first naive server, else the first server with an address. */
    private fun selectedServer(source: Source): PathTarget? {
        val outbounds = (ParsedConfig.parse(source.rawJson).root?.get("outbounds") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        fun text(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
        val selectedTag = outbounds.firstOrNull { text(it, "type") == "selector" }?.let { text(it, "default") }
        val servers = outbounds.filter { !text(it, "server").isNullOrBlank() && !text(it, "tag").isNullOrBlank() }
        val pick = servers.firstOrNull { text(it, "tag") == selectedTag }
            ?: servers.firstOrNull { text(it, "type") == "naive" }
            ?: servers.firstOrNull()
            ?: return null
        val tag = text(pick, "tag")!!
        val port = (pick["server_port"] as? JsonPrimitive)?.intOrNull ?: 443
        return PathTarget(ServerAddressRedactor.serverRef(source.profileId, tag), text(pick, "server")!!, port, kind = text(pick, "type").orEmpty())
    }
}
