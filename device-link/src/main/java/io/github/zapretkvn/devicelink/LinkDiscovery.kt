package io.github.zapretkvn.devicelink

import java.net.InetAddress
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A device that answered in the network. The id is only its word here; the TLS key proves it when it is called. */
data class LinkFound(val id: String, val name: String, val kind: String, val address: String, val port: Int)

/** The words of the search (UDP). Pure: packets in, packets out; the sockets belong to the app, which has to keep them outside its own VPN. */
object LinkDiscovery {
    fun who(myId: String): ByteArray = pack("who", myId)

    fun here(myId: String, name: String, kind: String, port: Int): ByteArray =
        pack("here", myId, "name" to JsonPrimitive(LinkProtocol.cleanName(name)), "kind" to JsonPrimitive(kind), "port" to JsonPrimitive(port))

    private fun pack(op: String, id: String, vararg more: Pair<String, JsonElement>): ByteArray = JsonObject(
        mapOf("op" to JsonPrimitive(op), "id" to JsonPrimitive(id)) + more +
            mapOf("z" to JsonPrimitive(LinkProtocol.MAGIC), "v" to JsonPrimitive(LinkProtocol.VERSION)),
    ).toString().toByteArray(Charsets.UTF_8)

    fun unpack(packet: ByteArray, length: Int = packet.size): JsonObject? {
        if (length !in 1..LinkProtocol.MAX_PACKET) return null
        val o = runCatching { Json.parseToJsonElement(String(packet, 0, length, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return null
        return o.takeIf { it.text("z") == LinkProtocol.MAGIC && (it.number("v") ?: 0) >= 1 && LinkIdentity.isId(it.text("id")) }
    }

    /** The answer to a packet, or null: silence. The name goes only to a paired device or while the person looks for devices here ([visible]). */
    fun reply(packet: ByteArray, length: Int, from: String, myId: String, name: String, kind: String, port: Int, visible: Boolean, paired: (String) -> Boolean): ByteArray? {
        if (!isHomeAddress(from)) return null
        val m = unpack(packet, length)?.takeIf { it.text("op") == "who" } ?: return null
        val asker = m.text("id")!!
        return if (asker != myId && (visible || paired(asker))) here(myId, name, kind, port) else null
    }

    fun read(packet: ByteArray, length: Int, from: String, myId: String): LinkFound? {
        if (!isHomeAddress(from)) return null
        val m = unpack(packet, length)?.takeIf { it.text("op") == "here" && it.text("id") != myId } ?: return null
        val port = m.number("port")?.takeIf { it in 1024..65535 } ?: return null
        return LinkFound(m.text("id")!!, LinkProtocol.cleanName(m.text("name")), m.text("kind")?.takeIf { it == "windows" || it == "android" } ?: "other", from, port.toInt())
    }

    /** A PC that has just come up («up»): its id and port, for a paired phone to call. */
    fun readUp(packet: ByteArray, length: Int, from: String): Pair<String, Int>? {
        if (!isHomeAddress(from)) return null
        val m = unpack(packet, length)?.takeIf { it.text("op") == "up" } ?: return null
        val port = m.number("port")?.takeIf { it in 1024..65535 } ?: return null
        return m.text("id")!! to port.toInt()
    }

    /** A PC that asks this phone to call it for a pairing («pair»): only while the page «Устройства» is open here. */
    fun readPair(packet: ByteArray, length: Int, from: String): LinkFound? {
        if (!isHomeAddress(from)) return null
        val m = unpack(packet, length)?.takeIf { it.text("op") == "pair" } ?: return null
        val port = m.number("port")?.takeIf { it in 1024..65535 } ?: return null
        return LinkFound(m.text("id")!!, LinkProtocol.cleanName(m.text("name")), "windows", from, port.toInt())
    }

    private val ADDRESS = Regex("^[0-9.]{7,15}$|^[0-9a-fA-F:]*:[0-9a-fA-F:.]*$")

    /** An address of a home network: private IPv4, link-local or unique local IPv6. Text only, never a name to be resolved. */
    fun isHomeAddress(address: String): Boolean {
        val plain = address.substringBefore('%')
        if (!ADDRESS.matches(plain)) return false
        val ip = runCatching { InetAddress.getByName(plain) }.getOrNull() ?: return false
        val bytes = ip.address
        return ip.isLoopbackAddress || ip.isLinkLocalAddress || (bytes.size == 4 && ip.isSiteLocalAddress) || (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc)
    }
}
