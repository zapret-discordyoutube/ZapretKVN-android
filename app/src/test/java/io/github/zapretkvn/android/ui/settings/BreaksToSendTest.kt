package io.github.zapretkvn.android.ui.settings

import io.github.zapretkvn.clientreports.BreakEnd
import io.github.zapretkvn.clientreports.BreakHistory
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.clientreports.LineBreak
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What «Отправить в поддержку» takes from the history; the breaks are those of the hour probe of 2026-12-31. The same cases as Windows. */
class BreaksToSendTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val eve = 1_798_733_733_000L
    private val hour = 3_600_000L

    @Test
    fun `only lines of ours that really broke, the worst first`() {
        val h = BreakHistory(File(temp.root, "breaks.json"))
        h.add(LineBreak(eve - 2 * hour, 5.4, "Hipolyak", BreakEnd.CameBack))
        h.add(LineBreak(eve - hour, 7.0, "Playge", BreakEnd.CameBack))
        h.add(LineBreak(eve, 80.0, "Playge", BreakEnd.OtherServer, "Playfindep"))
        h.add(LineBreak(eve - 3 * hour, 41.0, "Riga", BreakEnd.OwnNetwork))
        h.add(LineBreak(eve - 4 * hour, 9.0, "my own", BreakEnd.CameBack))
        h.addDay(eve, 3, 60.0, "Playge")
        val lines = breaksToSend(h, eve + 600_000, setOf("Playge")) { if (it == "my own") null else "naive" }
        assertEquals(listOf("Playge", "Hipolyak"), lines.map { it.tag })
        assertEquals(listOf(80, 7), lines[0].breaks.map { it.seconds })
        assertEquals(listOf(true, false), lines.map { it.connected })
        assertEquals(listOf<Int?>(3, 0), lines.map { it.shortPauses })
        assertTrue(breaksToSend(h, eve, emptySet()) { null }.isEmpty())
    }

    @Test
    fun `one answer for several complaints`() {
        fun title(vararg states: ComplaintState?) = breaksAnswer(states.toList()).title
        assertEquals("Отправляем…", title(ComplaintState.Accepted, ComplaintState.Sending))
        assertEquals("История отправлена", title(ComplaintState.Accepted, ComplaintState.Refused))
        assertEquals("Отправим, когда появится связь", title(ComplaintState.Accepted, ComplaintState.Waiting))
        assertEquals("Отправим, когда появится связь", title(null))
        assertEquals("Отправить не получилось", title(ComplaintState.Refused))
    }
}
