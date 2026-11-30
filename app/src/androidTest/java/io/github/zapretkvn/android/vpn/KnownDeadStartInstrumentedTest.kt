package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ManagedServer
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.vpn.runtime.StartupFallbackPolicy
import io.github.zapretkvn.android.vpn.runtime.failoverHints
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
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
 * Speed-up (c), owner 2026-11-28: a server that failed a probe within the last 10 minutes is not given the full 16-18 s
 * start check, the start goes straight to the next server. A MEASUREMENT on the REAL service (the vpnbot test person,
 * never printed), opt-in `-e kvnKnownDead 1`: it finds one real server that is dead from this device and one that answers
 * (each started alone with the real health check), builds a profile [dead, alive] with the dead one first, and starts it
 * twice: arm A with no probe record (the old order: the dead server is verified first), arm B after the probe was RECORDED
 * as failed (the new order). Rows (`known-dead-start.jsonl`): total time and the start stages (keys only, no addresses).
 * The pair is chosen from the first eight servers; with no dead one among them the test is skipped, never faked.
 */
@RunWith(AndroidJUnit4::class)
class KnownDeadStartInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val created = mutableListOf<String>()
    private var previousDnsMode: DnsMode? = null

    private val enabled: Boolean by lazy {
        InstrumentationRegistry.getArguments().getString("kvnKnownDead") == "1"
    }

    @Before
    fun allowVpn() {
        assumeTrue("opt-in: pass -e kvnKnownDead 1", enabled)
        assumeTrue("no real test subscription on the device (adb push to $SUBSCRIPTION)", subscription() != null)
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
    fun aRecentlyFailedProbeSkipsTheDeadServersFullCheck() = runBlocking {
        assumeTrue("opt-in: pass -e kvnKnownDead 1", enabled)
        val servers = (ImportParser.parse(
            fetch(JSONObject(subscription()!!).getString("vless_subscription_url")), ProfileSource.Url,
        ) as ImportCandidate.Managed).servers.take(8)
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        previousDnsMode = container.uiSettingsStore.settings.first().dnsMode
        container.uiSettingsStore.setDnsMode(DnsMode.Secure)
        container.uiSettingsStore.setWarpEntryHop(false)

        val (dead, alive) = findDeadAndAliveServers(servers)
        assumeTrue("no dead and alive real server pair among the first eight", dead != null && alive != null)

        val out = File(context.getExternalFilesDir(null), "known-dead-start.jsonl")
        out.writeText("")
        val deadTag = ManagedProfileFactory.taggedServers(listOf(dead!!, alive!!)).first().tag
        // a fresh [dead, alive] profile per arm: a start that fell back to the live server SAVES that choice in the profile,
        // so the second arm on the same profile would start on the live server and prove nothing
        for (arm in listOf("A_no_probe_record", "B_probe_recorded_failed")) {
            val pair = newProfile(listOf(dead, alive!!))
            if (arm.startsWith("B")) {
                container.serverLatencyStore.record(
                    pair,
                    emptyMap(),
                    mapOf(deadTag to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, System.currentTimeMillis())),
                )
            }
            val row = start(pair) ?: JSONObject().put("connected", false)
            out.appendText(row.put("arm", arm).toString() + "\n")
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            delay(PAUSE_MILLIS)
        }
        assertTrue("both arms left a row", out.readLines().size == 2)
    }

    /** One real server that is dead from this device and one that answers (each started alone with the real health check). */
    private suspend fun findDeadAndAliveServers(servers: List<ManagedServer>): Pair<ManagedServer?, ManagedServer?> {
        var dead: ManagedServer? = null
        var alive: ManagedServer? = null
        for (server in servers) {
            if (dead != null && alive != null) break
            val id = newProfile(listOf(server))
            val row = start(id)
            val connected = row?.optBoolean("connected") == true
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            if (connected && alive == null) alive = server
            if (!connected && dead == null) dead = server
            delay(PAUSE_MILLIS)
        }
        return dead to alive
    }

    /**
     * Owner 2026-11-30: a start that FELL BACK from a dead server to a spare one remembers the dead one for the failure TTL
     * (the startup fallback used to mark it dead in memory only, so the skip of speed-up (c) never saw a server that had
     * just failed its ~17 s start). The REAL pair of the previous test, no probe record, the real health check: the dead
     * server comes first, the start falls back, and afterwards the saved probe record of the dead server must be a recent
     * failure ([StartupFallbackPolicy.isKnownDead]) while the live one has none. One row in `known-dead-recorded.jsonl`.
     */
    @Test
    fun aStartThatFellBackRemembersTheDeadServer() = runBlocking {
        assumeTrue("opt-in: pass -e kvnKnownDead 1", enabled)
        val servers = (ImportParser.parse(
            fetch(JSONObject(subscription()!!).getString("vless_subscription_url")), ProfileSource.Url,
        ) as ImportCandidate.Managed).servers.take(8)
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        previousDnsMode = container.uiSettingsStore.settings.first().dnsMode
        container.uiSettingsStore.setDnsMode(DnsMode.Secure)
        container.uiSettingsStore.setWarpEntryHop(false)
        val (dead, alive) = findDeadAndAliveServers(servers)
        assumeTrue("no dead and alive real server pair among the first eight", dead != null && alive != null)

        val tagged = ManagedProfileFactory.taggedServers(listOf(dead!!, alive!!))
        val deadTag = tagged.first().tag
        val aliveTag = tagged.last().tag
        val pair = newProfile(listOf(dead, alive))
        val before = container.serverLatencyStore.forProfile(pair)
        val row = start(pair) ?: JSONObject().put("connected", false)
        val hints = container.serverLatencyStore.failoverHints(pair)
        val deadKnown = StartupFallbackPolicy.isKnownDead(hints[deadTag])
        val aliveKnown = StartupFallbackPolicy.isKnownDead(hints[aliveTag])
        val fellBack = (0 until (row.optJSONArray("stages")?.length() ?: 0))
            .any { row.getJSONArray("stages").getJSONObject(it).getString("key") == "server_fallback" }
        val out = File(context.getExternalFilesDir(null), "known-dead-recorded.jsonl")
        out.writeText(
            row.put("fell_back", fellBack).put("dead_recorded_before", before.containsKey(deadTag))
                .put("dead_known_after", deadKnown).put("alive_known_after", aliveKnown)
                .put("entries_after", container.serverLatencyStore.forProfile(pair).size)
                .put("dead_entry_after", container.serverLatencyStore.forProfile(pair)[deadTag]?.toString() ?: "none")
                .toString() + "\n",
        )
        assertTrue("the start fell back to the live server", row.optBoolean("connected") && fellBack)
        assertTrue("the failed server is remembered as dead after the start", deadKnown)
        assertTrue("the live server is not remembered as dead", !aliveKnown)
    }

    private suspend fun newProfile(servers: List<ManagedServer>): String {
        val profile = container.profileStore.create(
            name = "known dead",
            rawJson = ManagedProfileFactory.subscription(servers),
            source = ProfileSource.RawJson,
        )
        created += profile.id
        return profile.id
    }

    /** One start with the REAL health check; the row (stage keys and times only), or null when no attempt was recorded. */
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

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "ZapretKVN")
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        return connection.inputStream.bufferedReader().use { it.readText() }
    }

    private fun subscription(): String? = shell("cat $SUBSCRIPTION").takeIf { it.startsWith("{") }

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
        const val SUBSCRIPTION = "/data/local/tmp/kvn-test-subscription"
        const val SHELL_PACKAGE = "com.android.shell"
        const val PAUSE_MILLIS = 10_000L
    }
}
