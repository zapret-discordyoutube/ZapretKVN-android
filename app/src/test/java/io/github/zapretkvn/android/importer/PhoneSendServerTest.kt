package io.github.zapretkvn.android.importer

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «С телефона» (Android TV, 2026-12-18): the one-time page on the home network. A real socket on loopback, a real browser-shaped POST. */
class PhoneSendServerTest {
    @Test
    fun `a phone opens the page with the secret, sends the link once and the device gets it`() {
        val got = mutableListOf<String>()
        val server = PhoneSendServer(onText = { synchronized(got) { got += it } })
        val url = server.start(InetAddress.getLoopbackAddress())!!
        try {
            val port = url.substringAfterLast(':').substringBefore('/').toInt()
            fun send(raw: String): String = Socket(InetAddress.getLoopbackAddress(), port).use { s ->
                s.getOutputStream().write(raw.toByteArray(Charsets.UTF_8)); s.getOutputStream().flush()
                s.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            val path = "/t/${server.token}"
            assertTrue(send("GET $path HTTP/1.1\r\nHost: x\r\n\r\n").contains("<form method=\"post\">"))
            assertTrue(send("GET /t/wrong HTTP/1.1\r\nHost: x\r\n\r\n").startsWith("HTTP/1.1 404"))
            val link = "https://sub.example-provider.net/sub/AbC?x=1&y=2"
            val body = "text=" + java.net.URLEncoder.encode(link, "UTF-8")
            val answer = send("POST $path HTTP/1.1\r\nHost: x\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body")
            assertTrue(answer, answer.contains("Отправлено"))
            Thread.sleep(200)
            assertEquals(listOf(link), synchronized(got) { got.toList() })
            assertTrue(send("POST $path HTTP/1.1\r\nHost: x\r\nContent-Length: 6\r\n\r\ntext=a").contains("Уже отправлено"))   // one text only
            assertEquals(1, got.size)
        } finally { server.stop() }
    }

    @Test
    fun `only the home network is answered and the form decodes like a browser sends it`() {
        assertTrue(PhoneSendServer.isLocalPeer(InetAddress.getByName("192.168.1.20")))
        assertTrue(PhoneSendServer.isLocalPeer(InetAddress.getByName("10.0.0.5")))
        assertFalse(PhoneSendServer.isLocalPeer(InetAddress.getByName("8.8.8.8")))
        assertEquals("vless://a b@c:443?type=ws#Имя", PhoneSendServer.formField("x=1&text=vless%3A%2F%2Fa+b%40c%3A443%3Ftype%3Dws%23%D0%98%D0%BC%D1%8F", "text"))
        val req = PhoneSendServer.readRequest(ByteArrayInputStream("POST /t/abc?q=1 HTTP/1.1\r\nContent-Length: 4\r\n\r\ntext".toByteArray()))
        assertEquals(PhoneSendServer.Request("POST", "/t/abc", "text"), req)
    }
}
