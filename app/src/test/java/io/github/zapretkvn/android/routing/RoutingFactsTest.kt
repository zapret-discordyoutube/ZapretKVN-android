package io.github.zapretkvn.android.routing

import io.github.zapretkvn.android.apps.AppScopeMode
import io.github.zapretkvn.android.apps.AppSelection
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.slots.OwnApps
import io.github.zapretkvn.android.slots.ServiceMode
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The routing modes the app writes itself, on the profile of the real subscription. */
class RoutingFactsTest {
    private val sets = InstalledRuleSets(1, mapOf("zapret-ru-domains" to "/data/ru-domains.srs", "zapret-ru-ip" to "/data/ru-ip.srs"))

    @Test
    fun `every mode of the routing is told apart and no name leaves the phone`() {
        RealSubscription.requireIt()
        val scope = AppSelection(allowedPackages = setOf("com.google.android.youtube", "org.telegram.messenger"), mode = AppScopeMode.Include)
        for (preset in listOf(RoutingPreset.AllThroughVpn, RoutingPreset.RussiaDirect, RoutingPreset.RussiaVpn, RoutingPreset.OnlySelectedSites)) {
            val profile = RoutingConfigEditor.apply(RealSubscription.vlessProfile, preset, emptyList(), sets).json
            val facts = RoutingFacts.of(profile, scope, mapOf("youtube" to ServiceMode.Own, OwnApps.idOf("com.google.android.apps.maps") to ServiceMode.Own))
            assertEquals(preset.name, facts.getValue("preset").jsonPrimitive.content)
            assertEquals("Include", facts.getValue("apps_mode").jsonPrimitive.content)
            assertEquals("2", facts.getValue("apps_selected").jsonPrimitive.content)
            assertEquals(ServiceMode.Own.id, facts.getValue("services").jsonObject.getValue("youtube").jsonPrimitive.content)
            assertEquals("1", facts.getValue("own_apps").jsonObject.getValue("own").jsonPrimitive.content)
            assertFalse(facts.toString().contains("com.google") || facts.toString().contains("telegram") || facts.toString().contains("://"))
        }
    }
}
