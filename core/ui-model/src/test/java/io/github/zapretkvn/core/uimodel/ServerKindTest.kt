package io.github.zapretkvn.core.uimodel

import org.junit.Assert.assertEquals
import org.junit.Test

/** The same labels as the Windows column (`ServerLabelTests`), and the times shown beside marks that are not fresh. */
class ServerKindTest {
    @Test
    fun `the kind of a line says its transport`() {
        assertEquals("VLESS gRPC TLS", serverKindLabel("vless", "grpc", tls = true, reality = false, flow = null, obfs = null))
        assertEquals("VLESS WS TLS", serverKindLabel("vless", "ws", tls = true, reality = false, flow = "", obfs = null))
        assertEquals("VLESS TCP Reality Vision", serverKindLabel("vless", null, tls = true, reality = true, flow = "xtls-rprx-vision", obfs = null))
        assertEquals("Hysteria2 Gecko", serverKindLabel("hysteria2", null, tls = true, reality = false, flow = null, obfs = "gecko"))
        assertEquals("Hysteria2", serverKindLabel("hysteria2", null, tls = true, reality = false, flow = null, obfs = null))
        assertEquals("NaiveProxy", serverKindLabel("naive", null, tls = true, reality = false, flow = null, obfs = null))
    }

    @Test
    fun `a subscription named after its protocol is not said twice`() {
        assertEquals(listOf("vless"), kindAndSubscription("vless", "VLESS"))
        assertEquals(listOf("VLESS gRPC TLS"), kindAndSubscription("VLESS gRPC TLS", "VLESS"))
        assertEquals(listOf("VLESS WS TLS", "Дом"), kindAndSubscription("VLESS WS TLS", "Дом"))
        assertEquals(listOf("VLESS WS TLS"), kindAndSubscription("VLESS WS TLS", ""))
    }

    @Test
    fun `the time of old marks names the day when it was not today`() {
        val zone = java.time.ZoneId.of("Europe/Moscow")
        val at = java.time.Instant.parse("2026-12-25T15:40:00Z").toEpochMilli()
        assertEquals("18:40", formatMoment(at, at + 3_600_000L, zone))
        assertEquals("25.12, 18:40", formatMoment(at, at + 8 * 3_600_000L, zone))
    }
}
