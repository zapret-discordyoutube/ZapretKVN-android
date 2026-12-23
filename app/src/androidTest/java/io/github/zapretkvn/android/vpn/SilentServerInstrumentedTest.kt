package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.network.probes.PersistedServerLatency
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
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
 * Owner 2026-12-22: a server that dies under a working connection: the app says the VPN does not work, holds the programs'
 * requests back instead of pouring them on the server, and goes on by itself when the server is back. REAL data: a VLESS server
 * of the real test subscription (`/data/local/tmp/kvn-test-sub-body`, never printed), reached through a relay on the emulator's
 * host (`scripts/silent-server-relay.py`: 10.0.2.2:28443 carries, 28444 obeys `cut`, `open`, `count`), so the way to a live
 * server can be cut (connections are accepted and stay without a byte) and given back.
 */
@RunWith(AndroidJUnit4::class)
class SilentServerInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profileId: String? = null

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    /** Past the VPN this test runs, by whichever network of the emulator reaches its host. */
    private fun relay(command: String): String? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val under = manager.allNetworks.filter { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
        return under.firstNotNullOfOrNull { network ->
            runCatching {
                network.socketFactory.createSocket(HOST, CONTROL_PORT).use { socket ->
                    socket.soTimeout = 5_000
                    socket.getOutputStream().write("$command\n".toByteArray())
                    socket.getInputStream().bufferedReader().readLine()
                }
            }.onFailure { log("relay by $network: $it") }.getOrNull()
        }
    }

    private fun request(): Boolean = context.contentResolver.call(
        Uri.parse("content://" + ControlTrafficProvider.AUTHORITY), ControlTrafficProvider.METHOD_HTTPS, null, null,
    )?.getBoolean(ControlTrafficProvider.RESULT_SUCCESS) == true

    @Before
    fun allowVpn() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        assumeTrue("no relay on the emulator's host", relay("open") == "ok")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun restore() {
        relay("open")
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            profileId?.let { container.profileStore.delete(it) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aServerThatDiesIsLeftAloneToldOnceAndTakenBackWithoutAReconnect() = runBlocking {
        val body = shell("cat /data/local/tmp/kvn-test-sub-body")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        container.appSelectionStore.replaceAllowlist(setOf(InstrumentationRegistry.getInstrumentation().context.packageName))
        container.profileStore.initialize()
        // A live subscription: a line that is out right now is passed over, never faked.
        val lines = text.lines().map(String::trim).filter { it.startsWith("vless://") && "sni=" in it }
            .distinctBy { Regex("@([^:/?#]+):").find(it)?.groupValues?.get(1) }.take(8)
        var state: VpnConnectionState = container.vpnController.state.value
        for ((index, real) in lines.withIndex()) {
            assertEquals("ok", relay("target " + Regex("@([^:/?#]+:\\d+)").find(real)!!.groupValues[1]))
            val link = Regex("@[^:/?#]+:\\d+").replaceFirst(real, "@$HOST:$SERVER_PORT")
            val server = (ImportParser.parse(link, ProfileSource.Link) as ImportCandidate.Managed).servers.single()
            val profile = container.profileStore.create("silent server", ManagedProfileFactory.single(server), ProfileSource.RawJson)
            profileId?.let { container.profileStore.delete(it) }
            profileId = profile.id
            container.uiSettingsStore.setActiveProfile(profile.id)
            val before = container.vpnController.state.value
            container.vpnController.start(profile.id)
            state = withTimeout(60_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
            log("line ${index + 1} of ${lines.size}: ${if (state is VpnConnectionState.Connected) "connected" else state.toString()}")
            if (state is VpnConnectionState.Connected) break
            container.vpnController.stop()
            withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped || it is VpnConnectionState.Error } }
            delay(3_000)
        }
        assertTrue("no line connected: $state", state is VpnConnectionState.Connected)
        assertTrue("no page before the cut", (1..5).any { request() || run { delay(1_500); false } })

        val stop = AtomicBoolean(false)
        val asked = AtomicInteger()
        val programs = List(12) { thread { while (!stop.get()) { asked.incrementAndGet(); request(); Thread.sleep(100) } } }
        try {
            val atCut = relay("count")!!.toInt()
            relay("cut")
            val cutAt = System.currentTimeMillis()
            withTimeout(120_000) { container.vpnController.pathStatus.first { it == PathStatus.Lost } }
            val told = System.currentTimeMillis() - cutAt
            delay(8_000) // what was already on its way fades out
            val quietFrom = relay("count")!!.toInt()
            val askedFrom = asked.get()
            delay(45_000)
            val quiet = relay("count")!!.toInt() - quietFrom
            val askedQuiet = asked.get() - askedFrom
            log("told after $told ms; dials before the hold ${quietFrom - atCut}; in 45 s of it $quiet, requests of the programs meanwhile $askedQuiet")
            assertTrue("$quiet dials to a silent server in 45 s", quiet <= 6)
            assertTrue("the programs did not ask, nothing is proven ($askedQuiet)", askedQuiet > quiet * 5)
            assertEquals(PathStatus.Lost, container.vpnController.pathStatus.value)
            withTimeout(60_000) { container.serverLatencyStore.entries.first { marks(it) == 1 } }
            log("the line is marked")
            // The report of it says «stopped answering», not «did not start» (field `phase`; a debug build sends nothing).
            val report = withTimeout(10_000) { container.clientReporter.failureReport.first { it != null } }!!
            log("report: running=${report.running}")
            assertTrue("the report calls a dead session a failed start", report.running)
            shot("marked")
            relay("open")
            val openAt = System.currentTimeMillis()
            withTimeout(100_000) { container.vpnController.pathStatus.first { it == PathStatus.Ok } }
            log("back ${System.currentTimeMillis() - openAt} ms after the server")
            withTimeout(5_000) { container.serverLatencyStore.entries.first { marks(it) == 0 } }
            log("the mark is gone")
            shot("cleared")
        } finally {
            stop.set(true)
            programs.forEach { it.join(20_000) }
        }
        assertTrue("the same session all the way", container.vpnController.state.value == state)
        assertTrue("no page after the return", request())
    }

    private fun marks(entries: Map<String, Map<String, PersistedServerLatency>>): Int =
        entries[profileId].orEmpty().values.count { it.markedAtEpochMillis != null }

    /** The real server list as the person sees it now, kept on the device for a look (`/data/local/tmp/kvn-marks-*.png`). */
    private suspend fun shot(name: String) {
        shell("am start -n ${context.packageName}/io.github.zapretkvn.android.MainActivity")
        delay(3_000)
        shell("screencap -p /data/local/tmp/kvn-marks-$name-home.png")
        val size = Regex("(\\d+)x(\\d+)").find(shell("wm size"))!!.groupValues.drop(1).map(String::toInt)
        shell("input tap ${size[0] * 41 / 100} ${size[1] * 925 / 1000}") // «Серверы» of the bottom bar
        delay(2_500)
        shell("screencap -p /data/local/tmp/kvn-marks-$name.png")
        shell("input tap ${size[0] * 7 / 100} ${size[1] * 925 / 1000}")
    }

    private fun log(text: String) = android.util.Log.i("SilentServer", text)

    private companion object {
        const val HOST = "10.0.2.2"
        const val SERVER_PORT = 28443
        const val CONTROL_PORT = 28444
    }
}
