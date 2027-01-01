package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.engines.failover.LineScopes
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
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
 * What a program gets for its UDP while a REAL NaiveProxy line is chosen (owner 2026-12-28: «С юдп плохо работает и стримы лагают»). A program that is
 * refused must hear so at once and every time: silence makes it wait and repeat. The programs are the test package (fresh sockets, real STUN) and, when
 * the caller asks for it with HOLD_SECONDS, Chrome, which the caller opens while the connection is held.
 */
@RunWith(AndroidJUnit4::class)
class NaiveUdpLiveInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val arguments = InstrumentationRegistry.getArguments()
    private var profile: ProfileMetadata? = null

    @Before
    fun allowVpn() {
        assumeTrue("no real NaiveProxy key on the device (adb push to $KEY_FILE)", shell("cat $KEY_FILE").startsWith("naive+https://"))
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun stopAndClean() = runBlocking<Unit> {
        if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
            container.vpnController.stop()
            withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        }
        profile?.let { container.profileStore.delete(it.id) }
        container.uiSettingsStore.setBlockQuic(true)
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aRefusedRequestIsToldSoAtOnceAndEveryTime() = runBlocking<Unit> {
        val blocked = arguments.getString("BLOCK_QUIC", "true").toBoolean()
        connect(blocked)
        assertTrue("the line carries nothing", (1..8).any { answers() || run { delay(2_000); false } })
        val quicPort = stun("stun.cloudflare.com 443 130 60")
        val otherPort = stun("stun.cloudflare.com 3478 10 60")
        Log.i(TAG, "block=$blocked port 443: ${told(quicPort)}; port 3478: ${told(otherPort)}")
        val hold = arguments.getString("HOLD_SECONDS", "0").toLong()
        if (hold > 0) {
            Log.i(TAG, "READY")
            delay(hold * 1_000)
        }
        assertTrue("a refusal that took long or never came: ${told(quicPort)}", quicPort.all { it in -200..-1 })
    }

    /**
     * A call, names and the time through the exit of the key, alone and beside a download, with a small program of its own (`$UDP_PROGRAM`: call with or without downloads, dns, quic).
     * PACKETS=true stands for the word «uot2-own» of the service. Without it the packets are refused at once, as before the exits took UDP (2027-01-01).
     */
    @Test
    fun aCallGoesThroughAnExitThatTakesPackets() = runBlocking<Unit> {
        assumeTrue("no program for the packets on the device", shell("ls $UDP_PROGRAM") == UDP_PROGRAM)
        val takes = arguments.getString("PACKETS", "true").toBoolean()
        val source = LineScopes.packets
        try {
            LineScopes.packets = { takes }
            connect(blockQuic = true)
            assertTrue("the line carries nothing", (1..8).any { answers() || run { delay(2_000); false } })
            val name = arguments.getString("LINE", "?")
            Log.i(TAG, "$name takes=$takes dns: ${shell("$UDP_PROGRAM dns")}")
            val quic = shell("$UDP_PROGRAM quic")
            Log.i(TAG, "$name takes=$takes port 443: $quic")
            val alone = shell("$UDP_PROGRAM call 20")
            Log.i(TAG, "$name takes=$takes call alone: $alone")
            val beside = shell("$UDP_PROGRAM call 20 3")   // three downloads at full speed beside it
            Log.i(TAG, "$name takes=$takes call beside downloads: $beside")
            val speed = Regex("([\\d.]+) Mbit").find(beside)!!.groupValues[1].toDouble()
            assertTrue("the downloads did not go on, nothing is proven: $beside", speed > 5)
            assertTrue("no page after the calls", (1..3).any { answers() })
            assertTrue("port 443 was not refused at once: $quic", quic.split(";").filter { it.isNotBlank() }.all { Regex("refused (\\d+) ms").find(it)?.groupValues?.get(1)?.toInt() in 0..200 })
            for (said in listOf(alone, beside)) {
                val (sent, heard) = Regex("sent (\\d+) answered (\\d+)").find(said)!!.destructured
                if (takes) assertTrue("packets were lost: $said", heard.toInt() >= sent.toInt() * 95 / 100) else assertEquals(said, 0, heard.toInt())
            }
        } finally {
            LineScopes.packets = source
        }
    }

    private fun answers(): Boolean = context.contentResolver.call(
        Uri.parse("content://" + ControlTrafficProvider.AUTHORITY), ControlTrafficProvider.METHOD_HTTPS, "https://www.gstatic.com/generate_204 10000", null,
    )?.getBoolean(ControlTrafficProvider.RESULT_SUCCESS) == true

    private fun told(values: IntArray): String {
        val refused = values.filter { it < 0 }.map { -it - 1 }.sorted()
        val answered = values.filter { it in 1..90_000 }.sorted()
        return "${values.size} sockets, refused ${refused.size} (median ${refused.getOrNull(refused.size / 2)} ms, longest ${refused.lastOrNull()}), " +
            "answered ${answered.size} (median ${answered.getOrNull(answered.size / 2)} ms), silent ${values.count { it == 99_999 }}"
    }

    private fun stun(argument: String): IntArray {
        val result = context.contentResolver.call(Uri.parse("content://" + ControlTrafficProvider.AUTHORITY), ControlTrafficProvider.METHOD_STUN, argument, null)
        return checkNotNull(result?.getIntArray(ControlTrafficProvider.RESULT_VALUES)) { "no result: ${result?.getString(ControlTrafficProvider.RESULT_ERROR)}" }
    }

    private suspend fun connect(blockQuic: Boolean) {
        container.uiSettingsStore.setBlockQuic(blockQuic)
        container.appSelectionStore.replaceAllowlist(setOf("com.android.chrome", "com.android.shell", instrumentation.context.packageName))
        container.profileStore.initialize()
        val servers = (ImportParser.parse(shell("cat $KEY_FILE"), ProfileSource.Link) as ImportCandidate.Managed).servers
        profile = container.profileStore.create(name = "NaiveProxy UDP", rawJson = ManagedProfileFactory.subscription(servers), source = ProfileSource.RawJson)
        val before = container.vpnController.state.value
        container.vpnController.start(checkNotNull(profile).id)
        val state = withTimeout(120_000) {
            container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) }
        }
        assertTrue("not connected: $state", state is VpnConnectionState.Connected)
    }

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
        FileInputStream(descriptor.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
    }

    private companion object {
        const val TAG = "UdpNaive"
        const val UDP_PROGRAM = "/data/local/tmp/kvnudp"
        const val KEY_FILE = "/data/local/tmp/kvn-test-naive-key"
    }
}
