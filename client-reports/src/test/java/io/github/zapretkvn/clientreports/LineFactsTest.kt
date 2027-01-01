package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reports v4 (owner order 2026-12-03 via the vpnbot coordinator; fields agreed with the vpnbot reports chat): key_fp,
 * ip_family, prev_report_id, core_err and the probes tunnel_c, tunnel_dns. Same shape as Windows `ReportsV4Tests`; off
 * until vpnbot's ingest admits them.
 */
class LineFactsTest {
    private val now = 1_800_000_000_000L
    private val app = AppIdentity("zapret-kvn", "0.6.89", "android")
    private val installId = "0123456789abcdef0123456789abcdef"

    @After
    fun restoreTheGate() {
        ReportChecks.v4Live = false
        ReportChecks.attemptLive = false
        ReportChecks.phaseLive = false
    }

    private fun failed(line: LineFacts, reportId: String = ClientReportContract.newReportId()) = AttemptRecord(
        "srv-1", "vless", ReportOutcome.Failed, "", "", 4_000, now - 5_000, "net.tok-1",
        reportId = reportId, carrier = "tcp", coreCode = "TARGET_NETWORK_TIMEOUT", line = line,
    )

    @Test
    fun theFingerprintIsTheAgreedFormula() {
        // The vector vpnbot and the Windows app check too.
        assertEquals("2b490e866ec4", KeyFingerprint.of("test"))
        assertEquals("", KeyFingerprint.of(""))
    }

    @Test
    fun theFieldsGoOutOnlyWhileVpnbotAdmitsThem() {
        val line = LineFacts("2b490e866ec4", "v6", ClientReportContract.newReportId(), "eof")
        assertFalse(ClientReportContract.isValid(failed(line)))
        ReportChecks.v4Live = true
        val record = failed(line)
        assertTrue(ClientReportContract.isValid(record))
        val sent = ((Json.parseToJsonElement(ClientReportJson.batch(installId, app, listOf(record), "direct")) as JsonObject)["reports"] as JsonArray).single() as JsonObject
        assertEquals("2b490e866ec4", sent["key_fp"]!!.jsonPrimitive.content)
        assertEquals("v6", sent["ip_family"]!!.jsonPrimitive.content)
        assertEquals(line.prevReportId, sent["prev_report_id"]!!.jsonPrimitive.content)
        assertEquals("eof", sent["core_err"]!!.jsonPrimitive.content)
        assertFalse(ClientReportContract.isValid(failed(line.copy(coreErr = "broken"))))
        assertFalse(ClientReportContract.isValid(failed(line.copy(ipFamily = "4"))))
        assertFalse(ClientReportContract.isValid(failed(line.copy(keyFp = "XYZ"))))
        val self = ClientReportContract.newReportId()
        assertFalse(ClientReportContract.isValid(failed(line.copy(prevReportId = self), self)))
        // A queue line written while live survives where the fields are off: the fields go, the report stays.
        val queued = ClientReportJson.queueLine(record)
        assertEquals(line, ClientReportJson.parseQueueLine(queued)!!.line)
        ReportChecks.v4Live = false
        val back = ClientReportJson.parseQueueLine(queued)
        assertNotNull(back)
        assertTrue(back!!.line.isEmpty)
        assertFalse(ReportChecks.TUNNEL_C in ReportChecks.PROBES)
        ReportChecks.v4Live = true
        assertTrue(ReportChecks.TUNNEL_C in ReportChecks.PROBES && ReportChecks.TUNNEL_DNS in ReportChecks.PROBES)
        assertTrue(ReportChecks.isValid(ReportChecks.TUNNEL_C, ReportCheck("answered", 300, 0)))
        assertTrue(ReportChecks.isValid(ReportChecks.TUNNEL_DNS, ReportCheck("nxdomain", 40)))
        assertFalse(ReportChecks.isValid(ReportChecks.TUNNEL_DNS, ReportCheck("answered", 40, 5)))
    }

    @Test
    fun theNoticeGoesIntoSchema4ReportsWithItsStage() {
        ReportChecks.v4Live = true
        val record = failed(LineFacts(notice = FailureNotice.SERVER_SILENT, noticeStage = "handshake"))
        assertTrue(ClientReportContract.isValid(record))
        assertEquals(4, record.schema)
        val sent = ((Json.parseToJsonElement(ClientReportJson.batch(installId, app, listOf(record), "direct")) as JsonObject)["reports"] as JsonArray).single() as JsonObject
        assertEquals("4", sent["schema"]!!.jsonPrimitive.content)
        assertEquals("server_silent", sent["notice"]!!.jsonPrimitive.content)
        assertEquals("handshake", sent["notice_stage"]!!.jsonPrimitive.content)
        assertFalse(ClientReportContract.isValid(failed(LineFacts(notice = "blocked"))))
        assertFalse(ClientReportContract.isValid(failed(LineFacts(notice = FailureNotice.NONE, noticeStage = "connect"))))
        assertFalse(ClientReportContract.isValid(failed(LineFacts(noticeStage = "connect"))))
        assertEquals(LineFacts(notice = FailureNotice.SERVER_SILENT, noticeStage = "handshake"), ClientReportJson.parseQueueLine(ClientReportJson.queueLine(record))!!.line)
        ReportChecks.v4Live = false
        assertEquals(3, failed(LineFacts()).schema)
    }

    /** Schema 7 (intake 2026-12-30): the object `attempt`, every key optional, no word outside the contract, both ways through the queue. */
    @Test
    fun whatStoodAroundAnAttemptGoesAsSchema7() {
        ReportChecks.v4Live = true
        ReportChecks.phaseLive = true
        val around = AttemptBlock(AttemptBlock.FALLBACK, limitMs = 20_000, networkAgeMs = 4_200, screenOn = false, tunnelLine = AttemptBlock.SAME)
        val record = failed(LineFacts("2b490e866ec4", "v4", phase = LineFacts.START, attempt = around))
        assertFalse("not before the intake takes it", ClientReportContract.isValid(record))
        ReportChecks.attemptLive = true
        assertTrue(ClientReportContract.isValid(record))
        assertEquals(6, record.copy(line = record.line.copy(attempt = AttemptBlock.EMPTY)).schema)
        val back = ClientReportJson.parseQueueLine(ClientReportJson.queueLine(record))!!
        assertEquals(around, back.line.attempt)
        val sent = ((Json.parseToJsonElement(ClientReportJson.batch(installId, app, listOf(back), "direct")) as JsonObject)["reports"] as JsonArray).single() as JsonObject
        assertEquals("7", sent["schema"]!!.jsonPrimitive.content)
        assertEquals("""{"trigger":"fallback","limit_ms":20000,"network_age_ms":4200,"screen":"off","tunnel_line":"same"}""", sent["attempt"].toString())
        for (bad in listOf(AttemptBlock("later"), AttemptBlock(limitMs = 600_001), AttemptBlock(networkAgeMs = 86_400_001), AttemptBlock(tunnelLine = "mine"))) {
            assertFalse(bad.toString(), ClientReportContract.isValid(record.copy(line = record.line.copy(attempt = bad))))
        }
        val over = record.copy(line = record.line.copy(attempt = around.copy(tunOpen = true)))
        assertFalse("not before the intake takes it", ClientReportContract.isValid(over))
        ReportChecks.tunOpenLive = true
        assertTrue(ClientReportContract.isValid(over))
        assertEquals("true", over.line.attempt.json()["tun_open"].toString())
        assertEquals(8 to 7, over.schema to record.schema)
        assertEquals(true, ClientReportJson.parseQueueLine(ClientReportJson.queueLine(over))!!.line.attempt.tunOpen)
        ReportChecks.tunOpenLive = false
        assertEquals(null, ClientReportJson.parseQueueLine(ClientReportJson.queueLine(over))!!.line.attempt.tunOpen)
        ReportChecks.attemptLive = false
        assertEquals(LineFacts("2b490e866ec4", "v4", phase = LineFacts.START), ClientReportJson.parseQueueLine(ClientReportJson.queueLine(record))!!.line)
    }

    /** Schema 9 (intake 2027-01-01): the steps of the first connection. The line of the core: the numbers of a real VLESS ws line on the emulator (2027-01-01), a second socket added, and an old connection. */
    @Test
    fun theStepsOfTheEntryGoAsSchema9OnlyWhileTheIntakeTakesThem() {
        ReportChecks.v4Live = true
        ReportChecks.phaseLive = true
        ReportChecks.attemptLive = true
        val steps = EntrySteps.ofCore("2 0 1229 1937 1419 1427", "firefox")
        assertEquals(EntrySteps(2, false, 1229, 1937, 1419, 1427, "firefox"), steps)
        assertEquals(EntrySteps.REUSED, EntrySteps.ofCore("0 1 -1 -1 -1 -1", "firefox"))
        assertEquals("a silent entry", EntrySteps(3, false), EntrySteps.ofCore("3 0 -1 -1 -1 -1", "chrome"))
        for (nothing in listOf("", "0 0 -1 -1 -1 -1", "1 2", "a b c d e f")) assertEquals(nothing, EntrySteps.NONE, EntrySteps.ofCore(nothing, "chrome"))
        assertEquals(EntrySteps(20, false, 600_000, 65_535, null, null, "other"), EntrySteps.ofCore("35 0 700000 90000 -1 -1", "other"))
        assertEquals(listOf("", "chrome", "firefox", "random", "other", "safari"), listOf("", "Chrome", "hellofirefox_120", "randomized", "360", "hellosafari_auto").map(EntrySteps::kindOf))

        val record = failed(LineFacts("2b490e866ec4", "v4", phase = LineFacts.START, attempt = AttemptBlock("user", entryAnswerMs = 1419, steps = steps)))
        assertFalse("not before the intake takes it", ClientReportContract.isValid(record))
        ReportChecks.entryStepsLive = true
        assertTrue(ClientReportContract.isValid(record))
        assertEquals(9, record.schema)
        assertEquals(steps, ClientReportJson.parseQueueLine(ClientReportJson.queueLine(record))!!.line.attempt.steps)
        assertEquals(
            """{"trigger":"user","entry_answer_ms":1419,"dials":2,"reused":false,"tcp_open_ms":1229,"hello_bytes":1937,"tls_first_ms":1419,"tls_done_ms":1427,"hello_kind":"firefox"}""",
            record.line.attempt.json().toString(),
        )
        for (bad in listOf(EntrySteps(0), EntrySteps(21), EntrySteps(helloBytes = 0), EntrySteps(helloKind = "go"), EntrySteps(reused = true, tcpOpenMs = 5), EntrySteps(tlsFirstMs = 600_001))) {
            assertFalse(bad.toString(), ClientReportContract.isValid(record.copy(line = record.line.copy(attempt = AttemptBlock(steps = bad)))))
        }
        ReportChecks.entryStepsLive = false
        assertEquals(EntrySteps.NONE, ClientReportJson.parseQueueLine(ClientReportJson.queueLine(record))!!.line.attempt.steps)
        ReportChecks.attemptLive = false
    }

    /** Schema 6 (intake 2026-12-23): the rules the intake wrote down, both ways through the queue; same cases as Windows. */
    @Test
    fun thePhaseGoesAsSchema6OnlyWhileTheIntakeTakesIt() {
        ReportChecks.v4Live = true
        val died = failed(LineFacts("2b490e866ec4", "v4", phase = LineFacts.RUNNING))
        assertFalse(ClientReportContract.isValid(died))
        assertEquals(4, failed(LineFacts("2b490e866ec4", "v4")).schema)
        ReportChecks.phaseLive = true
        assertTrue(ClientReportContract.isValid(died))
        assertFalse(ClientReportContract.isValid(died.copy(outcome = ReportOutcome.Connected)))
        assertFalse(ClientReportContract.isValid(died.copy(outcome = ReportOutcome.Cancelled)))
        assertTrue(ClientReportContract.isValid(died.copy(outcome = ReportOutcome.Connected, line = died.line.copy(phase = LineFacts.START))))
        assertFalse(ClientReportContract.isValid(failed(LineFacts(phase = "later"))))
        val queued = ClientReportJson.queueLine(died)
        val back = ClientReportJson.parseQueueLine(queued)!!
        assertEquals(LineFacts.RUNNING, back.line.phase)
        val sent = ((Json.parseToJsonElement(ClientReportJson.batch(installId, app, listOf(back), "direct")) as JsonObject)["reports"] as JsonArray).single() as JsonObject
        assertEquals("6", sent["schema"]!!.jsonPrimitive.content)
        assertEquals("running", sent["phase"]!!.jsonPrimitive.content)
        // Read where the field is off: it goes, the other facts of the line stay.
        ReportChecks.phaseLive = false
        val older = ClientReportJson.parseQueueLine(queued)!!
        assertEquals(LineFacts("2b490e866ec4", "v4"), older.line)
        assertEquals(4, older.schema)
    }

    @Test
    fun theNextLineAfterAFailureNamesItWithinTwoMinutes() {
        val link = PrevLink()
        assertEquals("", link.follow("a|", 1_000, failedId = "f1"))
        assertEquals("", link.follow("a|", 5_000))                        // the same line is no control
        assertEquals("f1", link.follow("b|", 9_000))                      // another line within the window
        assertEquals("", link.follow("b|", 1_000 + PrevLink.WINDOW_MILLIS + 1))
        assertEquals("f1", link.follow("c|", 20_000, failedId = "f2"))    // a failure follows the one before and becomes the latest
        assertEquals("f2", link.follow("a|", 25_000))
    }

    /** Schema 11 (agreed with the intake 2027-01-01): the way from the press to the first data. */
    @Test
    fun theWayOfAStartGoesAsSchema11OnlyWhileTheIntakeTakesIt() {
        ReportChecks.v4Live = true
        ReportChecks.phaseLive = true
        ReportChecks.attemptLive = true
        val start = StartFacts(pressMs = 640, dnsWay = StartFacts.NODE, repeat = 0, fresh = 1, freshMs = 3_502, freshWon = true)
        val record = failed(LineFacts("2b490e866ec4", "v4", phase = LineFacts.START, attempt = AttemptBlock("user", start = start)))
        assertFalse("not before the intake takes it", ClientReportContract.isValid(record))
        ReportChecks.startFactsLive = true
        assertTrue(ClientReportContract.isValid(record))
        assertEquals(11, record.schema)
        assertEquals(start, ClientReportJson.parseQueueLine(ClientReportJson.queueLine(record))!!.line.attempt.start)
        assertEquals("""{"trigger":"user","press_ms":640,"dns_way":"node","repeat":0,"fresh":1,"fresh_ms":3502,"fresh_won":true}""", record.line.attempt.json().toString())
        for (bad in listOf(StartFacts(pressMs = -1), StartFacts(dnsWay = "automatic"), StartFacts(repeat = 10), StartFacts(freshMs = 600_001))) {
            assertFalse(bad.toString(), ClientReportContract.isValid(record.copy(line = record.line.copy(attempt = AttemptBlock(start = bad)))))
        }
        ReportChecks.startFactsLive = false
        ReportChecks.attemptLive = false
    }
}
