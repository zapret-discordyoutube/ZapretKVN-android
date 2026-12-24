package io.github.zapretkvn.android.tailnet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TailnetStateTest {
    @Test
    fun `the words of Tailscale become phases`() {
        assertEquals(TailnetPhase.Running, TailnetState.phaseOf("Running"))
        assertEquals(TailnetPhase.NeedsLogin, TailnetState.phaseOf("NeedsLogin"))
        assertEquals(TailnetPhase.NeedsApproval, TailnetState.phaseOf("NeedsMachineAuth"))
        assertEquals(TailnetPhase.Failed, TailnetState.phaseOf("StartFailed"))
        listOf("NoState", "Starting", "Stopped", "").forEach { assertEquals(it, TailnetPhase.Starting, TailnetState.phaseOf(it)) }
    }

    @Test
    fun `the notice comes once, after a login that worked`() {
        val running = TailnetState(TailnetPhase.Running)
        val link = TailnetState(TailnetPhase.NeedsLogin, loginUrl = "https://login.tailscale.com/a/1")
        // The first login: the person is on the page already.
        assertNull(TailnetLoginNotice.next(false, link))
        assertEquals(TailnetLoginNotice.Step.Remember, TailnetLoginNotice.next(false, running))
        assertNull(TailnetLoginNotice.next(true, running))
        // A start without a network says NeedsLogin for a moment too, but has no link.
        assertNull(TailnetLoginNotice.next(true, link.copy(loginUrl = null)))
        assertEquals(TailnetLoginNotice.Step.Notify, TailnetLoginNotice.next(true, link))
        assertNull(TailnetLoginNotice.next(false, link))
    }

    @Test
    fun `the login link never gets into a text of the state`() {
        assertFalse("login.tailscale.com" in TailnetState(TailnetPhase.NeedsLogin, loginUrl = "https://login.tailscale.com/a/1").toString())
    }

    @Test
    fun `names of real phones become DNS labels`() {
        assertEquals("pixel-8-pro-kvn", TailnetNames.hostname("Pixel 8 Pro"))
        assertEquals("sm-s928b-kvn", TailnetNames.hostname("SM-S928B"))
        assertEquals("2201116sg-kvn", TailnetNames.hostname("2201116SG"))
        assertEquals("android-kvn", TailnetNames.hostname("  "))
    }

    @Test
    fun `only a name server inside the tailnet is accepted`() {
        assertEquals("100.64.0.1", TailnetNames.dnsAddress(" 100.64.0.1 "))
        assertEquals("100.127.255.254", TailnetNames.dnsAddress("100.127.255.254"))
        assertEquals("fd7a:115c:a1e0::1", TailnetNames.dnsAddress("FD7A:115C:A1E0::1"))
        listOf("192.168.1.50", "100.63.0.1", "100.128.0.1", "100.64.0", "100.64.0.256", "8.8.8.8", "dns.home.arpa", "").forEach { assertNull(it, TailnetNames.dnsAddress(it)) }
        assertEquals("home.arpa", TailnetNames.domain(" Home.Arpa. "))
        listOf("", "a b", "home..arpa", "-home.arpa", "https://home.arpa").forEach { assertNull(it, TailnetNames.domain(it)) }
    }
}
