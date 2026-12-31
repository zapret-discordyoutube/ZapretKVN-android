package io.github.zapretkvn.android.engines.failover

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The word "drops" of the service about a line: one question for every time it appears. */
class DropsHintTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `asked once and again only after the word was gone`() {
        val file = File(temp.root, "a/told.txt")
        val bad = mutableSetOf("🇩🇪 Playge · Rumax")
        val hint = DropsHint(file) { it in bad }
        assertTrue(hint.shows("🇩🇪 Playge · Rumax"))
        assertFalse(hint.shows("🇫🇮 Playfindep") || hint.shows(null))
        hint.answered("🇩🇪 Playge · Rumax")
        assertEquals(1, hint.answers.value)
        assertFalse(hint.shows("🇩🇪 Playge · Rumax"))
        assertFalse("after a restart of the app", DropsHint(file) { it in bad }.shows("🇩🇪 Playge · Rumax"))
        bad.clear()
        assertFalse(hint.shows("🇩🇪 Playge · Rumax"))
        bad += "🇩🇪 Playge · Rumax"
        assertTrue("a new trouble", hint.shows("🇩🇪 Playge · Rumax"))
    }
}
