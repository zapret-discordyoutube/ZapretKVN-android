package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.ui.home.ReportButtonState
import io.github.zapretkvn.android.ui.home.toUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProbeTargetsTest {
    private val config = ParsedConfig.parse(
        """
        {"outbounds":[
          {"type":"vless","tag":"nl","server":"nl.node.example","server_port":8443,
           "tls":{"enabled":true,"server_name":"www.microsoft.com","reality":{"enabled":true}}},
          {"type":"vless","tag":"plain","server":"203.0.113.7","server_port":80,"transport":{"type":"ws","path":"/"}},
          {"type":"hysteria2","tag":"hy","server":"hy.node.example","server_port":443,
           "tls":{"enabled":true,"server_name":"hy.node.example"}},
          {"type":"vless","tag":"h3","server":"h3.node.example","server_port":443,
           "tls":{"enabled":true,"server_name":"h3.node.example","alpn":["h3"]},"transport":{"type":"xhttp"}},
          {"type":"selector","tag":"proxy","outbounds":["nl","hy"]}
        ],
        "endpoints":[{"type":"wireguard","tag":"awg","peers":[{"address":"198.51.100.9","port":51820}]}]}
        """.trimIndent(),
    )

    @Test
    fun aRealityServerIsProbedWithItsTlsName() {
        assertEquals(
            ProbeTarget("nl.node.example", 8443, "www.microsoft.com", usesTls = true, udp = false, protocol = "vless", transport = "tcp", security = "reality", helloKind = "chrome"),
            ProbeTargets.of(config, "nl"),
        )
        assertEquals(
            ProbeTarget("203.0.113.7", 80, null, usesTls = false, udp = false, protocol = "vless", transport = "ws", security = "none"),
            ProbeTargets.of(config, "plain"),
        )
    }

    @Test
    fun udpServersHaveNoTcpTlsStep() {
        assertEquals(
            ProbeTarget("hy.node.example", 443, "hy.node.example", usesTls = false, udp = true, protocol = "hysteria2", transport = "quic", security = "tls"),
            ProbeTargets.of(config, "hy"),
        )
        assertEquals(
            ProbeTarget("198.51.100.9", 51820, null, usesTls = false, udp = true, protocol = "wireguard", transport = "udp", security = "none"),
            ProbeTargets.of(config, "awg"),
        )
        // the obfuscation of AmneziaWG makes it another protocol for the reports
        val masked = ParsedConfig.parse("""{"endpoints":[{"type":"wireguard","tag":"a","amnezia":{"jc":4},"peers":[{"address":"198.51.100.9","port":51820}]}]}""")
        assertEquals("awg", ProbeTargets.of(masked, "a")?.protocol)
    }

    @Test
    fun theCarrierIsWhatTheFirstHopRunsOver() {
        assertEquals("tcp", ProbeTargets.of(config, "nl")?.carrier)
        assertEquals("udp", ProbeTargets.of(config, "hy")?.carrier)
        assertEquals("udp", ProbeTargets.of(config, "awg")?.carrier)
        // XHTTP over HTTP/3 only: QUIC, so UDP (vpnbot «carrier», schema 3).
        assertEquals("udp", ProbeTargets.of(config, "h3")?.carrier)
    }

    /** Whose TLS hello goes to the entry: the browser the config names, chrome where Xray gets no name, nothing where there is no TLS over TCP. */
    @Test
    fun theHelloIsNamedFromTheConfig() {
        fun kind(outbound: String) = ProbeTargets.of(ParsedConfig.parse("""{"outbounds":[$outbound]}"""), "x")?.helloKind
        assertEquals("firefox", kind("""{"type":"vless","tag":"x","server":"a.example","server_port":443,"tls":{"enabled":true,"utls":{"enabled":true,"fingerprint":"firefox"}},"transport":{"type":"grpc"}}"""))
        assertEquals("chrome", kind("""{"type":"naive","tag":"x","server":"a.example","server_port":443}"""))
        assertEquals("other", kind("""{"type":"http","tag":"x","server":"a.example","server_port":443,"tls":{"enabled":true}}"""))
        assertEquals(listOf("chrome", "", "", "", ""), listOf("nl", "plain", "hy", "h3", "awg").map { ProbeTargets.of(config, it)?.helloKind })
    }

    @Test
    fun groupsAndUnknownTagsAreNotTargets() {
        assertNull(ProbeTargets.of(config, "proxy"))
        assertNull(ProbeTargets.of(config, "missing"))
    }

    @Test
    fun theScreenHidesTheButtonForForeignServersAndAfterSending() {
        fun ui(status: SendStatus) = FailureReport(1, checking = false, diagnosisText = "x", detail = null, status = status)
        assertEquals(ReportButtonState.Hidden, ui(SendStatus.NotOurs).toUi().button)
        assertEquals(ReportButtonState.Sent, ui(SendStatus.Sent).toUi().button)
        assertEquals(ReportButtonState.Queued, ui(SendStatus.Queued).toUi().button)
        assertEquals("x", ui(SendStatus.Available).toUi().diagnosis)
    }
}
