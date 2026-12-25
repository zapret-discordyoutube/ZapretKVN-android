package io.github.zapretkvn.clientreports

import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What the service itself says about one of its lines (owner 2026-12-25: every trouble has its own mark). The app draws no mark from its
 * own measurements. The words come with the answer (`words`, since 2026-12-25), ours are the spare ones; [known] stands in «Мы уже знаем: …».
 * Same rules as Windows `Kvn.Services.Reports.LineMark`.
 */
data class LineMark(val code: String, val word: String, val known: String = word.lowercase()) {
    companion object {
        val Down = LineMark("down", "Не работает", "сервер не работает")
        val Slow = LineMark("slow", "Замедлен", "сервер замедлен")
        val Loses = LineMark("loses", "Теряет пакеты", "сервер теряет пакеты")
        private val OURS = listOf(Down, Slow, Loses)

        /** The mark of [code] with the word of the service, else with ours; null = nobody has a word for it, nothing is shown. */
        fun of(code: String, said: String?): LineMark? {
            val ours = OURS.firstOrNull { it.code == code }
            val word = said?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 && it.none { c -> c.isISOControl() } } ?: return ours
            return if (word == ours?.word) ours else LineMark(code, word)
        }
    }
}

/** The marks of one line; an empty list is «Хорошо». [checkedAtMillis]: when the service last confirmed them. */
data class LineState(val marks: List<LineMark>, val checkedAtMillis: Long) {
    /** The service was not reached for a while: the screen says from when the marks are («данные от 18:40»). */
    fun old(nowMillis: Long): Boolean = nowMillis - checkedAtMillis > LineMarksBook.FRESH_MILLIS
}

/**
 * The copy of `GET /v1/lines` of the report intake (contract of c_xfrbtpryge, 2026-12-25): `{"v":1,"lines":[{"server_id",
 * "product","via"?,"marks":[…]}]}`. Asked only while the server list is on the screen, with `If-None-Match`. Nothing about the
 * person is sent. A line the answer does not name has no mark. Without an answer the last marks stay for a day and say from when they
 * are (owner 2026-12-25), also after a restart: they are kept in [file].
 */
class LineMarksBook(private val file: File? = null) {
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
                keep(body)
                return true
            }
            304 -> {
                if (checkedAt == 0L) {
                    etag = null
                    return false
                }
                checkedAt = nowMillis
                keep(null)
                return true
            }
            // The service does not know now: a kept etag would bring a 304 with nothing to show.
            503 -> {
                val had = lines.isNotEmpty()
                lines = emptyMap()
                checkedAt = 0L
                etag = null
                runCatching { file?.delete() }
                return had
            }
            else -> return false
        }
    }

    /**
     * The public copy beside the feed of names ([COPIES]), read when no name of the intake answered: `{"v":1,"at":"…Z","gz":"…"}`, inside
     * [gz] the very body of `/v1/lines`. True when it is newer than what we have. An answer of the intake itself always wins over it.
     */
    @Synchronized
    fun onCopy(text: String?, nowMillis: Long): Boolean {
        val (at, body) = readCopy(text) ?: return false
        if (at <= checkedAt || nowMillis - at > STALE_MILLIS) return false
        lines = parse(body) ?: return false
        checkedAt = minOf(at, nowMillis)
        etag = null
        keep(body)
        return true
    }

    /** null = nothing is said about this line now. */
    @Synchronized
    fun stateOf(line: ServerRef, nowMillis: Long): LineState? =
        if (checkedAt == 0L || nowMillis - checkedAt > STALE_MILLIS) null else lines[line]?.let { LineState(it, checkedAt) }

    private var kept: String? = null

    /** [body] null = the same marks were confirmed. */
    private fun keep(body: String?) {
        val target = file ?: return
        val text = (body ?: kept) ?: return
        kept = text
        runCatching {
            target.parentFile?.mkdirs()
            val temp = File(target.path + ".tmp")
            temp.writeText(buildJsonObject { put("at", checkedAt); etag?.let { put("etag", it) }; put("body", text) }.toString())
            if (!temp.renameTo(target)) {
                target.delete()
                temp.renameTo(target)
            }
        }
    }

    /** The marks of the last run; read once, away from the window thread. True when there is something to show. */
    @Synchronized
    fun restore(): Boolean {
        if (checkedAt != 0L) return false
        runCatching {
            val root = Json.parseToJsonElement(file?.takeIf { it.isFile }?.readText() ?: return false) as JsonObject
            val body = root.text("body")
            lines = parse(body) ?: return false
            checkedAt = (root["at"] as JsonPrimitive).longOrNull ?: return false
            etag = root.text("etag")
            kept = body
        }
        return checkedAt != 0L
    }

    companion object {
        const val PATH = "/v1/lines"

        /** Marks older than this are not shown at all. */
        const val STALE_MILLIS = 24 * 60 * 60_000L

        /** Up to this age the marks are today's and need no word about their time. */
        const val FRESH_MILLIS = 30 * 60_000L

        /** The same marks beside the feed of names (c_xfrbtpryge, 2026-12-25): the gist, then the entry page on Google. */
        val COPIES = listOf(
            "https://gist.githubusercontent.com/fuckyourkn/ecb9b6a03f53bddcdd47023ebc12d4f9/raw/lines.json",
            IngestHosts.FEEDS.first().replace("format=json", "format=lines"),
        )

        /** How long the copy is good enough while the list stays on the screen: 10 minutes, plus up to 5 so that phones do not ask together. */
        const val ASK_AGAIN_MILLIS = 10 * 60_000L
        const val ASK_SPREAD_MILLIS = 5 * 60_000L
        const val MAX_BYTES = 512 * 1024

        /** null = not this contract; a malformed line and an unknown mark are skipped. */
        fun parse(body: String?): Map<ServerRef, List<LineMark>>? {
            val root = runCatching { Json.parseToJsonElement(body.orEmpty()) as? JsonObject }.getOrNull() ?: return null
            val list = root["lines"] as? JsonArray ?: return null
            if ((root["v"] as? JsonPrimitive)?.contentOrNull != "1") return null
            val words = root["words"] as? JsonObject
            fun mark(code: String) = LineMark.of(code, (words?.get(code) as? JsonObject)?.text("ru"))
            val result = LinkedHashMap<ServerRef, List<LineMark>>()
            for (entry in list) {
                val fields = entry as? JsonObject ?: continue
                val id = fields.text("server_id")?.takeIf(ClientReportContract::isServerId) ?: continue
                val product = fields.text("product")?.takeIf(ClientReportContract::isProduct) ?: continue
                val via = fields.text("via").orEmpty()
                if (via.isNotEmpty() && !ClientReportContract.isRelayKey(via)) continue
                val marks = fields["marks"] as? JsonArray ?: continue
                val codes = marks.mapNotNull { (it as? JsonPrimitive)?.takeIf { mark -> mark.isString }?.content }
                // The service sorts them, the worst first.
                result[ServerRef(id, product, via)] = codes.distinct().mapNotNull(::mark)
            }
            return result
        }

        /** When the copy was last true, and the body of `/v1/lines`; null = not this contract (the entry page may answer with its HTML). */
        fun readCopy(text: String?): Pair<Long, String>? = runCatching {
            val root = Json.parseToJsonElement(text.orEmpty()) as JsonObject
            require((root["v"] as JsonPrimitive).contentOrNull == "1")
            val body = GZIPInputStream(ByteArrayInputStream(Base64.getDecoder().decode(root.text("gz")))).use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    require(out.size() <= MAX_BYTES)
                }
                out.toByteArray().toString(Charsets.UTF_8)
            }
            Instant.parse(root.text("at")).toEpochMilli() to body
        }.getOrNull()

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
