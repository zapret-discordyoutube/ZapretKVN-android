package io.github.zapretkvn.android.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharePresenterTest {
    private val ui = ShareUi(
        enabled = true, connected = true, address = "192.168.1.40", port = 10808, openPort = 10809,
        user = "ab12cd34", password = "p4ssw0rd", open = false,
    )

    @Test
    fun `the first step is to turn the share on while it is off`() {
        for (kind in ShareKind.entries) {
            assertTrue(shareSteps(kind, ui.copy(enabled = false)).first().startsWith("Включите «Раздавать VPN»"))
            assertTrue(shareSteps(kind, ui).none { it.startsWith("Включите «Раздавать VPN»") })
        }
    }

    @Test
    fun `a tv is told to open the port only while it is closed`() {
        assertTrue(shareSteps(ShareKind.Tv, ui).any { "Без пароля" in it })
        assertTrue(shareSteps(ShareKind.Tv, ui.copy(open = true)).none { it.startsWith("Включите «Без пароля") })
        assertTrue(shareSteps(ShareKind.Computer, ui).none { "Без пароля" in it })
    }

    @Test
    fun `the obstacle names the way out`() {
        assertNull(shareObstacle(ui))
        assertNull(shareObstacle(ui.copy(enabled = false, connected = false)))
        assertTrue("Wi‑Fi" in shareObstacle(ui.copy(address = null))!!)
        assertTrue("VPN выключен" in shareObstacle(ui.copy(connected = false))!!)
    }

    @Test
    fun `the link is the one Zapret KVN reads from a code`() {
        assertEquals("socks5://ab12cd34:p4ssw0rd@192.168.1.40:10808#Zapret%20KVN", ui.link)
        assertNull(ui.copy(address = null).link)
        assertNull(ui.copy(password = "").link)
    }

    @Test
    fun `when a device was seen`() {
        fun seen(active: Boolean, agoMs: Long) = shareSeen(ShareDevice("192.168.1.50", active, 10_000_000 - agoMs, false), 10_000_000)
        assertEquals("сейчас", seen(true, 0))
        assertEquals("только что", seen(false, 30_000))
        assertEquals("5 мин назад", seen(false, 5 * 60_000))
        assertEquals("2 ч назад", seen(false, 125 * 60_000))
    }
}
