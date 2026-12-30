package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The first bytes of a program travel in the request that opens a WebSocket line (`?ed=` of Xray), so a new connection needs one round trip less
 * (owner 2026-12-29: «ws нужен людям в плохих регионах… его надо ускорить»). Measured through the Windows program on 14 live entries, 2026-12-30:
 * 570-948 ms -> 434-677 ms.
 *
 * Only for the lines of our own service, whose servers are Xray and take it; a foreign server may answer 404. With it Xray cannot repeat a dial that
 * failed (the bytes are taken already), so the dial to such a server goes on for longer than five seconds (core patch 0075). Windows: `WsEarlyData`.
 */
internal object WsEarlyData {
    /** False turns it off as a whole. */
    const val ENABLED = true
    const val BYTES = 2560

    /** The limit of Xray for the whole start of a WebSocket line is 8 s. */
    const val CONNECT_TIMEOUT = "7500ms"

    private val WS = Regex("[?&]type=ws(?=[&#]|$)")
    private val PATH = Regex("[?&]path=[^&#]*")
    private val EARLY = Regex("(%3F|%26|[?&])ed(=|%3D)", RegexOption.IGNORE_CASE)

    fun apply(outbounds: JsonArray, ours: (String) -> Boolean): JsonArray {
        if (!ENABLED) return outbounds
        return JsonArray(
            outbounds.map { element ->
                val outbound = element as? JsonObject ?: return@map element
                val link = outbound.text("uri")
                if (outbound.text("type") != "vless" || link == null) return@map element
                val early = withEarlyData(link) ?: return@map element
                if (outbound.text("tag")?.let(ours) != true) return@map element
                JsonObject(mapOf("connect_timeout" to JsonPrimitive(CONNECT_TIMEOUT)) + outbound + ("uri" to JsonPrimitive(early)))
            },
        )
    }

    /** The link of a WebSocket line with early data in its path; null = nothing to change. */
    fun withEarlyData(link: String): String? {
        val query = link.indexOf('?')
        val end = link.indexOf('#').let { if (it < 0) link.length else it }
        if (query < 0 || query > end || WS.find(link.substring(query, end)) == null) return null
        val path = PATH.find(link.substring(0, end), query) ?: return link.substring(0, end) + "&path=%2F%3Fed%3D$BYTES" + link.substring(end)
        if (EARLY.containsMatchIn(path.value.substring(6))) return null
        val joint = if (path.value.contains("%3F", ignoreCase = true) || path.value.indexOf('?', 1) > 0) "%26" else "%3F"
        val at = path.range.last + 1
        return link.substring(0, at) + joint + "ed%3D$BYTES" + link.substring(at)
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
