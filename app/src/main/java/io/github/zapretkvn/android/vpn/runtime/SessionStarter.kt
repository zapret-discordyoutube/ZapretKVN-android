package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.networkbootstrap.ServerAddressMemory
import io.github.zapretkvn.networkbootstrap.ServerNameRegistry
import android.os.SystemClock
import io.github.zapretkvn.android.AppContainer
import io.github.zapretkvn.android.ui.lanShareOpenPort
import io.github.zapretkvn.android.diagnostics.RuntimeLog
import io.github.zapretkvn.android.masking.MaskingServerKeys
import io.github.zapretkvn.android.apps.AllowedApplicationSink
import io.github.zapretkvn.android.apps.AppScopeMode
import io.github.zapretkvn.android.apps.homeOnlyPackages
import io.github.zapretkvn.android.apps.DisallowedApplicationSink
import io.github.zapretkvn.android.apps.VpnAppScopeResult
import io.github.zapretkvn.android.apps.selectedPackagesForTunBoundary
import io.github.zapretkvn.android.config.BootstrapConfig
import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.android.config.CoreConfigCheck
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.EntryHopOptions
import io.github.zapretkvn.android.config.WarpAccountRegistration
import io.github.zapretkvn.android.config.WarpMasqueAccount
import io.github.zapretkvn.android.config.WarpEntryHop
import io.github.zapretkvn.android.config.WarpEdges
import io.github.zapretkvn.android.config.WarpHopFacts
import io.github.zapretkvn.android.config.WarpHopSuspension
import io.github.zapretkvn.android.config.ForcedProxyDomains
import io.github.zapretkvn.android.config.AppsFamilyPolicy
import io.github.zapretkvn.android.config.NaiveIpv4Policy
import io.github.zapretkvn.android.config.string
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RuntimeConfigBuilder
import io.github.zapretkvn.android.config.RuntimeConfigOptions
import io.github.zapretkvn.android.config.RuntimeConfigResult
import io.github.zapretkvn.android.config.Ipv6OfferPolicy
import io.github.zapretkvn.android.vpn.Ipv6Offer
import io.github.zapretkvn.android.config.ServerIpv6First
import io.github.zapretkvn.android.slots.SlotRoutes
import io.github.zapretkvn.android.diagnostics.DiagnosticRuntimeMap
import io.github.zapretkvn.android.diagnostics.DiagnosticStageStatus
import io.github.zapretkvn.android.diagnostics.EffectiveOverlaySummary
import io.github.zapretkvn.android.diagnostics.RuntimeErrors
import io.github.zapretkvn.android.diagnostics.RuntimeStartupFailure
import io.github.zapretkvn.android.diagnostics.ServerAddressRedactor
import io.github.zapretkvn.android.diagnostics.VpnTestHooks
import io.github.zapretkvn.android.engines.failover.FailoverTarget
import io.github.zapretkvn.android.engines.hysteria.HysteriaFailureCode
import io.github.zapretkvn.android.engines.singbox.ListStringIterator
import io.github.zapretkvn.android.engines.singbox.SelectorCacheReconciliation
import io.github.zapretkvn.android.hardening.VpnRuntimeHardening
import io.github.zapretkvn.android.network.DefaultNetworkMonitor
import io.github.zapretkvn.android.network.PrivateDnsMode
import io.github.zapretkvn.android.network.UnderlyingNetworkState
import io.github.zapretkvn.android.network.isSettledForConnect
import io.github.zapretkvn.android.network.isUsableForConnect
import io.github.zapretkvn.android.network.policyKey
import io.github.zapretkvn.android.network.probes.HealthCheckResult
import io.github.zapretkvn.android.network.probes.VpnHealthPipeline
import io.github.zapretkvn.android.network.probes.VpnHealthStageOutcome
import io.github.zapretkvn.android.network.probes.VpnServerSilentException
import io.github.zapretkvn.android.platform.AndroidPlatformAdapter
import io.github.zapretkvn.android.platform.VpnSystemPolicyDetector
import io.github.zapretkvn.android.routing.GlobalRoutingPolicy
import io.github.zapretkvn.android.routing.RoutingConfigEditor
import io.github.zapretkvn.android.diagnostics.SecretRedactor
import io.github.zapretkvn.android.slots.ForeignServer
import io.github.zapretkvn.android.slots.ForeignServers
import io.github.zapretkvn.android.slots.ServerRef
import io.github.zapretkvn.android.slots.ProfileServers
import io.github.zapretkvn.android.slots.SlotCatalog
import io.github.zapretkvn.android.slots.SlotIds
import io.github.zapretkvn.android.slots.SlotPlanner
import io.github.zapretkvn.android.slots.SlotMachines
import io.github.zapretkvn.android.slots.SlotServerHealth
import io.github.zapretkvn.android.slots.slotServerHealth
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.ZapretVpnService
import io.github.zapretkvn.networkbootstrap.BootstrapFailureException
import io.github.zapretkvn.networkbootstrap.CodedFailure
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OverrideOptions
import io.github.zapretkvn.clientreports.AttemptBlock
import io.github.zapretkvn.clientreports.ClientReportContract
import io.github.zapretkvn.clientreports.StartFacts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Кандидат замены сервера, выбранный после отказа запуска; сохраняется после готовности. */
internal data class PendingReplacement(
    val profileId: String,
    val candidateJson: String,
    val targetTag: String,
    /** Сервер, отказ которого вызвал замену: запуск к нему не возвращается. */
    val failedTag: String,
)

internal data class StartRequest(
    val token: Long,
    val profileId: String,
    val noCacheLookup: Boolean,
    val updaterRouting: Boolean,
    val replacement: PendingReplacement?,
    /** The TUN of the session before is open: the VPN was working. */
    val overOpenTun: Boolean = false,
)

/** Колбэки работающей сессии. Все потокобезопасны: вызываются из потоков libbox и Android. */
internal interface SessionEvents {
    fun onCoreLogs(generation: Long, messages: List<String>)
    fun onObserverUnavailable(generation: Long, message: String)
    fun onCoreServiceStop()
    fun onUnderlyingNetwork(session: CoreSession, state: UnderlyingNetworkState)

    /** Сессия активна, но ещё не опубликована: подключить наблюдателей. */
    fun onSessionActivated(session: CoreSession)

    /** Отказ, подменённый инструментальным тестом, уже после Connected. */
    fun onInjectedFailure(session: CoreSession, code: HysteriaFailureCode)

    /** Подсказка ядра, подменённая инструментальным тестом: идёт через пробу. */
    fun onInjectedHint(session: CoreSession, code: HysteriaFailureCode)

    /**
     * Стартовая проверка перевела сессию на резервный сервер [toId];
     * [deadIds] проверку не прошли — надзор не должен к ним возвращаться.
     */
    fun onStartupFallback(session: CoreSession, deadIds: List<String>, toId: String, code: HysteriaFailureCode)
}

/**
 * Конвейер запуска одной попытки подключения.
 *
 * Работает в дочерней задаче рантайма и ничего не решает о восстановлении:
 * при любом отказе закрывает свою сессию и бросает исключение, а решение
 * принимает [VpnRuntime]. Каждый шаг сверяет поколение: команда пользователя
 * заменяет попытку сразу, как только поколение сменилось.
 *
 * Единственное, что запуск решает сам, — на каком сервере группы закончить
 * проверку: ядро уже работает, и замена мёртвого сервера — команда селектора
 * ([verifyWithFallback]), а не новая попытка.
 */
internal class SessionStarter(
    private val service: ZapretVpnService,
    private val container: AppContainer,
    private val sessions: SessionSlot,
    private val networkMonitor: () -> DefaultNetworkMonitor,
    private val foreground: (ForegroundState) -> Unit,
    private val events: SessionEvents,
    private val switcher: ServerSwitcher,
    private val scope: kotlinx.coroutines.CoroutineScope,
    /** The TUN that stays open between two sessions. */
    private val hold: io.github.zapretkvn.android.platform.RestartHold,
) {
    private val controller get() = container.vpnController
    private val healthVerifier = SessionHealthVerifier(container)
    private val fallbackAllowance = StartupFallbackAllowance(SystemClock::elapsedRealtime)

    /** Эта попытка запуска поставила серверы за вход через WARP: её отказ может быть отказом входа. */
    @Volatile
    private var hopActedInAttempt = false

    /**
     * Ожидание физической сети вынесено за пределы бюджета подключения: он не
     * должен тратиться на то, что Android ещё поднимает Wi-Fi. Сначала ждём
     * зрелую сеть, затем соглашаемся на любую пригодную; после этого отказ
     * становится `NET-101` — уже восстановимым.
     *
     * @return идентичность сети, на которой начата попытка.
     */
    suspend fun awaitConnectableNetwork(token: Long, profileId: String, updaterRouting: Boolean): String? {
        val monitor = networkMonitor()
        monitor.start()
        if (!monitor.current.isSettledForConnect()) {
            controller.publish(token, VpnConnectionState.Starting(profileId, "Ожидание сети Android", updaterRouting))
            foreground(ForegroundState.CheckingNetwork)
            val settled = try {
                monitor.awaitUnderlying(NETWORK_SETTLE_WAIT_MILLIS) { it.isSettledForConnect() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BootstrapFailureException) {
                null
            }
            if (settled == null) monitor.awaitUnderlying(NETWORK_USABLE_WAIT_MILLIS) { it.isUsableForConnect() }
        }
        return monitor.current.identity
    }

    /**
     * Запуск со входом через WARP, а если вход не заработал, без него (владелец 2026-11-27: VPN не должен падать из-за входа).
     * Вход нужен, чтобы скрыть адрес сервера, а не ценой подключения: когда запуск со входом не прошёл проверку, второй
     * запуск идёт без входа, а на этой сети вход не пробуется [WarpHopSuspension.PAUSE_MILLIS] мс.
     */
    suspend fun startWithDeadline(request: StartRequest) {
        hopActedInAttempt = false
        val hopWanted = container.uiSettingsStore.settings.first().warpEntryHop &&
            !WarpHopSuspension.active(networkMonitor().current.identity)
        try {
            startBudgeted(request, if (hopWanted) HOP_START_TIMEOUT_MILLIS else CONNECTION_START_TIMEOUT_MILLIS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!hopActedInAttempt) throw error
            WarpHopSuspension.suspend(networkMonitor().current.identity)
            RuntimeLog.app(
                4,
                "вход через WARP: запуск со входом не прошёл проверку (${error.javaClass.simpleName}), " +
                    "подключаюсь без входа, вход приостановлен на ${WarpHopSuspension.PAUSE_MILLIS / 60_000} мин на этой сети",
            )
            controller.publishDiagnosticWarning(
                "Вход через WARP не заработал в этой сети: туннель WARP не пропускает трафик. Подключаюсь без входа, " +
                    "адрес сервера виден провайдеру. Вход снова будет пробоваться через ${WarpHopSuspension.PAUSE_MILLIS / 60_000} мин " +
                    "или в другой сети.",
            )
            hopActedInAttempt = false
            startBudgeted(request, CONNECTION_START_TIMEOUT_MILLIS)
        }
    }

    /** Запуск с перебором DNS-кандидатов в общем бюджете [budgetMillis]. */
    private suspend fun startBudgeted(request: StartRequest, budgetMillis: Long) {
        val budget = StartupBudget(SystemClock::elapsedRealtime, budgetMillis)
        val completed = budget.run {
            val configuredMode = container.uiSettingsStore.settings.first().dnsMode
            container.profileStore.initialize()
            val hasProfileDns = configuredMode == DnsMode.Automatic &&
                ConfigAnalyzer.hasProfileDns(container.profileStore.read(request.profileId).json)
            val strictPrivateDns = configuredMode == DnsMode.Automatic && snapshotStrictPrivateDns()
            if (strictPrivateDns) {
                controller.publishDiagnosticWarning(
                    "Strict Private DNS активен: автоматический режим использует DNS Android.",
                )
            }
            val candidates = AutomaticDnsFallbackPolicy.candidates(configuredMode, hasProfileDns, strictPrivateDns)
            var candidateAttemptId = 0
            AutomaticDnsFallbackPolicy.run(
                candidates = candidates,
                onFallback = { previous, candidate, failure ->
                    val failureChain = failure.causes().toList()
                    val failureType = (
                        failureChain.filterIsInstance<CodedFailure>().firstOrNull()?.failureCode
                            ?: failureChain.last().javaClass.simpleName
                        ).take(80)
                    val detail = "Автоматический DNS: ${AutomaticDnsFallbackPolicy.label(previous)} " +
                        "не отвечает ($failureType); пробуем ${AutomaticDnsFallbackPolicy.label(candidate)}." +
                        if (candidate == DnsMode.Android && !strictPrivateDns) {
                            " Системный DNS может передавать запросы без шифрования провайдеру."
                        } else {
                            ""
                        }
                    controller.publishDiagnosticWarning(detail)
                    controller.startConnectionDiagnosticStage(
                        request.token,
                        "dns_fallback_${candidate.name.lowercase()}",
                        "DNS fallback: ${AutomaticDnsFallbackPolicy.label(candidate)}",
                    )
                    controller.publish(
                        request.token,
                        VpnConnectionState.Starting(request.profileId, detail, request.updaterRouting),
                    )
                },
                attempt = { candidate ->
                    candidateAttemptId += 1
                    controller.beginConnectionCandidate(request.token, candidateAttemptId)
                    saidOfStart = StartFacts(
                        pressMs = controller.diagnostics.value.connectionAttempt?.startedAtEpochMillis?.let { (System.currentTimeMillis() - it).coerceIn(0, ClientReportContract.MAX_ELAPSED_MS) },
                        dnsWay = when (candidate) { DnsMode.Android -> StartFacts.ANDROID; DnsMode.FromJson -> StartFacts.JSON; else -> StartFacts.NODE },
                        repeat = (candidateAttemptId - 1).coerceIn(0, 9),
                    )
                    start(request, candidate, budget)
                    true
                },
            )
        } == true
        if (!completed) throw ConnectionStartupTimeoutException(budgetMillis)
    }

    /**
     * Быстрый снапшот системного Private DNS до выбора DNS-кандидатов; ошибка
     * определения не блокирует запуск — строгие гейты внутри [start] остаются
     * страховкой.
     */
    private suspend fun snapshotStrictPrivateDns(): Boolean = try {
        val monitor = networkMonitor()
        monitor.start()
        monitor.runOnStableNetwork(accept = { it.isUsableForConnect() }) {
            it.privateDnsMode == PrivateDnsMode.Strict
        }.value
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        false
    }

    /**
     * Servers of the user's other profiles that a slot may use. Read from the store at every start (a deleted or edited
     * profile is picked up at once); a profile that cannot be read or parsed is skipped, it must never stop a start.
     * Their addresses are registered with the redactor like the active profile's, so logs never show them.
     */
    /**
     * Runtime tags of the servers whose last saved result is a fresh failure («не отвечает», see `hint()`): a slot does
     * not start on them, a pin on one included, so a connect does not begin with a minute of waiting on a dead server.
     */
    private fun slotHealth(profileId: String, activeTags: List<String>, foreign: List<ForeignServer>): SlotServerHealth =
        slotServerHealth(
            container.serverLatencyStore::forProfile, container.slotServerMarks.active(), profileId, activeTags, foreign,
            videoMarks = container.slotServerMarks.activeVideoOnly(),
        )

    private suspend fun loadForeignServers(
        activeId: String,
        activeName: String,
        active: ParsedConfig,
        pinned: Set<ServerRef>,
    ): List<ForeignServer> {
        val others = container.profileStore.profiles.value.filter { it.id != activeId }.mapNotNull { meta ->
            try {
                val config = ParsedConfig.parse(container.profileStore.read(meta.id).json)
                config.root?.let { root -> ProfileServers(meta.id, meta.name, root) to config }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                null
            }
        }
        val activeRoot = active.root ?: return emptyList()
        val foreign = ForeignServers.collect(ProfileServers(activeId, activeName, activeRoot), others.map { it.first }, pinned)
        val used = foreign.map { it.ref.profileId }.toSet()
        others.filter { it.first.profileId in used }.forEach { (profile, config) ->
            ServerAddressRedactor.registerProfile(profile.profileId, config)
        }
        return foreign
    }

    private fun checkCurrent(token: Long) {
        check(token == controller.currentGeneration()) { "Запуск отменён." }
    }

    private suspend fun start(request: StartRequest, dnsMode: DnsMode, budget: StartupBudget) {
        val token = request.token
        val profileId = request.profileId
        val updaterRouting = request.updaterRouting
        container.clientReporter.beginAttempt(token)
        require(profileId.isNotBlank()) { "Профиль не выбран." }
        val systemPolicy = VpnSystemPolicyDetector.detect(service)
        controller.publishVpnSystemPolicy(token, systemPolicy)
        systemPolicy.blockingMessage?.let(::error)
        container.libboxRuntime.initialize().getOrThrow()
        // profileStore.initialize() уже выполнен в startWithDeadline перед перебором DNS-кандидатов.
        var profile = container.profileStore.read(profileId)
        // Один вызов на попытку: он нужен и для переподвязки путей, и для итогового routing.
        val installed = container.ruleSetAssetManager.ensureInstalled()
        // Профиль разбирается один раз на каждую смену его текста; дальше по пути
        // подключения идёт готовое дерево ([ParsedConfig]), а не строка.
        var profileConfig = ParsedConfig.parse(profile.json)
        if (RoutingConfigEditor.usesManagedLocalRuleSets(profileConfig)) {
            val rebound = RoutingConfigEditor.rebindManagedRuleSetPaths(profileConfig, installed)
            if (rebound != profile.json) {
                container.profileStore.update(profileId, rebound)
                profile = container.profileStore.read(profileId)
                profileConfig = ParsedConfig.parse(profile.json)
            }
        }
        request.replacement
            ?.takeIf { it.profileId == profileId }
            ?.let { pending ->
                profile = profile.copy(json = pending.candidateJson)
                profileConfig = ParsedConfig.parse(pending.candidateJson)
            }
        val storedConfig = profileConfig
        val storedRouting = withContext(Dispatchers.Default) { RoutingConfigEditor.inspect(storedConfig) }
        val policy = container.routingPolicyStore.getOrInitialize(
            GlobalRoutingPolicy(preset = storedRouting.preset, rules = storedRouting.rules),
        )
        val routingEdit = withContext(Dispatchers.Default) {
            RoutingConfigEditor.applyParsed(storedConfig, policy.preset, policy.rules, installed)
        }
        val effectiveRouting = routingEdit.result.json
        val effectiveJson = VpnTestHooks.transformEffectiveRouting(effectiveRouting)
        // Дерево результата маршрутизации уже есть; повторный разбор нужен, только
        // если тестовый хук подменил текст.
        val effectiveConfig = if (effectiveJson == effectiveRouting) {
            routingEdit.config
        } else {
            ParsedConfig.parse(effectiveJson)
        }
        profile = profile.copy(json = effectiveJson)
        val uiSettings = container.uiSettingsStore.settings.first()
        // The old session is closed by now: nobody writes these files.
        if (uiSettings.tailscaleReset) {
            withContext(Dispatchers.IO) { java.io.File(service.filesDir, TAILSCALE_DIRECTORY).deleteRecursively() }
            container.uiSettingsStore.tailscaleResetDone()
        }
        val masking = container.maskingTrial.applyTo(container.maskingSettingsStore.settings.first())
        val configuredDnsMode = uiSettings.dnsMode
        check(dnsMode != DnsMode.Automatic) {
            "Автоматический DNS должен быть разрешён в один runtime-кандидат до запуска core."
        }
        val vpnHiding = uiSettings.vpnHiding
        if (dnsMode == DnsMode.FromJson) {
            ConfigAnalyzer.dnsWarnings(effectiveConfig).forEach(controller::publishDiagnosticWarning)
        }
        val onPhone = io.github.zapretkvn.android.apps.AndroidPackageAvailability(service.packageManager)
        // Also at a start without the screen (a tile, after a reboot): the service an app signs in through is on the same side of the VPN.
        val followed = container.appSelectionStore.followCompanions(io.github.zapretkvn.android.apps.CompanionApps.ALL.filterTo(HashSet(), onPhone::isInstalled))
        if (followed.isNotEmpty()) RuntimeLog.app(4, "Приложения: вместе со своими приложениями через VPN пошли службы входа: ${followed.joinToString()}")
        if (uiSettings.tailscale) {
            val joined = container.appSelectionStore.adoptKnownHome(withContext(Dispatchers.IO) { onPhone.installed() })
            if (joined.isNotEmpty()) RuntimeLog.app(4, "Tailscale: приложения для домашнего сервера сами получили доступ к домашним устройствам: ${joined.size}")
        }
        val appSelection = container.appSelectionStore.selection.first()
        val homeApps = if (uiSettings.tailscale) appSelection.homeOnlyPackages() else emptySet()
        val selectedPackages = appSelection.selectedPackagesForTunBoundary(withHome = uiSettings.tailscale)
        val preflight = container.vpnAppScopePreflight.apply(
            selectedPackages = selectedPackages,
            mode = appSelection.mode,
            allowedSink = AllowedApplicationSink { },
            disallowedSink = DisallowedApplicationSink { },
        )
        val effectivePackages = when (preflight) {
            is VpnAppScopeResult.Ready -> {
                if (preflight.skippedPackages.isNotEmpty()) {
                    controller.publishDiagnosticWarning(
                        "Пропущены недоступные приложения: " + preflight.skippedPackages.joinToString(),
                    )
                }
                preflight.effectivePackages
            }
            VpnAppScopeResult.EmptyAllowlist -> error(
                if (appSelection.mode == AppScopeMode.Include) {
                    "Выберите хотя бы одно приложение для VPN."
                } else {
                    "Выберите хотя бы одно приложение для прямого доступа вне VPN; пустой список заблокирован."
                },
            )
            is VpnAppScopeResult.MissingApplications -> error(
                "Не осталось доступных выбранных приложений. Выберите хотя бы одно.",
            )
            is VpnAppScopeResult.BuilderFailure -> error(
                "Android отклонил приложение ${preflight.packageName}: ${preflight.reason}",
            )
        }

        controller.startConnectionDiagnosticStage(token, "android_network", "Сеть и политика Android")
        controller.publish(token, VpnConnectionState.Starting(profileId, "Проверка сети Android", updaterRouting))
        foreground(ForegroundState.CheckingNetwork)
        val monitor = networkMonitor()
        monitor.start()
        controller.startConnectionDiagnosticStage(token, "bootstrap", "Адрес сервера")
        // До bootstrap: его ошибки («VPN-сервер не отвечает: host:port») уже
        // показывают адрес сервера как «<сервер ep-…>».
        ServerAddressRedactor.registerProfile(profileId, effectiveConfig)
        val networkBootstrap = monitor.runOnStableNetwork(
            maxNetworkChanges = BOOTSTRAP_MAX_NETWORK_CHANGES,
            timeoutMillis = NETWORK_USABLE_WAIT_MILLIS,
            accept = { it.isUsableForConnect() },
        ) { candidate ->
            val underlying = if (VpnTestHooks.consumeCaptivePortalOverride()) {
                candidate.copy(captivePortal = true, validated = false)
            } else {
                candidate
            }
            controller.publishDiagnosticNetwork(token, underlying)
            if (underlying.captivePortal) throw CaptivePortalException()
            if (underlying.privateDnsMode == PrivateDnsMode.Strict &&
                (configuredDnsMode == DnsMode.Secure ||
                    (configuredDnsMode == DnsMode.Automatic && dnsMode != DnsMode.Android))
            ) {
                throw StrictPrivateDnsException(
                    "Strict Private DNS несовместим с этим режимом. Выберите «DNS Android» или «Из JSON».",
                )
            }
            if (underlying.privateDnsMode == PrivateDnsMode.Strict &&
                dnsMode == DnsMode.Android &&
                (!underlying.privateDnsActive || !underlying.validated)
            ) {
                throw StrictPrivateDnsException(
                    "Strict Private DNS не отвечает. Исправьте системную настройку или выберите «Из JSON».",
                )
            }
            container.proxyBootstrapper.prepare(
                profileId = profileId,
                config = effectiveConfig,
                underlying = checkNotNull(underlying.network),
                noCacheLookup = request.noCacheLookup,
            )
        }
        val underlying = networkBootstrap.network
        val preparedBootstrap = networkBootstrap.value
        // Strict Private DNS: DoT/DoH Android к резолверу пользователя ведём напрямую,
        // как без VPN (см. RuntimeConfigOptions.privateDnsRoute).
        val privateDnsRoute = if (underlying.privateDnsMode == PrivateDnsMode.Strict) {
            val physical = underlying.network
            PrivateDnsRoutes.forStrict(underlying.privateDnsServerName) { host ->
                physical?.getAllByName(host).orEmpty().mapNotNull { it.hostAddress }
            }
        } else {
            null
        }
        preparedBootstrap.target?.let { target ->
            container.clientReporter.noteAddress(target.hostname, preparedBootstrap.addresses.firstOrNull()?.hostAddress)
        }
        preparedBootstrap.target?.let { target ->
            ServerAddressRedactor.registerAliases(
                target.hostname,
                preparedBootstrap.addresses.mapNotNull { it.hostAddress },
            )
        }

        controller.startConnectionDiagnosticStage(token, "runtime_config", "Runtime overlay")
        RuntimeLog.configure(uiSettings.resetStalledFlows)
        io.github.zapretkvn.android.config.ManagedHealthProbe.use(io.github.zapretkvn.android.config.CheckSites.parse(container.checkSites.read()))   // before the routes of these hosts are written
        val uplinkIpv6 = uplinkHasIpv6(underlying.network)
        val serverIpv6First = ServerIpv6First.enabled(uiSettings.serverIpv6First, uplinkIpv6)
        // A new attempt starts without the old «У сервера есть IPv6» hint; the facts below let a failed start say why IPv4 may be the problem.
        controller.publishIpv6Offer(null)
        dialFacts = DialFacts(uiSettings.serverIpv6First, uplinkIpv6, underlying.network)
        // «Адреса для приложений» (owner via main 2026-12-03, V6): IPv6 for apps only where the selected server's row carries it
        // (`zapret-row-caps`), or as the person chose. A row without IPv6 (every naive exit today) gets IPv4 answers and a fast refusal of IPv6.
        val rowHasIpv6 = AppsFamilyPolicy.rowHasIpv6(
            effectiveConfig.root,
            BootstrapConfig.selectedProxyTag(effectiveConfig),
            container.clientReporter.serverIds::lookup,
            container.rowCaps::hasIpv6,
        )
        val dnsIpv4Only = AppsFamilyPolicy.ipv4For(uiSettings.appsFamily, rowHasIpv6, uplinkIpv6)
        RuntimeLog.app(
            4,
            "настройки сессии: dns=${dnsMode.name} appsFamily=${uiSettings.appsFamily} rowIpv6=$rowHasIpv6 ipv4Only=$dnsIpv4Only " +
                "blockQuic=${uiSettings.blockQuic} " +
                "resetStalledFlows=${uiSettings.resetStalledFlows} serverIpv6First=$serverIpv6First " +
                "(настройка=${uiSettings.serverIpv6First}, IPv6 у сети=$uplinkIpv6) warpEntryHop=${uiSettings.warpEntryHop}",
        )
        RuntimeLog.app(
            4,
            "маршрут: через VPN всегда, даже с российским адресом: ${ForcedProxyDomains.suffixes.joinToString()}",
        )
        // Раздельные серверы (docs/SERVICE_SLOTS.md): по слоту на selector. Нужен управляемый профиль минимум с двумя
        // серверами; иначе слоты молча не создаются и работает один общий selector, как раньше.
        // Пул слота: серверы активного профиля и серверы остальных профилей (решение владельца 2026-11-14).
        // The services of the «Сервисы» tab (owner 2026-12-18, «как на виндовс»): those on a server of their own become slots, those on the
        // main server or past the tunnel become plain route rules ([appRoutes]).
        val serviceModes = io.github.zapretkvn.android.slots.ServiceModes.decode(uiSettings.serviceModes, uiSettings.serviceSlots)
        val ownServices = io.github.zapretkvn.android.slots.ServiceModes.own(serviceModes)
        val slotsOn = ownServices.isNotEmpty()
        val foreignServers = if (slotsOn && SlotRoutes.managedServers(effectiveConfig.root) != null) {
            loadForeignServers(profileId, profile.metadata.name, effectiveConfig, uiSettings.slotPins.values.mapNotNullTo(mutableSetOf(), ServerRef::parse))
        } else {
            emptyList()
        }
        val slotPlan = if (slotsOn) {
            SlotRoutes.managedServers(effectiveConfig.root)?.let { managed ->
                val pins = ForeignServers.runtimePins(uiSettings.slotPins, profileId, foreignServers)
                val health = slotHealth(profileId, managed.tags, foreignServers)
                // A country for a service (owner 2026-12-18): its pool is the servers whose name carries that flag; none such = any.
                val allTags = managed.tags + foreignServers.map { it.runtimeTag }
                val pools = uiSettings.slotCountries.mapNotNull { (service, flag) ->
                    allTags.filter { io.github.zapretkvn.core.uimodel.ServerName.parse(it).flag == flag }.takeIf { it.isNotEmpty() }?.let { service to it }
                }.toMap()
                SlotPlanner.plan(
                    SlotCatalog.forServices(ownServices, pins, pools, uiSettings.ownApps),
                    managed.tags + foreignServers.map { it.runtimeTag },
                    managed.selected,
                    selectedPackages,
                    unusable = health.blocked(),
                    alive = health.alive,
                    // Servers that played YouTube fast in the past go first for the YouTube slot (a fast ping says
                    // nothing about video: field case 2026-11-15, 4virtual answered in 5 ms and starved every video).
                    proven = mapOf(
                        SlotIds.YOUTUBE to managed.tags.filter { RuntimeLog.youtubeProven(it, SlotPlanner.YOUTUBE_PROVEN_BYTES_PER_SECOND) }.toSet(),
                    ),
                    // Entries of one machine count as one server (names and the addresses earlier sessions resolved).
                    machines = SlotMachines.of(effectiveConfig.root, foreignServers, ServerAddressMemory::addressesOf),
                    // A slot whose pool holds a naive line gets IPv4-only names (naive refuses IPv6 destinations).
                    ipv4OnlyServers = NaiveIpv4Policy.forcedTags(effectiveConfig.root) +
                        foreignServers.filter { NaiveIpv4Policy.forcedFor(it.outbound.string("type"), it.outbound.string("server")) }
                            .map { it.runtimeTag },
                ).copy(
                    foreign = foreignServers,
                    skippedFailed = (health.blocked() - setOfNotNull(managed.selected)).size,
                    pinnedSkipped = (pins.values.toSet() intersect health.blocked()).size,
                )
            }
        } else {
            null
        }
        if (slotsOn) {
            RuntimeLog.app(
                4,
                if (slotPlan == null || slotPlan.specs.isEmpty()) {
                    "слоты: включены, но профиль без управляемого selector или с одним сервером: один общий сервер"
                } else {
                    "слоты: " + slotPlan.specs.joinToString("; ") { "${it.slotId}=${it.defaultMember} из ${it.members.size}" } +
                        (if (foreignServers.isEmpty()) "" else "; серверов из других профилей: ${foreignServers.size}") +
                        (if (slotPlan.skippedFailed == 0) "" else "; обойдено серверов с недавним отказом: ${slotPlan.skippedFailed}") +
                        (if (slotPlan.pinnedSkipped == 0) "" else "; закреплённый сервер плохой, выбран лучший: ${slotPlan.pinnedSkipped}") +
                        "; остальные приложения идут через основной сервер"
                },
            )
        }
        WarpHopFacts.record(uiSettings.warpEntryHop, null)
        val hopStartedAt = SystemClock.elapsedRealtime()
        // The entry is used by this launch only when the account is there; a provider that blocks the registration must not
        // stop the connect (owner 2026-11-26, "fix both completely"): this launch goes on without it and says so.
        val hopPaused = uiSettings.warpEntryHop && WarpHopSuspension.active(networkMonitor().current.identity)
        if (hopPaused) {
            RuntimeLog.app(4, "вход через WARP: приостановлен после отказа, ещё ${WarpHopSuspension.remainingMillis() / 1000} с")
        }
        var hopOn = uiSettings.warpEntryHop && !hopPaused
        // Both accounts must be there before the entry is used (owner 2026-11-27: "try to break through at least once and then
        // reuse that account"). When the provider blocks the registration, this launch goes on without the entry and the
        // accounts are registered through the VPN as soon as it is up; the connect then restarts with the entry.
        var accountsViaVpn = false
        if (hopOn) {
            // The accounts are registered by the app, over several routes, before the core needs them: a provider may reset the
            // core's own request to the Cloudflare API (field report on Windows, 2026-11-25). Only the route is logged.
            val accountFile = java.io.File(service.filesDir, "warp-entry-profile.json")
            val registration = withContext(Dispatchers.IO) { WarpAccountRegistration.ensureAccount(accountFile) }
            WarpHopFacts.record(true, registration)
            RuntimeLog.app(
                4,
                if (registration.ok) "вход через WARP: аккаунт готов (${registration.route}, ${SystemClock.elapsedRealtime() - hopStartedAt} мс)"
                else "вход через WARP: аккаунт не зарегистрирован (${registration.route}: ${registration.detail}, ${SystemClock.elapsedRealtime() - hopStartedAt} мс)",
            )
            var accountsReady = registration.ok
            if (registration.ok) {
                // The second account, for the MASQUE tunnel the core falls back to where WireGuard is cut (field report
                // 2026-11-27, 0.6.64 on mobile data: WireGuard answered the handshake and then carried nothing, MASQUE had no
                // account, the connect was refused). A short wait here, never a long one: a blocked API is told by the budget.
                val masqueStartedAt = SystemClock.elapsedRealtime()
                val masque = withContext(Dispatchers.IO) { WarpMasqueAccount.ensure(accountFile, budgetMs = MASQUE_ACCOUNT_BUDGET_MS) }
                if (masque.route != "cached") {
                    RuntimeLog.app(
                        4,
                        if (masque.ok) "вход через WARP: аккаунт MASQUE готов (${masque.route}, ${masque.elapsedMs} мс)"
                        else "вход через WARP: аккаунт MASQUE не зарегистрирован (${masque.route}: ${masque.detail}, ${SystemClock.elapsedRealtime() - masqueStartedAt} мс)",
                    )
                }
                accountsReady = masque.ok
            }
            if (!accountsReady) {
                hopOn = false
                accountsViaVpn = true
                controller.publishDiagnosticWarning(
                    "Не удалось зарегистрировать аккаунт WARP: провайдер блокирует запрос. Это подключение идёт без входа " +
                        "через WARP, адрес сервера на этот раз виден провайдеру. После подключения аккаунт будет " +
                        "зарегистрирован через VPN, и вход через WARP включится сам.",
                )
            }
        }
        // The start got the short budget of a start with the entry, and the entry was not used (the registration is blocked:
        // field report 0.6.68, 19 s went to the registration and the plain connect had 16 s left instead of 45): a plain
        // connect gets its whole budget back.
        if (uiSettings.warpEntryHop && !hopOn && !hopPaused) budget.restart(CONNECTION_START_TIMEOUT_MILLIS)
        val keysStartedAt = SystemClock.elapsedRealtime()
        val maskingKeys = MaskingServerKeys.of(profileId, effectiveConfig.root, foreignServers)
        val keysMillis = SystemClock.elapsedRealtime() - keysStartedAt
        val tailnet = tailnetOptions(uiSettings, service.filesDir)?.copy(homeApps = homeApps)
        if (tailnet != null) RuntimeLog.app(
            4,
            "Tailscale: узел включён" + (if (tailnet.homeDns != null) ", домашние имена спрашиваются у своего DNS" else "") +
                (if (homeApps.isNotEmpty()) ", только к домашним устройствам ходят приложений: ${homeApps.size}" else ""),
        )
        val buildStartedAt = SystemClock.elapsedRealtime()
        RemovedLines.reset()   // a new session starts from the stored (fresh) profile
        // lines pinned to IPv4 report ip_family v4 even where the app never sees the address (naive resolves in its own process)
        runCatching { container.clientReporter.noteIpv4Only(NaiveIpv4Policy.forcedTags(effectiveConfig.root)) }
        val runtimeReady = when (
            val runtime = RuntimeConfigBuilder.build(
                effectiveConfig,
                enableTrafficStats = true,
                options = RuntimeConfigOptions(
                    dnsMode = dnsMode,
                    proxyIpv4Only = dnsIpv4Only,
                    ipv6Reject = dnsIpv4Only,
                    ipv4ModeReady = !dnsIpv4Only && uiSettings.appsFamily == "auto",
                    // subscriptions load through the VPN first: this app's requests to their hosts are pinned to it (owner 2026-12-03)
                    ownFetchHosts = runCatching {
                        container.subscriptionSourceStore.ids().mapNotNull { id ->
                            container.subscriptionSourceStore.get(id)?.url?.let { u -> runCatching { java.net.URI(u).host }.getOrNull() }
                        }
                    }.getOrDefault(emptyList()),
                    blockQuic = uiSettings.blockQuic,
                    serverIpv6First = serverIpv6First,
                    entryHop = EntryHopOptions(
                        java.io.File(service.filesDir, "warp-entry-profile.json").absolutePath,
                        // other WARP edges the service sent (header zapret-warp-edges), tried right after the account's own
                        extraEdges = WarpEdges.load(java.io.File(service.filesDir, "warp-entry-profile.json")),
                    )
                        .takeIf { hopOn },
                    // The stock naive client ships as libnaive.so in the native library directory (the only place an app
                    // may exec from); a build without it leaves null and a profile with a naive server is refused clearly.
                    naiveExecutablePath = java.io.File(service.applicationInfo.nativeLibraryDir, "libnaive.so")
                        .takeIf { it.isFile && it.canExecute() }?.absolutePath,
                    dnsOverride = uiSettings.dnsOverride,
                    bootstrapHost = preparedBootstrap.overlay,
                    vpnHiding = vpnHiding,
                    healthCheckPackageName = service.packageName,
                    updaterPackageName = service.packageName.takeIf { updaterRouting },
                    standingUpdaterPackageName = service.packageName,
                    blockedPackages = appSelection.blockedPackages,
                    // Явный «DNS Android»: проксируемые имена идут к DNS узла, а не
                    // провайдеру открытым DNS. Strict Private DNS (шифрованный DoT
                    // выбранного пользователем резолвера) и резерв «Автоматического»
                    // режима, где DNS узла уже отказал, остаются целиком на Android.
                    androidDnsProxiedViaNode = configuredDnsMode == DnsMode.Android &&
                        underlying.privateDnsMode != PrivateDnsMode.Strict,
                    privateDnsRoute = privateDnsRoute,
                    slotRoutes = slotPlan?.specs.orEmpty(),
                    extraOutbounds = foreignServers.map { it.outbound },
                    masking = masking,
                    maskingServerKeys = maskingKeys,
                    lanShare = lanShareOptions(uiSettings),
                    appRoutes = io.github.zapretkvn.android.config.AppRouteSpec.of(serviceModes, selectedPackages),
                    tailnet = tailnet,
                ),
            )
        ) {
            is RuntimeConfigResult.Ready -> runtime
            is RuntimeConfigResult.Invalid -> runtime.code
                ?.let { code -> throw RuntimeConfigRejectedException(runtime.message, code) }
                ?: error(runtime.message)
        }
        val buildMillis = SystemClock.elapsedRealtime() - buildStartedAt
        MaskingServerKeys.logLine(masking.enabled, runtimeReady.masking)?.let { RuntimeLog.app(4, it) }
        if (hopOn) {
            hopActedInAttempt = runtimeReady.hopChained > 0
            // The line that shows the hop acted: how many servers dial through WARP (0 = no server to enter, hop not added).
            // The builder counts them as it chains them: scanning the finished text for the detours cost 5.4 s on a phone.
            RuntimeLog.app(4, "вход через WARP: серверов через вход=${runtimeReady.hopChained}")
        }
        // Owner request 2026-11-26 ("taking too long"): where the time of the "runtime overlay" stage goes, on every start.
        RuntimeLog.app(
            4,
            "runtime overlay: сборка $buildMillis мс (${runtimeReady.phases}), ключи маскировки $keysMillis мс, " +
                "конфиг ${runtimeReady.json.length / 1024} КБ",
        )
        container.maskingTrial.logLine()?.let { RuntimeLog.app(4, it) }
        container.maskingTrial.publish(MaskingServerKeys.tunable(profileId, effectiveConfig.root, foreignServers))
        val runtimeJson = runtimeReady.config.root?.let { io.github.zapretkvn.android.config.JsonConfig.format(io.github.zapretkvn.android.config.UdpPatience.apply(it)) } ?: runtimeReady.json
        val parseStartedAt = SystemClock.elapsedRealtime()
        val runtimeConfig = runtimeReady.config
        val parseMillis = SystemClock.elapsedRealtime() - parseStartedAt
        val summaryStartedAt = SystemClock.elapsedRealtime()
        controller.publishEffectiveOverlay(token, EffectiveOverlaySummary.create(runtimeConfig, dnsMode))
        RuntimeLog.app(
            4,
            "runtime overlay: разбор готового конфига $parseMillis мс, сводка ${SystemClock.elapsedRealtime() - summaryStartedAt} мс",
        )
        // Проверка ядром не зависит от adapter и command server и идёт рядом с ними;
        // результат нужен строго перед startOrReloadService (awaitConfigCheck).
        val configCheck = CoreConfigCheckRun.launch(
            check = CoreConfigCheck.shared,
            runtimeJson = runtimeJson,
            elapsedRealtime = SystemClock::elapsedRealtime,
            epochMillis = System::currentTimeMillis,
        )

        controller.startConnectionDiagnosticStage(token, "platform_adapter", "Подготовка Android VPN adapter")
        controller.publish(token, VpnConnectionState.Starting(profileId, "Создание TUN", updaterRouting))
        foreground(ForegroundState.CreatingTun)
        val outboundDescriptions = ConfigAnalyzer.outboundDescriptions(effectiveConfig)
        val selectorGroups = ConfigAnalyzer.selectorGroups(effectiveConfig)
        val primaryGroupTag = BootstrapConfig.selectedProxyTag(runtimeConfig)
        val selectedOutboundTag = selectorGroups
            .firstOrNull { it.tag == primaryGroupTag }
            ?.default
            ?.takeIf(outboundDescriptions::containsKey)
        controller.attachDiagnosticRuntimeMap(
            token,
            DiagnosticRuntimeMap.create(
                profileId = profileId,
                profileName = profile.metadata.name,
                descriptions = outboundDescriptions,
                selectedRawTag = selectedOutboundTag,
            ),
        )
        val session = CoreSession(
            profileId = profileId,
            profileName = profile.metadata.name,
            profileConfig = effectiveConfig,
            generation = token,
            networkMonitor = monitor,
            networkPolicyKey = underlying.policyKey(),
            outboundDescriptions = outboundDescriptions,
            selectorGroups = selectorGroups,
            primaryGroupTag = primaryGroupTag,
            initialSelectedOutboundTag = selectedOutboundTag,
            runtimeDnsMode = dnsMode,
            updaterRouting = updaterRouting,
            controller = controller,
            scope = scope,
            externalIpProbe = container.vpnExternalIpProbe,
            serviceProbePaths = container.serviceProbePaths,
            latencyStore = container.serverLatencyStore,
            slotPlan = slotPlan?.takeIf { it.specs.isNotEmpty() },
            userIpv4Only = uiSettings.appsFamily == "v4",
            appsFamily = uiSettings.appsFamily,
            dnsIpv4Applied = dnsIpv4Only,
            ipv4ModeReady = io.github.zapretkvn.android.config.AppsIpv4Mode.ready(runtimeConfig.root),
            tailnetOn = tailnet != null,
            startedWithIpv6 = uplinkIpv6,
            networkBound = runtimeReady.hopChained > 0,
        )
        session.startedOverOpenTun = request.overOpenTun
        session.zeroDownSink = container.clientReporter::onZeroDown   // destination networks the line cannot reach (zero_down, owner 2026-12-17)
        session.serverCarriesSink = container.clientReporter::onServerCarries   // a server of the person's own that works, no address and no name (owner 2026-12-26)
        session.udpHourSink = container.clientReporter::onUdpHour   // the numbers of UDP over NaiveProxy (owner 2026-12-29)
        session.breaksSink = { line, pauses ->
            container.breakHistory.addDay(System.currentTimeMillis(), pauses.steps[0], pauses.watchedSeconds.toDouble(), line)
            pauses.each.forEach { container.breakHistory.add(io.github.zapretkvn.clientreports.LineBreak(it.fromMillis, it.longMillis / 1000.0, line, it.end)) }
        }
        session.linePausesSink = container.clientReporter::onLinePauses   // the short breaks of a line (owner 2026-12-31)
        session.videoNodesSink = container.clientReporter::onVideoNodes   // speed and answers of the YouTube cache nodes (owner 2026-12-25)
        if (!sessions.registerPending(session, token)) {
            session.close()
            throw CancellationException("Запуск отменён.")
        }
        val verified: VerifiedServer
        // Отказ проверки конфигурации уходит наружу как есть, без RuntimeStartupFailure:
        // так он классифицировался, когда проверка шла до создания сессии.
        var configFailure: Throwable? = null
        try {
            session.attachPlatform(
                AndroidPlatformAdapter(
                    service = service,
                    selectedPackages = selectedPackages,
                    scopeMode = appSelection.mode,
                    expectedPackages = effectivePackages,
                    scopePreflight = container.vpnAppScopePreflight,
                    networkMonitor = monitor,
                    sessionName = VpnRuntimeHardening.sessionName(vpnHiding),
                    hold = hold,
                ),
            )
            controller.startConnectionDiagnosticStage(token, "command_server", "Запуск локального command server")
            val commandServer = Libbox.newCommandServer(
                CoreServerHandler(events::onCoreServiceStop),
                session.platform(),
            )
            session.attachServer(commandServer)
            commandServer.start()
            // Тот же стрим CommandLog питает и журнал диагностики: он открыт до запуска
            // сервиса, поэтому стартовые строки доходят до обоих потребителей с первой.
            session.openRuntimeErrorClient(
                onLogs = events::onCoreLogs,
                onUnavailable = events::onObserverUnavailable,
                mirrorDiagnostics = true,
            )
            configFailure = awaitConfigCheck(token, profileId, updaterRouting, configCheck)
            configFailure?.let { throw it }
            controller.startConnectionDiagnosticStage(token, "core_service", "Запуск sing-box и создание TUN")
            // Имена серверов группы: локальный DNS-транспорт спрашивает их
            // доверенным путём; системным — только выбранный, если DoH недоступен.
            ServerNameRegistry.replace(
                BootstrapConfig.serverHostnames(runtimeConfig),
                BootstrapConfig.serverHostsByTag(runtimeConfig),
                BootstrapConfig.target(runtimeConfig)?.hostname,
            )
            // Серверы слотов тоже разрешаются доверенным путём, а при его отказе — системным, как выбранный.
            ServerNameRegistry.useForSlots(slotPlan?.specs?.map { it.defaultMember }.orEmpty())
            commandServer.startOrReloadService(
                runtimeJson,
                OverrideOptions().apply {
                    includePackage = ListStringIterator(
                        if (appSelection.mode == AppScopeMode.Include) effectivePackages else emptyList(),
                    )
                    excludePackage = ListStringIterator(
                        if (appSelection.mode == AppScopeMode.Exclude) effectivePackages else emptyList(),
                    )
                    autoRedirect = false
                },
            )
            session.markLibboxStarted()
            checkCurrent(token)

            // Подписки на core-лог (ошибки и диагностика) уже открыты до запуска сервиса:
            // ошибки рукопожатия/транспорта/DNS остаются доступны, даже если
            // health-check провалится и сессия сразу закроется.
            controller.startConnectionDiagnosticStage(token, "group_client", "Чтение selector-групп")
            val groupClient = Libbox.newCommandClient(
                GroupClientHandler(
                    controller,
                    token,
                    session.outboundDescriptions,
                    session.primaryGroupTag,
                    session::onRuntimeGroups,
                ),
                CommandClientOptions().apply { addCommand(Libbox.CommandGroup) },
            )
            session.attachGroupClient(groupClient)
            groupClient.connect()
            session.sayAppsFamily()
            checkCurrent(token)
            reconcileSelectorSelection(session, groupClient, runtimeConfig)
            checkCurrent(token)
            controller.publish(token, VpnConnectionState.Starting(profileId, "Проверка DNS и HTTPS", updaterRouting))
            foreground(ForegroundState.CheckingHealth)
            val dnsServer = session.platform().internalDnsServer ?: error("libbox не передал внутренний DNS TUN.")
            val failedBefore = request.replacement?.takeIf { it.profileId == profileId }?.failedTag
            verified = verifyWithFallback(session, effectiveConfig, dnsServer, budget, failedBefore)
            checkCurrent(token)
            controller.startConnectionDiagnosticStage(token, "finalize", "Финализация сессии")
            // Bootstrap готовился для исходного сервера: после перехода на резервный
            // он описывает не тот сервер, через который идёт подключение.
            if (!verified.switched) container.proxyBootstrapper.recordSuccess(profileId, preparedBootstrap)
            session.requireRuntimeErrorClient()
            check(sessions.activate(session, token)) { "Запуск отменён." }
            // Закрыть гонку pending→active: отключение наблюдателя между первой
            // проверкой и публикацией тоже должно провалить запуск.
            session.requireRuntimeErrorClient()
            session.attachNetworkObserver(monitor.observe { state -> events.onUnderlyingNetwork(session, state) })
            events.onSessionActivated(session)
            if (verified.health.externalIpProbeAllowed) onExitChanged(session)
            // Кандидат замены сохраняется только после готовности конфигурации,
            // ядра, TUN, DNS/HTTPS и всех наблюдателей сессии. Если проверку
            // прошёл не он, а резервный, профиль уже сохранён переключением.
            request.replacement
                ?.takeIf { it.profileId == profileId && !verified.switched }
                ?.let { pending -> container.profileStore.update(profileId, pending.candidateJson) }
        } catch (error: Throwable) {
            val startupFailure = when {
                error === configFailure || error is CancellationException || error is RuntimeStartupFailure -> error
                else -> RuntimeStartupFailure(
                    error,
                    RuntimeErrors.bestEvidence(controller.runtimeErrors.forGeneration(token)),
                )
            }
            sessions.discard(session)
            session.close()
            throw startupFailure
        }

        if (token == controller.currentGeneration() && sessions.active() === session) {
            // Connected — точка передачи: публикуется только после всех шагов,
            // владеющих сессией. Команда пользователя может заменить попытку
            // сразу, как только это состояние видно.
            controller.publish(
                token,
                VpnConnectionState.Connected(
                    profileId = profileId,
                    profileName = profile.metadata.name,
                    connectedAtEpochMillis = System.currentTimeMillis(),
                    updaterRouting = updaterRouting,
                ),
            )
            foreground(ForegroundState.Connected)
            if (accountsViaVpn) registerAccountsThroughVpn(token, java.io.File(service.filesDir, "warp-entry-profile.json"))
            if (VpnTestHooks.consumeHysteriaFailureObserverDisconnect()) {
                scope.launch {
                    yield()
                    session.simulateFailureLogDisconnect()
                }
            }
            VpnTestHooks.consumeHysteriaFailure()?.let { code -> events.onInjectedFailure(session, code) }
            VpnTestHooks.consumeCoreHint()?.let { code -> events.onInjectedHint(session, code) }
        }
    }

    /**
     * The connect that runs without the WARP entry (the provider blocks the registration): the accounts are registered through
     * the VPN itself (the app's own traffic goes through the selected server), and the connect restarts with the entry.
     * Registered once, reused for good: the files stay. A failure is logged and said once; the next connect tries again.
     */
    private fun registerAccountsThroughVpn(token: Long, accountFile: java.io.File) {
        scope.launch(Dispatchers.IO) {
            val startedAt = SystemClock.elapsedRealtime()
            val wireGuard = WarpAccountRegistration.ensureAccount(accountFile, timeoutMs = 10_000, budgetMs = 30_000, viaVpn = true)
            val masque = if (wireGuard.ok) WarpMasqueAccount.ensure(accountFile, timeoutMs = 10_000, budgetMs = 30_000, viaVpn = true) else null
            val ok = wireGuard.ok && masque?.ok == true
            RuntimeLog.app(
                4,
                if (ok) "вход через WARP: аккаунты зарегистрированы через VPN (${SystemClock.elapsedRealtime() - startedAt} мс), перезапуск со входом через WARP"
                else "вход через WARP: аккаунты через VPN не зарегистрированы (WireGuard ${wireGuard.ok}: ${wireGuard.detail}; MASQUE ${masque?.ok}: ${masque?.detail}, ${SystemClock.elapsedRealtime() - startedAt} мс)",
            )
            if (ok) {
                WarpHopSuspension.clear()
                if (token == controller.currentGeneration()) controller.restartIfConnected("Аккаунт WARP зарегистрирован")
            } else {
                controller.publishDiagnosticWarning(
                    "Аккаунт WARP не удалось зарегистрировать и через VPN: подключение работает без входа через WARP. " +
                        "Попытка повторится при следующем подключении.",
                )
            }
        }
    }

    /**
     * Дожидается проверки конфигурации ядром и записывает стадию `check_config`
     * (длительность настоящей проверки; при пропуске по кэшу `detail="cached"`).
     *
     * @return отказ ядра — тогда стадия остаётся текущей, как и раньше, а вызывающий
     * бросает его; `null` — конфигурация принята.
     */
    private suspend fun awaitConfigCheck(
        token: Long,
        profileId: String,
        updaterRouting: Boolean,
        check: Deferred<CoreConfigCheckRun>,
    ): Throwable? {
        val waiting = !check.isCompleted
        if (waiting) {
            controller.publish(token, VpnConnectionState.Starting(profileId, "Проверка sing-box", updaterRouting))
            foreground(ForegroundState.ValidatingCore)
        }
        val run = check.await()
        if (waiting) foreground(ForegroundState.CreatingTun)
        val failure = run.failure
        if (failure != null) {
            controller.startConnectionDiagnosticStage(token, CONFIG_CHECK_STAGE, CONFIG_CHECK_LABEL)
            return failure
        }
        controller.recordConnectionDiagnosticStage(
            generation = token,
            key = CONFIG_CHECK_STAGE,
            label = CONFIG_CHECK_LABEL,
            startedAtElapsedRealtimeMillis = run.startedAtElapsedMillis,
            startedAtEpochMillis = run.startedAtEpochMillis,
            durationMillis = run.durationMillis,
            status = DiagnosticStageStatus.Success,
            detail = if (run.cached) "cached" else null,
        )
        checkCurrent(token)
        return null
    }

    /** What the report says about the way from the press to this attempt ([StartFacts]). */
    @Volatile
    private var saidOfStart = StartFacts.NONE

    private class VerifiedServer(val health: HealthCheckResult, val switched: Boolean)

    /**
     * The check of the selected line, with the lines that could replace it asked beside it after the head start ([StartRace]). [onOvertaken]
     * is told which line answered first; the selected one then fails as a silent server.
     */
    private suspend fun verifySelected(
        session: CoreSession,
        selected: ParsedConfig,
        dnsServer: String,
        failedBefore: String?,
        onOvertaken: (String) -> Unit,
    ): HealthCheckResult {
        val plan = if (hopActedInAttempt) null else FailoverPlanner.plan(session.profileConfig, session.runtimeSelections(), session.primaryGroupTag)
        val spares = plan?.let {
            PathSupervisor.rank(it, container.serverLatencyStore.failoverHints(session.profileId), excluded = setOfNotNull(failedBefore))
        }.orEmpty().take(StartupFallbackPolicy.SPARES_ASKED)
        if (plan == null || spares.isEmpty()) return verifyServer(session, selected, dnsServer)
        val before = session.proxyDownlink() ?: 0L
        val end = StartRace.run(
            answering = { (session.proxyDownlink() ?: 0L) > before || session.naiveServerAnswered(plan.currentId) },
            spare = {
                controller.startConnectionDiagnosticStage(session.generation, "spare_lines", "Сервер молчит: проверяем запасные, не бросая его")
                StartRace.firstAlive(spares.map { it.id }) { line -> session.checkServerFirst(plan.groupTag, line) == RelayVerdict.Alive }
            },
        ) { verifyServer(session, selected, dnsServer) }
        return when (end) {
            is StartRace.Outcome.Finished -> end.result.getOrThrow()
            is StartRace.Outcome.Overtaken -> {
                onOvertaken(end.by)
                throw VpnServerSilentException(OvertakenBySpare())
            }
        }
    }

    /** Та же проверка DNS/HTTPS для выбранного сервера и для каждого кандидата. */
    private suspend fun verifySpare(session: CoreSession, json: String, dnsServer: String): HealthCheckResult =
        verifyServer(session, ParsedConfig.parse(json), dnsServer, AttemptBlock.FALLBACK)

    private suspend fun verifyServer(
        session: CoreSession,
        config: ParsedConfig,
        dnsServer: String,
        // A second way of DNS is the app's own new beginning, not the person's (until 0.8.5 it was told as «user»).
        trigger: String = if (controller.diagnostics.value.connectionAttempt?.trigger == USER_START && (saidOfStart.repeat ?: 0) == 0) AttemptBlock.USER else AttemptBlock.RESTART,
    ): HealthCheckResult = healthVerifier.verify(session, config, dnsServer, reportStages = true, trigger = trigger, start = saidOfStart)

    /**
     * Проверяет выбранный сервер; если мёртв именно он
     * ([StartupFallbackPolicy]), перебирает кандидатов его группы командой
     * селектора в том же ядре — тем же [ServerSwitcher] и в том же порядке, что
     * надзор работающей сессии. Перебор идёт под собственным бюджетом
     * ([StartupBudget.apart]); кандидат берётся, только пока его хватает на
     * полную проверку. [failedBefore] — сервер, отказ которого уже вызвал
     * перезапуск с заменой: к нему перебор не возвращается.
     *
     * Никто не прошёл — селектор возвращён, а наружу уходит отказ исходного
     * сервера с его свидетельством ядра, замороженным до переключений.
     */
    private suspend fun verifyWithFallback(
        session: CoreSession,
        selected: ParsedConfig,
        dnsServer: String,
        budget: StartupBudget,
        failedBefore: String?,
    ): VerifiedServer {
        verifyKnownDeadFirst(session, dnsServer, budget, failedBefore)?.let { return it }
        var answeredFirst: String? = null
        val failure = try {
            val health = verifySelected(session, selected, dnsServer, failedBefore) { answeredFirst = it }
            FailoverPlanner.plan(session.profileConfig, session.runtimeSelections(), session.primaryGroupTag)?.let { session.recordWorked(it.currentId) }
            return VerifiedServer(health, switched = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error
        }
        val token = session.generation
        val evidence = RuntimeErrors.bestEvidence(controller.runtimeErrors.forGeneration(token))
        val original = RuntimeStartupFailure(failure, evidence)
        // Through the WARP entry every candidate goes through the same entry: a dead entry kills them all, so the other
        // servers are tried by the second start, without the entry (`startWithDeadline`).
        if (hopActedInAttempt) throw original
        val plan = FailoverPlanner.plan(session.profileConfig, session.runtimeSelections(), session.primaryGroupTag)
        val code = StartupFallbackPolicy.deadServerCode(failure, evidence, plan) ?: throw original
        checkNotNull(plan)
        val dead = listOfNotNull(plan.currentId, failedBefore).toMutableList()
        val candidates = PathSupervisor.rank(
            plan,
            container.serverLatencyStore.failoverHints(session.profileId),
            excluded = setOfNotNull(failedBefore),
        ).sortedByDescending { it.id == answeredFirst }.take(StartupFallbackPolicy.MAX_CANDIDATES_PER_START)
        val verifyMillis = VpnHealthPipeline.HEALTH_TIMEOUT_MILLIS
        val switched = budget.apart(StartupFallbackPolicy.budgetMillis(verifyMillis)) {
            fallbackTo(candidates, session, plan, dnsServer, budget, verifyMillis, dead)
        }
        offerIpv6IfPossible(session, plan.currentId)
        if (switched != null) {
            events.onStartupFallback(session, dead, switched.first, code)
            return VerifiedServer(switched.second, switched = true)
        }
        // Nobody answered: it may be the internet itself, so the red marks wait until something works (LineMarks).
        System.currentTimeMillis().let { now -> dead.distinct().forEach { session.recordUnreachable(it, now) } }
        throw original
    }

    /**
     * Сервер, не ответивший на пробу меньше [FAILOVER_FAILURE_TTL_MILLIS] назад, не проверяется полной проверкой запуска:
     * мёртвый сервер стоил 16-18 с (три круга DNS и HTTPS) прежде, чем начинался перебор резервных (измерение 2026-11-28 на
     * реальном профиле тестового человека: 7 из 18 серверов). Сразу идёт перебор резервных тем же [fallbackTo]; если
     * никто не прошёл, селектор возвращён и выбранный сервер проверяется как всегда (проба могла устареть). Владелец
     * 2026-11-28: ускорение (c). Выключатель: [StartupFallbackPolicy.SKIP_KNOWN_DEAD_AT_START].
     *
     * @return null — пропуск не применился или резервные не прошли: идёт обычная проверка выбранного сервера.
     */
    private suspend fun verifyKnownDeadFirst(
        session: CoreSession,
        dnsServer: String,
        budget: StartupBudget,
        failedBefore: String?,
    ): VerifiedServer? {
        if (!StartupFallbackPolicy.SKIP_KNOWN_DEAD_AT_START || hopActedInAttempt) return null
        val plan = FailoverPlanner.plan(session.profileConfig, session.runtimeSelections(), session.primaryGroupTag) ?: return null
        val hints = container.serverLatencyStore.failoverHints(session.profileId)
        if (!StartupFallbackPolicy.isKnownDead(hints[plan.currentId])) return null
        val candidates = PathSupervisor.rank(plan, hints, excluded = setOfNotNull(failedBefore))
            .take(StartupFallbackPolicy.MAX_CANDIDATES_PER_START)
        if (candidates.isEmpty()) return null
        val token = session.generation
        controller.startConnectionDiagnosticStage(
            token,
            "known_dead_skip",
            "Сервер не отвечал на недавнюю пробу: проверка пропущена, пробуем резервный",
        )
        val dead = listOfNotNull(plan.currentId, failedBefore).toMutableList()
        val verifyMillis = VpnHealthPipeline.HEALTH_TIMEOUT_MILLIS
        val switched = budget.apart(StartupFallbackPolicy.budgetMillis(verifyMillis)) {
            fallbackTo(candidates, session, plan, dnsServer, budget, verifyMillis, dead)
        } ?: return null
        events.onStartupFallback(session, dead, switched.first, HysteriaFailureCode.TARGET_NETWORK_TIMEOUT)
        return VerifiedServer(switched.second, switched = true)
    }

    /** @return тег и результат проверки первого прошедшего кандидата; null — никто не прошёл. */
    private suspend fun fallbackTo(
        candidates: List<FailoverTarget>,
        session: CoreSession,
        plan: FailoverPlan,
        dnsServer: String,
        budget: StartupBudget,
        verifyMillis: Long,
        dead: MutableList<String>,
    ): Pair<String, HealthCheckResult>? {
        val token = session.generation
        for (candidate in candidates) {
            if (!StartupFallbackPolicy.fitsBudget(budget.remainingMillis(), verifyMillis)) break
            if (!fallbackAllowance.tryTake()) break
            checkCurrent(token)
            controller.startConnectionDiagnosticStage(token, "server_fallback", "Переключение на резервный сервер")
            controller.publish(
                token,
                VpnConnectionState.Starting(
                    session.profileId,
                    "Сервер не отвечает, проверка резервного",
                    session.updaterRouting,
                ),
            )
            var health: HealthCheckResult? = null
            val outcome = switcher.switchOrRollback(
                session,
                plan.groupTag,
                candidate.id,
                SwitchVerifier { candidateSession, json -> health = verifySpare(candidateSession, json, dnsServer) },
            )
            when (outcome) {
                SwitchOutcome.Committed -> return candidate.id to checkNotNull(health)
                is SwitchOutcome.RolledBack -> dead += candidate.id
                // Состояние селектора неизвестно: продолжать перебор нельзя.
                is SwitchOutcome.CoreUnreachable -> break
            }
        }
        return null
    }

    /**
     * Выход сессии определён или сменился (подключение, переключение сервера). Внешний IP здесь
     * НЕ запрашивается: сервис IP вызывается только по явному нажатию пользователя
     * ([CoreSession.requestExternalIp]), чтобы проверки не выдавали серверы провайдеру.
     */
    fun onExitChanged(session: CoreSession) {
        // Сменился сервер или выход: прежние выводы о сервисах и прежний IP относились к другому узлу.
        session.markServicesStale()
        session.cancelExternalIpRequest()
        // Проверка доступности сервисов после подключения больше не запускается сама:
        // всплеск запросов при каждом подключении — заметный ритм. Только по нажатию.
    }

    /**
     * Навязывает ядру сервер из сохранённого профиля сразу после старта.
     *
     * Без этого `cache.db` переопределял `selector.default`: сервер, выбранный
     * при остановленном ядре, молча игнорировался, а health-check и весь
     * трафик уходили через застрявший в кэше outbound. Отказ команды не
     * прерывает подключение: фактический сервер виден в диагностике.
     */
    private suspend fun reconcileSelectorSelection(session: CoreSession, client: CommandClient, runtime: ParsedConfig) {
        val selections = withContext(Dispatchers.Default) {
            SelectorCacheReconciliation.selections(ConfigAnalyzer.selectorGroups(runtime))
        }
        selections.forEach { selection ->
            try {
                ServerNameRegistry.selectTag(selection.outboundTag)
                withContext(Dispatchers.IO) { client.selectOutbound(selection.groupTag, selection.outboundTag) }
                session.recordCommandedSelection(selection.groupTag, selection.outboundTag)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                controller.publishDiagnosticWarning(
                    "Не удалось применить сервер ${SecretRedactor.redactInline(selection.outboundTag)} " +
                        "группы ${SecretRedactor.redactInline(selection.groupTag)}: " +
                        SecretRedactor.redactInline(error.message.orEmpty()),
                )
            }
        }
    }

    /** What the family decision of the running start was based on (setting, network IPv6, the network the app dials from). */
    private class DialFacts(val settingOn: Boolean, val uplinkIpv6: Boolean, val network: android.net.Network?)

    @Volatile private var dialFacts: DialFacts? = null

    /**
     * The selected server did not answer over IPv4 (a start check failed): when its name has an IPv6 address and IPv6 was not
     * used (setting off, or the network has none), the screen gets the hint of [Ipv6OfferPolicy]. The setting is never
     * changed here (owner 2026-11-29: nothing on the sly); only the user's button turns it on.
     */
    private suspend fun offerIpv6IfPossible(session: CoreSession, failedTag: String) {
        val facts = dialFacts ?: return
        if (facts.settingOn && facts.uplinkIpv6) return // IPv6 was tried first already
        val host = outboundServer(session.profileConfig.root, failedTag) ?: return
        val hasIpv6 = withContext(Dispatchers.IO) {
            withTimeoutOrNull(2_000L) {
                runCatching {
                    val addresses = facts.network?.getAllByName(host) ?: java.net.InetAddress.getAllByName(host)
                    addresses.any { it is java.net.Inet6Address }
                }.getOrDefault(false)
            } ?: false
        }
        val reason = Ipv6OfferPolicy.decide(facts.settingOn, facts.uplinkIpv6, hasIpv6) ?: return
        controller.publishIpv6Offer(Ipv6Offer(reason, failedTag))
        controller.publishDiagnosticWarning(Ipv6OfferPolicy.text(reason, SecretRedactor.redactInline(failedTag)))
    }

    private fun outboundServer(root: kotlinx.serialization.json.JsonObject?, tag: String): String? =
        (root?.get("outbounds") as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            ?.firstOrNull { (it["tag"] as? kotlinx.serialization.json.JsonPrimitive)?.content == tag }
            ?.get("server")?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.content
            ?.trim()?.takeIf { it.isNotEmpty() }

    /** Собственный глобальный IPv6 у основной сети (LinkProperties, без зондов); любая ошибка — «нет». */
    fun uplinkHasIpv6(network: android.net.Network?): Boolean {
        network ?: return false
        if (VpnTestHooks.rowIpv6() != null) return true
        return runCatching {
            val properties = service.getSystemService(android.net.ConnectivityManager::class.java)
                ?.getLinkProperties(network) ?: return@runCatching false
            ServerIpv6First.uplinkHasIpv6(
                addresses = properties.linkAddresses.map { it.address },
                hasDefaultIpv6Route = properties.routes.any { route ->
                    route.isDefaultRoute && route.destination.address is java.net.Inet6Address
                },
            )
        }.getOrDefault(false)
    }

    internal companion object {
        const val CONNECTION_START_TIMEOUT_MILLIS = 45_000L

        /** A start with the WARP entry that is not up by then falls back to a start without it. */
        const val HOP_START_TIMEOUT_MILLIS = 50_000L

        /** The MASQUE account is waited for this long at most; a blocked API is told by the budget, the connect goes on without the entry. */
        private const val MASQUE_ACCOUNT_BUDGET_MS = 12_000

        /** The trigger of a connection the person began ([io.github.zapretkvn.android.vpn.VpnController.beginConnectionDiagnostic]). */
        const val USER_START = "user_start"
        private const val CONFIG_CHECK_STAGE = "check_config"
        private const val CONFIG_CHECK_LABEL = "Проверка конфигурации ядром"

        /** Ожидание зрелой сети перед попыткой; в бюджет подключения не входит. */
        const val NETWORK_SETTLE_WAIT_MILLIS = 10_000L

        /** Компромисс, если Android так и не подтвердил доступ в интернет. */
        const val NETWORK_USABLE_WAIT_MILLIS = 15_000L

        /** Bootstrap переживает две смены сети: переход Wi-Fi ↔ cellular не атомарен. */
        const val BOOTSTRAP_MAX_NETWORK_CHANGES = 2
    }
}

/** The Tailscale node of this start; null: it is off. The files of the login stay in the app's private storage and in no backup. */
internal fun tailnetOptions(settings: io.github.zapretkvn.android.ui.UiSettings, filesDir: java.io.File): io.github.zapretkvn.android.config.TailnetOptions? {
    if (!settings.tailscale) return null
    val names = io.github.zapretkvn.android.tailnet.TailnetNames
    val domain = names.domain(settings.tailscaleHomeDomain)
    val dns = names.dnsAddress(settings.tailscaleHomeDns)
    return io.github.zapretkvn.android.config.TailnetOptions(
        stateDirectory = java.io.File(filesDir, TAILSCALE_DIRECTORY).absolutePath,
        hostname = names.hostname(android.os.Build.MODEL.orEmpty()),
        homeDomain = domain.takeIf { dns != null },
        homeDns = dns.takeIf { domain != null },
        listenPort = TAILSCALE_PORT,
        // The tests run their own control server; a release build never reads the file.
        controlUrl = if (!io.github.zapretkvn.android.BuildConfig.DEBUG) null
        else java.io.File(filesDir, "tailscale-control-url").takeIf { it.isFile }?.readText()?.trim(),
    )
}

internal const val TAILSCALE_DIRECTORY = "tailscale"

/** One for the life of the process: the VPN starts again within seconds after a change of the server. A taken port falls back to any. */
private val TAILSCALE_PORT: Int by lazy { kotlin.random.Random.nextInt(41_000, 60_000) }

/** The LAN share of this start: on, with a login, and the device has a home-network address (none on mobile data only). */
internal fun lanShareOptions(settings: io.github.zapretkvn.android.ui.UiSettings): io.github.zapretkvn.android.config.LanShareOptions? {
    if (!settings.lanShare || settings.lanSharePassword.isEmpty()) return null
    val address = io.github.zapretkvn.android.importer.PhoneSendServer.localAddress()?.hostAddress ?: return null
    // Without a password only in a network known to be a home one: a private address of an unknown kind gets the login port alone.
    val open = settings.lanShareOpen && io.github.zapretkvn.android.network.HomeNetworkAddress.current(strict = true)?.hostAddress == address
    return io.github.zapretkvn.android.config.LanShareOptions(
        address, settings.lanSharePort, settings.lanShareUser, settings.lanSharePassword,
        openPort = settings.lanShareOpenPort.takeIf { open },
    )
}
