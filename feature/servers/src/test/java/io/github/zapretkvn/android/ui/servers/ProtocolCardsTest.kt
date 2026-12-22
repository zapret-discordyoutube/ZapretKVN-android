package io.github.zapretkvn.android.ui.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cards of the «Добавить сервер» sheet accept only a link of their own protocol (owner request 2026-11-27). */
class ProtocolCardsTest {
    private fun card(id: String) = ProtocolCards.all.single { it.id == id }

    @Test
    fun `every protocol of the importer has a card with its own scheme`() {
        val schemes = ProtocolCards.all.flatMap { it.schemes }.toSet()
        assertEquals(
            setOf("vless://", "vmess://", "trojan://", "ss://", "hysteria2://", "hy2://", "tuic://", "naive+https://"),
            schemes,
        )
    }

    @Test
    fun `a card accepts its scheme in any case and refuses another protocol`() {
        assertTrue(ProtocolCards.accepts(card("vless"), "VLESS://uuid@host:443#n"))
        assertTrue(ProtocolCards.accepts(card("hysteria2"), "hy2://pw@host:443#n"))
        assertTrue(ProtocolCards.accepts(card("naive"), "naive+https://id:secret@host.example.com:443#n"))
        assertFalse(ProtocolCards.accepts(card("naive"), "vless://uuid@host:443#n"))
        assertFalse(ProtocolCards.accepts(card("vless"), "naive+https://id:secret@host.example.com:443#n"))
    }

    @Test
    fun `a pasted block with a note and several links is accepted when one line fits`() {
        assertTrue(ProtocolCards.accepts(card("vless"), "заметка\n\nvless://a@h:1#x\nvless://b@h:2#y"))
        assertFalse(ProtocolCards.accepts(card("vless"), "заметка без ссылки"))
    }

    @Test
    fun `the NaiveProxy card also takes the client's own address and its config file`() {
        val naive = card("naive")
        assertTrue(ProtocolCards.accepts(naive, "https://user:pass@host.example.com"))
        assertEquals("naive+https://user:pass@host.example.com", ProtocolCards.prepared(naive, " https://user:pass@host.example.com "))
        assertTrue(ProtocolCards.accepts(naive, "{ \"proxy\": \"https://user:pass@host.example.com\" }"))
        assertFalse("a subscription address is not a key", ProtocolCards.accepts(naive, "https://host.example.com/sub/token"))
        assertEquals("other cards pass the text as it is", "vless://a@h:1#x", ProtocolCards.prepared(card("vless"), "vless://a@h:1#x"))
    }

    @Test
    fun `empty text is never accepted`() {
        ProtocolCards.all.filter { it.id != ProtocolCards.SUBSCRIPTION_ID }.forEach {
            assertFalse(it.id, ProtocolCards.accepts(it, "   "))
        }
    }

    @Test
    fun `the WireGuard and AmneziaWG cards take a config with an Interface section, not a link`() {
        for (id in listOf("wireguard", "amneziawg")) {
            val wg = card(id)
            assertTrue(id, ProtocolCards.accepts(wg, "[Interface]\nPrivateKey = x\n[Peer]\nPublicKey = y"))
            assertFalse(id, ProtocolCards.accepts(wg, "vless://uuid@host:443#n"))
            assertEquals("Нужен текст конфигурации с разделом [Interface].", ProtocolCards.mismatchMessage(wg))
        }
    }

    @Test
    fun `no card is left without a logo`() {
        assertTrue(ProtocolCards.all.all { it.logo != null })
    }

    @Test
    fun `the error names the expected scheme`() {
        assertEquals("Ссылка должна начинаться с hysteria2:// или hy2://", ProtocolCards.mismatchMessage(card("hysteria2")))
    }
}
