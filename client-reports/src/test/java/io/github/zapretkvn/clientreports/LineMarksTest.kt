package io.github.zapretkvn.clientreports

import java.io.File
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LineMarksTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val now = 1_798_200_000_000L

    /** The example of the contract, an unknown mark without a word, two marks in the order of the service and two lines that break the contract. */
    private val body = """{"v":1,"lines":[{"server_id":"vevol","product":"vless","marks":[]},
        {"server_id":"gafam","product":"naive","via":"3f9a0c21be","marks":["loses"]},
        {"server_id":"hipge","product":"vless","marks":["down","sleepy","loses"]},
        {"server_id":"Bad Id","product":"vless","marks":["down"]},{"product":"vless","marks":["down"]}]}"""

    private val good = ServerRef("vevol", "vless")
    private val relay = ServerRef("gafam", "naive", "3f9a0c21be")

    @Test
    fun `a line is found by its id product and entry and the marks keep the order of the service`() {
        val book = LineMarksBook()
        assertNull(book.stateOf(good, now))
        assertTrue(book.onReply(200, body, "W/a1", now))
        assertEquals(LineState(emptyList(), now), book.stateOf(good, now))
        assertEquals(listOf(LineMark.Loses), book.stateOf(relay, now)!!.marks)
        assertNull("the same server without the entry is another line", book.stateOf(ServerRef("gafam", "naive"), now))
        assertEquals(listOf(LineMark.Down, LineMark.Loses), book.stateOf(ServerRef("hipge", "vless"), now)!!.marks)
        assertNull("not named: nothing is written", book.stateOf(ServerRef("rusina", "vless"), now))
        assertEquals("W/a1", book.etag)
    }

    @Test
    fun `an unchanged answer moves the time of the check and silence takes the marks off after a day`() {
        val book = LineMarksBook()
        val minute = 60_000L
        book.onReply(200, body, "x", now)
        assertTrue(book.onReply(304, null, null, now + 20 * minute))
        assertEquals(now + 20 * minute, book.stateOf(relay, now + 25 * minute)!!.checkedAtMillis)
        assertFalse(book.onReply(null, null, null, now + 40 * minute))
        assertFalse("today's marks need no word about their time", book.stateOf(relay, now + 50 * minute)!!.old(now + 50 * minute))
        assertTrue(book.stateOf(relay, now + 51 * minute)!!.old(now + 51 * minute))
        assertNull(book.stateOf(relay, now + 20 * minute + 24 * 60 * minute + 1))
        assertEquals("the copy may come back with a 304", "x", book.etag)
        assertTrue(book.onReply(304, null, null, now + 60 * minute))
        assertNotNull(book.stateOf(relay, now + 60 * minute))
    }

    @Test
    fun `after a 503 nothing is shown and the next question asks for everything`() {
        val book = LineMarksBook()
        book.onReply(200, body, "x", now)
        assertTrue(book.onReply(503, null, null, now + 1))
        assertNull(book.stateOf(relay, now + 1))
        assertNull(book.etag)
        assertFalse("a stray 304 has nothing to confirm", book.onReply(304, null, null, now + 2))
        assertFalse(book.onReply(200, "<html>", "y", now + 3))
        assertFalse(book.onReply(200, """{"v":2,"lines":[]}""", "y", now + 4))
        assertNull(book.etag)
    }

    @Test
    fun `the words of the service come first and ours are the spare ones`() {
        val said = """{"v":1,"words":{"down":{"ru":"Не работает","en":"Not working"},"loses":{"ru":"Теряет данные","en":"x"},"busy":{"ru":"Перегружен","en":"Busy"},"slow":{"ru":" ","en":"Slow"}},
            "lines":[{"server_id":"gafam","product":"vless","marks":["loses","busy","slow","down","new"]}]}"""
        val marks = checkNotNull(LineMarksBook.parse(said)).values.single()
        assertEquals(listOf("Теряет данные", "Перегружен", "Замедлен", "Не работает"), marks.map { it.word })
        assertEquals(LineMark.Down, marks.last())
        assertEquals("an unknown trouble in «Мы уже знаем: …»", "перегружен", marks[1].known)
        assertEquals("not a word but a page", LineMark.Slow, LineMark.of("slow", "x".repeat(41)))
    }

    @Test
    fun `the marks outlive the program and a 503 does not come back from the disk`() {
        val file = File(folder.root, "line-marks.json")
        LineMarksBook(file).onReply(200, body, "W/a1", now)
        val next = LineMarksBook(file)
        assertTrue(next.restore())
        assertEquals(LineState(listOf(LineMark.Loses), now), next.stateOf(relay, now + 60_000))
        assertEquals("the service is asked only for a change", "W/a1", next.etag)
        next.onReply(304, null, null, now + 5)
        assertEquals(now + 5, LineMarksBook(file).also { it.restore() }.stateOf(relay, now + 60_000)!!.checkedAtMillis)
        next.onReply(503, null, null, now + 6)
        assertFalse(LineMarksBook(file).restore())
        file.writeText("{broken")
        assertFalse(LineMarksBook(file).restore())
    }

    /** The public copy as it was published on 2026-12-25 (`line-marks-copy.real.json`). */
    @Test
    fun `the real public copy is read and never beats the service itself`() {
        val text = checkNotNull(javaClass.getResource("/line-marks-copy.real.json")).readText()
        val (at, inner) = checkNotNull(LineMarksBook.readCopy(text))
        val lines = checkNotNull(LineMarksBook.parse(inner))
        assertTrue("${lines.size} lines", lines.size > 400)
        val (line, marks) = lines.entries.first { it.value.isNotEmpty() }
        val book = LineMarksBook()
        assertTrue(book.onCopy(text, at + 60_000))
        assertEquals(LineState(marks, at), book.stateOf(line, at + 60_000))
        assertNull("the copy has no ETag of the service", book.etag)
        assertFalse("the same copy again changes nothing", book.onCopy(text, at + 120_000))
        book.onReply(200, body, "x", at + 1)
        assertFalse("older than the answer of the service", book.onCopy(text, at + 2))
        assertFalse("yesterday's copy", LineMarksBook().onCopy(text, at + 24 * 3_600_000L + 1))
        assertNull("the entry page may answer with its HTML", LineMarksBook.readCopy("<!doctype html><html>"))
        assertNull(LineMarksBook.readCopy("""{"v":2,"at":"2026-12-25T16:15:22Z","gz":""}"""))
    }

    private fun complaint(problem: ComplaintProblem, resource: ComplaintResource? = null, words: String = "") = ComplaintRecord(
        reportId = "0123456789abcdef0123456789abcdef", line = relay, observedAtMillis = now, problem = problem, resource = resource, words = words,
        connected = true, pingMillis = 51, speedKbit = 4_200, networkType = "wifi", appVersion = "0.7.19",
    )

    @Test
    fun `the complaint has the fields of the contract and survives the queue file`() {
        val record = complaint(ComplaintProblem.Resource, ComplaintResource.Other, "сайт банка")
        val json = record.json("fedcba9876543210fedcba9876543210", "ZapretKVN", "android", "direct", 0)
        assertEquals(
            setOf(
                "kind", "schema", "install_id", "report_id", "app", "sent_via", "complained_at", "server_id", "product", "via",
                "problem", "resource", "words", "connected", "ping_ms", "speed_kbit", "network_type",
            ),
            json.keys,
        )
        assertEquals("other", json.getValue("resource").jsonPrimitive.content)
        assertEquals(record, ComplaintRecord.restore(record.stored()))
        val plain = complaint(ComplaintProblem.NotWorking).copy(pingMillis = null, speedKbit = null)
        assertEquals(plain, ComplaintRecord.restore(plain.stored()))
        val short = plain.json("f", "a", "android", "direct", 0).keys
        assertTrue(short.none { it in setOf("resource", "words", "ping_ms", "speed_kbit") })
        assertNull(ComplaintRecord.restore("{broken"))
    }

    @Test
    fun `a resource belongs to its problem and words to other`() {
        assertTrue(complaint(ComplaintProblem.Resource, ComplaintResource.Youtube).valid)
        assertFalse(complaint(ComplaintProblem.Resource).valid)
        assertFalse(complaint(ComplaintProblem.Slow, ComplaintResource.Youtube).valid)
        assertFalse(complaint(ComplaintProblem.Resource, ComplaintResource.Youtube, "x").valid)
        assertFalse(complaint(ComplaintProblem.Resource, ComplaintResource.Other, "a  b").valid)
    }

    private fun chars(vararg codes: Int) = String(codes, 0, codes.size)

    @Test
    fun `typed words become one clean line`() {
        val noBreakSpace = chars(0xA0)
        val bell = chars(0x07)
        assertEquals("сайт банка не открывается", ComplaintRecord.cleanWords("  сайт\n\tбанка   не${noBreakSpace}открывается$bell "))
        assertEquals("a composed emoji loses its joiner", chars(0x1F468, 0x1F469), ComplaintRecord.cleanWords(chars(0x1F468, 0x200D, 0x1F469)))
        assertEquals("", ComplaintRecord.cleanWords(chars(0x20, 0x0A, 0x200B, 0xFEFF)))
        assertEquals(100, ComplaintRecord.cleanWords("я".repeat(300)).length)
    }

    /** The live answer of reports.zapret.moe of 2026-12-26 01:46 MSK, cut to the leaving lines and three others. */
    @Test
    fun `a line on its way out keeps its marks and one nobody knows about has no state`() {
        val real = checkNotNull(javaClass.getResource("/lines-leaving.real.json")).readText()
        val book = LineMarksBook()
        val at = 1_798_239_960_000L
        assertTrue(book.onReply(200, real, "x", at))
        val leaving = LineMarksBook.parseLeaving(real)
        assertEquals(40, leaving.size)
        val states = leaving.keys.map { book.stateOf(it, at)!! }
        assertEquals(16, states.count { !it.known })
        assertEquals(16, states.count { it.marks.isNotEmpty() })
        assertEquals(6, states.count { it.leaving!!.dayAhead(at) == null })
        val fourth = book.stateOf(ServerRef("4uk", "awg"), at)!!.leaving!!
        assertEquals(1_798_675_200_000L, fourth.untilMillis)
        assertEquals("Скоро уйдёт" to "31.12", fourth.word to fourth.dayAhead(at))
        assertNull("the day has passed: it is not named", fourth.dayAhead(1_798_675_200_000L))
        assertEquals("other lines stay", 3, LineMarksBook.parse(real)!!.keys.count { book.stateOf(it, at)!!.leaving == null })
        book.onReply(503, null, null, at)
        assertNull(book.stateOf(ServerRef("4uk", "awg"), at))
    }

    @Test
    fun `a broken day or word does not spoil the mark`() {
        val said = """{"v":1,"lines":[],"leaving_words":{"ru":" "},"leaving":[{"server_id":"gafam","product":"vless","leaves_at":"soon"},{"server_id":"rusina","product":"vless","leaves_at":-5},{"product":"vless"},7]}"""
        assertEquals(setOf(LineLeaving("Скоро уйдёт", null)), LineMarksBook.parseLeaving(said).values.toSet())
        assertEquals(2, LineMarksBook.parseLeaving(said).size)
        assertTrue(LineMarksBook.parseLeaving(body).isEmpty())
    }
}
