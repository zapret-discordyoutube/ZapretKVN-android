package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeProgress
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencyUnsupportedReason
import io.github.zapretkvn.android.vpn.RuntimeSelectorGroup
import io.github.zapretkvn.android.vpn.lastSample
import io.github.zapretkvn.android.vpn.markStale
import io.github.zapretkvn.android.vpn.restoreAfterCancellation

internal object LatencyProbeReducer {
    data class BeginResult(
        val groups: List<RuntimeSelectorGroup>,
        val started: Boolean,
    )

    fun begin(
        groups: List<RuntimeSelectorGroup>,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
        /** Только эти серверы группы (страна, результаты поиска); null — вся группа. */
        only: Set<String>? = null,
    ): BeginResult {
        if (groups.any { it.probeProgress?.running == true }) return BeginResult(groups, false)
        var started = false
        val updated = groups.map { group ->
            if (group.tag != groupTag || group.items.isEmpty()) return@map group
            val nestedTypes = setOf("selector", "urltest")
            val probed = group.items.filter { only == null || it.tag in only }
            if (probed.isEmpty()) return@map group
            val relayUnsupported = probed.count { it.type.lowercase() in nestedTypes }
            started = true
            group.copy(
                probeProgress = LatencyProbeProgress(
                    requestId = requestId,
                    networkIdentity = networkIdentity,
                    relayCompleted = relayUnsupported,
                    relayTotal = probed.size,
                    running = true,
                ),
                items = group.items.map { item ->
                    if (only != null && item.tag !in only) return@map item
                    val nested = item.type.lowercase() in nestedTypes
                    item.copy(
                        relay = if (nested) {
                            LatencyProbeState.Unsupported(LatencyUnsupportedReason.NestedGroup)
                        } else {
                            LatencyProbeState.Running(item.relay.lastSample(), item.relay as? LatencyProbeState.Failed)
                        },
                    )
                },
            )
        }
        return BeginResult(updated, started)
    }

    fun publishBatch(
        groups: List<RuntimeSelectorGroup>,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
        relay: Map<String, LatencyProbeState>,
    ): List<RuntimeSelectorGroup> = groups.map { group ->
        val progress = group.probeProgress
        if (!progress.matches(group, requestId, groupTag, networkIdentity, requireRunning = true)) {
            return@map group
        }
        checkNotNull(progress)
        var relayCompleted = progress.relayCompleted
        group.copy(
            items = group.items.map { item ->
                val relayState = relay[item.tag]
                if (relayState != null && item.relay is LatencyProbeState.Running) relayCompleted++
                item.copy(relay = relayState ?: item.relay)
            },
            probeProgress = progress.copy(
                relayCompleted = relayCompleted.coerceAtMost(progress.relayTotal),
            ),
        )
    }

    fun complete(
        groups: List<RuntimeSelectorGroup>,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
    ): List<RuntimeSelectorGroup> = groups.map { group ->
        val progress = group.probeProgress
        if (progress.matches(group, requestId, groupTag, networkIdentity, requireRunning = true)) {
            group.copy(probeProgress = checkNotNull(progress).copy(running = false))
        } else {
            group
        }
    }

    fun cancel(
        groups: List<RuntimeSelectorGroup>,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
    ): List<RuntimeSelectorGroup> = groups.map { group ->
        val progress = group.probeProgress
        if (!progress.matches(group, requestId, groupTag, networkIdentity, requireRunning = true)) {
            return@map group
        }
        group.copy(
            probeProgress = null,
            items = group.items.map { item ->
                item.copy(relay = item.relay.restoreAfterCancellation())
            },
        )
    }

    /**
     * The user's pick of [outboundTag] was rolled back because the server did not answer: its row says so («Нет ответа»,
     * the last good measurement stays as «было 146 мс»), instead of keeping a stale number that invites picking it again.
     */
    fun markUnreachable(
        groups: List<RuntimeSelectorGroup>,
        groupTag: String,
        outboundTag: String,
        nowEpochMillis: Long,
    ): List<RuntimeSelectorGroup> = groups.map { group ->
        if (group.tag != groupTag) return@map group
        group.copy(
            items = group.items.map { item ->
                if (item.tag != outboundTag) item
                else item.copy(
                    relay = LatencyProbeState.Failed(LatencyFailure.NoResponse, item.relay.lastSample(), nowEpochMillis),
                )
            },
        )
    }

    fun markStale(groups: List<RuntimeSelectorGroup>): List<RuntimeSelectorGroup> = groups.map { group ->
        group.copy(
            probeProgress = null,
            items = group.items.map { item ->
                item.copy(relay = item.relay.markStale())
            },
        )
    }

    private fun LatencyProbeProgress?.matches(
        group: RuntimeSelectorGroup,
        requestId: Long,
        groupTag: String,
        networkIdentity: String,
        requireRunning: Boolean,
    ): Boolean = group.tag == groupTag && this != null &&
        this.requestId == requestId && this.networkIdentity == networkIdentity &&
        (!requireRunning || running)
}
