package io.github.zapretkvn.android.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.BasicText
import io.github.zapretkvn.android.masking.MaskingActions
import io.github.zapretkvn.android.masking.MaskingTuner
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.zapretkvn.android.vpn.runtime.RestartTriggers
import io.github.zapretkvn.android.apps.AppsViewModel
import io.github.zapretkvn.android.profiles.ProfilesViewModel
import io.github.zapretkvn.android.routing.RoutingViewModel
import io.github.zapretkvn.android.ui.nav.AppTab
import io.github.zapretkvn.android.ui.nav.Navigator
import io.github.zapretkvn.android.ui.nav.Route
import io.github.zapretkvn.android.ui.nav.rememberNavigator
import io.github.zapretkvn.android.ui.routing.RoutingRoute
import io.github.zapretkvn.android.ui.servers.ImportPreviewDialog
import io.github.zapretkvn.android.ui.servers.SubscriptionPromptHost
import io.github.zapretkvn.android.ui.servers.SubscriptionsRoute
import io.github.zapretkvn.android.ui.servers.ServersRoute
import io.github.zapretkvn.android.ui.services.ServiceAppPicker
import io.github.zapretkvn.android.ui.services.ServicesRoute
import io.github.zapretkvn.android.ui.aboutus.AboutUsScreen
import io.github.zapretkvn.android.ui.settings.SettingsPage
import io.github.zapretkvn.android.ui.settings.SettingsPageRoute
import io.github.zapretkvn.android.ui.settings.SettingsRoute
import io.github.zapretkvn.android.ui.update.HomeWithUpdateBanner
import io.github.zapretkvn.android.updates.UpdateController
import io.github.zapretkvn.android.vpn.runtime.SettingRestart
import io.github.zapretkvn.android.vpn.VpnController
import io.github.zapretkvn.core.designsystem.Motion
import io.github.zapretkvn.core.designsystem.ZapretTopBar
import io.github.zapretkvn.android.network.probes.services.ServiceAvailabilityState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/** «Ошибки и предупреждения»: the list is made only for a screen that looks at it, [version] says that it changed. */
class ProblemsPort(
    val version: kotlinx.coroutines.flow.StateFlow<Int>,
    val list: () -> List<io.github.zapretkvn.clientreports.Problem>,
    val clear: () -> Unit,
) {
    companion object {
        val Empty = ProblemsPort(kotlinx.coroutines.flow.MutableStateFlow(0), { emptyList() }, {})
    }
}

/**
 * Всё, что нужно интерфейсу от Activity: ViewModel, контроллеры и действия,
 * которые требуют системных разрешений (запуск VPN, установка обновления).
 */
class AppDependencies(
    val profiles: ProfilesViewModel,
    val apps: AppsViewModel,
    val routing: RoutingViewModel,
    val vpn: VpnController,
    val updates: UpdateController,
    val startVpn: (profileId: String) -> Unit,
    val restartVpn: () -> Unit,
    val installUpdate: () -> Unit,
    val createDiagnosticShare: suspend () -> Intent,
    /** «Проверить соединение»: проверка пути до серверов, возвращает окно отправки с одним журналом. */
    val runPathTest: suspend (Boolean, Boolean, (Int, Int) -> Unit) -> Intent = { _, _, _ -> Intent() },
    /** Страница обращений в поддержку: открытое зеркало сайта или входная страница Zapret Links (ждёт сеть). */
    val resolveSupportUrl: suspend () -> String,
    /** Проверка сервисов без VPN: результаты (только в памяти) и нажатие на карточку. */
    val directServices: StateFlow<ServiceAvailabilityState>,
    val checkServicesDirect: () -> Unit,
    /** «Маскировка»: общие настройки и выбор для отдельного сервера. */
    val masking: MaskingActions,
    val maskingTuner: MaskingTuner,
    /** Проверка пути и отчёт о последнем отказе; кнопка «Отправить отчёт». */
    val failureReport: StateFlow<io.github.zapretkvn.android.clientreports.FailureReport?>,
    /** Errors and warnings of the app with their type and severity, for the diagnostics page. */
    val problems: ProblemsPort = ProblemsPort.Empty,
    /** The install's short code (ClientReporter.installCode), shown on the failure card and in Settings › Diagnostics. */
    val installCode: String = "",
    /** The last result of each line tried, newest first (owner order 2026-12-03). */
    val lineResults: StateFlow<List<io.github.zapretkvn.android.clientreports.LineResult>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList()),
    val sendFailureReport: () -> Unit,
    /** Marks of our lines and «Сообщить о проблеме». */
    val serviceLines: io.github.zapretkvn.android.clientreports.ServiceLines,
    /** «Устройства»: the paired PC of the home network. */
    val deviceLink: io.github.zapretkvn.android.link.DeviceLinkController,
    /** The person's own history of breaks, thirty days, on this phone only. */
    val breaks: io.github.zapretkvn.clientreports.BreakHistory,
    /** The hint about a line that loses connections: shown once for every time the service says it. */
    internal val dropsHint: io.github.zapretkvn.android.engines.failover.DropsHint,
    internal val fullHint: io.github.zapretkvn.android.engines.failover.FullHint,
    /** A quick link asked to disconnect: the question is on the screen. */
    val disconnectAsked: kotlinx.coroutines.flow.MutableStateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false),
)

/** Prefix of a page request that names a tab ([AppTab]) and not a page of the settings. */
internal const val TAB_REQUEST = "tab:"

/** Действия навигации, общие для экранов. */
class AppNavigation(
    val navigator: Navigator,
    val openAppPicker: (AppPickerMode) -> Unit,
    val openProfiles: () -> Unit,
    val openSettingsPage: (String) -> Unit,
    val switchTab: (AppTab) -> Unit,
    val back: () -> Unit,
    /** Экран диагностики сообщает о своей видимости — от неё зависит поток логов. */
    val setDiagnosticsShown: (Boolean) -> Unit,
)

/**
 * Корень интерфейса. Сам почти ничего не читает: каждая вкладка и каждый
 * «хост» (сообщения, обновление, импорт) собирают свои потоки сами, поэтому
 * частые события VPN перерисовывают только свой участок экрана.
 */
@Composable
fun ZapretRoot(deps: AppDependencies) {
    val navigator = rememberNavigator()
    val snackbarHostState = remember { SnackbarHostState() }
    var diagnosticsShown by rememberSaveable { mutableStateOf(false) }
    val editorOpen by remember(deps.profiles) {
        deps.profiles.state.map { it.editor != null }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)

    val nav = remember(navigator) {
        AppNavigation(
            navigator = navigator,
            openAppPicker = { mode ->
                deps.apps.refresh()
                navigator.push(Route.AppPicker(mode))
            },
            // Owner 2026-12-19: subscriptions are a tab of their own; every «choose a subscription» lands there.
            openProfiles = { navigator.switchTab(AppTab.Subscriptions) },
            openSettingsPage = { page -> navigator.push(Route.SettingsPage(page)) },
            switchTab = navigator::switchTab,
            back = { navigator.back() },
            setDiagnosticsShown = { diagnosticsShown = it },
        )
    }

    // Поток трафика и IP нужен только видимой Главной, поток логов — видимой
    // диагностике. Остановка Activity гасит оба.
    val homeVisible = !editorOpen && navigator.top == Route.Tab(AppTab.Home)
    LifecycleStartEffect(homeVisible) {
        deps.vpn.setHomeVisible(homeVisible)
        onStopOrDispose { deps.vpn.setHomeVisible(false) }
    }
    val diagnosticsVisible = !editorOpen && diagnosticsShown
    LifecycleStartEffect(diagnosticsVisible) {
        deps.vpn.setDiagnosticsVisible(diagnosticsVisible)
        onStopOrDispose { deps.vpn.setDiagnosticsVisible(false) }
    }

    // Пока приложение было в фоне, пользователь мог поставить новый Telegram: каталог
    // перечитывается до того, как он вернётся на Главную и нажмёт «Подключить».
    LifecycleStartEffect(deps.apps) {
        deps.apps.refreshIfPackagesChanged()
        onStopOrDispose { }
    }

    // A code of «Устройства» read by the scanner of the servers: the pairing goes on where the person can see it.
    LaunchedEffect(deps.deviceLink, nav) {
        deps.deviceLink.state.map { it.openPage }.distinctUntilChanged().collect { open ->
            if (!open) return@collect
            deps.deviceLink.pageOpened()
            val page = Route.SettingsPage(SettingsPage.Devices.id)
            if (navigator.top != page) navigator.push(page)
        }
    }

    // The page a notification leads to («Войдите в Tailscale снова»).
    LaunchedEffect(deps.vpn, nav) {
        deps.vpn.pageRequest.collect { id ->
            if (id == null) return@collect
            deps.vpn.requestPage(null)
            val tab = AppTab.entries.firstOrNull { id == TAB_REQUEST + it.name }
            if (tab != null) {
                navigator.switchTab(tab)
                return@collect
            }
            val page = Route.SettingsPage(id)
            if (navigator.top != page) navigator.push(page)
        }
    }

    MessagesHost(deps, snackbarHostState)
    DisconnectQuestion(deps)
    SettingQuestion(deps)

    Box(Modifier.fillMaxSize()) {
        if (editorOpen) {
            EditorRoute(deps, snackbarHostState)
        } else {
            BackHandler(enabled = navigator.canGoBack) { navigator.back() }
            AnimatedContent(
                targetState = navigator.top,
                transitionSpec = {
                    fadeIn(tween(Motion.QUICK)) togetherWith fadeOut(tween(Motion.QUICK))
                },
                contentKey = { route -> if (route is Route.Tab) "tabs" else Navigator.encode(route) },
                label = "route",
            ) { route ->
                when (route) {
                    is Route.Tab -> TabsScaffold(navigator, snackbarHostState) { tab, padding ->
                        when (tab) {
                            AppTab.Home -> HomeWithUpdateBanner(deps, nav, padding)
                            AppTab.Subscriptions -> SubscriptionsRoute(deps, nav, padding)
                            AppTab.Servers -> ServersRoute(deps, nav, padding)
                            AppTab.Services -> ServicesRoute(deps, nav, padding)
                            AppTab.Routing -> RoutingRoute(deps, nav, padding)
                            AppTab.Settings -> SettingsRoute(deps, nav, padding)
                        }
                    }
                    Route.AboutUs -> Scaffold(topBar = { ZapretTopBar(title = "О нас", onBack = nav.back) }) { padding ->
                        AboutUsScreen(padding)
                    }
                    is Route.AppPicker -> AppPickerRoute(deps, route.mode, onBack = nav.back)
                    is Route.SettingsPage -> SettingsPageRoute(deps, nav, route.page)
                }
            }
        }
        // Вкладки показывают сообщения над нижней панелью; вложенным экранам
        // нужен свой хост у нижнего края, иначе сообщение увидят только после возврата.
        if (!editorOpen && navigator.top !is Route.Tab) {
            SnackbarHost(
                snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .imePadding(),
            )
        }
        ImportHost(deps, nav)
    }
}

@Composable
private fun TabsScaffold(
    navigator: Navigator,
    snackbarHostState: SnackbarHostState,
    content: @Composable (AppTab, PaddingValues) -> Unit,
) {
    // Android TV (owner 2026-12-18): «Вверх» on the remote from a bottom tab found nothing above it (the tab's content lies under the bar
    // and the default search never entered it), so after a tab switch the content could not be reached. «Вверх» now goes into the
    // content explicitly, to what was focused there before or to its first control.
    val contentFocus = remember { FocusRequester() }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        modifier = Modifier.focusProperties { up = contentFocus },
                        selected = navigator.tab == tab,
                        onClick = { navigator.onTabClick(tab) },
                        icon = { Icon(tab.icon, contentDescription = tab.title) },
                        label = { TabLabel(tab.title) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().focusRequester(contentFocus).focusRestorer().focusGroup()) {
            AnimatedContent(
                targetState = navigator.tab,
                transitionSpec = {
                    fadeIn(tween(Motion.QUICK)) togetherWith fadeOut(tween(Motion.QUICK))
                },
                label = "tab",
            ) { tab ->
                // «Серверы» рисуют шапку сами: в ней поиск и сортировка.
                if (tab == AppTab.Servers) {
                    Box(Modifier.fillMaxSize()) { content(tab, padding) }
                } else {
                    TitledTab(tab.title, padding) { inner -> content(tab, inner) }
                }
            }
        }
    }
}

/**
 * A bottom-tab label that shrinks its font until the whole word fits: with six tabs on a narrow phone or a large system font the
 * labels were cut to «Маршру», «Настрой» (owner 2026-12-13). Never wraps, never cut; the theme's label size is the upper bound.
 */
@Composable
private fun TabLabel(text: String) {
    val style = MaterialTheme.typography.labelMedium
    // The lower bound is a size on the screen, not in sp: in sp it grew with the system font, and at 1.3 the words were cut again.
    val smallest = with(LocalDensity.current) { 7.dp.toSp() }
    BasicText(
        text,
        style = style.copy(color = LocalContentColor.current),
        maxLines = 1,
        softWrap = false,
        autoSize = TextAutoSize.StepBased(minFontSize = smallest, maxFontSize = style.fontSize, stepSize = 0.25.sp),
    )
}

/** Одинаковая шапка вкладок: заголовок сверху, отступ строки состояния уже учтён в ней. */
@Composable
private fun TitledTab(
    title: String,
    padding: PaddingValues,
    content: @Composable (PaddingValues) -> Unit,
) {
    val direction = LocalLayoutDirection.current
    val top = PaddingValues(top = padding.calculateTopPadding())
    Column(
        Modifier
            .fillMaxSize()
            .padding(top)
            .consumeWindowInsets(top),
    ) {
        ZapretTopBar(title = title)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            content(
                PaddingValues(
                    start = padding.calculateStartPadding(direction),
                    end = padding.calculateEndPadding(direction),
                    bottom = padding.calculateBottomPadding(),
                ),
            )
        }
    }
}

/** `zapretkvn://disconnect`: any page can hold such a link, so the person says the word. */
@Composable
private fun DisconnectQuestion(deps: AppDependencies) {
    val asked by deps.disconnectAsked.collectAsStateWithLifecycle()
    if (!asked) return
    AlertDialog(
        onDismissRequest = { deps.disconnectAsked.value = false },
        title = { Text("Отключить VPN?") },
        text = { Text("Об этом просит ссылка из другого приложения или с сайта.") },
        confirmButton = {
            Button(
                onClick = {
                    deps.disconnectAsked.value = false
                    deps.vpn.stop()
                },
            ) { Text("Отключить") }
        },
        dismissButton = { TextButton(onClick = { deps.disconnectAsked.value = false }) { Text("Оставить") } },
    )
}

/** A changed setting would cut the call or the download that goes on: the person chooses ([SettingRestart]). Closed without an answer = later, nothing is cut. */
@Composable
private fun SettingQuestion(deps: AppDependencies) {
    val restart = deps.vpn.settingRestart
    val asked = restart.question.collectAsStateWithLifecycle().value ?: return
    AlertDialog(
        onDismissRequest = restart::applyLater,
        title = { Text(SettingRestart.TITLE) },
        text = { Text(SettingRestart.text(asked)) },
        confirmButton = { Button(onClick = restart::applyLater) { Text(SettingRestart.LATER) } },
        dismissButton = { TextButton(onClick = restart::applyNow) { Text(SettingRestart.NOW) } },
    )
}

/** Одна очередь сообщений вместо трёх: профили, VPN и маршруты. */
@Composable
private fun MessagesHost(deps: AppDependencies, snackbarHostState: SnackbarHostState) {
    LaunchedEffect(deps.profiles) {
        deps.profiles.state.map { it.message }.distinctUntilChanged().filterNotNull().collect {
            deps.profiles.consumeMessage()
            snackbarHostState.showAppMessage(it)
        }
    }
    LaunchedEffect(deps.vpn) {
        deps.vpn.message.filterNotNull().collect {
            deps.vpn.consumeMessage()
            snackbarHostState.showAppMessage(it)
        }
    }
    LaunchedEffect(deps.routing) {
        deps.routing.state.map { it.message }.distinctUntilChanged().filterNotNull().collect {
            deps.routing.consumeMessage()
            snackbarHostState.showAppMessage(it)
        }
    }
    LaunchedEffect(deps.apps) {
        deps.apps.state.map { it.message }.distinctUntilChanged().filterNotNull().collect {
            deps.apps.consumeMessage()
            snackbarHostState.showAppMessage(it)
        }
    }
}

/**
 * Предпросмотр импорта и итог импорта живут на корне: файл, открытый из
 * другого приложения, виден сразу, а не только на экране профилей.
 */
@Composable
private fun ImportHost(deps: AppDependencies, nav: AppNavigation) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val appsState by deps.apps.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.importCompletion) { if (state.importCompletion?.openHome == true) nav.switchTab(AppTab.Home) }
    SubscriptionPromptHost(state, deps.profiles)
    LaunchedEffect(state.importCompletion, appsState.initialized, appsState.needsAppSelection) {
        if (state.importCompletion != null && appsState.initialized && !appsState.needsAppSelection) {
            deps.profiles.consumeImportCompletion()
        }
    }
    state.importPreview?.let { preview ->
        ImportPreviewDialog(
            preview = preview,
            hideServerAddresses = state.settings.hideServerAddresses,
            busy = state.busy,
            onDismiss = deps.profiles::dismissImportPreview,
            onCreate = deps.profiles::confirmImport,
            onSplit = deps.profiles::confirmImportPerServer,
            onAppend = deps.profiles::confirmAppend,
            onRefresh = deps.profiles::confirmRefresh,
        )
    }
    state.importCompletion?.takeIf { appsState.needsAppSelection }?.let { completion ->
        AlertDialog(
            onDismissRequest = deps.profiles::consumeImportCompletion,
            title = { Text("Профиль готов") },
            text = {
                Text(
                    "«${completion.profileName}» сохранён. Осталось выбрать приложения, " +
                        "которые пойдут через VPN, — затем подключитесь на Главной.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        deps.profiles.consumeImportCompletion()
                        nav.openAppPicker(AppPickerMode.VpnScope)
                    },
                ) { Text("Выбрать приложения") }
            },
            dismissButton = {
                TextButton(onClick = deps.profiles::consumeImportCompletion) { Text("Позже") }
            },
        )
    }
}

@Composable
private fun EditorRoute(deps: AppDependencies, snackbarHostState: SnackbarHostState) {
    val state by deps.profiles.state.collectAsStateWithLifecycle()
    val editor = state.editor ?: return
    RawEditorScreen(
        deps.profiles,
        editor,
        state.settings.rawEditorLineWrap,
        // Подписка сервиса: адреса в редакторе скрыты, как при настройке приватности (раскрыть можно).
        state.settings.hideServerAddresses || state.editor?.let { it.profileId in state.serviceProfileIds } == true,
        state.busy,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    )
}

@Composable
private fun AppPickerRoute(deps: AppDependencies, mode: AppPickerMode, onBack: () -> Unit) {
    val appsState by deps.apps.state.collectAsStateWithLifecycle()
    if (mode == AppPickerMode.Home) {
        // The list of the apps in the TUN is fixed at the start of the VPN: one restart when the person leaves the page, not one for every tick.
        LifecycleStartEffect(Unit) {
            val before = deps.apps.state.value.homePackages
            onStopOrDispose { if (deps.apps.state.value.homePackages != before) deps.vpn.restartIfConnected(RestartTriggers.HOME_APPS_REASON) }
        }
    }
    if (mode == AppPickerMode.Service) {
        ServiceAppPicker(deps, appsState, onBack)
        return
    }
    AppPickerScreen(state = appsState, viewModel = deps.apps, mode = mode, onBack = onBack)
}
