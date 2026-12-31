package io.github.zapretkvn.android.vpn

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.apps.HomeApps
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.tailnet.TailnetPhase
import io.github.zapretkvn.android.tailnet.TailnetState
import io.github.zapretkvn.android.ui.ThemeMode
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tailscale inside the running VPN, end to end: the real core, the real servers of the test subscription, a real control server
 * (Headscale) and a real second node with a web page on the host. The host script reads the lines `HOST …` of the log and does what a
 * person does elsewhere: approves the login, ends it, knocks on the phone from the other device. Without
 * `/data/local/tmp/kvn-tailscale-control` (the address of the control server) the test is skipped. Pictures go to `shots/`.
 */
@RunWith(AndroidJUnit4::class)
class TailscaleLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private val vpn get() = container.vpnController
    private val control = File(context.filesDir, "tailscale-control-url")
    private var profileId: String? = null
    private var scenario: ActivityScenario<MainActivity>? = null

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    @Before
    fun prepare() {
        val address = shell("cat /data/local/tmp/kvn-tailscale-control")
        assumeTrue("no control server", address.startsWith("http"))
        assumeTrue("no real subscription body", shell("cat $BODY").length > 100)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        control.writeText(address)
        File(context.filesDir, "tailscale").deleteRecursively()
    }

    @After
    fun restore() {
        scenario?.close()
        runBlocking {
            stop()
            container.uiSettingsStore.resetTailscale(keepOn = false)
            container.uiSettingsStore.setTailscaleHomeNames("", "")
            profileId?.let { container.profileStore.delete(it) }
        }
        control.delete()
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun theHomeOpensThroughTheVpnAndNothingElseSuffers() = runBlocking {
        val body = shell("cat $BODY")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("Tailscale real servers", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setDnsMode(DnsMode.Automatic)
        container.uiSettingsStore.setTailscale(false)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        vpn.requestPage("tailscale")
        shots("1-off")
        container.uiSettingsStore.setTailscale(true)

        // 1. The first login by the link.
        connect(profile.id)
        assertTrue("an ordinary site before the login", ordinary())
        val link = phase(TailnetPhase.NeedsLogin) { it.loginUrl != null }
        shots("2-login")
        host("login ${link.loginUrl}")
        val running = phase(TailnetPhase.Running) { it.devices.any { d -> d.online } }
        shots("3-running")
        val home = running.devices.first()
        val times = listOf("http://${home.address}:$PORT/", "http://${home.name}:$PORT/", "http://${home.name.substringBefore('.')}:$PORT/", "http://nas.home.arpa:$PORT/", "http://$WIFI_NAME:$PORT/")
            .associateWith { opened(it) }
        Log.i(TAG, "opened: $times")
        vpn.requestPage("devices")
        shots("5-devices-page")
        vpn.requestPage("tailscale")
        delay(1_500)
        press("Домашние имена")
        shots("6-names")
        shell("input keyevent KEYCODE_BACK")
        delay(1_000)
        press("Приложения для VPN")
        shots("9-apps")
        shell("input keyevent KEYCODE_BACK")
        delay(1_000)
        shots("10-back-from-apps")
        times.forEach { (page, seconds) -> assertNotNull("not opened: $page", seconds) }
        assertTrue("an ordinary site beside the tailnet", ordinary())

        // 2. Another device of the tailnet does not get to the local ports of the phone.
        val knocks = AtomicInteger()
        ServerSocket(LOCAL_PORT, 5, InetAddress.getByName("127.0.0.1")).use { socket ->
            thread(isDaemon = true) { runCatching { while (true) { socket.accept().close(); knocks.incrementAndGet() } } }
            java.net.Socket("127.0.0.1", LOCAL_PORT).close()
            delay(500)
            assertEquals("the port listens", 1, knocks.get())
            host("knock ${running.selfAddress} $LOCAL_PORT")
            delay(12_000)
            assertEquals("the neighbour got in", 1, knocks.get())
        }

        // 3. A new start needs no login; how long the home takes to open. The very first question by name is not refused while the node learns the names.
        connect(profile.id)
        val asked = SystemClock.elapsedRealtime()
        val atOnce = "kvn-home" in get("http://${home.name}:$PORT/")
        Log.i(TAG, "by name at once after a start: $atOnce in ${SystemClock.elapsedRealtime() - asked} ms, node ${vpn.tailnet.value.phase}")
        phase(TailnetPhase.Running)
        Log.i(TAG, "after a new start: ${opened("http://${home.address}:$PORT/")} s")
        shell("svc wifi disable")
        delay(4_000)
        withTimeout(90_000) { vpn.state.first { it is VpnConnectionState.Connected } }
        Log.i(TAG, "on mobile data: ${opened("http://${home.address}:$PORT/")} s, ordinary=${ordinary()}")
        assertNotNull("not opened after the change of the network", opened("http://${home.address}:$PORT/"))
        shell("svc wifi enable")
        delay(6_000)
        withTimeout(90_000) { vpn.state.first { it is VpnConnectionState.Connected } }
        assertNotNull("not opened back on Wi-Fi", opened("http://${home.address}:$PORT/"))

        // 4. The login ends while the VPN works: one notice, the internet goes on, a new link without a restart.
        host("expire")
        val again = phase(TailnetPhase.NeedsLogin) { it.loginUrl != null }
        delay(1_500)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals("one notice", 1, manager.activeNotifications.count { it.id == 4103 })
        Log.i(TAG, "ended: own address known ${again.selfAddress.isNotEmpty()}")
        shots("7-ended")
        shell("cmd statusbar expand-notifications")
        shots("8-notice")
        shell("cmd statusbar collapse")
        assertTrue("an ordinary site without the login", ordinary())
        host("login ${again.loginUrl}")
        phase(TailnetPhase.Running)
        delay(1_500)
        assertEquals("the notice is gone", 0, manager.activeNotifications.count { it.id == 4103 })
        assertNotNull("not opened after the new login", opened("http://${home.address}:$PORT/"))

        // 5. Damaged files of the login: the VPN starts, the page says what to do.
        stop()
        File(context.filesDir, "tailscale/tailscaled.state").writeText("{ damaged")
        connect(profile.id)
        phase(TailnetPhase.Failed)
        shots("4-failed")
        assertTrue("an ordinary site with a damaged login", ordinary())
        container.uiSettingsStore.resetTailscale(keepOn = true)
        connect(profile.id)
        phase(TailnetPhase.NeedsLogin) { it.loginUrl != null }

        // 6. Switched off: no trace.
        container.uiSettingsStore.setTailscale(false)
        connect(profile.id)
        assertEquals(TailnetPhase.Off, vpn.tailnet.value.phase)
        assertTrue("an ordinary site without Tailscale", ordinary())
    }

    /**
     * An app past the VPN does not see the home and nothing says so (the owner's phone, 2026-12-25). The shell user plays such an app here;
     * Immich and ntfy are the real programs, installed from a file: a known client joins by itself, the other one is asked about.
     */
    @Test
    fun anAppPastTheVpnIsLetInForTheHomeAndKeepsItsInternet() = runBlocking {
        val body = shell("cat $BODY")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        container.appSelectionStore.replaceAllowlist(setOf("com.android.chrome"))
        container.appSelectionStore.setHome(container.appSelectionStore.selection.first().homePackages, on = false)
        container.profileStore.initialize()
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("Tailscale real servers", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setDnsMode(DnsMode.Automatic)
        container.uiSettingsStore.setTailscale(true)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        connect(profile.id)
        val link = phase(TailnetPhase.NeedsLogin) { it.loginUrl != null }.loginUrl
        // As a person does: the core asks for a second link when the first login ends within its first three seconds.
        delay(6_000)
        host("login $link")
        val home = phase(TailnetPhase.Running) { it.devices.any { d -> d.online } }.devices.first()
        val pages = listOf("http://${home.address}:$PORT/", "http://${home.name}:$PORT/", "http://${home.name.substringBefore('.')}:$PORT/", "http://nas.home.arpa:$PORT/")

        // 1. Past the VPN: the home is not there, the internet is.
        val direct = exit()
        Log.i(TAG, "past the VPN: ${pages.map { "kvn-home" in get(it) }}, exit ${direct.first}")
        pages.forEach { assertTrue("opened past the VPN: $it", "kvn-home" !in get(it)) }
        val joined = container.appSelectionStore.selection.first()
        if (installed(IMMICH)) assertTrue("a known client did not join", IMMICH in joined.homePackages)
        // Also the clients known by the fingerprint of their name only (the apps of the server panel).
        val known = context.packageManager.getInstalledApplications(0).map { it.packageName }.filter(HomeApps::isKnown)
        Log.i(TAG, "known clients on the phone ${known.size}, joined ${known.count { it in joined.homePackages }}")
        assertEquals("a known client did not join", emptyList<String>(), known.filterNot { it in joined.homePackages })
        assertTrue("nobody asked for this app", ASKED !in joined.homePackages)
        delay(3_000)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (installed(ASKED)) assertEquals("one notice about the apps", 1, manager.activeNotifications.count { it.id == 4104 })
        shell("cmd statusbar expand-notifications")
        shots("h1-notice")
        shell("cmd statusbar collapse")

        // 2. The question on the page: ticked, let in, the VPN starts again by itself.
        vpn.requestPage("tailscale")
        delay(2_000)
        shots("h2-question")
        if (installed(ASKED)) {
            // One app: the question is about it and there is nothing to tick; several: a list.
            if (row("«ntfy»") == null) { press("ntfy"); delay(500) }
            shots("h3-ticked")
            press("Пустить к домашним устройствам")
            withTimeout(60_000) { container.appSelectionStore.selection.first { ASKED in it.homePackages } }
            withTimeout(60_000) { vpn.state.first { it !is VpnConnectionState.Connected } }
            withTimeout(120_000) { vpn.state.first { it is VpnConnectionState.Connected } }
            phase(TailnetPhase.Running)
            shots("h4-after")
        }
        shell("input swipe 540 1900 540 700 400")
        delay(1_500)
        shots("h4-bottom")
        press("Только домашние устройства")
        delay(1_500)
        shots("h5-list")
        shell("input keyevent KEYCODE_BACK")

        // 3. The shell user the same way: every way to the home opens, the exit to the internet stays the one of the phone.
        container.appSelectionStore.setHome(setOf("com.android.shell"), on = true)
        connect(profile.id)
        phase(TailnetPhase.Running)
        val times = pages.associateWith { opened(it) }
        val kept = exit()
        Log.i(TAG, "for the home only: $times, exit ${kept.first}, the same address ${kept.second == direct.second}")
        times.forEach { (page, seconds) -> assertNotNull("not opened: $page", seconds) }
        assertTrue("an ordinary site", ordinary())
        assertEquals("the exit of an app for the home only", direct.second, kept.second)

        // 4. In the list of the VPN the exit is the one of the server, and the home opens too.
        container.appSelectionStore.replaceAllowlist(setOf("com.android.chrome", "com.android.shell"))
        connect(profile.id)
        phase(TailnetPhase.Running)
        val server = exit()
        Log.i(TAG, "in the VPN: home ${opened(pages[0])}, exit ${server.first}, another address ${server.second != direct.second}")
        assertTrue("the exit of the VPN", server.second != direct.second)

        // 5. Without Tailscale the app is outside again.
        container.appSelectionStore.replaceAllowlist(setOf("com.android.chrome"))
        container.uiSettingsStore.setTailscale(false)
        connect(profile.id)
        assertEquals("outside again", direct.second, exit().second)
        container.appSelectionStore.setHome(setOf("com.android.shell"), on = false)
    }

    /**
     * The owner's phone lost the home for half an hour on 2026-12-29 and nothing brought it back. Whatever happens to the way, the node must come back by
     * itself. The host cuts the way for some seconds without a word to the system (`HOST silence`), as a mobile network does; every place is tried, the
     * ones that did not come back are named at the end.
     */
    @Test
    fun theNodeComesBackByItself() = runBlocking {
        val body = shell("cat $BODY")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        container.profileStore.initialize()
        val servers = (ImportParser.parse(text, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val profile = container.profileStore.create("Tailscale comes back", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setDnsMode(DnsMode.Automatic)
        container.uiSettingsStore.setTailscale(true)
        connect(profile.id)
        host("login ${phase(TailnetPhase.NeedsLogin) { it.loginUrl != null }.loginUrl}")
        val home = phase(TailnetPhase.Running) { it.devices.any { d -> d.online } }.devices.first()
        val page = "http://${home.address}:$PORT/"
        assertNotNull("not opened at the start", opened(page))
        val lost = mutableListOf<String>()
        suspend fun back(place: String) {
            val from = SystemClock.elapsedRealtime()
            var came = false
            while (!came && SystemClock.elapsedRealtime() - from < 300_000) {
                came = opened(page) != null
                if (!came) Log.i(TAG, "$place: not yet after ${(SystemClock.elapsedRealtime() - from) / 1000} s, vpn ${vpn.state.value.javaClass.simpleName}, node ${vpn.tailnet.value.phase}, site ${ordinary()}")
            }
            Log.i(TAG, "BACK $place: $came in ${(SystemClock.elapsedRealtime() - from) / 1000.0} s, node ${vpn.tailnet.value.phase}")
            if (!came) lost += place
        }
        for (seconds in listOf(30, 200)) {
            shell("svc wifi disable"); shell("svc data disable")
            delay(seconds * 1000L)
            shell("svc data enable"); shell("svc wifi enable")
            back("no network for $seconds s")
        }
        repeat(4) { // a lift: the network comes for two seconds and is gone for more than the check of the servers takes
            shell("svc wifi disable"); shell("svc data disable"); delay(70_000); shell("svc data enable"); delay(2_000)
        }
        shell("svc wifi enable")
        back("four short networks")
        shell("svc wifi disable"); delay(20_000); back("mobile data")
        shell("svc wifi enable"); delay(20_000); back("Wi-Fi again")
        for (seconds in listOf(40, 200)) {
            host("silence $seconds")
            delay(seconds * 1000L + 3_000)
            back("a silent way for $seconds s")
        }
        val group = io.github.zapretkvn.android.config.ConfigAnalyzer.selectorGroups(io.github.zapretkvn.android.config.ParsedConfig.parse(container.profileStore.read(profile.id).json)).first()
        for (other in group.outbounds.filter { it != group.default }.take(3)) {
            vpn.selectOutbound(profile.id, group.tag, other)
            delay(5_000)
            back("another server")
        }
        repeat(3) { vpn.restartIfConnected("test"); delay(4_000); back("a restart of the VPN") }
        stop()
        delay(150_000)
        connect(profile.id)
        back("the VPN was off")
        shell("dumpsys battery unplug"); shell("input keyevent KEYCODE_SLEEP"); shell("dumpsys deviceidle force-idle deep")
        delay(400_000)
        back("the phone sleeps")
        shell("dumpsys deviceidle unforce"); shell("dumpsys battery reset"); shell("input keyevent KEYCODE_WAKEUP")
        back("the phone woke up")
        assertTrue("did not come back: $lost", lost.isEmpty())
    }

    private fun installed(name: String) = runCatching { context.packageManager.getApplicationInfo(name, 0) }.isSuccess

    /** Country and address of the exit to the internet of the shell user; the address is only compared, never written down. */
    private fun exit(): Pair<String, String> {
        repeat(4) {
            val lines = get("http://www.cloudflare.com/cdn-cgi/trace").lines().map(String::trim)
            val country = lines.firstOrNull { it.startsWith("loc=") }
            val address = lines.firstOrNull { it.startsWith("ip=") }
            if (country != null && address != null) return country.removePrefix("loc=") to address
        }
        throw AssertionError("the exit is unknown")
    }

    private suspend fun connect(profileId: String) {
        val before = vpn.state.value
        vpn.start(profileId)
        val state = withTimeout(120_000) { vpn.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
        assertTrue("not connected: $state", state is VpnConnectionState.Connected)
    }

    private suspend fun stop() {
        if (vpn.state.value is VpnConnectionState.Stopped) return
        vpn.stop()
        withTimeout(20_000) { vpn.state.first { it is VpnConnectionState.Stopped } }
    }

    private suspend fun phase(wanted: TailnetPhase, also: (TailnetState) -> Boolean = { true }): TailnetState {
        val from = SystemClock.elapsedRealtime()
        val state = runCatching { withTimeout(90_000) { vpn.tailnet.first { it.phase == wanted && also(it) } } }
            .getOrElse { throw AssertionError("waited for $wanted, have ${vpn.tailnet.value}") }
        Log.i(TAG, "$wanted in ${SystemClock.elapsedRealtime() - from} ms")
        return state
    }

    /** Seconds until the page of the home server came (the shell user is inside the tunnel), null when it did not. */
    private fun opened(url: String): Double? {
        val from = SystemClock.elapsedRealtime()
        repeat(4) {
            if ("kvn-home" in get(url)) return (SystemClock.elapsedRealtime() - from) / 1000.0
        }
        return null
    }

    private fun ordinary(): Boolean = (1..3).any {
        val answer = get("http://www.gstatic.com/generate_204")
        (" 204" in answer).also { if (!it) Log.i(TAG, "ordinary site: ${answer.take(200)}, vpn ${vpn.state.value}") }
    }

    /** The answer to a plain HTTP request of the shell user, who is inside the tunnel. The images have no curl: `kvn-get.sh` uses nc. */
    private fun get(url: String): String {
        val address = java.net.URI(url)
        return shell("sh /data/local/tmp/kvn-get.sh ${address.host} ${address.port.takeIf { it > 0 } ?: 80} ${address.path}")
    }

    /** Presses the row with this title the way a screen reader does: no place on the screen is written down here. */
    private suspend fun press(title: String) {
        var node = row(title)
        // How far down a row stands depends on the cards above it.
        repeat(4) { if (node == null) { shell("input swipe 540 1700 540 900 400"); delay(1_200); node = row(title) } }
        while (node != null && !node.isClickable) node = node.parent
        assertTrue("no row «$title»", node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true)
    }

    private fun row(title: String): android.view.accessibility.AccessibilityNodeInfo? {
        fun find(at: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? =
            if (at == null || at.text?.startsWith(title) == true || at.contentDescription?.startsWith(title) == true) at
            else (0 until at.childCount).firstNotNullOfOrNull { find(at.getChild(it)) }
        return find(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow)
    }

    private fun host(word: String) = Log.i(TAG, "HOST $word").let { }

    private suspend fun shots(name: String) {
        val folder = File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        for (theme in listOf(ThemeMode.Dark, ThemeMode.Light)) {
            container.uiSettingsStore.setThemeMode(theme)
            delay(1_800)
            val picture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: continue
            File(folder, "${theme.name.lowercase()}-tailscale-$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private companion object {
        const val TAG = "TailscaleLive"
        const val BODY = "/data/local/tmp/kvn-test-sub-body"
        const val PORT = 18081
        /** A name of the home DNS that points into the Wi-Fi (10.0.2.2 for the emulator), not into the tailnet. */
        const val WIFI_NAME = "wifi.home.arpa"
        const val LOCAL_PORT = 18099
        const val IMMICH = "app.alextran.immich"
        const val ASKED = "io.heckel.ntfy"
    }
}
