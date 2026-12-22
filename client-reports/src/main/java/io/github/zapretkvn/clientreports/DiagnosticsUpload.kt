package io.github.zapretkvn.clientreports

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * One button sends the app's diagnostics to the server, automatic triggers send a cleaned summary, and the install's short code is shown everywhere (owner 2026-12-07 17:41-17:42).
 * The contract is zapret-kvn/next docs/design/diagnostics-upload.md, agreed with the report intake (vpnbot); the Windows app does the same (DiagnosticsUpload.cs).
 * POST /v1/diagnostics, gzip JSON parts of at most 256 KB, 4 MB per upload, live tail for 10 minutes after the button; automatic uploads carry the compacted journal of the run (contract v2,
 * owner 2026-12-21 «более полные логи»), once per trigger per 6 h. Only JDK and kotlinx-json: the network belongs to [send] (the app's ClientReporter route).
 */
class DiagnosticsUpload(
    private val send: (ByteArray) -> Triple<Int?, String, Int?>,
    private val installId: () -> String,
    platform: String,
    version: String,
    channel: String,
    private val stateFile: File,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val app = buildJsonObject { put("platform", platform); put("version", version); put("channel", channel) }

    val code: String get() = shortCode(installId())

    fun part(uploadId: String, part: Int, parts: Int, final: Boolean, trigger: String, summary: JsonObject?, logText: String): JsonObject = buildJsonObject {
        put("schema", 1); put("install_id", installId()); put("upload_id", uploadId); put("part", part); put("parts", parts); put("final", final); put("trigger", trigger)
        put("app", app); put("created", Instant.ofEpochMilli(now()).truncatedTo(ChronoUnit.SECONDS).toString()); put("summary", summary ?: JsonNull); put("log", logText)
    }

    data class Result(val sent: Boolean, val code: String, val message: String, val uploadId: String, val parts: Int)

    /** The button: summary and journal tail as parts 1..M (the live tail, when [liveLines] is given, follows as parts M+1.. on the caller's schedule through [sendLive]). */
    fun sendButton(summary: JsonObject, logTail: List<String>, live: Boolean): Result {
        if (!enabled) return Result(false, code, "Отправка диагностики ещё не включена на сервере", "", 0)
        if (!allow("button", MAX_BUTTON_PER_DAY)) return Result(false, code, "Сегодня диагностика уже отправлялась пять раз: следующая отправка завтра", "", 0)
        val uploadId = newId(); val chunks = chunks(logTail, BUTTON_TAIL_BYTES); var shownCode = code
        chunks.forEachIndexed { i, chunk ->
            val last = i == chunks.lastIndex && !live
            val r = sendPart(part(uploadId, i + 1, if (live) 0 else chunks.size, last, "button", if (i == 0) summary else null, chunk))
            r.second?.let { return Result(false, shownCode, it, uploadId, i) }
            if (r.first.isNotEmpty()) shownCode = r.first
        }
        note("button")
        usedBytes = chunks.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
        return Result(true, shownCode, "Диагностика отправлена · $shownCode", uploadId, chunks.size)
    }

    /** One step of the live tail: the new lines as the next part(s) of the same upload; null when sent, else the reason it stopped. */
    fun sendLive(uploadId: String, nextPart: Int, lines: List<String>, final: Boolean): Triple<Int, String?, Boolean> {
        // the intake counts the whole upload, tail included (4 MB): the tail uses what the press left, and its last part closes the upload when it is full
        val room = (MAX_UPLOAD_BYTES - 64 * 1024 - usedBytes).coerceAtLeast(0)
        val text = chunks(lines, room.coerceAtMost(1_000_000).toInt()).first(); val size = text.toByteArray(Charsets.UTF_8).size.toLong(); usedBytes += size
        val wanted = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1L }
        val full = size < wanted || room - size <= 16 * 1024
        val r = sendPart(part(uploadId, nextPart, 0, final || full, "live", null, text))
        lastLive = "part=$nextPart final=${final || full} error=${r.second}"
        return Triple(nextPart + 1, r.second, final || full)
    }
    @Volatile private var usedBytes = 0L

    /**
     * An automatic trigger: the summary and the compacted [journal] of the run (contract v2, the intake takes it since 2026-12-21), at most
     * once per trigger per 6 h and [MAX_AUTOMATIC_PER_DAY] a day; without a journal only the cleaned summary.
     */
    fun sendAutomatic(trigger: String, summary: JsonObject, journal: List<String>? = null): Result {
        if (!enabled) return Result(false, code, "off", "", 0)
        if (!allow(trigger, 1, AUTOMATIC_EVERY_MILLIS)) return Result(false, code, "already sent for this trigger", "", 0)
        if (automaticToday() >= MAX_AUTOMATIC_PER_DAY) return Result(false, code, "eight automatic uploads today already", "", 0)
        if (!journal.isNullOrEmpty()) {
            val id = newId()
            val chunks = chunks(journal, AUTOMATIC_JOURNAL_BYTES)
            var shown = code
            chunks.forEachIndexed { i, chunk ->
                val r = sendPart(part(id, i + 1, chunks.size, i == chunks.lastIndex, trigger, if (i == 0) summary else null, chunk))
                r.second?.let { return Result(false, shown, it, id, i) }
                if (r.first.isNotEmpty()) shown = r.first
            }
            note(trigger)
            return Result(true, shown, "sent", id, chunks.size)
        }
        val cleaned = clean(summary) as JsonObject
        if (carriesRaw(cleaned.toString())) return Result(false, code, "summary still carries an address", "", 0)
        val uploadId = newId(); val r = sendPart(part(uploadId, 1, 1, true, trigger, cleaned, ""))
        r.second?.let { return Result(false, code, it, uploadId, 0) }
        note(trigger); return Result(true, r.first.ifEmpty { code }, "sent", uploadId, 1)
    }

    private fun sendPart(part: JsonObject): Pair<String, String?> {
        var body = gzip(part)
        if (body.size > MAX_PART_GZIP_BYTES) {
            val text = (part["log"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            body = gzip(JsonObject(part + ("log" to JsonPrimitive(text.substring(text.length / 2)))))
            if (body.size > MAX_PART_GZIP_BYTES) return "" to "часть диагностики слишком большая"
        }
        val (status, reply, retry) = send(body)
        return when {
            status == null -> "" to "сервер диагностики не ответил"
            status == 429 -> "" to ("сервер просит подождать" + (retry?.takeIf { it > 0 }?.let { " $it с" } ?: ""))
            status == 400 || status == 413 -> "" to "сервер не принял диагностику (HTTP $status)"
            status != 200 && status != 202 -> "" to "HTTP $status"
            else -> (runCatching { Json.parseToJsonElement(reply).jsonObject["code"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()) to null
        }
    }

    // ---- the client-side limits (the intake enforces them too) ----
    @Synchronized
    private fun readState(): MutableMap<String, MutableList<Long>> = runCatching {
        Json.parseToJsonElement(stateFile.readText()).jsonObject.mapValues { (_, v) -> (v as JsonArray).mapNotNull { it.jsonPrimitive.longOrNull }.toMutableList() }.toMutableMap()
    }.getOrElse { mutableMapOf() }

    @Synchronized
    private fun allow(trigger: String, times: Int, windowMillis: Long = DAY_MILLIS): Boolean {
        val cutoff = now() - windowMillis
        return (readState()[trigger] ?: emptyList()).count { it >= cutoff } < times
    }

    @Synchronized
    private fun automaticToday(): Int {
        val cutoff = now() - DAY_MILLIS
        return readState().filterKeys { it != "button" && it != "live" }.values.sumOf { at -> at.count { it >= cutoff } }
    }

    @Synchronized
    private fun note(trigger: String) {
        val cutoff = now() - DAY_MILLIS; val st = readState()
        st[trigger] = ((st[trigger] ?: mutableListOf()).filter { it >= cutoff } + now()).toMutableList()
        runCatching { stateFile.parentFile?.mkdirs(); stateFile.writeText(JsonObject(st.mapValues { (_, v) -> JsonArray(v.map(::JsonPrimitive)) }).toString()) }
    }

    companion object {
        const val MAX_PART_GZIP_BYTES = 256 * 1024
        const val MAX_UPLOAD_BYTES = 4 * 1024 * 1024
        const val MAX_BUTTON_PER_DAY = 5
        /** The journal a press sends at once (about 1.25 MB of the newest lines), so the live tail fits the 4 MB of the upload and the intake's day budget (m0ioo 2026-12-07). */
        const val BUTTON_TAIL_BYTES = 1_250_000
        const val LIVE_FOR_MILLIS = 10 * 60 * 1000L
        const val LIVE_EVERY_MILLIS = 30 * 1000L
        const val DAY_MILLIS = 24 * 60 * 60 * 1000L
        const val AUTOMATIC_EVERY_MILLIS = 6 * 60 * 60 * 1000L
        const val MAX_AUTOMATIC_PER_DAY = 8
        /** The compacted journal an automatic upload carries at most (a phone pays for its traffic: about 150 KB on the wire). */
        const val AUTOMATIC_JOURNAL_BYTES = 1_250_000

        /** How long the live tail runs; only the whole-cycle device test shortens it (DiagnosticsUploadLiveTest), so its closing part (final=true) is seen. */
        @Volatile var liveForMillis: Long = LIVE_FOR_MILLIS
        /** The outcome of the latest live part («part=N final=… error=…»), for that test and nothing else. */
        @Volatile var lastLive: String? = null

        /** On since the intake answers 202 on /v1/diagnostics (2026-12-07 19:12 MSK); the JVM property `zapret.kvn.diag_upload=0` turns it off (tests, the instrumentation runner). */
        @Volatile var enabled: Boolean = System.getProperty("zapret.kvn.diag_upload") != "0"

        /** «KVN-3F9A-C21B-7E04»: the first 12 hex of the install id in groups of four. */
        fun shortCode(installId: String): String {
            if (installId.length < 12) return "KVN-????-????-????"
            val h = installId.substring(0, 12).uppercase(); return "KVN-${h.substring(0, 4)}-${h.substring(4, 8)}-${h.substring(8, 12)}"
        }

        // the intake's rules for automatic parts (the same strings as the Windows app, checked against the intake's list on 2026-12-07)
        private val IPV4 = Regex("""(?<![\d.])(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}(?![\d.])""")
        private val IPV4_LIKE = Regex("""(?<!\d)\d{1,3}[._-]\d{1,3}[._-]\d{1,3}[._-]\d{1,3}(?!\d)""")
        private val IPV6 = Regex("""(?i)(?<![0-9a-f:.])(?=[0-9a-f:]*(?:::|[a-f]|(?:[0-9a-f]*:){3}))(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}(?![0-9a-f:.])""")
        private val URL = Regex("""(?i)[a-z][a-z0-9+.-]*://\S*""")

        fun cleanText(text: String): String = IPV6.replace(IPV4_LIKE.replace(IPV4.replace(URL.replace(text, "<url>"), "<ip>"), "<ip>"), "<ip6>")
        fun carriesRaw(text: String): Boolean = IPV4.containsMatchIn(text) || IPV4_LIKE.containsMatchIn(text) || URL.containsMatchIn(text) || IPV6.containsMatchIn(text)
        fun clean(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { (_, v) -> clean(v) })
            is JsonArray -> JsonArray(element.map(::clean))
            is JsonPrimitive -> if (element.isString) JsonPrimitive(cleanText(element.content)) else element
            else -> element
        }

        fun gzip(part: JsonObject): ByteArray {
            val out = ByteArrayOutputStream(); GZIPOutputStream(out).use { it.write(part.toString().toByteArray(Charsets.UTF_8)) }; return out.toByteArray()
        }

        /** The newest lines that fit the budget, cut into chunks of about 1 MB of text (each well under 256 KB gzip). */
        fun chunks(lines: List<String>, budgetBytes: Int = MAX_UPLOAD_BYTES - 256 * 1024): List<String> {
            val kept = ArrayDeque<String>(); var total = 0L
            for (i in lines.indices.reversed()) { val n = lines[i].toByteArray(Charsets.UTF_8).size + 1L; if (total + n > budgetBytes) break; total += n; kept.addFirst(lines[i]) }
            val chunks = mutableListOf<String>(); val sb = StringBuilder()
            for (l in kept) { if (sb.isNotEmpty() && sb.length + l.length + 1 > 1_000_000) { chunks += sb.toString(); sb.clear() }; sb.append(l).append('\n') }
            if (sb.isNotEmpty() || chunks.isEmpty()) chunks += sb.toString()
            return chunks
        }

        fun newId(): String = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
