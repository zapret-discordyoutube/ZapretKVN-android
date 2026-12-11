package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileServerCatalog
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.ui.servers.summaryCountryHints
import io.github.zapretkvn.android.ui.services.buildServicesUi
import io.github.zapretkvn.core.uimodel.CountryGuess
import io.github.zapretkvn.core.uimodel.ServerName
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Owner 2026-12-11 «flags must be everywhere»: a server offered on the «Сервисы» tab carries the same flag as on the
 * «Серверы» tab, the guessed ones too (a name without a flag). Real data only: the real VLESS and Hysteria2 profiles of
 * the vpnbot test person, imported by the app's own code; skipped without the file. Nothing is printed.
 */
class ServiceFlagsTest {
    private val vlessId = "a".repeat(32)
    private val hysteriaId = "b".repeat(32)

    @Before
    fun realDataIsThere() = RealSubscription.requireIt()

    @Test
    fun `every server offered for a service carries the flag the servers tab shows for it`() {
        val raw = mapOf(vlessId to RealSubscription.vlessProfile, hysteriaId to RealSubscription.hysteriaProfile)
        val summaries = raw.mapValues { (_, text) ->
            ProfileServerCatalog.summarize(JsonConfig.compact.encodeToString(JsonObject.serializer(), ParsedConfig.parse(text).root as JsonObject))
        }
        val profiles = listOf(ProfileMetadata(vlessId, "VLESS", ProfileSource.Subscription, 1L, 1L), ProfileMetadata(hysteriaId, "Hysteria", ProfileSource.Subscription, 1L, 1L))
        val ui = buildServicesUi(
            enabled = true, connected = false, slots = emptyList(), profiles = profiles, summaries = summaries,
            activeProfileId = vlessId, pins = emptyMap(), hide = false, mainServerTitle = null,
        )
        var flagged = 0
        var checked = 0
        for (profile in ui.services.first().profiles) {
            val summary = summaries.getValue(profile.profileId)
            val hints = summaryCountryHints(summary)
            val tags = summary.groups.flatMap { g -> g.options.map { it.tag } }.distinct()
            for (server in profile.servers) {
                val tag = tags.first { ServerRef(profile.profileId, it).encode() == server.ref }
                assertEquals("same flag as the servers tab", ServerName.parse(tag).flag ?: hints[tag]?.let(CountryGuess::flagOf), server.flag)
                checked++
                if (server.flag != null) flagged++
            }
        }
        assertTrue("real servers were offered", checked > 0)
        assertTrue("the real servers have flags to show", flagged > 0)
    }
}
