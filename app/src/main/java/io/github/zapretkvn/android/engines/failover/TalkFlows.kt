package io.github.zapretkvn.android.engines.failover

import io.github.zapretkvn.runtimelog.FlowSnap

/**
 * What stays open when the app itself moves to a faster server (the speed check, slow YouTube). A download on the slow server is closed, so that the
 * program asks for the rest through the new one; a call or a game is a UDP talk that would be cut for nothing: it does not need the speed and lives on
 * where it began. QUIC (443) and DNS are no talks. The same rule as Windows `TalkFlows`.
 */
internal object TalkFlows {
    private val NOT_A_TALK = setOf("53", "443", "853")

    fun isTalk(flow: FlowSnap): Boolean = flow.network == "udp" && flow.destination.substringAfterLast(':') !in NOT_A_TALK

    /** A socket that only asked something (a time server, a probe) is no talk that a restart would cut. */
    fun goesOn(flow: FlowSnap): Boolean = isTalk(flow) && flow.closedAtEpochMillis == 0L && flow.uplink >= TALK_BYTES && flow.downlink >= TALK_BYTES

    private const val TALK_BYTES = 10_000L

    /** The flows of the server that is left which are closed. */
    fun toClose(flows: List<FlowSnap>, leftServer: String): List<String> = flows.filter { it.outbound == leftServer && it.closedAtEpochMillis == 0L && !isTalk(it) }.map { it.id }
}
