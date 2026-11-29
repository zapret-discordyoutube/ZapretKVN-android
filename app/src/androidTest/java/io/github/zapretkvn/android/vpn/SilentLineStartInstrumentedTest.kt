package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fast failover at the START (owner 2026-11-29): a line that accepts TCP but never answers must not cost the 16-18 s start
 * check. A MEASUREMENT on the REAL service, opt-in `-e kvnSilentLine 1`, with two real naive keys the owner's rows use, pushed
 * to the device and never printed: `/data/local/tmp/kvn-silent-key` (a row that is silent now, the Timentry silence) and
 * `/data/local/tmp/kvn-good-key` (a row that answers). The profile is [silent, good] with the silent line first; it starts
 * twice. The old start measured on 0.6.77-like code with a silent first line: 16-20 s to Connected (field trace and the A arm
 * of 2026-11-29: 20.0 s); the new one must take about one 5 s round plus the fallback line's own start. Rows
 * (`silent-line-start.jsonl`): time to Connected and the start stages (keys only, no addresses). With a silent line that
 * answers after all the test says so and is skipped, never faked.
 */
@RunWith(AndroidJUnit4::class)
class SilentLineStartInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val created = mutableListOf<String>()
    private var previousDnsMode: DnsMode? = null

    @Before
    fun allowVpn() {
        assumeTrue("opt-in: pass -e kvnSilentLine 1", InstrumentationRegistry.getArguments().getString("kvnSilentLine") == "1")
        assumeTrue("no real keys on the device (adb push to $SILENT and $GOOD)", key(SILENT) != null && key(GOOD) != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        }
    }

    @After
    fun stopAndClean() {
        runBlocking {
            previousDnsMode?.let { container.uiSettingsStore.setDnsMode(it) }
            container.vpnController.setDiagnosticsVisible(false)
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            created.forEach { container.profileStore.delete(it) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun aSilentFirstLineCostsOneRoundNotTheWholeStartCheck() = runBlocking {
        assumeTrue("opt-in: pass -e kvnSilentLine 1", InstrumentationRegistry.getArguments().getString("kvnSilentLine") == "1")
        val silent = (ImportParser.parse(key(SILENT)!!, ProfileSource.Link) as ImportCandidate.Managed).servers.single()
        val good = (ImportParser.parse(key(GOOD)!!, ProfileSource.Link) as ImportCandidate.Managed).servers.single()
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        previousDnsMode = container.uiSettingsStore.settings.first().dnsMode
        container.uiSettingsStore.setDnsMode(DnsMode.Secure)
        container.uiSettingsStore.setWarpEntryHop(false)

        // The silent line must be silent on its own: started alone it must not connect.
        val alone = start(newProfile(listOf(silent)))
        if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
        android.util.Log.i("SilentLineStart", "silent line alone: ${alone?.toString()}")
        assumeTrue("the silent row answered after all: ${alone?.toString()}", alone?.optBoolean("connected") != true)
        delay(PAUSE_MILLIS)

        val out = File(context.getExternalFilesDir(null), "silent-line-start.jsonl")
        out.writeText("")
        for (arm in listOf("run1_silent_first", "run2_silent_first")) {
            val profile = newProfile(listOf(silent, good))
            val row = start(profile) ?: JSONObject().put("connected", false)
            out.appendText(row.put("arm", arm).toString() + "\n")
            android.util.Log.i("SilentLineStart", row.toString())
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            delay(PAUSE_MILLIS)
        }
        assertTrue("both arms left a row", out.readLines().size == 2)
    }

    private suspend fun newProfile(servers: List<io.github.zapretkvn.android.profiles.ManagedServer>): String {
        val profile = container.profileStore.create(
            name = "silent line",
            rawJson = ManagedProfileFactory.subscription(servers),
            source = ProfileSource.RawJson,
        )
        created += profile.id
        return profile.id
    }

    private suspend fun start(profileId: String): JSONObject? {
        val before = container.vpnController.state.value
        container.vpnController.start(profileId)
        val state = withTimeout(120_000) {
            container.vpnController.state.first {
                it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error)
            }
        }
        delay(1_500)
        val attempt = container.vpnController.diagnostics.value.recentConnectionAttempts.lastOrNull() ?: return null
        val row = JSONObject()
            .put("connected", state is VpnConnectionState.Connected)
            .put("total_ms", attempt.totalDurationMillis ?: -1)
        val stages = JSONArray()
        for (stage in attempt.stages) {
            stages.put(JSONObject().put("key", stage.key).put("ms", stage.durationMillis ?: -1).put("status", stage.status.code))
        }
        return row.put("stages", stages)
    }

    private suspend fun stopVpn() {
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        withTimeout(10_000) { while (hasVpnNetwork()) delay(50) }
    }

    private fun key(path: String): String? = shell("cat $path").takeIf { it.startsWith("naive+https://") }

    private fun hasVpnNetwork(): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return manager.allNetworks.any {
            manager.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).bufferedReader().readText().trim()
        }

    private companion object {
        const val SILENT = "/data/local/tmp/kvn-silent-key"
        const val GOOD = "/data/local/tmp/kvn-good-key"
        const val SHELL_PACKAGE = "com.android.shell"
        const val PAUSE_MILLIS = 10_000L
    }
}
