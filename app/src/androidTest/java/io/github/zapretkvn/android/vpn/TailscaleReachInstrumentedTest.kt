package io.github.zapretkvn.android.vpn

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.tailnet.TailnetPhase
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The node reaches the REAL control server of Tailscale through the selected VPN server (owner 2026-12-29: his node went away and did not come back).
 * [TailscaleLiveInstrumentedTest] has a control server beside the phone, so it never goes this way. No account is needed: the login link is the answer of
 * the control server; it is not opened and not printed. The files /data/local/tmp/kvn-reach-*, one subscription body or key each, name the lines.
 */
@RunWith(AndroidJUnit4::class)
class TailscaleReachInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val vpn get() = container.vpnController

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    private suspend fun stop() {
        if (vpn.state.value is VpnConnectionState.Stopped) return
        vpn.stop()
        withTimeout(30_000) { vpn.state.first { it is VpnConnectionState.Stopped } }
    }

    private suspend fun connected() = withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }

    @After
    fun restore() = runBlocking {
        stop()
        container.uiSettingsStore.resetTailscale(keepOn = false)
        shell("svc wifi enable")
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
        Unit
    }

    @Test
    fun theControlServerAnswersThroughTheVpnAfterEveryRestart() = runBlocking {
        val files = shell("ls /data/local/tmp").lines().filter { it.startsWith("kvn-reach-") }
        assumeTrue("no real lines here", files.isNotEmpty())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        File(context.filesDir, "tailscale-control-url").delete()
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        val failed = mutableListOf<String>()
        for (file in files) {
            val body = shell("cat /data/local/tmp/$file")
            val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
            val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
            val profile = container.profileStore.create("reach $file", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
            container.uiSettingsStore.setActiveProfile(profile.id)
            container.uiSettingsStore.resetTailscale(keepOn = true)
            container.uiSettingsStore.setTailscale(true)
            suspend fun link(what: String, begin: suspend () -> Unit) {
                val from = SystemClock.elapsedRealtime()
                begin()
                // A restart keeps the last words of the old node for a moment.
                withTimeoutOrNull(1_500) { vpn.tailnet.first { it.phase != TailnetPhase.NeedsLogin } }
                val seen = withTimeoutOrNull(90_000) { vpn.tailnet.first { it.phase == TailnetPhase.NeedsLogin && it.loginUrl != null } }
                val line = "$file $what: ${if (seen == null) "NO ANSWER, phase ${vpn.tailnet.value.phase}, vpn ${vpn.state.value::class.simpleName}" else "${SystemClock.elapsedRealtime() - from} ms"}"
                Log.i(TAG, line)
                if (seen == null) failed += line
            }
            suspend fun connect() {
                stop()
                vpn.start(profile.id)
                connected()
            }
            link("first start") { connect() }
            repeat(3) { link("restart ${it + 1}") { connect() } }
            repeat(2) { round -> link("replaced while running ${round + 1}") { vpn.restart(profile.id, "Перезапуск VPN"); delay(3_000); connected() } }
            link("on mobile data") { shell("svc wifi disable"); delay(6_000); connected() }
            link("back on Wi-Fi") { shell("svc wifi enable"); delay(8_000); connected() }
            stop()
            container.profileStore.delete(profile.id)
        }
        assertTrue(failed.joinToString("\n"), failed.isEmpty())
    }

    private companion object { const val TAG = "TailscaleReach" }
}
