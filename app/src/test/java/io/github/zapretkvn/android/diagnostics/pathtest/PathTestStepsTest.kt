package io.github.zapretkvn.android.diagnostics.pathtest

import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real sockets on loopback: a silent server, a server that cuts the connection, a closed port. */
class PathTestStepsTest {
    private val steps = PathTestSteps()

    @Test
    fun openPortConnects() {
        ServerSocket(0).use { server ->
            val attempt = steps.tcp("127.0.0.1", server.localPort, timeoutMillis = 2_000)
            assertEquals(PathOutcome.Ok, attempt.outcome)
            assertEquals(PathStep.Tcp, attempt.step)
        }
    }

    @Test
    fun closedPortIsRefused() {
        val port = ServerSocket(0).use { it.localPort }
        assertEquals(PathOutcome.Refused, steps.tcp("127.0.0.1", port, timeoutMillis = 2_000).outcome)
    }

    /** The 2026-11-29 shape: TCP opens, the handshake is never answered. */
    @Test
    fun serverThatAcceptsAndNeverAnswersIsSilent() {
        ServerSocket(0).use { server ->
            val held = mutableListOf<java.net.Socket>()
            val acceptor = thread(isDaemon = true) { runCatching { held += server.accept() } }
            val attempt = steps.platformTls("127.0.0.1", server.localPort, timeoutMillis = 700)
            assertEquals(PathOutcome.Silent, attempt.outcome)
            assertTrue("took the timeout, not instantly: ${attempt.millis}", attempt.millis >= 500)
            held.forEach { runCatching { it.close() } }
            acceptor.join(1_000)
        }
    }

    @Test
    fun serverThatClosesAtOnceIsNotCalledSilent() {
        ServerSocket(0).use { server ->
            val acceptor = thread(isDaemon = true) { runCatching { server.accept().close() } }
            val attempt = steps.platformTls("127.0.0.1", server.localPort, timeoutMillis = 2_000)
            assertTrue("was ${attempt.outcome}", attempt.outcome == PathOutcome.Closed || attempt.outcome == PathOutcome.Reset)
            acceptor.join(1_000)
        }
    }

    @Test
    fun serverThatAnswersWithGarbageCountsAsAnAlertNotSilence() {
        ServerSocket(0).use { server ->
            val acceptor = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { s ->
                        s.getInputStream().read(ByteArray(64))
                        s.getOutputStream().apply { write(ByteArray(32) { 0x41 }); flush() }
                    }
                }
            }
            val attempt = steps.platformTls("127.0.0.1", server.localPort, timeoutMillis = 2_000)
            assertTrue("was ${attempt.outcome} ${attempt.detail}", attempt.outcome.answered || attempt.outcome == PathOutcome.Closed)
            acceptor.join(1_000)
        }
    }

    @Test
    fun unknownHostIsDnsFailedWithoutHanging() {
        val attempt = steps.dns("no-such-host.invalid", timeoutMillis = 3_000)
        assertEquals(PathOutcome.DnsFailed, attempt.outcome)
    }

    @Test
    fun localhostResolves() {
        val attempt = steps.dns("localhost")
        assertEquals(PathOutcome.Ok, attempt.outcome)
        assertTrue(attempt.detail.startsWith("answers="))
    }

    @Test
    fun timeoutIsClassifiedAsTimeoutNotRefused() {
        assertEquals(PathOutcome.Timeout, PathTestSteps.classifyConnect(SocketTimeoutException("connect timed out")))
    }
}
