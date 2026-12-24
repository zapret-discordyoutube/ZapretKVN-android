package io.github.zapretkvn.devicelink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The codes are in the form `HotspotCode` of Zapret KVN for Windows writes, with the characters it escapes. */
class WifiCodeTest {
    @Test
    fun `the code of the hotspot of the pc is read`() {
        assertEquals(WifiCode("Zapret KVN", "k7m2p9xq4w"), WifiCode.parse("WIFI:T:WPA;S:Zapret KVN;P:k7m2p9xq4w;;"))
        assertEquals(WifiCode("Дом; 5\\G:\"", "a,b;c"), WifiCode.parse("WIFI:T:WPA;S:Дом\\; 5\\\\G\\:\\\";P:a\\,b\\;c;;"))
    }

    @Test
    fun `another code is not taken`() {
        assertNull(WifiCode.parse("socks5://user:password@192.168.1.40:10808#Zapret%20KVN"))
        assertNull(WifiCode.parse("WIFI:T:WPA;P:12345678;;"))
    }
}
