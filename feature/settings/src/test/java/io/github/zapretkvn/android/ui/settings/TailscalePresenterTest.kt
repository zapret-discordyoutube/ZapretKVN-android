package io.github.zapretkvn.android.ui.settings

import io.github.zapretkvn.android.tailnet.TailnetDevice
import io.github.zapretkvn.android.tailnet.TailnetPhase
import io.github.zapretkvn.android.tailnet.TailnetState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscalePresenterTest {
    private val running = TailnetState(TailnetPhase.Running, devices = listOf(TailnetDevice("server", "100.64.0.1", true)))

    @Test
    fun `every state that does not work says what to do`() {
        for (phase in TailnetPhase.entries) {
            val note = tailscaleNote(TailscaleUi(enabled = true, connected = true, state = TailnetState(phase)))
            if (phase == TailnetPhase.Running) assertNull(note) else assertNotNull("$phase", note)
        }
        assertNull(tailscaleNote(TailscaleUi(enabled = false, connected = true, state = TailnetState())))
        assertTrue("VPN выключен" in tailscaleNote(TailscaleUi(enabled = true, connected = false, state = running))!!)
    }

    @Test
    fun `the row of the devices page tells the state`() {
        assertTrue(tailscaleSummary(enabled = false, connected = true, state = TailnetState()).startsWith("Выключено"))
        assertEquals("Включено, заработает вместе с VPN", tailscaleSummary(enabled = true, connected = false, state = TailnetState()))
        assertEquals("Подключено, других устройств в сети: 1", tailscaleSummary(enabled = true, connected = true, state = running))
    }

    @Test
    fun `the steps leave out what is done`() {
        assertEquals(4, tailscaleSteps(TailscaleUi(enabled = false, connected = false, state = TailnetState())).size)
        assertEquals(2, tailscaleSteps(TailscaleUi(enabled = true, connected = true, state = TailnetState(TailnetPhase.NeedsLogin))).size)
        // Who has logged in before, or has a broken login, is not told to install Tailscale at home.
        assertEquals(0, tailscaleSteps(TailscaleUi(enabled = true, connected = false, state = TailnetState(), loggedIn = true)).size)
        assertEquals(0, tailscaleSteps(TailscaleUi(enabled = true, connected = true, state = TailnetState(TailnetPhase.Failed))).size)
        assertEquals(4, tailscaleSteps(TailscaleUi(enabled = false, connected = false, state = TailnetState(), loggedIn = true)).size)
    }
}
