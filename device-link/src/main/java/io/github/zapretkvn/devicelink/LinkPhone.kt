package io.github.zapretkvn.devicelink

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A paired device as it is kept on disk. */
data class LinkPeer(val id: String, val name: String, val kind: String, val pairedAt: Long, val address: String, val port: Int)

/** Everything the app gives the phone's side. [socket] and [datagram] must already be outside the app's own VPN; [datagram] is bound to the port. */
class LinkPhoneHost(
    val key: LinkKey,
    val name: () -> String,
    val app: String,
    val peers: () -> List<LinkPeer>,
    val savePeers: (List<LinkPeer>) -> Unit,
    val allowControl: () -> Boolean,
    val handle: (peer: LinkPeer, method: String, args: JsonObject) -> JsonElement?,
    val socket: () -> Socket,
    val datagram: (port: Int) -> DatagramSocket,
    /** Where the search is sent: the broadcast addresses of the home networks. */
    val broadcasts: () -> List<String>,
    val log: (String) -> Unit,
)

/** A pairing on the screen. */
class LinkPairingSession internal constructor(private val phone: LinkPhone, internal val connection: LinkConnection, private val machine: LinkPairing) {
    val peerId: String get() = connection.peerId
    val peerName: String get() = connection.peer.name
    val status: PairingStatus get() = synchronized(machine) { machine.status }
    val digits: String get() = synchronized(machine) { machine.digits }
    val why: String get() = synchronized(machine) { machine.why }

    /** The person has said yes here and the PC is still waited for. */
    @Volatile var confirmed = false
        private set
    private var told = false

    internal fun step(act: (LinkPairing) -> JsonObject?) {
        val (say, over) = synchronized(machine) {
            val answer = act(machine)
            val end = !told && (machine.status == PairingStatus.Paired || machine.status == PairingStatus.Failed)
            if (end) told = true
            answer to end
        }
        // Kept here before the PC hears the last word: its first command must find it paired. On line only after that word: a question of
        // this phone that overtakes its own «yes» is answered «unpaired».
        if (over && status == PairingStatus.Paired) phone.remember(connection)
        say?.let(connection::send)
        if (over) phone.ended(this)
        if (over && status == PairingStatus.Failed) connection.close()
        phone.onPairing?.invoke(this)
    }

    fun confirm() {
        confirmed = true
        step { it.confirm() }
    }

    fun reject(reason: String = "сопряжение отменено") = step { it.reject(reason) }
}

/**
 * The phone's side of the device link (docs/DEVICE_LINK.md): it calls the paired PCs, hears a PC that has come up, pairs and answers commands.
 * It never listens on TCP and has no timer: the app says when to call ([callAll]: the VPN is up, the app is open, the network has changed), a
 * PC wakes it by a packet, and a lost connection is called again once. Blocking work runs on [executor].
 */
class LinkPhone(private val host: LinkPhoneHost, private val executor: Executor, private val searchPort: Int = LinkProtocol.DISCOVERY_PORT) {
    val id: String = host.key.id

    /** The page «Устройства» is open: a stranger sees the name and may ask for a pairing. */
    @Volatile var visible = false
    @Volatile var onChanged: (() -> Unit)? = null
    @Volatile var onPairing: ((LinkPairingSession) -> Unit)? = null
    @Volatile var onNews: ((id: String, what: String, news: JsonObject) -> Unit)? = null

    /** Somebody began or stopped looking at the live state of this phone ([watched]). */
    @Volatile var onWatched: (() -> Unit)? = null

    private val online = ConcurrentHashMap<String, LinkConnection>()
    private val watching = ConcurrentHashMap.newKeySet<String>()
    private val calling = ConcurrentHashMap.newKeySet<String>()
    private val peersLock = Any()

    @Volatile private var ears: DatagramSocket? = null
    @Volatile private var pairing: LinkPairingSession? = null

    val running: Boolean get() = ears != null
    fun isOnline(peerId: String): Boolean = online.containsKey(peerId)

    /** Somebody looks at the live state of this phone: only then the speed is sent. */
    val watched: Boolean get() = watching.any(online::containsKey)
    private fun peerOf(peerId: String) = host.peers().firstOrNull { it.id == peerId }

    @Synchronized
    fun start() {
        if (ears != null) return
        val socket = try {
            host.datagram(searchPort)
        } catch (error: IOException) {
            host.log("поиск устройств не работает: ${error.message}")
            return
        }
        ears = socket
        executor.execute { hear(socket) }
        callAll()
    }

    @Synchronized
    fun stop() {
        ears?.close()
        ears = null
        pairing?.reject()
        online.values.toList().forEach(LinkConnection::close)
    }

    /** The sockets made before a change of the VPN or of the network lead nowhere: opens the ears anew and calls everybody who is not on line. */
    @Synchronized
    fun renew() {
        if (ears == null) return
        ears?.close()
        ears = null
        start()
    }

    private fun hear(socket: DatagramSocket) {
        val packet = DatagramPacket(ByteArray(LinkProtocol.MAX_PACKET + 1), LinkProtocol.MAX_PACKET + 1)
        while (!socket.isClosed) {
            try {
                packet.length = packet.data.size
                socket.receive(packet)
                val from = packet.address.hostAddress ?: continue
                LinkDiscovery.readUp(packet.data, packet.length, from)?.let { (peerId, port) ->
                    val peer = peerOf(peerId)
                    // A PC that says «I am here» may have lost the old connection with its network (its access point rebuilds it), while this side would
                    // notice only after minutes of silence: the old one is asked, and without an answer the PC is called again.
                    if (peer != null) executor.execute { if (online[peerId]?.alive() != true) callPeer(peer.copy(address = from, port = port), search = false) }
                }
                if (visible) LinkDiscovery.readPair(packet.data, packet.length, from)?.let { found -> executor.execute { runCatching { pair(found) } } }
                // a phone answers with the port of its ears: that is where a PC asks it to call
                LinkDiscovery.reply(packet.data, packet.length, from, id, host.name(), "android", socket.localPort, visible) { peerOf(it) != null }
                    ?.let { socket.send(DatagramPacket(it, it.size, packet.socketAddress)) }
            } catch (_: IOException) {
                if (!socket.isClosed) Thread.sleep(200) // the network went away; the next packet comes from the new one
            }
        }
    }

    fun callAll() {
        if (ears == null) return
        host.peers().filterNot { isOnline(it.id) }.forEach { peer -> executor.execute { callPeer(peer, search = true) } }
    }

    private fun callPeer(peer: LinkPeer, search: Boolean) {
        if (ears == null || isOnline(peer.id) || !calling.add(peer.id)) return
        try {
            val known = peer.port > 0 && LinkDiscovery.isHomeAddress(peer.address)
            if (known && runCatching { serve(connect(peer.address, peer.port, peer.id)) }.isSuccess) return
            if (!search) return
            find(SEARCH_MILLIS, peer).firstOrNull { it.id == peer.id && (it.address != peer.address || it.port != peer.port) }
                ?.let { found -> runCatching { serve(connect(found.address, found.port, peer.id)) } }
        } finally {
            calling.remove(peer.id)
        }
    }

    private fun connect(address: String, port: Int, expectedId: String?): LinkConnection =
        LinkConnection.call(host.socket(), InetSocketAddress(address, port), host.key, LinkHello(host.name(), "android", host.app), expectedId)

    /** The connection of a paired PC goes on line; it is read on a thread of its own. */
    private fun serve(connection: LinkConnection) {
        wire(connection)
        goOnline(connection)
        executor.execute { connection.run(executor) }
    }

    private fun wire(connection: LinkConnection) {
        val port = connection.port
        connection.onRequest = { method, args ->
            val peer = peerOf(connection.peerId)
            LinkRights.refusal(method, peer != null, host.allowControl())?.let { throw LinkRefusedException(it) }
            if (method == "state.watch") {
                if (args.flag("on")) watching += connection.peerId else watching -= connection.peerId
                onWatched?.invoke()
            }
            host.handle(peer!!, method, args)
        }
        connection.onEvent = { what, news -> if (peerOf(connection.peerId) != null) onNews?.invoke(connection.peerId, what, news) }
        val since = System.nanoTime()
        connection.onClosed = {
            if (online.remove(connection.peerId, connection)) {
                host.log("связь с «${connection.peer.name}» закончилась: ${connection.ended ?: "закрыта здесь"}")
                watching -= connection.peerId
                onWatched?.invoke()
                onChanged?.invoke()
                val held = System.nanoTime() - since > HELD_NANOS
                // once: a PC that has gone is heard again by its own «up»
                if (held && ears != null) peerOf(connection.peerId)?.let { peer -> executor.execute { callPeer(peer.copy(address = connection.address, port = port), search = true) } }
            }
            pairing?.takeIf { it.connection === connection }?.reject("связь с устройством оборвалась")
        }
    }

    private fun goOnline(connection: LinkConnection) {
        remember(connection)
        online.put(connection.peerId, connection)?.takeIf { it !== connection }?.close()
        onChanged?.invoke()
    }

    internal fun remember(connection: LinkConnection) {
        synchronized(peersLock) {
            val peers = host.peers()
            val old = peers.firstOrNull { it.id == connection.peerId }
            val peer = LinkPeer(connection.peerId, connection.peer.name, connection.peer.kind, old?.pairedAt ?: (System.currentTimeMillis() / 1000), connection.address, connection.port)
            if (peer != old) host.savePeers(if (old == null) peers + peer else peers.map { if (it.id == peer.id) peer else it })
        }
    }

    /** «Забыть»: a stranger from now on; its connection ends at once. */
    fun forget(peerId: String) {
        synchronized(peersLock) { host.savePeers(host.peers().filterNot { it.id == peerId }) }
        watching -= peerId
        online.remove(peerId)?.close()
        onChanged?.invoke()
    }

    /** The devices of the home network that answer within [millis]. */
    fun find(millis: Int, alsoAsk: LinkPeer? = null): List<LinkFound> {
        val found = LinkedHashMap<String, LinkFound>()
        try {
            host.datagram(0).use { socket ->
                socket.broadcast = true
                val who = LinkDiscovery.who(id)
                (host.broadcasts() + listOfNotNull(alsoAsk?.address?.takeIf(LinkDiscovery::isHomeAddress))).distinct().forEach { address ->
                    runCatching { socket.send(DatagramPacket(who, who.size, InetAddress.getByName(address), searchPort)) }
                }
                val end = System.nanoTime() + millis * 1_000_000L
                val packet = DatagramPacket(ByteArray(LinkProtocol.MAX_PACKET + 1), LinkProtocol.MAX_PACKET + 1)
                while (true) {
                    val left = (end - System.nanoTime()) / 1_000_000
                    if (left <= 0) break
                    socket.soTimeout = left.toInt().coerceAtLeast(1)
                    packet.length = packet.data.size
                    socket.receive(packet)
                    LinkDiscovery.read(packet.data, packet.length, packet.address.hostAddress.orEmpty(), id)?.let { found.putIfAbsent(it.id, it) }
                    if (alsoAsk != null && alsoAsk.id in found) break
                }
            }
        } catch (_: SocketTimeoutException) {
            // the time is over
        } catch (error: IOException) {
            host.log("поиск устройств: ${error.message}")
        }
        return found.values.toList()
    }

    /** Pairing by digits with a PC of the list. Blocks until the PC has answered the call. */
    fun pair(device: LinkFound) = begin(connect(device.address, device.port, device.id), null)

    /** Pairing by the QR code of the PC: the first of its addresses that answers with the right key. */
    fun pair(invite: LinkInvite) {
        var last: IOException? = null
        for (address in invite.addresses) {
            val connection = try {
                connect(address, invite.port, invite.id)
            } catch (error: IOException) {
                last = error
                continue
            }
            return begin(connection, invite.secret)
        }
        throw last ?: IOException("нет адреса")
    }

    private fun begin(connection: LinkConnection, secret: String?) {
        pairing?.reject()
        val session = LinkPairingSession(this, connection, LinkPairing(true, id, connection.peerId))
        pairing = session
        wire(connection)
        connection.onPairing = { frame -> session.step { it.handle(frame) } }
        executor.execute { connection.run(executor) }
        session.step { it.start(secret) }
    }

    internal fun ended(session: LinkPairingSession) {
        if (pairing === session) pairing = null
        if (session.status == PairingStatus.Paired) {
            goOnline(session.connection)
            host.log("устройство сопряжено: ${session.peerName}")
        } else {
            host.log("сопряжение не состоялось: ${session.why}")
        }
    }

    /** Asks a paired PC; see [LinkConnection.ask] for what it throws. */
    fun ask(peerId: String, method: String, args: JsonObject = JsonObject(emptyMap())): JsonElement =
        (online[peerId] ?: throw IOException("устройство не на связи")).ask(method, args)

    fun tell(what: String, news: JsonObject, live: Boolean = false) {
        online.forEach { (peerId, connection) -> if (!live || peerId in watching) executor.execute { connection.tell(what, news) } }
    }

    companion object {
        const val SEARCH_MILLIS = 2_500
        private const val HELD_NANOS = 10_000_000_000L

        /** The argument of «state.watch». */
        fun watch(on: Boolean): JsonObject = JsonObject(mapOf("on" to JsonPrimitive(on)))
    }
}
