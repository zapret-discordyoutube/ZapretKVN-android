package io.github.zapretkvn.devicelink

import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** The phone's side against the real Windows code: scripts/test-device-link-interop.sh starts DeviceLinkHostTests of the Windows repository and names its file. */
class LinkInteropTest {
    private lateinit var host: List<String>
    private val port get() = host[0].toInt()
    private val hello = LinkHello("Pixel 9", "android", "test")
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }

    @Before
    fun findTheHost() {
        val file = System.getenv("KVN_LINK_HOST_FILE")?.let(::File)
        assumeTrue("no Windows side named", file?.isFile == true)
        host = file!!.readText().trim().split(' ')
    }

    private fun call(key: LinkKey, expected: String? = host[1]) = LinkConnection.call(Socket(), InetSocketAddress("127.0.0.1", port), key, hello, expected)

    private fun LinkConnection.start(machine: LinkPairing): LinkedBlockingQueue<String> {
        val digits = LinkedBlockingQueue<String>()
        onPairing = { frame -> synchronized(machine) { machine.handle(frame) }?.let(::send) }
        onEvent = { what, news -> if (what == "digits") digits.add(news.text("d")!!) }
        thread(isDaemon = true) { run(pool) }
        return digits
    }

    private fun until(done: () -> Boolean) {
        repeat(500) { if (done()) return else Thread.sleep(10) }
        assertTrue(done())
    }

    @Test
    fun pairsByDigitsThenBothSidesCommand() {
        val key = newLinkKey()
        call(key, expected = null).use { pc ->
            assertEquals(host[1], pc.peerId)
            assertEquals(LinkHello("Компьютер", "windows", "test"), pc.peer)
            val machine = LinkPairing(true, key.id, pc.peerId)
            val shownOnPc = pc.start(machine)
            assertEquals("unpaired", assertThrows(LinkRefusedException::class.java) { pc.ask("servers.list") }.code)
            pc.send(machine.start())
            until { synchronized(machine) { machine.status == PairingStatus.Compare } }
            assertEquals(shownOnPc.poll(5, TimeUnit.SECONDS), machine.digits)
            pc.send(synchronized(machine) { machine.confirm() }!!)
            until { synchronized(machine) { machine.status == PairingStatus.Paired } }

            val servers = pc.ask("servers.list").jsonArray
            assertEquals(2000, servers.size)
            assertEquals("Сервер 1999", servers.last().jsonObject.text("name"))
            // the PC asks the phone back while it answers the phone
            pc.onRequest = { method, args -> JsonPrimitive("$method ${args.text("x")}") }
            val both = pc.ask("vpn.on", JsonObject(mapOf("x" to JsonPrimitive("да")))).jsonObject
            assertEquals(JsonPrimitive("state.get да"), both["phone"])
        }
    }

    @Test
    fun theQrSecretPairsOnceAndAWrongKeyIsRefused() {
        val key = newLinkKey()
        call(key).use { pc ->
            val machine = LinkPairing(true, key.id, pc.peerId)
            pc.start(machine)
            pc.send(machine.start(host[2]))
            until { synchronized(machine) { machine.status == PairingStatus.Paired } }
        }
        val other = newLinkKey()
        call(other).use { pc ->
            val machine = LinkPairing(true, other.id, pc.peerId)
            pc.start(machine)
            pc.send(machine.start(host[2]))
            until { synchronized(machine) { machine.status == PairingStatus.Failed } }
        }
        assertThrows(java.io.IOException::class.java) { call(key, expected = "a".repeat(64)) }
    }

    @Test
    fun findsThePcInTheNetwork() {
        val me = "2".repeat(64)
        DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { udp ->
            udp.soTimeout = 3000
            val who = LinkDiscovery.who(me)
            udp.send(DatagramPacket(who, who.size, InetAddress.getLoopbackAddress(), host[3].toInt()))
            val answer = DatagramPacket(ByteArray(600), 600).also(udp::receive)
            assertEquals(LinkFound(host[1], "Компьютер", "windows", "127.0.0.1", port), LinkDiscovery.read(answer.data, answer.length, answer.address.hostAddress!!, me))
        }
    }
}
