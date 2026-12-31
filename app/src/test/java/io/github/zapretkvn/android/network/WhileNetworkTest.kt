package io.github.zapretkvn.android.network

import io.github.zapretkvn.networkbootstrap.BootstrapFailureException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WhileNetworkTest {
    private class Presence(@Volatile var now: Boolean) {
        val observers = CopyOnWriteArrayList<(Boolean) -> Unit>()
        fun observe(told: (Boolean) -> Unit): AutoCloseable {
            observers += told
            told(now)
            return AutoCloseable { observers -= told }
        }
        fun set(present: Boolean) { now = present; observers.forEach { it(present) } }
    }

    @Test
    fun `the work ends with the code of a missing network once the network is gone`() = runBlocking {
        val network = Presence(true)
        val started = CompletableDeferred<Unit>()
        var cleaned = false
        launch { started.await(); network.set(false) }
        try {
            withTimeout(60_000) {
                whilePresent(network::observe, 50) { started.complete(Unit); try { awaitCancellation() } finally { cleaned = true } }
            }
            fail("went on without a network")
        } catch (failure: BootstrapFailureException) {
            assertEquals("NET-101", failure.failureCode)
        }
        assertTrue("the work was ended before the failure was told", cleaned)
        assertTrue("nobody listens any more", network.observers.isEmpty())
    }

    @Test
    fun `a change from one network to the other is no loss, and the result and the errors of the work come through`() = runBlocking {
        val network = Presence(true)
        val answer = CompletableDeferred<String>()
        launch { network.set(false); network.set(true); answer.complete("connected") }
        assertEquals("connected", withTimeout(60_000) { whilePresent(network::observe, 30_000) { answer.await() } })
        assertTrue(network.observers.isEmpty())
        val error = runCatching { whilePresent(network::observe, 30_000) { throw IllegalStateException("server") } }.exceptionOrNull()
        assertEquals("server", error?.message)
        assertTrue(error is IllegalStateException)
    }
}
