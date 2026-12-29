package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** What the core counted about the UDP packets of one line since it was asked last (core patch 0068, `packetstats.Report`). */
data class UdpNumbers(
    val active: Int = 0,
    val opened: Int = 0,
    val failed: Int = 0,
    val reconnects: Int = 0,
    val endedClient: Int = 0,
    val endedIdle: Int = 0,
    val endedRemoved: Int = 0,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val packetsUp: Long = 0,
    val packetsDown: Long = 0,
    /** Packets that waited up to 20, 100, 500 ms and longer until the client took them. Reads too low: a queue inside the client is not seen. */
    val wait: List<Long> = listOf(0, 0, 0, 0),
    val openMillis: List<Int> = emptyList(),
    val rttMillis: List<Int> = emptyList(),
    val rttAsked: Int = 0,
) {
    operator fun plus(o: UdpNumbers) = UdpNumbers(
        o.active, opened + o.opened, failed + o.failed, reconnects + o.reconnects, endedClient + o.endedClient, endedIdle + o.endedIdle, endedRemoved + o.endedRemoved,
        bytesUp + o.bytesUp, bytesDown + o.bytesDown, packetsUp + o.packetsUp, packetsDown + o.packetsDown, wait.zip(o.wait) { a, b -> a + b },
        (openMillis + o.openMillis).take(MAX_SAMPLES), (rttMillis + o.rttMillis).take(MAX_SAMPLES), rttAsked + o.rttAsked,
    )

    companion object {
        private const val MAX_SAMPLES = 1_000

        /** null: the line counts no packets, or the text is not that report. */
        fun parse(text: String?): UdpNumbers? = runCatching {
            val o = Json.parseToJsonElement(text?.takeIf(String::isNotBlank) ?: return null) as JsonObject
            fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull ?: 0
            fun list(key: String) = (o[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }
            val ended = o["ended"] as? JsonObject ?: JsonObject(emptyMap())
            UdpNumbers(
                o.long("active").toInt(), o.long("opened").toInt(), o.long("failed").toInt(), o.long("reconnects").toInt(),
                ended.long("client").toInt(), ended.long("idle").toInt(), ended.long("removed").toInt(),
                o.long("bytes_up"), o.long("bytes_down"), o.long("packets_up"), o.long("packets_down"),
                list("wait").takeIf { it.size == 4 } ?: listOf(0, 0, 0, 0), list("open").map(Long::toInt), list("rtt").map(Long::toInt), o.long("rtt_asked").toInt(),
            )
        }.getOrNull()
    }
}

data class UdpHourWindow(val line: String, val windowSeconds: Int, val numbers: UdpNumbers, val downloadBesideSeconds: Int)

/** Gathers the numbers of a line for an hour; a window without a socket is not told. The same rules as Windows `UdpHourTracker`. */
class UdpHourTracker(private val windowMillis: Long = 3_600_000L) {
    private val sums = LinkedHashMap<String, UdpNumbers>()
    private var beside = 0L
    private var startedAt = 0L

    /** [besideMillis]: how long of the time since the last call a download went on ([DOWNLOAD_BYTES_PER_SECOND]). */
    @Synchronized
    fun observe(line: String, numbers: UdpNumbers, besideMillis: Long, nowMillis: Long): List<UdpHourWindow> {
        if (startedAt == 0L) startedAt = nowMillis
        sums[line] = sums[line]?.plus(numbers) ?: numbers
        beside += besideMillis
        return if (nowMillis - startedAt >= windowMillis) take(nowMillis) else emptyList()
    }

    @Synchronized
    fun take(nowMillis: Long): List<UdpHourWindow> {
        val seconds = ((nowMillis - startedAt) / 1000).toInt().coerceAtMost(MAX_WINDOW_SECONDS)
        val windows = if (startedAt == 0L || seconds < MIN_WINDOW_SECONDS) emptyList() else sums.filterValues { it.opened + it.failed + it.packetsUp > 0 }
            .map { (line, sum) -> UdpHourWindow(line, seconds, sum, (beside / 1000).toInt().coerceIn(0, seconds)) }
        sums.clear()
        beside = 0
        startedAt = 0
        return windows
    }

    companion object {
        const val MIN_WINDOW_SECONDS = 60
        const val MAX_WINDOW_SECONDS = 7_200

        /** From here on it is a download: a call or a page waits behind it (2 Mbit/s). */
        const val DOWNLOAD_BYTES_PER_SECOND = 250_000L

        /** The round trip is asked for this often, and only while a socket is open. */
        const val PROBE_EVERY_MILLIS = 3 * 60_000L
    }
}

/**
 * One `udp_hour` record of the intake contract (schema 1, agreed with the server side 2026-12-29; owner: «дальше после выпуска соберём логи и подумаем, как и
 * что ускорить дальше»). Numbers only: neither an address nor a site nor the other end of a call. [networkType]: wifi | cellular | ethernet | other.
 */
data class UdpHourRecord(
    val reportId: String,
    val line: ServerRef,
    val keyFp: String,
    override val observedAtMillis: Long,
    val window: UdpHourWindow,
    val networkType: String,
    val appVersion: String,
    val networkToken: String = "",
) : LineFactRecord {
    override val kind: String get() = KIND

    val valid: Boolean
        get() = reportId.length == 32 && window.windowSeconds in UdpHourTracker.MIN_WINDOW_SECONDS..UdpHourTracker.MAX_WINDOW_SECONDS &&
            networkType in NETWORKS && window.numbers.run { opened + failed + packetsUp > 0 && rttMillis.size <= rttAsked }

    override fun json(installId: String, appName: String, platform: String, sentVia: String, clockOffsetMillis: Long): JsonObject = buildJsonObject {
        val n = window.numbers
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
        put("opened", n.opened); put("failed", n.failed); put("reconnects", n.reconnects)
        put("ended", buildJsonObject { put("client", n.endedClient); put("idle", n.endedIdle); put("removed", n.endedRemoved) })
        put("bytes_up", n.bytesUp); put("bytes_down", n.bytesDown); put("packets_up", n.packetsUp); put("packets_down", n.packetsDown)
        put("wait_ms", buildJsonObject { put("le20", n.wait[0]); put("le100", n.wait[1]); put("le500", n.wait[2]); put("more", n.wait[3]) })
        put("download_beside_s", window.downloadBesideSeconds)
        n.openMillis.part(50)?.let { put("open_ms_p50", it) }
        n.openMillis.part(95)?.let { put("open_ms_p95", it) }
        if (n.rttAsked > 0) {
            put("rtt_asked", n.rttAsked); put("rtt_answered", n.rttMillis.size)
            n.rttMillis.part(50)?.let { put("rtt_ms_p50", it) }
            n.rttMillis.part(95)?.let { put("rtt_ms_p95", it) }
        }
    }

    private fun List<Int>.part(percent: Int): Int? = if (isEmpty()) null else sorted()[((size - 1) * percent + 50) / 100]

    companion object {
        const val KIND = "udp_hour"
        const val SCHEMA = 1
        val NETWORKS = setOf("wifi", "cellular", "ethernet", "other")
    }
}
