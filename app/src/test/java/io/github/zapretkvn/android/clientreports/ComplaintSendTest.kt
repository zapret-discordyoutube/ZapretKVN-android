package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.BreakEnd
import io.github.zapretkvn.clientreports.ComplaintBreak
import io.github.zapretkvn.clientreports.ComplaintProblem
import io.github.zapretkvn.clientreports.ComplaintResource
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.clientreports.LineMark
import io.github.zapretkvn.clientreports.ReportChecks
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A complaint and the marks of the lines through the real [ClientReporter] and its queue file; the intake is the one stand-in. */
class ComplaintSendTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sent = mutableListOf<JsonObject>()
    private val asked = mutableListOf<String?>()
    private var online = true
    private var postStatus = 202
    private var lines = 200
    private var now = 1_798_200_000_000L
    private val marks = """{"v":1,"lines":[{"server_id":"gafam","product":"vless","marks":["loses"]}]}"""

    /** The straight road is closed, the VPN's own is not. */
    private var closed = false
    private var vpn = false
    private val ways = mutableListOf<String>()

    private fun straight(url: URL): HttpURLConnection = object : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = throw IOException("closed")
        override fun getResponseCode(): Int = throw IOException("closed")
    }.takeIf { closed } ?: Intake(url)

    private inner class Intake(url: URL) : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        private var etag: String? = null
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun setRequestProperty(key: String, value: String) { if (key == "If-None-Match") etag = value }
        override fun getOutputStream() = body
        override fun getHeaderField(name: String?): String? = if (name == "ETag" && lines == 200) "W/a1" else null
        override fun getInputStream() = ByteArrayInputStream((if (url.path == "/v1/lines") marks else "{}").toByteArray())
        override fun getResponseCode(): Int {
            if (!online) throw IOException("no network")
            if (url.path == "/v1/lines") return lines.also { asked += etag }
            if (body.size() == 0) return 404
            sent += Json.parseToJsonElement(body.toString()).jsonObject.getValue("reports").jsonArray.map { it.jsonObject }
            return postStatus
        }
    }

    private val ids by lazy {
        ServerIdStore(File(folder.root, "ids.json")).also { it.update("https://sub.test/a", true, HEADER) }
    }

    private fun reporter() = ClientReporter(
        root = folder.root, appVersion = "0.7.19", scope = CoroutineScope(Dispatchers.Unconfined), serverIds = ids,
        directConnection = { ways += "direct"; straight(it) }, tunnelConnection = { ways += "tunnel"; Intake(it) }, tunnelUp = { vpn }, networkKey = { null }, log = {}, now = { now }, enabled = true, keyOf = { tag -> if (tag == TAG) "0123456789ab" else "" },
    )

    @Before
    fun live() { ReportChecks.lineMarksLive = true }

    @After
    fun off() { ReportChecks.lineMarksLive = false }

    private fun ClientReporter.say(problem: ComplaintProblem, resource: ComplaintResource? = null, words: String = "") =
        complain(TAG, "vless", problem, resource, words, connected = true, pingMillis = 51, speedKbit = 0)

    @Test
    fun `a complaint without a network waits on disk and goes with the next run`() {
        online = false
        val first = reporter()
        assertNull("not a line of ours", first.complain("чужой", "vless", ComplaintProblem.Slow, null, "", true, null, null))
        val id = checkNotNull(first.say(ComplaintProblem.Resource, ComplaintResource.Other, " сайт\nбанка "))
        assertEquals(ComplaintState.Waiting, first.complaintState.value[id])
        assertTrue(File(folder.root, "complaints.jsonl").isFile)
        online = true
        reporter().flush()
        assertEquals("сайт банка", sent.single().getValue("words").jsonPrimitive.content)
        assertEquals("gafam", sent.single().getValue("server_id").jsonPrimitive.content)
        assertFalse("zero is no measurement", "speed_kbit" in sent.single())
        assertEquals("the key of the line, as in the reports", "0123456789ab", sent.single().getValue("key_fp").jsonPrimitive.content)
        assertFalse(File(folder.root, "complaints.jsonl").exists())
    }

    @Test
    fun `the person learns what became of the complaint`() {
        val reporter = reporter()
        val good = reporter.say(ComplaintProblem.Slow, words = "x")
        assertEquals(ComplaintState.Accepted, reporter.complaintState.value[good])
        assertFalse("words belong to «Другое»", "words" in sent.last())
        postStatus = 400
        val refused = reporter.say(ComplaintProblem.Slow)
        assertEquals(ComplaintState.Refused, reporter.complaintState.value[refused])
        assertFalse(File(folder.root, "complaints.jsonl").exists())
    }

    /** The breaks of the hour probe of 2026-12-31; contract `complaint` schema 2 (c_m0ioo1n8ee). */
    @Test
    fun `the history of breaks goes with one complaint for a line of ours and survives a restart`() {
        online = false
        val eve = 1_798_733_733_000L
        val breaks = listOf(ComplaintBreak(eve, 80, BreakEnd.OtherServer), ComplaintBreak(eve - 4_380_000, 7, BreakEnd.CameBack))
        val first = reporter()
        val ids = first.sendBreaks(listOf(BreaksOfLine(TAG, "vless", breaks, 11, connected = true), BreaksOfLine("чужой", "vless", breaks, 1, connected = false)))
        assertEquals(ComplaintState.Waiting, first.complaintState.value[ids.single()])
        online = true
        reporter().flush()
        val record = sent.single()
        assertEquals("2", record.getValue("schema").jsonPrimitive.content)
        assertEquals("losing", record.getValue("problem").jsonPrimitive.content)
        assertEquals("11", record.getValue("short_30d").jsonPrimitive.content)
        assertEquals("""[{"at":"2026-12-31T16:15:33Z","s":80,"end":"other_server"},{"at":"2026-12-31T15:02:33Z","s":7,"end":"back"}]""", record.getValue("breaks").toString())
        assertEquals("a complaint without the history keeps its form", "1", reporter().let { it.say(ComplaintProblem.Slow); sent.last().getValue("schema").jsonPrimitive.content })
        assertFalse("breaks" in sent.last())
    }

    @Test
    fun `the marks are asked no more than needed`() {
        val reporter = reporter()
        reporter.askLineMarks()
        assertEquals(listOf(LineMark.Loses), reporter.lineState(TAG, "vless")?.marks)
        reporter.askLineMarks()
        assertEquals("the copy is fresh", listOf<String?>(null), asked)
        now += 16 * 60_000L
        lines = 304
        reporter.askLineMarks()
        assertEquals(listOf(null, "W/a1"), asked)
        assertEquals(now, reporter.lineState(TAG, "vless")?.checkedAtMillis)
        now += 16 * 60_000L
        lines = 404
        reporter.askLineMarks()
        now += 2 * 60_000L
        reporter.askLineMarks()
        assertEquals("a service without the address is not asked every minute", 3, asked.size)
        assertNotNull(reporter.lineState(TAG, "vless"))
    }

    @Test
    fun `what is closed straight goes through the VPN and the way is remembered`() {
        closed = true
        vpn = true
        val reporter = reporter()
        val id = reporter.say(ComplaintProblem.Slow)
        assertEquals(ComplaintState.Accepted, reporter.complaintState.value[id])
        assertEquals("the record says its own way", "tunnel", sent.single().getValue("sent_via").jsonPrimitive.content)
        ways.clear()
        reporter.askLineMarks()
        assertNotNull(reporter.lineState(TAG, "vless"))
        assertTrue("the marks came with the race of the complaint", ways.isEmpty())
        now += 16 * 60_000L
        reporter.askLineMarks()
        assertEquals("the closed road is not walked first again", "tunnel", ways.first())
    }

    @Test
    fun `a waiting complaint goes when a network comes, and the marks of the last run are still there`() {
        reporter().askLineMarks()
        online = false
        val reporter = reporter()
        assertNull(reporter.lineState(TAG, "vless"))
        reporter.restoreMarks()
        assertEquals(listOf(LineMark.Loses), reporter.lineState(TAG, "vless")?.marks)
        val id = checkNotNull(reporter.say(ComplaintProblem.NotWorking))
        assertEquals(ComplaintState.Waiting, reporter.complaintState.value[id])
        online = true
        now += 60_000L
        reporter.onNetwork()
        assertEquals(ComplaintState.Accepted, reporter.complaintState.value[id])
        assertFalse(File(folder.root, "complaints.jsonl").exists())
    }

    private companion object {
        const val TAG = "Riga"

        /** What the subscription's header carries: base64url of the deflated map (contract of `zapret-server-ids`). */
        val HEADER: String = ByteArrayOutputStream().also { out ->
            java.util.zip.DeflaterOutputStream(out).use { it.write("""{"Riga": {"server_id": "gafam", "product": "vless"}}""".toByteArray()) }
        }.let { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }
    }
}
