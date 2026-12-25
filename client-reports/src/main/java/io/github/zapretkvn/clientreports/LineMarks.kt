package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What the service itself says about one of its lines (owner 2026-12-25: every trouble has its own mark), the worst first.
 * The app draws no mark from its own measurements. Same words as Windows `Kvn.Services.Reports.LineMark`.
 */
enum class LineMark(val code: String, val word: String, val known: String) {
    Down("down", "Не работает", "сервер не работает"),
    Slow("slow", "Замедлен", "сервер замедлен"),
    Loses("loses", "Теряет пакеты", "сервер теряет пакеты"),
}

/** The marks of one line; an empty list is «Хорошо». [checkedAtMillis]: when the service last confirmed them. */
data class LineState(val marks: List<LineMark>, val checkedAtMillis: Long)

/**
 * The copy of `GET /v1/lines` of the report intake (contract of c_xfrbtpryge, 2026-12-25): `{"v":1,"lines":[{"server_id",
 * "product","via"?,"marks":[…]}]}`. Asked only while the server list is on the screen, with `If-None-Match`. Nothing about the
 * person is sent. A line the answer does not name, and every line after [STALE_MILLIS] without an answer, has no mark at all: an
 * old trouble is never shown as today's.
 */
class LineMarksBook {
    private var lines: Map<ServerRef, List<LineMark>> = emptyMap()
    private var checkedAt = 0L

    /** For `If-None-Match`; null = ask for the whole answer. */
    var etag: String? = null
        private set

    /** One answer; [status] null = nobody answered. True when what the list shows may have changed. */
    @Synchronized
    fun onReply(status: Int?, body: String?, newEtag: String?, nowMillis: Long): Boolean {
        when (status) {
            200 -> {
                lines = parse(body) ?: return false
                checkedAt = nowMillis
                etag = newEtag?.takeIf(String::isNotBlank)
                return true
            }
            304 -> {
                if (checkedAt == 0L) {
                    etag = null
                    return false
                }
                checkedAt = nowMillis
                return true
            }
            // The service does not know now: a kept etag would bring a 304 with nothing to show.
            503 -> {
                val had = lines.isNotEmpty()
                lines = emptyMap()
                checkedAt = 0L
                etag = null
                return had
            }
            else -> return false
        }
    }

    /** null = nothing is said about this line now. */
    @Synchronized
    fun stateOf(line: ServerRef, nowMillis: Long): LineState? =
        if (checkedAt == 0L || nowMillis - checkedAt > STALE_MILLIS) null else lines[line]?.let { LineState(it, checkedAt) }

    companion object {
        const val PATH = "/v1/lines"
        const val STALE_MILLIS = 30 * 60_000L

        /** How long the copy is good enough while the list stays on the screen: 10 minutes, plus up to 5 so that phones do not ask together. */
        const val ASK_AGAIN_MILLIS = 10 * 60_000L
        const val ASK_SPREAD_MILLIS = 5 * 60_000L
        const val MAX_BYTES = 512 * 1024

        /** null = not this contract; a malformed line and an unknown mark are skipped. */
        fun parse(body: String?): Map<ServerRef, List<LineMark>>? {
            val root = runCatching { Json.parseToJsonElement(body.orEmpty()) as? JsonObject }.getOrNull() ?: return null
            val list = root["lines"] as? JsonArray ?: return null
            if ((root["v"] as? JsonPrimitive)?.contentOrNull != "1") return null
            val result = LinkedHashMap<ServerRef, List<LineMark>>()
            for (entry in list) {
                val fields = entry as? JsonObject ?: continue
                val id = fields.text("server_id")?.takeIf(ClientReportContract::isServerId) ?: continue
                val product = fields.text("product")?.takeIf(ClientReportContract::isProduct) ?: continue
                val via = fields.text("via").orEmpty()
                if (via.isNotEmpty() && !ClientReportContract.isRelayKey(via)) continue
                val marks = fields["marks"] as? JsonArray ?: continue
                val codes = marks.mapNotNull { (it as? JsonPrimitive)?.takeIf { mark -> mark.isString }?.content }
                result[ServerRef(id, product, via)] = LineMark.entries.filter { it.code in codes }
            }
            return result
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
