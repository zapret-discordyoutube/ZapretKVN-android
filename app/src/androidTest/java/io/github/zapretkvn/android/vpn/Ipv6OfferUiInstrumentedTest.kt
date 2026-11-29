package io.github.zapretkvn.android.vpn

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.profiles.ProfileSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * «У сервера есть IPv6» (owner 2026-11-29, field case «Hiphopa · Bebebebe»: IPv4 cut, IPv6 works): a failed start with the
 * setting off shows the reason and a button, and ONLY the tap turns «IPv6 к серверу первым» on. A network without IPv6 gets
 * the text alone. Real MainActivity, real stores, the real Home screen.
 */
class Ipv6OfferUiInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container
        get() = (composeRule.activity.application as ZapretApplication).container

    private var profileId: String? = null

    @Before
    fun prepare() = runBlocking {
        container.profileStore.initialize()
        container.profileStore.profiles.value.forEach { container.profileStore.delete(it.id) }
        val profile = container.profileStore.create("Daily VPN", HomeUiInstrumentedTest.PROFILE, ProfileSource.RawJson)
        profileId = profile.id
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setServerIpv6First(false)
        val generation = container.vpnController.nextGeneration()
        container.vpnController.publish(generation, VpnConnectionState.Error("DNS через VPN заблокирован"))
    }

    @After
    fun cleanup() = runBlocking {
        container.vpnController.publishIpv6Offer(null)
        container.uiSettingsStore.setServerIpv6First(true)
        container.vpnController.setHomeVisible(false)
        val generation = container.vpnController.nextGeneration()
        container.vpnController.publish(generation, VpnConnectionState.Stopped)
        profileId?.let { container.profileStore.delete(it) }
        container.uiSettingsStore.setActiveProfile(null)
    }

    private fun present(tag: String) = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theSettingOffOffersTheButtonAndOnlyTheTapTurnsItOn() {
        container.vpnController.publishIpv6Offer(Ipv6Offer(Ipv6OfferReason.SETTING_OFF, "🇱🇻 Hiphopa · Bebebebe"))
        composeRule.waitUntil(10_000) { present("home-ipv6-offer") }
        assertTrue("nothing turns the setting on by itself", !runBlocking { container.uiSettingsStore.settings.first().serverIpv6First })

        composeRule.onNodeWithTag("home-ipv6-offer-enable").performClick()
        composeRule.waitUntil(10_000) { runBlocking { container.uiSettingsStore.settings.first().serverIpv6First } }
        composeRule.waitUntil(10_000) { !present("home-ipv6-offer") }
        assertFalse(present("home-ipv6-offer-enable"))
    }

    @Test
    fun aNetworkWithoutIpv6GetsTheTextWithoutAButton() {
        container.vpnController.publishIpv6Offer(Ipv6Offer(Ipv6OfferReason.NETWORK_WITHOUT_IPV6, "🇱🇻 Hiphopa · Bebebebe"))
        composeRule.waitUntil(10_000) { present("home-ipv6-offer-text") }
        composeRule.waitForIdle()
        assertFalse(present("home-ipv6-offer-enable"))
        assertFalse(runBlocking { container.uiSettingsStore.settings.first().serverIpv6First })
    }
}
