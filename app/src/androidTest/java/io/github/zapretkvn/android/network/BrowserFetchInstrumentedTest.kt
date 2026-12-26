package io.github.zapretkvn.android.network

import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.engines.singbox.LibboxRuntime
import io.nekohasekai.libbox.Libbox
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The requests that ended the whole app before core patch 0062, against a server on the device itself: a redirect that is refused, and a time
 * limit that runs out at any moment of the reply. With the core of 0.7.27 the first request of the first test kills the process.
 */
class BrowserFetchInstrumentedTest {
    private fun <T> served(reply: (Int) -> ByteArray, block: (String) -> T): T {
        LibboxRuntime(InstrumentationRegistry.getInstrumentation().targetContext).initialize().getOrThrow()
        val server = ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))
        val count = AtomicInteger()
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val input = it.getInputStream().bufferedReader()
                            while (input.readLine().orEmpty().isNotEmpty()) Unit
                            Thread.sleep(Random.nextLong(0, 15))
                            it.getOutputStream().write(reply(count.incrementAndGet()))
                        }
                    }
                }
            }
        }
        return server.use { block("http://127.0.0.1:${it.localPort}/") }
    }

    private fun fetch(url: String, limitMillis: Int): String =
        Libbox.browserFetch("""{"url":"$url","allow_cleartext":true,"timeout_ms":$limitMillis}""")

    @Test
    fun aRefusedRedirectIsAnAnswer() = served({ "HTTP/1.1 302 Found\r\nLocation: ftp://127.0.0.1/x\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray() }) { url ->
        repeat(20) { assertTrue(fetch(url, 3_000), "\"redirect_refused\":\"ftp://127.0.0.1/x\"" in fetch(url, 3_000)) }
        Thread.sleep(1_000)
    }

    @Test
    fun aTimeLimitMayEndAtAnyMoment() {
        val body = ByteArray(60_000) { 'a'.code.toByte() }
        val whole = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body
        val answered = AtomicInteger()
        served({ whole }) { url ->
            val until = System.currentTimeMillis() + 20_000
            List(8) {
                thread {
                    while (System.currentTimeMillis() < until) if ("\"status\":200" in fetch(url, Random.nextInt(1, 60))) answered.incrementAndGet()
                }
            }.forEach(Thread::join)
            Thread.sleep(1_000)
            assertEquals("the transport still works", true, "\"status\":200" in fetch(url, 5_000))
        }
        assertTrue("some were in time", answered.get() > 0)
    }
}
