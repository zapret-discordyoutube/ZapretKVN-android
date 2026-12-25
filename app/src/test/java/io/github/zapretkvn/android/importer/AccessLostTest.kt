package io.github.zapretkvn.android.importer

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The answer of the key service for an ended subscription, as agreed on 2026-12-26: 403 with `X-VPnBot-Outcome: access_lost`. */
class AccessLostTest {
    private fun answer(outcome: String?): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            outcome?.let { exchange.responseHeaders.add("X-VPnBot-Outcome", it) }
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        server.start()
        try {
            val source = SubscriptionSource("http://127.0.0.1:${server.address.port}/key")
            return assertThrows(ImportException::class.java) { HttpSubscriptionFetcher().fetch(source) }.message.orEmpty()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an ended subscription is said in plain words`() {
        assertEquals("Подписка закончилась. Продлите её в боте. Список серверов сохранён.", answer("access_lost"))
    }

    @Test
    fun `another refusal keeps its own explanation`() {
        assertTrue("403" in answer(null))
        assertTrue("403" in answer("something_else"))
    }
}
