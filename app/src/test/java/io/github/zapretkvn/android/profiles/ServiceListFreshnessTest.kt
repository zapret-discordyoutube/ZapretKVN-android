package io.github.zapretkvn.android.profiles

import android.net.Uri
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.importer.HttpSubscriptionFetcher
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.importer.SubscriptionSource
import io.github.zapretkvn.android.importer.SubscriptionSourceStore
import io.github.zapretkvn.android.routing.InstalledRuleSets
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Our own service's list follows the server (s5x6 2026-12-07: during a NaiveProxy outage the service published a one-row list for two hours; the row
 * that stayed kept working, so no failed line refetched, and phones kept that list until the 24 h pass). The real service: the app's own fetcher
 * against the test person's live subscription, which answers with `zapret-vpn-service` and `profile-update-interval`; the app's own importer, store
 * and refresher. Skips without the real test person (`RealSubscription`).
 */
class ServiceListFreshnessTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `the service list is refetched an hour after it was taken and the provider interval shortens the background pass`() = runBlocking {
        val url = RealSubscription.vlessUrl
        val store = ProfileStore(temporaryFolder.newFolder("profiles"), JsonSyntaxValidator, JvmAtomicProfileWriter())
        store.initialize()
        val sources = SubscriptionSourceStore(temporaryFolder.newFolder("subs"), JvmAtomicProfileWriter())
        val fetcher = HttpSubscriptionFetcher(
            onServiceMarker = { u, present -> sources.markService(u, present) },
            onUpdateInterval = { u, hours -> sources.noteUpdateInterval(u, hours) },
            onProviderInfo = { u, info -> sources.noteProviderInfo(u, info) },
        )
        val installed = InstalledRuleSets(1, mapOf("zapret-ru-domains" to "/rs/domains.srs", "zapret-ru-ip" to "/rs/ip.srs"))
        val service = ImportService(
            store = store,
            validator = JsonSyntaxValidator,
            input = object : ImportInputPort {
                override suspend fun readDocument(uri: Uri): DocumentContent = error("не используется")
                override fun readClipboard(): String = error("не используется")
                override suspend fun readQrImage(uri: Uri): String = error("не используется")
            },
            subscriptionFetcher = fetcher,
            subscriptionSourceStore = sources,
            settings = FakeSettingsPort(),
            vpn = FakeVpnPort(),
            installRuleSets = { installed },
        )

        // the real answer: the service marks itself and asks for its interval
        val full = (ImportParser.parse(fetcher.fetch(SubscriptionSource(url)), ProfileSource.Url) as ImportCandidate.Managed).servers
        assertTrue("the real list has more than one server", full.size > 1)
        // the phone holds the outage list: one row of the service
        val profile = store.create("Подписка сервиса", ManagedProfileFactory.single(full.first()), ProfileSource.Url)
        sources.put(profile.id, SubscriptionSource(url))
        sources.refreshServiceProfileIds()
        assertEquals(setOf(profile.id), sources.serviceProfileIds.value)
        val providerHours = sources.updateIntervals()[profile.id]
        assertTrue("the service sends profile-update-interval (got $providerHours)", providerHours != null && providerHours in 1 until 24)

        val hour = 60L * 60 * 1000
        val taken = store.profiles.value.single { it.id == profile.id }.updatedAtEpochMillis
        var clock = taken + 30 * 60 * 1000
        val refresher = SubscriptionAutoRefresher(service, store, sources, now = { clock })
        suspend fun rows() = ConfigAnalyzer.selectorGroups(store.read(profile.id).json).single().outbounds.size

        // half an hour old: opening the app asks nothing; «только вручную» never asks
        assertEquals(0, refresher.refreshServiceIfStale(24))
        clock = taken + 61 * 60 * 1000
        assertEquals(0, refresher.refreshServiceIfStale(0))
        assertEquals(1, rows())
        // an hour old: opening the app (or connecting) takes the server's full list again
        assertEquals(1, refresher.refreshServiceIfStale(24))
        assertEquals(full.size, rows())

        // ended and paid from another device within the hour: opening the app asks at once, and the good answer takes the word back
        sources.noteEnded(url, null, null)
        assertTrue(sources.providerInfo.value.getValue(profile.id).endedAtMillis > 0)
        assertEquals(0, refresher.refreshServiceIfStale(0))
        assertEquals(1, refresher.refreshServiceIfStale(24))
        assertEquals(0L, sources.providerInfo.value[profile.id]?.endedAtMillis ?: 0L)

        // the background pass honours the provider's shorter interval instead of the 24 h setting
        val refreshed = store.profiles.value.single { it.id == profile.id }.updatedAtEpochMillis
        clock = refreshed + (providerHours!! - 1) * hour
        assertEquals(SubscriptionAutoRefreshReport(0, 0), refresher.refreshDue(24))
        clock = refreshed + providerHours * hour
        assertEquals(SubscriptionAutoRefreshReport(1, 0), refresher.refreshDue(24))
    }
}
