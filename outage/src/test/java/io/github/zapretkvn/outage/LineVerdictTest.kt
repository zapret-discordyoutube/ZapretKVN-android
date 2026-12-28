package io.github.zapretkvn.outage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Counters of real journals around an alarm of [SilentLine] (t = 0): how much came through the proxy in every window of about 5 s. The checks of the line
 * are taken for the worst case, every one fails after [CHECK_MILLIS]: that is how a full or lossy line behaves.
 */
class LineVerdictTest {
    private val pieces = Json.parseToJsonElement(javaClass.getResource("/line_verdict_cases.json")!!.readText()).jsonArray.map { it.jsonObject }
    private val JsonObject.name get() = getValue("name").jsonPrimitive.content
    private fun JsonObject.windows() = getValue("windows").jsonArray.map { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.long }

    /** The verdict and when it fell, in ms after the alarm. */
    private fun judge(piece: JsonObject, early: Boolean = true, checkMillis: Long = CHECK_MILLIS): Pair<LineVerdict.Answer, Long> {
        val rule = LineVerdict()
        var total = 0L
        val samples = ArrayDeque(piece.windows())
        fun feed(until: Long) {
            while (samples.isNotEmpty() && samples.first().first <= until) samples.removeFirst().let { (t, down) -> total += down; rule.onSample(total, BASE + t) }
        }
        feed(0)
        rule.checkBegins(BASE)
        var now = 0L
        while (true) {
            now += checkMillis
            feed(now)
            val answer = rule.afterFailedCheck(BASE + now, early)
            if (answer != LineVerdict.Answer.AskAgain) return answer to now
            now = samples.firstOrNull()?.first ?: (now + LineVerdict.SAMPLE_WAIT_MILLIS) // the next sample
        }
    }

    @Test
    fun aPauseThatEndsByItselfIsNoDeadLine() {
        val paused = pieces.filter { it.name.startsWith("back-in-") }
        assertTrue(paused.size >= 6)
        // Two of the pieces bring only some hundred bytes at first; the line stays in question then, and is not called dead before the data comes.
        val wrong = paused.filter { judge(it).first == LineVerdict.Answer.Dead && judge(it).second < it.getValue("backAfterMs").jsonPrimitive.long + LineVerdict.EARLY_SILENCE_MILLIS }
        assertTrue(wrong.joinToString { "${it.name}: ${judge(it)}" }, wrong.isEmpty())
        assertTrue(paused.count { judge(it).first == LineVerdict.Answer.Carries } >= 5)
    }

    @Test
    fun aLineThatStaysSilentIsStillLeftWithinHalfAMinute() {
        val dead = pieces.filter { it.name.startsWith("dead-") }
        assertTrue(dead.size >= 4)
        for (piece in dead) judge(piece).let { (answer, at) ->
            assertEquals(piece.name, LineVerdict.Answer.Dead, answer)
            assertTrue("${piece.name}: $at", at <= 30_000)
        }
    }

    /** The same minutes for a complaint of the core or the older signs: one failed check is enough, unless data comes. */
    @Test
    fun onlyAnEarlyAlarmAsksAgain() {
        for (piece in pieces.filter { it.name.startsWith("dead-") }) assertEquals(piece.name, LineVerdict.Answer.Dead to CHECK_MILLIS, judge(piece, early = false))
        for (piece in pieces.filter { it.name.startsWith("back-in-8s") }) assertEquals(piece.name, LineVerdict.Answer.Carries, judge(piece, early = false, checkMillis = 12_000).first)
    }

    /** An old download says nothing about new requests (owner's phone, 2026-12-27 13:32: 0.2 MB/s and no page opened). */
    @Test
    fun besideADownloadOnlyANewAnswerProvesTheLine() {
        val rule = LineVerdict()
        assertEquals(LineVerdict.Answer.Carries, rule.afterFailedCheckBesideDownload(BASE + 12_000, BASE, newAnswered = true))
        rule.checkBegins(BASE)
        assertEquals("one check is never enough", LineVerdict.Answer.AskAgain, rule.afterFailedCheckBesideDownload(BASE + 27_000, BASE, newAnswered = false))
        assertEquals(LineVerdict.Answer.Dead, rule.afterFailedCheckBesideDownload(BASE + 33_000, BASE, newAnswered = false))
        rule.checkBegins(BASE)
        repeat(3) { assertEquals(LineVerdict.Answer.AskAgain, rule.afterFailedCheckBesideDownload(BASE + 5_000 + it, BASE, newAnswered = false)) }
    }

    @Test
    fun withoutFreshSamplesTheCheckDecides() {
        val rule = LineVerdict()
        rule.checkBegins(BASE)
        assertEquals(LineVerdict.Answer.Dead, rule.afterFailedCheck(BASE + CHECK_MILLIS, early = false))
        rule.checkBegins(BASE)
        assertEquals(LineVerdict.Answer.AskAgain, rule.afterFailedCheck(BASE + CHECK_MILLIS, early = true))
        rule.onSample(0, BASE)
        assertEquals(LineVerdict.Answer.Dead, rule.afterFailedCheck(BASE + 20_000, early = true))
    }

    private companion object {
        const val BASE = 1_000_000L
        const val CHECK_MILLIS = 8_000L
    }
}
