package io.github.zapretkvn.android.link

import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The profiles are the ones the app itself makes of the link Zapret KVN for Windows gives a phone (see SocksImportTest). */
class PcLoginTest {
    private val fromThePc = "socks5://phone-Ab3dEf:Q2w3E4r5T6y7U8i9P2a3@192.168.1.34:1392#PC"

    private fun server(link: String) = (ImportParser.parse(link, ProfileSource.Link) as ImportCandidate.Managed).servers.single()
    private fun login(link: String) = PcLogin.of(ManagedProfileFactory.single(server(link)))

    @Test
    fun `a new login or address of the PC is told from the kept one`() {
        val kept = login(fromThePc)!!
        assertTrue(kept.ofPc)
        assertEquals(kept, login(fromThePc))
        assertNotEquals(kept, login(fromThePc.replace("phone-Ab3dEf", "phone-Zz9yX8")))
        assertNotEquals(kept, login(fromThePc.replace("1.34", "137.1")))
        assertFalse(kept.toString().contains("Q2w3"))
    }

    @Test
    fun `a proxy of the person and a profile with more servers are not a login of the PC`() {
        assertFalse(login("socks5://me:secret@10.0.0.5:1080")!!.ofPc)
        assertNull(PcLogin.of(ManagedProfileFactory.subscription(listOf(server(fromThePc), server("socks5://10.0.0.5:1080")))))
        assertNull(PcLogin.of("not a profile"))
    }
}
