package io.github.zapretkvn.clientreports

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One destination NETWORK the line cannot reach while it reaches others (owner 2026-12-17 «да давай», after the exit
 * tidiligent could not reach whole networks: TCP to them never connected, the browser saw 0 bytes for 10-13 s per flow
 * while other sites worked). Raw facts for vpnbot, which judges the exit (owner 2026-11-19). Intake contract `zero_down`
 * schema 1 (m0ioo, 2026-12-17): only the network leaves the device, IPv4 cut to /24 and IPv6 to /48 — a name or a whole
 * address next to the key would be the person's browsing history. Same rules as Windows `Kvn.Services.Reports.ZeroDown`.
 *
 * [seenFlows] (optional `seen_flows`, m0ioo 2026-12-18): every flow to the network seen in the same window, answered or
 * not, so the judge weighs the SHARE of silent flows: Telegram's 149.154.167.0/24 showed 3+ silent flows on 28 installs
 * while ~0.1% of its flows go unanswered (the exits got res_pq 24/24), background noise rather than an unreachable network.
 */
data class ZeroDownFact(val net: String, val port: Int, val flows: Int, val silentSeconds: Int, val seenFlows: Int = 0)

/** One flow of the core's proxy-flows snapshot (patch 0011), the fields the tracker needs. [closedAtMillis] 0 = still open. */
data class ZeroDownFlow(
    val id: String,
    val network: String,
    val destination: String,
    val proxied: Boolean,
    val createdAtMillis: Long,
    val closedAtMillis: Long,
    val uplink: Long,
    val downlink: Long,
)

/**
 * Finds the destinations of [ZeroDownFact] in the snapshots the app already takes (every 4 s while the screen is on, no
 * request of its own). A flow is SILENT when it went through the tunnel over TCP, sent something, received nothing and
 * lived (or lives) at least [minSilentMillis]; the snapshot also carries the flows closed since the last one, so a flow the
 * app timed out is counted with its whole life. A network is UNREACHABLE when [minFlows] different silent flows to it fall
 * within [windowMillis] while at least one OTHER destination received [aliveBytes] in that window. Once per network per
 * [repeatMillis]; [resetLine] starts over (a server switch).
 */
class ZeroDownTracker(
    private val minFlows: Int = 3,
    private val minSilentMillis: Long = 10_000,
    private val windowMillis: Long = 60_000,
    private val aliveBytes: Long = 64 * 1024,
    private val repeatMillis: Long = 3_600_000,
) {
    private class Seen(val dest: String) {
        var down = 0L
        var counted = false
    }

    private val flows = HashMap<String, Seen>()
    private val silent = HashMap<String, MutableList<Triple<Long, String, Long>>>()
    private val alive = HashMap<String, MutableList<Pair<Long, Long>>>()
    private val reported = HashMap<String, Long>()
    private val ports = HashMap<String, Int>()
    private val seenFlows = HashMap<String, HashMap<String, Long>>()   // destination -> flow id -> when it was last in a snapshot

    @Synchronized
    fun resetLine() {
        flows.clear(); silent.clear(); alive.clear(); reported.clear(); ports.clear(); seenFlows.clear()
    }

    @Synchronized
    fun observe(snapshot: List<ZeroDownFlow>, nowMillis: Long): List<ZeroDownFact> {
        for (flow in snapshot) {
            if (!flow.proxied || !flow.network.equals("tcp", ignoreCase = true)) continue
            val host = flow.destination.substringBeforeLast(':').removeSurrounding("[", "]")
            val port = flow.destination.substringAfterLast(':', "").toIntOrNull() ?: 0
            val net = netOf(host)
            val dest = net.ifEmpty { host }.takeIf { it.isNotEmpty() } ?: continue
            val seen = flows.getOrPut(flow.id) { Seen(dest) }
            seenFlows.getOrPut(dest) { HashMap() }[flow.id] = nowMillis
            if (flow.downlink > seen.down) alive.getOrPut(dest) { mutableListOf() }.add(nowMillis to (flow.downlink - seen.down))
            seen.down = flow.downlink
            val life = (if (flow.closedAtMillis > 0) flow.closedAtMillis else nowMillis) - flow.createdAtMillis
            if (!seen.counted && net.isNotEmpty() && flow.uplink > 0 && flow.downlink == 0L && life >= minSilentMillis) {
                seen.counted = true
                silent.getOrPut(dest) { mutableListOf() }.add(Triple(nowMillis, flow.id, life))
                if (port > 0) ports[dest] = port
            }
            if (flow.closedAtMillis > 0) flows.remove(flow.id)
        }
        prune(nowMillis)
        val facts = mutableListOf<ZeroDownFact>()
        for ((dest, entries) in silent) {
            val ids = entries.map { it.second }.distinct()
            if (ids.size < minFlows) continue
            val last = reported[dest]
            if (last != null && nowMillis - last < repeatMillis) continue
            if (aliveDestinations(dest) == 0) continue
            val seenNow = maxOf(ids.size, seenFlows[dest]?.size ?: 0)
            facts += ZeroDownFact(dest, ports[dest] ?: 0, ids.size, ((entries.maxOf { it.third } + 500) / 1000).toInt().coerceAtLeast(1), seenNow)
            reported[dest] = nowMillis
            if (facts.size == MAX_FACTS) break
        }
        return facts
    }


    /** How many other destinations of the line got data in the window (`alive_dests`). */
    @Synchronized
    fun aliveDestinations(except: String): Int =
        alive.count { (key, list) -> key != except && list.sumOf { it.second } >= aliveBytes }

    private fun prune(nowMillis: Long) {
        silent.values.forEach { list -> list.removeAll { nowMillis - it.first > windowMillis } }
        silent.entries.removeAll { it.value.isEmpty() }
        alive.values.forEach { list -> list.removeAll { nowMillis - it.first > windowMillis } }
        alive.entries.removeAll { it.value.isEmpty() }
        seenFlows.values.forEach { map -> map.entries.removeAll { nowMillis - it.value > windowMillis } }
        seenFlows.entries.removeAll { it.value.isEmpty() }
    }

    companion object {
        const val MAX_FACTS = 5

        /** `203.0.113.7` → `203.0.113.0/24`, `2001:db8:1:2::5` → `2001:db8:1::/48`; "" for a name or anything else. */
        fun netOf(address: String): String {
            if (address.isEmpty() || !address.all { it.isDigit() || it in "abcdefABCDEF.:" }) return ""
            val ip = runCatching { InetAddress.getByName(address) }.getOrNull() ?: return ""
            val bytes = ip.address
            if (!isGlobal(bytes)) return ""   // the intake refuses the WHOLE batch for a private or special network (m0ioo 18.12)
            return when {
                ip is Inet4Address -> { bytes[3] = 0; InetAddress.getByAddress(bytes).hostAddress + "/24" }
                ip is Inet6Address -> { for (i in 6 until 16) bytes[i] = 0; compactV6(InetAddress.getByAddress(bytes).hostAddress.orEmpty()) + "/48" }
                else -> ""
            }
        }

        /** A globally routed address, the same set as Windows `ZeroDownTracker.IsGlobal`. */
        fun isGlobal(b: ByteArray): Boolean {
            if (b.size == 4) {
                val a = b[0].toInt() and 0xFF; val c = b[1].toInt() and 0xFF; val d = b[2].toInt() and 0xFF
                return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && c in 64..127) || (a == 169 && c == 254) || (a == 172 && c in 16..31) ||
                    (a == 192 && c == 168) || (a == 192 && c == 0 && (d == 0 || d == 2)) || (a == 198 && (c == 18 || c == 19)) ||
                    (a == 198 && c == 51 && d == 100) || (a == 203 && c == 0 && d == 113) || (a == 192 && c == 88 && d == 99))
            }
            if (b.size == 16) {
                val first = b[0].toInt() and 0xFF
                val doc = first == 0x20 && (b[1].toInt() and 0xFF) == 0x01 && (b[2].toInt() and 0xFF) == 0x0d && (b[3].toInt() and 0xFF) == 0xb8
                return (first and 0xE0) == 0x20 && !doc && !(first == 0x20 && (b[1].toInt() and 0xFF) == 0x02)
            }
            return false
        }

        /** Java prints `2001:db8:1:0:0:0:0:0`; the contract's form is the short one, the same as Windows: `2001:db8:1::`. */
        private fun compactV6(text: String): String {
            val groups = text.substringBefore('%').split(':').map { it.trimStart('0').ifEmpty { "0" } }
            var bestStart = -1; var bestLen = 0; var i = 0
            while (i < groups.size) {
                if (groups[i] == "0") { var j = i; while (j < groups.size && groups[j] == "0") j++; if (j - i > bestLen && j - i > 1) { bestStart = i; bestLen = j - i }; i = j } else i++
            }
            if (bestStart < 0) return groups.joinToString(":")
            val head = groups.subList(0, bestStart).joinToString(":")
            val tail = groups.subList(bestStart + bestLen, groups.size).joinToString(":")
            return "$head::$tail"
        }
    }
}

/** A record about one of our lines with a kind of its own; kinds never share a batch (an unknown one refuses the whole batch). */
interface LineFactRecord {
    val kind: String
    val observedAtMillis: Long
    fun json(installId: String, appName: String, platform: String, sentVia: String, clockOffsetMillis: Long): JsonObject
}

/** One `zero_down` record of the intake contract (schema 1): a line of our service, the window and the networks. */
data class ZeroDownRecord(
    val reportId: String,
    val line: ServerRef,
    val keyFp: String,
    override val observedAtMillis: Long,
    val windowSeconds: Int,
    val aliveDests: Int,
    val dests: List<ZeroDownFact>,
    val appVersion: String,
    val networkToken: String = "",
) : LineFactRecord {
    override val kind: String get() = KIND

    val valid: Boolean
        get() = dests.size in 1..ZeroDownTracker.MAX_FACTS && aliveDests in 1..1000 && windowSeconds in 10..600 && reportId.length == 32 &&
            dests.all { it.net.isNotEmpty() && it.port in 1..65535 && it.flows in 1..1000 && it.silentSeconds in 1..86400 &&
                (it.seenFlows == 0 || it.seenFlows in it.flows..100_000) }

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
        put("alive_dests", aliveDests)
        put("dests", buildJsonArray {
            dests.forEach { d ->
                add(buildJsonObject {
                    put("net", d.net); put("port", d.port); put("flows", d.flows); put("silent_s", d.silentSeconds)
                    if (d.seenFlows > 0) put("seen_flows", d.seenFlows)
                })
            }
        })
    }

    companion object {
        const val KIND = "zero_down"
        const val SCHEMA = 1
    }
}
