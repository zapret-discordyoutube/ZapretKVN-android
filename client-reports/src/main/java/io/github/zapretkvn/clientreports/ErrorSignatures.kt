package io.github.zapretkvn.clientreports

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One group of the same error in a window: what the server counts per install (app_error schema 2). */
data class ErrorGroup(
    val sig: String,
    val errorKind: String,
    val source: String,
    val level: String,
    val type: String,
    val where: List<String>,
    val text: String,
    val count: Int,
    val firstMillis: Long,
    val lastMillis: Long,
    val sample: String,
    /** The type and the severity of the error ([ProblemCatalog]); they travel when the intake takes them ([ErrorSignatures.carriesProblem]). */
    val category: String = "",
    val severity: String = "",
)

/**
 * Error signatures (owner 2026-12-21 «такие же логи, как в Zapret GUI … быстрее находить ошибки»; the contract is zapret-kvn/next
 * docs/design/errors-and-auto-logs-v2.md, the Windows app does the same in ErrorSignatures.cs): a journal line of level WARN or ERROR, an
 * exception, a native crash or a frozen window becomes ONE group per signature per 15 minutes on the client, so the server can say «how many
 * installs hit this». The signature is the normalized text (numbers, addresses, names and ids replaced) with the kind, the source, the type
 * and the top frames; the sample keeps one real line (secrets are masked before it gets here).
 */
object ErrorSignatures {
    const val SCHEMA = 2
    const val SCHEMA_TYPED = 3
    const val MAX_GROUPS = 200
    const val MAX_SAMPLE_BYTES = 1024
    const val MAX_TEXT_CHARS = 300
    const val MAX_WHERE = 3
    const val WINDOW_MILLIS = 15 * 60 * 1000L
    const val OVERFLOW = "overflow"
    val KINDS = setOf("exception", "log", "core", "stall", "cpu")

    /**
     * Sending is on: the intake takes schema 2 and compressed batches since 2026-12-22 09:56 MSK (e1debf1227); the proof is
     * ErrorSignaturesTest.liveSignaturesAreTakenByTheIntake. The JVM property `zapret.kvn.app_error_v2=0` turns it off (groups are kept on
     * the device, nothing goes).
     */
    @Volatile
    var live: Boolean = System.getProperty("zapret.kvn.app_error_v2") != "0"

    /**
     * category and severity are app_error schema 3; the intake takes it since 2026-12-26 01:53 MSK (c_m0ioo1n8ee). A record without them
     * (kept by an older version) goes as schema 2, which refuses the two fields. The JVM property `zapret.kvn.app_error_v3=0` turns it off.
     */
    @Volatile
    var carriesProblem: Boolean = System.getProperty("zapret.kvn.app_error_v3") != "0"

    private val url = Regex("""(?i)[a-z][a-z0-9+.-]*://\S+""")
    private val ipv6 = Regex("""(?i)(?<![0-9a-f:.])(?=[0-9a-f:]*(?:::|[a-f]|(?:[0-9a-f]*:){3}))(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}(?![0-9a-f:.])""")
    private val ipv4 = Regex("""(?<!\d)\d{1,3}[._-]\d{1,3}[._-]\d{1,3}[._-]\d{1,3}(?::\d{1,5})?(?!\d)""")
    private val guid = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
    private val hex = Regex("""(?i)\b(?=[0-9a-f]*[a-f])(?=[0-9a-f]*\d)[0-9a-f]{8,}\b""")
    private val offset = Regex("""(?i)\b0x[0-9a-f]+\b""")
    private val host = Regex("""(?i)\b(?:[a-z0-9-]{1,63}\.)+(?:[a-z]{2,24})\b(?::\d{1,5})?""")
    private val quoted = Regex("«[^»]{0,200}»")
    private val path = Regex("""(?<![\w/.])/(?:data|storage|proc|sys|apex|system)/[^\s:*?"<>|]+""")
    // a duration or a size is one value however it is written: «59с», «2м15с», «812ms», «1.2 КБ»
    private val number = Regex("""\d+(?:[.,]\d+)?(?:\s?(?:мс|ms|мин|м|m|с|s|ч|h|КБ|МБ|ГБ|Б|KB|MB|GB|B)(?![\p{L}]))?(?:\d+(?:[.,]\d+)?(?:с|s|ms|м|m)(?![\p{L}]))*""")
    private val spaces = Regex("""\s+""")
    private val frameLine = Regex(""":\d+$""")
    private val ansi = Regex("""\x1B\[[0-9;]*m""")
    private val coreHead = Regex("""^(?:[A-Z]{4,5}\[\d+]\s*)?(?:\[\d+ [^\]]{1,12}]\s*)?""")
    private val outboundTag = Regex("""(outbound|endpoint)/([a-z0-9-]+)\[[^\]]{0,120}]""")
    private val refusedByRule = Regex("""using outbound/block\[[^\]]*]: operation not permitted|(?:TCP|UDP|ICMP) is not supported by outbound: """)
    private val ownNames = listOf("io.github.", "java.", "javax.", "kotlin.", "kotlinx.", "android.", "androidx.")

    /**
     * What a WARN or ERROR line of the runtime log says about the app, without the core's own prefix (colours, level, connection id): null for
     * the lines that report no problem. On the owner's phone (140 127 such lines) 96 % were Xray's reminders at every start, and the traffic
     * layer describes what a site did, not an error. Two more came first in the counts of 2026-12-23: the core says «missing default
     * interface» whenever the phone itself has no network (91 installs of 0.7.1), and «read http request: EOF» when a program opens a
     * connection to the local proxy and closes it without a request. Nor is it an error when our own rules refuse a connection (the «block»
     * outbound, UDP for a server that carries TCP only): the counts of 2026-12-24.
     */
    fun problemOf(source: String, text: String): String? {
        if (source == "traffic") return null
        val said = coreHead.replaceFirst(ansi.replace(text, ""), "")
        if ("xray: [Warning]" in said && ("deprecated" in said || said.trimEnd().endsWith("started"))) return null
        val bare = said.trim()
        if (bare == "network: missing default interface" || "process connection from " in bare && bare.endsWith(": read http request: EOF")) return null
        if (refusedByRule.containsMatchIn(bare)) return null
        return bare.ifEmpty { null }
    }

    /** The text with everything that changes between two occurrences of the same error replaced: what is left names the error, not the case. */
    fun normalize(text: String): String {
        var t = url.replace(text, "<url>")
        t = outboundTag.replace(t) { "${it.groupValues[1]}/${it.groupValues[2]}[…]" }
        t = path.replace(t, "<path>")
        t = offset.replace(t, "<hex>")
        t = guid.replace(t, "<id>")
        t = ipv6.replace(t, "<ip>")
        t = ipv4.replace(t, "<ip>")
        t = hex.replace(t, "<hex>")
        t = host.replace(t) { match -> if (ownNames.any(match.value::startsWith)) match.value else "<host>" }
        t = quoted.replace(t, "«…»")
        t = number.replace(t, "#")
        return spaces.replace(t, " ").trim().take(MAX_TEXT_CHARS)
    }

    /** First 16 hex of SHA-256 over the parts that name the error; a frame counts without its line: a rebuild moves lines, the error stays the same. */
    fun sig(errorKind: String, source: String, type: String, normalizedText: String, where: List<String>): String {
        val frames = where.take(MAX_WHERE).joinToString(",") { frameLine.replace(it, "") }
        val key = listOf(errorKind, source, type, normalizedText, frames).joinToString("|")
        return MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }

    /** At most [MAX_SAMPLE_BYTES] of UTF-8, cut on a character. */
    fun cut(text: String): String {
        if (text.toByteArray(Charsets.UTF_8).size <= MAX_SAMPLE_BYTES) return text
        val out = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val point = text.codePointAt(index)
            val size = when {
                point < 0x80 -> 1
                point < 0x800 -> 2
                point < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > MAX_SAMPLE_BYTES - 3) break
            out.appendCodePoint(point)
            bytes += size
            index += Character.charCount(point)
        }
        return out.append('…').toString()
    }

    /** The record of the /v1/reports batch: the record kind stays app_error, the error's own kind is error_kind. */
    fun json(
        installId: String,
        appName: String,
        platform: String,
        pending: ErrorGroupStore.Pending,
        sentVia: String,
        networkToken: String,
        clockOffsetMillis: Long,
    ): JsonObject = buildJsonObject {
        val g = pending.group
        put("kind", AppErrors.KIND)
        val typed = carriesProblem && g.sig != OVERFLOW && g.category.isNotEmpty() && g.severity.isNotEmpty()
        put("schema", if (typed) SCHEMA_TYPED else SCHEMA)
        put("install_id", installId)
        put("report_id", pending.reportId)
        put("app", buildJsonObject {
            put("name", appName)
            put("version", pending.version)
            put("platform", platform)
        })
        put("sig", g.sig)
        put("count", g.count.coerceIn(1, AppErrors.MAX_COUNT))
        put("occurred_at", ClientReportJson.isoUtc(g.lastMillis + clockOffsetMillis))
        put("sent_via", sentVia)
        if (ClientReportContract.isNetworkToken(networkToken)) put("network_token", networkToken)
        if (g.sig == OVERFLOW) return@buildJsonObject
        put("error_kind", g.errorKind)
        put("source", cleanSource(g.source))
        put("level", g.level)
        if (typed) {
            put("category", g.category)
            put("severity", g.severity)
        }
        cleanName(g.type).takeIf(String::isNotEmpty)?.let { put("type", it) }
        put("where", buildJsonArray { g.where.take(MAX_WHERE).map(::cleanName).filter(String::isNotEmpty).forEach { add(JsonPrimitive(it)) } })
        put("text", printable(g.text))
        put("first", ClientReportJson.isoUtc(g.firstMillis + clockOffsetMillis))
        cut(printable(g.sample)).takeIf(String::isNotEmpty)?.let { put("sample", it) }
    }

    /** Signatures in one request at most: the intake takes 128 KB of JSON and a full record is about 2 KB; the real limit is the compressed body. */
    const val PER_BATCH = 40

    /** The gzip body of one /v1/reports request. */
    fun gzipBody(records: List<JsonObject>): ByteArray = DiagnosticsUpload.gzip(buildJsonObject { put("reports", JsonArray(records)) })

    /**
     * The first signatures of the queue that fit one connection: the filter freezes a connection after about 16 KB, so the compressed body
     * stays under [IngestHosts.MAX_BODY_BYTES] like that of any report.
     */
    fun takeBatch(due: List<ErrorGroupStore.Pending>, installId: String, appName: String, platform: String): List<ErrorGroupStore.Pending> =
        IngestHosts.takeBatch(due, PER_BATCH, IngestHosts.MAX_BODY_BYTES) { part ->
            gzipBody(part.map { json(installId, appName, platform, it, ClientReportContract.SENT_DIRECT, "", 0) }).size
        }

    // What the intake takes (its rules of 2026-12-22): one sign outside them refuses the whole record.
    private val notInSource = Regex("[^A-Za-z0-9_.:/ -]")
    private val notInName = Regex("""[\s/\\]+""")

    internal fun cleanSource(source: String): String = notInSource.replace(source, "_").trim().take(64).ifEmpty { "app" }

    /** An exception's type or a frame: no spaces and no slashes, at most 200 signs. */
    internal fun cleanName(name: String): String = notInName.replace(printable(name), "").take(200)

    /** Control signs other than a new line and a tab are refused by the intake. */
    internal fun printable(text: String): String = text.filter { it == '\n' || it == '\t' || !it.isISOControl() }
}

/**
 * The client's rollup: every error noted from any thread is added to its group; [take] hands over the groups so far (at most
 * [ErrorSignatures.MAX_GROUPS], the rest as one «overflow» group) and starts a new window. Nothing here waits for the end of a window: the
 * next error or the next send finds it over ([isOver]), so an app without errors does no work at all.
 */
class ErrorCollector(private val now: () -> Long = System::currentTimeMillis) {
    private val open = LinkedHashMap<String, ErrorGroup>()
    private var overflow = 0
    private var openedAt = 0L

    /** True when the window this error was added to is over: the caller takes and sends it. */
    fun note(
        errorKind: String,
        source: String,
        level: String,
        type: String,
        where: List<String>,
        text: String,
        sample: String,
        atMillis: Long = now(),
        problem: ProblemKind? = null,
    ): Boolean {
        if (errorKind !in ErrorSignatures.KINDS) return false
        val normalized = ErrorSignatures.normalize(text)
        val frames = where.take(ErrorSignatures.MAX_WHERE)
        val sig = ErrorSignatures.sig(errorKind, source, type, normalized, frames)
        synchronized(open) {
            if (open.isEmpty() && overflow == 0) openedAt = now()
            val known = open[sig]
            when {
                known != null -> open[sig] = known.copy(
                    count = known.count + 1,
                    lastMillis = maxOf(known.lastMillis, atMillis),
                    severity = problem?.severity?.code.orEmpty(),
                )
                open.size >= ErrorSignatures.MAX_GROUPS -> overflow++
                else -> open[sig] = ErrorGroup(
                    sig, errorKind, source, level, type, frames, normalized, 1, atMillis, atMillis, ErrorSignatures.cut(sample),
                    problem?.code.orEmpty(), problem?.severity?.code.orEmpty(),
                )
            }
            return over()
        }
    }

    /** Something is noted and its window has lasted [ErrorSignatures.WINDOW_MILLIS]. */
    fun isOver(): Boolean = synchronized(open) { over() }

    // A clock set back must not keep a window open for ever.
    private fun over(): Boolean = (open.isNotEmpty() || overflow > 0) && (now() - openedAt).let { it >= ErrorSignatures.WINDOW_MILLIS || it < 0 }

    fun take(): List<ErrorGroup> = synchronized(open) {
        val list = open.values.toMutableList()
        if (overflow > 0) {
            val at = now()
            list += ErrorGroup(ErrorSignatures.OVERFLOW, "", "", "", "", emptyList(), "", overflow, at, at, "")
        }
        open.clear()
        overflow = 0
        list
    }
}

/**
 * Groups waiting to be sent, on disk (a crash must not lose the window that led to it): at most [MAX_KEPT], none older than six days (the
 * intake takes seven), each with its own report id and the app version it happened in.
 */
class ErrorGroupStore(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    data class Pending(val reportId: String, val version: String, val group: ErrorGroup)

    @Synchronized
    fun add(groups: List<ErrorGroup>, version: String) {
        if (groups.isEmpty()) return
        write(trim(read() + groups.map { Pending(ClientReportContract.newReportId(), version, it) }))
    }

    @Synchronized
    fun due(limit: Int): List<Pending> {
        val all = read()
        val kept = trim(all)
        if (kept.size != all.size) write(kept)
        return kept.take(limit)
    }

    @Synchronized
    fun sent(done: List<Pending>) {
        val ids = done.mapTo(HashSet()) { it.reportId }
        write(read().filter { it.reportId !in ids })
    }

    @Synchronized
    fun size(): Int = read().size

    private fun trim(all: List<Pending>): List<Pending> = all.filter { now() - it.group.lastMillis < MAX_AGE_MILLIS }.takeLast(MAX_KEPT)

    private fun read(): List<Pending> = runCatching {
        if (!file.exists()) return emptyList()
        val root = Json.parseToJsonElement(file.readText()) as JsonObject
        (root["pending"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            fun number(key: String) = (o[key] as? JsonPrimitive)?.longOrNull ?: 0L
            val group = ErrorGroup(
                sig = text("sig"), errorKind = text("error_kind"), source = text("source"), level = text("level"), type = text("type"),
                where = (o["where"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                text = text("text"), count = number("count").toInt(), firstMillis = number("first"), lastMillis = number("last"), sample = text("sample"),
                category = text("category"), severity = text("severity"),
            )
            Pending(text("id"), text("ver"), group).takeIf { ClientReportContract.isReportId(it.reportId) && group.sig.isNotEmpty() }
        }
    }.getOrDefault(emptyList())

    private fun write(all: List<Pending>) {
        runCatching {
            file.parentFile?.mkdirs()
            val text = buildJsonObject {
                put("v", 1)
                put("pending", buildJsonArray {
                    all.forEach { p ->
                        add(buildJsonObject {
                            put("id", p.reportId)
                            put("ver", p.version)
                            put("sig", p.group.sig)
                            put("error_kind", p.group.errorKind)
                            put("source", p.group.source)
                            put("level", p.group.level)
                            put("type", p.group.type)
                            put("where", buildJsonArray { p.group.where.forEach { add(JsonPrimitive(it)) } })
                            put("text", p.group.text)
                            put("count", p.group.count)
                            put("first", p.group.firstMillis)
                            put("last", p.group.lastMillis)
                            put("sample", p.group.sample)
                            put("category", p.group.category)
                            put("severity", p.group.severity)
                        })
                    }
                })
            }.toString()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(text)
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        }
    }

    companion object {
        const val MAX_KEPT = 400
        private const val MAX_AGE_MILLIS = 6L * 24 * 3600 * 1000
    }
}
