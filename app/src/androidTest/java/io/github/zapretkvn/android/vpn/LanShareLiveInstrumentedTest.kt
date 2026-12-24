package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.LanShareOptions
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.network.HomeNetworkAddress
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.ui.ThemeMode
import io.github.zapretkvn.android.ui.lanShareOpenPort
import io.github.zapretkvn.android.ui.settings.lanDevices
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Раздать VPN этого телефона» on a device with REAL data: a VLESS server of the real test subscription (`/data/local/tmp/kvn-test-sub-body`,
 * never printed), the real core, and an HTTP proxy client that comes to the device's home address the way a TV does. The port with
 * a login refuses a stranger, the port without one carries a real HTTPS answer, the core names the client. With `-e kvnShots 1` the
 * pages are photographed (`/data/local/tmp/kvn-share-*.png`).
 */
@RunWith(AndroidJUnit4::class)
class LanShareLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profileId: String? = null

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allowVpn() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun restore() {
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            container.uiSettingsStore.setLanShare(false)
            container.uiSettingsStore.setLanShareOpen(false)
            profileId?.let { container.profileStore.delete(it) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aDeviceOfTheHomeNetworkUsesTheVpnWithALoginAndWithoutOne() = runBlocking {
        val body = shell("cat /data/local/tmp/kvn-test-sub-body")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        container.appSelectionStore.replaceAllowlist(setOf(InstrumentationRegistry.getInstrumentation().context.packageName))
        container.profileStore.initialize()
        container.uiSettingsStore.setLanShare(true)
        container.uiSettingsStore.setLanShareOpen(true)
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("Моя подписка", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        val before = container.vpnController.state.value
        container.vpnController.start(profile.id)
        val state = withTimeout(120_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
        assertTrue("not connected: $state", state is VpnConnectionState.Connected)

        val settings = container.uiSettingsStore.settings.first()
        val address = HomeNetworkAddress.current(strict = true)!!.hostAddress!!
        val login = "Basic " + android.util.Base64.encodeToString("${settings.lanShareUser}:${settings.lanSharePassword}".toByteArray(), android.util.Base64.NO_WRAP)
        assertEquals("a stranger at the port with a login", 407, page(address, settings.lanSharePort, null).first)
        assertEquals("a device with the login", 200 to 204, page(address, settings.lanSharePort, login))
        assertEquals("a tv at the port without a password", 200 to 204, page(address, settings.lanShareOpenPort, null))

        val withLogin = container.vpnController.inboundDevices(LanShareOptions.TAG)
        val open = container.vpnController.inboundDevices(LanShareOptions.OPEN_TAG)
        android.util.Log.i("LanShare", "devices by login $withLogin, without $open")
        assertEquals(listOf(address), lanDevices(withLogin, "").map { it.address })
        assertEquals(listOf(address), lanDevices("", open).map { it.address })

        if (InstrumentationRegistry.getArguments().getString("kvnShots") == "1") shots(servers.size)
    }

    /** Status of CONNECT and of a real HTTPS request through it. */
    private fun page(address: String, port: Int, login: String?): Pair<Int, Int> = Socket().use { socket ->
        socket.connect(InetSocketAddress(address, port), 5_000)
        socket.soTimeout = 20_000
        val auth = if (login == null) "" else "Proxy-Authorization: $login\r\n"
        socket.getOutputStream().write("CONNECT $PAGE:443 HTTP/1.1\r\nHost: $PAGE:443\r\n$auth\r\n".toByteArray())
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val b = socket.getInputStream().read(); if (b < 0) break; head.append(b.toChar()) }
        val connect = head.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (connect != 200) return connect to 0
        val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, PAGE, 443, true) as SSLSocket
        tls.startHandshake()
        tls.outputStream.write("GET /generate_204 HTTP/1.1\r\nHost: $PAGE\r\nConnection: close\r\n\r\n".toByteArray())
        connect to (tls.inputStream.bufferedReader().readLine().split(' ')[1].toInt())
    }

    /** The real pages as the person sees them, both themes: Home, the settings, every kind of device. The addresses on them are the emulator's own. */
    private suspend fun shots(servers: Int) {
        assertTrue(servers > 0)
        for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
            val name = theme.name.lowercase()
            container.uiSettingsStore.setThemeMode(theme)
            shell("am start -n ${context.packageName}/io.github.zapretkvn.android.MainActivity")
            delay(4_000)
            find("Устройства", scroll = true)
            save("$name-home")
            tap("Устройства")
            delay(1_500)
            save("$name-devices")
            find("Раздать VPN этого телефона", scroll = true)
            tap("Раздать VPN этого телефона")
            delay(1_500)
            for (kind in listOf("Телефон Android", "iPhone, iPad", "Компьютер", "Телевизор, приставка")) {
                repeat(3) { scroll(forward = false); delay(500) }
                tap(kind)
                delay(700)
                val id = listOf("phone", "iphone", "computer", "tv")[listOf("Телефон Android", "iPhone, iPad", "Компьютер", "Телевизор, приставка").indexOf(kind)]
                save("$name-$id-1")
                scroll(forward = true)
                delay(700)
                save("$name-$id-2")
                scroll(forward = true)
                delay(700)
                save("$name-$id-3")
            }
            repeat(3) { shell("input keyevent KEYCODE_BACK"); delay(1_000) }
        }
    }

    private fun save(name: String) = shell("screencap -p /data/local/tmp/kvn-share-$name.png")

    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = ArrayList<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) { if (node == null) return; found += node; for (i in 0 until node.childCount) walk(node.getChild(i)) }
        if (Build.VERSION.SDK_INT >= 34) automation.clearCache() // a scrolled Compose list leaves old nodes in it
        walk(automation.rootInActiveWindow)
        return found
    }

    private suspend fun find(text: String, scroll: Boolean = false): AccessibilityNodeInfo {
        repeat(12) {
            nodes().filter { text in "${it.text} ${it.contentDescription}" }.minByOrNull { "${it.text}".length }?.let { return it }
            android.util.Log.i("LanShare", "screen: " + nodes().mapNotNull { it.text ?: it.contentDescription }.joinToString(" | ").take(600))
            if (scroll) scroll(forward = true)
            delay(500)
        }
        error("no «$text» on the screen")
    }

    private suspend fun tap(text: String) {
        repeat(6) {
            var node: AccessibilityNodeInfo? = find(text)
            while (node != null && !node.isClickable) node = node.parent
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            delay(500)
        }
        error("«$text» cannot be pressed")
    }

    private fun scroll(forward: Boolean) {
        nodes().firstOrNull { it.isScrollable }?.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    private companion object {
        const val PAGE = "www.gstatic.com"
    }
}
