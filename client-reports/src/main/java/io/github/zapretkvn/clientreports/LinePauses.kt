package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The short breaks of one line since the core was asked last (core patch 0081, `linepause.Report`): data went both ways, then for two seconds or more
 * nothing came although we kept sending. [steps]: 2-5, 5-10, 10-23 seconds and longer.
 */
data class LinePauses(
    val watchedSeconds: Int = 0,
    val steps: List<Int> = listOf(0, 0, 0, 0),
    val udpOnly: Int = 0,
    val tcpOnly: Int = 0,
    val besideDead: Int = 0,
    val besideUnknown: Int = 0,
    val broken: Int = 0,
    val longestMillis: Long = 0,
    /** The breaks of five seconds and more one by one (core patch 0084); empty with a core that tells only sums. */
    val each: List<SeenBreak> = emptyList(),
) {
    val count: Int get() = steps.sum()

    operator fun plus(o: LinePauses) = LinePauses(
        watchedSeconds + o.watchedSeconds, steps.zip(o.steps) { a, b -> a + b }, udpOnly + o.udpOnly, tcpOnly + o.tcpOnly,
        besideDead + o.besideDead, besideUnknown + o.besideUnknown, broken + o.broken, maxOf(longestMillis, o.longestMillis), each + o.each,
    )

    companion object {
        /** The lines the core speaks of; empty: nothing was sent, or the text is not that report. */
        fun parse(text: String?): Map<String, LinePauses> = runCatching {
            (Json.parseToJsonElement(text?.takeIf(String::isNotBlank) ?: return emptyMap()) as JsonObject).mapValues { (_, value) ->
                val o = value as JsonObject
                fun long(key: String) = (o[key] as? JsonPrimitive)?.longOrNull ?: 0
                LinePauses(
                    long("watched").toInt(), (o["steps"] as JsonArray).map { (it as JsonPrimitive).content.toInt() }.also { require(it.size == 4) },
                    long("udp_only").toInt(), long("tcp_only").toInt(), long("beside_dead").toInt(), long("beside_unknown").toInt(), long("broken").toInt(), long("longest"),
                    (o["each"] as? JsonArray).orEmpty().mapNotNull { one -> (one as? JsonObject)?.let(SeenBreak::of) },
                )
            }
        }.getOrDefault(emptyMap())
    }
}

/** One silence of a line as the core saw it. [beside]: what connections past the VPN said meanwhile, 1 answered, -1 silent too, 0 there were none. */
data class SeenBreak(val fromMillis: Long, val longMillis: Long, val broken: Boolean, val beside: Int) {
    /** The network of the person is named only with a proof: the programs past the VPN asked and got nothing either. */
    val end: BreakEnd get() = if (beside < 0) BreakEnd.OwnNetwork else if (broken) BreakEnd.Unknown else BreakEnd.CameBack

    companion object {
        fun of(o: JsonObject): SeenBreak {
            fun long(key: String) = (o[key] as? JsonPrimitive)?.longOrNull ?: 0
            return SeenBreak(long("from"), long("long"), (o["broken"] as? JsonPrimitive)?.content == "true", long("beside").toInt())
        }
    }
}

data class LinePausesWindow(val line: String, val windowSeconds: Int, val pauses: LinePauses)

/** Gathers the numbers of every line for an hour. A window without a break is told too: it is the other half of the share. The same rules as Windows `LinePausesTracker`. */
class LinePausesTracker(private val windowMillis: Long = 3_600_000L) {
    private val sums = LinkedHashMap<String, LinePauses>()
    private var startedAt = 0L

    @Synchronized
    fun observe(said: Map<String, LinePauses>, nowMillis: Long): List<LinePausesWindow> {
        if (startedAt == 0L) startedAt = nowMillis
        said.forEach { (line, pauses) -> sums[line] = sums[line]?.plus(pauses) ?: pauses }
        return if (nowMillis - startedAt >= windowMillis) take(nowMillis) else emptyList()
    }

    @Synchronized
    fun take(nowMillis: Long): List<LinePausesWindow> {
        // the app asks while the screen is on, so a window may be longer than an hour: it is told as what it was, up to the limit of the record
        val seconds = ((nowMillis - startedAt) / 1000).coerceAtMost(MAX_WINDOW_SECONDS.toLong()).toInt()
        val windows = if (startedAt == 0L || seconds < MIN_WINDOW_SECONDS) emptyList() else sums.filterValues { it.watchedSeconds > 0 }
            .map { (line, sum) -> LinePausesWindow(line, seconds, sum.copy(watchedSeconds = sum.watchedSeconds.coerceAtMost(seconds))) }
        sums.clear()
        startedAt = 0
        return windows
    }

    companion object {
        const val MIN_WINDOW_SECONDS = 60
        const val MAX_WINDOW_SECONDS = 7_200

        /** How often the core is asked, on the step of the flow samples that is taken anyway. */
        const val READ_EVERY_MILLIS = 60_000L
    }
}

/**
 * One `line_pauses` record of the intake contract (schema 1, c_m0ioo1n8ee 2026-12-31; owner: «системы должны даже короткие обрывы находить»). Numbers
 * only: neither an address nor a site. [transport]: grpc | ws | tcp | quic.
 */
data class LinePausesRecord(
    val reportId: String,
    val line: ServerRef,
    val keyFp: String,
    override val observedAtMillis: Long,
    val window: LinePausesWindow,
    val transport: String,
    val networkType: String,
    val appVersion: String,
    val networkToken: String = "",
) : LineFactRecord {
    override val kind: String get() = KIND

    val valid: Boolean
        get() = reportId.length == 32 && window.windowSeconds in LinePausesTracker.MIN_WINDOW_SECONDS..LinePausesTracker.MAX_WINDOW_SECONDS && transport in TRANSPORTS &&
            networkType in UdpHourRecord.NETWORKS && window.pauses.run { watchedSeconds in 0..window.windowSeconds && udpOnly + tcpOnly <= count && besideDead + besideUnknown <= count && broken <= count && if (count > 0) longestMillis >= 2_000 else longestMillis == 0L }   // one refused record refuses the whole batch

    override fun json(installId: String, appName: String, platform: String, sentVia: String, clockOffsetMillis: Long): JsonObject = buildJsonObject {
        val p = window.pauses
        put("kind", KIND)
        put("schema", SCHEMA)
        put("install_id", installId)
        put("report_id", reportId)
        put("app", buildJsonObject { put("name", appName); put("version", appVersion); put("platform", platform) })
        put("sent_via", sentVia)
        if (networkToken.isNotEmpty()) put("network_token", networkToken)
        put("server_id", line.serverId)
        put("product", line.product)
        if (line.via.isNotEmpty()) put("via", line.via)
        if (keyFp.isNotEmpty()) put("key_fp", keyFp)
        put("observed_at", ClientReportJson.isoUtc(observedAtMillis + clockOffsetMillis))
        put("window_s", window.windowSeconds)
        put("network_type", networkType)
        put("transport", transport)
        put("watched_s", p.watchedSeconds)
        put("pauses", buildJsonObject { STEPS.forEachIndexed { i, name -> put(name, p.steps[i]) } })
        put("udp_only", p.udpOnly)
        put("tcp_only", p.tcpOnly)
        put("beside_dead", p.besideDead)
        put("beside_unknown", p.besideUnknown)
        put("broken", p.broken)
        put("longest_s", p.longestMillis / 1000)
    }

    companion object {
        const val KIND = "line_pauses"
        const val SCHEMA = 1
        val TRANSPORTS = setOf("grpc", "ws", "tcp", "quic")
        private val STEPS = listOf("s2", "s5", "s10", "s23")

        /** The name of the contract for the transport of a line; AmneziaWG and WireGuard are plain UDP and are told as quic, the other datagram way. */
        fun transportOf(transport: String): String = when (transport) {
            "grpc" -> "grpc"
            "ws", "websocket", "httpupgrade" -> "ws"
            "quic", "udp", "kcp", "mkcp" -> "quic"
            else -> "tcp"
        }
    }
}
