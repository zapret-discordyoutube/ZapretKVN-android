package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.apps.AppScopeMode
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a program of the VPN shows to the world while the app restarts the connection (owner 2026-12-27): the real AmneziaWG server, the real core,
 * another program (nc of the shell user, in the scope of the VPN) that asks for its outer address without a pause. With the setting off the
 * own address is counted (the leak of 0.7.37), with it on there must be none, through ordinary restarts and through a real change of network.
 * Only the kind of an address is said, never the address. Needs `/data/local/tmp/kvn-test-subscription`,
 * the HTTP request of the page `/cdn-cgi/trace` in `/data/local/tmp/kvn-hold-request` and `-e kvnHold 1`.
 */
@RunWith(AndroidJUnit4::class)
class RestartHoldLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profile: ProfileMetadata? = null

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    /** The request with the way back held open (a closed one loses the answer in the VPN); ends at the address, an unanswered request after 4 s. */
    private fun outer(): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("sh -c (cat\${IFS}$REQUEST;sleep\${IFS}4)|nc\${IFS}-w\${IFS}4\${IFS}cp.cloudflare.com\${IFS}80").use { fd ->
            FileInputStream(fd.fileDescriptor).bufferedReader().lineSequence().firstOrNull { it.startsWith("ip=") }?.substring(3)?.trim().orEmpty()
        }

    @Before
    fun allow() {
        assumeTrue("run by hand", InstrumentationRegistry.getArguments().getString("kvnHold") == "1")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        shell("input keyevent KEYCODE_WAKEUP")
    }

    @After
    fun restore() {
        shell("svc wifi enable")
        runBlocking {
            container.uiSettingsStore.setHoldTraffic(true)
            container.appSelectionStore.setMode(AppScopeMode.Include)
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            profile?.let { container.profileStore.delete(it.id) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    private suspend fun connected(why: String) {
        val end = withTimeout(120_000) { container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error } }
        assertTrue("$why: ${(end as? VpnConnectionState.Error)?.message}", end is VpnConnectionState.Connected)
    }

    private suspend fun restarted(why: String, act: () -> Unit) {
        act()
        withTimeout(60_000) { container.vpnController.state.first { it !is VpnConnectionState.Connected } }
        connected(why)
    }

    /**
     * A new request every 100 ms, whatever became of the earlier ones. A fixed number of askers that wait for their answers all hang through the
     * whole gap and see nothing of it (run of 2026-12-28: no leak with the setting off either). [told] gets the kind of the answer
     * and whether the VPN was down at the moment of the question.
     */
    private fun CoroutineScope.asking(own: Set<String>, told: (kind: String, inTheGap: Boolean, from: Long) -> Unit): Job = launch(Dispatchers.IO) {
        while (isActive) {
            launch {
                val from = System.currentTimeMillis()
                val gap = container.vpnController.state.value !is VpnConnectionState.Connected
                val answer = outer()
                told(if (answer.isEmpty()) "none" else if (answer in own) "OWN" else "vpn", gap, from)
            }
            delay(100)
        }
    }

    @Test
    fun programsWaitWhileTheConnectionIsRestarted() = runBlocking {
        // a fresh emulator is «booted» before its Wi-Fi has an address
        val own = HashSet<String>()
        for (i in 1..40) { outer().ifEmpty { null }?.let(own::add); if (own.isNotEmpty() && i > 3) break; delay(1_000) }
        assertTrue("no network before the VPN", own.isNotEmpty())
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val conf = JSONObject(shell("cat /data/local/tmp/kvn-test-subscription")).getString("awg_conf")
        val candidate = ImportParser.parse(conf, ProfileSource.Link) as ImportCandidate.WireGuard
        val made = container.profileStore.create(name = "hold", rawJson = candidate.json, source = ProfileSource.RawJson)
        profile = made
        container.uiSettingsStore.setActiveProfile(made.id)
        container.vpnController.start(made.id)
        connected("start")

        val counts = LinkedHashMap<String, Map<String, Int>>()
        val inTheGap = LinkedHashMap<String, Int>()
        for (holds in listOf(false, true)) {
            container.uiSettingsStore.setHoldTraffic(holds)
            delay(1_500)
            for ((name, act) in listOf<Pair<String, () -> Unit>>(
                "restart" to { container.vpnController.restart(made.id, "Проверка перезапуска") },
                "restart 2" to { container.vpnController.restart(made.id, "Проверка перезапуска") },
                "network" to { shell("svc wifi disable") },
                "network back" to { shell("svc wifi enable") },
            ).filter { !it.first.startsWith("network") || Build.VERSION.SDK_INT >= 29 }) {   // the emulator of Android 8 has only a cable

                val seen = ConcurrentLinkedQueue<String>()
                val line = ConcurrentLinkedQueue<String>()
                val zero = System.currentTimeMillis()
                fun at() = System.currentTimeMillis() - zero
                val states = launch { container.vpnController.state.collect { line += "${at()} state ${it::class.simpleName}" } }
                val gap = AtomicInteger()
                val watch = asking(own) { kind, down, from -> seen += kind; if (down) gap.incrementAndGet(); line += "${from - zero}-${at()} $kind${if (down) "*" else ""}" }
                delay(2_000)
                val from = System.currentTimeMillis()
                // since 0.8.4 a change of the network is a new start only when the line does not answer on the new one
                val done = runCatching {
                    if (!name.startsWith("network")) restarted(name, act)
                    else { act(); withTimeoutOrNull(15_000) { container.vpnController.state.first { it !is VpnConnectionState.Connected } }; connected(name) }
                }
                val took = System.currentTimeMillis() - from
                delay(12_000)
                states.cancel()
                watch.cancelAndJoin()
                inTheGap["$name, hold=$holds"] = gap.get()
                counts["$name, hold=$holds"] = seen.groupingBy { it }.eachCount()
                line.toList().chunked(24).forEach { println("hold-line: $name $holds | " + it.joinToString(" | ")) }
                println("hold: $name, hold=$holds, $took ms, ${done.exceptionOrNull()?.javaClass?.simpleName ?: "connected"} -> ${counts.values.last()}, asked in the gap ${gap.get()}")
                if (!name.startsWith("network")) done.getOrThrow()
                if (container.vpnController.state.value !is VpnConnectionState.Connected) connected("after $name")
            }
        }
        val told = "$counts, asked in the gap $inTheGap"
        assertTrue("nobody asked while the VPN was down, the run proves nothing: $told", inTheGap.filterKeys { it.startsWith("restart") }.values.all { it >= 4 })
        if (Build.VERSION.SDK_INT >= 29) assertTrue("the leak is not reproduced without the hold: $told", counts.filterKeys { "hold=false" in it }.values.sumOf { it["OWN"] ?: 0 } > 0)
        assertEquals("a program went past the VPN: $told", 0, counts.filterKeys { "hold=true" in it }.values.sumOf { it["OWN"] ?: 0 })
        assertTrue("the VPN does not carry the program: $told", counts.values.all { (it["vpn"] ?: 0) > 0 })

        // «everything but the chosen»: the list is another one, and Android compares it as strictly
        container.appSelectionStore.replaceAllowlist(setOf("com.android.settings"))   // in this mode: the programs that stay outside
        container.appSelectionStore.setMode(AppScopeMode.Exclude)
        restarted("the other scope") { container.vpnController.restart(made.id, "Проверка перезапуска") }
        delay(3_000)
        val everything = ConcurrentLinkedQueue<String>()
        val gap = AtomicInteger()
        val watch = asking(own) { kind, down, _ -> everything += kind; if (down) gap.incrementAndGet() }
        delay(2_000)
        restarted("restart, everything but the chosen") { container.vpnController.restart(made.id, "Проверка перезапуска") }
        delay(10_000)
        // stopped in the middle of a restart: the hold must not outlive the VPN
        container.vpnController.restart(made.id, "Проверка перезапуска")
        withTimeout(20_000) { container.vpnController.state.first { it !is VpnConnectionState.Connected } }
        watch.cancelAndJoin()
        container.vpnController.stop()
        withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
        delay(2_000)
        val after = outer()
        println("hold: everything but the chosen -> ${everything.groupingBy { it }.eachCount()}, asked in the gap ${gap.get()}, after the stop -> ${if (after in own) "OWN" else if (after.isEmpty()) "none" else "vpn"}")
        assertTrue("nobody asked while the VPN was down (everything but the chosen)", gap.get() >= 4)
        assertEquals("a program went past the VPN (everything but the chosen)", 0, everything.count { it == "OWN" })
        assertTrue("the VPN does not carry the program (everything but the chosen)", everything.count { it == "vpn" } > 10)
        assertTrue("the programs are held after the stop", after in own)
        println("hold: PASSED")
    }

    private companion object {
        const val REQUEST = "/data/local/tmp/kvn-hold-request"
    }
}
