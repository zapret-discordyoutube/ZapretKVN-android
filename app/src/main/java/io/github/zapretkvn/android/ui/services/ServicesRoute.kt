package io.github.zapretkvn.android.ui.services

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.apps.AppsUiState
import io.github.zapretkvn.android.network.probes.primaryGroup
import io.github.zapretkvn.android.slots.OwnApps
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.AppPickerMode
import io.github.zapretkvn.android.ui.AppNavigation
import io.github.zapretkvn.android.ui.apps.AppPickerContent
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.core.uimodel.ScreenshotPrivacy
import io.github.zapretkvn.core.uimodel.ServerName

/** Адаптер вкладки «Сервисы»: берёт состояние у приложения и отдаёт его чистому построителю экрана. */
@Composable
fun ServicesRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val slotStates by deps.vpn.slotStates.collectAsStateWithLifecycle()
    val groups by deps.vpn.selectorGroups.collectAsStateWithLifecycle()
    val apps by deps.apps.state.collectAsStateWithLifecycle()
    val hostCountries by deps.profiles.serverCountries.collectAsStateWithLifecycle()

    val connected = vpnState is VpnConnectionState.Connected
    val hide = state.hideActiveAddresses
    val mainTag = if (connected) groups.primaryGroup()?.selected else null
    val ui = remember(
        state.settings.serviceSlots, connected, slotStates, state.profiles, state.serverSummaries,
        state.settings.activeProfileId, state.settings.slotPins, hide, mainTag, hostCountries,
        state.settings.serviceModes, state.settings.slotCountries, state.settings.ownApps, apps,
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
            catalog = io.github.zapretkvn.android.slots.OwnApps.catalog(state.settings.ownApps).map {
                val own = OwnApps.isOwn(it.id)
                ServiceInfo(
                    it.id, it.title, it.covers, it.group, it.note, it.defaultMode.id, ownApp = own,
                    outsideVpn = own && apps.initialized && !apps.inVpn(OwnApps.packageOf(it.id)),
                )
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
        onMode = { id, mode ->
            val write = { deps.profiles.settings.setServiceMode(id, io.github.zapretkvn.android.slots.ServiceMode.of(mode)); Unit }
            // The route of an own app matches only inside the VPN: switching it on brings the app there.
            if (OwnApps.isOwn(id) && mode != "off") deps.apps.bringIntoVpn(OwnApps.packageOf(id), write) else write()
        },
        onCountry = deps.profiles.settings::setSlotCountry,
        onAddApp = { nav.openAppPicker(AppPickerMode.Service) },
        onRemoveApp = { id -> deps.profiles.settings.removeOwnApp(OwnApps.packageOf(id)) },
    )
}

/** «Добавить приложение»: a tap on an app adds it and returns to the tab, a second tap on an added one takes it away. */
@Composable
fun ServiceAppPicker(deps: AppDependencies, apps: AppsUiState, onBack: () -> Unit) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val own = state.settings.ownApps
    val shown = remember(apps, own) { apps.copy(serviceApps = own.keys, readyServiceApps = OwnApps.ready(apps.apps.map { it.packageName })) }
    AppPickerContent(
        state = shown,
        mode = AppPickerMode.Service,
        onToggle = { name, on ->
            if (on) {
                val title = apps.apps.firstOrNull { it.packageName == name }?.label ?: name
                deps.apps.bringIntoVpn(name) { deps.profiles.settings.addOwnApp(name, title) }
                onBack()
            } else {
                deps.profiles.settings.removeOwnApp(name)
            }
        },
        onRemoveMissing = { name -> deps.profiles.settings.removeOwnApp(name) },
        onRemoveAllMissing = { (own.keys - apps.apps.map { it.packageName }.toSet()).forEach { deps.profiles.settings.removeOwnApp(it) } },
        onRefresh = deps.apps::refresh,
        onBack = onBack,
    )
}
