package io.github.zapretkvn.android.diagnostics.pathtest

import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The plain-socket steps of the path test: DNS, TCP connect and the platform TLS control.
 *
 * These use the platform's own stacks and send nothing the client would not send: there is no hand-built ClientHello
 * here (owner rule 2026-11-29). Each call is one attempt and returns a [PathAttempt]; the runner repeats them.
 */
internal class PathTestSteps(
    private val clock: () -> Long = System::currentTimeMillis,
    private val socketFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
) {
    fun dns(host: String, timeoutMillis: Long = DNS_TIMEOUT_MILLIS): PathAttempt {
        val started = clock()
        val pool = Executors.newSingleThreadExecutor { Thread(it, "path-test-dns").apply { isDaemon = true } }
        return try {
            val addresses = pool.submit(Callable { InetAddress.getAllByName(host) }).get(timeoutMillis, TimeUnit.MILLISECONDS)
            attempt(PathStep.Dns, PathOutcome.Ok, started, "answers=${addresses.size}")
        } catch (timeout: java.util.concurrent.TimeoutException) {
            attempt(PathStep.Dns, PathOutcome.DnsFailed, started, "timeout")
        } catch (failure: java.util.concurrent.ExecutionException) {
            val unknown = failure.cause is UnknownHostException
            attempt(PathStep.Dns, PathOutcome.DnsFailed, started, if (unknown) "unknown_host" else className(failure.cause))
        } finally {
            pool.shutdownNow()
        }
    }

    fun tcp(host: String, port: Int, timeoutMillis: Int = TCP_TIMEOUT_MILLIS): PathAttempt {
        val started = clock()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMillis) }
            attempt(PathStep.Tcp, PathOutcome.Ok, started)
        } catch (error: Throwable) {
            attempt(PathStep.Tcp, classifyConnect(error), started, className(error))
        }
    }

    /**
     * TLS handshake with the platform stack, SNI = the host. Certificate trouble counts as ANSWERED: the server's own
     * flight arrived, which is exactly what a silent front never does.
     */
    fun platformTls(host: String, port: Int, timeoutMillis: Int = TLS_TIMEOUT_MILLIS): PathAttempt {
        val started = clock()
        var raw: Socket? = null
        return try {
            raw = Socket().apply {
                connect(InetSocketAddress(host, port), timeoutMillis)
                soTimeout = timeoutMillis
            }
            val ssl = socketFactory.createSocket(raw, host, port, true) as SSLSocket
            ssl.soTimeout = timeoutMillis
            ssl.startHandshake()
            attempt(PathStep.PlatformTls, PathOutcome.HandshakeOk, started, "protocol=${ssl.session.protocol}")
        } catch (error: Throwable) {
            val (outcome, detail) = classifyTls(error)
            attempt(PathStep.PlatformTls, outcome, started, detail)
        } finally {
            runCatching { raw?.close() }
        }
    }

    private fun attempt(step: PathStep, outcome: PathOutcome, started: Long, detail: String = "") =
        PathAttempt(step, outcome, (clock() - started).coerceAtLeast(0), detail, started)

    companion object {
        const val DNS_TIMEOUT_MILLIS = 5_000L
        const val TCP_TIMEOUT_MILLIS = 5_000
        const val TLS_TIMEOUT_MILLIS = 6_000

        internal fun classifyConnect(error: Throwable): PathOutcome = when {
            error is SocketTimeoutException -> PathOutcome.Timeout
            error is NoRouteToHostException -> PathOutcome.Unreachable
            error is UnknownHostException -> PathOutcome.DnsFailed
            error is ConnectException && error.message.orEmpty().contains("refused", ignoreCase = true) -> PathOutcome.Refused
            error is ConnectException && error.message.orEmpty().contains("unreachable", ignoreCase = true) -> PathOutcome.Unreachable
            error is ConnectException && error.message.orEmpty().contains("timed out", ignoreCase = true) -> PathOutcome.Timeout
            else -> PathOutcome.Unreachable
        }

        internal fun classifyTls(error: Throwable): Pair<PathOutcome, String> {
            val chain = generateSequence(error) { it.cause }.take(8).toList()
            if (chain.any { it is CertificateException }) return PathOutcome.Alert to "server_certificate_seen"
            val message = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
            return when {
                chain.any { it is SocketTimeoutException } && !message.contains("connect") -> PathOutcome.Silent to "no_answer"
                error is ConnectException || error is NoRouteToHostException || message.contains("failed to connect") ->
                    classifyConnect(chain.firstOrNull { it is ConnectException || it is NoRouteToHostException } ?: error) to "tcp"
                message.contains("alert") -> PathOutcome.Alert to "tls_alert"
                message.contains("reset") -> PathOutcome.Reset to "connection_reset"
                message.contains("closed") || message.contains("eof") || message.contains("end of stream") ||
                    message.contains("terminated") -> PathOutcome.Closed to "closed_before_server_hello"
                // A generic handshake failure is NOT proof that the server answered: only a real alert or a seen
                // certificate (above) counts, otherwise a dropped connection would read as a working server.
                error is SSLHandshakeException -> PathOutcome.Closed to "handshake_error"
                error is SSLException -> PathOutcome.Closed to className(error)
                error is SocketException -> PathOutcome.Reset to className(error)
                else -> PathOutcome.Closed to className(error)
            }
        }

        private fun className(error: Throwable?): String = error?.javaClass?.simpleName ?: "unknown"
    }
}
