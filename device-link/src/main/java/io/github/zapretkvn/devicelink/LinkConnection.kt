package io.github.zapretkvn.devicelink

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The key of this device; on Android the private half never leaves the AndroidKeyStore. */
class LinkKey(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val id: String = LinkIdentity.idOf(certificate)
}

data class LinkHello(val name: String, val kind: String, val app: String)

/** A refusal of the other side; [code] is one of its error codes. */
class LinkRefusedException(val code: String) : IOException(code)

/**
 * One TLS connection to a device whose key is known by its id; both sides ask and answer over it. All calls block: the app runs them on
 * its IO threads. The phone always calls, so it has no listening port (docs/DEVICE_LINK.md, «Channel»).
 */
class LinkConnection private constructor(private val socket: SSLSocket, private val plain: Socket, val peerId: String, val peer: LinkHello) : AutoCloseable {
    /** A command of the other side; [LinkRefusedException] becomes its error code. Runs on [executor]. */
    @Volatile var onRequest: ((method: String, args: JsonObject) -> JsonElement?)? = null
    @Volatile var onEvent: ((what: String, news: JsonObject) -> Unit)? = null
    @Volatile var onPairing: ((JsonObject) -> Unit)? = null
    @Volatile var onClosed: (() -> Unit)? = null

    val address: String = socket.inetAddress?.hostAddress.orEmpty()
    val port: Int = socket.port
    private val input = BufferedInputStream(socket.inputStream)
    private val waiting = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val next = AtomicLong()
    private val closed = AtomicBoolean()

    /** Why it has ended, for the log; null: closed here. */
    @Volatile var ended: String? = null
        private set

    /** Reads until the connection ends. */
    fun run(executor: Executor) {
        try {
            socket.soTimeout = SILENCE_MILLIS
            while (true) {
                val m = LinkProtocol.readFrame(input)
                if (m == null) {
                    ended = "закрыла другая сторона"
                    return
                }
                val type = m.text("t").orEmpty()
                when {
                    type == "req" -> executor.execute { answer(m) }
                    type == "res" -> m.number("id")?.let(waiting::remove)?.complete(m)
                    type == "ev" -> onEvent?.invoke(m.text("m").orEmpty(), m["p"] as? JsonObject ?: EMPTY)
                    type.startsWith("pair.") -> onPairing?.invoke(m)
                    // any other word is a ping or comes from a newer version
                }
            }
        } catch (error: IOException) {
            // the other side went away, or was silent for too long
            if (ended == null) ended = error.toString()
        } finally {
            close()
        }
    }

    private fun answer(m: JsonObject) {
        val id = JsonPrimitive(m.number("id") ?: return)
        val reply = try {
            val handler = onRequest ?: throw LinkRefusedException("unknown")
            message("res", "id" to id, "ok" to JsonPrimitive(true), "r" to (handler(m.text("m").orEmpty(), m["p"] as? JsonObject ?: EMPTY) ?: JsonNull))
                .also(LinkProtocol::frame) // an answer that is too long is a failure the other side hears of, not a silence
        } catch (refusal: LinkRefusedException) {
            message("res", "id" to id, "ok" to JsonPrimitive(false), "err" to JsonPrimitive(refusal.code))
        } catch (_: Exception) {
            message("res", "id" to id, "ok" to JsonPrimitive(false), "err" to JsonPrimitive("failed"))
        }
        send(reply)
    }

    /** True: handed to the network. A write that fails closes the connection. */
    fun send(message: JsonObject): Boolean {
        if (closed.get()) return false
        return try {
            val frame = LinkProtocol.frame(message)
            synchronized(socket) { socket.outputStream.run { write(frame); flush() } }
            true
        } catch (error: IOException) {
            if (ended == null) ended = error.toString()
            close()
            false
        }
    }

    /**
     * The other side has said «I am here», which it does after its network was rebuilt: does this connection still lead there? A dead one gives a
     * reset at best and silence at worst, so an answer is waited for; without one the connection is closed.
     */
    fun alive(): Boolean = try {
        ask("state.get", seconds = ALIVE_SECONDS)
        true
    } catch (_: LinkRefusedException) {
        true
    } catch (error: IOException) {
        if (ended == null) ended = "не отвечает"
        close()
        false
    }

    fun tell(what: String, news: JsonObject): Boolean = send(message("ev", "m" to JsonPrimitive(what), "p" to news))

    /** Asks the other side: [LinkRefusedException] when it says no, IOException without an answer. */
    fun ask(method: String, args: JsonObject = EMPTY, seconds: Long = if (method == "hotspot.set") HOTSPOT_SECONDS else ANSWER_SECONDS): JsonElement {
        val id = next.incrementAndGet()
        val wait = CompletableFuture<JsonObject>()
        waiting[id] = wait
        try {
            if (!send(message("req", "id" to JsonPrimitive(id), "m" to JsonPrimitive(method), "p" to args))) throw IOException("нет связи с устройством")
            val m = wait.get(seconds, TimeUnit.SECONDS)
            if (!m.flag("ok")) throw LinkRefusedException(m.text("err") ?: "failed")
            return m["r"] ?: JsonNull
        } catch (error: TimeoutException) {
            throw IOException("устройство не ответило", error)
        } catch (error: ExecutionException) {
            throw IOException("связь с устройством оборвалась", error)
        } finally {
            waiting.remove(id)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // the plain socket under the TLS one: a TLS goodbye may block on a network that is gone
        runCatching { plain.close() }
        runCatching { socket.close() }
        val gone = IOException(ended ?: "закрыта здесь")
        waiting.values.forEach { it.completeExceptionally(gone) }
        onClosed?.invoke()
    }

    companion object {
        const val HANDSHAKE_MILLIS = 8_000
        const val ANSWER_SECONDS = 20L
        private const val ALIVE_SECONDS = 5L

        /** Windows needs 15-20 s for its hotspot (measured on a real PC on 2026-12-22). */
        private const val HOTSPOT_SECONDS = 60L
        const val SILENCE_MILLIS = 6 * 60_000
        private val EMPTY = JsonObject(emptyMap())

        /**
         * Calls a device. [plain]: an unconnected socket the app has already taken out of its own VPN. [expectedId]: the key the other side
         * must have (a paired one, or the one of the QR code); null for a pairing by digits.
         */
        fun call(plain: Socket, to: InetSocketAddress, me: LinkKey, hello: LinkHello, expectedId: String?): LinkConnection {
            var secure: SSLSocket? = null
            try {
                plain.connect(to, HANDSHAKE_MILLIS)
                plain.tcpNoDelay = true
                val trust = PinnedKey(expectedId)
                val context = SSLContext.getInstance("TLS").apply { init(arrayOf(OwnKey(me)), arrayOf(trust), null) }
                val socket = context.socketFactory.createSocket(plain, "kvn-link", to.port, true) as SSLSocket
                secure = socket
                socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                socket.soTimeout = HANDSHAKE_MILLIS
                socket.startHandshake()
                val peerId = trust.seen ?: throw IOException("устройство не назвало себя")
                socket.outputStream.run {
                    write(
                        LinkProtocol.frame(
                            message(
                                "hello", "v" to JsonPrimitive(LinkProtocol.VERSION), "name" to JsonPrimitive(LinkProtocol.cleanName(hello.name)),
                                "kind" to JsonPrimitive(hello.kind), "app" to JsonPrimitive(hello.app),
                            ),
                        ),
                    )
                    flush()
                }
                val said = LinkProtocol.readFrame(socket.inputStream)
                if (said == null || said.text("t") != "hello" || (said.number("v") ?: 0) < 1) throw IOException("это не Zapret KVN")
                val kind = said.text("kind")?.takeIf { it == "windows" || it == "android" } ?: "other"
                return LinkConnection(socket, plain, peerId, LinkHello(LinkProtocol.cleanName(said.text("name")), kind, said.text("app", 40).orEmpty()))
            } catch (error: Exception) {
                runCatching { secure?.close() }
                runCatching { plain.close() }
                throw if (error is IOException) error else IOException(error)
            }
        }
    }
}

/** Nobody checks a chain here: both certificates are self-signed, the key itself is the device. */
private class PinnedKey(private val expectedId: String?) : X509ExtendedTrustManager() {
    @Volatile var seen: String? = null

    private fun check(chain: Array<out X509Certificate>?) {
        val id = chain?.firstOrNull()?.let(LinkIdentity::idOf) ?: throw CertificateException("no key")
        if (expectedId != null && id != expectedId) throw CertificateException("another device")
        seen = id
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private class OwnKey(private val key: LinkKey) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String = ALIAS
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String = ALIAS
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = ALIAS
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(ALIAS)
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(key.certificate)
    override fun getPrivateKey(alias: String?): PrivateKey = key.privateKey

    private companion object { const val ALIAS = "kvn-link" }
}
