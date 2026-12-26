package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `foreign_connected` record and how often it goes, the same as Windows `ForeignConnectedTests`. */
class ForeignConnectedTest {
    @Test
    fun `the record has exactly the contract's keys and no place for the server`() {
        val record = ForeignConnectedRecord("0123456789abcdef0123456789abcdef", "awg", 1_798_292_400_000, "0.7.31")
        assertTrue(record.valid)
        val json = record.json("fedcba9876543210fedcba9876543210", "zapret-kvn", "android", "tunnel", 0)
        assertEquals(listOf("app", "install_id", "kind", "observed_at", "protocol", "report_id", "schema", "sent_via"), json.keys.sorted())
        assertEquals("\"awg\"", json["protocol"].toString())
        // a name or an address in the place of the protocol is never a record
        for (wrong in listOf("", "nl.node.example", "203.0.113.7", "NL Amsterdam", "awg\n")) assertFalse(wrong, record.copy(protocol = wrong).valid)
    }

    @Test
    fun `once an hour per protocol and at once after a failure`() {
        val gate = ForeignConnectedGate()
        assertTrue(gate.take("awg", 1_000))
        assertFalse(gate.take("awg", 60_000))
        assertTrue(gate.take("vless", 60_000))
        gate.failed("awg")
        assertTrue(gate.take("awg", 61_000))
        assertFalse(gate.take("awg", 61_000 + ForeignConnectedGate.REPEAT_MILLIS - 1))
        assertTrue(gate.take("awg", 61_000 + ForeignConnectedGate.REPEAT_MILLIS))
        assertTrue("a clock set back does not silence it", gate.take("awg", 5_000))
    }
}
