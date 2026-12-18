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
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.vpn.runtime.ZeroDownLast
import io.github.zapretkvn.clientreports.ReportChecks
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.InetAddress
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
 * `zero_down` on Android with REAL data (owner 2026-12-17): the real test subscription (`/data/local/tmp/kvn-test-sub-body`),
 * the real core; three TCP flows through the tunnel to blackhole.webpagetest.org:443 (a public host that drops every SYN,
 * so the exit's connect goes unanswered like at tidiligent; Android keeps TEST-NET out of the tunnel) next to a real download
 * through the same line. The tracker runs on the flows snapshot the
 * app already samples while the screen is on; it must name 192.0.2.0/24 and only it.
 */
@RunWith(AndroidJUnit4::class)
class ZeroDownLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profile: ProfileMetadata? = null
    private val live = ReportChecks.zeroDownLive

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allow() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        shell("input keyevent KEYCODE_WAKEUP")
        ReportChecks.zeroDownLive = true
        ZeroDownLast.facts = emptyList()
    }

    @After
    fun restore() {
        ReportChecks.zeroDownLive = live
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            profile?.let { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aNetworkTheExitCannotReachIsFoundNextToAWorkingDownload() = runBlocking {
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val body = shell("cat /data/local/tmp/kvn-test-sub-body")
        profile = container.profileStore.create(
            name = "zero_down",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(body, ProfileSource.Subscription) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        )
        container.uiSettingsStore.setActiveProfile(checkNotNull(profile).id)
        val before = container.vpnController.state.value
        container.vpnController.start(checkNotNull(profile).id)
        val state = withTimeout(120_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
        assertTrue("not connected: $state", state is VpnConnectionState.Connected)

        val speed = InetAddress.getAllByName("ams.download.datapacket.com").first { it is Inet4Address }.hostAddress!!
        val silent = InetAddress.getAllByName("blackhole.webpagetest.org").first { it is Inet4Address }.hostAddress!!
        val expectedNet = io.github.zapretkvn.clientreports.ZeroDownTracker.netOf(silent)
        // three flows that send a little and wait, to a network nobody routes
        repeat(3) { shell("sh -c (head\${IFS}-c\${IFS}300\${IFS}/dev/zero;sleep\${IFS}25)|nc\${IFS}-w\${IFS}25\${IFS}$silent\${IFS}443>/dev/null&") }
        // a real download through the same line
        shell("sh -c (printf\${IFS}'GET\\040/100mb.bin\\040HTTP/1.1\\r\\nHost:\\040ams.download.datapacket.com\\r\\nRange:\\040bytes=0-1999999\\r\\nConnection:\\040close\\r\\n\\r\\n';sleep\${IFS}20)|nc\${IFS}-w\${IFS}20\${IFS}$speed\${IFS}80>/dev/null&")

        withTimeout(60_000) { while (ZeroDownLast.facts.isEmpty()) delay(1_000) }
        val fact = ZeroDownLast.facts.single()
        assertEquals(expectedNet, fact.net)
        assertEquals(443, fact.port)
        assertTrue("flows ${fact.flows}", fact.flows >= 3)
        assertTrue("silent ${fact.silentSeconds}", fact.silentSeconds in 10..60)
        assertTrue("seen ${fact.seenFlows} flows ${fact.flows}", fact.seenFlows >= fact.flows)
    }
}
