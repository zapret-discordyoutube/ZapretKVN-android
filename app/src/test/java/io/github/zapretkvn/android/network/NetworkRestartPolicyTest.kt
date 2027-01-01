package io.github.zapretkvn.android.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRestartPolicyTest {
    @Test
    fun `transient change that returns to session baseline cancels restart`() {
        val baseline = "wifi-a"

        assertEquals(
            NetworkRestartDecision.DebounceRestart,
            NetworkRestartPolicy.decide(baseline, "no-network"),
        )
        assertEquals(
            NetworkRestartDecision.KeepSession,
            NetworkRestartPolicy.decide(baseline, baseline),
        )
    }

    @Test
    fun `stable different network still requests controlled restart`() {
        assertEquals(
            NetworkRestartDecision.DebounceRestart,
            NetworkRestartPolicy.decide("wifi-a", "mobile-b"),
        )
    }

    @Test
    fun `restart waits longer while the new network is still settling`() {
        val plan = NetworkRestartPolicy.plan(
            sessionBaseline = "mobile-a",
            observed = "wifi-b",
            observedSettled = false,
            waitedMillis = 0,
        )

        assertEquals(NetworkRestartDecision.DebounceRestart, plan.decision)
        assertEquals(NetworkRestartPolicy.SETTLING_DEBOUNCE_MILLIS, plan.debounceMillis)
    }

    @Test
    fun `settled network restarts on the short debounce`() {
        val plan = NetworkRestartPolicy.plan(
            sessionBaseline = "mobile-a",
            observed = "wifi-b",
            observedSettled = true,
            waitedMillis = 0,
        )

        assertEquals(NetworkRestartPolicy.SETTLED_DEBOUNCE_MILLIS, plan.debounceMillis)
    }

    @Test
    fun `network that never becomes validated stops delaying the restart`() {
        val plan = NetworkRestartPolicy.plan(
            sessionBaseline = "mobile-a",
            observed = "wifi-b",
            observedSettled = false,
            waitedMillis = NetworkRestartPolicy.MAX_SETTLING_WAIT_MILLIS,
        )

        assertEquals(NetworkRestartPolicy.SETTLED_DEBOUNCE_MILLIS, plan.debounceMillis)
    }

    @Test
    fun `returning to the session baseline cancels the pending restart`() {
        val plan = NetworkRestartPolicy.plan(
            sessionBaseline = "wifi-a",
            observed = "wifi-a",
            observedSettled = false,
            waitedMillis = 5_000,
        )

        assertEquals(NetworkRestartDecision.KeepSession, plan.decision)
        assertEquals(0L, plan.debounceMillis)
    }

    /** k21i, 2027-01-01: a change of the network is a new start only when the config holds something of the old one. */
    @Test
    fun `the session goes on over another network only when nothing of it came from the old one`() {
        fun key(identity: String?, captive: Boolean = false, strict: Boolean = false) = UnderlyingPolicyKey(identity, captive, strict, null, !strict)
        fun may(start: UnderlyingPolicyKey, now: UnderlyingPolicyKey, startIpv6: Boolean = false, nowIpv6: Boolean = false, bound: Boolean = false) =
            NetworkRestartPolicy.mayKeep(start, now, startIpv6, nowIpv6, bound)
        val wifi = key("wifi-a")
        assertTrue(may(wifi, key("mobile-b")))
        assertTrue(may(wifi, key("mobile-b"), startIpv6 = true, nowIpv6 = true))
        assertFalse("apps were told about IPv6 of the old network", may(wifi, key("mobile-b"), startIpv6 = true))
        assertFalse("the new network has IPv6, the config says IPv4 only", may(wifi, key("mobile-b"), nowIpv6 = true))
        assertFalse("a WARP entry belongs to its network", may(wifi, key("mobile-b"), bound = true))
        assertFalse("a login page of the new network", may(wifi, key("mobile-b", captive = true)))
        assertFalse("a strict Private DNS is led by its own rules", may(key("wifi-a", strict = true), key("mobile-b")))
        assertFalse("no network at all", may(wifi, key(null)))
    }
}
