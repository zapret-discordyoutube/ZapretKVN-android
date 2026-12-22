package io.github.zapretkvn.android.network

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Interface names as Android phones and TV boxes have them: mobile data has a private address too and must never be shared. */
class HomeNetworkAddressTest {
    private fun face(name: String, address: String) = HomeNetworkAddress.Candidate(name, InetAddress.getByName(address))

    @Test
    fun `wi-fi wins over mobile data and the vpn`() {
        val up = listOf(face("rmnet_data2", "10.17.44.9"), face("tun0", "172.19.0.1"), face("wlan0", "192.168.1.40"))
        assertEquals("192.168.1.40", HomeNetworkAddress.pick(up)?.hostAddress)
        assertEquals("192.168.1.40", HomeNetworkAddress.pick(up, strict = true)?.hostAddress)
    }

    @Test
    fun `mobile data alone is no home network`() {
        for (name in listOf("rmnet_data0", "r_rmnet_data0", "ccmni1", "pdp_ip0", "v4-rmnet_data2", "seth_lte0", "wwan0")) {
            assertNull(name, HomeNetworkAddress.pick(listOf(face(name, "10.17.44.9"))))
        }
    }

    @Test
    fun `the phone's own hotspot and a cable are home networks`() {
        for (name in listOf("ap0", "swlan0", "softap0", "wlan1", "eth0", "rndis0", "usb0", "bt-pan", "br0")) {
            assertEquals(name, "192.168.43.1", HomeNetworkAddress.pick(listOf(face(name, "192.168.43.1")), strict = true)?.hostAddress)
        }
    }

    @Test
    fun `an unknown interface serves the login only`() {
        val up = listOf(face("vendor7", "192.168.8.2"))
        assertEquals("192.168.8.2", HomeNetworkAddress.pick(up)?.hostAddress)
        assertNull(HomeNetworkAddress.pick(up, strict = true))
    }

    @Test
    fun `public and ipv6 addresses are not taken`() {
        assertNull(HomeNetworkAddress.pick(listOf(face("wlan0", "93.184.216.34"), face("wlan0", "fe80::1"))))
    }
}
