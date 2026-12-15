package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Owner 2026-12-16: a subscription nobody named shows its protocols, not «Подписка». The link shapes are those of our vpnbot's subscriptions. */
class SubscriptionNamingTest {
    private fun json(links: List<String>): String =
        (ImportParser.parse(links.joinToString("\n"), ProfileSource.Url, "Подписка") as ImportCandidate.Managed).buildJson()

    private val hy2 = (1..3).map { "hysteria2://secret@hy$it.example:443?sni=hy$it.example#Hy$it" }
    private val vless = "vless://11111111-1111-4111-8111-111111111111@v.example:443?security=tls&sni=v.example#V"

    @Test
    fun `a hysteria 2 subscription is named Hysteria2`() {
        assertEquals("Hysteria2", SubscriptionNaming.renamed("Подписка", ProfileSource.Url, json(hy2)))
    }

    @Test
    fun `a mixed subscription names its protocols by count`() {
        assertEquals("Hysteria2 · VLESS", SubscriptionNaming.renamed("Подписка", ProfileSource.Subscription, json(hy2 + vless)))
    }

    @Test
    fun `a name the person gave and other sources stay`() {
        assertNull(SubscriptionNaming.renamed("Мой VPN", ProfileSource.Url, json(hy2)))
        assertNull(SubscriptionNaming.renamed("Подписка", ProfileSource.File, json(hy2)))
    }

    @Test
    fun `a config without servers keeps the generic name`() {
        assertNull(SubscriptionNaming.renamed("Подписка", ProfileSource.Url, """{"outbounds":[{"type":"direct","tag":"direct"}]}"""))
    }
}
