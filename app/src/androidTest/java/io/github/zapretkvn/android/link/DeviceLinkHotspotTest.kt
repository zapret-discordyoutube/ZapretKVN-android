package io.github.zapretkvn.android.link

import android.app.UiAutomation
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.vpn.VpnConnectionState
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A real phone and the real Windows program with a Wi-Fi card, in one home network: the phone finds the PC, pairs, changes its server, turns its
 * hotspot on, moves to it, goes on line there again and gets the VPN of the PC («Выходить в интернет через этот компьютер»), then comes back.
 * `/data/local/tmp/link-get.sh` asks for a page with nc and prints its first line. Runs only with `-e linkLive <text of the QR code>`; the PC must be connected. ADB over Wi-Fi is lost on the way: start it detached on the phone.
 */
@RunWith(AndroidJUnit4::class)
class DeviceLinkHotspotTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val container = (instrumentation.targetContext.applicationContext as ZapretApplication).container
    private val link = container.deviceLink
    private val nothing = JsonObject(emptyMap())

    private fun shell(command: String): String =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    private fun say(what: String) { Log.i("DeviceLinkLive", what) }
    private fun ask(method: String, args: JsonObject = nothing) = link.askForTest(method, args) as JsonObject
    private fun JsonObject.word(key: String) = (this[key] as? JsonPrimitive)?.content
    private fun args(key: String, value: JsonElement) = JsonObject(mapOf(key to value))

    /** The answer of a page through the Wi-Fi itself, past any VPN of the phone. */
    private fun throughWifi(address: String = "https://ya.ru/"): Int {
        val manager = instrumentation.targetContext.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = manager.allNetworks.first { manager.getNetworkCapabilities(it)?.run { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true }
        val connection = wifi.openConnection(URL(address)) as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.instanceFollowRedirects = false
        return try { connection.responseCode } finally { connection.disconnect() }
    }

    @Test
    fun theHotspotOfThePcCarriesThisPhone() = runBlocking {
        val invite = InstrumentationRegistry.getArguments().getString("linkLive")
        assumeTrue("no PC named", invite != null)
        val pkg = instrumentation.targetContext.packageName
        var joined: String? = null
        try {
            link.setPageOpen(true)
            withTimeout(5_000) { link.state.first { !it.searching } }
            link.search()
            val found = withTimeout(15_000) { link.state.first { it.found != null } }.found!!
            say("search: ${found.size} PC, named ${found.count { it.name.isNotEmpty() }}")
            assertTrue("the PC is not seen in the home network", found.any { it.name.isNotEmpty() })

            assertTrue(link.pairByCode(invite!!))
            val paired = withTimeout(25_000) { link.state.first { it.online.isNotEmpty() || it.message != null } }
            assertEquals(paired.message, 1, paired.online.size)
            link.consumeMessage()
            val id = paired.online.single()
            say("paired")
            val seen = withTimeout(15_000) { link.state.first { it.remote != null && it.servers != null } }
            assertEquals("on", seen.remote!!.word("vpn"))
            val servers = (seen.servers!!["servers"] as JsonArray).map { (it as JsonObject).word("id")!! }
            val now = (seen.remote!!["server"] as JsonObject).word("id")
            say("the PC has ${servers.size} servers")

            // another server while the VPN of the PC is on; a server of a live list may be down, the PC then says so by its state
            val other = servers.first { it != now }
            ask("server.select", args("server", JsonPrimitive(other)))
            withTimeout(60_000) { link.state.first { s -> s.remote?.word("vpn") == "on" && (s.remote!!["server"] as? JsonObject)?.word("id") == other } }
            say("the server of the PC is changed")

            val spot = ask("hotspot.set", args("on", JsonPrimitive(true)))
            assertEquals("true", spot.word("on"))
            val name = spot.word("name")!!
            val password = spot.word("password")!!
            assertTrue(password.none(Char::isWhitespace))
            say("the hotspot is on")
            joined = name.toByteArray().joinToString("") { "%02x".format(it) }
            repeat(4) {
                if (link.state.value.peers.none { it.address.startsWith(HOTSPOT) }) {
                    shell("cmd wifi connect-network $joined wpa2 $password -x -d")
                    delay(12_000)
                }
            }
            withTimeout(60_000) { link.state.first { s -> id in s.online && s.peers.first { it.id == id }.address.startsWith(HOTSPOT) } }
            say("on line over the hotspot")
            assertEquals("on", ask("state.get").word("vpn"))
            assertTrue(throughWifi() in 200..399)
            say("the hotspot has internet")

            shell("appops set $pkg ACTIVATE_VPN allow")
            container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
            link.usePc { container.vpnController.start(it) }
            val state = withTimeout(60_000) { container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
            assertTrue(link.state.value.message ?: state.toString(), state is VpnConnectionState.Connected)
            say("the VPN goes through the PC")
            // «link-get.sh»: a page asked for with nc, a phone has no curl
            var page = ""
            repeat(3) { if ("204" !in page) page = shell("sh /data/local/tmp/link-get.sh") }
            assertTrue("no page through the PC: «$page»", "204" in page)
            withTimeout(20_000) { link.state.first { id in it.online } }
            assertNotNull(ask("state.get").word("vpn"))
            say("a page has come through the PC, the link lives")

            container.vpnController.stop()
            withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            withTimeout(20_000) { link.state.first { id in it.online } }
            try { ask("hotspot.set", args("on", JsonPrimitive(false))) } catch (gone: IOException) { say("the answer went with the network: ${gone.message}") }
            leave(joined)
            joined = null
            withTimeout(120_000) { link.state.first { s -> id in s.online && !s.peers.first { it.id == id }.address.startsWith(HOTSPOT) } }
            say("on line at home again")
            assertEquals("false", (ask("state.get")["hotspot"] as JsonObject).word("on"))
            link.forget(id)
        } finally {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) container.vpnController.stop()
            joined?.let(::leave)
            shell("appops set $pkg ACTIVATE_VPN default")
            link.setPageOpen(false)
        }
    }

    /**
     * The hotspot alone, for a device without the app: the PC is in the TUN mode, its hotspot is on. `-e linkSpot <name in hex> -e linkPass <password>`.
     * That the page went through the VPN is read on the PC: its core names the connections from ${HOTSPOT}x.
     */
    @Test
    fun theHotspotInTheTunModeNeedsNoApp() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val name = arguments.getString("linkSpot")
        val password = arguments.getString("linkPass")
        assumeTrue("no hotspot named", name != null && password != null)
        try {
            say("at home: ya.ru ${runCatching { throughWifi() }.getOrNull()}, a blocked site ${runCatching { throughWifi(BLOCKED) }.getOrNull()}")
            repeat(3) {
                if (HOTSPOT !in shell("ip -4 addr show wlan0")) {
                    shell("cmd wifi connect-network $name wpa2 $password -x -d")
                    delay(12_000)
                }
            }
            assertTrue("not on the hotspot", HOTSPOT in shell("ip -4 addr show wlan0"))
            val open = runCatching { throughWifi() }
            val blocked = runCatching { throughWifi(BLOCKED) }
            say("on the hotspot: ya.ru $open, a blocked site $blocked")
            assertTrue(open.toString(), open.getOrThrow() in 200..399)
            assertTrue(blocked.toString(), blocked.getOrThrow() in 200..499)
        } finally {
            name?.let(::leave)
        }
    }

    /** The network of the PC is forgotten; Android goes back to the home network itself. */
    private fun leave(hex: String) {
        val name = String(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        shell("cmd wifi list-networks").lines().filter { name in it }.mapNotNull { it.trim().substringBefore(' ').toIntOrNull() }.forEach { shell("cmd wifi forget-network $it") }
    }

    private companion object {
        /** Windows gives its hotspot this network. */
        const val HOTSPOT = "192.168.137."

        /** Closed by the providers of the owner's country: opens only through the VPN. */
        const val BLOCKED = "https://rutracker.org/"
    }
}
