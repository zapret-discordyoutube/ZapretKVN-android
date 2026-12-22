package io.github.zapretkvn.android.profiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The contract vectors of the bot (`vpnbot_contracts/tests/test_naive_link.py`, sent by its session 2026-11-27): the
 * producer's own accepted and refused lines. The live run with a real key is `NaiveRealKeyTest` in :app.
 */
class NaiveKeyTest {
    private val secret = "Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ"
    private val contract = "naive+https://k-7f3a:$secret@q417.ru1.example.com:443?insecure-concurrency=2" +
        "#%F0%9F%87%A9%F0%9F%87%AA%20Germany"

    @Test
    fun `the contract line parses`() {
        val key = NaiveKey.parse(contract)
        assertEquals("k-7f3a", key.clientId)
        assertEquals(secret, key.secret)
        assertEquals("q417.ru1.example.com", key.host)
        assertEquals(443, key.port)
        assertEquals(2, key.concurrency)
        assertEquals("🇩🇪 Germany", key.name)
        assertEquals("https://k-7f3a:$secret@q417.ru1.example.com:443", key.proxyUrl)
    }

    @Test
    fun `port and concurrency default`() {
        val key = NaiveKey.parse("naive+https://a:$secret@h.example.com#n")
        assertEquals(443, key.port)
        assertEquals(1, key.concurrency)
        assertEquals(1, NaiveKey.parse("naive+https://a:$secret@h.example.com:443?insecure-concurrency=1#n").concurrency)
    }

    @Test
    fun `a key of another provider is read too`() {
        val key = NaiveKey.parse("naive+https://us%40er:p%3Aa%2Fss@Proxy.Example.COM?padding=true&uot=1&sni=proxy.example.com#Мой сервер")
        assertEquals("us@er", key.clientId)
        assertEquals("p:a/ss", key.secret)
        assertEquals("proxy.example.com", key.host)
        assertEquals(443, key.port)
        assertEquals("Мой сервер", key.name)
        assertEquals("https://us%40er:p%3Aa%2Fss@proxy.example.com:443", key.proxyUrl)
        assertEquals("203.0.113.7", NaiveKey.parse("naive+https://u:p@203.0.113.7:8443").host)
        assertEquals(8443, NaiveKey.parse("naive+https://u:p@203.0.113.7:8443").port)
        val six = NaiveKey.parse("naive+https://u:p@[2001:DB8:0:0::1]:443")
        assertEquals("2001:db8::1", six.host)
        assertEquals("https://u:p@[2001:db8::1]:443", six.proxyUrl)
        assertEquals("", NaiveKey.parse("naive+https://u:p@h.example.com").name)
    }

    @Test
    fun `what cannot be handed to the client is refused with its reason and never shows the password`() {
        fun refusal(line: String): String {
            val error = assertThrows(line.replace(secret, "<secret>"), NaiveKeyException::class.java) { NaiveKey.parse(line) }
            assertFalse(error.message.orEmpty().contains(secret))
            return error.message.orEmpty()
        }
        assertTrue("QUIC" in refusal("naive+quic://u:$secret@h.example.com:443#n"))
        assertTrue("extra-headers" in refusal("naive+https://u:$secret@h.example.com?extra-headers=X-A%3A%201#n"))
        assertTrue("sni" in refusal("naive+https://u:$secret@h.example.com?sni=other.example.com#n"))
        assertTrue("insecure" in refusal("naive+https://u:$secret@h.example.com?insecure=1#n"))
        listOf(
            "https://u:$secret@h.example.com#n",
            "naive+https://u:$secret@h.example.com/path#n",
            "naive+https://:$secret@h.example.com#n",
            "naive+https://u@h.example.com#n",
            "naive+https://h.example.com#n",
            "naive+https://u:$secret@localhost#n",
            "naive+https://u:$secret@999.1.1.1#n",
            "naive+https://u:$secret@h.example.com:0#n",
            "naive+https://u:$secret@h.example.com:99999#n",
            "naive+https://u:$secret@h.example.com?insecure-concurrency=0#n",
            "naive+https://u:$secret@h.example.com?insecure-concurrency=100#n",
            "naive+https://u:$secret@h.example.com?insecure-concurrency=2&insecure-concurrency=3#n",
            "naive+https://u:$secret@h.exa mple.com#n",
            "naive+https://u:$secret@h.example.com#a\nb",
            "naive+https://u%0A:$secret@h.example.com#n",
        ).forEach { refusal(it) }
    }

    private fun json(text: String) = kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject

    @Test
    fun `naive's own config file and a sing-box outbound give the key of the stock client`() {
        val config = json("""{"listen":"socks://127.0.0.1:1080","proxy":"https://us%40er:p%3Ass@h.example.com","insecure-concurrency":2,"log":""}""")
        assertTrue(NaiveKey.isClientConfig(config))
        assertEquals(NaiveKey("us@er", "p:ss", "h.example.com", 443, 2, ""), NaiveKey.fromClientConfig(config))
        val box = json(
            """{"type":"naive","tag":"box one","server":"h.example.com","server_port":8443,"username":"u","password":"p@ss",""" +
                """"udp_over_tcp":true,"tls":{"enabled":true,"server_name":"h.example.com"}}""",
        )
        assertFalse(NaiveKey.isClientConfig(box))
        assertEquals(NaiveKey("u", "p@ss", "h.example.com", 8443, 1, "box one"), NaiveKey.fromSingBox(box))
        listOf(
            """{"proxy":"quic://u:p@h.example.com"}""",
            """{"proxy":"https://u:p@a.example.com,https://u:p@b.example.com"}""",
            """{"proxy":"https://u:p@h.example.com","extra-headers":"X: 1"}""",
        ).forEach { text -> assertThrows(text, NaiveKeyException::class.java) { NaiveKey.fromClientConfig(json(text)) } }
        listOf(
            """{"type":"naive","server":"h.example.com","server_port":443,"username":"u","password":"p","tls":{"enabled":true,"insecure":true}}""",
            """{"type":"naive","server":"h.example.com","server_port":443,"username":"u","password":"p","quic":true}""",
            """{"type":"naive","server":"h.example.com","server_port":443}""",
        ).forEach { text -> assertThrows(text, NaiveKeyException::class.java) { NaiveKey.fromSingBox(json(text)) } }
    }

    @Test
    fun `a concurrency above the upstream advice is honoured with a warning`() {
        val key = NaiveKey.parse("naive+https://a:$secret@h.example.com?insecure-concurrency=9#n")
        assertEquals(9, key.concurrency)
        assertNotNull(key.concurrencyWarning)
        assertNull(NaiveKey.parse("naive+https://a:$secret@h.example.com?insecure-concurrency=4#n").concurrencyWarning)
    }

    @Test
    fun `the outbound carries the key's credentials and concurrency, never the name`() {
        val json = OutboundSpec.Naive("h.example.com", 443, "a", secret, 3).toSingBoxJson().toString()
        assertTrue(json.contains("\"type\":\"naive\""))
        assertTrue(json.contains("\"insecure_concurrency\":3"))
        assertFalse(OutboundSpec.Naive("h.example.com", 443, "a", secret, 1).toSingBoxJson().toString().contains("insecure_concurrency"))
    }
}
