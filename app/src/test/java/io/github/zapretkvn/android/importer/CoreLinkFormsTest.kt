package io.github.zapretkvn.android.importer

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** The two spellings that stopped real servers in the reports of 2026-12-24: `type=none` and `chacha20-poly1305`. */
class CoreLinkFormsTest {
    private val user = "11111111-1111-4111-8111-111111111111"

    @Test
    fun theCoreGetsPlainTcpForTypeNone() {
        val server = ShareLinkParser.parse("vless://$user@one.example:443?type=none&security=tls&sni=one.example#type=none")
        assertEquals(
            "vless://$user@one.example:443?type=tcp&security=tls&sni=one.example#type=none",
            (server.outbound["uri"] as JsonPrimitive).content,
        )
        assertEquals("a=1&headerType=none", CoreLinkForms.transport("a=1&headerType=none"))
        assertEquals("x?security=tls&type=ws", CoreLinkForms.transport("x?security=tls&type=websocket"))
    }

    @Test
    fun shadowsocksCiphersAreNamedTheWaySingBoxNamesThem() {
        fun method(name: String) = (ShareLinkParser.parse("ss://$name:secret@ss.example:8388#SS").outbound["method"] as JsonPrimitive).content
        assertEquals("chacha20-ietf-poly1305", method("chacha20-poly1305"))
        assertEquals("chacha20-ietf-poly1305", method("chacha20-ietf-poly1305"))
        assertEquals("2022-blake3-aes-128-gcm", method("2022-blake3-aes-128-gcm"))
        assertEquals("aes-256-gcm", method("AES-256-GCM"))
    }
}
