package io.github.zapretkvn.outage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pieces of real journals (sites are numbers): the owner's phone on 2026-12-27 13:18, a server the app itself confirmed dead a little later, lines on which
 * no new connection was answered beside a download, slow answers, and ordinary minutes with a site or two that did not answer. windows = bytes that came
 * down for all until t; flows = every connection of the line opened in the piece with its final counts (the journal has no more, so an answer is taken for
 * immediate). Of the connections of 2026-12-27 only «lived 13.5-15.9 s, sent 2-3 KB» is known. alarms = when, and whether something still came through.
 */
class SilentLineTest {
    private val pieces = Json.parseToJsonElement(javaClass.getResource("/silent_line_cases.json")!!.readText()).jsonArray.map { it.jsonObject }

    private fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.long
    private val JsonObject.name get() = getValue("name").jsonPrimitive.content

    private fun told(piece: JsonObject, more: (Long) -> List<SilentLine.Flow> = { emptyList() }): List<Pair<Long, Boolean>> {
        val rule = SilentLine()
        var total = 1L
        var before = Long.MIN_VALUE
        return piece.getValue("windows").jsonArray.map { it.jsonObject }.mapNotNull { window ->
            val now = window.number("t")
            total += window.number("down")
            val opened = piece.getValue("flows").jsonArray.map { it.jsonObject }.mapIndexedNotNull { index, flow ->
                val end = flow.number("end")
                if (flow.number("start") > now || end <= before) return@mapIndexedNotNull null
                SilentLine.Flow(
                    "f$index", "site ${flow.number("site")}", BASE + flow.number("start"), if (end <= now) BASE + end else 0L, flow.number("up"), flow.number("down"),
                )
            }
            before = now
            rule.observe(opened + SilentLine.Flow("the rest", "site 0", 0L, 0L, 10_000, total) + more(now), BASE + now)?.let { now to it.lineCarries }
        }
    }

    @Test
    fun everyPieceOfARealJournalIsJudgedAsWritten() {
        assertTrue(pieces.size >= 10)
        val wrong = pieces.mapNotNull { piece ->
            val expected = piece.getValue("alarms").jsonArray.map { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.boolean }
            told(piece).takeIf { it != expected }?.let { "${piece.name}: expected $expected, told $it" }
        }
        assertTrue(wrong.joinToString("; "), wrong.isEmpty())
    }

    @Test
    fun theSilenceOfTheOwnersPhoneIsNoticedWithinTenSeconds() {
        val piece = pieces.first { it.name == "owner-2026-12-27" }
        val lastByte = piece.getValue("windows").jsonArray.map { it.jsonObject }.last { it.number("down") > 0 }.number("t")
        assertTrue(told(piece).first().first - lastByte <= 10_000)
    }

    /** The same minutes with a page that is answered at once: slow or dead sites, not the line. */
    @Test
    fun anAnsweredNewConnectionKeepsTheLine() {
        for (piece in pieces) assertEquals(piece.name, emptyList<Any>(), told(piece) { now -> listOf(SilentLine.Flow("page $now", "site 99", BASE + now, 0L, 500, 3_000)) })
    }

    private companion object {
        const val BASE = 1_000_000L
    }
}
