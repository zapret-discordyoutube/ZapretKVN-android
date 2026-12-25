package io.github.zapretkvn.android.ui.settings

import io.github.zapretkvn.android.link.DeviceLinkState
import io.github.zapretkvn.android.ui.UiSettings
import io.github.zapretkvn.devicelink.LinkPeer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the page «Устройства» says of a PC whose chosen server did not connect (2026-12-25: «VPN выключен» was all it said). */
class RemoteStateTest {
    private fun said(state: String): RemoteUi = devicesUi(
        DeviceLinkState(
            peers = listOf(LinkPeer("a", "ПК", "windows", 0, "", 0)), online = setOf("a"), picked = "a",
            remote = Json.parseToJsonElement(state).jsonObject,
        ),
        UiSettings(),
    ).remote!!

    @Test
    fun aServerThatDidNotConnectIsNamedAFailure() {
        val failed = said("""{"vpn":"off","failed":true,"control":true,"server":{"id":"1","name":"S"}}""")
        assertEquals("VPN не подключился", failed.state)
        assertEquals("Выберите другой сервер или попробуйте ещё раз", failed.speed)
        assertEquals("Подключить VPN", failed.button)
    }

    @Test
    fun switchedOffByAPersonOrAnOlderVersionStaysOff() {
        val off = said("""{"vpn":"off","control":true}""")
        assertEquals("VPN выключен", off.state)
        assertEquals("", off.speed)
        assertEquals("Подключается…", said("""{"vpn":"connecting","failed":true}""").state)
    }
}
