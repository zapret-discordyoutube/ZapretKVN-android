package io.github.zapretkvn.android.engines.failover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FullHintTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val hour = 3_600_000L

    @Test
    fun askedOnceACaseAndOnceADay() {
        val file = folder.root.resolve("full.txt")
        val hint = FullHint(file)
        val evening = 1_798_740_000_000L
        assertTrue(hint.mayAsk("a", 100, evening))
        hint.show(FullHint.Offer("a", 100, "b"), evening)
        assertFalse("while it is on the screen", hint.mayAsk("a", 100, evening))
        hint.answered()
        assertFalse("the same case", hint.mayAsk("a", 100, evening + 30 * hour))
        assertFalse("another server the same day", hint.mayAsk("c", 200, evening + 3 * hour))
        assertFalse("a new start of the app", FullHint(file).mayAsk("c", 200, evening + 3 * hour))
        assertTrue("the next evening", FullHint(file).mayAsk("a", 300, evening + 24 * hour))
    }

    @Test
    fun itGoesWithItsCaseOrItsLine() {
        val hint = FullHint(folder.root.resolve("full.txt"))
        hint.show(FullHint.Offer("a", 100, "b"), 1)
        hint.settle("a", 100)
        assertEquals("b", hint.offer.value?.to)
        hint.settle("a", 0)
        assertEquals(null, hint.offer.value)
        hint.show(FullHint.Offer("a", 100, "b"), 1)
        hint.settle("b", 100)
        assertEquals(null, hint.offer.value)
    }

    @Test
    fun theWordsOfTheOwner() {
        assertEquals("Сервер сейчас переполнен, скорость может быть низкой. Перейти на Hosilang (Финляндия)?", FullHint.text("Hosilang", "Финляндия"))
        assertEquals("Сервер сейчас переполнен, скорость может быть низкой. Перейти на Hosilang?", FullHint.text("Hosilang", null))
    }
}
