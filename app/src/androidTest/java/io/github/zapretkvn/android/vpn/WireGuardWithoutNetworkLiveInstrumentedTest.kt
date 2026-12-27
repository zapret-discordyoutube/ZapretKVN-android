package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * There is a network but no way to the server (a phone between two networks, a network with IPv6 only): the dial fails and the bind of a real AmneziaWG
 * server has no socket. The next packet then ended the core and the whole process (field crashes of 0.7.22-0.7.36, core patch 0064). The core lives in
 * this process, so a crash ends the run. Only on an emulator of one's own with `su`: it adds an «unreachable» rule for the server and switches Wi-Fi off.
 * Needs `/data/local/tmp/kvn-test-subscription` and `-e kvnNoNetwork 1`.
 */
@RunWith(AndroidJUnit4::class)
class WireGuardWithoutNetworkLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profile: ProfileMetadata? = null

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allow() {
        assumeTrue("run by hand", InstrumentationRegistry.getArguments().getString("kvnNoNetwork") == "1")
        assumeTrue("only on an emulator", Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        shell("input keyevent KEYCODE_WAKEUP")
    }

    @After
    fun restore() {
        way(open = true)
        shell("svc wifi enable")
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            profile?.let { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    /** The bytes a program inside the VPN gets for one request; the answer has a body of 20 000 bytes. */
    private fun ask(address: String, seconds: Int): Int =
        shell("sh -c (printf\${IFS}'GET\\040/100mb.bin\\040HTTP/1.1\\r\\nHost:\\040ams.download.datapacket.com\\r\\nRange:\\040bytes=0-19999\\r\\nConnection:\\040close\\r\\n\\r\\n';sleep\${IFS}$seconds)|nc\${IFS}-w\${IFS}$seconds\${IFS}$address\${IFS}80|wc\${IFS}-c").toIntOrNull() ?: 0

    private var addresses = listOf<String>()

    private fun way(open: Boolean) = addresses.forEach { shell("su 0 ip rule ${if (open) "del" else "add"} to $it/32 pref 1 unreachable") }

    private suspend fun start(id: String): VpnConnectionState {
        val before = container.vpnController.state.value
        container.vpnController.start(id)
        return withTimeout(120_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
    }

    private fun carriesWithin(site: String, millis: Long): Long {
        val from = System.currentTimeMillis()
        while (System.currentTimeMillis() - from < millis) if (ask(site, 8) > 20_000) return System.currentTimeMillis() - from
        return -1
    }

    @Test
    fun theCoreLivesWithoutAWayToTheServerAndCarriesAgainWithOne() = runBlocking {
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val conf = JSONObject(shell("cat /data/local/tmp/kvn-test-subscription")).getString("awg_conf_finohost")
        val site = InetAddress.getAllByName("ams.download.datapacket.com").first { it is Inet4Address }.hostAddress!!
        addresses = InetAddress.getAllByName(conf.lines().first { it.trim().startsWith("Endpoint", ignoreCase = true) }.substringAfter('=').trim().substringBeforeLast(':')).filterIsInstance<Inet4Address>().map { it.hostAddress!! }
        val candidate = ImportParser.parse(conf, ProfileSource.Link) as ImportCandidate.WireGuard
        val made = container.profileStore.create(name = "no way", rawJson = candidate.json, source = ProfileSource.RawJson)
        profile = made
        container.uiSettingsStore.setActiveProfile(made.id)

        if (InstrumentationRegistry.getArguments().getString("kvnPart") != "change") {
            way(open = false)
            val from = System.currentTimeMillis()
            val refused = start(made.id)
            println("no way at the start: ${refused::class.simpleName} after ${System.currentTimeMillis() - from} ms, the core lived")
            way(open = true)
            assertTrue("connected without a way to the server", refused is VpnConnectionState.Error)
        }

        val state = start(made.id)
        assertTrue("not connected: ${state::class.simpleName}", state is VpnConnectionState.Connected)
        assertTrue("nothing came", carriesWithin(site, 30_000) >= 0)
        way(open = false)
        shell("svc wifi disable")
        val gone = System.currentTimeMillis()
        var asked = 0
        while (System.currentTimeMillis() - gone < 30_000) {
            asked++
            ask(site, 3)
            delay(300)
        }
        println("no way after a change of the network: the core lived 30 s, asked $asked times, state ${container.vpnController.state.value::class.simpleName}")
        way(open = true)
        val back = carriesWithin(site, 90_000)
        println("the way is back: data after $back ms")
        assertTrue("the line did not carry again", back >= 0)
        println("no way: PASSED")
    }
}
