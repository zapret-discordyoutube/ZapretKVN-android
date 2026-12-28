package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.profiles.NaiveKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The runtime copy of a NaiveProxy outbound (owner 2026-12-22: «полноценная поддержка naive»). The core puts `username` and
 * `password` into the client's proxy URL as they are, so here they become percent-encoded (the client decodes them): a password with
 * «@», «:» or «/» works. A profile written by hand for sing-box carries `tls` (sing-box requires it there); the stock client owns TLS
 * and the core refuses the field, so a plain one is dropped and one the client cannot honour is refused by [NaiveKey.fromSingBox].
 * A line whose exit takes UDP apart (the word of the service, [io.github.zapretkvn.android.engines.failover.LineScopes.takesPackets]) gets
 * `udp_over_tcp` here; every other line refuses packets at once. The path of the client goes into this copy only. A copy that already has it is returned as it is, so nothing is encoded twice.
 */
internal object NaiveRuntimeOutbound {
    private const val PATH_FIELD = "executable_path"
    private val UDP_OVER_TCP = JsonObject(mapOf("enabled" to JsonPrimitive(true), "version" to JsonPrimitive(2)))
    private val OWNED_BY_THE_CLIENT = setOf("tls", "quic", "udp_over_tcp", "extra_headers")

    /** Throws [io.github.zapretkvn.android.profiles.NaiveKeyException] with the reason when the stock client cannot run this server. */
    fun of(outbound: JsonObject, clientPath: String, takesPackets: Boolean = false): JsonObject {
        val path = JsonPrimitive(clientPath)
        return if (outbound[PATH_FIELD] == path) outbound else JsonObject(forTheCore(outbound) + (if (takesPackets) mapOf("udp_over_tcp" to UDP_OVER_TCP) else emptyMap()) + (PATH_FIELD to path))
    }

    /**
     * The whole profile as the core will see it, for the core's own check of a profile being saved: without it a hand-written profile
     * with `tls` was refused before it could ever run. Null when the profile has no NaiveProxy server and is checked as it is.
     */
    fun checkedCopy(root: JsonObject): JsonObject? {
        val outbounds = root["outbounds"] as? JsonArray ?: return null
        if (outbounds.none(::isNaive)) return null
        return JsonObject(root + ("outbounds" to JsonArray(outbounds.map { if (isNaive(it)) JsonObject(forTheCore(it as JsonObject)) else it })))
    }

    private fun isNaive(element: JsonElement): Boolean =
        ((element as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "naive"

    private fun forTheCore(outbound: JsonObject): Map<String, JsonElement> {
        val key = NaiveKey.fromSingBox(outbound)
        return outbound.filterKeys { it !in OWNED_BY_THE_CLIENT } + mapOf(
            "server" to JsonPrimitive(key.host),
            "server_port" to JsonPrimitive(key.port),
            "username" to JsonPrimitive(NaiveKey.encode(key.clientId)),
            "password" to JsonPrimitive(NaiveKey.encode(key.secret)),
        )
    }
}
