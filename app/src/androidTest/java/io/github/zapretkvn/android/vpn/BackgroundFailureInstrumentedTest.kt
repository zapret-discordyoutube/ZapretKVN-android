package io.github.zapretkvn.android.vpn

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A failure of background threads under a running VPN (owner 2026-12-30: 0.7.41-0.7.44 ended on more than half of the devices that way). The process and
 * the VPN go on. Real lines as in [ManyStartsInstrumentedTest].
 */
@RunWith(AndroidJUnit4::class)
class BackgroundFailureInstrumentedTest {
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

    @After
    fun restore() = runBlocking {
        stop()
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
        Unit
    }

    private suspend fun selected(id: String): String? =
        ConfigAnalyzer.selectorGroups(ParsedConfig.parse(container.profileStore.read(id).json)).firstOrNull()?.default

    @Test
    fun aFailedBackgroundThreadLeavesTheVpnRunning() = runBlocking {
        val names = shell("ls /data/local/tmp").lines()
        val file = names.firstOrNull { it.startsWith("kvn-reach-") }
        assumeTrue("no real lines here", file != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        container.profileStore.initialize()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        val body = shell("cat /data/local/tmp/$file")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("background failure", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        container.uiSettingsStore.setActiveProfile(profile.id)
        vpn.start(profile.id)
        withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }
        val pid = android.os.Process.myPid()
        repeat(3) { Thread({ throw InterruptedException("test") }, "background-test").apply { start(); join(10_000) } }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { error("a coroutine nobody watches") }.join()
        kotlinx.coroutines.delay(5_000)
        assertTrue("the VPN still runs", vpn.state.value is VpnConnectionState.Connected)
        Log.i(TAG, "background failures: the process $pid and the VPN go on")
        stop()
        container.profileStore.delete(profile.id)
    }

    private companion object { const val TAG = "ManyStarts" }
}
