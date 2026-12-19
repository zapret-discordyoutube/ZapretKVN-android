package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.ui.servers.latencyDisplay
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.github.zapretkvn.android.profiles.ManagedServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Report 2026-12-02 («after a mass check the answer is ~100 ms, a few minutes later it is gone»). A MEASUREMENT on the REAL
 * service (the vpnbot test person, never printed), opt-in `-e kvnMassCheck 1`: connects a profile of the first real servers,
 * runs the real mass check (one server at a time, the real core), presses it AGAIN at once (it must find nothing to do and
 * touch nothing), then records a failure after an answer the way a rolled-back pick does and reads the row the way the server
 * list shows it. The capture (`mass-check-real.json`: outcome per server by INDEX, times, the list rows; no names, no
 * addresses) is what the replay test in the JVM suite reads (`testdata/latency/`).
 */
@RunWith(AndroidJUnit4::class)
class MassCheckRealInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val created = mutableListOf<String>()
    private var previousDnsMode: DnsMode? = null

    private val enabled: Boolean by lazy { InstrumentationRegistry.getArguments().getString("kvnMassCheck") == "1" }

    @Before
    fun allowVpn() {
        assumeTrue("opt-in: pass -e kvnMassCheck 1", enabled)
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
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            created.forEach { container.profileStore.delete(it) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun massCheckKeepsEveryValueAndARepeatTouchesNothing() = runBlocking {
        assumeTrue("opt-in: pass -e kvnMassCheck 1", enabled)
        val servers = (ImportParser.parse(
            fetch(JSONObject(subscription()!!).getString("vless_subscription_url")), ProfileSource.Url,
        ) as ImportCandidate.Managed).servers.take(SERVERS)
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        previousDnsMode = container.uiSettingsStore.settings.first().dnsMode
        container.uiSettingsStore.setDnsMode(DnsMode.Secure)
        container.uiSettingsStore.setWarpEntryHop(false)
        val tags = ManagedProfileFactory.taggedServers(servers).map { it.tag }
        val profile = container.profileStore.create(
            name = "mass check",
            rawJson = ManagedProfileFactory.subscription(servers),
            source = ProfileSource.RawJson,
        )
        created += profile.id
        val controller = container.vpnController
        controller.start(profile.id)
        val state = withTimeout(150_000) {
            controller.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error }
        }
        assumeTrue("the profile did not connect on any real server: $state", state is VpnConnectionState.Connected)
        val groupTag = ConfigAnalyzer.MANAGED_SELECTOR_TAG
        withTimeout(30_000) {
            controller.selectorGroups.first { groups -> groups.any { it.tag == groupTag && it.items.size == tags.size } }
        }

        // 1. the real mass check: up to 4 servers at once, random order, staggered starts (0.6.120)
        val startedAt = System.currentTimeMillis()
        controller.measureGroup(groupTag)
        withTimeout(MASS_CHECK_TIMEOUT_MILLIS) {
            controller.selectorGroups.first { groups ->
                groups.firstOrNull { it.tag == groupTag }?.let { group ->
                    group.probeProgress?.running == false && group.items.none { it.relay is LatencyProbeState.Running }
                } == true
            }
        }
        val finishedAt = System.currentTimeMillis()
        val afterFirst = controller.selectorGroups.value.first { it.tag == groupTag }.items.map { it.relay }
        container.serverLatencyStore.awaitPersisted()

        // 2. the same press again at once: nothing is measured twice, no round starts, no value changes
        controller.consumeMessage()
        controller.measureGroup(groupTag)
        val repeatMessage = withTimeout(30_000) { controller.message.first { it != null } }
        delay(1_000)
        val afterRepeat = controller.selectorGroups.value.first { it.tag == groupTag }
        val repeatStartedRound = afterRepeat.probeProgress?.running == true
        val repeatChanged = afterRepeat.items.map { it.relay } != afterFirst

        // 3. a failure after an answer (what a rolled-back pick or a failed start records), read like the server list does
        val answeredIndex = afterFirst.indexOfFirst { it is LatencyProbeState.Success }
        assumeTrue("no real server answered the mass check", answeredIndex >= 0)
        val answered = afterFirst[answeredIndex] as LatencyProbeState.Success
        val failedAt = System.currentTimeMillis()
        container.serverLatencyStore.record(
            profile.id,
            emptyMap(),
            mapOf(tags[answeredIndex] to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, failedAt)),
        )
        container.serverLatencyStore.awaitPersisted()
        val saved = container.serverLatencyStore.forProfile(profile.id).getValue(tags[answeredIndex]).displayState()!!
        val row = latencyDisplay(saved, failedAt + 1_000L)

        val capture = JSONObject()
            .put("servers", tags.size)
            .put("mass_check_ms", finishedAt - startedAt)
            .put("rows", JSONArray().also { rows ->
                afterFirst.forEachIndexed { index, relay -> rows.put(describe(index, relay)) }
            })
            .put("repeat_message", repeatMessage)
            .put("repeat_started_round", repeatStartedRound)
            .put("repeat_changed_a_value", repeatChanged)
            .put("failed_after_answer", JSONObject()
                .put("index", answeredIndex).put("answered_ms", answered.sample.millis)
                .put("answered_at", answered.sample.measuredAtEpochMillis).put("failed_at", failedAt)
                .put("row_value", row.value).put("row_word", row.word).put("row_failed", row.failed)
                .put("row_answered_before", row.answeredBefore).put("row_rank_is_null", row.rankMillis == null))
        File(context.getExternalFilesDir(null), "mass-check-real.json").writeText(capture.toString(2))

        assertTrue("the repeat said there is nothing to do: $repeatMessage", repeatMessage?.contains("Проверять нечего") == true)
        assertTrue("the repeat started no round", !repeatStartedRound)
        assertTrue("the repeat changed no value", !repeatChanged)
        assertEquals("the failed row keeps the number of the answer", "${answered.sample.millis} мс", row.value)
        assertTrue("the row says when it answered: ${row.word}", row.word.contains("ответил"))
    }

    /**
     * A line that goes silent: three real servers answer, twenty DEAD ones (real servers of the same subscription pointed at
     * the closed port 9 of the device itself: the real core refuses, no invented outcome) do not. Since 0.6.120 the round runs
     * in a random order with up to 4 in flight, so where the silence falls is not fixed; the dead ones share one host and so
     * run one at a time. When 8 answers in a row are silent the round stops, says so, never starts another server, and a repeat
     * press goes straight to the servers it never reached; when the random order never gives 8 in a row the round simply ends.
     * Either way every server is answered, silent or untouched, and nothing is lost. One row in `mass-check-silent.json`.
     */
    @Test
    fun aSilentStreakStopsTheRoundAndARepeatContinuesWithTheUntested() = runBlocking {
        assumeTrue("opt-in: pass -e kvnMassCheck 1", enabled)
        val real = (ImportParser.parse(
            fetch(JSONObject(subscription()!!).getString("vless_subscription_url")), ProfileSource.Url,
        ) as ImportCandidate.Managed).servers.take(3)
        val servers = real + (1..DEAD).map { deadCopy(real.first(), it) }
        container.appSelectionStore.replaceAllowlist(setOf(SHELL_PACKAGE))
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        previousDnsMode = container.uiSettingsStore.settings.first().dnsMode
        container.uiSettingsStore.setDnsMode(DnsMode.Secure)
        container.uiSettingsStore.setWarpEntryHop(false)
        val tags = ManagedProfileFactory.taggedServers(servers).map { it.tag }
        val profile = container.profileStore.create(
            name = "silent streak", rawJson = ManagedProfileFactory.subscription(servers), source = ProfileSource.RawJson,
        )
        created += profile.id
        val controller = container.vpnController
        controller.start(profile.id)
        val state = withTimeout(150_000) {
            controller.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error }
        }
        assumeTrue("the profile did not connect: $state", state is VpnConnectionState.Connected)
        val groupTag = ConfigAnalyzer.MANAGED_SELECTOR_TAG
        withTimeout(30_000) {
            controller.selectorGroups.first { groups -> groups.any { it.tag == groupTag && it.items.size == tags.size } }
        }
        controller.consumeMessage()
        controller.measureGroup(groupTag)
        val roundStarted = System.currentTimeMillis()
        val stopMessage = withTimeout(MASS_CHECK_TIMEOUT_MILLIS) { controller.message.first { it != null } }
        withTimeout(60_000) {
            controller.selectorGroups.first { groups ->
                groups.firstOrNull { it.tag == groupTag }?.let { group ->
                    group.probeProgress?.running == false && group.items.none { it.relay is LatencyProbeState.Running }
                } == true
            }
        }
        val afterStop = controller.selectorGroups.value.first { it.tag == groupTag }.items.map { it.relay }
        val answered = afterStop.count { it is LatencyProbeState.Success }
        val silent = afterStop.count { it is LatencyProbeState.Failed }
        val untouched = afterStop.count { it == LatencyProbeState.NotTested }

        val roundMillis = System.currentTimeMillis() - roundStarted
        val stopped = stopMessage?.startsWith("Проверка остановлена") == true

        // the repeat goes straight to the servers the stopped round never reached
        var resumedTotal = -1
        if (stopped && untouched > 0) {
            controller.consumeMessage()
            controller.measureGroup(groupTag)
            resumedTotal = withTimeout(60_000) {
                controller.selectorGroups.first { groups -> groups.firstOrNull { it.tag == groupTag }?.probeProgress?.running == true }
            }.first { it.tag == groupTag }.probeProgress!!.relayTotal
            controller.stopMeasuring(groupTag)
        }

        File(context.getExternalFilesDir(null), "mass-check-silent.json").writeText(
            JSONObject().put("servers", tags.size).put("stop_message", stopMessage).put("stopped", stopped)
                .put("answered", answered).put("silent", silent).put("untouched", untouched)
                .put("round_ms", roundMillis).put("resumed_total", resumedTotal).toString(2),
        )
        assertEquals("every server is answered, silent or untouched", tags.size, answered + silent + untouched)
        if (stopped) {
            assertTrue("a stop needs 8 silent in a row: $silent", silent >= 8)
            assertTrue("a stop leaves servers untouched", untouched > 0)
            assertEquals("the repeat continues with the untested only", untouched, resumedTotal)
        } else {
            assertEquals("a round that never stopped reached every server: $stopMessage", 0, untouched)
            assertEquals("every real server answered", 3, answered)
        }
    }

    private fun deadCopy(server: ManagedServer, number: Int): ManagedServer {
        val outbound = server.outbound.toMutableMap()
        outbound["server"] = JsonPrimitive("127.0.0.1")
        outbound["server_port"] = JsonPrimitive(9)
        (outbound["uri"] as? JsonPrimitive)?.contentOrNull?.let { uri ->
            outbound["uri"] = JsonPrimitive(uri.replace(Regex("@(\\[[^\\]]+\\]|[^:/?#@]+):\\d+"), "@127.0.0.1:9"))
        }
        return server.copy(
            displayName = "dead $number", identityKey = "dead-$number", refreshIdentityKey = "dead-$number",
            outbound = JsonObject(outbound),
        )
    }

    private fun describe(index: Int, relay: LatencyProbeState): JSONObject = JSONObject().put("index", index).also { o ->
        when (relay) {
            is LatencyProbeState.Success -> o.put("state", "success").put("ms", relay.sample.millis)
                .put("at", relay.sample.measuredAtEpochMillis)
            is LatencyProbeState.Failed -> o.put("state", "failed").put("reason", relay.reason.name)
                .put("at", relay.failedAtEpochMillis ?: JSONObject.NULL)
            else -> o.put("state", relay::class.simpleName)
        }
    }

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "ZapretKVN")
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        return connection.inputStream.bufferedReader().use { it.readText() }
    }

    private fun subscription(): String? = shell("cat $SUBSCRIPTION").takeIf { it.startsWith("{") }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).bufferedReader().readText().trim()
        }

    private companion object {
        const val SUBSCRIPTION = "/data/local/tmp/kvn-test-subscription"
        const val SHELL_PACKAGE = "com.android.shell"
        const val SERVERS = 8
        const val DEAD = 20
        const val MASS_CHECK_TIMEOUT_MILLIS = 9 * 60_000L
    }
}
