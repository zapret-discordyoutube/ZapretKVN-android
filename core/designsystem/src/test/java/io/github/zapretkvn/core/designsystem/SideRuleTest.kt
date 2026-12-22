package io.github.zapretkvn.core.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Widths in dp of the 360 dp phone of the owner's picture of 2026-12-22 (Home, 0.7.1). */
class SideRuleTest {
    /** The text column of the server card between the flag and the chevron. */
    private val card = 200

    @Test
    fun aLongPhraseGoesUnderTheServerName() {
        // «не отвечал 1 д назад · было 144 мс» beside «tigrosbeak-bebenothihi · Bebenothihi · v94»
        assertFalse(SideRule.fits(width = card, gap = 12, textMin = 92, textMax = 330, side = 226))
    }

    @Test
    fun aShortPairStaysInOneLine() {
        assertTrue(SideRule.fits(width = 296, gap = 12, textMin = 60, textMax = 80, side = 90))
        // the text wraps, but keeps more than half of the line
        assertTrue(SideRule.fits(width = 296, gap = 12, textMin = 80, textMax = 600, side = 90))
    }

    @Test
    fun aWordIsNeverBrokenForTheSideAndNothingBesideAlwaysFits() {
        assertFalse(SideRule.fits(width = 200, gap = 10, textMin = 130, textMax = 400, side = 70))
        assertTrue(SideRule.fits(width = 100, gap = 10, textMin = 300, textMax = 400, side = 0))
    }

    @Test
    fun tilesTakeAsManyColumnsAsTheirLongestWordAllows() {
        assertEquals(2, SideRule.columns(width = 328, gap = 8, tileMins = listOf(90, 106)))
        assertEquals(1, SideRule.columns(width = 328, gap = 8, tileMins = listOf(90, 180)))
        assertEquals(2, SideRule.columns(width = 328, gap = 8, tileMins = listOf(90, 120, 70)))
        assertEquals(1, SideRule.columns(width = 328, gap = 8, tileMins = emptyList()))
    }
}
