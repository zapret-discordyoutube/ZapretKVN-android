package io.github.zapretkvn.android.vpn

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 2026-12-28: a line that works must not be called dead. REAL data: two VLESS servers of the real test subscription
 * (`/data/local/tmp/kvn-test-sub-body`, never printed), the first one through `scripts/silent-server-relay.py` on the emulator's host, which can
 * stop the bytes for a while, or keep only the new connections without an answer. The second one is where the app would go.
 */
@RunWith(AndroidJUnit4::class)
class LineVerdictLiveInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container: AppContainer = (context.applicationContext as ZapretApplication).container
    private var profileId: String? = null
    private val stop = AtomicBoolean(false)
    private val programs = mutableListOf<Thread>()

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }

    private fun relay(command: String): String? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val under = manager.allNetworks.filter { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
        return under.firstNotNullOfOrNull { network ->
            runCatching {
                network.socketFactory.createSocket(HOST, CONTROL_PORT).use { socket ->
                    socket.soTimeout = 5_000
                    socket.getOutputStream().write("$command\n".toByteArray())
                    socket.getInputStream().bufferedReader().readLine()
                }
            }.getOrNull()
        }
    }

    private fun program(method: String, arg: String) =
        context.contentResolver.call(Uri.parse("content://" + ControlTrafficProvider.AUTHORITY), method, arg, null)

    private fun page(url: String, seconds: Int = 8): Boolean = why(url, seconds) == null

    /** null = the page came; otherwise the reason, without addresses. */
    private fun why(url: String, seconds: Int = 8): String? {
        val said = program(ControlTrafficProvider.METHOD_HTTPS, "$url ${seconds * 1_000}")
        return if (said?.getBoolean(ControlTrafficProvider.RESULT_SUCCESS) == true) null else said?.getString(ControlTrafficProvider.RESULT_ERROR).orEmpty().replace(HIDE, "<x>").take(140).ifEmpty { "no answer" }
            .takeUnless { "HTTPS status" in it }   // an answer is an answer: Cloudflare gives some of our exits a 403 (2027-01-01)
    }

    @Before
    fun allowVpn() {
        assumeTrue("no real subscription body", shell("cat /data/local/tmp/kvn-test-sub-body").length > 100)
        assumeTrue("no relay on the emulator's host", relay("open") == "ok")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        shell("svc power stayon true")
        shell("input keyevent KEYCODE_WAKEUP")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
    }

    @After
    fun restore() {
        stop.set(true)
        relay("open")
        programs.forEach { it.join(20_000) }
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            profileId?.let { container.profileStore.delete(it) }
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    /** Nothing passes for 21 s, as on a phone between two cells, and then goes on. */
    @Test
    fun aPauseOfTwentySecondsIsNoDeadServer() = runBlocking<Unit> {
        val server = connect()
        browse(download = true)
        watch(10_000, "before")
        assertEquals("ok", relay("freeze"))
        watch(21_000, "frozen")
        assertEquals("ok", relay("thaw"))
        watch(20_000, "after")
        stays(server, "pause")
        assertTrue("no page after the pause", (1..3).any { page(PAGES[0]) })
    }

    /** A full line: the download goes on, no new request is answered for 18 s, then the pages open again. */
    @Test
    fun newRequestsThatWaitBesideADownloadAreNoDeadServer() = runBlocking<Unit> {
        val server = connect(single = true)
        browse(download = true)
        watch(10_000, "before")
        assertEquals("ok", relay("hush"))
        val before = downloadedNow()
        watch(18_000, "hushed")
        assertEquals("ok", relay("speak"))
        watch(25_000, "after")
        stays(server, "hush")
        assertTrue("the download did not go on, nothing is proven", downloadedNow() - before > 1_000_000)
    }

    /**
     * Owner 2026-12-31: «системы должны даже короткие обрывы находить». A talk with a public STUN server (`/data/local/tmp/kvntalk`, 20 packets a second) while
     * the road to the real server is cut for 3, 7 and 15 s: the core tells one break of each step, and none for the quiet minutes around them.
     */
    @Test
    fun shortBreaksAreCountedOneOfEachStep() = runBlocking<Unit> {
        assumeTrue("no talk program on the device", shell("ls /data/local/tmp/kvntalk") == "/data/local/tmp/kvntalk")
        val server = connect(single = InstrumentationRegistry.getArguments().getString("kvnSingle") == "1", apps = setOf("com.android.shell"))
        val talk = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("/data/local/tmp/kvntalk 100")
        delay(10_000)
        for (seconds in listOf(3L, 7L, 15L)) {
            assertEquals("ok", relay("freeze"))
            delay(seconds * 1_000)
            assertEquals("ok", relay("thaw"))
            delay(10_000)
        }
        val said = FileInputStream(talk.fileDescriptor).bufferedReader().readText().trim()
        delay(70_000)   // the sums are read once a minute
        val lines = io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(400_000).filter { "паузы линии" in it }
        log("talk $said")
        container.breakHistory.since(System.currentTimeMillis() - 600_000).forEach { log("history: ${io.github.zapretkvn.clientreports.BreakWords.moment(it.atMillis)} ${it.seconds} s ${it.end}") }
        lines.forEach { log("pauses: " + it.takeLast(200)) }
        fun sum(name: String) = lines.sumOf { Regex("$name (\\d+)").find(it)?.groupValues?.get(1)?.toInt() ?: 0 }
        assertEquals("the line was left", server, selected())
        assertEquals("$said, $lines", listOf(1, 1, 0), listOf("5–10 с", "10–23 с", "дольше").map(::sum))
        assertTrue("$said, $lines", sum("2–5 с") in 1..2)   // the real network of the connect may add one of its own (2.0 s, 2026-12-31)
    }

    /**
     * The speed check finds a line slow and moves to a faster one: the download is cut and asked again there, a talk goes on where it began. Until 0.7.52 the
     * trial itself cut everything, and a candidate that was not faster cut it twice.
     */
    @Test
    fun aSlowServerIsLeftAndTheTalkGoesOn() = runBlocking<Unit> {
        assumeTrue("no talk program on the device", shell("ls /data/local/tmp/kvntalk") == "/data/local/tmp/kvntalk")
        val server = connect(single = true, apps = setOf("com.android.shell"))
        assertEquals("ok", relay("slow 60000"))
        val talk = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("/data/local/tmp/kvntalk 170")
        programs += thread { while (!stop.get()) { downloads.incrementAndGet(); runCatching { program(ControlTrafficProvider.METHOD_DOWNLOAD, "$FILE 5000000") } } }
        val began = System.currentTimeMillis()
        while (selected() == server && System.currentTimeMillis() - began < 150_000) delay(250)
        val moved = System.currentTimeMillis() - began
        val movedTo = selected()
        val before = downloadedNow()
        val said = FileInputStream(talk.fileDescriptor).bufferedReader().readText().trim()
        log("slow: moved after $moved ms, downloads ${downloads.get()}, ${(downloadedNow() - before) / 1_024} KB after the move, talk $said, now on ${selected()}")
        io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(200_000).filter { "скорост" in it }.takeLast(6).forEach { log("slow: " + it.replace(HIDE, "<x>").takeLast(200)) }
        assertTrue("the slow server was not left", movedTo != server && selected() == movedTo)
        val (sent, answered) = Regex("sent (\\d+) answered (\\d+)").find(said)!!.destructured
        assertTrue("the talk was cut: $said", answered.toInt() >= sent.toInt() * 9 / 10)
        assertTrue("the download stayed on the slow server", downloads.get() > 1)
    }

    /**
     * Owner 2026-12-31, «Да»: the service says that the entry of the line restarts in four minutes. The person chose the line by hand, and still new connections go
     * to the other server before it; a talk goes on through the old one.
     */
    @Test
    fun aServerThatRestartsSoonIsLeftAndTheTalkGoesOn() = runBlocking<Unit> {
        assumeTrue("no talk program on the device", shell("ls /data/local/tmp/kvntalk") == "/data/local/tmp/kvntalk")
        val server = connect(single = true, apps = setOf("com.android.shell"))
        val talk = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("/data/local/tmp/kvntalk 110")
        delay(5_000)
        val at = System.currentTimeMillis() + 240_000
        val source = io.github.zapretkvn.android.engines.failover.PlannedRestart.source
        try {
            io.github.zapretkvn.android.engines.failover.PlannedRestart.source = { if (it == server) at else null }
            val began = System.currentTimeMillis()
            while (selected() == server && System.currentTimeMillis() - began < 80_000) delay(250)
            val movedTo = selected()
            log("restart: moved after ${System.currentTimeMillis() - began} ms")
            assertTrue("the server that restarts was not left", movedTo != server)
            assertTrue("no page through the other server", (1..5).any { page(PAGES[0]) })
            val said = FileInputStream(talk.fileDescriptor).bufferedReader().readText().trim()
            log("restart: talk $said, still on the other: ${selected() == movedTo}")
            io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(200_000).filter { "перезапустится" in it }.forEach { log("restart: " + it.replace(HIDE, "<x>").takeLast(200)) }
            assertEquals("the app went back before the restart", movedTo, selected())
            val (sent, answered) = Regex("sent (\\d+) answered (\\d+)").find(said)!!.destructured
            assertTrue("the talk was cut: $said", answered.toInt() >= sent.toInt() * 9 / 10)
        } finally {
            io.github.zapretkvn.android.engines.failover.PlannedRestart.source = source
        }
    }

    /**
     * Owner 2026-12-31, «Да, нужно показывать»: a setting changed while a download goes on asks once and cuts nothing; after a quiet minute it comes by itself. Then the
     * hint about a line that loses connections and its «Перейти». Pictures of the real screens in both themes.
     */
    @Test
    fun aSettingAsksBeforeItCutsAndADroppingLineIsLeftByTheHint() = runBlocking<Unit> {
        val server = connect(single = true)
        val dir = java.io.File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        fun shot(name: String) {
            android.os.SystemClock.sleep(1_500)
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { picture -> java.io.File(dir, "$name.png").outputStream().use { picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
        }
        suspend fun bothThemes(name: String) {
            for (theme in listOf(io.github.zapretkvn.android.ui.ThemeMode.Light, io.github.zapretkvn.android.ui.ThemeMode.Dark)) {
                container.uiSettingsStore.setThemeMode(theme)
                shot("${theme.name.lowercase()}-$name")
            }
        }
        val setting = container.vpnController.settingRestart
        val activity = androidx.test.core.app.ActivityScenario.launch(io.github.zapretkvn.android.MainActivity::class.java)
        browse(download = true)
        delay(15_000)
        val generation = container.vpnController.currentGeneration()
        container.vpnController.restartIfConnected("Смена маскировки")
        container.vpnController.restartIfConnected("Изменение маршрутизации")
        assertEquals("Смена маскировки", setting.question.value?.reason)
        bothThemes("setting-question")
        setting.applyLater()
        assertTrue(setting.waiting.value)
        bothThemes("setting-waits")
        delay(5_000)
        assertEquals("the download was cut", generation, container.vpnController.currentGeneration())
        assertEquals("the download was cut", 1, downloads.get())
        stop.set(true)
        val began = System.currentTimeMillis()
        while (setting.waiting.value && System.currentTimeMillis() - began < 240_000) delay(500)
        log("setting: came ${System.currentTimeMillis() - began} ms after the download ended")
        assertTrue("the setting never came", !setting.waiting.value)
        withTimeout(60_000) { while (container.vpnController.currentGeneration() == generation || container.vpnController.state.value !is VpnConnectionState.Connected) delay(300) }
        delay(8_000)
        val source = io.github.zapretkvn.android.engines.failover.LineScopes.drops
        try {
            io.github.zapretkvn.android.engines.failover.LineScopes.drops = { it == server }
            activity.recreate()
            assertTrue(container.dropsHint.shows(selected()))
            bothThemes("line-drops")
            container.vpnController.leaveDroppingLine()
            withTimeout(60_000) { while (selected() == server) delay(250) }
            val opened = (1..8).any { n -> page(PAGES[n % PAGES.size]).also { log("drops: page $n $it, on ${selected()}") } || run { delay(2_000); false } }
            io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(200_000).filter { "Путь:" in it || "теряет" in it }.takeLast(12).forEach { log("drops: " + it.replace(HIDE, "<x>").takeLast(220)) }
            assertTrue("no page through the other server", opened)
            shot("dark-after-leave")
        } finally {
            io.github.zapretkvn.android.engines.failover.LineScopes.drops = source
            activity.close()
        }
    }

    /**
     * Owner 2026-12-31 23:51, «Да, один раз»: the service says that the server the person chose has no room and names one that has. The hint stands on the main screen with
     * its name after it has answered, «Перейти» leads the new connections there, a talk goes on, and the same case is never told again.
     */
    @Test
    fun aServerWithoutRoomIsLeftByTheHint() = runBlocking<Unit> {
        assumeTrue("no talk program on the device", shell("ls /data/local/tmp/kvntalk") == "/data/local/tmp/kvntalk")
        val scopes = io.github.zapretkvn.android.engines.failover.LineScopes
        val hint = container.fullHint
        java.io.File(context.noBackupFilesDir, "subscriptions/full-told.txt").delete()
        val server = connect(single = true, apps = setOf("com.android.shell"))
        val talk = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("/data/local/tmp/kvntalk 100")
        val dir = java.io.File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val (full, line) = scopes.full to scopes.line
        val activity = androidx.test.core.app.ActivityScenario.launch(io.github.zapretkvn.android.MainActivity::class.java)
        try {
            val began = System.currentTimeMillis()
            scopes.line = { tag -> (if (tag == server) "crowded" else "roomy") to "" }
            scopes.full = { tag -> if (tag == server) io.github.zapretkvn.android.engines.failover.FullLine(1_798_750_000, listOf("nobody", "roomy")) else null }
            withTimeout(60_000) { while (hint.offer.value == null) delay(200) }
            log("full: offered after ${System.currentTimeMillis() - began} ms, still on the server ${selected() == server}")
            assertEquals("the app moved by itself", server, selected())
            for (theme in listOf(io.github.zapretkvn.android.ui.ThemeMode.Light, io.github.zapretkvn.android.ui.ThemeMode.Dark)) {
                container.uiSettingsStore.setThemeMode(theme)
                android.os.SystemClock.sleep(1_500)
                InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { picture -> java.io.File(dir, "${theme.name.lowercase()}-server-full.png").outputStream().use { picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            }
            val to = hint.offer.value!!.to
            hint.answered()
            container.vpnController.leaveFullServer(to)
            withTimeout(60_000) { while (selected() != to) delay(250) }
            assertTrue("no page through the other server", (1..5).any { page(PAGES[0]) })
            assertFalse("the same case is told again", hint.mayAsk(server, 1_798_750_000, System.currentTimeMillis() + 48 * 3_600_000L))
            val said = FileInputStream(talk.fileDescriptor).bufferedReader().readText().trim()
            log("full: talk $said, on the offered one ${selected() == to}")
            val (sent, answered) = Regex("sent (\\d+) answered (\\d+)").find(said)!!.destructured
            assertTrue("the talk was cut: $said", answered.toInt() >= sent.toInt() * 9 / 10)
        } finally {
            scopes.full = full
            scopes.line = line
            activity.close()
        }
    }

    /**
     * s5x6 2026-12-31: since 0.7.39 the first start fails twice as often (15 % → 27 % on the same 384 devices), and the only change of that version is the TUN held through a restart.
     * The same line is restarted again and again, with the hold and without it by turns; every start says how long it took and how it ended.
     */
    @Test
    fun startsWithAndWithoutTheHeldTun() = runBlocking<Unit> {
        connect(single = InstrumentationRegistry.getArguments().getString("kvnSingle") == "1")
        val ends = linkedMapOf(true to mutableListOf<Pair<Boolean, Long>>(), false to mutableListOf())
        try {
            repeat(24) { n ->
                val hold = n % 2 == 0
                container.uiSettingsStore.setHoldTraffic(hold)
                delay(1_500)
                val before = container.vpnController.currentGeneration()
                val began = System.currentTimeMillis()
                profileId?.let { container.vpnController.restart(it, "Перезапуск пользователем") }
                val state = withTimeout(120_000) {
                    while (container.vpnController.currentGeneration() == before) delay(50)
                    container.vpnController.state.first { it is VpnConnectionState.Connected || it is VpnConnectionState.Error || it is VpnConnectionState.Reconnecting }
                }
                val took = System.currentTimeMillis() - began
                val good = state is VpnConnectionState.Connected
                ends.getValue(hold) += good to took
                log("starts: $n hold=$hold ${state::class.simpleName} $took ms, page ${page(PAGES[1])}")
                if (!good) withTimeout(120_000) { container.vpnController.state.first { it is VpnConnectionState.Connected } }
            }
        } finally {
            container.uiSettingsStore.setHoldTraffic(true)
        }
        ends.forEach { (hold, list) -> log("starts: hold=$hold failed ${list.count { !it.first }} of ${list.size}, median ${list.map { it.second }.sorted()[list.size / 2]} ms, longest ${list.maxOf { it.second }} ms") }
    }

    /**
     * s5x6 2026-12-31: since 0.7.39 one start in four fails instead of one in seven, WebSocket most of all, and the entry gets no byte. The TUN held through a restart keeps the
     * requests of every program: how many connections reach the server in the first seconds of a restart, with the hold and without it by turns, while sixty programs ask on?
     */
    @Test
    fun theFirstSecondsOfARestart() = runBlocking<Unit> {
        connect(single = InstrumentationRegistry.getArguments().getString("kvnSingle") == "1", apps = setOf("com.android.shell"))
        // a file on the device: executeShellCommand knows no quotes and no pipes, a command line of its own sent nothing (2026-12-31)
        assumeTrue("no asking program on the device", shell("ls /data/local/tmp/kvnask.sh") == "/data/local/tmp/kvnask.sh")
        val asking = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("sh /data/local/tmp/kvnask.sh 240")
        val quiet = relay("count")!!.toInt()
        delay(8_000)
        log("burst: the programs opened ${relay("count")!!.toInt() - quiet} connections in 8 s")
        try {
            repeat(12) { n ->
                val hold = n % 2 == 0
                container.uiSettingsStore.setHoldTraffic(hold)
                delay(6_000)
                val before = container.vpnController.currentGeneration()
                val counts = mutableListOf<Pair<Long, Int>>()
                val began = System.currentTimeMillis()
                profileId?.let { container.vpnController.restart(it, "Перезапуск пользователем") }
                var up = 0L
                while (System.currentTimeMillis() - began < 40_000 && (up == 0L || System.currentTimeMillis() - began < up + 4_000)) {
                    counts += System.currentTimeMillis() - began to (relay("count")?.toIntOrNull() ?: -1)
                    if (up == 0L && container.vpnController.currentGeneration() != before && container.vpnController.state.value is VpnConnectionState.Connected) up = System.currentTimeMillis() - began
                    delay(60)
                }
                val base = counts.first().second
                val most = counts.indices.maxOf { i -> counts.drop(i).takeWhile { it.first - counts[i].first <= 1_000 }.last().second - counts[i].second }
                log("burst: $n hold=$hold connected after $up ms, connections ${counts.last().second - base}, at most $most in a second, first at ${counts.firstOrNull { it.second > base }?.first} ms")
            }
        } finally {
            asking.close()
            container.uiSettingsStore.setHoldTraffic(true)
        }
    }

    /** A start the app makes for a setting leaves a connection that works, however long nothing went before it. Every phase says what the pages answered. */
    @Test
    fun aRestartForASettingLeavesAWorkingConnection() = runBlocking<Unit> {
        connect(single = true)
        fun asked(phase: String): Int = (0..3).count { n ->
            val answer = program(ControlTrafficProvider.METHOD_HTTPS, "${PAGES[1]} 8000")
            val ok = answer?.getBoolean(ControlTrafficProvider.RESULT_SUCCESS) == true
            log("again: $phase page $n $ok ${answer?.getString(ControlTrafficProvider.RESULT_ERROR).orEmpty().replace(HIDE, "<x>").take(160)}")
            ok
        }
        suspend fun restarted(reason: String) {
            val before = container.vpnController.currentGeneration()
            container.vpnController.restartIfConnected(reason)
            withTimeout(60_000) { while (container.vpnController.currentGeneration() == before || container.vpnController.state.value !is VpnConnectionState.Connected) delay(200) }
            log("again: restarted, ${container.vpnController.state.value::class.simpleName}, on ${selected()}")
        }
        val results = mutableListOf<Pair<String, Int>>()
        val out = java.io.File(context.getExternalFilesDir(null), "again.log")
        results += "first" to asked("first")
        val mine = InstrumentationRegistry.getInstrumentation().context.packageName
        suspend fun apps(phase: String) = container.appSelectionStore.selection.first().let { log("again: $phase apps ${it.mode} allowed ${it.allowedPackages.size}, the test is among them ${mine in it.allowedPackages}, blocked ${it.blockedPackages.size}") }
        for ((n, reason) in listOf("Перезапуск пользователем", "Перезапуск пользователем", "Смена маскировки").withIndex()) {
            apps("$n before")
            if (n == 1) {
                androidx.test.core.app.ActivityScenario.launch(io.github.zapretkvn.android.MainActivity::class.java)
                delay(8_000)
                apps("$n with the window")
                results += "$n with the window" to asked("$n window")
            }
            restarted(reason)
            apps("$n after")
            results += "$n $reason" to asked("$n")
            if (results.last().second < 3) {
                out.writeText(io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(600_000).joinToString("\n"))   // whole, for the private folder of the rig
                break
            }
        }
        log("again: $results")
        assertTrue(results.toString(), results.size == 5 && results.all { it.second >= 3 })
    }

    /** Nothing new is answered any more, though the old download goes on: the pages need another server, the download ends where it began. */
    @Test
    fun aServerThatAnswersNothingNewIsLeftAndTheDownloadGoesOn() = runBlocking<Unit> {
        val server = connect(single = true)
        browse(download = true)
        watch(10_000, "before")
        assertEquals("ok", relay("hush"))
        val began = System.currentTimeMillis()
        while (selected() == server && System.currentTimeMillis() - began < 90_000) delay(250)
        val left = System.currentTimeMillis() - began
        lines().forEach { log("silent for new: $it") }
        log("silent for new: left after $left ms")
        assertTrue("not left", selected() != server)
        assertTrue("left after $left ms, before it was asked again", left > 20_000)
        val before = downloadedNow()
        delay(10_000)
        assertTrue("no page through the other server", (1..8).any { page(PAGES[0]) || run { delay(2_000); false } })
        log("silent for new: ${(downloadedNow() - before) / 1_024} KB of the download after the change")
        assertTrue("the download was cut", downloadedNow() - before > 500_000 && downloads.get() == 1)
    }

    /** The bytes never come back: the other server takes over. */
    @Test
    fun aServerThatStaysSilentIsStillLeft() = runBlocking<Unit> {
        val server = connect()
        browse(download = true)
        watch(10_000, "before")
        assertEquals("ok", relay("freeze"))
        val began = System.currentTimeMillis()
        // The slow download lives on what is already on its way: the silence begins with its last byte.
        var bytes = downloadedNow()
        var last = began
        while (selected() == server && System.currentTimeMillis() - began < 90_000) {
            delay(250)
            downloadedNow().let { if (it != bytes) { bytes = it; last = System.currentTimeMillis() } }
        }
        log("dead: the last byte ${last - began} ms after the cut, left ${System.currentTimeMillis() - last} ms after it")
        lines().forEach { log("dead: $it") }
        assertTrue("the dead server was not left", selected() != server)
        log("dead: left after ${System.currentTimeMillis() - began} ms")
        val report = withTimeout(10_000) { container.clientReporter.failureReport.first { it != null } }!!
        assertTrue("the report calls a dead session a failed start", report.running)
        assertTrue("no page through the other server", (1..8).any { page(PAGES[0]) || run { delay(2_000); false } })
        log("dead: the page came ${System.currentTimeMillis() - began} ms after the silence began")
    }

    /**
     * k21i: Wi-Fi ↔ mobile. How long nothing opens after the change, and is the core started again? `-e kvnBody /data/local/tmp/<file>`: another list of keys (Hysteria 2), without the relay.
     */
    @Test
    fun aChangeOfTheNetwork() = runBlocking<Unit> {
        connect(apps = setOf("com.android.shell"))
        browse(download = true)
        delay(5_000)
        val gaps = mutableListOf<String>()
        try {
            repeat(6) { n ->
                val wifi = n % 2 == 1
                val session = container.vpnController.currentGeneration()
                val begun = downloads.get()
                shell("svc wifi ${if (wifi) "enable" else "disable"}")
                val began = System.currentTimeMillis()
                // the old network goes a moment later: the gap is the longest wait for a page that is asked anew all the time
                var last = began
                var longest = 0L
                while (System.currentTimeMillis() - began < 25_000) {
                    if (page(PAGES[1], 2)) { val now = System.currentTimeMillis(); longest = maxOf(longest, now - last); last = now }
                    delay(100)
                }
                gaps += "to ${if (wifi) "wifi" else "mobile"}: $longest ms, sessions ${container.vpnController.currentGeneration() - session}, downloads begun again ${downloads.get() - begun}"
                log("net: ${gaps.last()}")
                io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(200_000).lastOrNull { "Сеть сменилась" in it }?.let { log("net: ${it.takeLast(110)}") }
            }
        } finally {
            shell("svc wifi enable")
        }
    }

    /** Is it the IPv6 of the test that breaks pages? The same line, with the word «this server has IPv6» and without it by turns; the reason of every failure. */
    @Test
    fun pagesOnALineWithAndWithoutTheWordOfIpv6() = runBlocking<Unit> {
        val hooks = io.github.zapretkvn.android.diagnostics.VpnTestHooks
        connect()
        try {
            for (six in listOf(false, true, false, true)) {
                hooks.rowsWithIpv6(if (six) ({ true }) else null)
                val before = container.vpnController.currentGeneration()
                container.vpnController.restartIfConnected("Перезапуск пользователем")
                withTimeout(60_000) { while (container.vpnController.currentGeneration() == before || container.vpnController.state.value !is VpnConnectionState.Connected) delay(200) }
                delay(1_500)
                val failed = (0 until 12).mapNotNull { why(PAGES[it % PAGES.size]) }
                log("word: six=$six failed ${failed.size} of 12 ${failed.groupingBy { it }.eachCount()}")
            }
        } finally {
            hooks.rowsWithIpv6(null)
        }
    }

    /**
     * Owner 2026-12-31: a live connection is never cut by us. The session began on a server with IPv6, the person takes one without it: until 0.8.3 the core was
     * started again right after the move. Now the download goes on, public IPv6 is refused at once (with our own DNS programs get no such address at all),
     * and after the way back it is open again. The usual «From JSON» DNS: `-e kvnDns FromJson`, ours: `-e kvnDns Automatic`.
     */
    @Test
    fun aMoveToAServerWithoutIpv6RestartsNothing() = runBlocking<Unit> {
        val dns = io.github.zapretkvn.android.config.DnsMode.valueOf(InstrumentationRegistry.getArguments().getString("kvnDns") ?: "FromJson")
        val ours = dns != io.github.zapretkvn.android.config.DnsMode.FromJson
        container.uiSettingsStore.setDnsMode(dns)
        val hooks = io.github.zapretkvn.android.diagnostics.VpnTestHooks
        // Another name each time: the phone itself remembers an answer.
        fun six(name: String): Boolean = shell("sh /data/local/tmp/kvn-six.sh $name").let { said ->
            log("six: ping says ${said.take(120).replace('\n', ' ')}")
            Regex("PING [^(]*\\([0-9a-f]*:").containsMatchIn(said)
        }
        hooks.rowsWithIpv6 { "first" in it }
        try {
            val server = connect(apps = setOf("com.android.shell"))
            browse(download = true)
            delay(6_000)
            io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(400_000).filter { "настройки сессии" in it }.takeLast(2).forEach { log("six: ${it.takeLast(330)}") }
            val session = container.vpnController.currentGeneration()
            val group = container.vpnController.selectorGroups.value.let { groups -> groups.firstOrNull { it.primary } ?: groups.first() }
            val other = group.items.map { it.tag }.first { "second" in it }
            // the whole way of a program: with our DNS by a name, and always straight to an address
            fun dial(): Boolean = shell("sh /data/local/tmp/kvn-dial.sh").let { said -> log("six: dial says ${said.take(160).replace('\n', ' ')}"); "refused" !in said }
            if (ours) log("six: a name before the move: ${six("www.cloudflare.com")}")   // the DNS of some of our servers gives no IPv6 address itself
            assertTrue("a session with both families refuses IPv6", dial())
            val before = downloadedNow()
            for ((to, name, expected) in listOf(Triple(other, "www.google.com", false), Triple(server, "www.wikipedia.org", true))) {
                container.vpnController.leaveFullServer(to)   // a move that promises to keep what is open; a pick by hand closes it (asked the owner 2027-01-01)
                withTimeout(60_000) { while (selected() != to) delay(100) }
                delay(2_500)
                val given = dial()
                if (ours && !expected) assertFalse("a name still has an IPv6 address on $to", six(name))
                log("six: on $to public IPv6 is open: $given, the same session ${container.vpnController.currentGeneration() == session}, download ${(downloadedNow() - before) / 1_024} KB, begun ${downloads.get()}")
                assertEquals("public IPv6 on $to", expected, given)
                assertEquals("the core was started again", session, container.vpnController.currentGeneration())
                assertTrue("no page", (1..4).any { page(PAGES[1]) })
            }
            repeat(8) { delay(3_000); log("six: after the way back ${(downloadedNow() - before) / 1_024} KB, begun ${downloads.get()}") }
            assertTrue("the download was cut", downloadedNow() > before && downloads.get() == 1)
            // the core keeps its mode on the disk: the next session, with both families again, must not begin in it
            container.vpnController.selectOutbound(profileId!!, group.tag, other)
            withTimeout(60_000) { while (selected() != other) delay(100) }
            delay(2_500)
            assertFalse("not refused before the restart", dial())
            hooks.rowsWithIpv6 { true }
            container.vpnController.restartIfConnected("Перезапуск пользователем")
            withTimeout(60_000) { while (container.vpnController.currentGeneration() == session || container.vpnController.state.value !is VpnConnectionState.Connected) delay(200) }
            delay(3_000)
            assertTrue("the mode of the last session came back", dial())
            log("six: DNS $dns, the whole way is good")
        } finally {
            hooks.rowsWithIpv6(null)
            container.uiSettingsStore.setDnsMode(io.github.zapretkvn.android.config.DnsMode.FromJson)
        }
    }

    /** What happened meanwhile, every 5 s: bytes through the proxy, connections to the relay, the state of the path. */
    private suspend fun watch(millis: Long, name: String) {
        val until = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < until) {
            delay(minOf(5_000L, maxOf(1L, until - System.currentTimeMillis())))
            log("$name: ${downloadedNow() / 1_024} KB, relay ${relay("count")}, ${container.vpnController.pathStatus.value}, on ${selected()}, pages ${pages.get()} of ${asked.get()}, screen ${(context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive}")
        }
    }

    private fun stays(server: String, name: String) {
        lines().forEach { log("$name: $it") }
        io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(60_000).filter { "закрыт" !in it }.takeLast(12).forEach { log("journal: " + it.replace(HIDE, "<x>").take(200)) }
        assertEquals("the working server was left", server, selected())
        assertNull("the service was told about a working server", container.clientReporter.failureReport.value)
        assertTrue("the person was told that the VPN does not work", container.vpnController.pathStatus.value != PathStatus.Lost)
        assertTrue("no alarm at all, nothing is proven", lines().any { "Подозрение на обрыв" in it })
    }

    private val downloads = java.util.concurrent.atomic.AtomicInteger()
    private val asked = java.util.concurrent.atomic.AtomicInteger()
    private val pages = java.util.concurrent.atomic.AtomicInteger()

    private fun lines(): List<String> = io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(400_000)
        .filter { line -> WORDS.any { it in line } }.takeLast(14).map { it.replace(HIDE, "<x>").takeLast(220) }

    private fun selected(): String = container.vpnController.selectorGroups.value.let { groups -> groups.firstOrNull { it.primary } ?: groups.firstOrNull() }?.selected.orEmpty()

    private fun downloadedNow(): Long = program(ControlTrafficProvider.METHOD_DOWNLOADED, "")?.getLong(ControlTrafficProvider.RESULT_BYTES) ?: 0

    /** Two or three programs: a slow download and pages of several sites, asked again and again. */
    private fun browse(download: Boolean) {
        if (download) programs += thread { while (!stop.get()) { downloads.incrementAndGet(); val ended = runCatching { program(ControlTrafficProvider.METHOD_DOWNLOAD, "$FILE 150000")?.getString(ControlTrafficProvider.RESULT_ERROR) }; log("download ended: ${ended.getOrNull().orEmpty().replace(HIDE, "<x>").take(200)} ${ended.exceptionOrNull()?.javaClass?.simpleName.orEmpty()}") } }
        repeat(6) { index -> programs += thread { while (!stop.get()) { asked.incrementAndGet(); if (runCatching { page(PAGES[index % PAGES.size], 15) }.getOrDefault(false)) pages.incrementAndGet(); Thread.sleep(700) } } }
    }

    /** The tag of the server the profile is on. [single]: a line that opens a connection for every request (XHTTP puts them all into one). */
    private suspend fun connect(single: Boolean = false, apps: Set<String> = emptySet()): String {
        val body = shell("cat /data/local/tmp/kvn-test-sub-body")
        val text = if ("://" in body) body else String(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
        io.github.zapretkvn.android.diagnostics.RuntimeLog.clear() // only what this test does counts
        container.appSelectionStore.replaceAllowlist(apps + InstrumentationRegistry.getInstrumentation().context.packageName)
        container.profileStore.initialize()
        container.vpnController.setDiagnosticsVisible(true)
        val real = text.lines().map(String::trim).filter { it.startsWith("vless://") && "sni=" in it }
            .distinctBy { Regex("@([^:/?#]+):").find(it)?.groupValues?.get(1) }.take(8)
        for (index in 0 until real.size - 1) {
            relay("open")
            assertEquals("ok", relay("target " + Regex("@([^:/?#]+:\\d+)").find(real[index])!!.groupValues[1]))
            val first = Regex("@[^:/?#]+:\\d+").replaceFirst(real[index], "@$HOST:$SERVER_PORT").substringBefore('#') + "#first"
            val second = real[index + 1].substringBefore('#') + "#second"
            val servers = listOf(first, second).map { (ImportParser.parse(it, ProfileSource.Link) as ImportCandidate.Managed).servers.single() }
            val profile = container.profileStore.create("line verdict", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
            profileId?.let { container.profileStore.delete(it) }
            profileId = profile.id
            container.uiSettingsStore.setActiveProfile(profile.id)
            val before = container.vpnController.state.value
            container.vpnController.start(profile.id)
            val state = withTimeout(90_000) { container.vpnController.state.first { it != before && (it is VpnConnectionState.Connected || it is VpnConnectionState.Error) } }
            delay(2_000)
            val count = relay("count")
            log("line ${index + 1}: ${state is VpnConnectionState.Connected}, on ${selected()}, connections through the relay: $count")
            if (state is VpnConnectionState.Connected && "first" in selected() && (1..5).any { page(PAGES[0]) }) {
                val opened = relay("count")!!.toInt()
                val answered = (1..4).count { page(PAGES[0]) }
                val each = relay("count")!!.toInt() - opened >= answered
                log("line ${index + 1}: $answered pages, a connection for each: $each")
                if (answered >= 3 && (each || !single)) return selected()
            }
            container.vpnController.stop()
            withTimeout(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped || it is VpnConnectionState.Error } }
            delay(3_000)
        }
        error("no line of the subscription connected through the relay")
    }

    private fun log(text: String) = android.util.Log.i("LineVerdict", text)

    private companion object {
        const val HOST = "10.0.2.2"
        const val SERVER_PORT = 28443
        const val CONTROL_PORT = 28444
        const val FILE = "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
        val PAGES = listOf("https://cp.cloudflare.com/generate_204", "https://www.gstatic.com/generate_204", "https://www.google.com/generate_204")
        val HIDE = Regex("«[^»]*»|[0-9a-fA-F:.]{7,}|[\\w-]+(\\.[\\w-]+)+")
        val WORDS = listOf("Подозрение на обрыв", "Проверка не получила", "для них открыто новое", "ложная тревога", "не отвечает", "переключение на")
    }
}
