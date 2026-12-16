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
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A MEASUREMENT, not a check (2026-12-16, vpnbot reports: the start check «health» gets no answer in ~30 % of starts of
 * every product while later checks through the same server answer in ~0.5 s). Every real VLESS and NaiveProxy server of
 * the vpnbot test person is started [rounds] times with the REAL health check, in rotation (server 1, 2, ... then the
 * next round), so one slow minute of one server does not fill a whole column. Each start writes the stages the
 * Diagnostics screen shows, whether the line connected and the failure code.
 *
 * Opt-in: `-e kvnStartSeries <rounds>`; `-e kvnRetryFailed <n>` starts a failed server again at once, up to n times, which
 * tells a server that stays silent from one connection that stalled. Rows go to `getExternalFilesDir/start-series.jsonl` (transport labels only,
 * never an address or a name); nothing is printed. The test person file is `/data/local/tmp/kvn-test-subscription`.
 */
@RunWith(AndroidJUnit4::class)
class StartSeriesInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profile: ProfileMetadata? = null

    private val rounds: Int by lazy {
        InstrumentationRegistry.getArguments().getString("kvnStartSeries")?.toIntOrNull() ?: 0
    }
    /** After a failed start, start the same server again at once this many times (rows with `retry` > 0). */
    private val retries: Int by lazy {
        InstrumentationRegistry.getArguments().getString("kvnRetryFailed")?.toIntOrNull() ?: 0
    }
    private val kinds: List<String> by lazy {
        (InstrumentationRegistry.getArguments().getString("kvnStartKinds") ?: "vless,naive").split(',').map(String::trim)
    }

    @Before
    fun allowVpn() {
        assumeTrue("opt-in: pass -e kvnStartSeries <rounds>", rounds > 0)
        assumeTrue("no real test subscription on the device (adb push to $SUBSCRIPTION)", subscription() != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        }
    }

    @After
    fun stopAndClean() {
        runBlocking {
            container.vpnController.setDiagnosticsVisible(false)
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
            profile?.let { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun everyRealServerStartedInRounds() = runBlocking {
        val person = JSONObject(subscription()!!)
        val servers = kinds.flatMap { kind ->
            val url = person.optString("${kind}_subscription_url").takeIf(String::isNotBlank) ?: return@flatMap emptyList()
            (ImportParser.parse(fetch(url), ProfileSource.Url) as ImportCandidate.Managed).servers.mapIndexed { index, server ->
                Triple(kind, index, server)
            }
        }
        assertTrue("the test person has servers", servers.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        val out = File(context.getExternalFilesDir(null), "start-series.jsonl")
        out.writeText("")
        var rows = 0
        repeat(rounds) { round ->
            for ((kind, index, server) in servers) {
                var retry = 0
                while (true) {
                    profile = container.profileStore.create(
                        name = "start series",
                        rawJson = ManagedProfileFactory.subscription(listOf(server)),
                        source = ProfileSource.RawJson,
                    )
                    val row = try {
                        start()
                    } catch (error: Throwable) {
                        JSONObject().put("connected", false).put("error", error.javaClass.simpleName)
                    }
                    out.appendText(
                        row.put("kind", kind).put("transport", transportLabel(kind, server.outbound)).put("n", index)
                            .put("round", round).put("retry", retry).put("wall", System.currentTimeMillis()).toString() + "\n",
                    )
                    if (retry == 0) rows++
                    if (container.vpnController.state.value !is VpnConnectionState.Stopped) stopVpn()
                    container.profileStore.delete(checkNotNull(profile).id)
                    profile = null
                    if (row.optBoolean("connected") || retry >= retries) break
                    retry++
                    delay(RETRY_PAUSE_MILLIS)
                }
                delay(PAUSE_MILLIS)
            }
        }
        assertTrue("every start left a row", rows == rounds * servers.size)
    }

    /** One start with the REAL health check: whether it connected, the attempt's stages, its failure code. */
    private suspend fun start(): JSONObject {
        val before = container.vpnController.state.value
        container.vpnController.start(checkNotNull(profile).id)
        val state = withTimeout(120_000) {
            container.vpnController.state.first {
                it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error)
            }
        }
        delay(1_500)   // the attempt closes a moment after the state flips
        val attempt = container.vpnController.diagnostics.value.recentConnectionAttempts.lastOrNull()
        val row = JSONObject().put("connected", state is VpnConnectionState.Connected)
        if (attempt == null) return row
        row.put("total_ms", attempt.totalDurationMillis ?: -1).put("outcome", attempt.outcome.toString())
        attempt.failure?.let { row.put("failure", it.supportCode).put("failure_stage", it.stage ?: "") }
        val stages = JSONArray()
        for (stage in attempt.stages) {
            stages.put(
                JSONObject().put("key", stage.key).put("ms", stage.durationMillis ?: -1)
                    .put("status", stage.status.code).put("detail", (stage.detail ?: "").take(160))
                    .put("at", stage.startedAtEpochMillis - attempt.startedAtEpochMillis),
            )
        }
        return row.put("stages", stages)
    }

    /** Only a transport label, never an address or a name. */
    private fun transportLabel(kind: String, outbound: JsonObject): String {
        if (kind != "vless") return kind
        fun text(element: kotlinx.serialization.json.JsonElement?) = (element as? JsonPrimitive)?.content
        val transport = (outbound["transport"] as? JsonObject)?.get("type")
        val tls = outbound["tls"] as? JsonObject
        val reality = (tls?.get("reality") as? JsonObject)?.get("enabled")
        val security = when {
            text(reality) == "true" -> "reality"
            text(tls?.get("enabled")) == "true" -> "tls"
            else -> "none"
        }
        return "${text(transport) ?: "tcp"}+$security"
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
        const val PAUSE_MILLIS = 5_000L
        const val RETRY_PAUSE_MILLIS = 1_000L
    }
}
