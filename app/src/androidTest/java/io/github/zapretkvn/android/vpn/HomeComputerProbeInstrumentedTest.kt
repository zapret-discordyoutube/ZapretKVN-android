package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
import io.github.zapretkvn.android.vpn.runtime.HomeComputerProbe
import io.github.zapretkvn.android.vpn.runtime.HomeLanPolicy
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Owner 2026-12-18 «Слишком часто переключается теперь»: the phone went back to a switched-off computer every minute, because
 * the return check was a TCP connect from the app's own socket, which runs inside the phone's VPN, and the TUN stack accepts
 * every connect by itself. The VPN here is REAL (the test subscription, `/data/local/tmp/kvn-test-sub-body`), the computer
 * is REAL (win10 10.10.10.40): silent (no sharing) in the first test, sharing in the second (its QR link in
 * `/data/local/tmp/kvn-test-pc-link`, the test skips without it).
 */
@RunWith(AndroidJUnit4::class)
class HomeComputerProbeInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val created = mutableListOf<ProfileMetadata>()

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun allow() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun restore() {
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            created.forEach { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    /** The VPN of the real subscription is up: from here on the app's own plain sockets go into the tunnel. */
    private suspend fun connectOrdinary() {
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val ordinary = container.profileStore.create(
            name = "Обычная подписка",
            rawJson = ManagedProfileFactory.subscription((ImportParser.parse(shell("cat /data/local/tmp/kvn-test-sub-body"), ProfileSource.Subscription) as ImportCandidate.Managed).servers),
            source = ProfileSource.RawJson,
        ).also(created::add)
        container.uiSettingsStore.setActiveProfile(ordinary.id)
        container.vpnController.start(ordinary.id)
        val state = withTimeout(150_000) { container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
        assertTrue("the real subscription connects: $state", state is VpnConnectionState.Connected)
    }

    private fun wifi(): Network {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.first { n ->
            cm.getNetworkCapabilities(n)?.let { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } == true
        }
    }

    @Test
    fun aSilentComputerIsNotTakenForAnAnsweringOne() = runBlocking {
        connectOrdinary()
        // The old check: a plain connect from the app «succeeds» although nothing listens on the computer.
        val oldCheck = runCatching { Socket().use { it.connect(InetSocketAddress(SILENT_PC, PORT), 1_500); true } }.getOrDefault(false)
        val wifiBind = runCatching { wifi().socketFactory.createSocket().use { it.connect(InetSocketAddress(SILENT_PC, PORT), 1_500); "connected" } }.getOrElse { it.toString() }
        val direct = runCatching { HomeComputerProbe.outsideVpnSocket().use { it.connect(InetSocketAddress(SILENT_PC, PORT), 1_500); true } }.getOrDefault(false)
        android.util.Log.i("HomeProbeTest", "old plain connect=$oldCheck, Wi-Fi bind=$wifiBind, protected connect=$direct")
        assertFalse("the computer does not share right now, its port must be closed outside the VPN", direct)
        assertTrue("the old check was fooled by the phone's own TUN (the owner's 18.12 loop)", oldCheck)
        assertFalse(HomeComputerProbe.carries(HomeComputerProbe.outsideVpnSocket(), SILENT_PC, PORT, "phone-Ab3dEf", "Q2w3E4r5T6y7U8i9P2a3"))
    }

    @Test
    fun aSharingComputerCarriesTheRequest() = runBlocking {
        val link = shell("cat /data/local/tmp/kvn-test-pc-link")
        assumeTrue("no link of a sharing computer (adb push to /data/local/tmp/kvn-test-pc-link)", link.startsWith("socks5://"))
        val pcJson = ManagedProfileFactory.subscription((ImportParser.parse(link, ProfileSource.Link) as ImportCandidate.Managed).servers)
        val home = HomeLanPolicy.homeServerOf("pc", pcJson)!!
        val login = HomeLanPolicy.socksLoginOf(pcJson)!!
        connectOrdinary()
        val failure = HomeComputerProbe.failure(HomeComputerProbe.outsideVpnSocket(), home.address, home.port, login.first, login.second)
        android.util.Log.i("HomeProbeTest", "sharing computer: failure=$failure")
        assertNull("the sharing computer carries generate_204: $failure", failure)
        assertFalse("a wrong login is refused", HomeComputerProbe.carries(HomeComputerProbe.outsideVpnSocket(), home.address, home.port, login.first, login.second + "x"))
    }

    private companion object {
        const val SILENT_PC = "10.10.10.40"
        const val PORT = 1392
    }
}
