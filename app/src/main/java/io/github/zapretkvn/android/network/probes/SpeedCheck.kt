package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Which servers «Проверить скорость» measures (user request 2026-12-13, «sort not only by ping but by speed»). Pure: the speed check
 * is a real download through each server, so it takes the [LIMIT] servers that answered the ping best (fastest first), then those never
 * pinged; a server whose ping failed is skipped (a download through it would only burn the time). Groups inside groups are skipped.
 */
object SpeedCheckPlan {
    const val LIMIT = 8

    fun pick(items: List<RuntimeOutboundItem>, only: Set<String>?, limit: Int = LIMIT): List<String> {
        val members = items.filter { only == null || it.tag in only }.filterNot { isGroup(it.type) }
        val answered = members.mapNotNull { item ->
            (item.relay as? LatencyProbeState.Success)?.let { item.tag to it.sample.millis }
        }.sortedBy { it.second }.map { it.first }
        val untested = members.filter { it.relay == LatencyProbeState.NotTested }.map { it.tag }
        return (answered + untested).distinct().take(limit)
    }

    private fun isGroup(type: String): Boolean = type.lowercase() in setOf("selector", "urltest", "url-test", "fallback", "loadbalance")

    /** The same file and limits as the smart check and the Windows app (VpnThroughputProbe), so the numbers mean the same thing. */
    const val URL = VpnThroughputProbe.DOWNLOAD_URL
    const val MAX_BYTES = VpnThroughputProbe.MAX_BYTES
    const val MAX_MILLIS = VpnThroughputProbe.MAX_TRANSFER_MILLIS.toInt()

    /** A pause between two servers, never an even rhythm (like the ping check's 10-20 s, shorter: a speed check is asked for by hand). */
    fun gapMillis(random: Random = Random.Default): Long = random.nextLong(4_000, 8_001)
}

/**
 * Runs one speed check at a time: each server in turn downloads the test file inside the core ([measure], the core's
 * `CommandServer.probeOutboundSpeed`), the user's traffic never moves. Holds the probe lane per server as a throughput probe,
 * so a connect or the ping check is not slowed by it. [onResult] gets tag -> bytes per second (null = no number).
 */
internal class SpeedCheckCoordinator(
    private val scope: CoroutineScope,
    private val lane: ProbeLane?,
    private val measure: (tag: String) -> Long?,
    private val onResult: (tag: String, bytesPerSecond: Long?) -> Unit,
    private val onFinished: (measured: Int, total: Int, best: Pair<String, Long>?) -> Unit,
) {
    private var job: Job? = null
    private val running = AtomicBoolean(false)

    val active: Boolean get() = running.get()

    fun start(tags: List<String>) {
        if (tags.isEmpty()) return
        job?.cancel()
        running.set(true)
        job = scope.launch {
            var measured = 0
            var best: Pair<String, Long>? = null
            try {
                tags.forEachIndexed { index, tag ->
                    if (index > 0) delay(SpeedCheckPlan.gapMillis())
                    val value = runOne(tag)
                    onResult(tag, value)
                    if (value != null) {
                        measured++
                        if (best == null || value > best!!.second) best = tag to value
                    }
                }
                onFinished(measured, tags.size, best)
            } finally {
                running.set(false)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        running.set(false)
    }

    private suspend fun runOne(tag: String): Long? {
        val block: suspend () -> Long? = { withContext(Dispatchers.IO) { runCatching { measure(tag) }.getOrNull() } }
        val lane = lane ?: return block()
        return when (val run = lane.runPreemptible(ProbeLane.Owner.Throughput, LANE_WAIT_MILLIS, block)) {
            is LaneRun.Done -> run.value
            LaneRun.Preempted, LaneRun.Timeout -> null
        }
    }

    private companion object {
        const val LANE_WAIT_MILLIS = 20_000L
    }
}
