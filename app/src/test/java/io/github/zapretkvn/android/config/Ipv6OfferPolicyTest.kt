package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.vpn.Ipv6OfferReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner 2026-11-29 (field diagnostic of his Pixel, Android 0.6.79, home Wi-Fi): «Hiphopa · Bebebebe» connected with
 * «IPv6 к серверу первым» on and IPv6 on the network (HTTPS probe 204, twice) and failed `TARGET_NETWORK_TIMEOUT` with the
 * setting off (four attempts). The cases below are exactly those states plus the cellular one of the same log.
 */
class Ipv6OfferPolicyTest {
    @Test
    fun `setting off on a network with IPv6 offers the switch`() {
        assertEquals(Ipv6OfferReason.SETTING_OFF, Ipv6OfferPolicy.decide(settingOn = false, uplinkHasIpv6 = true, serverHasIpv6Address = true))
    }

    @Test
    fun `a network without IPv6 only tells it, whatever the setting says`() {
        assertEquals(Ipv6OfferReason.NETWORK_WITHOUT_IPV6, Ipv6OfferPolicy.decide(settingOn = true, uplinkHasIpv6 = false, serverHasIpv6Address = true))
        assertEquals(Ipv6OfferReason.NETWORK_WITHOUT_IPV6, Ipv6OfferPolicy.decide(settingOn = false, uplinkHasIpv6 = false, serverHasIpv6Address = true))
    }

    @Test
    fun `no hint when IPv6 was already tried or the server has no IPv6 address`() {
        assertNull(Ipv6OfferPolicy.decide(settingOn = true, uplinkHasIpv6 = true, serverHasIpv6Address = true))
        for (setting in listOf(true, false)) for (uplink in listOf(true, false)) {
            assertNull(Ipv6OfferPolicy.decide(setting, uplink, serverHasIpv6Address = false))
        }
    }

    @Test
    fun `the texts name the server, the reason and the setting`() {
        val off = Ipv6OfferPolicy.text(Ipv6OfferReason.SETTING_OFF, "Hiphopa · Bebebebe")
        assertTrue(off.contains("Hiphopa · Bebebebe") && off.contains("IPv4") && off.contains("«IPv6 к серверу первым» выключено"))
        val net = Ipv6OfferPolicy.text(Ipv6OfferReason.NETWORK_WITHOUT_IPV6, "X")
        assertTrue(net.contains("нет IPv6"))
    }
}
