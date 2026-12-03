package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The exact contract vpnbot sends (the same cases as Windows `RowCapsTests`). */
class RowCapsHeaderTest {
    @Test
    fun `the header of the contract gives the rows that carry IPv6`() {
        assertEquals(setOf("srv-1", "srv-3"), RowCapsHeader.parse("srv-1=v4,v6; srv-2=v4; srv-3=v6,v4"))
        assertEquals(setOf("a"), RowCapsHeader.parse(" a = ipv4 , IPv6 ;b=ipv4"))
        assertTrue(RowCapsHeader.parse(null).isEmpty())
        assertTrue(RowCapsHeader.parse("").isEmpty())
        assertEquals(setOf("ok"), RowCapsHeader.parse("=v6; broken; ok=v6; x=v7"))
    }
}
