package io.github.zapretkvn.android

import io.github.zapretkvn.android.config.WarpAccountDelivery
import io.github.zapretkvn.android.config.WarpEdges
import io.github.zapretkvn.android.masking.MaskingActions
import io.github.zapretkvn.android.masking.MaskingSettingsStore
import io.github.zapretkvn.android.masking.MaskingTransferProbe
import io.github.zapretkvn.android.masking.MaskingTrial
import io.github.zapretkvn.android.masking.MaskingTuner
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import io.github.zapretkvn.android.apps.AndroidPackageAvailability
import io.github.zapretkvn.android.apps.AppCatalog
import io.github.zapretkvn.android.apps.AppSelectionStore
import io.github.zapretkvn.android.apps.AppsViewModel
import io.github.zapretkvn.android.apps.VpnAppScopePreflight
import io.github.zapretkvn.android.config.LibboxConfigValidator
import io.github.zapretkvn.android.diagnostics.AppCrashStore
import io.github.zapretkvn.android.diagnostics.DiagnosticExporter
import io.github.zapretkvn.android.engines.singbox.LibboxRuntime
import io.github.zapretkvn.android.importer.AndroidImportReader
import io.github.zapretkvn.android.importer.DeviceIdentity
import io.github.zapretkvn.android.diagnostics.SubscriptionFetchJournal
import io.github.zapretkvn.android.importer.FetchJudge
import io.github.zapretkvn.android.importer.FetchProbes
import io.github.zapretkvn.android.importer.HttpSubscriptionFetcher
import io.github.zapretkvn.android.importer.SubscriptionIdentity
import io.github.zapretkvn.android.importer.SubscriptionSourceStore
import io.github.zapretkvn.android.network.BootstrapCache
import io.github.zapretkvn.android.network.BootstrapResolver
import io.github.zapretkvn.android.network.BrowserTransport
import io.github.zapretkvn.android.network.VpnNetworkProvider
import io.github.zapretkvn.android.network.geo.DohHostAddressResolver
import io.github.zapretkvn.android.network.geo.GeoIpCountry
import io.github.zapretkvn.android.network.geo.ServerCountryStore
import io.github.zapretkvn.android.network.probes.LivenessResult
import io.github.zapretkvn.android.network.probes.ProxyBootstrapper
import io.github.zapretkvn.android.network.probes.ServerLatencyStore
import io.github.zapretkvn.android.slots.SlotServerMarks
import io.github.zapretkvn.android.network.probes.VpnExternalIpProbe
import io.github.zapretkvn.android.network.probes.services.AndroidDirectNetworkSource
import io.github.zapretkvn.android.network.probes.services.AndroidServiceProbePaths
import io.github.zapretkvn.android.network.probes.services.DirectServiceChecker
import io.github.zapretkvn.android.network.probes.services.ServiceCatalog
import io.github.zapretkvn.android.network.probes.VpnHealthPipeline
import io.github.zapretkvn.android.network.probes.VpnLivenessProbe
import io.github.zapretkvn.android.network.probes.VpnThroughputProbe
import io.github.zapretkvn.android.profiles.ProfileStore
import io.github.zapretkvn.android.profiles.ProfilesViewModel
import io.github.zapretkvn.android.routing.RoutingPolicyStore
import io.github.zapretkvn.android.routing.RoutingViewModel
import io.github.zapretkvn.android.routing.RuleSetAssetManager
import io.github.zapretkvn.android.ui.UiSettingsStore
import io.github.zapretkvn.android.updates.AndroidApkUpdateVerifier
import io.github.zapretkvn.android.updates.AndroidUpdateNotifier
import io.github.zapretkvn.android.updates.AppForeground
import io.github.zapretkvn.android.updates.AppUpdateVpnFallback
import io.github.zapretkvn.android.updates.ForgejoHttpsClient
import io.github.zapretkvn.android.updates.ForgejoUpdateSource
import io.github.zapretkvn.android.updates.PackageInstallerUpdateInstaller
import io.github.zapretkvn.android.updates.ReleaseWaitClient
import io.github.zapretkvn.android.updates.SharedUpdatePrefs
import io.github.zapretkvn.android.updates.UpdateChannel
import io.github.zapretkvn.android.updates.UpdateCheckJobService
import io.github.zapretkvn.android.profiles.AndroidImportInput
import io.github.zapretkvn.android.profiles.ImportService
import io.github.zapretkvn.android.profiles.SubscriptionAutoRefresher
import io.github.zapretkvn.android.profiles.UiSettingsStorePort
import io.github.zapretkvn.android.profiles.VpnControllerPort
import io.github.zapretkvn.android.updates.UpdateController
import io.github.zapretkvn.android.updates.UpdateDirectConnections
import io.github.zapretkvn.android.updates.UpdateEnvironment
import io.github.zapretkvn.android.network.DirectNetworkFacts
import io.github.zapretkvn.android.network.UnderlyingNetworkHint
import io.github.zapretkvn.android.network.chooseDirectNetwork
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.VpnController
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class AppContainer(
    context: Context,
    val appCrashStore: AppCrashStore,
) {
    val appContext: Context = context.applicationContext

    /** Whether the screen is on, as the VPN service last heard it (a fact of a report, [io.github.zapretkvn.clientreports.AttemptBlock]); null = not heard yet. */
    @Volatile internal var screenOn: Boolean? = null
    val libboxRuntime = LibboxRuntime(appContext)
    val configValidator = LibboxConfigValidator()
    val profileStore = ProfileStore(
        root = File(appContext.filesDir, "profiles"),
        validator = configValidator,
    )
    val uiSettingsStore = UiSettingsStore(appContext)
    val maskingSettingsStore = MaskingSettingsStore(appContext)
    val maskingActions by lazy {
        MaskingActions(maskingSettingsStore, backgroundScope) { reason -> vpnController.restartIfConnected(reason) }
    }
    val maskingTrial = MaskingTrial()
    val maskingTuner by lazy {
        MaskingTuner(
            trial = maskingTrial,
            storedSettings = { maskingSettingsStore.settings.first() },
            vpnState = vpnController.state,
            selectedTag = vpnController.selectorGroups.map { groups -> groups.firstOrNull { it.primary }?.selected },
            restart = vpnController::restart,
            transfer = MaskingTransferProbe(vpnNetworkProvider, vpnController.probeLane)::run,
            keepOverride = maskingActions::setOverride,
            scope = backgroundScope,
        )
    }
    val importReader = AndroidImportReader(appContext)
    val subscriptionFetchJournal = SubscriptionFetchJournal()
    val subscriptionFetcher: HttpSubscriptionFetcher = HttpSubscriptionFetcher(
        device = DeviceIdentity(
            os = "Android",
            // Отдельные OEM пишут в эти поля не-ASCII, а заголовок такое не принимает.
            osVersion = SubscriptionIdentity.headerSafeValue(Build.VERSION.RELEASE.orEmpty(), "Android"),
            model = SubscriptionIdentity.headerSafeValue(Build.MODEL.orEmpty(), "Android"),
            locale = SubscriptionIdentity.headerSafeValue(
                java.util.Locale.getDefault().toLanguageTag(),
                "ru-RU",
            ),
        ),
        appVersion = BuildConfig.VERSION_NAME,
        // Fetch the subscription over a non-VPN network first, even while the
        // tunnel is up: the subscription host answers the same directly, and a
        // degraded tunnel egress must not turn a working link into a failure.
        // Falls back to the default (VPN) path only when the direct attempt
        // returns no answer.
        openConnection = { url, direct ->
            val connection =
                if (direct) nonVpnNetwork(appContext)?.openConnection(url) else url.openConnection()
            connection as? HttpURLConnection
        },
        directAvailable = { nonVpnNetwork(appContext) != null },
        tunnelConnection = { url -> vpnNetwork(appContext)?.openConnection(url) as? HttpURLConnection },
        // Напрямую — стеком Chromium: провайдер видит обычный Chrome, а не Conscrypt.
        browserDirect = { url, headers -> browserSubscriptionReply(url, headers) },
        // Подписка не получена: ошибка приложения с кодом и путём, без ссылки и адреса (vpnbot «app_error live»).
        onFailure = { trouble ->
            val ours = runCatching { subscriptionSourceStore.isService(trouble.url) }.getOrDefault(false)
            io.github.zapretkvn.android.clientreports.AppErrorFacts.subscription(trouble, ours)?.let(clientReporter::onAppError)
        },
        vpnActive = { vpnNetwork(appContext) != null },
        // Ни один путь не ответил — один раз проверить по стадиям и назвать виновника.
        diagnose = { host, port ->
            FetchJudge.judge(
                FetchProbes.collect(
                    host,
                    port,
                    nonVpnNetwork(appContext),
                    vpnNetwork(appContext),
                    // Без единого профиля VPN не включить: совет другой (сначала одиночный ключ).
                    serversAvailable = profileStore.profiles.value.isNotEmpty(),
                ),
            )
        },
        log = subscriptionFetchJournal::add,
        // Подписка сервиса Zapret VPN: её серверы показываются без адреса и без GeoIP.
        // Сбой записи отметки не должен ронять саму загрузку подписки.
        onAccessLost = { url, renew, web -> subscriptionSourceStore.noteEnded(url, renew, web) },
        isService = { url -> runCatching { subscriptionSourceStore.isServiceUrl(url) }.getOrDefault(false) },
        onServiceMarker = { url, present ->
            if (present) subscriptionFetchJournal.add("subscription: ответ сервиса Zapret VPN — адреса скрыты, страна по флагу имени")
            runCatching { subscriptionSourceStore.markService(url, present) }
        },
        onUpdateInterval = { url, hours -> runCatching { subscriptionSourceStore.noteUpdateInterval(url, hours) } },
        // Traffic, expiry, notice, support page; a `new-url` / `new-domain` moves the link by itself (owner 2026-12-13), the old link stays as a backup.
        onProviderInfo = { url, info ->
            runCatching { subscriptionSourceStore.noteProviderInfo(url, info) }.onSuccess { moved ->
                if (moved.isNotEmpty()) linkFollowingFetcher.moved(url, info.movedTo)
                if (moved.isNotEmpty()) subscriptionFetchJournal.add("subscription: провайдер сообщил новый адрес подписки, ссылка заменена (${moved.size} проф.), прежняя оставлена запасной")
            }
        },
        onNames = { url, info -> runCatching { subscriptionSourceStore.noteNames(url, info) }.onSuccess { moved -> if (moved.isNotEmpty()) linkFollowingFetcher.moved(url, info.movedTo) } },
        fallbacks = { url -> subscriptionSourceStore.fallbacks(url) },
        onServerIds = { url, serviceReply, value -> runCatching { clientReporter.serverIds.update(url, serviceReply, value); lineWeights.update(url, serviceReply, value); lineNotes.update(url, serviceReply, value) } },
        onRowCaps = { url, serviceReply, value -> runCatching { rowCaps.update(url, serviceReply, value) } },
        onCheckSites = { serviceReply, value -> runCatching { checkSites.update(serviceReply, value) } },
        // Аккаунт WARP из подписки сервиса: заполняется только недостающий, сбой не роняет загрузку подписки, в журнал
        // идёт только итог.
        onWarpAccount = { _, serviceReply, value, edges ->
            if (serviceReply) {
                runCatching { WarpAccountDelivery.apply(value, appContext.filesDir) }.onSuccess { outcome ->
                    when (outcome.status) {
                        "written" -> subscriptionFetchJournal.add("warp: аккаунт WARP получен из подписки")
                        "invalid" -> subscriptionFetchJournal.add("warp: аккаунт WARP из подписки не принят (${outcome.detail})")
                    }
                }
                runCatching { WarpEdges.apply(edges, appContext.filesDir) }.onSuccess { outcome ->
                    when (outcome.status) {
                        "written" -> subscriptionFetchJournal.add("warp: список краёв WARP из подписки обновлён")
                        "invalid" -> subscriptionFetchJournal.add("warp: список краёв WARP из подписки не принят (${outcome.detail})")
                    }
                }
            }
        },
    )
    init {
        // Имена для браузерного транспорта разрешаются в основной сети, мимо туннеля.
        BrowserTransport.underlyingNetwork = { nonVpnNetwork(appContext) }
    }

    val subscriptionSourceStore = SubscriptionSourceStore(
        File(appContext.noBackupFilesDir, "subscriptions"),
    )
    // Подписки, не загрузившиеся только из-за отсутствия VPN: повторяются, когда он подключится.
    val pendingSubscriptionStore = SubscriptionSourceStore(
        File(appContext.noBackupFilesDir, "pending-subscriptions"),
    )
    /** The subscription link follows the bot ([io.github.zapretkvn.android.importer.LinkDevices]); every refresh of the app goes through this fetcher. */
    val linkFollowingFetcher: io.github.zapretkvn.android.importer.LinkFollowingFetcher = io.github.zapretkvn.android.importer.LinkFollowingFetcher(
        inner = subscriptionFetcher,
        sources = subscriptionSourceStore,
        devices = io.github.zapretkvn.android.importer.LinkDeviceStore(File(appContext.noBackupFilesDir, "subscriptions/link-devices.json")),
        client = io.github.zapretkvn.android.importer.LinkDevicesClient(
            routes = {
                val vpn = vpnNetwork(appContext)
                val plain = nonVpnNetwork(appContext)
                listOfNotNull(vpn, plain).map { network -> { url: java.net.URL -> network.openConnection(url) as? HttpURLConnection } }
                    .ifEmpty { listOf { url: java.net.URL -> url.openConnection() as? HttpURLConnection } }
            },
            browserDirect = { url, headers -> browserDoorReply(url, headers) },
            vpnActive = { vpnNetwork(appContext) != null },
        ),
        log = subscriptionFetchJournal::add,
        answered = subscriptionFetcher::answeredLink,
    )
    val appSelectionStore = AppSelectionStore(appContext)
    val appCatalog = AppCatalog(appContext)
    val vpnAppScopePreflight = VpnAppScopePreflight(
        ownPackageName = appContext.packageName,
        packageAvailability = AndroidPackageAvailability(appContext.packageManager),
    )
    val vpnController = VpnController(appContext, appCrashStore.read())
    val pathTestService = io.github.zapretkvn.android.diagnostics.pathtest.PathTestService(
        appContext, profileStore, vpnController,
        activeProfileId = { uiSettingsStore.settings.first().activeProfileId },
    )
    val diagnosticExporter = DiagnosticExporter(
        context = appContext,
        settingsStore = uiSettingsStore,
        vpnController = vpnController,
        crashStore = appCrashStore,
        subscriptionFetchJournal = subscriptionFetchJournal,
        extraEntries = pathTestService::lastLogEntries,
        routingFacts = {
            val settings = uiSettingsStore.settings.first()
            io.github.zapretkvn.android.routing.RoutingFacts.of(
                profileJson = settings.activeProfileId?.let { id -> runCatching { profileStore.read(id).json }.getOrNull() },
                scope = appSelectionStore.selection.first(),
                services = io.github.zapretkvn.android.slots.ServiceModes.decode(settings.serviceModes, settings.serviceSlots),
            )
        },
    ).also(DiagnosticExporter::cleanupStaleFiles)
    val appForeground = AppForeground(appContext as Application)
    // Обновления идут напрямую даже при включённом VPN; через VPN — только если прямой путь не сработал.
    private val updateDirectConnections =
        UpdateDirectConnections { url -> nonVpnNetwork(appContext)?.openConnection(url) }
    val updateController = UpdateController(
        updatesRoot = File(appContext.cacheDir, "updates"),
        currentVersionName = BuildConfig.VERSION_NAME,
        currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
        clientFactory = { route -> ForgejoHttpsClient(updateDirectConnections, route) },
        sourceFactory = { client ->
            ForgejoUpdateSource(BuildConfig.UPDATE_REPOSITORY, appContext.packageName, client)
        },
        verifier = AndroidApkUpdateVerifier(appContext),
        vpnFallback = AppUpdateVpnFallback(appContext, uiSettingsStore, vpnController),
        installer = PackageInstallerUpdateInstaller(appContext),
        environment = UpdateEnvironment(
            vpnActive = { vpnController.state.value is VpnConnectionState.Connected },
            isMetered = { isMeteredNetwork(appContext) },
            canInstallUnattended = { canInstallUpdateUnattended(appContext, appForeground, vpnController) },
            appInForeground = { appForeground.isForeground },
            installedApk = File(appContext.applicationInfo.sourceDir),
            archiveVersionCode = { file -> archiveVersionCode(appContext, file) },
        ),
        notifier = AndroidUpdateNotifier(appContext),
        prefs = SharedUpdatePrefs(appContext),
        // Обновление не удалось: ошибка приложения с кодом шага (vpnbot «app_error live» 2026-11-20).
        onFailure = { code -> io.github.zapretkvn.android.clientreports.AppErrorFacts.update(code)?.let(clientReporter::onAppError) },
    )
    val bootstrapCache = BootstrapCache(File(appContext.noBackupFilesDir, "network"))
    val ruleSetAssetManager = RuleSetAssetManager(appContext)
    val routingPolicyStore = RoutingPolicyStore(appContext)
    val proxyBootstrapper = ProxyBootstrapper(BootstrapResolver(), bootstrapCache)
    private val vpnNetworkProvider = VpnNetworkProvider(appContext)
    val vpnHealthPipeline = VpnHealthPipeline(vpnNetworkProvider, vpnController.probeLane)
    val vpnExternalIpProbe = VpnExternalIpProbe(vpnNetworkProvider) { vpnLivenessProbe.check() is LivenessResult.Alive }
    val vpnThroughputProbe = VpnThroughputProbe(vpnNetworkProvider, vpnController.probeLane)
    val vpnLivenessProbe = VpnLivenessProbe(vpnNetworkProvider)
    internal val serviceProbePaths = AndroidServiceProbePaths(vpnNetworkProvider)

    /** Фоновые записи хранилищ, живущие вместе с процессом. */
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Уведомление VPN может появиться раньше экрана профилей: отметки сервиса читаются сразу.
        backgroundScope.launch { runCatching { subscriptionSourceStore.refreshServiceProfileIds() } }
        // A subscription of our service was added or its link replaced: this device is bound at once, not at the next refresh.
        if (io.github.zapretkvn.android.importer.LinkDevices.LIVE) {
            backgroundScope.launch { subscriptionSourceStore.serviceProfileIds.collect { runCatching { linkFollowingFetcher.bindStored() } } }
        }
    }

    /**
     * Отчёты о подключениях к серверам сервиса для status.zapret.moe (docs/CLIENT_REPORTS.md):
     * сами, без настройки; напрямую мимо VPN, без ответа — через туннель.
     */
    /**
     * Our own service's subscriptions, refetched in the background once they are an hour old (app opened, VPN connected; s5x6 2026-12-07). The setting
     * «Автообновление подписок» = «только вручную» fetches nothing. Never blocks the caller; a second call while one runs does nothing.
     */
    fun refreshServiceSubscriptionsIfStale() {
        backgroundScope.launch {
            runCatching {
                if (subscriptionSourceStore.serviceProfileIds.value.isEmpty()) subscriptionSourceStore.refreshServiceProfileIds()
                val hours = uiSettingsStore.settings.first().subscriptionAutoUpdateHours
                val updated = subscriptionAutoRefresher.refreshServiceIfStale(hours)
                if (updated > 0) subscriptionFetchJournal.add("subscription: список сервиса обновлён при открытии или подключении ($updated)")
            }
        }
    }

    /**
     * The period of the background pass: the setting, or the provider's shorter `profile-update-interval` (0 = only by hand stays 0). Read when the process starts:
     * the job never reschedules itself (scheduling the same job id stops the running one, update check included).
     */
    internal suspend fun effectiveSubscriptionHours(setting: Int): Int {
        if (setting <= 0) return setting
        val provider = runCatching { subscriptionSourceStore.updateIntervals().values.minOrNull() }.getOrNull() ?: return setting
        return minOf(setting, provider)
    }

    private val serverIdStore = io.github.zapretkvn.android.clientreports.ServerIdStore(
        // "-2": maps saved by 0.6.39 between vpnbot's two relay-line shapes may list a «через Россию» line as its
        // target; the old file is dropped and the backfill asks the header again.
        File(appContext.noBackupFilesDir, "subscriptions/server-ids-2.json"),
        legacy = File(appContext.noBackupFilesDir, "subscriptions/server-ids.json"),
    )

    /**
     * What the service says about its lines (`note`, `egress_scope` and `weight` in `zapret-server-ids`). A running connection may still call a
     * line by the name it had before a refresh ([io.github.zapretkvn.android.clientreports.ServerIdStore.tagNow]).
     */
    internal val lineNotes = io.github.zapretkvn.android.clientreports.LineNoteStore(File(appContext.noBackupFilesDir, "subscriptions/line-notes.json"))
        .also { store ->
            io.github.zapretkvn.android.engines.failover.LineScopes.source = { tag -> store.of(serverIdStore.tagNow(tag))?.byHand == true }
            io.github.zapretkvn.android.engines.failover.LineScopes.line = { tag -> serverIdStore.lineBefore(tag)?.let { it.serverId to it.via } }
            io.github.zapretkvn.android.engines.failover.LineScopes.packets = { tag -> store.of(serverIdStore.tagNow(tag))?.packets == true }
            io.github.zapretkvn.android.engines.failover.LineScopes.drops = { tag -> store.of(serverIdStore.tagNow(tag))?.drops == true }
            io.github.zapretkvn.android.engines.failover.LineScopes.full = { tag -> store.of(serverIdStore.tagNow(tag))?.takeIf { it.fullAt > 0 }?.let { io.github.zapretkvn.android.engines.failover.FullLine(it.fullAt, it.fullTo) } }
            io.github.zapretkvn.android.engines.failover.PlannedRestart.source = { tag -> store.of(serverIdStore.tagNow(tag))?.restartAt?.takeIf { it > 0 }?.times(1000) }
            io.github.zapretkvn.android.engines.failover.LineScopes.words = { tag -> store.of(serverIdStore.tagNow(tag))?.takeIf { it.short.isNotEmpty() || it.full.isNotEmpty() }?.let { it.short to it.full.ifEmpty { it.short } } }
        }
    internal val breakHistory by lazy { io.github.zapretkvn.clientreports.BreakHistory(File(appContext.noBackupFilesDir, "breaks.json")) }
    internal val dropsHint = io.github.zapretkvn.android.engines.failover.DropsHint(
        File(appContext.noBackupFilesDir, "subscriptions/drops-told.txt"),
        io.github.zapretkvn.android.engines.failover.LineScopes::dropsConnections,
    )
    internal val fullHint = io.github.zapretkvn.android.engines.failover.FullHint(File(appContext.noBackupFilesDir, "subscriptions/full-told.txt"))
    internal val lineWeights = io.github.zapretkvn.android.clientreports.LineWeightStore(File(appContext.noBackupFilesDir, "subscriptions/line-weights.json"))
        .also { store -> io.github.zapretkvn.android.engines.failover.LineWeights.source = { tag -> store.of(serverIdStore.tagNow(tag)) } }

    internal val checkSites = io.github.zapretkvn.android.config.CheckSitesStore(File(appContext.noBackupFilesDir, "subscriptions/check-sites.txt"))

    /** Which of the service's servers carry IPv6 (`zapret-row-caps`), for «Адреса для приложений» = Авто. */
    internal val rowCaps = io.github.zapretkvn.android.clientreports.RowCapsStore(File(appContext.noBackupFilesDir, "subscriptions/row-caps.json"))

    init {
        // Reports v4 fields in schema 4: vpnbot's ingest admits them since 6f6fa000fbce (2026-12-03 23:31Z). The library default stays
        // off so the JVM contract tests keep their schema 3 shape; the app turns them on once, before the reporter exists.
        io.github.zapretkvn.clientreports.ReportChecks.v4Live = true
        io.github.zapretkvn.clientreports.ReportChecks.attemptLive = true   // schema 7 intake live 30.12 01:19 MSK (c_s5x6fd41rt)
        io.github.zapretkvn.clientreports.ReportChecks.tunOpenLive = true   // schema 8 intake live 01.01.2027 00:08 MSK (c_m0ioo1n8ee)
        io.github.zapretkvn.clientreports.ReportChecks.entryStepsLive = true   // schema 9 intake live 01.01.2027 11:22 MSK (c_m0ioo1n8ee)
        io.github.zapretkvn.clientreports.ReportChecks.udpHourLive = true   // intake live 30.12 02:42 MSK (c_9wcs75e79j)
        io.github.zapretkvn.clientreports.ReportChecks.linePausesLive = true   // intake live 31.12 19:16 MSK (c_m0ioo1n8ee)
        io.github.zapretkvn.clientreports.ReportChecks.subscriptionNamesLive = true   // app_error schema 4, the same intake
        io.github.zapretkvn.clientreports.ReportChecks.phaseLive = true   // schema 6 intake live 23.12 19:20 MSK (5bbe12e4eeaa)
        io.github.zapretkvn.clientreports.ReportChecks.zeroDownLive = true   // zero_down intake live 18.12 00:46 MSK (656c0d43)
        io.github.zapretkvn.clientreports.ReportChecks.videoNodesLive = true   // fields agreed 25.12; a batch of its own, so a refusal costs nothing else
        io.github.zapretkvn.clientreports.ReportChecks.foreignConnectedLive = true   // a kind of its own in a batch of its own, agreed with the intake 26.12.2026
        io.github.zapretkvn.clientreports.ReportChecks.lineMarksLive = true   // complaints live 25.12 14:48 MSK (b5e8bc2f6af6); while /v1/lines answers 404 no mark is shown
    }

    @Volatile private var lastVpnNetwork: Network? = null

    /** The same object for the same VPN network: Android keeps the open connections of a `Network` inside the object, and every look at the networks gives a new one. */
    private fun keptVpnNetwork(): Network? = vpnNetwork(appContext).let { now -> lastVpnNetwork?.takeIf { it == now } ?: now.also { lastVpnNetwork = it } }

    internal val clientReporter = io.github.zapretkvn.android.clientreports.ClientReporter(
        root = File(appContext.noBackupFilesDir, "client-reports"),
        appVersion = BuildConfig.VERSION_NAME,
        scope = backgroundScope,
        serverIds = serverIdStore,
        directConnection = { url -> nonVpnNetwork(appContext)?.openConnection(url) as? HttpURLConnection },
        tunnelConnection = { url -> keptVpnNetwork()?.openConnection(url) as? HttpURLConnection },
        networkKey = { nonVpnNetwork(appContext)?.networkHandle?.toString() },
        log = { line -> io.github.zapretkvn.android.diagnostics.RuntimeLog.app(4, line) },
        // Проверка пути после отказа: мимо VPN, редкая и минимальная; контроль — наш фронт пула.
        probe = io.github.zapretkvn.android.clientreports.BlockProbe(
            physical = { nonVpnNetwork(appContext) },
            frontHosts = { io.github.zapretkvn.clientreports.IngestHosts.SEED.filterNot { it.endsWith(".zapret.moe") } },
            random = java.security.SecureRandom().let { secure -> kotlin.random.Random(secure.nextLong()) },
        ),
        vpnNetwork = { vpnNetwork(appContext) },
        // Туннель поднят, данных нет: тот же сервис проверки связи через туннель и напрямую; сервер не трогается.
        noDataProbe = io.github.zapretkvn.android.clientreports.NoDataProbe(
            physical = { nonVpnNetwork(appContext) },
            vpn = { vpnNetwork(appContext) },
            random = java.security.SecureRandom().let { secure -> kotlin.random.Random(secure.nextLong()) },
        ),
        // Schema 2: то, что одинаково для всех попыток сейчас (тип сети, настройки, версии).
        context = { reportContext(appContext, uiSettingsStore.settings.first(), maskingSettingsStore.settings.first().enabled) },
        // Reports v4 core_err: the core's error lines of that session about that line (or about no line), oldest first.
        coreErrors = { generation, tag ->
            vpnController.runtimeErrors.forGeneration(generation)
                .filter { it.failure.targetId == tag || it.failure.targetId.isEmpty() }
                .sortedBy { it.lastSeenEpochMillis }
                .map { it.failure.message }
        },
        keyOf = { tag ->
            uiSettingsStore.settings.first().activeProfileId?.let { id ->
                io.github.zapretkvn.android.clientreports.KeyCredential.fingerprint(io.github.zapretkvn.android.config.ParsedConfig.parse(profileStore.read(id).json), tag)
            }.orEmpty()
        },
    ).also { reporter ->
        // A crash, native crash or ANR of an earlier run goes once as an app error (vpnbot «app_error live» 2026-11-20).
        runCatching {
            val native = io.github.zapretkvn.android.diagnostics.AppProcessExitReader.readNativeCrash(appContext)
            val updatedAt = runCatching { appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime }.getOrNull()
            val go = updatedAt?.let { at -> runCatching { io.github.zapretkvn.android.diagnostics.GoPanicReader.take(java.io.File(appContext.filesDir, "core"), at) }.getOrNull() }
            reporter.onPreviousRun(
                io.github.zapretkvn.android.clientreports.AppErrorFacts.crash(appCrashStore.read()),
                io.github.zapretkvn.android.clientreports.AppErrorFacts.exit(io.github.zapretkvn.android.diagnostics.AppProcessExitReader.read(appContext), native, go),
                native,
                go?.panic,
                updatedAt,
            )
        }
        // Every WARN and ERROR line of the journal is counted by its signature (contract errors-and-auto-logs-v2); the reporter's own lines are not its problem.
        reporter.loadProblems()
        // A background failure the app lived through is told at once, with its place; it is no `crash:*`, the app has not ended.
        appCrashStore.onSurvived = { record ->
            io.github.zapretkvn.android.clientreports.AppErrorFacts.crash(record)?.let { (at, error) ->
                val name = error.code.removePrefix("crash:")
                reporter.onProblem("exception", if (record.threadName == "main") "window" else "background", "ERROR", name, error.frames, "${record.threadName}: $name", "$name " + error.frames.take(3).joinToString(" < "), at)
            }
        }
        io.github.zapretkvn.android.diagnostics.RuntimeLog.onProblem = { record ->
            val said = io.github.zapretkvn.clientreports.ErrorSignatures.problemOf(record.layer.title, record.text)
            if (said != null && !said.startsWith("client-report:")) {
                val level = io.github.zapretkvn.android.diagnostics.RuntimeLog.levelName(record.level)
                val stamp = java.time.Instant.ofEpochMilli(record.epochMillis).toString()
                reporter.onProblem("log", record.layer.title, level, "", emptyList(), said, io.github.zapretkvn.android.diagnostics.RuntimeLog.line(stamp, record), record.epochMillis)
            }
        }
        backgroundScope.launch { reporter.restoreMarks() }
        reporter.flush()
        // What waits on disk goes as soon as there is a way: a network with internet came up, the VPN too (owner 2026-12-25). Events only, no timer.
        runCatching {
            appContext.getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(
                android.net.NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = reporter.onNetwork()
                },
            )
        }
    }

    // ---- diagnostics upload (owner 2026-12-07; contract zapret-kvn/next docs/design/diagnostics-upload.md, intake live 19:12 MSK) ----
    internal val diagnosticsUpload by lazy {
        io.github.zapretkvn.clientreports.DiagnosticsUpload(
            send = clientReporter::sendDiagnosticsPart,
            installId = clientReporter::installId,
            platform = "android",
            version = BuildConfig.VERSION_NAME,
            channel = "stable",
            stateFile = File(appContext.noBackupFilesDir, "client-reports/diagnostics-limits.json"),
            log = { subscriptionFetchJournal.add("diagnostics: $it") },
        )
    }

    /** The redacted diagnostic report as the upload's summary, top-level parts that fit 64 KB together (the full report stays in the file the share sheet sends). */
    private suspend fun diagnosticsSummary(): kotlinx.serialization.json.JsonObject {
        val report = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(diagnosticExporter.createReport()) as kotlinx.serialization.json.JsonObject }.getOrNull()
            ?: return kotlinx.serialization.json.JsonObject(emptyMap())
        val kept = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(); var size = 0
        for ((key, value) in report) { val n = value.toString().length; if (size + n > 60_000) continue; kept[key] = value; size += n }
        return kotlinx.serialization.json.JsonObject(kept)
    }

    /** «Отправить диагностику»: summary + the newest ~1.25 MB of the runtime log, then the new lines every 30 s for 10 minutes (same upload). Returns the line to show. */
    suspend fun sendDiagnostics(): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val tail = io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(io.github.zapretkvn.clientreports.DiagnosticsUpload.BUTTON_TAIL_BYTES)
        val result = diagnosticsUpload.sendButton(diagnosticsSummary(), tail, live = true)
        if (result.sent) backgroundScope.launch(kotlinx.coroutines.Dispatchers.IO) { liveTail(result.uploadId, result.parts + 1, tail.lastOrNull()) }
        if (result.sent) "${result.message}. Ещё 10 минут досылаются новые строки журнала." else result.message
    }

    private suspend fun liveTail(uploadId: String, firstPart: Int, lastLine: String?) {
        val until = System.currentTimeMillis() + io.github.zapretkvn.clientreports.DiagnosticsUpload.liveForMillis
        var part = firstPart; var last = lastLine
        while (true) {
            val left = until - System.currentTimeMillis(); val final = left <= io.github.zapretkvn.clientreports.DiagnosticsUpload.LIVE_EVERY_MILLIS
            kotlinx.coroutines.delay(if (final) left.coerceAtLeast(0) else io.github.zapretkvn.clientreports.DiagnosticsUpload.LIVE_EVERY_MILLIS)
            val recent = io.github.zapretkvn.android.diagnostics.RuntimeLog.tailLines(1_000_000)
            val at = last?.let(recent::lastIndexOf) ?: -1
            val fresh = if (at >= 0) recent.drop(at + 1) else recent
            if (fresh.isEmpty() && !final) continue
            val (next, error, closed) = diagnosticsUpload.sendLive(uploadId, part, fresh, final)
            part = next; last = fresh.lastOrNull() ?: last
            if (error != null || closed) return
        }
    }

    /** Automatic triggers: the summary and the compacted journal of the run ([endedAt]: of the earlier run that crashed then), once per trigger per 6 h. */
    fun sendAutomaticDiagnostics(trigger: String, detail: kotlinx.serialization.json.JsonObject, endedAt: Long? = null) {
        // the release build only, like the reports (a debug build or a test run never sends on its own; the button, pressed on purpose, still does)
        if (!io.github.zapretkvn.clientreports.DiagnosticsUpload.enabled || !io.github.zapretkvn.android.clientreports.ClientReportSwitch.enabled()) return
        backgroundScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val summary = kotlinx.serialization.json.JsonObject(mapOf("trigger_detail" to detail, "state" to (diagnosticsSummary()["state"] ?: kotlinx.serialization.json.JsonObject(emptyMap()))))
            val journal = runCatching {
                io.github.zapretkvn.clientreports.JournalCompactor.compact(io.github.zapretkvn.android.diagnostics.RuntimeLog.runLines(RUN_JOURNAL_BYTES, endedAt))
            }.getOrNull()
            val r = diagnosticsUpload.sendAutomatic(trigger, summary, journal)
            subscriptionFetchJournal.add("diagnostics: автоматическая «$trigger» ${if (r.sent) "отправлена · ${r.code}" else "не отправлена: ${r.message}"}")
        }
    }

    private val failedStarts = java.util.concurrent.ConcurrentLinkedDeque<Long>()
    /** A start that failed: five within ten minutes send the failures summary (once a day). */
    fun noteStartFailed() {
        val now = System.currentTimeMillis(); failedStarts.addLast(now)
        while (failedStarts.peekFirst()?.let { now - it > 10 * 60 * 1000L } == true) failedStarts.pollFirst()
        if (failedStarts.size >= 5) sendAutomaticDiagnostics("failures", kotlinx.serialization.json.JsonObject(mapOf("failures" to kotlinx.serialization.json.JsonPrimitive(failedStarts.size), "minutes" to kotlinx.serialization.json.JsonPrimitive(10))))
    }

    init {
        if (io.github.zapretkvn.clientreports.DiagnosticsUpload.enabled) io.github.zapretkvn.core.designsystem.DiagnosticUploadHook.upload = ::sendDiagnostics
    }

    private val crashChecked = java.util.concurrent.atomic.AtomicBoolean(false)
    /** A crash of an earlier run, once: its exception type, Kotlin frames and the journal of that run. From MainActivity.onStart (the container is built by then). */
    fun sendPreviousCrashDiagnostics() {
        if (!crashChecked.compareAndSet(false, true)) return
        runCatching { appCrashStore.read() }.getOrNull()?.let { crash ->
            // the store keeps the last crash for ever: it is told once, not at every start
            val told = File(appContext.noBackupFilesDir, "client-reports/crash-told")
            if (runCatching { told.readText().toLong() }.getOrDefault(0L) >= crash.occurredAtEpochMillis) return
            runCatching { told.parentFile?.mkdirs(); told.writeText(crash.occurredAtEpochMillis.toString()) }
            sendAutomaticDiagnostics("crash", kotlinx.serialization.json.JsonObject(mapOf(
                "code" to kotlinx.serialization.json.JsonPrimitive(crash.exceptionType),
                "frames" to kotlinx.serialization.json.JsonArray(crash.stack.filter { it.className.startsWith("io.github.zapretkvn") }.take(16).map { kotlinx.serialization.json.JsonPrimitive("${it.className}.${it.methodName}:${it.lineNumber}") }),
            )), endedAt = crash.occurredAtEpochMillis)
        }
    }

    val serverLatencyStore = ServerLatencyStore(
        File(appContext.noBackupFilesDir, "server-latency.json"),
        backgroundScope,
        boot = android.provider.Settings.Global.getInt(appContext.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0).toString(),
    ).also { store -> clientReporter.onInternetProven = store::internetWorks }

    /** Servers a service slot had to leave (docs/SERVICE_SLOTS.md): only slot placement reads them. */
    internal val slotServerMarks = SlotServerMarks(File(appContext.noBackupFilesDir, "slot-server-marks.json"), backgroundScope)

    /** The person's own server per profile and the wait to return to it after a failover (owner 2026-12-11, FailbackPlan). */
    internal val failbackStore = io.github.zapretkvn.android.engines.failover.FailbackStore(File(appContext.noBackupFilesDir, "failback.json"), backgroundScope)

    /**
     * Страна сервера по его адресу: офлайн-таблица GeoIP из ассетов плюс разовое разрешение
     * имён по DoH (раз в 7 суток на хост). VPN-рантайм не затрагивается.
     */
    val serverCountryStore = ServerCountryStore(
        file = File(appContext.noBackupFilesDir, "network/server-countries.json"),
        geo = GeoIpCountry { appContext.assets.open("geoip/country.bin") },
        resolver = DohHostAddressResolver(physicalNetwork = { nonVpnNetwork(appContext) }),
        scope = backgroundScope,
    )

    /**
     * Проверка сервисов без VPN: пока VPN остановлен, карточка на Главной проверяет сервисы
     * прямым путём по нажатию. Результаты только в памяти и стираются, когда VPN подключается.
     */
    internal val directServiceChecker = DirectServiceChecker(
        scope = backgroundScope,
        lane = vpnController.probeLane,
        source = AndroidDirectNetworkSource(appContext),
        definitions = { ServiceCatalog.resolve(vpnController.enabledServices.value) },
    )

    /** The paired PC of the home network sees and commands this phone, and the other way round (docs/DEVICE_LINK.md). */
    internal val deviceLink = io.github.zapretkvn.android.link.DeviceLinkController(
        context = appContext, scope = backgroundScope, vpn = vpnController, profiles = profileStore, settings = uiSettingsStore,
        countries = serverCountryStore, foreground = appForeground.foreground, appVersion = BuildConfig.VERSION_NAME,
    ).also { it.start() }

    /** Service subscriptions fetched before the server-ids header existed learn the ids once (ServerIdBackfill). */
    private val serverIdBackfill = io.github.zapretkvn.android.clientreports.ServerIdBackfill(
        serviceSources = {
            subscriptionSourceStore.refreshServiceProfileIds()
            subscriptionSourceStore.serviceProfileIds.value.mapNotNull { subscriptionSourceStore.get(it) }
        },
        knows = clientReporter.serverIds::knows,
        fetch = { source -> linkFollowingFetcher.fetch(source) },
        log = { line -> io.github.zapretkvn.android.diagnostics.RuntimeLog.app(4, line) },
    )

    init {
        // The first connection of the process (no timer): the network is up, and reports start to matter.
        backgroundScope.launch {
            vpnController.state.first { it is VpnConnectionState.Connected }
            runCatching { serverIdBackfill.runOnce() }
        }
        // The end of a Tailscale login that worked is told once; the VPN goes on without it.
        backgroundScope.launch {
            val notifier = io.github.zapretkvn.android.tailnet.TailnetNotifier(appContext)
            vpnController.tailnet.collect { state ->
                when (io.github.zapretkvn.android.tailnet.TailnetLoginNotice.next(uiSettingsStore.settings.first().tailscaleLoggedIn, state)) {
                    io.github.zapretkvn.android.tailnet.TailnetLoginNotice.Step.Remember -> { uiSettingsStore.setTailscaleLoggedIn(true); notifier.cancel() }
                    io.github.zapretkvn.android.tailnet.TailnetLoginNotice.Step.Notify -> { uiSettingsStore.setTailscaleLoggedIn(false); notifier.loginEnded() }
                    null -> Unit
                }
            }
        }
        // Apps outside the VPN never reach the home devices, and nothing tells the person why: told once for every such app.
        backgroundScope.launch {
            vpnController.tailnet.map { it.phase == io.github.zapretkvn.android.tailnet.TailnetPhase.Running }.distinctUntilChanged().collect { running ->
                if (!running) return@collect
                runCatching {
                    val selection = appSelectionStore.selection.first()
                    val ask = io.github.zapretkvn.android.apps.HomeApps.toAsk(
                        io.github.zapretkvn.android.apps.AppsUiState(
                            apps = appCatalog.load().apps, allowedPackages = selection.allowedPackages, blockedPackages = selection.blockedPackages,
                            homePackages = selection.homePackages, homeOffered = selection.homeOffered, scopeMode = selection.mode,
                        ),
                    )
                    val untold = appSelectionStore.takeUntoldHome(ask.mapTo(HashSet()) { it.packageName })
                    if (untold.isNotEmpty()) io.github.zapretkvn.android.tailnet.TailnetNotifier(appContext).appsOutside(ask.filter { it.packageName in untold }.map { it.label })
                }.onFailure { io.github.zapretkvn.android.diagnostics.RuntimeLog.app(3, "Tailscale: проверка приложений не прошла: ${it.javaClass.simpleName}") }
            }
        }
        // Выбор сервисов для проверки и состояние VPN доходят до проб без обращения к хранилищу.
        backgroundScope.launch {
            uiSettingsStore.settings.map { it.serviceChecks }.distinctUntilChanged()
                .collect(vpnController::setEnabledServices)
        }
        backgroundScope.launch {
            vpnController.state.map { it is VpnConnectionState.Stopped }.distinctUntilChanged()
                .collect(directServiceChecker::onVpnIdle)
        }
        // Our own service's list follows the server: every connection refetches it once it is an hour old (the app being opened does the same, MainActivity.onStart).
        backgroundScope.launch {
            vpnController.state.map { it is VpnConnectionState.Connected }.distinctUntilChanged()
                .collect { connected -> if (connected) refreshServiceSubscriptionsIfStale() }
        }
        // Фоновое задание не переживает перезагрузку (RECEIVE_BOOT_COMPLETED не запрашивается),
        // поэтому ставится при каждом старте процесса; уже стоящее с тем же периодом не трогается,
        // смена «Автообновления подписок» перестраивает период.
        backgroundScope.launch {
            uiSettingsStore.settings.map { it.subscriptionAutoUpdateHours }.distinctUntilChanged()
                .collect { hours -> UpdateCheckJobService.schedule(appContext, effectiveSubscriptionHours(hours)) }
        }
        // Слушатель службы очереди: пока VPN включён (процесс точно жив) и выбран канал Stable, новая
        // версия приходит за секунды после выхода, а не со следующей суточной проверкой.
        backgroundScope.launch {
            combine(
                vpnController.state.map { it is VpnConnectionState.Connected },
                uiSettingsStore.settings.map { it.updateChannel == UpdateChannel.Stable },
            ) { connected, stable -> connected && stable && STABLE_VERSION.matches(BuildConfig.VERSION_NAME) }
                .distinctUntilChanged()
                .collectLatest { listen -> if (listen) releaseWaitClient().run() }
        }
        backgroundScope.launch {
            appForeground.foreground.collect { shown -> if (shown) updateController.remindOfOldVersion(io.github.zapretkvn.android.ui.update.ownAgeMillis()) }
        }
        // Готовое обновление ставится, когда VPN выключили и приложение свёрнуто. Включили снова, пока файл проверялся, — установки нет (runInstall).
        backgroundScope.launch {
            combine(vpnController.state.map { it is VpnConnectionState.Stopped }, appForeground.foreground, updateController.state) { stopped, shown, update ->
                stopped && !shown && update is io.github.zapretkvn.android.updates.UpdateState.Ready
            }.distinctUntilChanged().collectLatest { quiet ->
                if (quiet) updateController.installWhenQuiet()
            }
        }
    }

    private fun releaseWaitClient() = ReleaseWaitClient(
        currentVersion = BuildConfig.VERSION_NAME,
        http = { url, readTimeout -> releaseWaitGet(url, readTimeout) },
        report = updateController::pendingServerReport,
        reportDelivered = updateController::serverReportDelivered,
        onGrant = { version -> updateController.onServerGrant(version) },
    )

    /**
     * Вопрос службе очереди напрямую, мимо VPN (как и все запросы обновлений). Если прямой путь не
     * сработал (у телефона бывает несколько сетей, и выбранная может не отвечать) — тот же крошечный
     * вопрос обычным путём. Служба держит ответ минутами, поэтому отмена закрывает соединение сразу.
     */
    private suspend fun releaseWaitGet(url: String, readTimeoutMillis: Int): String = withContext(Dispatchers.IO) {
        val target = URL(url)
        val direct = nonVpnNetwork(appContext)
        if (direct != null) {
            try {
                return@withContext releaseWaitRead(direct.openConnection(target) as HttpURLConnection, readTimeoutMillis)
            } catch (failure: IOException) {
                ensureActive()
                if (failure is ReleaseWaitAnswerException) throw failure
            }
        }
        releaseWaitRead(target.openConnection() as HttpURLConnection, readTimeoutMillis)
    }

    private suspend fun releaseWaitRead(connection: HttpURLConnection, readTimeoutMillis: Int): String {
        val closeOnCancel = coroutineContext.job.invokeOnCompletion { connection.disconnect() }
        try {
            connection.connectTimeout = RELEASE_WAIT_CONNECT_MILLIS
            connection.readTimeout = readTimeoutMillis
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "ZapretKVN-Android/${BuildConfig.VERSION_NAME}")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw ReleaseWaitAnswerException("HTTP $code")
            connection.inputStream.use { stream ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                    if (buffer.size() > RELEASE_WAIT_MAX_BYTES) throw ReleaseWaitAnswerException("ответ службы слишком большой")
                }
                return buffer.toString(Charsets.UTF_8.name())
            }
        } finally {
            closeOnCancel.dispose()
            connection.disconnect()
        }
    }

    /** Служба ответила, но не так: другим путём спрашивать бессмысленно. */
    private class ReleaseWaitAnswerException(message: String) : IOException(message)

    /** Обновление подписок суточным заданием [UpdateCheckJobService] тем же путём, что ручное «Обновить (без кэша)». */
    internal val subscriptionAutoRefresher: SubscriptionAutoRefresher by lazy {
        SubscriptionAutoRefresher(
            service = ImportService(
                store = profileStore,
                validator = configValidator,
                input = AndroidImportInput(importReader),
                subscriptionFetcher = linkFollowingFetcher,
                subscriptionSourceStore = subscriptionSourceStore,
                settings = UiSettingsStorePort(uiSettingsStore),
                vpn = VpnControllerPort(vpnController),
                installRuleSets = { withContext(Dispatchers.IO) { ruleSetAssetManager.ensureInstalled() } },
            ),
            store = profileStore,
            subscriptionSourceStore = subscriptionSourceStore,
            onServersRenamed = uiSettingsStore::renameServers,
        )
    }

    private companion object {
        /** Служба очереди знает только Stable-версии вида 0.5.5; у Beta суффикс, их она не раздаёт. */
        val STABLE_VERSION = Regex("""^\d+\.\d+\.\d+$""")
        /** What of the run's journal is read for an automatic upload, before it is compacted. */
        const val RUN_JOURNAL_BYTES = 3_000_000
        const val RELEASE_WAIT_CONNECT_MILLIS = 15_000
        const val RELEASE_WAIT_MAX_BYTES = 16 * 1024
    }

    val profilesViewModelFactory: ProfilesViewModel.Factory
        get() = ProfilesViewModel.Factory(
            profileStore,
            uiSettingsStore,
            configValidator,
            importReader,
            linkFollowingFetcher,
            subscriptionSourceStore,
            vpnController,
            bootstrapCache,
            ruleSetAssetManager,
            serverLatencyStore,
            serverCountryStore,
            pendingSubscriptionStore,
            deviceLink::takeCode,
        )

    val appsViewModelFactory: AppsViewModel.Factory
        get() = AppsViewModel.Factory(appSelectionStore, appCatalog)

    val routingViewModelFactory: RoutingViewModel.Factory
        get() = RoutingViewModel.Factory(
            profileStore,
            uiSettingsStore,
            ruleSetAssetManager,
            routingPolicyStore,
            vpnController,
        )
}

/**
 * The current non-VPN network with internet, or null when only a VPN (or no
 * usable network) is present. `allNetworks` keeps listing the underlying
 * physical transports while a VPN is active, so filtering out TRANSPORT_VPN
 * yields the path that bypasses the tunnel for a direct subscription fetch or
 * updater request. A validated network wins: with Wi-Fi and cellular both up,
 * the first listed one may have no working internet.
 */
@Suppress("DEPRECATION") // allNetworks is the only synchronous way to see the
// underlying physical transports while a VPN holds the default network.
/** Ответ подписки через браузерный транспорт; null — транспорта в сборке нет. */
internal fun browserSubscriptionReply(url: String, headers: Map<String, String>): HttpSubscriptionFetcher.Reply? {
    val limit = HttpSubscriptionFetcher.MAX_IMPORT_BYTES
    val response = try {
        BrowserTransport.fetch(
            url = url,
            headers = headers.toList(),
            timeoutMillis = 15_000,
            maxBytes = limit + 1L,
        )
    } catch (_: BrowserTransport.UnavailableException) {
        return null
    }
    return HttpSubscriptionFetcher.Reply.of(
        status = response.status,
        headerNames = response.headers.mapTo(mutableSetOf()) { it.first },
        location = response.redirectLocation ?: response.header("location"),
        body = response.body.takeIf { !response.truncated && it.size <= limit },
        header = response::header,
    )
}

/** A door of our own service through the browser transport; null = this build has none. A redirect comes back as its own status and is not followed. */
private fun browserDoorReply(url: String, headers: Map<String, String>): io.github.zapretkvn.android.importer.DoorReply? {
    val response = try {
        BrowserTransport.fetch(url = url, headers = headers.toList(), timeoutMillis = 8_000, maxBytes = 256L * 1024)
    } catch (_: BrowserTransport.UnavailableException) {
        return null
    }
    if (response.truncated) return null
    return io.github.zapretkvn.android.importer.DoorReply(response.status, response.body.toString(Charsets.UTF_8), response.header("retry-after")?.trim()?.toLongOrNull())
}

/** Поднятая VPN-сеть: соединение, привязанное к ней, идёт через туннель при любом выборе приложений. */
private fun vpnNetwork(context: Context): Network? {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
    return connectivity.allNetworks.firstOrNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstOrNull false
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

private fun nonVpnNetwork(context: Context): Network? {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val networks = connectivity.allNetworks
    val facts = networks.mapNotNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return@mapNotNull null
        }
        DirectNetworkFacts(
            id = network.networkHandle,
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            captivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
            suspended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
            transportRank = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 0
            },
            notMetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        )
    }
    // Сеть, через которую работает VPN, потом сеть системы по умолчанию (при выключенном VPN).
    val preferred = listOfNotNull(UnderlyingNetworkHint.network, connectivity.activeNetwork).map { it.networkHandle }
    val chosen = chooseDirectNetwork(facts, preferred) ?: return null
    return networks.firstOrNull { it.networkHandle == chosen }
}

/** Сеть с лимитом трафика. Физическая сеть важнее VPN: именно по ней пойдёт загрузка. */
private fun isMeteredNetwork(context: Context): Boolean {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val network = nonVpnNetwork(context) ?: connectivity.activeNetwork ?: return true
    val capabilities = connectivity.getNetworkCapabilities(network) ?: return true
    return !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
}

/**
 * Обновление можно ставить без участия пользователя, только если это не оборвёт его: приложение не на экране,
 * VPN выключен, Android 12+ (USER_ACTION_NOT_REQUIRED), есть разрешение на установку и установщик по записи — мы.
 */
private fun canInstallUpdateUnattended(
    context: Context,
    foreground: AppForeground,
    vpn: VpnController,
): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || foreground.isForeground) return false
    val vpnIdle = vpn.state.value.let { it is VpnConnectionState.Stopped || it is VpnConnectionState.Error }
    if (!vpnIdle || !context.packageManager.canRequestPackageInstalls()) return false
    return runCatching {
        context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName == context.packageName
    }.getOrDefault(false)
}

private fun archiveVersionCode(context: Context, file: File): Long? =
    context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)?.let(PackageInfoCompat::getLongVersionCode)

/** Подробности отчёта, общие для попыток (schema 2, docs/CLIENT_REPORTS.md): ни адресов, ни имён сетей. */
private fun reportContext(
    context: Context,
    settings: io.github.zapretkvn.android.ui.UiSettings,
    masking: Boolean,
): io.github.zapretkvn.clientreports.AttemptDetails {
    val capabilities = nonVpnNetwork(context)?.let { network ->
        context.getSystemService(android.net.ConnectivityManager::class.java)?.getNetworkCapabilities(network)
    }
    val networkType = when {
        capabilities == null -> null
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }
    val short = io.github.zapretkvn.clientreports.ReportVersions::short
    return io.github.zapretkvn.clientreports.AttemptDetails(
        networkType = networkType,
        settings = io.github.zapretkvn.clientreports.ReportSettings(
            mode = "tun",
            dns = settings.dnsMode.name.lowercase(),
            masking = if (masking) "on" else "off",
            quicBlocked = settings.blockQuic,
            ipv6 = settings.appsFamily != "v4",
        ),
        versions = listOfNotNull(
            short(android.os.Build.VERSION.RELEASE)?.let { "os" to it },
            short(BuildConfig.XRAY_CORE_MODULE)?.let { "xray" to it },
            short(BuildConfig.HYSTERIA_CORE_TAG)?.let { "hysteria" to it },
            short(BuildConfig.CORE_TAG)?.let { "singbox" to it },
            short(BuildConfig.AMNEZIA_CORE_MODULE)?.let { "amnezia" to it },
        ).toMap(),
    ).cleaned()
}
