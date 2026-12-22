package io.github.zapretkvn.android.importer

import com.sun.net.httpserver.HttpServer
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.profiles.JvmAtomicProfileWriter
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The subscription link follows the bot. The rules are held to shared/link-devices-cases.json, the same file the Windows app is held to
 * (LinkDevicesTests). The doors of the service open on 2026-12-30: until then a stand-in on loopback answers as the contract says, with the
 * body of the real test subscription. What this does NOT prove is the live service; that run is on the test person of vpnbot.
 */
class LinkDevicesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val services = mutableListOf<Service>()

    @After
    fun stop() = services.forEach(Service::stop)

    private val cases = Json.parseToJsonElement(
        generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "shared/link-devices-cases.json") }.first(File::isFile).readText(),
    ).jsonObject

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    private fun cases(name: String) = cases.getValue(name).jsonArray.map { it.jsonObject }

    @Test
    fun `what is ours, how an answer is read and which link is taken are as written for both apps`() {
        for (case in cases("links")) {
            val expected = case.text("product")?.let { OurLink(case.text("origin")!!, it) }
            assertEquals(case.text("name"), expected, OurLink.of(case.text("url")))
        }
        for (case in cases("answers")) {
            val answer = LinkDevices.parse(case.getValue("status").jsonPrimitive.int, case.text("body")!!)
            assertEquals(case.text("name"), case.text("reply"), answer.reply.name)
            assertEquals(case.text("name"), case.getValue("links").jsonArray.map { it.jsonPrimitive.content }, answer.links.map { "${it.product} ${it.slot}" })
            assertEquals(case.text("name"), case.text("credential").orEmpty(), answer.credential)
        }
        for (case in cases("choices")) {
            val links = case.getValue("links").jsonArray.map { it.jsonArray }
                .map { DeviceLink(it[0].jsonPrimitive.content, it[1].jsonPrimitive.int, it[2].jsonPrimitive.content) }
            assertEquals(case.text("name"), case.text("chosen"), LinkDevices.choose(case.text("current")!!, case["slot"]?.jsonPrimitive?.intOrNull, links)?.url)
        }
    }

    /** The service as the contract describes it. The app asks https://<name>/…; the connection is led here. */
    private class Service(val name: String, private val body: String, private val ours: Boolean = true) {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val people = ConcurrentHashMap<String, MutableList<Triple<String, Int, String>>>()
        val devices = ConcurrentHashMap<String, String>()
        val seen = CopyOnWriteArrayList<String>()
        @Volatile var accessLost = false
        @Volatile var full = false
        @Volatile var forgets = false

        init {
            server.createContext("/") { exchange ->
                val path = exchange.requestURI.path
                seen += "${exchange.requestMethod} $path"
                val (status, text) = answer(path, exchange.requestBody.readBytes().toString(Charsets.UTF_8), exchange.requestHeaders.getFirst("Authorization").orEmpty())
                if (ours) exchange.responseHeaders.add(HttpSubscriptionFetcher.SERVICE_HEADER, "1")
                val bytes = text.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        fun stop() = server.stop(0)

        fun open(url: URL) = URL("http://127.0.0.1:${server.address.port}${url.path}").openConnection() as HttpURLConnection

        fun newLink(person: String, product: String = "vless", slot: Int = 0): String {
            val path = if (product == "mihomo") "/mihomo/v1/${secret(32)}/config.yaml" else "/$product/v1/person$person$slot/${secret(32)}"
            val links = people.getOrPut(person) { CopyOnWriteArrayList() }
            links.removeAll { it.first == product && it.second == slot }
            links += Triple(product, slot, path)
            return "https://$name$path"
        }

        private fun answer(path: String, request: String, authorization: String): Pair<Int, String> {
            fun personOf(p: String) = people.entries.firstOrNull { (_, links) -> links.any { it.third == p } }?.key
            when (path) {
                "/devices/v1/bind" -> {
                    val json = Json.parseToJsonElement(request).jsonObject
                    assertEquals(setOf("schema", "link", "platform"), json.keys) // nothing else leaves the phone
                    assertEquals("", authorization)
                    assertFalse('#' in json.getValue("link").jsonPrimitive.content)
                    if (full) return 409 to """{"reason":"device_limit"}"""
                    val person = personOf(URI(json.getValue("link").jsonPrimitive.content).path) ?: return 401 to """{"reason":"link_not_current"}"""
                    val credential = secret(32)
                    devices[credential] = person
                    return 200 to """{"schema":1,"credential":"$credential","device":"1"}"""
                }
                "/devices/v1/links" -> {
                    val person = devices[authorization.removePrefix("Bearer ")] ?: return 401 to if (forgets) """{"reason":"unknown"}""" else """{"reason":"revoked"}"""
                    if (accessLost) return 403 to """{"reason":"access_lost"}"""
                    return 200 to buildJsonObject {
                        put("schema", 1)
                        put("links", buildJsonArray { people.getValue(person).forEach { (product, slot, p) -> addJsonObject { put("product", product); put("slot", slot); put("url", "https://$name$p#%D0%9C%D0%BE%D0%B9%20VPN") } } })
                    }.toString()
                }
            }
            return if (personOf(path) != null && !accessLost) 200 to body else 404 to "bearer_not_found"
        }

        private fun secret(bytes: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(Random.nextBytes(bytes))
    }

    /** Stands for the Android key store on the JVM: what it writes is not the key itself. */
    private class ReversedBox(var broken: Boolean = false) : SecretBox {
        override fun seal(plain: String) = if (broken) null else "sealed:" + plain.reversed()
        override fun open(sealed: String) = sealed.removePrefix("sealed:").reversed()
    }

    private inner class Phone(private val root: File = folder.newFolder(), val box: ReversedBox = ReversedBox(), live: Boolean = true) {
        val file = File(root, "link-devices.json")
        val sources = SubscriptionSourceStore(File(root, "subs"), JvmAtomicProfileWriter())
        val devices = LinkDeviceStore(file, box, JvmAtomicProfileWriter())
        private fun route(url: URL) = services.first { it.name == url.host }.open(url)
        val fetcher = LinkFollowingFetcher(
            inner = HttpSubscriptionFetcher(openConnection = { url, _ -> route(url) }, onServiceMarker = { url, present -> sources.markService(url, present) }),
            sources = sources,
            devices = devices,
            client = LinkDevicesClient(routes = { listOf(::route) }),
            live = { live },
        )

        /** What the app does when a person adds a subscription: loads it, writes it down, and the new service profile starts the binding. */
        fun add(id: String, url: String) = runBlocking {
            fetcher.fetch(SubscriptionSource(url))
            sources.put(id, SubscriptionSource(url))
            fetcher.bindStored()
        }

        fun refresh(id: String): String = fetcher.fetch(runBlocking { sources.get(id)!! })
        fun link(id: String): String = runBlocking { sources.get(id)!!.url }
        fun restarted() = Phone(root, box)
    }

    private fun service(name: String = "links.example", ours: Boolean = true) = Service(name, body, ours).also { services += it }

    private fun refusal(block: () -> Unit): String {
        try {
            block()
        } catch (error: ImportException) {
            return error.message.orEmpty()
        }
        fail("the refresh had to fail")
        return ""
    }

    @Test
    fun `a link changed in the bot is taken by itself, after a restart too`() {
        val service = service()
        val old = service.newLink("A")
        var phone = Phone()
        phone.add("p", old)
        assertEquals(1, service.devices.size)
        assertFalse("the key is not in the file as it is", service.devices.keys.single() in phone.file.readText())

        val fresh = service.newLink("A")
        phone = phone.restarted()
        assertEquals(body, phone.refresh("p"))
        assertEquals(fresh, phone.link("p"))
        assertTrue("the new link is still a link of our service", phone.sources.isService(fresh))
        assertEquals(emptyList<String>(), phone.sources.fallbacks(fresh))
        assertEquals("no second device in the person's list", 1, service.devices.size)
        assertEquals(service.newLink("A").also { phone.refresh("p") }, phone.link("p")) // and the next change too
    }

    @Test
    fun `a foreign subscription is never told and never replaced`() {
        val ours = service()
        val foreign = service("foreign.example", ours = false) // the same shape of the address, not our service's header
        val phone = Phone()
        phone.add("ours", ours.newLink("A"))
        val link = foreign.newLink("B")
        phone.add("foreign", link)
        phone.refresh("foreign")
        assertTrue(foreign.seen.none { "/devices/" in it })
        assertEquals(link, phone.link("foreign"))
        assertTrue(ours.seen.none { URI(link).path in it })
    }

    @Test
    fun `two subscriptions of one person are one device and a family's are two`() {
        val service = service()
        val phone = Phone()
        phone.add("vless", service.newLink("A"))
        phone.add("naive", service.newLink("A", "naive"))
        assertEquals(1, service.devices.size)
        phone.add("family", service.newLink("B"))
        assertEquals(2, service.devices.size)
        val mine = phone.link("vless")
        val fresh = service.newLink("B")
        phone.refresh("family")
        phone.refresh("vless")
        assertEquals(fresh, phone.link("family"))
        assertEquals(mine, phone.link("vless"))
    }

    @Test
    fun `a device taken off in the bot does not bind itself again and says what to do when the link dies`() {
        val service = service()
        var phone = Phone()
        phone.add("p", service.newLink("A"))
        service.devices.clear()
        repeat(2) { assertEquals(body, phone.refresh("p")) } // the working link goes on working
        phone.fetcher.bindStored()
        phone = phone.restarted()
        phone.refresh("p")
        assertEquals(0, service.devices.size)
        val pasted = service.newLink("A")
        assertEquals(LinkDevices.BIND_AGAIN, refusal { phone.refresh("p") })
        // the person pastes the new link into the same subscription: another link, a new binding
        runBlocking { phone.sources.put("p", SubscriptionSource(pasted)) }
        phone.refresh("p")
        phone.refresh("p")
        assertEquals(1, service.devices.size)
    }

    @Test
    fun `a device the service forgot binds itself again by the link that works`() {
        val service = service().apply { forgets = true }
        val phone = Phone()
        phone.add("p", service.newLink("A") + "#VPN")
        val before = service.devices.keys.single()
        service.devices.clear()
        assertEquals(body, phone.refresh("p"))
        assertNotEquals(before, service.devices.keys.single())
        val fresh = service.newLink("A")
        phone.refresh("p")
        assertEquals(fresh, phone.link("p"))
        assertEquals(1, service.devices.size)
    }

    @Test
    fun `with thirty devices already the subscription works on and the door is not knocked at every refresh`() {
        val service = service().apply { full = true }
        val phone = Phone()
        phone.add("p", service.newLink("A"))
        repeat(3) { assertEquals(body, phone.refresh("p")) }
        assertNull(phone.devices.get(phone.link("p")))
        assertEquals(1, service.seen.count { "/devices/v1/bind" in it })
    }

    @Test
    fun `the end of the access is said in words and the key stays`() {
        val service = service()
        val phone = Phone()
        phone.add("p", service.newLink("A"))
        service.accessLost = true
        assertEquals(LinkDevices.ACCESS_ENDED, refusal { phone.refresh("p") })
        service.accessLost = false
        assertEquals(body, phone.refresh("p"))
        assertEquals(1, service.devices.size)
    }

    @Test
    fun `nothing is asked before the doors are open or when the phone cannot keep a key`() {
        val service = service()
        val early = Phone(live = false)
        early.add("p", service.newLink("A"))
        early.refresh("p")
        val broken = Phone(box = ReversedBox(broken = true))
        broken.add("p", service.newLink("B"))
        broken.refresh("p")
        assertTrue(service.seen.none { "/devices/" in it })
        assertNull(broken.devices.get(broken.link("p")))
    }

    private companion object {
        /** The body of the real test subscription, loaded once; the tests skip without it. */
        val body: String by lazy { HttpSubscriptionFetcher().fetch(SubscriptionSource(RealSubscription.vlessUrl)) }
    }
}
