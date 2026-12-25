package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.diagnostics.VpnRuntimeMetrics
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.engines.failover.LineWeights
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Three REAL lines of the test person's subscription (`/data/local/tmp/kvn-full-lines`, one link per row, never printed) and the
 * programs of the shell behind the VPN: `/data/local/tmp/kvnget`, a static Go client (GET over one kept connection, or a slow download). Opt-in `-e kvnFullLine 1`.
 *
 * 1. The core measures real connections to a YouTube cache node: a spare one, an answered request.
 * 2. The app itself leaves the person's line for the second one (injected failure, as in [FailbackInstrumentedTest]), the service
 *    calls the second line full, and the app moves new connections to the third by itself, while a download that was open goes on.
 *    The smart check rests for 10 minutes after a switch, so the test takes about 12 minutes.
 */
@RunWith(AndroidJUnit4::class)
class FullLineLiveInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val weights = LineWeights.source
    private var profileId: String? = null

    @Before
    fun allowVpn() {
        assumeTrue("opt-in: pass -e kvnFullLine 1", InstrumentationRegistry.getArguments().getString("kvnFullLine") == "1")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
    }

    @After
    fun stopAndClean() {
        LineWeights.source = weights
        runBlocking {
            VpnTestHooks.reset()
            container.vpnController.setDiagnosticsVisible(false)
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeoutOrNull(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            profileId?.let { container.profileStore.delete(it) }
        }
        shell("svc power stayon false")
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aFullLineIsLeftAndTheOpenDownloadGoesOn() = runBlocking<Unit> {
        val servers = shell("cat /data/local/tmp/kvn-full-lines").lines().filter { it.startsWith("vless://") }
            .map { (ImportParser.parse(it, ProfileSource.Link) as ImportCandidate.Managed).servers.single() }
        assertEquals("three real lines are needed", 3, servers.size)
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        container.uiSettingsStore.setWarpEntryHop(false)
        container.uiSettingsStore.setReturnToPick(false)
        container.vpnController.setDiagnosticsVisible(true)
        val profile = container.profileStore.create("full-line", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        profileId = profile.id
        val tags = ConfigAnalyzer.selectorGroups(container.profileStore.read(profile.id).json).first { it.tag == ConfigAnalyzer.MANAGED_SELECTOR_TAG }
            .outbounds.filter { it != "direct" }.take(3)
        val (pick, full, free) = tags
        LineWeights.source = { null }

        VpnTestHooks.reset()
        VpnTestHooks.reportNextCoreHint(HysteriaFailureCode.TARGET_NETWORK_TIMEOUT)
        VpnTestHooks.forceNextLivenessProbe(alive = false)
        VpnTestHooks.succeedNextSwitchVerification()
        container.vpnController.start(profile.id)
        val connected = withTimeout(120_000) { container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
        assertTrue("VPN failed: $connected", connected is VpnConnectionState.Connected)
        val created = VpnRuntimeMetrics.libboxCreationCount()
        assertNotNull("the pick was not left: ${describe()}", withTimeoutOrNull(90_000) { while (selected() != full) delay(200); true })
        val leftAt = System.currentTimeMillis()

        // 1. a real cache node: two requests over one connection, then the closed flow is told with its times
        val node = "https://rr1---sn-5hne6nsy.googlevideo.com"
        val codes = shell("/data/local/tmp/kvnget $node/generate_204 $node/generate_204").lines()
        assertEquals("the node did not answer: $codes", listOf("204", "204"), codes)
        val line = withTimeoutOrNull(30_000) {
            var found: String? = null
            while (found == null) {
                delay(1_000)
                found = RuntimeLog.runLines(200_000).lastOrNull { "закрыт tcp rr1" in it && "запросов 2" in it }
            }
            found
        }
        assertNotNull("no closed flow with its requests: ${RuntimeLog.runLines(60_000).filter { "googlevideo" in it }.takeLast(5)}", line)
        assertTrue("nothing hangs: $line", "без ответа" !in line!!)

        // 2. the service calls the current line full; the open download must live through the move
        LineWeights.source = { tag -> if (tag == free) 100 else 0 }
        while (System.currentTimeMillis() - leftAt < 9 * 60_000L) delay(1_000)
        assertEquals("left before the rest of the smart check was over: ${describe()}", full, selected())
        val download = stream("/data/local/tmp/kvnget -rate 60000 -bytes 15000000 https://dl.google.com/go/go1.22.0.linux-amd64.tar.gz")
        val moved = withTimeoutOrNull(4 * 60_000L) { while (selected() != free) delay(500); System.currentTimeMillis() - leftAt }
        assertNotNull("the full line was not left: ${describe()}", moved)
        // the selection is seen before the new server passed its check and the move was committed
        assertNotNull("the move was not committed: ${describe()}", withTimeoutOrNull(60_000) { while (logs().none { "открытые не обрываются" in it }) delay(200); true })
        assertEquals("the pick stays the person's", pick, container.failbackStore.get(profile.id)?.pickId)
        val fresh = shell("/data/local/tmp/kvnget https://www.gstatic.com/generate_204")
        assertEquals("a new connection goes through the third line", "204", fresh)
        val end = FileInputStream(download.fileDescriptor).bufferedReader().readText()
        android.util.Log.i("FullLine", "moved after ${moved!! / 1000} s, download $end")
        assertTrue("the open download was cut: $end", end.startsWith("end:206:15000000"))
        assertEquals("no core restart", created, VpnRuntimeMetrics.libboxCreationCount())
    }

    private fun selected(): String? = container.vpnController.selectorGroups.value.firstOrNull { it.tag == ConfigAnalyzer.MANAGED_SELECTOR_TAG }?.selected

    private fun logs(): List<String> = container.vpnController.diagnostics.value.applicationLogs.map { it.message }

    private fun describe(): String = "groups=${container.vpnController.selectorGroups.value.map { it.tag to it.selected }} log=${logs().takeLast(14)}"

    private fun stream(command: String): ParcelFileDescriptor = instrumentation.uiAutomation.executeShellCommand(command)

    private fun shell(command: String): String = stream(command).use { FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
}
