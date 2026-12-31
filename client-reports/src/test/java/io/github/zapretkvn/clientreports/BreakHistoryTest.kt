package io.github.zapretkvn.clientreports

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The person's own history of breaks. The breaks are those of the hour probe of 2026-12-31 (80 s at 19:15:33, 7 s, 12 s); the same cases as Windows `BreakHistoryTests`. */
class BreakHistoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val zone = ZoneId.of("Europe/Moscow")
    private val eve = LocalDateTime.of(2026, 12, 31, 19, 15, 33).atZone(zone).toInstant().toEpochMilli()
    private val day = 24 * 60 * 60_000L

    @Test
    fun `what the core saw and the app left is one break and survives a restart`() {
        val file = File(temp.root, "a/breaks.json")
        val h = BreakHistory(file) { zone }
        h.add(LineBreak(eve, 78.0, "Playge", BreakEnd.Unknown))
        h.add(LineBreak(eve + 4_000, 76.0, "Playge", BreakEnd.OtherServer, "Playfindep"))
        h.add(LineBreak(eve - 3_600_000, 7.0, "Playge", BreakEnd.CameBack))
        h.add(LineBreak(eve, 4.9, "Playge", BreakEnd.CameBack))
        h.add(LineBreak(eve, 12.0, "Hipolyak", BreakEnd.CameBack))
        val again = BreakHistory(file) { zone }.since(eve - 7 * day)
        assertEquals(3, again.size)
        val left = again.single { it.end == BreakEnd.OtherServer }
        assertEquals(LineBreak(eve, 80.0, "Playge", BreakEnd.OtherServer, "Playfindep"), left)
        assertEquals("Перешли на «Playfindep»", BreakWords.end(left))
        assertEquals("31.12, 19:15", BreakWords.moment(left.atMillis, zone))
        assertEquals(2, h.since(eve - 7 * day, "Playge").size)
    }

    @Test
    fun `thirty days are kept and short pauses are a number`() {
        val file = File(temp.root, "breaks.json")
        val h = BreakHistory(file) { zone }
        h.add(LineBreak(eve - 30 * day, 9.0, "Playge", BreakEnd.CameBack))
        h.addDay(eve - 30 * day, 5, 100.0, "Playge")
        h.add(LineBreak(eve - 29 * day, 9.0, "Playge", BreakEnd.CameBack))
        h.addDay(eve, 2, 60.0, "Playge")
        h.addDay(eve, 1, 60.0, "Hipolyak")
        assertEquals(1, h.since(0).size)
        assertEquals(3, h.shortSince(eve - 29 * day))
        assertEquals(listOf(2, 1, 0), listOf("Playge", "Hipolyak", "Playfindep").map { BreakHistory(file) { zone }.shortOf(eve - 29 * day, it) })
        // the form of 0.8.0 to 0.8.2: nobody knows whose the pauses were
        file.writeText("""{"v":1,"breaks":[],"days":{"2026-12-31":{"short":11,"watched":9000.0}}}""")
        assertEquals(11, BreakHistory(file) { zone }.shortSince(eve - 29 * day))
        assertNull(BreakHistory(file) { zone }.shortOf(eve - 29 * day, "Playge"))
        file.writeText("{spoilt")
        assertTrue(BreakHistory(file) { zone }.since(0).isEmpty())
    }

    @Test
    fun `the network of the person is named only with a proof`() {
        val each = LinePauses.parse("""{"a":{"watched":180,"steps":[1,1,1,0],"longest":12500,"each":[{"from":1798733733000,"long":12500,"beside":-1},{"from":1798733833000,"long":6900,"broken":true},{"from":1,"long":7000}]}}""").getValue("a").each
        assertEquals(listOf(BreakEnd.OwnNetwork, BreakEnd.Unknown, BreakEnd.CameBack), each.map { it.end })
        assertEquals("80 с, 4 мин, 2 ч", listOf(80.0, 240.0, 7200.0).joinToString { BreakWords.length(it) })
        assertEquals("1 обрыв, 4 обрыва, 11 обрывов, 21 обрыв", listOf(1, 4, 11, 21).joinToString { BreakWords.times(it) })
    }

    /** The agreed form of 2026-12-31 21:23; a word this app does not know says nothing. */
    @Test
    fun `the quality of a line is told by people and an old one is not told`() {
        fun of(text: String) = LineQuality.of(Json.parseToJsonElement(text))
        val q = of("""{"level":"fair","breaks_h":1.4,"people_pct":7,"people_h":24,"delay_ms":48,"loss_pct":0.2,"speed_mbit":310,"video":"good","at":1798743000}""")!!
        assertEquals("За сутки обрыв был=у 7 из 100; Задержка=48 мс; Потери=0,2 %; Скорость сервера=310 Мбит/с; Видео=идёт без остановок", BreakWords.rows(q).joinToString("; ") { (name, value) -> "$name=$value" })
        assertTrue(q.fresh(1798743000_000 + 60 * 60_000))
        assertFalse(q.fresh(1798743000_000 + 60 * 60_000 + 1))
        assertEquals(1798743000_000, of("""{"level":"good","at":"2026-12-31T18:50:00Z"}""")!!.atMillis)
        listOf("""{"level":"fine","at":1798743000}""", """{"level":"good"}""", "7", "null").forEach { assertNull(it, of(it)) }
        assertEquals("", of("""{"level":"good","at":1798743000,"video":"bad"}""")!!.video)
    }
}
