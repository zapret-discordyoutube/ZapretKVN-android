package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.ErrorSignatures
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The window of error signatures in the real [ClientReporter]: a new error goes at once (owner 2026-12-26), repeats wait; no timer, only what happens anyway closes a window. The intake is the one stand-in. */
class ErrorWindowTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var clock = 1_798_000_000_000L
    private val sent = mutableListOf<Int>()

    /** Every record as «version | the crash or its text». */
    private val told = mutableListOf<String>()

    /** Takes a request as the live intake does (HTTP 202) and keeps how many errors it counted. */
    private inner class Intake(url: URL) : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = body
        override fun getInputStream() = ByteArrayInputStream("{}".toByteArray())
        override fun getResponseCode(): Int {
            val bytes = body.toByteArray()
            if (bytes.isEmpty()) return 404
            val text = if (getRequestProperty("Content-Encoding") == "gzip") GZIPInputStream(bytes.inputStream()).readBytes() else bytes
            Json.parseToJsonElement(String(text)).jsonObject.getValue("reports").jsonArray.forEach {
                val record = it.jsonObject
                sent += record.getValue("count").jsonPrimitive.content.toInt()
                told += record.getValue("app").jsonObject.getValue("version").jsonPrimitive.content + " | " + (record["text"] ?: record["code"])?.jsonPrimitive?.content
            }
            return 202
        }
    }

    private fun reporter(root: File, version: String = "0.7.1") = ClientReporter(
        root = root, appVersion = version, scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ServerIdStore(File(root, "ids.json")),
        directConnection = ::Intake, tunnelConnection = { null }, networkKey = { null }, log = {}, now = { clock }, enabled = true,
    )

    // A line of the owner's phone (client-reports, runtime-log-warn-error-phone-2026-12.real.txt), the address replaced.
    private fun ClientReporter.problem() = "outbound/vless[x]: dial tcp 203.0.113.7:443: i/o timeout".let { onProblem("log", "core", "ERROR", "", emptyList(), it, it) }

    @Test
    fun aNewErrorGoesAtOnceAndItsRepeatsWaitFifteenMinutes() {
        val reporter = reporter(folder.root)
        repeat(3) { reporter.problem() }
        assertEquals(listOf(1), sent)
        clock += ErrorSignatures.WINDOW_MILLIS - 1
        reporter.problem()
        assertEquals("inside the window nothing more goes", listOf(1), sent)
        clock += 1
        reporter.problem()
        assertEquals(listOf(1, 4), sent)
        val shown = reporter.problemList().single()
        assertEquals(Triple("server.silent", 5, "error"), Triple(shown.kind.code, shown.count, shown.kind.severity.code))
    }

    @Test
    fun theEndOfTheVpnSessionSendsAnOpenWindowAtOnce() {
        val reporter = reporter(folder.root)
        reporter.closeWindow()
        assertEquals("nothing noted, nothing sent", emptyList<Int>(), sent)
        repeat(2) { reporter.problem() }
        reporter.closeWindow()
        assertEquals(listOf(1, 1), sent)
    }

    /** The screen went away: the window is on the disk, so a killed process loses nothing and the next start sends it. */
    @Test
    fun aSavedWindowOutlivesTheProcess() {
        val reporter = reporter(folder.root)
        repeat(2) { reporter.problem() }
        reporter.saveWindow()
        assertEquals("saving does not send", listOf(1), sent)
        assertTrue(File(folder.root, "error-groups.json").length() > 0)
        assertEquals("the list of the page is on the disk too", 2, reporter(folder.root).apply { loadProblems() }.problemList().single().count)
        reporter(folder.root).flush()
        assertEquals(listOf(1, 1), sent)
    }

    /**
     * The crash of 0.7.44 as the intake has it (31.12.2026): told by the first start after the update, it was counted for 0.7.47, 0.7.49 and 0.7.50,
     * where that line of the code cannot throw any more.
     */
    @Test
    fun aCrashBeforeAnUpdateGoesUnderTheVersionThatCrashed() {
        val crash = io.github.zapretkvn.clientreports.AppError("crash", "crash:InterruptedException", listOf("ReentrantLock\$Sync.lockInterruptibly:160", "gc.run:40"))
        val installed = clock - 100_000
        reporter(folder.root, "0.7.44").onPreviousRun(null, null, installedAtMillis = installed)
        assertEquals("nothing happened, nothing is told", emptyList<String>(), told)

        reporter(folder.root, "0.7.50").onPreviousRun(clock - 50_000 to crash, null, installedAtMillis = clock - 10_000)
        assertEquals(listOf("0.7.44 | crash:InterruptedException"), told.distinct())

        told.clear()
        reporter(folder.root, "0.7.50").onPreviousRun(clock - 50_000 to crash, null, installedAtMillis = clock - 10_000)
        assertEquals("told once", emptyList<String>(), told)
        reporter(folder.root, "0.7.50").onPreviousRun(clock - 5_000 to crash, null, installedAtMillis = clock - 10_000)
        assertEquals("a crash of this version is its own", listOf("0.7.50 | crash:InterruptedException"), told.distinct())
    }

    /** The first start with the log does not know the version before it: the crash is not counted for the new one as an app error, and its text says so. */
    @Test
    fun aCrashOfAnUnknownVersionSaysThatItWasBeforeTheUpdate() {
        val crash = io.github.zapretkvn.clientreports.AppError("crash", "crash:InterruptedException", listOf("gc.run:40"))
        reporter(folder.root, "0.7.51").onPreviousRun(clock - 50_000 to crash, null, installedAtMillis = clock - 10_000)
        assertEquals(listOf("0.7.51 | crash:InterruptedException before the update"), told)
    }

    /** An ordinary send (a connection, the start of the app) takes a window that is over along. */
    @Test
    fun anOrdinarySendTakesAWindowThatIsOver() {
        val reporter = reporter(folder.root)
        repeat(2) { reporter.problem() }
        reporter.flush()
        assertEquals("an open window stays open", listOf(1), sent)
        clock += ErrorSignatures.WINDOW_MILLIS
        reporter.flush()
        assertEquals(listOf(1, 1), sent)
    }
}
