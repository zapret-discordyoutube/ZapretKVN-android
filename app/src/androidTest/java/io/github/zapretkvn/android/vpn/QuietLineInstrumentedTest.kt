package io.github.zapretkvn.android.vpn

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the VPN itself says on the network while no program uses it and the screen is off. Every packet that comes in wakes a sleeping phone (the owner's
 * Pixel, 31.12.2026: one every 13-15 s in the morning, all on the connection with the server). Android counts the packets per app; the counter is read
 * once a second, and the seconds in which something came are written down (the capture of the emulator does not see its Wi-Fi). Real lines
 * (/data/local/tmp/kvn-reach-*); nothing is asserted.
 */
@RunWith(AndroidJUnit4::class)
class QuietLineInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val vpn get() = container.vpnController

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Test
    fun nobodyAsksAndTheScreenIsOff() = runBlocking {
        val files = shell("ls /data/local/tmp").lines().filter { it.startsWith("kvn-reach-") && !it.endsWith("dead") }
        assumeTrue("no real lines here", files.isNotEmpty())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        for (file in files) {
            val body = shell("cat /data/local/tmp/$file")
            val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
            val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
            val profile = container.profileStore.create("quiet $file", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
            container.uiSettingsStore.setActiveProfile(profile.id)
            vpn.start(profile.id)
            withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }
            shell("curl -s -m 15 -o /dev/null http://cp.cloudflare.com/generate_204")
            shell("input keyevent 223")
            delay(SETTLE_MILLIS)
            val uid = android.os.Process.myUid()
            var received = android.net.TrafficStats.getUidRxPackets(uid)
            val sentBefore = android.net.TrafficStats.getUidTxPackets(uid)
            val receivedBefore = received
            val moments = ArrayList<String>()
            repeat(WINDOW_SECONDS) { second ->
                delay(1_000)
                val now = android.net.TrafficStats.getUidRxPackets(uid)
                if (now != received) moments += "$second:${now - received}"
                received = now
            }
            val sent = android.net.TrafficStats.getUidTxPackets(uid) - sentBefore
            Log.i(TAG, "QUIET $file ${WINDOW_SECONDS}s in ${received - receivedBefore} out $sent, seconds with packets ${moments.size}, ${vpn.state.value.javaClass.simpleName}")
            moments.chunked(20).forEach { Log.i(TAG, "QUIET-AT $file ${it.joinToString(" ")}") }
            shell("input keyevent 224")
            vpn.stop()
            withTimeout(30_000) { vpn.state.first { it is VpnConnectionState.Stopped } }
            container.profileStore.delete(profile.id)
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
        Unit
    }

    private companion object {
        const val TAG = "ManyStarts"
        const val SETTLE_MILLIS = 60_000L
        const val WINDOW_SECONDS = 480
    }
}
