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

/** The window of error signatures in the real [ClientReporter]: no timer, only what happens anyway closes it. The intake is the one stand-in. */
class ErrorWindowTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var clock = 1_798_000_000_000L
    private val sent = mutableListOf<Int>()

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
            Json.parseToJsonElement(String(text)).jsonObject.getValue("reports").jsonArray.forEach { sent += it.jsonObject.getValue("count").jsonPrimitive.content.toInt() }
            return 202
        }
    }

    private fun reporter(root: File) = ClientReporter(
        root = root, appVersion = "0.7.1", scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ServerIdStore(File(root, "ids.json")),
        directConnection = ::Intake, tunnelConnection = { null }, networkKey = { null }, log = {}, now = { clock }, enabled = true,
    )

    // A line of the owner's phone (client-reports, runtime-log-warn-error-phone-2026-12.real.txt), the address replaced.
    private fun ClientReporter.problem() = "outbound/vless[x]: dial tcp 203.0.113.7:443: i/o timeout".let { onProblem("log", "core", "ERROR", "", emptyList(), it, it) }

    @Test
    fun theFirstErrorAfterFifteenMinutesSendsTheWindow() {
        val reporter = reporter(folder.root)
        repeat(3) { reporter.problem() }
        clock += ErrorSignatures.WINDOW_MILLIS - 1
        reporter.problem()
        assertEquals("inside the window nothing goes", emptyList<Int>(), sent)
        clock += 1
        reporter.problem()
        assertEquals(listOf(5), sent)
    }

    @Test
    fun theEndOfTheVpnSessionSendsAnOpenWindowAtOnce() {
        val reporter = reporter(folder.root)
        reporter.closeWindow()
        assertEquals("nothing noted, nothing sent", emptyList<Int>(), sent)
        reporter.problem()
        reporter.closeWindow()
        assertEquals(listOf(1), sent)
    }

    /** The screen went away: the window is on the disk, so a killed process loses nothing and the next start sends it. */
    @Test
    fun aSavedWindowOutlivesTheProcess() {
        val reporter = reporter(folder.root)
        repeat(2) { reporter.problem() }
        reporter.saveWindow()
        assertEquals("saving does not send", emptyList<Int>(), sent)
        assertTrue(File(folder.root, "error-groups.json").length() > 0)
        reporter(folder.root).flush()
        assertEquals(listOf(2), sent)
    }

    /** An ordinary send (a connection, the start of the app) takes a window that is over along. */
    @Test
    fun anOrdinarySendTakesAWindowThatIsOver() {
        val reporter = reporter(folder.root)
        reporter.problem()
        reporter.flush()
        assertEquals("an open window stays open", emptyList<Int>(), sent)
        clock += ErrorSignatures.WINDOW_MILLIS
        reporter.flush()
        assertEquals(listOf(1), sent)
    }
}
