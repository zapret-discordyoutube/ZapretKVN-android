package io.github.zapretkvn.android.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanDevicesTest {
    @Test
    fun `two answers of the core become one list, the live first`() {
        val login = """[{"ip":"192.168.1.50","active":0,"last":1000,"up":1,"down":2},{"ip":"192.168.1.61","active":2,"last":5000,"up":1,"down":2}]"""
        val open = """[{"ip":"192.168.1.50","active":0,"last":4000,"up":1,"down":2}]"""
        val devices = lanDevices(login, open)
        assertEquals(listOf("192.168.1.61", "192.168.1.50"), devices.map { it.address })
        assertTrue(devices[0].active && !devices[0].withoutPassword)
        assertTrue(!devices[1].active && devices[1].withoutPassword)
    }

    @Test
    fun `no core, no devices`() {
        assertTrue(lanDevices("", "").isEmpty())
        assertTrue(lanDevices("not json", "[]").isEmpty())
    }
}
