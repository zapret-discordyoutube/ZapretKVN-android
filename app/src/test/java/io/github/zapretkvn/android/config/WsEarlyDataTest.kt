package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WsEarlyDataTest {
    /** The live subscription of the test person: every WebSocket line of ours, only its link and the time of the dial; nothing of a foreign one. */
    @Test
    fun `every WebSocket line of the live subscription sends its first bytes at once`() {
        RealSubscription.requireIt()
        val stored = JsonConfig.parse(RealSubscription.vlessProfile).jsonObject.getValue("outbounds").jsonArray
        assertEquals(stored, WsEarlyData.apply(stored) { false })
        val ready = WsEarlyData.apply(stored) { true }
        val changed = stored.map { it.jsonObject }.zip(ready.map { it.jsonObject }).filter { (before, after) -> before != after }
        assertTrue("${changed.size} WebSocket lines", changed.size > 10)
        changed.forEach { (before, after) ->
            assertTrue("type=ws" in before.getValue("uri").jsonPrimitive.content && "ed%3D2560" in after.getValue("uri").jsonPrimitive.content)
            assertEquals("7500ms", after.getValue("connect_timeout").jsonPrimitive.content)
            assertEquals(JsonObject(before - "uri"), JsonObject(after - "uri" - "connect_timeout"))
        }
        assertEquals("twice is once", ready, WsEarlyData.apply(ready) { true })
    }

    @Test
    fun `the place in the link`() {
        assertEquals("vless://id@a.example:443?type=ws&path=%2Fws%3Fed%3D2560&host=b#n", WsEarlyData.withEarlyData("vless://id@a.example:443?type=ws&path=%2Fws&host=b#n"))
        assertEquals("vless://id@a.example:443?path=%2Fws%3Fx%3D1%26ed%3D2560&type=ws", WsEarlyData.withEarlyData("vless://id@a.example:443?path=%2Fws%3Fx%3D1&type=ws"))
        assertEquals("vless://id@a.example:443?type=ws&path=%2F%3Fed%3D2560#n", WsEarlyData.withEarlyData("vless://id@a.example:443?type=ws#n"))
        assertNull(WsEarlyData.withEarlyData("vless://id@a.example:443?type=ws&path=%2Fws%3Fed%3D2048"))
        assertNull(WsEarlyData.withEarlyData("vless://id@a.example:443?type=grpc&path=%2Fws#type=ws"))
    }
}
