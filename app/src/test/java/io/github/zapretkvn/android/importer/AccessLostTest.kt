package io.github.zapretkvn.android.importer

import com.sun.net.httpserver.HttpServer
import io.github.zapretkvn.android.profiles.JvmAtomicProfileWriter
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The answer of the key service for an ended subscription, as agreed on 2026-12-26: 403 with `X-VPnBot-Outcome: access_lost`. */
class AccessLostTest {
    private fun answer(outcome: String?, status: Int = 403, body: String = "", renew: String? = null): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            outcome?.let { exchange.responseHeaders.add("X-VPnBot-Outcome", it) }
            renew?.let { exchange.responseHeaders.add("X-VPnBot-Renew", it) }
            exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.toByteArray().size.toLong())
            if (body.isNotEmpty()) exchange.responseBody.write(body.toByteArray())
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

    /** Agreed for other clients from 28.12.2026: 200 with rows that lead nowhere. Here they would replace the person's servers. */
    @Test
    fun `the end is the end with a good status too`() {
        val dead = "vless://00000000-0000-0000-0000-000000000000@127.0.0.1:1?type=tcp#Подписка закончилась"
        assertEquals(HttpSubscriptionFetcher.ACCESS_LOST_MESSAGE, answer("access_lost", 200, dead))
    }

    /** Found 2026-12-26: nginx of the service takes the word off the reply, the page of the payment is left. */
    @Test
    fun `a refusal that names the page of the payment is the end too`() {
        assertEquals(HttpSubscriptionFetcher.ACCESS_LOST_MESSAGE, answer(null, renew = "https://bot.example/renew-vless"))
    }

    @Test
    fun `another refusal keeps its own explanation`() {
        assertTrue("403" in answer(null))
        assertTrue("403" in answer("something_else"))
    }

    @Test
    fun `the browser transport reads the same headers`() {
        val headers = mapOf("x-vpnbot-outcome" to "access_lost", "x-vpnbot-renew" to "https://bot.example/renew")
        var told: Triple<String, String?, String?>? = null
        val fetcher = HttpSubscriptionFetcher(
            directAvailable = { true },
            browserDirect = { _, _ -> HttpSubscriptionFetcher.Reply.of(403, headers.keys, null, null) { headers[it.lowercase()] } },
            onAccessLost = { url, renew, web -> told = Triple(url, renew, web) },
        )
        val message = assertThrows(ImportException::class.java) { fetcher.fetch(SubscriptionSource("https://sub.example/key")) }.message
        assertEquals(HttpSubscriptionFetcher.ACCESS_LOST_MESSAGE, message)
        assertEquals(Triple("https://sub.example/key", "https://bot.example/renew", null), told)
    }

    @Test
    fun `the end is kept with safe pages and goes away with the next good answer`() = runBlocking {
        val root = temporaryFolder.newFolder("subs")
        val store = SubscriptionSourceStore(root, JvmAtomicProfileWriter())
        val id = "0123456789abcdef0123456789abcdef"
        val url = "https://sub.example/key"
        store.put(id, SubscriptionSource(url))
        store.noteProviderInfo(url, SubscriptionProviderInfo.parse(mapOf("subscription-userinfo" to "expire=1798281005"), "", url))
        store.noteEnded(url, "javascript:alert(1)", null, nowMillis = 1_000)
        store.noteEnded(url, "https://bot.example/renew", null, nowMillis = 2_000)
        // A new process reads the same from the disk.
        val again = SubscriptionSourceStore(root, JvmAtomicProfileWriter()).also { it.refreshServiceProfileIds() }
        for (info in listOf(store.providerInfo.value.getValue(id), again.providerInfo.value.getValue(id))) {
            assertEquals(1_000L, info.endedAtMillis)
            assertEquals("https://bot.example/renew", info.renewUrl)
            assertEquals(HttpSubscriptionFetcher.RENEW_CABINET, info.renewWebUrl)
            assertEquals(1798281005L, info.expireEpochSeconds)
        }
        store.noteProviderInfo(url, SubscriptionProviderInfo.parse(mapOf("subscription-userinfo" to "expire=1800873005"), "", url))
        assertEquals(0L, store.providerInfo.value.getValue(id).endedAtMillis)
        assertEquals(url, store.get(id)?.url)
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()
}
