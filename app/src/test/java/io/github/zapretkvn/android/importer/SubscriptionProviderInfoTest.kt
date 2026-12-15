package io.github.zapretkvn.android.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider headers as the standard documents them (https://www.happ.su/main/dev-docs/app-management, the examples are copied
 * verbatim) and as our own bot answers today (a live reply of the vpnbot test person on 2026-12-13 carried only `profile-title` and
 * `profile-update-interval`: nothing for this module, so it must come out empty).
 */
class SubscriptionProviderInfoTest {
    private val current = "https://sub.example-provider.net/sub/3J3jrb4jfc"

    @Test
    fun `our bot's live reply of 2026-12-13 says nothing about the subscription itself`() {
        val headers = mapOf(
            "content-type" to "text/plain; charset=utf-8",
            "profile-update-interval" to "6",
            "profile-title" to "base64:WmFwcmV0IFZQTiDCtyBIeXN0ZXJpYSAyIMK3INGC0LXRgdGC",
        )
        assertTrue(SubscriptionProviderInfo.parse(headers, "dmxlc3M6Ly8...", current).isEmpty)
    }

    @Test
    fun `our bot's live reply of 2026-12-15 carries the paid-until date and no traffic counter`() {
        // A live reply of the vpnbot test person (Hysteria 2 link) on 2026-12-15, headers copied verbatim.
        val headers = mapOf(
            "content-type" to "text/plain; charset=utf-8",
            "profile-update-interval" to "6",
            "profile-title" to "base64:WmFwcmV0IFZQTiDCtyBIeXN0ZXJpYSAyIMK3INGC0LXRgdGC",
            "subscription-userinfo" to "expire=1798281005",
        )
        val info = SubscriptionProviderInfo.parse(headers, "aHlzdGVyaWEy...", current)
        assertTrue(info.hasUsage)
        assertFalse(info.hasTraffic)
        assertEquals(1798281005L, info.expireEpochSeconds)
        assertEquals(0L, info.usedBytes)
    }

    @Test
    fun `the documented examples are read as the standard says`() {
        val info = SubscriptionProviderInfo.parse(
            mapOf(
                "subscription-userinfo" to "upload=0; download=2153701362; total=0; expire=1790951622",
                "announce" to "base64:SGFwcCB0aGUgYmVzdCE=",
                "support-url" to "https://t.me/happ_chat",
                "profile-web-page-url" to "https://happ.su",
            ),
            "",
            current,
        )
        assertTrue(info.hasUsage)
        assertTrue(info.hasTraffic)
        assertEquals(2153701362L, info.usedBytes)
        assertEquals(0L, info.totalBytes)
        assertEquals(1790951622L, info.expireEpochSeconds)
        assertEquals("Happ the best!", info.announce)
        assertEquals("https://t.me/happ_chat", info.supportUrl)
        assertEquals("https://happ.su", info.webPageUrl)
        assertEquals("", info.movedTo)
    }

    @Test
    fun `new-url moves the whole link, https only, never to the same link`() {
        assertEquals(
            "https://mynew-domain.com/3J3jrb4jfc",
            SubscriptionProviderInfo.parse(mapOf("new-url" to "https://mynew-domain.com/3J3jrb4jfc"), "", current).movedTo,
        )
        assertEquals("", SubscriptionProviderInfo.parse(mapOf("new-url" to "http://mynew-domain.com/3J3jrb4jfc"), "", current).movedTo)
        assertEquals("", SubscriptionProviderInfo.parse(mapOf("new-url" to current), "", current).movedTo)
        assertEquals("", SubscriptionProviderInfo.parse(mapOf("new-url" to "javascript:alert(1)"), "", current).movedTo)
    }

    @Test
    fun `new-domain keeps the path, the query and an encoded token as they are`() {
        val link = "https://old.example.net/api/sub/ab%2Fcd?format=raw"
        val info = SubscriptionProviderInfo.parse(mapOf("new-domain" to "mynew-domain.com"), "", link)
        assertEquals("https://mynew-domain.com/api/sub/ab%2Fcd?format=raw", info.movedTo)
        assertEquals("", SubscriptionProviderInfo.parse(mapOf("new-domain" to "evil.com/steal?x="), "", link).movedTo)
    }

    @Test
    fun `body comment lines count when the header is missing, the header wins when both are there`() {
        val body = "#announce: Домен переехал, обновите подписку\n#new-url: https://mynew-domain.com/3J3jrb4jfc\nvless://x@1.2.3.4:443"
        val fromBody = SubscriptionProviderInfo.parse(emptyMap(), body, current)
        assertEquals("Домен переехал, обновите подписку", fromBody.announce)
        assertEquals("https://mynew-domain.com/3J3jrb4jfc", fromBody.movedTo)
        val both = SubscriptionProviderInfo.parse(mapOf("announce" to "из заголовка"), body, current)
        assertEquals("из заголовка", both.announce)
    }

    @Test
    fun `fallback-url and the announce limit`() {
        val info = SubscriptionProviderInfo.parse(
            mapOf("fallback-url" to "https://backup.example.com/sub", "announce" to "x".repeat(500)),
            "",
            current,
        )
        assertEquals("https://backup.example.com/sub", info.fallbackUrl)
        assertEquals(SubscriptionProviderInfo.ANNOUNCE_LIMIT, info.announce.length)
        assertFalse(SubscriptionProviderInfo.parse(mapOf("support-url" to "intent://x"), "", current).supportUrl.isNotEmpty())
    }
}
