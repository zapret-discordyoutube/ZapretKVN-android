package io.github.zapretkvn.android.diagnostics

import io.github.zapretkvn.android.vpn.runtime.RuntimeErrorLogClientHandler
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureClassifier
import io.github.zapretkvn.android.vpn.runtime.hasTypedFailureCode
import org.junit.Assert.*
import org.junit.Test

class RuntimeErrorsTest {
    /** Real line from the owner's Windows 0.9 log (2026-11-30, c_4mt9w2g4gs): the program on the PC closed its own connection to the local proxy. */
    @Test
    fun aLocalClientClosingItsOwnConnectionIsEvidenceOnly() {
        val message = "ERROR inbound/http[http-in]: process connection from 127.0.0.1:13857: read http request: read tcp4 127.0.0.1:1391->127.0.0.1:13857: use of closed network connection"
        val failure = RuntimeErrors.capture("sing-box", "runtime", message)
        assertEquals("LOCAL_CLIENT_CONNECTION_CLOSED", failure.code)
        assertEquals("record_only", failure.action)
    }

    /**
     * A wrong password on our loopback SOCKS relay inbound is a local fact, never «the server refused the key» (vpnbot 2026-12-05: VLESS relay rows carried core_code auth;
     * a VLESS server never tells a client its key is wrong). Real lines of Xray 26.11.9 (676eaf6, the shipped core) on win10, curl with a wrong password to its password inbound.
     */
    @Test
    fun xrayRefusingALocalClientOnTheRelayInboundIsALocalCode() {
        listOf(
            "2026/12/05 08:23:23.625644 from tcp:127.0.0.1:50612 rejected  proxy/socks: invalid username or password",
            "2026/12/05 08:23:23.625644 [Info] [1605061256] app/proxyman/inbound: connection ends > proxy/socks: failed to read request > proxy/socks: invalid username or password",
        ).forEach { assertEquals("LOCAL_RELAY_AUTH_REJECTED", RuntimeErrors.capture("xray", "runtime", it).code) }
        assertEquals("TARGET_AUTH_REJECTED", RuntimeErrors.capture("hysteria", "runtime", "[hysteria][attempt=1 stage=remote_handshake] ERROR authentication failed").code)
    }

    /** What our own rules refuse is not a failure of the server (1554 and 1807 repeats a day in the reports of 2026-12-24). */
    @Test
    fun aRefusalOfOurOwnRulesIsEvidenceOnly() {
        listOf(
            "connection: open connection to 198.51.100.7:443 using outbound/block[block]: operation not permitted",
            "connection: listen packet connection using outbound/socks[proxy]: socks5: request rejected, code=7",
            "router: UDP is not supported by outbound: zapret-proxy",
        ).forEach {
            assertEquals("LOCAL_RULE_REFUSED", RuntimeErrors.capture("sing-box", "runtime", it).code)
            assertNull(RuntimeErrors.classifyForRecovery(it))
        }
        assertNotEquals("LOCAL_RULE_REFUSED", RuntimeErrors.capture("sing-box", "runtime", "open connection to 198.51.100.7:443 using outbound/socks[proxy]: socks5: request rejected, code=1").code)
    }

    @Test
    fun localSocketResetIsEvidenceButCannotStopHysteria() {
        val message = "WARN SOCKS5 TCP error: read tcp4 127.0.0.1:11809->127.0.0.1:28327: wsarecv: An existing connection was forcibly closed by the remote host."
        val failure = RuntimeErrors.capture("hysteria", "runtime", message)
        assertEquals("LOCAL_CLIENT_CONNECTION_CLOSED", failure.code)
        assertEquals("record_only", failure.action)
        assertEquals(message, failure.message)
        assertNull(HysteriaFailureClassifier.classify(message))
        assertEquals("LOCAL_PROCESS_EXITED", HysteriaFailureClassifier.classify(message, processExited = true)?.name)
        val journal = RuntimeErrorJournal()
        journal.record(failure, 100)
        assertNull(RuntimeErrors.bestEvidence(journal.forGeneration(0)))
        assertEquals(1, journal.forGeneration(0).size)
        assertEquals("TARGET_NETWORK_TIMEOUT", HysteriaFailureClassifier.classify("timeout: no recent network activity")?.name)
        assertEquals("TARGET_CONNECTION_CLOSED", HysteriaFailureClassifier.classify("read tcp 127.0.0.1:20->198.51.100.1:443: connection reset by peer")?.name)
    }

    @Test
    fun `QUIC stateless reset is a recoverable server failure while a plain connection close stays unclassified`() {
        assertEquals(
            "TARGET_NETWORK_TIMEOUT",
            HysteriaFailureClassifier.classify("outbound/hysteria2[a]: connection closed: received a stateless reset")?.name,
        )
        assertNull(HysteriaFailureClassifier.classify("outbound/hysteria2[a]: connection closed"))
    }

    @Test
    fun `dns sink connection failures are recorded but never surfaced as the tunnel error`() {
        val message =
            "ERROR[0005] [3288805208 5.0s] connection: open connection to 172.19.0.2:853 " +
                "using outbound/direct[direct]: dial wlan0 (47): dial tcp 172.19.0.2:853: i/o timeout"
        val failure = RuntimeErrors.capture("sing-box", "route", message)
        assertEquals("LOCAL_DNS_SINK_UNREACHABLE", failure.code)
        assertEquals("record_only", failure.action)
        assertNull("sink noise must not trigger recovery", HysteriaFailureClassifier.classify(message))

        val journal = RuntimeErrorJournal()
        journal.record(failure, 100)
        assertNull("sink noise must never be surfaced as evidence", RuntimeErrors.bestEvidence(journal.forGeneration(0)))
        assertEquals(1, journal.forGeneration(0).size)

        // A genuine timeout to a public target still classifies as a real failure.
        assertEquals(
            "TARGET_NETWORK_TIMEOUT",
            RuntimeErrors.capture("sing-box", "dial", "dial tcp 198.51.100.7:443: i/o timeout").code,
        )
    }

    @Test
    fun `destination refused by an authenticated server is evidence and never recovery`() {
        for (message in listOf(
            // sing-box/sing-quic hysteria2 outbound: the server reported a failed dial.
            "outbound/hysteria2[hy]: remote error: dial tcp4 8.8.8.8:443: connect: connection refused",
            "outbound/hysteria2[hy]: remote error: dial udp4 9.9.9.9:443: connect: connection refused",
            "outbound/hysteria2[hy]: remote error: access denied by policy",
            // Official Hysteria client (Windows sidecar) uses the same shared catalog.
            "WARN\tSOCKS5 TCP error\t{\"reqAddr\": \"dns.google:443\", \"error\": \"dial error: connection refused\"}",
        )) {
            val failure = RuntimeErrors.capture("sing-box", "runtime", message)
            assertEquals(message, "TARGET_DESTINATION_UNREACHABLE", failure.code)
            assertEquals(message, "record_only", failure.action)
            assertNull(message, HysteriaFailureClassifier.classify(message))
            assertNull(message, HysteriaFailureClassifier.classifyRuntime(message))
            val journal = RuntimeErrorJournal()
            journal.record(failure, 100)
            assertNull(message, RuntimeErrors.bestEvidence(journal.forGeneration(0)))
        }
        // Transport and TLS failures keep their recovery policy.
        assertEquals("TARGET_TLS_REJECTED", HysteriaFailureClassifier.classify("remote error: tls: bad certificate")?.name)
        assertEquals(
            "TARGET_NETWORK_TIMEOUT",
            HysteriaFailureClassifier.classify("connect error: timeout: no recent network activity")?.name,
        )
    }

    @Test
    fun originalMessagesAreNotReplacedWithDiagnosis() {
        val message = "unrecognized upstream error 781"
        val failure = RuntimeErrors.capture("xray", "dial", message)
        assertEquals(message, failure.message)
        assertEquals("CORE_UNCLASSIFIED", failure.code)
        assertEquals("", failure.targetId)
    }

    @Test
    fun officialAndEmbeddedPinErrorsUseOneCode() {
        for (message in listOf("server certificate SHA-256 mismatch", "no certificate matches the pinned hash")) {
            val failure = RuntimeErrors.capture("hysteria", "handshake", message)
            assertEquals("TARGET_PIN_MISMATCH", failure.code)
            assertEquals(message, failure.message)
        }
    }

    @Test
    fun errorsDoNotShareTrafficLogLimitAndRepeatsRemainCounted() {
        val journal = RuntimeErrorJournal()
        repeat(2100) { index ->
            journal.record(RuntimeErrors.capture("sing-box", "dial", "error $index", sessionGeneration = 3), index.toLong())
        }
        journal.record(RuntimeErrors.capture("sing-box", "dial", "error 0", sessionGeneration = 3), 2100)
        val records = journal.forGeneration(3)
        assertEquals(2100, records.size)
        assertEquals(2L, records.first().occurrences)
        assertEquals("error 0", records.first().failure.message)
        assertTrue(journal.forGeneration(4).isEmpty())
    }

    @Test
    fun iniKeysAreRedactedEvenWithWhitespace() {
        val message = "PrivateKey = synthetic-private-key\nHeaderProtectionKey = synthetic-header-key"
        val failure = RuntimeErrors.capture("wireguard", "config", message)
        assertFalse(failure.message.contains("synthetic"))
        assertTrue(failure.message.contains("HeaderProtectionKey"))
    }

    @Test
    fun exceptionCauseIsRetainedWithoutGuessingServerState() {
        val error = IllegalStateException("readiness failed", java.io.IOException("read: connection reset by peer"))
        assertEquals("readiness failed\nCaused by: read: connection reset by peer", RuntimeErrors.describe(error))
    }

    @Test
    fun requestedCommandLogCloseIsNotAnErrorButSameRemoteCancellationIs() {
        val message = "rpc error: code = Canceled desc = context canceled"
        assertNull(RuntimeErrors.commandLogFailure(8, message, expectedClose = true))
        val unexpected = requireNotNull(RuntimeErrors.commandLogFailure(8, message, expectedClose = false))
        assertEquals("LOCAL_CONTROL_PLANE_UNAVAILABLE", unexpected.code)
        assertEquals("libbox-command-log", unexpected.component)
        assertEquals("CommandLog: $message", unexpected.message)
        assertEquals("stop", unexpected.action)
    }

    @Test
    fun realCommandLogCallbackDoesNotInsertCancellationIntoCoreErrorStream() {
        val errors = mutableListOf<String>()
        val disconnects = mutableListOf<String>()
        val handler = RuntimeErrorLogClientHandler(
            generation = 8,
            onLogs = { _, _ -> },
            onEntry = { _, message -> errors += message },
            onConnected = {},
            onDisconnected = { disconnects += it },
        )
        val original = "rpc error: code = Canceled desc = context canceled"
        handler.disconnected(original)
        assertEquals(listOf(original), disconnects)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun cleanupCannotReplaceCapturedTimeoutWithLateCancellation() {
        val journal = RuntimeErrorJournal()
        val timeout = RuntimeErrors.capture("hysteria2", "https_probe", "timeout: no recent network activity", 8)
        journal.record(timeout, 100)
        val original = java.io.IOException("Read timed out")
        val failure = RuntimeStartupFailure(original, RuntimeErrors.bestEvidence(journal.forGeneration(8)))
        journal.record(RuntimeErrors.capture("sing-box", "runtime", "context canceled", 8), 120)
        assertEquals(timeout, RuntimeErrors.startupEvidence(failure, journal.forGeneration(8)))
        assertSame(original, failure.cause)
        assertEquals("Read timed out", RuntimeErrors.describe(failure))
    }

    @Test
    fun noCoreFailureBeforeCleanupMeansKeepOriginalHttpsError() {
        val original = java.io.IOException("cloudflare:Read timed out; gstatic:Read timed out; google:Read timed out")
        val failure = RuntimeStartupFailure(original, null)
        val journal = RuntimeErrorJournal()
        journal.record(RuntimeErrors.capture("sing-box", "runtime", "context canceled", 8), 120)
        assertNull(RuntimeErrors.startupEvidence(failure, journal.forGeneration(8)))
        assertEquals(original.message, RuntimeErrors.describe(failure))
    }

    @Test
    fun `quic stream cancellation with error code 0 is record only noise`() {
        val esc = "\u001B"
        for (message in listOf(
            "connection: connection download closed: stream 4 canceled by local with error code 0",
            "connection: connection upload closed: stream 12 canceled by remote with error code 0",
            "$esc[31mERROR$esc[0m[0123] [sing-box][dns_android] connection: connection download closed: " +
                "stream 4 canceled by local with error code 0$esc[0m",
            "connection: connection upload closed",
        )) {
            val failure = RuntimeErrors.capture("sing-box", "runtime", message)
            assertEquals(message, "CORE_STREAM_CANCELED", failure.code)
            assertEquals(message, "record_only", failure.action)
            assertTrue(message, RuntimeErrors.isBenignStreamCancel(failure))
            assertNull(message, RuntimeErrors.classifyForRecovery(message))
            val journal = RuntimeErrorJournal()
            journal.record(failure, 100)
            assertNull(message, RuntimeErrors.bestEvidence(journal.forGeneration(0)))
            assertNull(message, RuntimeErrors.bestEvidence(journal.forGeneration(0), hasTypedFailure = true))
        }
        // Closure with a real cause or non-zero code is still a genuine signal.
        for (message in listOf(
            "connection: connection download closed: stream 4 canceled by remote with error code 268",
            "connection: connection upload closed: write: i/o timeout",
        )) {
            assertFalse(message, RuntimeErrors.isBenignStreamCancel(RuntimeErrors.capture("sing-box", "runtime", message)))
        }
    }

    @Test
    fun `unclassified core noise without target never replaces a typed startup failure`() {
        val noise = RuntimeErrors.capture(
            "sing-box", "health", "unrecognized core line 17", sessionGeneration = 5, level = 2,
        )
        val journal = RuntimeErrorJournal()
        journal.record(noise, 100)
        val typed = io.github.zapretkvn.android.network.probes.VpnDnsHealthException("DNS-проба не прошла")
        // Without a typed code the unknown ERROR line stays visible as before.
        assertEquals(noise, RuntimeErrors.bestEvidence(journal.forGeneration(5)))
        assertNull(RuntimeErrors.bestEvidence(journal.forGeneration(5), hasTypedFailure = true))
        assertNull(RuntimeErrors.startupEvidence(typed, journal.forGeneration(5), hasTypedFailure = true))
        assertEquals(noise, RuntimeErrors.startupEvidence(typed, journal.forGeneration(5)))
        // A target-tagged or classified failure may still serve as reference evidence.
        val tls = RuntimeErrors.capture("sing-box", "tls", "tls: bad certificate", 5, targetId = "hy")
        journal.record(tls, 200)
        assertEquals(tls, RuntimeErrors.bestEvidence(journal.forGeneration(5), hasTypedFailure = true))
    }

    @Test
    fun `dns 200 keeps its code and message when core evidence exists`() {
        val error = io.github.zapretkvn.android.network.probes.VpnDnsHealthException("DNS-проба через VPN не ответила")
        val state = VpnFailureStates.from(error)
        assertEquals("DNS-200", state.code)
        assertEquals("DNS-проба через VPN не ответила", state.message)
        assertTrue(error.hasTypedFailureCode())
    }
}
