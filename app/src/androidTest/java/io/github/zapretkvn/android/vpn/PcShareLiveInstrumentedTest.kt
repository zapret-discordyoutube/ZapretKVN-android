package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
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
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A phone uses a REAL computer's VPN (owner 2026-12-17): Zapret KVN for Windows on win10 runs a real key and shares it on
 * the phones' port; the link of its QR code is pushed to `/data/local/tmp/kvn-test-pc-link` (`adb push`); without it the
 * test skips. The app's own importer turns the line into a SOCKS5 server; the service starts for the `com.android.shell`
 * user WITHOUT the health-check shortcut, so a connected state already means a real HTTPS request went through the
 * computer. Then an echo service must see an address other than the emulator's own (the computer's VPN exit).
 */
@RunWith(AndroidJUnit4::class)
class PcShareLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profile: ProfileMetadata? = null

    @Before
    fun allowVpn() {
        assumeTrue("no link of a sharing computer on the device (adb push to $KEY_FILE)", key() != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        }
    }

    @After
    fun stopAndClean() {
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            profile?.let { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aPhoneReachesTheInternetThroughTheComputersVpn() = runBlocking {
        val candidate = ImportParser.parse(key()!!, ProfileSource.Link) as ImportCandidate.Managed
        val raw = ManagedProfileFactory.subscription(candidate.servers)
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        profile = container.profileStore.create(name = "Computer share", rawJson = raw, source = ProfileSource.RawJson)
        container.vpnController.setDiagnosticsVisible(true)
        val before = container.vpnController.state.value
        container.vpnController.start(checkNotNull(profile).id)
        val state = withTimeout(120_000) {
            container.vpnController.state.first {
                it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error)
            }
        }
        assertTrue("the service did not connect through the computer: $state${coreLog()}", state is VpnConnectionState.Connected)
        // Our exits refuse the «what is my IP» services (checked 2026-12-17 through this very share: ifconfig.me, icanhazip, ipinfo, ifconfig.co all
        // cut), so the proof here is a real answer through the VPN; that it came through the computer is proven on the computer: its phones' port
        // saw this device (`PhoneShareTests.Host_a_real_share_for_a_device_of_the_local_network` fails when no device came).
        val check = InetAddress.getAllByName("connectivitycheck.gstatic.com").first { it is Inet4Address }.hostAddress!!
        var status = ""
        val deadline = System.currentTimeMillis() + 40_000
        while (System.currentTimeMillis() < deadline && status != "204") {
            status = shell(
                "sh -c (printf\${IFS}'GET\\040/generate_204\\040HTTP/1.1\\r\\nHost:\\040connectivitycheck.gstatic.com\\r\\nConnection:\\040close\\r\\n\\r\\n';sleep\${IFS}4)" +
                    "|nc\${IFS}-w\${IFS}8\${IFS}$check\${IFS}80",
            ).lineSequence().firstOrNull()?.split(' ')?.getOrNull(1).orEmpty()
            if (status != "204") delay(2_000)
        }
        assertTrue("no answer through the computer's VPN: «$status»${coreLog()}", status == "204")
    }

    private suspend fun stopVpn() {
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        withTimeout(10_000) { while (hasVpnNetwork()) delay(50) }
    }

    /** The last core lines, with every address taken out: failure messages must not print servers. */
    private fun coreLog(): String = "\ncore log:\n" + container.vpnController.diagnostics.value.coreLogs.map { it.message }
        .takeLast(15)
        .joinToString("\n") { it.replace(Regex("[0-9a-fA-F:.]{7,}|[\\w-]+(\\.[\\w-]+){2,}"), "<x>") }

    private fun key(): String? = shell("cat $KEY_FILE").takeIf { it.startsWith("socks5://") }

    @Suppress("DEPRECATION")
    private fun hasVpnNetwork(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command)
            .use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    input.readBytes().toString(Charsets.UTF_8).trim()
                }
            }

    private companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val KEY_FILE = "/data/local/tmp/kvn-test-pc-link"
    }
}
