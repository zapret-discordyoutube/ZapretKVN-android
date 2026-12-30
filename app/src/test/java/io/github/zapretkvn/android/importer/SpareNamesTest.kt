package io.github.zapretkvn.android.importer

import com.sun.net.httpserver.HttpServer
import io.github.zapretkvn.android.clientreports.AppErrorFacts
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.profiles.JvmAtomicProfileWriter
import io.github.zapretkvn.clientreports.AppErrors
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A subscription whose name is blocked goes on under its other names (owner 2026-12-29). One stand-in on loopback answers for every living name with the
 * body of the real test subscription; a blocked name breaks the connection or keeps silent, as the filters of a provider do.
 */
class SpareNamesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val path = "/vless/v1/AbCdEfGhIjKlMnOpQrStUv/" + "a".repeat(43)
    private val link = "https://one.example$path"
    private val blocked = CopyOnWriteArrayList<String>()
    private val silent = CopyOnWriteArrayList<String>()
    private val slow = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<String>()
    private var headers = mapOf<String, String>()
    private var ended = false
    private val failures = CopyOnWriteArrayList<FetchTrouble>()

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange ->
            exchange.responseHeaders.add(HttpSubscriptionFetcher.SERVICE_HEADER, "1")
            this@SpareNamesTest.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            if (ended) exchange.responseHeaders.add(HttpSubscriptionFetcher.OUTCOME_HEADER, HttpSubscriptionFetcher.OUTCOME_ACCESS_LOST)
            val bytes = (if (ended) "" else body).toByteArray()
            exchange.sendResponseHeaders(if (ended) 403 else 200, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @After
    fun stop() = server.stop(0)

    private fun open(url: URL): HttpURLConnection {
        asked += url.host
        if (url.host in silent) Thread.sleep(20_000)
        if (url.host in slow) Thread.sleep(SpareNames.HEAD_START_MILLIS + 1_500)
        if (url.host in blocked || url.host in silent) throw IOException("Connection reset")
        return URL("http://127.0.0.1:${server.address.port}${url.path}").openConnection() as HttpURLConnection
    }

    private val sources by lazy { SubscriptionSourceStore(File(folder.root, "subs"), JvmAtomicProfileWriter()) }
    private val fetcher by lazy {
        HttpSubscriptionFetcher(
            openConnection = { url, _ -> open(url) },
            onServiceMarker = { url, present -> sources.markService(url, present) },
            onAccessLost = { url, renew, web -> sources.noteEnded(url, renew, web) },
            onProviderInfo = { url, info -> sources.noteProviderInfo(url, info) },
            onNames = { url, info -> sources.noteNames(url, info) },
            onFailure = { failures += it },
            fallbacks = { url -> sources.fallbacks(url) },
        )
    }

    private fun stored() = runBlocking { sources.get("p")!!.url }
    private fun refresh(): String { asked.clear(); return fetcher.fetch(runBlocking { sources.get("p")!! }) }
    private fun added() = runBlocking { sources.put("p", SubscriptionSource(link)); assertEquals(body, refresh()) }

    @Test
    fun `names are bare living names, at most eight`() {
        assertEquals(listOf("one.example", "two.example"), SpareNames.parse(" One.example ,two.example, two.example"))
        assertEquals(listOf("xn--80ak6aa92e.example"), SpareNames.parse("xn--80ak6aa92e.example, https://bad.example/x, bad.example:8443, 10.0.0.1, bad_name.example, .example, one"))
        assertEquals(8, SpareNames.parse((1..12).joinToString(",") { "n$it.example" })!!.size)
        assertNull(SpareNames.parse(null))
        assertNull(SpareNames.parse("   "))
        assertEquals(listOf("https://two.example/a%20b/c?t=%2F1"), SpareNames.links("https://one.example/a%20b/c?t=%2F1", listOf("one.example", "two.example")))
        assertEquals("no spare names without encryption", emptyList<String>(), SpareNames.links("http://one.example/a", listOf("two.example")))
    }

    @Test
    fun `a blocked name is replaced by the next living one and the answer belongs to the subscription`() {
        headers = mapOf(SpareNames.HEADER to "one.example, two.example, three.example", "subscription-userinfo" to "expire=1900000000")
        added()
        assertEquals("only its own name while it answers", listOf("one.example"), asked.toList())

        blocked += listOf("one.example", "two.example")
        assertEquals(body, refresh())
        assertEquals(listOf("one.example", "two.example", "three.example"), asked.distinct())
        assertEquals("the link of the person stays", link, stored())
        assertTrue(sources.isService(link))
        assertTrue("nothing is kept under the spare name", !sources.isService("https://three.example$path"))
        val trouble = failures.single()
        assertEquals(listOf("one.example", "helped", "three.example"), listOf(trouble.host, trouble.spare, trouble.spareHost))
        val fact = AppErrorFacts.subscription(trouble, ours = true)!!
        assertEquals("sub:reset", fact.code)
        assertTrue(AppErrors.isValid(fact))
        assertEquals("a foreign provider is not named", "", AppErrorFacts.subscription(trouble, ours = false)!!.subscription!!.host)

        assertEquals(body, refresh())
        assertEquals("the name that answered is asked first now", listOf("three.example"), asked.toList())
        assertEquals("one trouble is told once", 1, failures.size)
    }

    @Test
    fun `a silent name costs the head start and not its whole timeout`() {
        headers = mapOf(SpareNames.HEADER to "one.example, two.example")
        added()
        silent += "one.example"
        val from = System.nanoTime()
        assertEquals(body, refresh())
        val took = (System.nanoTime() - from) / 1_000_000
        assertTrue("$took ms", took in SpareNames.HEAD_START_MILLIS..15_000)
        assertTrue("nothing is said about a name that may still answer", failures.isEmpty())
        val until = System.nanoTime() + 60_000_000_000
        while (failures.isEmpty() && System.nanoTime() < until) Thread.sleep(100)
        assertEquals("told when it really ended without an answer", listOf("one.example" to "helped"), failures.map { it.host to it.spare })
    }

    @Test
    fun `a name that is only slow is no trouble and is asked first again`() {
        headers = mapOf(SpareNames.HEADER to "one.example, two.example")
        added()
        slow += "one.example"
        assertEquals(body, refresh())
        assertEquals("two.example", java.net.URI(fetcher.answeredLink(link)).host)
        val until = System.nanoTime() + 60_000_000_000
        while (fetcher.answeredLink(link) != link && System.nanoTime() < until) Thread.sleep(100)
        assertEquals(link, fetcher.answeredLink(link))
        assertTrue(failures.isEmpty())
    }

    /** The owner's phone, 2026-12-30: eight crashes in a day, «subscription-name», InterruptedException. */
    @Test
    fun `a name that is stopped when the race is over does not end the app`() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> crashes += error }
        try {
            val stopped = java.util.concurrent.CountDownLatch(1)
            val ended = IOException("the subscription has ended")
            try {
                SpareNames.race(listOf("a", "b"), headStart = 50, isAnswer = { it === ended }) { link ->
                    if (link == "b") throw ended
                    // what a blocking socket does on Android: the interrupt stays set and the call ends later
                    while (!Thread.currentThread().isInterrupted) Thread.onSpinWait()
                    stopped.countDown()
                    "late"
                }
                fail("the word of the service ends the race")
            } catch (error: IOException) {
                assertEquals(ended, error)
            }
            assertTrue(stopped.await(60, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(300)
            assertTrue("${crashes.map { it.javaClass.simpleName }}", crashes.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun `the list is the whole truth and no header leaves it alone`() {
        headers = mapOf(SpareNames.HEADER to "one.example, two.example, three.example")
        added()
        headers = emptyMap()
        refresh()
        assertEquals(2, sources.fallbacks(link).size)
        headers = mapOf(SpareNames.HEADER to "one.example, four.example", "fallback-url" to "https://five.example$path")
        refresh()
        assertEquals(listOf("https://four.example$path"), sources.fallbacks(link))
    }

    @Test
    fun `a move waits until the new name answers here`() {
        headers = mapOf(SpareNames.HEADER to "two.example, one.example", "new-domain" to "two.example")
        blocked += "two.example"
        added()
        assertEquals(link, stored())
        assertEquals(listOf("https://two.example$path"), sources.fallbacks(link))

        blocked.clear()
        refresh()
        val moved = "https://two.example$path"
        assertEquals(moved, stored())
        assertTrue("the new link is a link of our service at once", sources.isService(moved))
        assertEquals("the old name stays while the service lists it", listOf(link), sources.fallbacks(moved))
        refresh()
        assertEquals(moved, stored())
    }

    @Test
    fun `a subscription that has ended says so once and still learns the names`() {
        headers = mapOf(SpareNames.HEADER to "one.example, two.example")
        added()
        ended = true
        headers = mapOf(SpareNames.HEADER to "two.example, three.example", "new-domain" to "two.example")
        try {
            refresh()
            fail("an ended subscription is no answer with servers")
        } catch (error: ImportException) {
            assertEquals(HttpSubscriptionFetcher.ACCESS_LOST_MESSAGE, error.message)
        }
        assertEquals("the word of the service ends the asking; the new name is asked once for the move", listOf("one.example", "two.example"), asked.distinct())
        assertEquals("https://two.example$path", stored())
        assertEquals(listOf("https://three.example$path"), sources.fallbacks(stored()))
    }

    @Test
    fun `when no name answers the failure is that of the person's own link`() {
        headers = mapOf(SpareNames.HEADER to "one.example, two.example")
        added()
        blocked += listOf("one.example", "two.example")
        try {
            refresh()
            fail("nobody answers")
        } catch (error: IOException) {
            assertEquals("Connection reset", error.message)
        }
        assertEquals(listOf("one.example" to "failed"), failures.map { it.host to it.spare })
        assertEquals(2, asked.distinct().size)
    }

    private companion object {
        /** The body of the real test subscription, as the service gives it today. */
        val body: String by lazy { HttpSubscriptionFetcher().fetch(SubscriptionSource(RealSubscription.vlessUrl)) }
    }
}
