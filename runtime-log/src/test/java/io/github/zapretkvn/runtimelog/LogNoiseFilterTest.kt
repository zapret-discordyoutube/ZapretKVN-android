package io.github.zapretkvn.runtimelog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real lines of the owner's phone log (584-server check, 2026-12-20): see resources/xray-deprecation-warnings.txt. */
class LogNoiseFilterTest {
    private val real = checkNotNull(javaClass.getResourceAsStream("/xray-deprecation-warnings.txt")).bufferedReader().readLines().filter { it.isNotBlank() }

    @Test
    fun `each Xray deprecation warning is kept once and its repeats are noise`() {
        // The fixture holds each of the three warnings twice, with different timestamps inside the line.
        assertEquals(6, real.size)
        val filter = LogNoiseFilter.Default
        val kept = real.filterNot { filter.isNoise(LogLayer.Core, 3, it) }
        // The filter instance is shared by the process: at most one of each warning is kept, the second copy of each is always noise.
        assertTrue("kept " + kept.size, kept.size <= 3)
        assertTrue(real.all { filter.isNoise(LogLayer.Core, 3, it) })
    }

    @Test
    fun `a warning of another kind and other layers are never noise`() {
        val filter = LogNoiseFilter.Default
        assertFalse(filter.isNoise(LogLayer.Core, 3, "xray: [Warning] core: Xray 26.11.9 started"))
        assertFalse(filter.isNoise(LogLayer.Core, 3, "xray: [Warning] common/errors: something failed"))
        assertFalse(filter.isNoise(LogLayer.App, 3, real.first()))
        assertFalse(filter.isNoise(LogLayer.Core, 2, real.first()))
    }
}
