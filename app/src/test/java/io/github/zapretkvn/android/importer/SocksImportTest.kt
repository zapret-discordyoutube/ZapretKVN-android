package io.github.zapretkvn.android.importer

import io.github.zapretkvn.android.profiles.ProfileSource
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A computer with Zapret KVN for Windows shares its VPN with the phones of the home (owner 2026-12-17): its QR code carries
 * `socks5://login:password@address:port#name`. The line below is the shape `PhoneShare.Link` of the Windows app writes
 * (its tests pin it, and zxing-cpp read it back from the app's own QR picture).
 */
class SocksImportTest {
    private val fromThePc = "socks5://phone-Ab3dEf:Q2w3E4r5T6y7U8i9P2a3@192.168.1.34:1392" +
        "#%D0%9A%D0%BE%D0%BC%D0%BF%D1%8C%D1%8E%D1%82%D0%B5%D1%80%20DESKTOP-KE69EEE"

    private fun server(link: String) = (ImportParser.parse(link, ProfileSource.Link) as ImportCandidate.Managed).servers.single()

    @Test
    fun `the PC's QR link becomes a SOCKS5 server with the phone's own login`() {
        val server = server(fromThePc)
        assertEquals("Компьютер DESKTOP-KE69EEE", server.displayName)
        val outbound = server.outbound
        assertEquals("socks", outbound["type"]?.jsonPrimitive?.content)
        assertEquals("5", outbound["version"]?.jsonPrimitive?.content)
        assertEquals("192.168.1.34", outbound["server"]?.jsonPrimitive?.content)
        assertEquals("1392", outbound["server_port"]?.jsonPrimitive?.content)
        assertEquals("phone-Ab3dEf", outbound["username"]?.jsonPrimitive?.content)
        assertEquals("Q2w3E4r5T6y7U8i9P2a3", outbound["password"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the v2rayN form with base64 credentials and a link without a login are read too`() {
        val credentials = java.util.Base64.getEncoder().encodeToString("phone-Ab3dEf:Q2w3E4r5T6y7U8i9P2a3".toByteArray())
        val v2rayN = server("socks://$credentials@192.168.1.34:1392#PC").outbound
        assertEquals("phone-Ab3dEf", v2rayN["username"]?.jsonPrimitive?.content)
        assertEquals("Q2w3E4r5T6y7U8i9P2a3", v2rayN["password"]?.jsonPrimitive?.content)
        val open = server("socks5://10.0.0.5:1080").outbound
        assertFalse(open.containsKey("username"))
        assertEquals("SOCKS5 1", server("socks5://10.0.0.5:1080").displayName)
    }

    @Test
    fun `scanning a new code of the same PC replaces the old server instead of adding a second one`() {
        val again = fromThePc.replace("Q2w3E4r5T6y7U8i9P2a3", "Zz9yX8abcdefghijkmnp")
        assertEquals(server(fromThePc).identityKey, server(again).identityKey)
    }
}
