package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.vpn.runtime.ListedServerCheck.Verdict
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The lines are the core's own, taken on 2026-12-26 from a real AmneziaWG server and from the same one asked on a port where nobody listens. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ListedServerCheckTest {
    private val live = """
        DEBUG[0000] endpoint/wireguard[awg]: routine: handshake worker 6 - started
        DEBUG[0000] endpoint/wireguard[awg]: peer(chBs…LdDo) - sending keepalive packet
        DEBUG[0000] endpoint/wireguard[awg]: peer(chBs…LdDo) - sending handshake initiation
        DEBUG[0000] endpoint/wireguard[awg]: peer(chBs…LdDo) - received handshake response
    """.trimIndent().lines()
    private val silent = """
        DEBUG[0000] endpoint/wireguard[awg]: routine: handshake worker 11 - started
        DEBUG[0000] endpoint/wireguard[awg]: peer(chBs…LdDo) - sending handshake initiation
        DEBUG[0005] endpoint/wireguard[awg]: peer(chBs…LdDo) - handshake did not complete after 5 seconds, retrying (try 2)
        DEBUG[0005] endpoint/wireguard[awg]: peer(chBs…LdDo) - sending handshake initiation
        DEBUG[0010] endpoint/wireguard[awg]: peer(chBs…LdDo) - handshake did not complete after 5 seconds, retrying (try 2)
        DEBUG[0010] endpoint/wireguard[awg]: peer(chBs…LdDo) - sending handshake initiation
    """.trimIndent().lines()

    private fun answers(lines: List<String>) = WireGuardAnswers().also { lines.forEach(it::note) }

    @Test
    fun `an answered handshake is the proof and nothing is waited for`() = runTest {
        assertEquals(Verdict.Answered, ListedServerCheck.await(answers(live), "awg", 15_000))
        assertEquals(0, currentTime)
        assertEquals("another server's answer", Verdict.Unknown, ListedServerCheck.await(answers(live), "other", 15_000))
    }

    @Test
    fun `an answer that comes later ends the waiting at once`() = runTest {
        val said = answers(silent.take(4))
        launch { delay(7_000); live.forEach(said::note) }
        assertEquals(Verdict.Answered, ListedServerCheck.await(said, "awg", 15_000))
        assertEquals(7_000, currentTime)
    }

    @Test
    fun `a server asked again and again without an answer is silent only after the whole wait`() = runTest {
        val said = answers(silent)
        assertEquals(3, said.asked("awg"))
        assertEquals(Verdict.Silent, ListedServerCheck.await(said, "awg", 15_000))
        assertEquals(15_000, currentTime)
    }

    @Test
    fun `without evidence the server is not blamed`() = runTest {
        assertEquals(Verdict.Unknown, ListedServerCheck.await(answers(emptyList()), "awg", 60_000))
        assertEquals("asked once", Verdict.Unknown, ListedServerCheck.await(answers(silent.take(3)), "awg", 60_000))
    }

    private fun config(allowed: String) = ParsedConfig.parse(
        """{"endpoints":[{"type":"wireguard","tag":"amneziawg-out","peers":[{"address":"198.51.100.9","port":51820,"allowed_ips":[$allowed]}]}],
           "outbounds":[{"type":"direct","tag":"direct"}],
           "route":{"rules":[{"action":"route","outbound":"amneziawg-out","ip_cidr":[$allowed]}],"final":"direct"}}""",
    )

    @Test
    fun `only a config with a list of networks needs it`() {
        val server = "amneziawg-out" to "wireguard"
        assertEquals(ListedServerCheck.Target("amneziawg-out", "10.8.0.1"), ListedServerCheck.target(config("\"10.8.0.0/24\",\"fd00::/64\""), server))
        assertNull("the whole traffic goes through it", ListedServerCheck.target(config("\"0.0.0.0/0\",\"::/0\""), server))
        assertNull("not a WireGuard server", ListedServerCheck.target(config("\"10.8.0.0/24\""), "amneziawg-out" to "vless"))
        assertNull(ListedServerCheck.target(config("\"10.8.0.0/24\""), null))
    }

    @Test
    fun `the byte goes to an address of the list`() {
        assertEquals("10.8.0.7", ListedServerCheck.hostOf("10.8.0.7/32"))
        assertEquals("128.0.0.1", ListedServerCheck.hostOf("128.0.0.0/1"))
        assertEquals("192.168.1.4", ListedServerCheck.hostOf("192.168.1.4/31"))
        assertEquals("192.168.1.5", ListedServerCheck.hostOf("192.168.1.5"))
        for (none in listOf("0.0.0.0/1", "127.0.0.0/8", "224.0.0.0/4", "nl.node.example/32", "", "10.0.0.0/99")) assertNull(none, ListedServerCheck.hostOf(none))
    }
}
