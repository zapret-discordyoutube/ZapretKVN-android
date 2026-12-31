package io.github.zapretkvn.android.engines.failover

import io.github.zapretkvn.runtimelog.FlowSnap
import org.junit.Assert.assertEquals
import org.junit.Test

class TalkFlowsTest {
    /** The shapes of the field journal of a Discord call (2026-12-25): the voice on UDP 19295, its signalling and pages on TCP, QUIC of a page. */
    private fun flow(id: String, network: String, destination: String, outbound: String = "slow", closed: Long = 0) =
        FlowSnap(id, network, "", destination, "com.discord", outbound, 1_000, closed, 90_000, 120_000)

    @Test
    fun aCallLivesOnAndTheDownloadsAreAskedAgain() {
        val flows = listOf(
            flow("voice", "udp", "104.29.155.189:19295"), flow("signal", "tcp", "162.159.138.234:443"), flow("quic", "udp", "142.251.154.120:443"),
            flow("dns", "udp", "8.8.8.8:53"), flow("other", "tcp", "1.2.3.4:443", outbound = "new"), flow("over", "tcp", "1.2.3.4:443", closed = 2_000),
            flow("voice6", "udp", "[2606:4700::1]:19302"),
        )
        assertEquals(listOf("signal", "quic", "dns"), TalkFlows.toClose(flows, "slow"))
    }
}
