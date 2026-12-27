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
import io.github.zapretkvn.android.vpn.runtime.ServerCarriesLast
import io.github.zapretkvn.clientreports.ReportChecks
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What proves that a server of the person's own works (owner 2026-12-26), on the real AmneziaWG server and the real core. The hard case is the
 * TV box of 25.12: a config with a list of networks, where the check at the start goes past the VPN and says «connected» with a silent server.
 * Needs `/data/local/tmp/kvn-test-subscription` and `-e kvnForeign 1`.
 */
@RunWith(AndroidJUnit4::class)
class ForeignConnectedLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val live = ReportChecks.foreignConnectedLive
    private var profile: ProfileMetadata? = null

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allow() {
        assumeTrue("run by hand", InstrumentationRegistry.getArguments().getString("kvnForeign") == "1")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        shell("input keyevent KEYCODE_WAKEUP")
        ReportChecks.foreignConnectedLive = true
    }

    @After
    fun restore() {
        ReportChecks.foreignConnectedLive = live
        runBlocking { stop() }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    private suspend fun stop() {
        if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
            container.vpnController.stop()
            withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        }
        profile?.let { container.profileStore.delete(it.id) }
        profile = null
    }

    private suspend fun start(conf: String): VpnConnectionState {
        stop()
        ServerCarriesLast.protocol = ""
        val candidate = ImportParser.parse(conf, ProfileSource.Link) as ImportCandidate.WireGuard
        val made = container.profileStore.create(name = "foreign", rawJson = candidate.json, source = ProfileSource.RawJson)
        profile = made
        container.uiSettingsStore.setActiveProfile(made.id)
        val before = container.vpnController.state.value
        container.vpnController.start(made.id)
        return withTimeout(120_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
    }

    private fun download(address: String) {
        shell("sh -c (printf\${IFS}'GET\\040/100mb.bin\\040HTTP/1.1\\r\\nHost:\\040ams.download.datapacket.com\\r\\nRange:\\040bytes=0-199999\\r\\nConnection:\\040close\\r\\n\\r\\n';sleep\${IFS}8)|nc\${IFS}-w\${IFS}8\${IFS}$address\${IFS}80>/dev/null&")
    }

    private suspend fun told(millis: Long): String {
        val end = System.currentTimeMillis() + millis
        while (ServerCarriesLast.protocol.isEmpty() && System.currentTimeMillis() < end) delay(500)
        return ServerCarriesLast.protocol
    }

    @Test
    fun onlyDataThroughTheServerProvesIt() = runBlocking {
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val all = JSONObject(shell("cat /data/local/tmp/kvn-test-subscription"))
        val conf = all.getString("awg_conf_finohost")
        val site = InetAddress.getAllByName("ams.download.datapacket.com").first { it is Inet4Address }.hostAddress!!
        val listed = conf.lines().joinToString("\n") { if (it.trim().startsWith("AllowedIPs", ignoreCase = true)) "AllowedIPs = $site/32" else it }
        val silent = listed.lines().joinToString("\n") { if (it.trim().startsWith("Endpoint", ignoreCase = true)) it.substringBeforeLast(':') + ":9" else it }

        // the core asks a server without a keepalive only when a packet goes there: the check has to send one
        for (conf in listOf(silent, silent.lines().filterNot { it.trim().startsWith("PersistentKeepalive", ignoreCase = true) }.joinToString("\n"))) {
            val from = System.currentTimeMillis()
            val withSilent = start(conf)
            println("foreign: silent server with a list of networks -> ${withSilent::class.simpleName}, ${System.currentTimeMillis() - from} ms: ${(withSilent as? VpnConnectionState.Error)?.message}")
            assertTrue("a silent server is not «connected»", withSilent is VpnConnectionState.Error)
            assertEquals("a silent server proved itself", "", told(1_000))
        }

        // The ordinary config, everything through the VPN: the person and the report hear that the handshake stayed without an answer.
        val dead = conf.lines().joinToString("\n") { if (it.trim().startsWith("Endpoint", ignoreCase = true)) it.substringBeforeLast(':') + ":9" else it }
        val since = System.currentTimeMillis()
        assertTrue("a silent server is not «connected»", start(dead) is VpnConnectionState.Error)
        val said = withTimeout(60_000) { container.clientReporter.lineResults.first { list -> list.any { it.atMillis >= since } } }.first { it.atMillis >= since }.text
        println("foreign: silent ordinary server, ${System.currentTimeMillis() - since} ms -> ${said.take(120)}")
        assertTrue("the stage is not named", "рукопожатие с сервером WireGuard" in said)

        val lazy = listed.lines().filterNot { it.trim().startsWith("PersistentKeepalive", ignoreCase = true) }.joinToString("\n")
        for (conf in listOf(lazy, listed)) {
            val from = System.currentTimeMillis()
            val withListed = start(conf)
            println("foreign: live server with a list of networks -> ${withListed::class.simpleName}, ${System.currentTimeMillis() - from} ms")
            assertTrue("not connected with the list: ${withListed::class.simpleName}", withListed is VpnConnectionState.Connected)
        }
        println("foreign: live server with a list of networks, before any data -> '${told(6_000)}'")
        repeat(2) { download(site) }
        assertEquals("awg", told(30_000))

        val whole = start(conf)
        assertTrue("not connected: ${whole::class.simpleName}", whole is VpnConnectionState.Connected)
        repeat(2) { download(site) }
        assertEquals("awg", told(30_000))
        println("foreign: PASSED")
    }
}
