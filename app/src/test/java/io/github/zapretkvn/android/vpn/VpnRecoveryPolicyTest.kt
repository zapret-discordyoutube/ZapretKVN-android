package io.github.zapretkvn.android.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRecoveryPolicyTest {
    @Test
    fun `missing physical network waits for a network event instead of failing`() {
        assertEquals(
            VpnRecoveryDecision.AwaitNetwork,
            VpnRecoveryPolicy.decide(failureCode = "NET-101", attempt = 0),
        )
        assertEquals(
            VpnRecoveryDecision.AwaitNetwork,
            VpnRecoveryPolicy.decide(failureCode = "NET-101", attempt = 2),
        )
    }

    @Test
    fun `a failure on a network without internet waits for Android to confirm the network instead of failing`() {
        // owner 2026-12-19: the connect failed because the network had no internet (a timeout, not NET-101): the app connects by itself once the network works
        assertEquals(
            VpnRecoveryDecision.RetryAfter(4_000L),   // or at once when Android confirms the network
            VpnRecoveryPolicy.decide(failureCode = "VPN-120", attempt = 0, networkWithoutInternet = true),
        )
        assertEquals(VpnRecoveryDecision.Terminal, VpnRecoveryPolicy.decide(failureCode = "VPN-120", attempt = 0))   // with internet it is the server's failure
        assertEquals(   // some networks are never confirmed: the pause grows, the VPN does not give up
            VpnRecoveryDecision.RetryAfter(32_000L),
            VpnRecoveryPolicy.decide(failureCode = "VPN-120", attempt = VpnRecoveryPolicy.MAX_ATTEMPTS, networkWithoutInternet = true),
        )
        assertEquals(   // the portal needs the person
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(failureCode = "NET-110", attempt = 0, networkWithoutInternet = true),
        )
    }

    @Test
    fun `captive portal stays terminal because only the user can clear it`() {
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(failureCode = "NET-110", attempt = 0),
        )
    }

    @Test
    fun `transient bootstrap failures retry with growing backoff`() {
        assertEquals(
            VpnRecoveryDecision.RetryAfter(1_000L),
            VpnRecoveryPolicy.decide(failureCode = "NET-102", attempt = 0),
        )
        assertEquals(
            VpnRecoveryDecision.RetryAfter(2_000L),
            VpnRecoveryPolicy.decide(failureCode = "DNS-101", attempt = 1),
        )
        assertEquals(
            VpnRecoveryDecision.RetryAfter(4_000L),
            VpnRecoveryPolicy.decide(failureCode = "DNS-105", attempt = 2),
        )
    }

    @Test
    fun `vpn dns probe failure retries but stays bounded`() {
        assertEquals(
            VpnRecoveryDecision.RetryAfter(1_000L),
            VpnRecoveryPolicy.decide(failureCode = "DNS-200", attempt = 0),
        )
        assertEquals(
            VpnRecoveryDecision.RetryAfter(4_000L),
            VpnRecoveryPolicy.decide(failureCode = "DNS-200", attempt = 2),
        )
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(failureCode = "DNS-200", attempt = VpnRecoveryPolicy.MAX_ATTEMPTS),
        )
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(
                failureCode = "DNS-200",
                attempt = 0,
                totalAttempts = VpnRecoveryPolicy.MAX_TOTAL_ATTEMPTS,
            ),
        )
    }

    @Test
    fun `backoff never exceeds the ceiling`() {
        assertEquals(VpnRecoveryPolicy.MAX_DELAY_MILLIS, VpnRecoveryPolicy.backoffMillis(10))
        assertEquals(VpnRecoveryPolicy.MAX_DELAY_MILLIS, VpnRecoveryPolicy.backoffMillis(64))
        assertTrue(VpnRecoveryPolicy.backoffMillis(0) >= VpnRecoveryPolicy.BASE_DELAY_MILLIS)
    }

    @Test
    fun `failures that need the user stay terminal`() {
        listOf("DNS-102", "DNS-110", "VPN-120", "VPN-200", "NET-110", "").forEach { code ->
            assertEquals(
                "код $code не должен переподключаться сам",
                VpnRecoveryDecision.Terminal,
                VpnRecoveryPolicy.decide(failureCode = code, attempt = 0),
            )
        }
    }

    @Test
    fun `network change under a running attempt makes an uncoded failure transient`() {
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(
                failureCode = "",
                attempt = 0,
                networkChangedDuringAttempt = false,
            ),
        )
        assertEquals(
            VpnRecoveryDecision.RetryAfter(1_000L),
            VpnRecoveryPolicy.decide(
                failureCode = "",
                attempt = 0,
                networkChangedDuringAttempt = true,
            ),
        )
    }

    @Test
    fun `network change does not retry a typed data plane failure`() {
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(
                failureCode = "VPN-200",
                attempt = 0,
                networkChangedDuringAttempt = true,
            ),
        )
    }

    @Test
    fun `consecutive attempts on one network are bounded`() {
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(
                failureCode = "DNS-101",
                attempt = VpnRecoveryPolicy.MAX_ATTEMPTS,
            ),
        )
    }

    @Test
    fun `flapping networks cannot restart forever`() {
        // Счётчик подряд идущих попыток обнуляется на каждой новой сети,
        // поэтому серию ограничивает только общий потолок.
        assertEquals(
            VpnRecoveryDecision.Terminal,
            VpnRecoveryPolicy.decide(
                failureCode = "NET-102",
                attempt = 0,
                totalAttempts = VpnRecoveryPolicy.MAX_TOTAL_ATTEMPTS,
            ),
        )
    }

    /** The emulator on 2026-12-31: the network came back for two seconds, the start found no server without a network, and VPN-200 ended the VPN for good. */
    @Test
    fun `without a network every failure waits for one, however often it happened`() {
        listOf("VPN-200", "VPN-120", "DNS-200", "NET-101", "", "SRV-100").forEach { code ->
            assertEquals(code, VpnRecoveryDecision.AwaitNetwork, VpnRecoveryPolicy.decide(failureCode = code, attempt = 3, totalAttempts = 40, noNetwork = true))
        }
        assertEquals(VpnRecoveryDecision.Terminal, VpnRecoveryPolicy.decide(failureCode = "CFG-120", attempt = 0, noNetwork = true))
    }

    @Test
    fun `a VPN that has worked is tried again after a growing pause and never given up`() {
        val pauses = (0..9).map { VpnRecoveryPolicy.decide(failureCode = "VPN-200", attempt = it, workedBefore = true) as VpnRecoveryDecision.RetryAfter }
        assertEquals(listOf(4L, 8, 16, 32, 64, 128, 256, 300, 300, 300), pauses.map { it.delayMillis / 1_000 })
        assertEquals("a slow DNS is asked again soon", VpnRecoveryDecision.RetryAfter(1_000L), VpnRecoveryPolicy.decide(failureCode = "DNS-200", attempt = 0, workedBefore = true))
        listOf("CFG-101", "CFG-121", "VPN-101").forEach { code ->
            assertEquals(code, VpnRecoveryDecision.Terminal, VpnRecoveryPolicy.decide(failureCode = code, attempt = 0, workedBefore = true))
        }
        assertEquals("the portal is over once the person has signed in", VpnRecoveryDecision.RetryAfter(4_000L), VpnRecoveryPolicy.decide(failureCode = "NET-110", attempt = 0, workedBefore = true))
    }
}
