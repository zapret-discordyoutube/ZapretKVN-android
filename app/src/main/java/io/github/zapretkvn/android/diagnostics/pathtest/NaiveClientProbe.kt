package io.github.zapretkvn.android.diagnostics.pathtest

import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The "real client" step: the SAME stock naive client the connection uses (`libnaive.so`, Chromium's network stack),
 * started with the same flags the core gives it (`--listen=socks://… --proxy=https://… --log=`), and one SOCKS request
 * through it. The ClientHello on the wire is therefore Chromium's own; this class never builds a hello.
 *
 * Credentials are DUMMY random strings made for this attempt: the real user and password are never read, so a log of
 * this step cannot leak them. A working server answers the dummy credentials with an HTTP error; that is success here,
 * because it proves the TLS tunnel with the real client look came up.
 *
 * One known difference from the running client, recorded in the log notes: the real client reaches the server through
 * the core's loopback forwarder (`--host-resolver-rules=MAP`), here naive dials the server itself. TLS, and with it the
 * fingerprint, is naive's in both.
 */
internal class NaiveClientProbe(
    private val executable: File?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val deadlineMillis: Long = DEADLINE_MILLIS,
) {
    fun attempt(target: PathTarget): PathAttempt {
        val started = clock()
        fun done(outcome: PathOutcome, detail: String = "") =
            PathAttempt(PathStep.RealClient, outcome, (clock() - started).coerceAtLeast(0), detail, started)

        val exe = executable
        if (exe == null || !exe.canExecute()) return done(PathOutcome.NotRun, "client_binary_missing")

        val random = SecureRandom()
        fun hex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val listenUser = hex(8)
        val listenPass = hex(16)
        val dummyUser = hex(8)
        val dummyPass = hex(16)
        val port = ServerSocket(0).use { it.localPort }
        val lines = CopyOnWriteArrayList<String>()
        val process = try {
            ProcessBuilder(
                exe.absolutePath,
                "--listen=socks://$listenUser:$listenPass@127.0.0.1:$port",
                "--proxy=https://$dummyUser:$dummyPass@${target.host}:${target.port}",
                "--log=",
            ).redirectErrorStream(true).start()
        } catch (error: Exception) {
            return done(PathOutcome.NotRun, "client_start_failed:${error.javaClass.simpleName}")
        }
        val reader = Thread({
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (lines.size < MAX_LINES) {
                        lines += line.replace(dummyUser, "<hidden>").replace(dummyPass, "<hidden>")
                            .replace(listenUser, "<hidden>").replace(listenPass, "<hidden>")
                    }
                }
            }
        }, "path-test-naive-output").apply { isDaemon = true; start() }

        try {
            if (!waitListening(port, process)) return done(PathOutcome.NotRun, "client_not_listening")
            val reply = socksConnect(port, listenUser, listenPass, "example.com", 443, deadlineMillis - (clock() - started))
            // The client logs its transport error a moment after it answers the request.
            reader.join(OUTPUT_GRACE_MILLIS)
            val (outcome, detail) = classify(reply, lines.toList())
            return done(outcome, detail)
        } finally {
            process.destroyForcibly()
            runCatching { process.waitFor() }
        }
    }

    private fun waitListening(port: Int, process: Process): Boolean {
        val until = clock() + LISTEN_WAIT_MILLIS
        while (clock() < until) {
            if (!process.isAlive) return false
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) }
                return true
            } catch (_: Exception) {
                Thread.sleep(50)
            }
        }
        return false
    }

    /** @return the SOCKS5 reply code, or null when no reply came before the deadline. */
    private fun socksConnect(port: Int, user: String, pass: String, host: String, targetPort: Int, budgetMillis: Long): Int? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 1_000)
                socket.soTimeout = budgetMillis.coerceAtLeast(500).toInt()
                val out = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                out.write(byteArrayOf(5, 1, 2))
                out.flush()
                if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 2) return null
                val u = user.toByteArray()
                val p = pass.toByteArray()
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                out.flush()
                input.readUnsignedByte()
                if (input.readUnsignedByte() != 0) return null
                val name = host.toByteArray()
                out.write(
                    byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
                        byteArrayOf((targetPort shr 8).toByte(), targetPort.toByte()),
                )
                out.flush()
                input.readUnsignedByte()
                input.readUnsignedByte()
            }
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: java.io.IOException) {
            null
        }
    }

    companion object {
        const val DEADLINE_MILLIS = 10_000L
        private const val LISTEN_WAIT_MILLIS = 3_000L
        private const val OUTPUT_GRACE_MILLIS = 400L
        private const val MAX_LINES = 200
        private val ERROR_TOKEN = Regex("ERR_[A-Z0-9_]+")

        /**
         * Maps what the client said to an outcome. Pure and tested on real captured lines.
         *
         * [socksReply] null means the client never answered the request: with a silent server the client waits for its
         * own timeout, so the deadline is the "silent" evidence, unless it printed a more specific error first.
         */
        internal fun classify(socksReply: Int?, lines: List<String>): Pair<PathOutcome, String> {
            val tokens = lines.flatMap { ERROR_TOKEN.findAll(it).map { m -> m.value }.toList() }
            val token = tokens.firstOrNull { it !in HARMLESS }
            if (token != null) {
                val outcome = when (token) {
                    "ERR_TIMED_OUT", "ERR_CONNECTION_TIMED_OUT" -> PathOutcome.Silent
                    "ERR_CONNECTION_RESET" -> PathOutcome.Reset
                    "ERR_CONNECTION_CLOSED", "ERR_EMPTY_RESPONSE" -> PathOutcome.Closed
                    "ERR_CONNECTION_REFUSED" -> PathOutcome.Refused
                    "ERR_NAME_NOT_RESOLVED", "ERR_NAME_RESOLUTION_FAILED" -> PathOutcome.DnsFailed
                    "ERR_ADDRESS_UNREACHABLE", "ERR_INTERNET_DISCONNECTED", "ERR_NETWORK_CHANGED" -> PathOutcome.Unreachable
                    // The server answered the dummy credentials (or its certificate): the tunnel with the real look came up.
                    "ERR_PROXY_AUTH_REQUESTED", "ERR_PROXY_AUTH_UNSUPPORTED", "ERR_TUNNEL_CONNECTION_FAILED",
                    "ERR_PROXY_CERTIFICATE_INVALID", "ERR_UNEXPECTED_PROXY_AUTH",
                    -> PathOutcome.TunnelUp
                    else -> if (token.startsWith("ERR_SSL_") || token.startsWith("ERR_CERT_")) PathOutcome.Alert else PathOutcome.Closed
                }
                return outcome to token
            }
            return when {
                socksReply == 0 -> PathOutcome.TunnelUp to "socks_ok"
                // An answer without a recognised error token proves nothing: never promote it to success.
                socksReply != null -> PathOutcome.Closed to "socks_reply=${socksReply}_no_error_token"
                else -> PathOutcome.Silent to "no_answer_before_deadline"
            }
        }

        /** The client's own readiness noise (patch 0034): not a transport verdict. */
        private val HARMLESS = setOf("ERR_SOCKS_CONNECTION_FAILED")
    }
}
