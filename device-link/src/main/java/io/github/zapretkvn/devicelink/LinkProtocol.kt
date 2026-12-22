package io.github.zapretkvn.devicelink

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** The device link (docs/DEVICE_LINK.md): frames, the id of a device, the sums of the pairing. The twin of Kvn.Link on Windows. */
object LinkProtocol {
    const val MAGIC = "kvn-link"
    const val VERSION = 1
    const val PORT = 47814
    const val DISCOVERY_PORT = 47815
    const val MAX_FRAME = 1024 * 1024
    const val MAX_PACKET = 512

    /** One frame: 4 bytes of length (big-endian) and a JSON object. Null: the other side closed. */
    fun readFrame(input: InputStream): JsonObject? {
        val first = input.read()
        if (first < 0) return null
        val data = DataInputStream(input)
        val length = (first shl 24) or (data.readUnsignedByte() shl 16) or (data.readUnsignedByte() shl 8) or data.readUnsignedByte()
        if (length !in 2..MAX_FRAME) throw IOException("frame of $length bytes")
        val body = ByteArray(length)
        try {
            data.readFully(body)
        } catch (error: EOFException) {
            throw IOException("the connection ended inside a frame", error)
        }
        return runCatching { Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject }.getOrNull()
            ?: throw IOException("a frame is not a JSON object")
    }

    fun frame(message: JsonObject): ByteArray {
        val body = message.toString().toByteArray(Charsets.UTF_8)
        if (body.size > MAX_FRAME) throw IOException("frame of ${body.size} bytes")
        return ByteBuffer.allocate(body.size + 4).putInt(body.size).put(body).array()
    }

    /** A name shown to the person: one line, no control characters, at most 40 characters. */
    fun cleanName(name: String?): String {
        val text = name.orEmpty().filterNot(Char::isISOControl).trim()
        return if (text.isEmpty()) "Устройство" else text.take(40).trimEnd()
    }
}

/** A text field or null; a field of another type is no text: the JSON of the other side is not trusted. */
fun JsonObject.text(key: String, max: Int = 200): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= max }
fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

internal fun message(type: String, vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf<String, JsonElement>("t" to JsonPrimitive(type)).apply { putAll(fields) })
internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
internal fun isHex(text: String?, length: Int): Boolean = text != null && text.length == length && text.all { it in '0'..'9' || it in 'a'..'f' }

object LinkIdentity {
    /** SHA-256 of the public key: the same bytes in Java and in .NET. */
    fun idOf(certificate: X509Certificate): String = hex(MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded))
    fun isId(text: String?): Boolean = isHex(text, 64)
}

object LinkCode {
    private val random = SecureRandom()
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    fun newNonce(): String = hex(ByteArray(16).also(random::nextBytes))
    fun isNonce(text: String?): Boolean = isHex(text, 32)
    fun commit(nonce: String): String = hex(hash("kvn-link commit 1\n$nonce"))

    /** The six digits both devices show, as «123 456». */
    fun digits(callerId: String, listenerId: String, callerNonce: String, listenerNonce: String): String {
        val head = ByteBuffer.wrap(hash("kvn-link code 1\n$callerId\n$listenerId\n$callerNonce\n$listenerNonce")).int.toLong() and 0xFFFFFFFFL
        val text = (head % 1_000_000).toString().padStart(6, '0')
        return text.take(3) + " " + text.drop(3)
    }

    /** The caller knows the secret of the QR code and speaks to the device that showed it. */
    fun qrProof(secret: String, callerId: String, listenerId: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
        return hex(mac.doFinal("kvn-link qr 1\n$callerId\n$listenerId".toByteArray(Charsets.UTF_8)))
    }

    fun same(a: String?, b: String): Boolean = a != null && MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

/** What a peer may ask. */
object LinkRights {
    val READING = setOf("state.get", "state.watch", "servers.list")
    val COMMANDS = setOf("vpn.on", "vpn.off", "server.select", "ping.start", "share.set", "share.login", "hotspot.set", "hotspot.get")

    /** Null: allowed; otherwise the error code of the answer. */
    fun refusal(method: String, paired: Boolean, allowControl: Boolean): String? = when {
        !paired -> "unpaired"
        method in READING -> null
        method !in COMMANDS -> "unknown"
        allowControl -> null
        else -> "denied"
    }
}
