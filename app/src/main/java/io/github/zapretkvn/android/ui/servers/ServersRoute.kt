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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.clientreports.ComplaintProblem
import io.github.zapretkvn.clientreports.ComplaintResource
import io.github.zapretkvn.clientreports.ComplaintState
import io.github.zapretkvn.clientreports.LineMark
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.uimodel.formatAge
import io.github.zapretkvn.core.uimodel.formatMoment
import kotlinx.coroutines.launch
import io.github.zapretkvn.android.engines.failover.LineScopes
import io.github.zapretkvn.clientreports.BreakWords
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
    // Marks of our lines: asked by the events of this screen (opened, returned to, a check of the servers), never by a timer.
    val lines = deps.serviceLines
    val marksRevision by lines.lineMarks.collectAsStateWithLifecycle()
    var shownAgain by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        lines.askLineMarks()
        shownAgain++
    }
    LaunchedEffect(groupsForUi) { lines.askLineMarks() }
    val types = remember(groupsForUi, state.serverSummaries, activeId) {
        val saved = activeId?.let(state.serverSummaries::get)?.groups.orEmpty().flatMap { group -> group.options.map { it.tag to it.type } }
        (saved + groupsForUi.flatMap { group -> group.items.map { it.tag to it.type } }).toMap()
    }
    val serviceNotes = remember(types, marksRevision, shownAgain, groupsForUi) { serviceNotes(types, lines, System.currentTimeMillis()) }
    // The words come with the list itself (also with an unchanged one): read again when the profiles or the marks changed.
    val lineNotes = remember(types, marksRevision, shownAgain, state.profiles) { types.keys.mapNotNull { tag -> LineScopes.words(tag)?.let { tag to it } }.toMap() }
    val packets = remember(types, marksRevision, shownAgain, state.profiles) { types.filterValues { it == "naive" }.keys.associateWith(LineScopes::takesPackets) }
    val ui = remember(
        serviceNotes, lineNotes, packets,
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
                    ended = info.endedAtMillis > 0, renewUrl = info.renewUrl, renewWebUrl = info.renewWebUrl,
                )
            },
            serviceNotes = serviceNotes,
            lineNotes = lineNotes,
            packets = packets,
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
        hideServerAddresses = state.settings.hideServerAddresses,
    )
    val uriHandler = LocalUriHandler.current
    var openedLine by remember { mutableStateOf<String?>(null) }
    val actions = remember(deps, nav) {
        ServersScreenActions(
            onMore = { row ->
                lines.askLineMarks()
                openedLine = row.key
            },
            onSelect = select,
            onMeasure = deps.vpn::measureGroup,
            onStopMeasure = deps.vpn::stopMeasuring,
            onMeasureSpeed = deps.vpn::measureSpeed,
            // Owner 2026-12-19: subscriptions have their own tab; the small name in the top bar opens it.
            onOpenProfiles = nav.openProfiles,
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
    val line = (ui as? ServersUi.Content)?.groups?.flatMap { it.rows }?.firstOrNull { it.key == openedLine && it.ours }
    if (line != null) {
        ModalBottomSheet(
            onDismissRequest = { openedLine = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            val saved = activeId?.let(savedLatency::get)?.get(line.tag)
            LineSheet(deps, line, types[line.tag], connected = live && line.selected, saved = saved, onAllBreaks = {
                openedLine = null
                nav.openSettingsPage(io.github.zapretkvn.android.ui.settings.SettingsPage.Breaks.id)
            })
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
}

private fun serviceNotes(types: Map<String, String>, lines: io.github.zapretkvn.android.clientreports.ServiceLines, now: Long): Map<String, ServiceNoteUi?> =
    types.filter { (tag, type) -> lines.isOurs(tag, type) }.mapValues { (tag, type) ->
        lines.lineState(tag, type)?.let { state ->
            ServiceNoteUi(
                state.marks.map { ServiceMarkUi(it.word, it.known, if (it.code == LineMark.Down.code) Tone.Bad else Tone.Warning) },
                checked = if (state.old(now)) formatMoment(state.checkedAtMillis, now).let { if (it.length == 5) "в $it" else it } else formatAge(now - state.checkedAtMillis),
                from = if (state.old(now)) formatMoment(state.checkedAtMillis, now) else null,
                known = state.known,
                leaving = state.leaving?.let { ServiceLeavingUi(it.word, it.dayAhead(now)) },
            )
        }
    }

private val COMPLAINT_REASONS = ComplaintProblem.entries.map { problem ->
    ComplaintChoiceUi(
        problem.code,
        problem.word,
        if (problem == ComplaintProblem.Resource) ComplaintResource.entries.map { ComplaintChoiceUi(it.code, it.word, typed = it == ComplaintResource.Other) } else emptyList(),
    )
}

/** Own measurements go with a complaint only while they still say something about now. */
private const val MEASURED_FRESH_MILLIS = 60 * 60_000L

@Composable
private fun LineSheet(
    deps: AppDependencies,
    row: ServerRowUi,
    type: String?,
    connected: Boolean,
    saved: io.github.zapretkvn.android.network.probes.PersistedServerLatency?,
    onAllBreaks: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var sentId by androidx.compose.runtime.saveable.rememberSaveable(row.key) { mutableStateOf<String?>(null) }
    val states by deps.serviceLines.complaintState.collectAsStateWithLifecycle()
    ServerLineSheet(
        row = row,
        reasons = COMPLAINT_REASONS,
        progress = sentId?.let { id ->
            when (states[id]) {
                ComplaintState.Accepted -> ComplaintProgressUi.Accepted
                ComplaintState.Refused -> ComplaintProgressUi.Refused
                ComplaintState.Sending -> ComplaintProgressUi.Sending
                // Not known any more: the program was restarted, the complaint is on disk or already gone.
                ComplaintState.Waiting, null -> ComplaintProgressUi.Waiting
            }
        },
        onComplain = { problem, resource, words ->
            val now = System.currentTimeMillis()
            sentId = deps.serviceLines.complain(
                row.tag, type,
                ComplaintProblem.entries.first { it.code == problem },
                ComplaintResource.entries.firstOrNull { it.code == resource },
                words, connected,
                pingMillis = saved?.relay?.takeIf { now - it.measuredAtEpochMillis in 0..MEASURED_FRESH_MILLIS }?.millis,
                speedKbit = saved?.speed?.takeIf { now - it.measuredAtEpochMillis in 0..MEASURED_FRESH_MILLIS }?.bytesPerSecond?.let { (it * 8 / 1000).coerceAtMost(10_000_000).toInt() },
            )
        },
        onSupport = { scope.launch { runCatching { uriHandler.openUri(deps.resolveSupportUrl()) } } },
        quality = remember(row.tag, type) { lineQualityUi(deps.serviceLines.lineState(row.tag, type)?.quality, System.currentTimeMillis()) },
        own = remember(row.tag) { ownBreaksUi(deps.breaks, row.tag, System.currentTimeMillis()) },
        onAllBreaks = onAllBreaks,
    )
}

internal fun lineQualityUi(quality: io.github.zapretkvn.clientreports.LineQuality?, now: Long): LineQualityUi {
    val fresh = quality?.takeIf { it.fresh(now) } ?: return LineQualityUi("нет свежих данных", Tone.Neutral, emptyList(), null)
    val tone = when (fresh.level) {
        "good" -> Tone.Good
        "fair" -> Tone.Warning
        else -> Tone.Bad
    }
    return LineQualityUi(BreakWords.level(fresh), tone, BreakWords.rows(fresh), "По данным сервиса, ${formatAge(now - fresh.atMillis)}")
}

internal fun ownBreaksUi(history: io.github.zapretkvn.clientreports.BreakHistory, tag: String, now: Long): OwnBreaksUi {
    val week = history.since(now - 7L * 24 * 60 * 60_000, tag)
    val longest = week.maxByOrNull { it.seconds } ?: return OwnBreaksUi("За 7 дней обрывов не было.", emptyList())
    return OwnBreaksUi(
        "${BreakWords.times(week.size)} за 7 дней",
        listOf(
            "Самый долгий" to "${BreakWords.length(longest.seconds)}, ${BreakWords.moment(longest.atMillis)}",
            "Из-за вашего интернета" to "${week.count { it.end == io.github.zapretkvn.clientreports.BreakEnd.OwnNetwork }} из ${week.size}",
        ),
    )
}

/**
 * The «Подписки» tab (owner 2026-12-19: subscriptions have a tab of their own before «Серверы» and are not mixed into the server list).
 * Choose, refresh, rename, set up or delete a subscription here; what its provider said (traffic, paid-until, notice, support) is on
 * its card. The tab title comes from the tabs scaffold.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionsRoute(deps: AppDependencies, nav: AppNavigation, padding: PaddingValues) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val importer = rememberProfileImporter(
        viewModel = deps.profiles,
        hideServerAddresses = state.settings.hideServerAddresses,
    )
    var deleteTarget by remember { mutableStateOf<ProfileCardUi?>(null) }
    var renameTarget by remember { mutableStateOf<ProfileCardUi?>(null) }
    var addSheetOpen by remember { mutableStateOf(false) }
    val renewAction = rememberRenewAction(deps)
    val uriHandler = LocalUriHandler.current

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
    val providers = remember(state.providerInfo) {
        val now = System.currentTimeMillis()
        state.providerInfo.mapNotNull { (id, info) ->
            providerLine(
                ProviderFacts(
                    hasUsage = info.hasUsage, hasTraffic = info.hasTraffic, usedBytes = info.usedBytes, totalBytes = info.totalBytes,
                    expireEpochSeconds = info.expireEpochSeconds, announce = info.announce,
                    supportUrl = info.supportUrl, webPageUrl = info.webPageUrl, movedTo = info.movedNotice,
                    ended = info.endedAtMillis > 0, renewUrl = info.renewUrl, renewWebUrl = info.renewWebUrl,
                ),
                now,
            )?.let { id to it }
        }.toMap()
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
            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
            onRefreshNow = deps.profiles::refreshNow,
            onRenew = renewAction,
        )
    }

    Box(Modifier.fillMaxSize()) {
        ProfilesScreen(
            sections = sections,
            busy = state.busy,
            importer = importer,
            actions = actions,
            contentPadding = padding,
            providers = providers,
        )
        if (sections.isNotEmpty()) {
            ExtendedFloatingActionButton(
                onClick = { addSheetOpen = true },
                icon = { Icon(ZapretIcons.Add, contentDescription = null) },
                text = { Text("Добавить") },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(padding)
                    .padding(Spacing.l)
                    .testTag("subscriptions-add"),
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
