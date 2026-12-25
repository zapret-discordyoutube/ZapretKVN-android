package io.github.zapretkvn.clientreports

import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LineMarksTest {
    private val now = 1_798_200_000_000L

    /** The example of the contract, an unknown mark, two marks in the wrong order and two lines that break the contract. */
    private val body = """{"v":1,"lines":[{"server_id":"vevol","product":"vless","marks":[]},
        {"server_id":"gafam","product":"naive","via":"3f9a0c21be","marks":["loses"]},
        {"server_id":"hipge","product":"vless","marks":["loses","sleepy","down"]},
        {"server_id":"Bad Id","product":"vless","marks":["down"]},{"product":"vless","marks":["down"]}]}"""

    private val good = ServerRef("vevol", "vless")
    private val relay = ServerRef("gafam", "naive", "3f9a0c21be")

    @Test
    fun `a line is found by its id product and entry and the worst mark is first`() {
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
    fun `an unchanged answer moves the time of the check and silence takes the marks off after half an hour`() {
        val book = LineMarksBook()
        val minute = 60_000L
        book.onReply(200, body, "x", now)
        assertTrue(book.onReply(304, null, null, now + 20 * minute))
        assertEquals(now + 20 * minute, book.stateOf(relay, now + 25 * minute)!!.checkedAtMillis)
        assertFalse(book.onReply(null, null, null, now + 40 * minute))
        assertNotNull(book.stateOf(relay, now + 50 * minute))
        assertNull(book.stateOf(relay, now + 51 * minute))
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
}
