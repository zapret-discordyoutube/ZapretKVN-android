package io.github.zapretkvn.devicelink

import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** The whole phone side against the whole PC side ([LinkHub] of the Windows program), see LinkInteropTest. */
class LinkPhoneTest {
    private lateinit var host: List<String>
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    @Volatile private var peers = emptyList<LinkPeer>()
    @Volatile private var allow = true
    private val asked = CopyOnWriteArrayList<String>()
    private val news = CopyOnWriteArrayList<String>()

    @Before
    fun findTheHost() {
        val file = System.getenv("KVN_LINK_HOST_FILE")?.let(::File)
        assumeTrue("no Windows side named", file?.isFile == true)
        host = file!!.readText().trim().split(' ')
    }

    private fun phone() = LinkPhone(
        LinkPhoneHost(
            key = newLinkKey(), name = { "Pixel 9" }, app = "test", peers = { peers }, savePeers = { peers = it }, allowControl = { allow },
            handle = { peer, method, args -> asked += "${peer.name} $method ${args.text("server")}"; JsonObject(mapOf("vpn" to JsonPrimitive("connecting"))) },
            socket = { Socket() }, datagram = { port -> DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), if (port == host[6].toInt()) 0 else port)) },
            broadcasts = { listOf("127.0.0.1") }, log = {},
        ),
        pool, searchPort = host[6].toInt(),
    ).apply { onNews = { _, what, body -> news += "$what ${body.text("vpn")}" } }

    private fun until(what: String, done: () -> Boolean) {
        repeat(800) { if (done()) return else Thread.sleep(10) }
        assertTrue(what, done())
    }

    @Test
    fun findsPairsByDigitsCommandsBothWaysAndCallsAgain() {
        val phone = phone()
        phone.start()
        val pc = phone.find(1500).single()
        assertEquals("Мой ПК", pc.name)
        assertEquals(host[5], pc.id)
        var digits = ""
        phone.onPairing = { s -> if (s.status == PairingStatus.Compare && !s.confirmed) { digits = s.digits; s.confirm() } }
        phone.pair(pc)
        until("paired") { phone.isOnline(pc.id) }
        assertTrue(digits, Regex("[0-9]{3} [0-9]{3}").matches(digits))
        assertEquals("Pixel 9", phone.ask(pc.id, "state.get").jsonObject.text("peer"))
        // the PC answers this command by commanding the phone
        assertEquals("connecting", phone.ask(pc.id, "vpn.on").jsonObject.text("vpn"))
        assertEquals("Мой ПК server.select s1", asked.single())
        allow = false
        assertThrows(LinkRefusedException::class.java) { phone.ask(pc.id, "vpn.on") }
        allow = true
        phone.ask(pc.id, "vpn.off")
        until("news") { "state off" in news }

        phone.stop()
        until("gone") { !phone.isOnline(pc.id) }
        // the PC has moved: the kept address is dead, the search finds it
        peers = peers.map { it.copy(port = 1024) }
        phone.start()
        until("on line again") { phone.isOnline(pc.id) }
        assertEquals(host[4].toInt(), peers.single().port)

        phone.forget(pc.id)
        assertFalse(phone.isOnline(pc.id))
        assertThrows(IOException::class.java) { phone.ask(pc.id, "state.get") }
        phone.stop()
    }

    /** The app asks for the state the moment the PC is on line: the question must not overtake the phone's own «yes» (seen on an emulator 2026-12-22). */
    @Test
    fun aQuestionAtTheMomentOfPairingIsAnswered() {
        repeat(15) { round ->
            peers = emptyList()
            val phone = phone()
            val answers = java.util.concurrent.LinkedBlockingQueue<String>()
            phone.onChanged = { if (phone.isOnline(host[5])) pool.execute { answers += runCatching { phone.ask(host[5], "state.get").jsonObject.text("peer")!! }.getOrElse { it.toString() } } }
            phone.onPairing = { s -> if (s.status == PairingStatus.Compare && !s.confirmed) { Thread.sleep(20); s.confirm() } }
            phone.start()
            phone.pair(LinkFound(host[5], "Мой ПК", "windows", "127.0.0.1", host[4].toInt()))
            assertEquals("round $round", "Pixel 9", answers.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            phone.stop()
        }
    }

    @Test
    fun pairsByTheQrCodeOfThePc() {
        val phone = phone()
        phone.start()
        phone.pair(LinkInvite.parse(host[7])!!)
        until("paired") { phone.isOnline(host[5]) }
        phone.stop()
    }
}
