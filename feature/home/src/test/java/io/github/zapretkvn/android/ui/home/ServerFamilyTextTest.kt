package io.github.zapretkvn.android.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerFamilyTextTest {
    @Test
    fun `the family the core reports is shown as it is`() {
        assertEquals("к серверу по IPv6", serverFamilyText(6))
        assertEquals("к серверу по IPv4", serverFamilyText(4))
    }

    @Test
    fun `an unknown family is never shown as IPv4`() {
        assertNull(serverFamilyText(0))
        assertNull(serverFamilyText(-1))
        assertNull(serverFamilyText(5))
    }

    @Test
    fun `the family is re-read when traffic starts and every 16 MB, never by the clock`() {
        assertEquals(0, familyReadBucket(0))
        assertEquals(1, familyReadBucket(1))
        assertEquals(1, familyReadBucket((16L shl 20) - 1))
        assertEquals(2, familyReadBucket(16L shl 20))
    }
}
