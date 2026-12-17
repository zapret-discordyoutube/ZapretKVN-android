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
import java.io.FileInputStream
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
 * Owner 2026-12-17: «если я вышел из локальной сети пусть впн приложение само это видит и переподключается … к нормальной
 * подписке». REAL data: an ordinary profile from the real test subscription (`/data/local/tmp/kvn-test-sub-body`) and the
 * link of a REAL computer sharing its VPN (`/data/local/tmp/kvn-test-pc-link`, win10 running
 * `PhoneShareTests.Host_a_real_share_for_a_device_of_the_local_network`). The ordinary profile connects first (the app
 * remembers it), then the computer's; Wi-Fi is turned off, the phone is on mobile data, the computer is out of reach: the
 * app must move to the ordinary profile by itself and connect. (The way back needs the computer inside the phone's own
 * network, which this emulator's NAT is not: the return is proven by `HomeLanPolicyTest`.)
 */
@RunWith(AndroidJUnit4::class)
class PcLeaveHomeInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val created = mutableListOf<ProfileMetadata>()

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allowVpn() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        assumeTrue("no link of a sharing computer", shell("cat /data/local/tmp/kvn-test-pc-link").startsWith("socks5://"))
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun restore() {
        shell("svc wifi enable")
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            created.forEach { container.profileStore.delete(it.id) }
            container.uiSettingsStore.setHomeLanProfile(null)
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    private suspend fun connect(profile: ProfileMetadata) {
        container.uiSettingsStore.setActiveProfile(profile.id)
        val before = container.vpnController.state.value
        container.vpnController.start(profile.id)
        val state = withTimeout(120_000) {
            container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) }
        }
        assertTrue("${profile.name} did not connect: $state", state is VpnConnectionState.Connected)
    }

    @Test
    fun leavingTheHomeNetworkMovesFromTheComputerToTheOrdinarySubscription() = runBlocking {
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        container.uiSettingsStore.setHomeLanProfile(null)
        val body = shell("cat /data/local/tmp/kvn-test-sub-body")
        val ordinary = container.profileStore.create(
            name = "Обычная подписка",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(body, ProfileSource.Subscription) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)
        val pc = container.profileStore.create(
            name = "Компьютер",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(shell("cat /data/local/tmp/kvn-test-pc-link"), ProfileSource.Link) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)

        connect(ordinary)
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        connect(pc)

        shell("svc wifi disable")
        val moved = withTimeout(150_000) {
            container.vpnController.state.first { it is VpnConnectionState.Connected && it.profileId == ordinary.id }
        }
        assertEquals(ordinary.id, (moved as VpnConnectionState.Connected).profileId)
        assertEquals(ordinary.id, container.uiSettingsStore.settings.first().activeProfileId)
        assertTrue("the computer is remembered for the way back", container.uiSettingsStore.homeLanState().first.orEmpty().startsWith(pc.id + "|"))
    }
}
