package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.diagnostics.VpnRuntimeMetrics
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The way back to the person's own server (owner 2026-12-11) on a device, with two REAL lines of the test person's VLESS
 * subscription pushed to the device and never printed: `/data/local/tmp/kvn-failback-pick` (the person's own line, first in the
 * profile, so it is the selection the session starts on) and `/data/local/tmp/kvn-failback-backup`. Opt-in `-e kvnFailback 1`.
 *
 * Only the LEAVE is injected (the debug hooks report a core failure of the pick and a dead liveness probe, the path
 * [PathSupervisionInstrumentedTest] covers); everything after it is real: the failover commit arms the way back, the pick is
 * checked by the core's own relay test through its outbound on the screen-on sampling step, it answers, and the selector goes
 * back to it without a core restart. The first check waits for the real schedule (3 min ±25 %) and the pick's real 1-minute
 * failure back-off. Row: `failback.jsonl` in the app's external files (times only).
 */
@RunWith(AndroidJUnit4::class)
class FailbackInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profileId: String? = null

    @Before
    fun allowVpn() {
        assumeTrue("opt-in: pass -e kvnFailback 1", InstrumentationRegistry.getArguments().getString("kvnFailback") == "1")
        assumeTrue("no real lines on the device (adb push to $PICK and $BACKUP)", key(PICK) != null && key(BACKUP) != null)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        }
        // The checks run only while the screen is on (I6-03): keep the emulator's screen awake for the whole wait.
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
    }

    @After
    fun stopAndClean() {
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
    fun theOwnLineLeftForAFailureIsReturnedToOnceItAnswers() = runBlocking<Unit> {
        val pick = (ImportParser.parse(key(PICK)!!, ProfileSource.Link) as ImportCandidate.Managed).servers.single()
        val backup = (ImportParser.parse(key(BACKUP)!!, ProfileSource.Link) as ImportCandidate.Managed).servers.single()
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))   // a fresh install routes only chosen apps: the shell is the one
        container.profileStore.initialize()
        container.uiSettingsStore.setWarpEntryHop(false)
        container.uiSettingsStore.setReturnToPick(true)
        container.vpnController.setDiagnosticsVisible(true)
        val profile = container.profileStore.create("failback", ManagedProfileFactory.subscription(listOf(pick, backup)), ProfileSource.RawJson)
        profileId = profile.id
        val pickTag = savedSelected(profile.id)
        assertNotNull("the profile has a selection", pickTag)

        // The leave: a core failure of the pick, confirmed dead by the liveness probe; the backup's verification passes.
        VpnTestHooks.reset()
        VpnTestHooks.reportNextCoreHint(HysteriaFailureCode.TARGET_NETWORK_TIMEOUT)
        VpnTestHooks.forceNextLivenessProbe(alive = false)
        VpnTestHooks.succeedNextSwitchVerification()
        val clock = System.currentTimeMillis()
        container.vpnController.start(profile.id)
        val connected = withTimeout(120_000) {
            container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error }
        }
        assertTrue("VPN failed: $connected", connected is VpnConnectionState.Connected)
        val created = VpnRuntimeMetrics.libboxCreationCount()

        val left = withTimeoutOrNull(60_000) {
            while (runtimeSelected() == null || runtimeSelected() == pickTag) delay(200)
            System.currentTimeMillis() - clock
        }
        assertNotNull("the pick was not left: ${describe()}", left)
        awaitLog("оставлен из-за сбоя", 10_000)
        val kept = container.failbackStore.get(profile.id)
        assertEquals(describe(), pickTag, kept?.pickId)
        assertNotNull("the wait is kept on disk: ${describe()}", kept?.since)

        // Something long goes on through the other line, as a call does: it must live through the way back (until 0.7.51 it was cut).
        val open = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("/data/local/tmp/kvnget -rate 60000 -bytes 24000000 https://dl.google.com/go/go1.22.0.linux-amd64.tar.gz")

        // The way back: real checks of the real pick on the screen-on sampling step.
        val back = withTimeoutOrNull(12 * 60_000L) {
            while (runtimeSelected() != pickTag) delay(1_000)
            System.currentTimeMillis() - clock
        }
        assertNotNull("the app did not return to the pick: ${describe()}", back)
        awaitLog("снова отвечает: новые соединения пойдут через него", 10_000)
        withTimeout(10_000) { while (savedSelected(profile.id) != pickTag) delay(100) }
        assertNull("the wait is over on disk: ${describe()}", container.failbackStore.get(profile.id)?.since)
        assertTrue(container.vpnController.state.value is VpnConnectionState.Connected)
        assertEquals("no core restart for the return", created, VpnRuntimeMetrics.libboxCreationCount())
        val end = FileInputStream(open.fileDescriptor).bufferedReader().readText()
        assertTrue("the way back cut an open connection: $end", end.startsWith("end:206:24000000"))
        assertEquals("a new connection goes through the pick", "204", shell("/data/local/tmp/kvnget https://www.gstatic.com/generate_204"))

        val row = JSONObject().put("left_ms", left).put("back_ms", back)
            .put("checks", logs().count { "пока не отвечает" in it })
        File(context.getExternalFilesDir(null), "failback.jsonl").appendText(row.toString() + "\n")
        android.util.Log.i("Failback", row.toString())
    }

    private fun logs(): List<String> = container.vpnController.diagnostics.value.applicationLogs.map { it.message }

    private suspend fun awaitLog(fragment: String, millis: Long) {
        val found = withTimeoutOrNull(millis) {
            while (logs().none { fragment in it }) delay(100)
            true
        }
        assertEquals("No timeline line with '$fragment': ${describe()}", true, found)
    }

    private fun runtimeSelected(): String? =
        container.vpnController.selectorGroups.value.firstOrNull { it.tag == ConfigAnalyzer.MANAGED_SELECTOR_TAG }?.selected

    private suspend fun savedSelected(id: String): String? =
        ConfigAnalyzer.selectorGroups(container.profileStore.read(id).json)
            .firstOrNull { it.tag == ConfigAnalyzer.MANAGED_SELECTOR_TAG }?.default

    // Tags and timeline lines only: the timeline names servers by their display names, never addresses or keys.
    private fun describe(): String =
        "groups=${container.vpnController.selectorGroups.value.map { it.tag to it.selected }} log=${logs().takeLast(14)}"

    private fun key(path: String): String? = shell("cat $path").takeIf { it.startsWith("vless://") }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).bufferedReader().readText().trim()
        }

    private companion object {
        const val PICK = "/data/local/tmp/kvn-failback-pick"
        const val BACKUP = "/data/local/tmp/kvn-failback-backup"
    }
}
