package io.github.zapretkvn.android.ui.home

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.BuildConfig
import io.github.zapretkvn.android.clientreports.FailureReport
import io.github.zapretkvn.android.clientreports.SendStatus
import io.github.zapretkvn.android.config.Ipv6OfferPolicy
import io.github.zapretkvn.android.engines.failover.DropsHint
import io.github.zapretkvn.android.engines.failover.FullHint
import io.github.zapretkvn.android.network.probes.services.ServiceCatalog
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.AppNavigation
import io.github.zapretkvn.android.ui.AppPickerMode
import io.github.zapretkvn.android.ui.CurrentServerLabel
import io.github.zapretkvn.android.ui.nav.AppTab
import io.github.zapretkvn.android.ui.servers.RenewUi
import io.github.zapretkvn.android.ui.servers.rememberRenewAction
import io.github.zapretkvn.android.vpn.Ipv6OfferReason
import io.github.zapretkvn.android.vpn.runtime.SettingRestart
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.runtime.ServerFamilyReadout

@Composable
fun HomeRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val serverLatency by deps.profiles.serverLatency.collectAsStateWithLifecycle()
    val hostCountries by deps.profiles.serverCountries.collectAsStateWithLifecycle()
    val appsState by deps.apps.state.collectAsStateWithLifecycle()
    val routingState by deps.routing.state.collectAsStateWithLifecycle()
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val pathStatus by deps.vpn.pathStatus.collectAsStateWithLifecycle()
    val selectorGroups by deps.vpn.selectorGroups.collectAsStateWithLifecycle()
    val slotStates by deps.vpn.slotStates.collectAsStateWithLifecycle()
    // Трафик тикает раз в секунду: читается только в листовых карточках через лямбду.
    val sessionStats = deps.vpn.sessionStats.collectAsStateWithLifecycle()
    val sessionServices = deps.vpn.serviceAvailability.collectAsStateWithLifecycle()
    val directServices = deps.directServices.collectAsStateWithLifecycle()
    val failureReport by deps.failureReport.collectAsStateWithLifecycle()
    val lineResults by deps.lineResults.collectAsStateWithLifecycle()
    val ipv6Offer by deps.vpn.ipv6Offer.collectAsStateWithLifecycle()

    val activeProfile = state.profiles.firstOrNull { it.id == state.settings.activeProfileId }
    val summary = activeProfile?.let { state.serverSummaries[it.id] }
    val latency = activeProfile?.let { serverLatency[it.id] }.orEmpty()
    val hide = state.hideActiveAddresses
    // Подписка сервиса Zapret VPN: страна только по флагу имени, GeoIP адреса не участвует.
    val countries = state.hostCountriesFor(activeProfile?.id, hostCountries)
    // Каким адресом ядро дозвонилось до сервера (патч 0036). Перечитывается по событиям, не по таймеру: смена сервера,
    // подключения и объёма трафика; ступень считается из потока трафика, так что Главная не перерисовывается каждую секунду.
    val familyBucket by remember { derivedStateOf { familyReadBucket(sessionStats.value.downloadTotalBytes) } }
    val serverFamily by produceState(
        initialValue = 0,
        vpnState is VpnConnectionState.Connected,
        CurrentServerLabel.currentTag(selectorGroups),
        familyBucket,
    ) {
        value = if (vpnState is VpnConnectionState.Connected) ServerFamilyReadout.read() else 0
    }
    val server = remember(vpnState is VpnConnectionState.Connected, selectorGroups, summary, latency, hide, countries, serverFamily) {
        if (vpnState is VpnConnectionState.Connected) {
            onlineServer(
                selectorGroups,
                hide,
                countries,
                connectedAtEpochMillis = (vpnState as VpnConnectionState.Connected).connectedAtEpochMillis,
            )?.copy(family = serverFamilyText(serverFamily))
        } else {
            offlineServer(summary, latency, hide, countries)
        }
    }
    val endedInfo = activeProfile?.let { state.providerInfo[it.id] }?.takeIf { it.endedAtMillis > 0 }
    val renewAction = rememberRenewAction(deps)
    val shown = shownState(vpnState, endedInfo != null)
    val input = HomeInput(
        vpnState = shown,
        hasProfile = activeProfile != null,
        selectedAppCount = appsState.allowedPackages.size,
        blockedAppCount = appsState.blockedPackages.size,
        scopeMode = appsState.scopeMode,
        serverTitle = server?.title,
        pathStatus = pathStatus,
        subscriptionEnded = endedInfo != null,
    )
    val stage = homeStage(input)
    val (primary, secondary) = homeActions(stage, appsState.scopeMode)
    // One thing at a time: a setting that waits for a quiet minute, then the word of the service about the line the person is on.
    val settingWaits by deps.vpn.settingRestart.waiting.collectAsStateWithLifecycle()
    val answers by deps.dropsHint.answers.collectAsStateWithLifecycle()
    val currentTag = CurrentServerLabel.currentTag(selectorGroups).takeIf { vpnState is VpnConnectionState.Connected }
    val dropping = remember(currentTag, answers, state.profiles) { currentTag?.takeIf(deps.dropsHint::shows) }
    val fullOffer by deps.fullHint.offer.collectAsStateWithLifecycle()
    val roomier = fullOffer?.takeIf { it.line == currentTag }
    val hint = when {
        settingWaits -> HomeHintUi(SettingRestart.WAITING, SettingRestart.NOW)
        dropping != null -> HomeHintUi(DropsHint.text(server?.title ?: dropping), DropsHint.LEAVE, DropsHint.STAY)
        roomier != null -> io.github.zapretkvn.core.uimodel.ServerName.parse(roomier.to).let { HomeHintUi(FullHint.text(it.title, it.countryName), DropsHint.LEAVE, DropsHint.STAY) }
        else -> null
    }
    val ui = HomeUi(
        vpnState = shown,
        hint = hint,
        stage = stage,
        headline = homeHeadline(stage, input),
        primary = primary,
        secondary = secondary,
        profileName = (vpnState as? VpnConnectionState.Connected)?.profileName ?: activeProfile?.name,
        server = server,
        preset = routingState.inspection?.preset?.takeIf { activeProfile != null },
        appsSummary = appsSummary(
            appsState.scopeMode,
            appsState.allowedPackages.size,
            appsState.blockedPackages.size,
        ),
        errorContext = summary.errorContext(),
        appVersion = BuildConfig.VERSION_NAME,
        services = ServiceCatalog.resolve(state.settings.serviceChecks).map { it.id },
        pathStatus = pathStatus,
        slots = slotCards(slotStates, server, hide),
        slowServerSwitch = state.settings.slowServerSwitch,
        failureReport = failureReport?.toUi(),
        installCode = deps.installCode,
        recentLines = lineResults.map { r ->
            LineResultUi(r.name, java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(r.atMillis)), r.side, r.text)
        },
        warpOffer = !state.settings.warpEntryHop,
        ended = endedInfo?.let { SubscriptionEndedUi(inHeadline = input.headlineSaysEnded(), checking = state.busy) },
        shareSummary = io.github.zapretkvn.android.ui.settings.shareSummary(state.settings.lanShare, state.settings.lanShareOpen),
        // The button disappears once the user turned the setting on (the reconnect clears the hint too).
        ipv6Offer = ipv6Offer
            ?.takeUnless { it.reason == Ipv6OfferReason.SETTING_OFF && state.settings.serverIpv6First }
            ?.let {
                Ipv6OfferUi(
                    text = Ipv6OfferPolicy.text(it.reason, it.server),
                    button = Ipv6OfferPolicy.BUTTON.takeIf { _ -> it.reason == Ipv6OfferReason.SETTING_OFF },
                )
            },
    )
    val callbacks = remember(deps, nav, renewAction, settingWaits, dropping) {
        HomeCallbacks(
            onAction = { action ->
                when (action) {
                    HomeAction.AddProfile -> nav.switchTab(AppTab.Subscriptions)
                    HomeAction.SelectApps -> nav.openAppPicker(AppPickerMode.VpnScope)
                    HomeAction.SelectDirectApps -> nav.openAppPicker(AppPickerMode.VpnScope)
                    HomeAction.Connect -> deps.profiles.state.value.settings.activeProfileId
                        ?.let(deps.startVpn)
                    HomeAction.Stop, HomeAction.Disconnect -> deps.vpn.stop()
                    HomeAction.ResumeNow, HomeAction.Restart -> deps.restartVpn()
                    HomeAction.None -> Unit
                }
            },
            onOpenServers = { nav.switchTab(AppTab.Servers) },
            onOpenRouting = { nav.switchTab(AppTab.Routing) },
            onSelectPreset = { preset -> deps.routing.applyPreset(preset) },
            createDiagnosticShare = deps.createDiagnosticShare,
            runPathTest = deps.runPathTest,
            // Остановленный VPN: проверка напрямую; подключённый: проверка сессии (через VPN и напрямую).
            onCheckServices = {
                if (deps.vpn.state.value is VpnConnectionState.Stopped) deps.checkServicesDirect()
                else deps.vpn.checkServices()
            },
            onRequestExternalIp = deps.vpn::requestExternalIp,
            onSlowServerSwitchChange = deps.profiles.settings::setSlowServerSwitch,
            onOpenServices = { nav.switchTab(AppTab.Services) },
            onOpenAboutUs = { nav.navigator.push(io.github.zapretkvn.android.ui.nav.Route.AboutUs) },
            onSendReport = deps.sendFailureReport,
            onRenew = {
                val current = deps.profiles.state.value
                current.settings.activeProfileId?.let { id ->
                    current.providerInfo[id]?.let { info -> renewAction(id, RenewUi(info.renewUrl, info.renewWebUrl)) }
                }
            },
            onCheckRenewed = { deps.profiles.state.value.settings.activeProfileId?.let(deps.profiles::refreshNow) },
            onOpenDevices = { nav.openSettingsPage(io.github.zapretkvn.android.ui.settings.SettingsPage.Devices.id) },
            onHintAction = {
                if (settingWaits) {
                    deps.vpn.settingRestart.applyNow()
                } else if (dropping != null) {
                    deps.dropsHint.answered(dropping)
                    deps.vpn.leaveDroppingLine()
                } else if (roomier != null) {
                    deps.fullHint.answered()
                    deps.vpn.leaveFullServer(roomier.to)
                }
            },
            onHintOther = { if (dropping != null) deps.dropsHint.answered(dropping) else deps.fullHint.answered() },
            onEnableIpv6First = { deps.profiles.settings.setServerIpv6First(true) },
            onOpenWarpSetting = {
                WarpOfferSpotlight.request()
                nav.openSettingsPage(io.github.zapretkvn.android.ui.settings.SettingsPage.Advanced.id)
            },
        )
    }
    HomeScreen(
        ui = ui,
        stats = { sessionStats.value },
        services = { if (vpnState is VpnConnectionState.Stopped) directServices.value else sessionServices.value },
        callbacks = callbacks,
        contentPadding = padding,
    )
}

/** Отчёт об отказе для экрана: без кнопки, только если отправлять нечего (сервер без адреса в профиле). */
internal fun FailureReport.toUi(): FailureReportUi = FailureReportUi(
    checking = checking,
    diagnosis = diagnosisText,
    notice = notice?.text,
    button = when (status) {
        SendStatus.Available -> ReportButtonState.Available
        SendStatus.Sending -> ReportButtonState.Sending
        SendStatus.Sent -> ReportButtonState.Sent
        SendStatus.Queued -> ReportButtonState.Queued
        SendStatus.NotOurs -> ReportButtonState.Hidden
    },
)
