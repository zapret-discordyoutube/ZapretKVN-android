package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the person's own connections to one YouTube cache node (`sn-…`) showed on one of our lines during a window. Raw facts
 * for vpnbot, which judges (owner 2026-11-19); the speed is [bytes] / [activeMillis], the time while data really moved. Only
 * the node's own name leaves the device: no addresses, sites or videos. Contract `video_nodes` schema 1 (agreed with the
 * vpnbot chats 2026-12-25), the same rules as Windows `Kvn.Services.Reports.VideoNodes`.
 */
data class VideoNodeFact(
    val node: String,
    val flows: Int,
    /** Requests of the player; a greeting that got no answer at all counts as one too. */
    val requests: Int,
    /** Requests after which not a byte came for [VideoNodeTracker.UNANSWERED_MILLIS]. */
    val unanswered: Int,
    val bytes: Long,
    val activeMillis: Long,
    val waitP50: Long? = null,
    val waitMax: Long? = null,
    val handshakeP50: Long? = null,
    /** Connections the app itself closed because their request stayed without an answer. */
    val resets: Int = 0,
)

/** One TCP flow of the core's snapshot with the times the core measured (core patch 0053). */
data class VideoNodeFlow(
    val id: String,
    /** The tag of the server that carried the flow: a service slot may differ from the main line. */
    val line: String,
    val domain: String,
    val lifeMillis: Long,
    val closed: Boolean,
    val uplink: Long,
    val handshakeMillis: Long,
    val requests: Int,
    val answers: Int,
    /** Waits of the newest answers, at most 16. */
    val waits: List<Long>,
    val bytes: Long,
    val activeMillis: Long,
    /** How long the last request has had no byte in answer. */
    val unansweredMillis: Long,
)

data class VideoNodesWindow(val line: String, val windowSeconds: Int, val nodes: List<VideoNodeFact>)

/**
 * Sums the growth of every flow between two snapshots the app takes anyway (no request of its own) and gives one window per
 * line every [windowMillis]. A window without a request is not reported.
 */
class VideoNodeTracker(private val windowMillis: Long = 30 * 60_000L) {
    private class Seen {
        var requests = 0
        var answers = 0
        var bytes = 0L
        var active = 0L
        var handshake = false
        var greetingUnanswered = false
        var unansweredRequest = 0
    }

    private class Sum {
        var flows = 0
        var requests = 0
        var unanswered = 0
        var bytes = 0L
        var active = 0L
        var resets = 0
        val waits = ArrayList<Long>()
        val handshakes = ArrayList<Long>()
    }

    private val seen = HashMap<String, Seen>()
    private val sums = LinkedHashMap<Pair<String, String>, Sum>()
    private var startedAt = 0L

    @Synchronized
    fun observe(flows: List<VideoNodeFlow>, resetIds: Collection<String>, nowMillis: Long): List<VideoNodesWindow> {
        for (flow in flows) {
            val node = nodeOf(flow.domain) ?: continue
            if (startedAt == 0L) startedAt = nowMillis
            val sum = sums.getOrPut(flow.line to node) { Sum() }
            val old = seen.getOrPut(flow.id) { sum.flows++; Seen() }
            if (!old.handshake && flow.handshakeMillis >= 0) {
                old.handshake = true
                sum.handshakes.addCapped(flow.handshakeMillis)
            }
            if (flow.handshakeMillis < 0 && flow.uplink > 0 && !old.greetingUnanswered && flow.lifeMillis >= UNANSWERED_MILLIS) {
                old.greetingUnanswered = true
                sum.requests++
                sum.unanswered++
            }
            sum.requests += (flow.requests - old.requests).coerceAtLeast(0)
            flow.waits.takeLast((flow.answers - old.answers).coerceAtLeast(0)).forEach { sum.waits.addCapped(it) }
            sum.bytes += (flow.bytes - old.bytes).coerceAtLeast(0)
            sum.active += (flow.activeMillis - old.active).coerceAtLeast(0)
            if (flow.unansweredMillis >= UNANSWERED_MILLIS && old.unansweredRequest != flow.requests) {
                old.unansweredRequest = flow.requests
                sum.unanswered++
            }
            old.requests = flow.requests
            old.answers = flow.answers
            old.bytes = flow.bytes
            old.active = flow.activeMillis
            if (flow.id in resetIds) sum.resets++
        }
        flows.forEach { if (it.closed) seen.remove(it.id) }
        return if (startedAt > 0 && nowMillis - startedAt >= windowMillis) take(nowMillis) else emptyList()
    }

    /** What was gathered so far (the session ends); a window shorter than [MIN_WINDOW_SECONDS] is dropped. */
    @Synchronized
    fun take(nowMillis: Long): List<VideoNodesWindow> {
        val seconds = ((nowMillis - startedAt) / 1000).toInt().coerceAtMost(MAX_WINDOW_SECONDS)
        val windows = if (startedAt == 0L || seconds < MIN_WINDOW_SECONDS) emptyList() else sums.entries.groupBy { it.key.first }.map { (line, list) ->
            VideoNodesWindow(
                line, seconds,
                list.filter { it.value.requests > 0 }.sortedByDescending { it.value.requests }.take(MAX_NODES).map { (key, sum) ->
                    VideoNodeFact(
                        node = key.second, flows = sum.flows.coerceAtLeast(1), requests = sum.requests, unanswered = sum.unanswered.coerceAtMost(sum.requests),
                        bytes = sum.bytes, activeMillis = sum.active, waitP50 = sum.waits.median(), waitMax = sum.waits.maxOrNull(),
                        handshakeP50 = sum.handshakes.median(), resets = sum.resets,
                    )
                },
            )
        }.filter { it.nodes.isNotEmpty() }
        sums.clear()
        startedAt = 0L
        return windows
    }

    private fun ArrayList<Long>.addCapped(value: Long) {
        if (size < MAX_SAMPLES) add(value)
    }

    private fun List<Long>.median(): Long? = if (isEmpty()) null else sorted()[size / 2]

    companion object {
        const val UNANSWERED_MILLIS = 3_000L
        const val MAX_NODES = 16
        const val MIN_WINDOW_SECONDS = 60
        const val MAX_WINDOW_SECONDS = 7_200
        private const val MAX_SAMPLES = 500
        private val NODE = Regex("sn-[a-z0-9]+(?:-[a-z0-9]+)?")

        /** `rr4---sn-5hne6nsr.googlevideo.com` → `sn-5hne6nsr`; null for anything that is not a cache node of YouTube. */
        fun nodeOf(domain: String): String? {
            val name = domain.trimEnd('.').lowercase()
            return if (name.endsWith(".googlevideo.com")) NODE.find(name)?.value?.takeIf { it.length <= 32 } else null
        }
    }
}

/** One `video_nodes` record of the intake contract (schema 1): a line of our service, the window and the cache nodes. */
data class VideoNodesRecord(
    val reportId: String,
    val line: ServerRef,
    val keyFp: String,
    override val observedAtMillis: Long,
    val windowSeconds: Int,
    val nodes: List<VideoNodeFact>,
    val appVersion: String,
    val networkToken: String = "",
) : LineFactRecord {
    override val kind: String get() = KIND

    val valid: Boolean
        get() = reportId.length == 32 && windowSeconds in VideoNodeTracker.MIN_WINDOW_SECONDS..VideoNodeTracker.MAX_WINDOW_SECONDS &&
            nodes.size in 1..VideoNodeTracker.MAX_NODES && nodes.all { it.requests >= 1 && it.unanswered in 0..it.requests && it.flows >= 1 }

    override fun json(installId: String, appName: String, platform: String, sentVia: String, clockOffsetMillis: Long): JsonObject = buildJsonObject {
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
        put("window_s", windowSeconds)
        put("nodes", buildJsonArray {
            nodes.forEach { n ->
                add(buildJsonObject {
                    put("node", n.node); put("flows", n.flows); put("requests", n.requests); put("unanswered", n.unanswered)
                    put("bytes", n.bytes); put("active_ms", n.activeMillis); put("resets", n.resets)
                    n.waitP50?.let { put("wait_ms_p50", it) }
                    n.waitMax?.let { put("wait_ms_max", it) }
                    n.handshakeP50?.let { put("handshake_ms_p50", it) }
                })
            }
        })
    }

    companion object {
        const val KIND = "video_nodes"
        const val SCHEMA = 1
    }
}
