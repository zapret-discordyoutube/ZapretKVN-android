package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner 2026-12-17: leaving the home network while on the computer moves to the ordinary subscription, coming home returns.
 * The home network and the computer's address are the owner's own (read from his PC that day: 192.168.1.2/24 behind
 * 192.168.1.1); the profile is made by the real importer from the link shape the Windows app writes.
 */
class HomeLanPolicyTest {
    private val pcLink = "socks5://phone-Ab3dEf:Q2w3E4r5T6y7U8i9P2a3@192.168.1.2:1392#%D0%9A%D0%BE%D0%BC%D0%BF%D1%8C%D1%8E%D1%82%D0%B5%D1%80"
    private val pcProfileJson = ManagedProfileFactory.subscription(
        (ImportParser.parse(pcLink, ProfileSource.Link) as ImportCandidate.Managed).servers,
    )
    private val home = HomeLanPolicy.HomeServer("pc", "192.168.1.2", 1392)
    private val homeWifi = listOf("192.168.1.37/24")
    private val mobile = listOf("10.183.71.22/30")
    private val friendsWifi = listOf("192.168.0.104/24")

    @Test
    fun `the computer's profile is recognised as home and an ordinary one is not`() {
        assertEquals(home, HomeLanPolicy.homeServerOf("pc", pcProfileJson))
        val vless = ManagedProfileFactory.subscription(
            (ImportParser.parse("vless://11111111-2222-3333-4444-555555555555@v.example.com:443?security=tls&type=tcp#v", ProfileSource.Link) as ImportCandidate.Managed).servers,
        )
        assertNull(HomeLanPolicy.homeServerOf("sub", vless))
    }

    @Test
    fun `leaving home moves to the last ordinary profile and remembers the computer`() {
        for (away in listOf(mobile, friendsWifi, emptyList())) {
            assertEquals(HomeLanPolicy.Choice.Leave("sub", home), HomeLanPolicy.choose("pc", home, away, null, "sub"))
        }
        assertEquals(HomeLanPolicy.Choice.Keep, HomeLanPolicy.choose("pc", home, homeWifi, null, "sub"))   // still home
        assertEquals(HomeLanPolicy.Choice.Keep, HomeLanPolicy.choose("pc", home, mobile, null, null))   // nothing to go to
    }

    @Test
    fun `coming home returns to the computer and only then`() {
        assertEquals(HomeLanPolicy.Choice.Return("pc"), HomeLanPolicy.choose("sub", null, homeWifi, home, "sub"))
        assertEquals(HomeLanPolicy.Choice.Keep, HomeLanPolicy.choose("sub", null, mobile, home, "sub"))
        assertEquals(HomeLanPolicy.Choice.Keep, HomeLanPolicy.choose("sub", null, friendsWifi, home, "sub"))
        assertEquals(HomeLanPolicy.Choice.Keep, HomeLanPolicy.choose("sub", null, homeWifi, null, "sub"))   // never left by itself
    }

    @Test
    fun `an address is reachable only inside a network of the interface`() {
        assertTrue(HomeLanPolicy.reachable("192.168.1.2", homeWifi))
        assertFalse(HomeLanPolicy.reachable("192.168.1.2", friendsWifi))
        assertFalse(HomeLanPolicy.reachable("192.168.1.2", mobile))
        assertTrue(HomeLanPolicy.reachable("10.0.0.5", listOf("10.0.0.1/8")))
        assertFalse(HomeLanPolicy.reachable("not-an-ip", homeWifi))
        assertTrue(HomeLanPolicy.isPrivateIpv4("172.20.1.1")); assertFalse(HomeLanPolicy.isPrivateIpv4("172.32.1.1"))
    }

    @Test
    fun `the phone's login is read from the computer's profile`() {
        assertEquals("phone-Ab3dEf" to "Q2w3E4r5T6y7U8i9P2a3", HomeLanPolicy.socksLoginOf(pcProfileJson))
        assertNull(HomeLanPolicy.socksLoginOf("{}"))
    }

    @Test
    fun `returns that do not hold wait longer and a return that held starts over`() {
        val min = HomeLanPolicy.MIN_RETURN_INTERVAL_MILLIS
        // the owner's 18.12 phone: back on the computer at 13:16:49, fallen off again 19 s later, every minute
        var interval = min
        val seen = mutableListOf<Long>()
        repeat(7) { interval = HomeLanPolicy.nextReturnInterval(interval, returnedAt = 1_000_000L, failedAt = 1_019_069L); seen += interval / 60_000 }
        assertEquals(listOf(2L, 4L, 8L, 16L, 30L, 30L, 30L), seen)
        assertEquals(min, HomeLanPolicy.nextReturnInterval(16 * min, returnedAt = 1_000_000L, failedAt = 1_000_000L + 6 * 60_000L))   // it held 6 min
        assertEquals(min, HomeLanPolicy.nextReturnInterval(16 * min, returnedAt = 0L, failedAt = 1_000_000L))   // the person started it
    }
}
