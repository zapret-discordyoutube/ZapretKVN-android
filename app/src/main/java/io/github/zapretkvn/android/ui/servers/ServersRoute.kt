package io.github.zapretkvn.android.ui.servers

import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.ui.AppNavigation
import io.github.zapretkvn.android.ui.FavoriteServers
import io.github.zapretkvn.android.ui.SubscriptionAutoUpdate
import io.github.zapretkvn.android.ui.nav.AppTab
import io.github.zapretkvn.android.vpn.RuntimeSelectorGroup
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.ZapretTopBar
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform

/** Задержки приходят пачками; список обновляем не чаще 4 раз в секунду. */
private const val UPDATE_PERIOD_MILLIS = 250L

private fun <T> Flow<T>.throttleLatest(periodMillis: Long): Flow<T> =
    conflate().transform { value ->
        emit(value)
        delay(periodMillis)
    }

/** Выбор сервера, ждущий открытия «сервер-пикера» профиля (офлайн-выбор). */
private data class PendingSelect(val profileId: String, val groupTag: String, val serverTag: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    val profiles = deps.profiles
    val state by profiles.state.collectAsStateWithLifecycle()
    val savedLatency by profiles.serverLatency.collectAsStateWithLifecycle()
    val hostCountries by profiles.serverCountries.collectAsStateWithLifecycle()
    val vpnState by deps.vpn.state.collectAsStateWithLifecycle()
    val initialGroups = remember(deps.vpn) { deps.vpn.selectorGroups.value }
    val runtimeFlow = remember(deps.vpn) { deps.vpn.selectorGroups.throttleLatest(UPDATE_PERIOD_MILLIS) }
    val runtimeGroups by runtimeFlow.collectAsStateWithLifecycle(initialValue = initialGroups)

    val activeId = state.settings.activeProfileId
    val live = (vpnState as? VpnConnectionState.Connected)?.profileId == activeId && activeId != null
    val groupsForUi: List<RuntimeSelectorGroup> = if (live) runtimeGroups else emptyList()
    val favorites = remember(state.settings.favoriteServers, activeId) {
        FavoriteServers.of(state.settings.favoriteServers, activeId)
    }
    val ui = remember(
        state.profiles, activeId, state.serverSummaries, savedLatency,
        groupsForUi, live, state.hideActiveAddresses, hostCountries, favorites,
        state.refreshableProfileIds, state.settings.subscriptionAutoUpdateHours, state.serviceProfileIds, state.providerInfo,
    ) {
        buildServersUi(
            profiles = state.profiles,
            activeProfileId = activeId,
            summaries = state.serverSummaries,
            savedLatency = savedLatency,
            runtimeGroups = groupsForUi,
            live = live,
            hideAddresses = state.hideActiveAddresses,
            nowEpochMillis = System.currentTimeMillis(),
            hostCountries = state.hostCountriesFor(activeId, hostCountries),
            favorites = favorites,
            autoUpdate = SubscriptionAutoUpdate.shortLabel(state.settings.subscriptionAutoUpdateHours),
            subscriptionIds = state.refreshableProfileIds,
            speeds = activeId?.let { id -> savedLatency[id].orEmpty().mapNotNull { (tag, e) -> e.speed?.let { tag to it.bytesPerSecond } }.toMap() }.orEmpty(),
            provider = activeId?.let(state.providerInfo::get)?.let { info ->
                ProviderFacts(
                    hasUsage = info.hasUsage, hasTraffic = info.hasTraffic, usedBytes = info.usedBytes, totalBytes = info.totalBytes,
                    expireEpochSeconds = info.expireEpochSeconds, announce = info.announce,
                    supportUrl = info.supportUrl, webPageUrl = info.webPageUrl, movedTo = info.movedNotice,
                )
            },
        )
    }

    // Офлайн-выбор в ProfilesViewModel работает через «пикер» профиля: сначала он
    // открывается, потом выбирается сервер, потом пикер закрывается. Так шторка
    // Главной не вспыхивает чужим состоянием.
    val latestState by rememberUpdatedState(state)
    val latestLive by rememberUpdatedState(live)
    var pending by remember { mutableStateOf<PendingSelect?>(null) }
    var ownsPicker by remember { mutableStateOf(false) }

    val select: (String, String) -> Unit = remember(deps) {
        { groupTag, serverTag ->
            val current = latestState
            val profileId = current.settings.activeProfileId
            if (profileId != null && !current.busy) {
                if (latestLive) {
                    deps.vpn.selectOutbound(profileId, groupTag, serverTag)
                } else if (current.serverPicker?.profileId == profileId) {
                    deps.profiles.selectProfileServer(groupTag, serverTag)
                } else {
                    pending = PendingSelect(profileId, groupTag, serverTag)
                    ownsPicker = true
                    deps.profiles.openServerPicker(profileId)
                }
            }
        }
    }
    LaunchedEffect(pending, state.busy, state.serverPicker?.profileId) {
        val request = pending ?: return@LaunchedEffect
        if (state.serverPicker?.profileId == request.profileId) {
            pending = null
            deps.profiles.selectProfileServer(request.groupTag, request.serverTag)
        } else if (!state.busy && state.serverPicker == null && ownsPicker) {
            // Открытие не удалось (сообщение уже показано): выбор не ждём.
            pending = null
            ownsPicker = false
        }
    }
    LaunchedEffect(pending, state.busy, state.serverPicker) {
        if (ownsPicker && pending == null && !state.busy && state.serverPicker != null) {
            deps.profiles.dismissServerPicker()
            ownsPicker = false
        }
    }
    DisposableEffect(deps) {
        onDispose { if (ownsPicker) deps.profiles.dismissServerPicker() }
    }

    val importer = rememberProfileImporter(
        viewModel = deps.profiles,
        subscriptionLinkPrompt = state.subscriptionLinkPrompt,
        hideServerAddresses = state.settings.hideServerAddresses,
    )
    var subscriptionsOpen by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ProfileCardUi?>(null) }
    var renameTarget by remember { mutableStateOf<ProfileCardUi?>(null) }
    val uriHandler = LocalUriHandler.current
    val actions = remember(deps, nav) {
        ServersScreenActions(
            onSelect = select,
            onMeasure = deps.vpn::measureGroup,
            onStopMeasure = deps.vpn::stopMeasuring,
            onMeasureSpeed = deps.vpn::measureSpeed,
            // One switcher at the top (owner 2026-12-13): the sheet of subscriptions instead of the «Профили» screen.
            onOpenProfiles = { subscriptionsOpen = true },
            onRefreshProfile = deps.profiles::refreshNow,
            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
            onOpenEditor = deps.profiles::openEditor,
            onFavorite = { tag, favorite ->
                latestState.settings.activeProfileId?.let { profileId ->
                    deps.profiles.settings.setFavoriteServer(profileId, tag, favorite)
                }
            },
            onSort = { sort -> deps.profiles.settings.setServerSort(sort.name) },
            onCompact = { enabled -> deps.profiles.settings.setCompactServerRows(enabled) },
            onGrouping = { mode -> deps.profiles.settings.setServerGrouping(mode) },
        )
    }
    var addSheetOpen by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        ServersScreen(
            ui = ui,
            busy = state.busy,
            importer = importer,
            actions = actions,
            contentPadding = padding,
            scrollToTop = nav.navigator.reselections(AppTab.Servers),
            savedSort = ServerSort.entries.firstOrNull { it.name == state.settings.serverSort } ?: ServerSort.Subscription,
            compactRows = state.settings.compactServerRows,
            savedGrouping = state.settings.serverGrouping,
        )
        // Always on screen: with hundreds of servers the key or subscription used to be reachable only through
        // «Профили» → «Добавить» (owner report 2026-11-27, "very hard to paste a regular key or subscription").
        run {
            ExtendedFloatingActionButton(
                onClick = { addSheetOpen = true },
                icon = { Icon(ZapretIcons.Add, contentDescription = null) },
                text = { Text("Добавить") },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(padding)
                    .padding(Spacing.l)
                    .testTag("servers-add"),
            )
        }
    }
    if (addSheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { addSheetOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            AddServerSheet(
                enabled = !state.busy,
                importer = importer,
                onLink = deps.profiles::importLink,
                onChosen = { addSheetOpen = false },
            )
        }
    }
    val hostCountriesAll by deps.profiles.serverCountries.collectAsStateWithLifecycle()
    val sections = remember(
        state.profiles, state.serverSummaries, activeId, state.refreshableProfileIds, hostCountriesAll, state.serviceProfileIds,
    ) {
        profileSections(
            profiles = state.profiles,
            summaries = state.serverSummaries,
            activeProfileId = activeId,
            refreshableIds = state.refreshableProfileIds,
            nowEpochMillis = System.currentTimeMillis(),
            hostCountries = hostCountriesAll,
            serviceIds = state.serviceProfileIds,
        )
    }
    if (subscriptionsOpen) {
        ModalBottomSheet(
            onDismissRequest = { subscriptionsOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            SubscriptionsSheet(
                sections = sections,
                busy = state.busy,
                onSelect = { id ->
                    subscriptionsOpen = false
                    if (id != activeId) deps.profiles.selectProfile(id)
                },
                onEdit = { card ->
                    subscriptionsOpen = false
                    if (card.refreshable) deps.profiles.openSubscriptionSettings(card.id) else renameTarget = card
                },
                onAdd = {
                    subscriptionsOpen = false
                    addSheetOpen = true
                },
            )
        }
    }
    deleteTarget?.let { profile ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Удалить профиль?") },
            text = { Text("${profile.name} и его backup будут удалены безвозвратно.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deps.profiles.deleteProfile(profile.id)
                        deleteTarget = null
                    },
                ) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Отмена") } },
        )
    }
    renameTarget?.let { profile ->
        RenameDialog(
            initialName = profile.name,
            onDismiss = { renameTarget = null },
            onRename = { name ->
                deps.profiles.renameProfile(profile.id, name)
                renameTarget = null
            },
            onRawJson = {
                renameTarget = null
                deps.profiles.openEditor(profile.id)
            },
            onDelete = {
                renameTarget = null
                deleteTarget = profile
            },
        )
    }
    state.subscriptionSettings?.let { settings ->
        SubscriptionSettingsDialog(
            settings = settings,
            hideServerAddresses = state.settings.hideServerAddresses,
            busy = state.busy,
            onDismiss = deps.profiles::closeSubscriptionSettings,
            onSave = deps.profiles::saveSubscriptionSettings,
            onRawJson = {
                deps.profiles.closeSubscriptionSettings()
                deps.profiles.openEditor(settings.profileId)
            },
            onDelete = {
                deps.profiles.closeSubscriptionSettings()
                deleteTarget = sections.flatMap { it.cards }.firstOrNull { it.id == settings.profileId }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesRoute(deps: AppDependencies, nav: AppNavigation) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val importer = rememberProfileImporter(
        viewModel = deps.profiles,
        subscriptionLinkPrompt = state.subscriptionLinkPrompt,
        hideServerAddresses = state.settings.hideServerAddresses,
    )
    var deleteTarget by remember { mutableStateOf<ProfileCardUi?>(null) }
    var renameTarget by remember { mutableStateOf<ProfileCardUi?>(null) }
    var addSheetOpen by remember { mutableStateOf(false) }

    val activeId = state.settings.activeProfileId
    val hostCountries by deps.profiles.serverCountries.collectAsStateWithLifecycle()
    val sections = remember(
        state.profiles, state.serverSummaries, activeId, state.refreshableProfileIds, hostCountries,
        state.serviceProfileIds,
    ) {
        profileSections(
            profiles = state.profiles,
            summaries = state.serverSummaries,
            activeProfileId = activeId,
            refreshableIds = state.refreshableProfileIds,
            nowEpochMillis = System.currentTimeMillis(),
            hostCountries = hostCountries,
            serviceIds = state.serviceProfileIds,
        )
    }
    val latestActive by rememberUpdatedState(activeId)
    val actions = remember(deps, nav) {
        ProfileActions(
            onSelect = { id -> if (id != latestActive) deps.profiles.selectProfile(id) },
            onServers = { id ->
                if (id != latestActive) deps.profiles.selectProfile(id)
                nav.switchTab(AppTab.Servers)
            },
            onRefresh = deps.profiles::refreshSubscription,
            onRename = { renameTarget = it },
            onSubscriptionSettings = deps.profiles::openSubscriptionSettings,
            onRawJson = deps.profiles::openEditor,
            onDelete = { deleteTarget = it },
        )
    }

    Scaffold(
        topBar = { ZapretTopBar(title = "Профили", onBack = nav.back) },
        floatingActionButton = {
            if (sections.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = { addSheetOpen = true },
                    icon = { Icon(ZapretIcons.Add, contentDescription = null) },
                    text = { Text("Добавить") },
                )
            }
        },
    ) { padding ->
        ProfilesScreen(
            sections = sections,
            busy = state.busy,
            importer = importer,
            actions = actions,
            contentPadding = padding,
        )
    }

    if (addSheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { addSheetOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            AddServerSheet(
                enabled = !state.busy,
                importer = importer,
                onLink = deps.profiles::importLink,
                onChosen = { addSheetOpen = false },
            )
        }
    }

    deleteTarget?.let { profile ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Удалить профиль?") },
            text = { Text("${profile.name} и его backup будут удалены безвозвратно.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deps.profiles.deleteProfile(profile.id)
                        deleteTarget = null
                    },
                ) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Отмена") } },
        )
    }
    renameTarget?.let { profile ->
        RenameDialog(
            initialName = profile.name,
            onDismiss = { renameTarget = null },
            onRename = { name ->
                deps.profiles.renameProfile(profile.id, name)
                renameTarget = null
            },
        )
    }
    state.subscriptionSettings?.let { settings ->
        SubscriptionSettingsDialog(
            settings = settings,
            hideServerAddresses = state.settings.hideServerAddresses,
            busy = state.busy,
            onDismiss = deps.profiles::closeSubscriptionSettings,
            onSave = deps.profiles::saveSubscriptionSettings,
        )
    }
}

