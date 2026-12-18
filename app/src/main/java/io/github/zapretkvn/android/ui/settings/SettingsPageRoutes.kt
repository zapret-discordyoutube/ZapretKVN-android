package io.github.zapretkvn.android.ui.settings

import io.github.zapretkvn.android.slots.ServerRef
import io.github.zapretkvn.masking.merge.MaskingSettings
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.network.CurrentWifiSsidReader
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.AppNavigation
import io.github.zapretkvn.android.vpn.VpnConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
/** Сторона Android: проверка разрешения и чтение имени текущей сети. */
@Composable
internal fun AutomationRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var readingCurrentWifi by remember { mutableStateOf(false) }
    var wifiMessage by remember { mutableStateOf<WifiMessage?>(null) }
    var locationPermissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    fun addCurrentWifi() {
        scope.launch {
            readingCurrentWifi = true
            wifiMessage = null
            val ssid = withContext(Dispatchers.IO) {
                runCatching { CurrentWifiSsidReader(context).read() }.getOrNull()
            }
            wifiMessage = if (ssid == null) {
                WifiMessage.nameUnavailable()
            } else {
                deps.profiles.settings.addTrustedWifi(ssid)
                WifiMessage.added(ssid)
            }
            readingCurrentWifi = false
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        locationPermissionGranted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        if (locationPermissionGranted) addCurrentWifi() else wifiMessage = WifiMessage.permissionDenied()
    }

    AutomationScreen(
        contentPadding = padding,
        settings = settings.networkAutomation,
        readingCurrentWifi = readingCurrentWifi,
        wifiMessage = wifiMessage,
        onEnabledChange = deps.profiles.settings::setNetworkAutomationEnabled,
        onTransportChange = deps.profiles.settings::setUseVpnOnNetwork,
        onPauseOnTrustedChange = deps.profiles.settings::setPauseOnTrustedWifi,
        onAddCurrentWifi = {
            if (locationPermissionGranted) {
                addCurrentWifi()
            } else {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                    ),
                )
            }
        },
        onAddWifi = deps.profiles.settings::addTrustedWifi,
        onRemoveWifi = deps.profiles.settings::removeTrustedWifi,
        externalControl = settings.externalControl,
        onExternalControlChange = deps.profiles.settings::setExternalControlEnabled,
        onExternalControlNewToken = deps.profiles.settings::regenerateExternalControlToken,
    )
}

@Composable
internal fun DnsRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    var cacheClearRequested by rememberSaveable { mutableStateOf(false) }
    DnsScreen(
        contentPadding = padding,
        dnsMode = settings.dnsMode,
        appsFamily = settings.appsFamily,
        dnsOverride = settings.dnsOverride,
        cacheClearRequested = cacheClearRequested,
        onDnsModeChange = deps.profiles.settings::setDnsMode,
        onAppsFamilyChange = deps.profiles.settings::setAppsFamily,
        onOverrideEnabledChange = deps.profiles.settings::setDnsOverrideEnabled,
        onOverrideSave = deps.profiles.settings::setDnsOverride,
        onClearCache = {
            cacheClearRequested = true
            deps.vpn.clearDnsCache()
        },
    )
}

@Composable
internal fun ServiceChecksRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    ServiceChecksScreen(
        contentPadding = padding,
        selected = settings.serviceChecks,
        onToggle = deps.profiles.settings::setServiceCheck,
    )
}

@Composable
internal fun HidingRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    HidingScreen(
        contentPadding = padding,
        options = settings.vpnHiding,
        onBlockLocalEndpointsChange = deps.profiles.settings::setVpnHidingBlockLocalEndpoints,
        onNeutralSessionNameChange = deps.profiles.settings::setVpnHidingNeutralSessionName,
        onMtuModeChange = deps.profiles.settings::setVpnHidingTunMtuMode,
    )
}

@Composable
internal fun DiagnosticsRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    ReportDiagnosticsShown(nav)
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val diagnostics by deps.vpn.diagnostics.collectAsStateWithLifecycle()
    DiagnosticsScreen(
        contentPadding = padding,
        appInfo = CurrentAppInfo,
        vpnState = vpnState,
        diagnostics = diagnostics,
        onCreateDiagnosticShare = deps.createDiagnosticShare,
        onRunPathTest = deps.runPathTest,
        onResolveSupportUrl = deps.resolveSupportUrl,
        onClearDnsCache = deps.vpn::clearDnsCache,
        installCode = deps.installCode,
    )
}

@Composable
internal fun UpdatesRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    // Презентер вызывается в потоке, а не в composable: при загрузке состояние
    // меняется часто, и пересчёт нужен один раз на значение.
    val ui by remember(deps.updates) {
        deps.updates.state.map(::presentUpdate)
    }.collectAsStateWithLifecycle(
        initialValue = remember(deps.updates) { presentUpdate(deps.updates.state.value) },
    )
    val channel = settings.updateChannel
    UpdatesScreen(
        contentPadding = padding,
        currentVersion = CurrentAppInfo.versionName,
        channel = channel,
        ui = ui,
        onChannelChange = deps.profiles.settings::setUpdateChannel,
        onCheck = { deps.updates.check(channel) },
        onDownload = deps.updates::download,
        onInstall = deps.installUpdate,
        onCancel = deps.updates::cancelAndDelete,
    )
}

/** «Дополнительно»: страницы и вид редактора JSON. */
@Composable
internal fun AdvancedRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    val settings by rememberUiSettings(deps)
    val warpSpotlight by io.github.zapretkvn.android.ui.home.WarpOfferSpotlight.requested.collectAsStateWithLifecycle()
    AdvancedScreen(
        contentPadding = padding,
        hidingSummary = vpnHidingSummary(settings.vpnHiding),
        rawEditorLineWrap = settings.rawEditorLineWrap,
        serverIpv6First = settings.serverIpv6First,
        warpEntryHop = settings.warpEntryHop,
        blockQuic = settings.blockQuic,
        resetStalledFlows = settings.resetStalledFlows,
        youtubeSwitch = settings.youtubeSwitch,
        serviceSlots = settings.serviceSlots,
        onOpenPage = { page -> nav.openSettingsPage(page.id) },
        onRawEditorLineWrapChange = deps.profiles.settings::setRawEditorLineWrap,
        onServerIpv6FirstChange = deps.profiles.settings::setServerIpv6First,
        onWarpEntryHopChange = deps.profiles.settings::setWarpEntryHop,
        onBlockQuicChange = deps.profiles.settings::setBlockQuic,
        onResetStalledFlowsChange = deps.profiles.settings::setResetStalledFlows,
        onYoutubeSwitchChange = deps.profiles.settings::setYoutubeSwitch,
        onServiceSlotsChange = deps.profiles.settings::setServiceSlots,
        lanShare = settings.lanShare,
        lanShareText = lanShareText(settings),
        onLanShareChange = deps.profiles.settings::setLanShare,
        onLanShareRenew = deps.profiles.settings::renewLanShareLogin,
        highlightWarp = warpSpotlight,
        onWarpHighlightHandled = io.github.zapretkvn.android.ui.home.WarpOfferSpotlight::clear,
    )
}

@Composable
internal fun rememberMaskingSettings(deps: AppDependencies): State<MaskingSettings> =
    remember(deps.masking) { deps.masking.settings }.collectAsStateWithLifecycle(initialValue = MaskingSettings.OFF)

@Composable
internal fun MaskingRoute(deps: AppDependencies, padding: PaddingValues) {
    val settings by rememberMaskingSettings(deps)
    val profiles by deps.profiles.state.collectAsStateWithLifecycle()
    val activeId = profiles.settings.activeProfileId
    val tuneState by deps.maskingTuner.state.collectAsStateWithLifecycle()
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val servers = remember(profiles.serverSummaries, activeId, settings.overrides) {
        val summary = activeId?.let(profiles.serverSummaries::get)
        summary?.primaryGroup?.options.orEmpty().map { option ->
            val key = ServerRef(checkNotNull(activeId), option.tag).encode()
            MaskingServer(key = key, name = option.tag, type = option.type, override = settings.overrideFor(key))
        }
    }
    MaskingScreen(
        contentPadding = padding,
        settings = settings,
        onEnabledChange = deps.masking::setEnabled,
        onApply = deps.masking::setGlobal,
        servers = servers,
        onOverride = deps.masking::setOverride,
        tune = MaskingTune(
            state = tuneState,
            canStart = vpnState is VpnConnectionState.Connected,
            onStart = deps.maskingTuner::start,
            onCancel = deps.maskingTuner::cancel,
            onKeep = deps.maskingTuner::keep,
            onDismiss = deps.maskingTuner::dismiss,
        ),
    )
}

/** What another device of the home network types in: the address of this device, the port and the login (owner 2026-12-18). */
internal fun lanShareText(settings: io.github.zapretkvn.android.ui.UiSettings): String {
    if (settings.lanSharePassword.isEmpty()) return "Логин появится после включения"
    val address = io.github.zapretkvn.android.importer.PhoneSendServer.localAddress()?.hostAddress
        ?: return "Устройство сейчас не в домашней сети (Wi-Fi или кабель): раздавать некуда"
    return "Прокси SOCKS5 или HTTP: $address, порт ${settings.lanSharePort}\nЛогин: ${settings.lanShareUser}\nПароль: ${settings.lanSharePassword}\n" +
        "Ссылка: socks5://${settings.lanShareUser}:${settings.lanSharePassword}@$address:${settings.lanSharePort}\nНажмите, чтобы сменить логин и пароль."
}
