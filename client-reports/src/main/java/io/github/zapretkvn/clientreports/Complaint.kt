package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/** What the person says is wrong with a line; the words are the owner's (2026-12-25). */
enum class ComplaintProblem(val code: String, val word: String) {
    NotWorking("not_working", "Не работает"),
    NotConnecting("not_connecting", "Не подключается"),
    Slow("slow", "Работает медленно"),
    Losing("losing", "Теряет соединение"),
    Resource("resource", "Не работает на определённых ресурсах"),
}

/** Only with [ComplaintProblem.Resource]. */
enum class ComplaintResource(val code: String, val word: String) {
    Youtube("youtube", "YouTube"),
    Telegram("telegram", "Telegram"),
    Ai("ai", "Искусственный интеллект"),
    Other("other", "Другое"),
}

/** One break of the person's own history as it goes with a complaint: no name of a server, a site or a program. */
data class ComplaintBreak(val atMillis: Long, val seconds: Int, val end: BreakEnd) {
    val valid: Boolean get() = atMillis > 0 && seconds in 5..86_400
}

/**
 * The person's own complaint about one of our lines. Contract `complaint` schema 1 (c_xfrbtpryge, 2026-12-25); with [breaks] it is
 * schema 2 (c_m0ioo1n8ee, live since 2027-01-01 00:08 MSK): the history the person sent by «Отправить в поддержку». [words] is only
 * what the person typed for «Другое», cleaned by [cleanWords]: a control or an invisible character makes the intake refuse the
 * whole batch. Kept on disk until it is sent. Same rules as Windows `Complaint.cs`.
 */
data class ComplaintRecord(
    val reportId: String,
    val line: ServerRef,
    override val observedAtMillis: Long,
    val problem: ComplaintProblem,
    val resource: ComplaintResource? = null,
    val words: String = "",
    /** Was the person connected through this very line at the minute of the complaint. */
    val connected: Boolean,
    /** The phone's own last measurements of the line, not older than an hour; null = none. */
    val pingMillis: Int? = null,
    val speedKbit: Int? = null,
    val keyFp: String = "",
    val networkType: String = "",
    val appVersion: String,
    /** The network of the minute of the complaint ([NetworkToken]); "" = not known. */
    val networkToken: String = "",
    /** The breaks of this line, newest first; null = not sent. */
    val breaks: List<ComplaintBreak>? = null,
    /** The pauses of 2 to 5 seconds of this line in 30 days; null = not known. */
    val shortPauses: Int? = null,
) : LineFactRecord {
    override val kind: String get() = KIND

    val valid: Boolean
        get() = ClientReportContract.isReportId(reportId) && (problem == ComplaintProblem.Resource) == (resource != null) &&
            (words.isEmpty() || resource == ComplaintResource.Other && words == cleanWords(words)) &&
            (pingMillis ?: 1) > 0 && (speedKbit ?: 1) > 0 && (networkType.isEmpty() || networkType in ClientReportContract.NETWORK_TYPES) &&
            (breaks == null || breaks.size <= MAX_BREAKS && breaks.all { it.valid }) && (shortPauses == null || breaks != null && shortPauses in 0..100_000)

    override fun json(installId: String, appName: String, platform: String, sentVia: String, clockOffsetMillis: Long): JsonObject = buildJsonObject {
        put("kind", KIND)
        put("schema", if (breaks == null) SCHEMA else SCHEMA_WITH_BREAKS)
        put("install_id", installId)
        put("report_id", reportId)
        put("app", buildJsonObject { put("name", appName); put("version", appVersion); put("platform", platform) })
        put("sent_via", sentVia)
        if (networkToken.isNotEmpty()) put("network_token", networkToken)
        put("complained_at", ClientReportJson.isoUtc(observedAtMillis + clockOffsetMillis))
        put("server_id", line.serverId)
        put("product", line.product)
        if (line.via.isNotEmpty()) put("via", line.via)
        put("problem", problem.code)
        resource?.let { put("resource", it.code) }
        if (words.isNotEmpty()) put("words", words)
        put("connected", connected)
        pingMillis?.let { put("ping_ms", it) }
        speedKbit?.let { put("speed_kbit", it) }
        if (keyFp.isNotEmpty()) put("key_fp", keyFp)
        if (networkType.isNotEmpty()) put("network_type", networkType)
        breaks?.let { all ->
            put("breaks", buildJsonArray { all.forEach { b -> add(buildJsonObject { put("at", ClientReportJson.isoUtc(b.atMillis + clockOffsetMillis)); put("s", b.seconds); put("end", b.end.code) }) } })
        }
        shortPauses?.let { put("short_30d", it) }
    }

    /** One row of the queue file. */
    fun stored(): String = buildJsonObject {
        put("id", reportId)
        put("server", line.serverId)
        put("product", line.product)
        put("via", line.via)
        put("at", observedAtMillis)
        put("problem", problem.code)
        resource?.let { put("resource", it.code) }
        put("words", words)
        put("connected", connected)
        pingMillis?.let { put("ping", it) }
        speedKbit?.let { put("speed", it) }
        put("key", keyFp)
        put("net", networkType)
        put("version", appVersion)
        put("token", networkToken)
        breaks?.let { all -> put("breaks", buildJsonArray { all.forEach { b -> add(buildJsonObject { put("at", b.atMillis); put("s", b.seconds); put("end", b.end.code) }) } }) }
        shortPauses?.let { put("short", it) }
    }.toString()

    companion object {
        const val KIND = "complaint"
        const val SCHEMA = 1
        const val SCHEMA_WITH_BREAKS = 2
        const val MAX_BREAKS = 50
        const val MAX_WORDS = 100

        /** One line of at most [MAX_WORDS] characters without control and invisible ones (the joiner of composed emoji too); "" = nothing was typed. */
        fun cleanWords(typed: String): String {
            val kept = StringBuilder()
            var i = 0
            while (i < typed.length) {
                val code = typed.codePointAt(i)
                i += Character.charCount(code)
                val type = Character.getType(code)
                when {
                    Character.isWhitespace(code) || Character.isSpaceChar(code) -> if (kept.isNotEmpty() && kept.last() != ' ') kept.append(' ')
                    ClientReportContract.isControlOrFormat(code) || !Character.isDefined(code) -> Unit
                    type == Character.SURROGATE.toInt() || type == Character.PRIVATE_USE.toInt() -> Unit
                    else -> kept.appendCodePoint(code)
                }
            }
            val points = kept.toString().trim().codePoints().limit(MAX_WORDS.toLong()).toArray()
            return String(points, 0, points.size).trim()
        }

        /** Anything unreadable is dropped: a broken row must not hold the queue. */
        fun restore(row: String): ComplaintRecord? = runCatching {
            val o = Json.parseToJsonElement(row) as JsonObject
            fun text(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            ComplaintRecord(
                reportId = text("id"),
                line = ServerRef(text("server"), text("product"), text("via")),
                observedAtMillis = (o["at"] as JsonPrimitive).longOrNull!!,
                problem = ComplaintProblem.entries.first { it.code == text("problem") },
                resource = ComplaintResource.entries.firstOrNull { it.code == text("resource") },
                words = text("words"),
                connected = (o["connected"] as JsonPrimitive).booleanOrNull!!,
                pingMillis = (o["ping"] as? JsonPrimitive)?.intOrNull,
                speedKbit = (o["speed"] as? JsonPrimitive)?.intOrNull,
                keyFp = text("key"),
                networkType = text("net"),
                appVersion = text("version"),
                networkToken = text("token").takeIf(ClientReportContract::isNetworkToken).orEmpty(),
                breaks = (o["breaks"] as? JsonArray)?.map { item ->
                    val b = item as JsonObject
                    ComplaintBreak((b["at"] as JsonPrimitive).longOrNull!!, (b["s"] as JsonPrimitive).intOrNull!!, BreakEnd.entries.first { it.code == (b["end"] as JsonPrimitive).content })
                },
                shortPauses = (o["short"] as? JsonPrimitive)?.intOrNull,
            )
        }.getOrNull()?.takeIf { it.valid }
    }
}

/** Where one complaint is now; what the person reads after the button. */
enum class ComplaintState { Sending, Accepted, Waiting, Refused }

/**
 * Complaints not taken by the intake yet, one JSON line each: a complaint made without a network must survive the end of the
 * program. The intake takes a record up to 7 days old; an older one is dropped here, with margin. Same as Windows `ComplaintQueue`.
 */
class ComplaintQueue(private val file: File) {
    @Synchronized
    fun add(record: ComplaintRecord) {
        if (record.valid) write((read() + record).takeLast(CAPACITY))
    }

    @Synchronized
    fun pending(nowMillis: Long): List<ComplaintRecord> {
        val all = read()
        val fresh = all.filter { nowMillis - it.observedAtMillis <= MAX_AGE_MILLIS }
        if (fresh.size != all.size) write(fresh)
        return fresh
    }

    @Synchronized
    fun remove(ids: Set<String>) = write(read().filterNot { it.reportId in ids })

    private fun read(): List<ComplaintRecord> =
        if (!file.isFile) emptyList() else runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull(ComplaintRecord::restore)

    private fun write(records: List<ComplaintRecord>) {
        if (records.isEmpty()) {
            file.delete()
            return
        }
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText(records.joinToString("\n", postfix = "\n") { it.stored() })
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    companion object {
        const val CAPACITY = 50
        const val MAX_AGE_MILLIS = 6L * 24 * 60 * 60 * 1000
    }
}
