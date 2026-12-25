package io.github.zapretkvn.android.clientreports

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
        directConnection = ::Intake, tunnelConnection = { null }, networkKey = { null }, log = {}, now = { now }, enabled = true, keyOf = { tag -> if (tag == TAG) "0123456789ab" else "" },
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

    private companion object {
        const val TAG = "Riga"

        /** What the subscription's header carries: base64url of the deflated map (contract of `zapret-server-ids`). */
        val HEADER: String = ByteArrayOutputStream().also { out ->
            java.util.zip.DeflaterOutputStream(out).use { it.write("""{"Riga": {"server_id": "gafam", "product": "vless"}}""".toByteArray()) }
        }.let { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }
    }
}
