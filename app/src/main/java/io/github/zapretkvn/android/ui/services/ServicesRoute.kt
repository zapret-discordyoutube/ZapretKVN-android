package io.github.zapretkvn.android.ui.services

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.network.probes.primaryGroup
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.core.uimodel.ScreenshotPrivacy
import io.github.zapretkvn.core.uimodel.ServerName

/** Адаптер вкладки «Сервисы»: берёт состояние у приложения и отдаёт его чистому построителю экрана. */
@Composable
fun ServicesRoute(deps: AppDependencies, padding: PaddingValues) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val slotStates by deps.vpn.slotStates.collectAsStateWithLifecycle()
    val groups by deps.vpn.selectorGroups.collectAsStateWithLifecycle()
    val hostCountries by deps.profiles.serverCountries.collectAsStateWithLifecycle()

    val connected = vpnState is VpnConnectionState.Connected
    val hide = state.hideActiveAddresses
    val mainTag = if (connected) groups.primaryGroup()?.selected else null
    val ui = remember(
        state.settings.serviceSlots, connected, slotStates, state.profiles, state.serverSummaries,
        state.settings.activeProfileId, state.settings.slotPins, hide, mainTag, hostCountries,
        state.settings.serviceModes, state.settings.slotCountries,
    ) {
        buildServicesUi(
            enabled = state.settings.serviceSlots,
            connected = connected,
            slots = slotStates,
            profiles = state.profiles,
            summaries = state.serverSummaries,
            activeProfileId = state.settings.activeProfileId,
            pins = state.settings.slotPins,
            hide = hide,
            mainServerTitle = mainTag?.let { tag ->
                val masked = ScreenshotPrivacy.serverLabel(tag, hide)
                if (masked != tag) masked else ServerName.parse(tag).title
            },
            hostCountriesFor = { profileId -> state.hostCountriesFor(profileId, hostCountries) },
            catalog = io.github.zapretkvn.android.slots.ServiceCatalog.all.map {
                io.github.zapretkvn.android.ui.services.ServiceInfo(it.id, it.title, it.covers, it.group, it.note, it.defaultMode.id)
            },
            modes = io.github.zapretkvn.android.slots.ServiceModes.decode(state.settings.serviceModes, state.settings.serviceSlots).mapValues { it.value.id },
            countries = state.settings.slotCountries,
        )
    }
    ServicesScreen(
        ui = ui,
        contentPadding = padding,
        onPin = deps.profiles.settings::setSlotPin,
        onEnabledChange = deps.profiles.settings::setServiceSlots,
        onMode = { id, mode -> deps.profiles.settings.setServiceMode(id, io.github.zapretkvn.android.slots.ServiceMode.of(mode)) },
        onCountry = deps.profiles.settings::setSlotCountry,
    )
}
