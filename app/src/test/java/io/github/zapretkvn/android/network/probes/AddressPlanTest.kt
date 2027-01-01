package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.network.BootstrapCacheEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class AddressPlanTest {
    private val hour = 60L * 60 * 1_000

    /** A young address costs no wait, an older one gives way to an answer that comes in time, without one the answer is waited for. */
    @Test
    fun theAddressIsTakenByItsAge() {
        assertEquals(AddressPlan.Remembered, AddressPlan.of(0))
        assertEquals(AddressPlan.Remembered, AddressPlan.of(hour))
        assertEquals(AddressPlan.AskBriefly(700), AddressPlan.of(hour + 1))
        assertEquals(AddressPlan.AskBriefly(700), AddressPlan.of(BootstrapCacheEntry.FRESH_MILLIS))
        assertEquals(AddressPlan.Ask, AddressPlan.of(BootstrapCacheEntry.FRESH_MILLIS + 1))
        assertEquals(AddressPlan.Ask, AddressPlan.of(null))
    }
}
