package io.github.zapretkvn.android.ui.servers

import io.github.zapretkvn.core.uimodel.protocolsLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The provider line of the Servers header, on the documented example values (happ.su dev docs) and the user's screenshot (140 GB, 13.01.2027). */
class ProviderLineTest {
    private val now = 1797180000000L // 2026-12-13 ~17:20 UTC

    @Test
    fun `nothing from the provider - no line`() {
        assertNull(providerLine(null, now))
        assertNull(providerLine(ProviderFacts(), now))
    }

    @Test
    fun `our bot sends only the date - no made-up traffic`() {
        // vpnbot test person, 2026-12-15: subscription-userinfo «expire=1798281005», no counter.
        val line = providerLine(ProviderFacts(hasUsage = true, hasTraffic = false, expireEpochSeconds = 1798281005), now)!!
        assertNull(line.traffic)
        assertNull(line.trafficShare)
        assertEquals("до 26.12.2026", line.expires)
    }

    @Test
    fun `unlimited traffic with a date far ahead`() {
        val line = providerLine(ProviderFacts(hasUsage = true, usedBytes = 2153701362, totalBytes = 0, expireEpochSeconds = 1799841600), now)!!
        assertEquals("2,0 ГБ · без лимита", line.traffic)
        assertNull(line.trafficShare)
        assertEquals("до 13.01.2027", line.expires)
        assertTrue(!line.expiresWarn)
    }

    @Test
    fun `limit, bar and a date within a week is a warning`() {
        val gb = 1024L * 1024 * 1024
        val line = providerLine(ProviderFacts(hasUsage = true, usedBytes = 126 * gb, totalBytes = 140 * gb, expireEpochSeconds = now / 1000 + 3 * 86400 + 60), now)!!
        assertEquals("126 ГБ из 140 ГБ", line.traffic)
        assertEquals(0.9f, line.trafficShare!!, 0.001f)
        assertTrue(line.expiresWarn)
        assertTrue(line.expires!!.endsWith("3 дня"))
    }

    @Test
    fun `expired, notice, move`() {
        val line = providerLine(ProviderFacts(hasUsage = true, expireEpochSeconds = now / 1000 - 10, announce = "Домен переехал", movedTo = "new.example"), now)!!
        assertTrue(line.expires!!.startsWith("истекла"))
        assertEquals("Домен переехал", line.announce)
        assertEquals("Подписка переехала на new.example: ссылка обновлена сама", line.moved)
    }

    @Test
    fun `the word of the service, not the date, brings the renew button`() {
        val byDate = providerLine(ProviderFacts(hasUsage = true, expireEpochSeconds = now / 1000 - 10), now)!!
        assertNull(byDate.renew)
        val said = providerLine(ProviderFacts(ended = true, renewUrl = "https://bot.example/renew", renewWebUrl = "https://lk.example/tariffs"), now)!!
        assertEquals(RenewUi("https://bot.example/renew", "https://lk.example/tariffs"), said.renew)
    }

    @Test
    fun `protocols by count`() {
        assertEquals("VLESS · Hysteria2", protocolsLabel(listOf("VLESS", "Hysteria2", "VLESS")))
        assertEquals("VLESS · Trojan · Naive · +1", protocolsLabel(listOf("VLESS", "VLESS", "Trojan", "Trojan", "Naive", "SS")))
        assertNull(protocolsLabel(emptyList()))
    }
}

/** The speed label of a server row, on the owner's real speed checks of 2026-12-13 (46.8, 8.86, 2.17 MB/s). */
class SpeedLabelTest {
    @Test
    fun `real speeds read as the rows show them`() {
        assertEquals("47 МБ/с", speedLabel((46.8 * 1024 * 1024).toLong()))
        assertEquals("8,9 МБ/с", speedLabel((8.86 * 1024 * 1024).toLong()))
        assertEquals("2,2 МБ/с", speedLabel((2.17 * 1024 * 1024).toLong()))
        assertEquals("640 КБ/с", speedLabel(640L * 1024))
    }
}
