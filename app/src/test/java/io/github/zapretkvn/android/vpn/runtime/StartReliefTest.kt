package io.github.zapretkvn.android.vpn.runtime

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The times of the field: a good first attempt carries by 1.2 s (half) or 4.3 s (90 of 100), a hanging one is silent to the end. */
@OptIn(ExperimentalCoroutinesApi::class)
class StartReliefTest {
    private fun opened(carriesAt: Long, from: Long = 0): Pair<StartRelief, List<Long>> {
        val at = ArrayList<Long>()
        lateinit var relief: StartRelief
        runTest {
            relief = StartRelief(from) { currentTime }
            relief.run(carries = { currentTime >= carriesAt }) { at += currentTime }
        }
        return relief to at
    }

    @Test
    fun aGoodStartIsLeftAlone() {
        val (relief, at) = opened(carriesAt = 1_200)
        assertEquals(emptyList<Long>(), at)
        assertEquals(0, relief.times)
        assertNull(relief.firstMillis)
    }

    @Test
    fun aSilentStartIsOpenedAnewThreeTimesAndNoMore() {
        val (relief, at) = opened(carriesAt = Long.MAX_VALUE)
        assertEquals(listOf(3_000L, 6_000L, 10_000L), at)
        assertEquals(3, relief.times)
        assertEquals(3_000L, relief.firstMillis)
    }

    @Test
    fun whatCarriesAfterTheFirstTimeIsNotTouchedAgain() {
        val (relief, at) = opened(carriesAt = 4_200)
        assertEquals(listOf(3_000L), at)
        assertEquals(1, relief.times)
    }
}
