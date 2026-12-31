package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.engines.failover.LineScopes
import io.github.zapretkvn.android.profiles.NaiveKeyException
import io.github.zapretkvn.android.slots.OwnApps
import io.github.zapretkvn.android.slots.SlotDns
import io.github.zapretkvn.android.slots.SlotRouteSpec
import io.github.zapretkvn.android.slots.SlotRoutes
import io.github.zapretkvn.android.slots.SlotSelectors
import io.github.zapretkvn.android.routing.RoutingConfigEditor
import io.github.zapretkvn.android.hardening.RuntimeHardeningResult
import io.github.zapretkvn.android.hardening.VpnHidingOptions
import io.github.zapretkvn.android.hardening.VpnRuntimeHardening
import io.github.zapretkvn.masking.MaskingApplier
import io.github.zapretkvn.masking.merge.MaskingSettings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class ManagedHealthEndpoint(
    val code: String,
    val host: String,
    val url: String,
)

/**
 * One HTTPS request is made on connect; later endpoints are used only after real failures.
 *
 * Only connectivity-check URLs: node network policy (VPnBot network-policy-v3) rejects
 * public DoH resolvers and IP-discovery services on every node, so probing those
 * measures the policy instead of the tunnel. ManagedHealthProbeTest guards this list.
 */
internal object ManagedHealthProbe {
    /** The list of the running session ([CheckSites]): it changes only at a start, together with the routes and DNS rules of these hosts. */
    @Volatile
    var endpoints: List<ManagedHealthEndpoint> = CheckSites.builtIn
        private set
    val hosts: List<String> get() = endpoints.map(ManagedHealthEndpoint::host)

    fun use(list: List<ManagedHealthEndpoint>) { endpoints = list }

    /** Host sets written by earlier releases, still recognized in exported configs. */
    val legacyHostSets = listOf(
        setOf("cp.cloudflare.com", "connectivitycheck.gstatic.com", "dns.opendns.com"),
        setOf("cp.cloudflare.com", "connectivitycheck.gstatic.com", "www.google.com"),
    )
}

data class RuntimeConfigOptions(
    val dnsMode: DnsMode = DnsMode.FromJson,
    val proxyIpv4Only: Boolean = true,
    /**
     * Отказ на UDP 443 (QUIC/HTTP3) в runtime-копии: клиент сразу откатывается на TCP. Правило
     * ставится после служебных правил и перед пользовательскими, в любом режиме DNS.
     */
    val blockQuic: Boolean = false,
    /**
     * Apps are told IPv4 only ([AppsFamilyPolicy]: a row without IPv6, or the person's choice): public IPv6 flows are refused in the
     * core at once. AAAA answers are already filtered, but a browser can still dial an IPv6 address from an HTTPS-record hint or its
     * cache (Windows field archive 2026-12-02: 135 refused tunnels to one Cloudflare IPv6 through a naive exit, "everything hangs").
     * The refusal makes it fall back to IPv4 immediately. Private and link-local IPv6 stay allowed.
     */
    val ipv6Reject: Boolean = false,
    /** Both families now, IPv4 only later without a restart, when the session moves to a server without IPv6 ([AppsIpv4Mode]). */
    val ipv4ModeReady: Boolean = false,
    /**
     * Hosts of the app's subscriptions (owner 2026-12-03: subscriptions load THROUGH THE VPN first, «it's better this way, safer»).
     * This app's own requests to them are pinned to the VPN before the «Russia directly» rules ([ownFetchRule]); other apps and the
     * app's direct fallback (bound to the physical network) are not touched.
     */
    val ownFetchHosts: List<String> = emptyList(),
    /** IPv6 к серверу первым ([ServerIpv6First]): уже с учётом IPv6 у основной сети. */
    val serverIpv6First: Boolean = false,
    val dnsOverride: DnsOverride = DnsOverride(),
    val bootstrapHost: BootstrapHostOverlay? = null,
    val vpnHiding: VpnHidingOptions = VpnHidingOptions(),
    val healthCheckPackageName: String? = null,
    val updaterPackageName: String? = null,
    /**
     * Постоянный маршрут обновлений: запросы самого приложения к Forgejo идут
     * через выбранный proxy в каждой сессии, поэтому обновлятору не нужно
     * перезапускать подключённый VPN. Без выбранного proxy правило молча
     * пропускается (в отличие от [updaterPackageName], который требует proxy).
     */
    val standingUpdaterPackageName: String? = null,
    val blockedPackages: Set<String> = emptySet(),
    /**
     * Режим «DNS Android»: имена проксируемых сайтов разрешает DNS узла внутри
     * туннеля (как в «Защищённом»), а провайдеру открытым DNS не уходят. Direct-
     * домены и имена самих VPN-серверов остаются на системном resolver Android.
     *
     * Выключать нужно там, где проксируемые имена обязаны остаться на системном
     * DNS: strict Private DNS (шифрованный DoT выбранного пользователем резолвера)
     * и последний резерв «Автоматического» режима (DNS узла к этому моменту уже
     * отказал). Без выбранного proxy флаг ничего не меняет.
     */
    val androidDnsProxiedViaNode: Boolean = true,
    /**
     * Strict Private DNS нижней сети: Android шифрует DNS и VPN-сети, отправляя DoT
     * (853) или DoH (443) к резолверу пользователя внутрь TUN. Этот путь ведёт
     * напрямую по физической сети — так же, как Android ходит к тому же резолверу
     * без VPN, и как уже ходит наш local DNS. Через proxy он зависел бы от узла:
     * узел мог не пропускать 853, а лишний handshake не укладывался в проверку.
     */
    val privateDnsRoute: PrivateDnsRoute? = null,
    /**
     * Раздельные серверы (docs/SERVICE_SLOTS.md): по одному selector и набору правил маршрута на слот. Пусто (по
     * умолчанию) значит один общий selector, как раньше. Слоты нужны управляемому профилю с выбранным proxy: без
     * него они молча пропускаются.
     */
    val slotRoutes: List<SlotRouteSpec> = emptyList(),
    /**
     * Servers of OTHER profiles that slots may use (docs/SERVICE_SLOTS.md, pool of all profiles). Only those that are
     * members of a usable slot are added to the runtime outbounds; they never join the main selector and the stored
     * profile is never edited. Tags must already be unique (see `ForeignServers`).
     */
    val extraOutbounds: List<JsonObject> = emptyList(),
    /**
     * Маскировка (:masking): применяется к runtime-копии серверов при каждом запуске, сохранённый профиль не меняется.
     * [maskingServerKeys] сопоставляет runtime-тег сервера с ключом, под которым хранится его собственная настройка
     * (ServerRef.encode()); сервер без ключа получает общие настройки.
     */
    val masking: MaskingSettings = MaskingSettings.OFF,
    val maskingServerKeys: Map<String, String> = emptyMap(),
    /**
     * Вход через Cloudflare WARP ([WarpEntryHop], владелец 2026-11-25): null выключает. Сохранённый профиль не меняется,
     * правка только в runtime-копии; WARP только вход к серверу, не выход.
     */
    val entryHop: EntryHopOptions? = null,
    /**
     * Путь к родному клиенту NaiveProxy (`libnaive.so` из каталога нативных библиотек приложения). Только runtime-копия: в
     * сохранённый профиль путь не попадает, чтобы профиль переживал переустановку и перенос. Null означает, что клиента
     * нет; профиль с naive-сервером тогда не запускается с понятной причиной.
     */
    val naiveExecutablePath: String? = null,
    /**
     * Раздача прокси в домашнюю сеть (владелец 2026-12-18: «можно ли настроить вручную раздачу прокси по локалке»): SOCKS5/HTTP
     * на адресе устройства в домашней сети, только с логином и паролем. Null выключает. Только runtime-копия.
     */
    val lanShare: LanShareOptions? = null,
    /** Services on the main server or past the tunnel (owner 2026-12-18, the «Сервисы» tab like Windows): plain route rules. */
    val appRoutes: List<AppRouteSpec> = emptyList(),
    /** Tailscale inside the core ([TailscaleOverlay]); null: off. Runtime copy only. */
    val tailnet: TailnetOptions? = null,
)

/**
 * A service of the «Сервисы» tab that goes through the main server ([viaMain]) or straight past the tunnel: its apps, names and
 * addresses get route rules to the managed selector or to `direct`, next to the slot rules (apps first, then names, then addresses).
 */
data class AppRouteSpec(val serviceId: String, val viaMain: Boolean, val packages: List<String>, val domainSuffixes: List<String>, val cidrs: List<String>) {
    companion object {
        fun of(modes: Map<String, io.github.zapretkvn.android.slots.ServiceMode>, installed: Collection<String>): List<AppRouteSpec> =
            io.github.zapretkvn.android.slots.ServiceModes.specs(modes).mapNotNull { spec ->
                val mode = modes[spec.id] ?: return@mapNotNull null
                if (mode != io.github.zapretkvn.android.slots.ServiceMode.Main && mode != io.github.zapretkvn.android.slots.ServiceMode.Direct) return@mapNotNull null
                val packages = (spec.packages + installed.filter { name -> spec.packagePrefixes.any(name::startsWith) }).sorted()
                AppRouteSpec(spec.id, mode == io.github.zapretkvn.android.slots.ServiceMode.Main, packages, spec.domainSuffixes.sorted(), spec.cidrs.sorted())
            }

        fun rules(specs: List<AppRouteSpec>, mainTag: String?): List<JsonObject> = buildList {
            fun target(spec: AppRouteSpec): String? = if (spec.viaMain) mainTag else "direct"
            for ((field, pick) in listOf<Pair<String, (AppRouteSpec) -> List<String>>>("package_name" to { it.packages }, "domain_suffix" to { it.domainSuffixes }, "ip_cidr" to { it.cidrs })) {
                specs.forEach { spec ->
                    val values = pick(spec); val out = target(spec) ?: return@forEach
                    if (values.isNotEmpty()) add(buildJsonObject { put(field, JsonArray(values.map(::JsonPrimitive))); put("action", "route"); put("outbound", out) })
                }
            }
        }
    }
}

/**
 * A `mixed` inbound on the device's home-network address with one login; other devices of the network use the VPN through it.
 * [openPort] is a second one without a login, for a TV or a console that cannot type one: only private addresses are let in there.
 * Two ports, because a client that comes with a login cannot agree with a port that asks for none.
 */
data class LanShareOptions(val listen: String, val port: Int, val username: String, val password: String, val openPort: Int? = null) {
    companion object {
        const val TAG = "lan-share-in"
        const val OPEN_TAG = "lan-open-in"
    }
}

/** [profilePath] закрытый файл аккаунта WARP в каталоге приложения: перезапуск берёт его, а не регистрирует устройство заново. */
data class EntryHopOptions(val profilePath: String, val extraEdges: List<kotlinx.serialization.json.JsonObject> = emptyList())

/**
 * Резолвер strict Private DNS: имя из настроек Android и его адреса, полученные
 * через нижнюю сеть. Адресов может не быть (резолв не удался) — тогда DoT
 * распознаётся по SNI.
 */
data class PrivateDnsRoute(val hostname: String, val addresses: List<String>)

sealed interface RuntimeConfigResult {
    data class Ready(val json: String, val masking: MaskingReport = MaskingReport.NONE) : RuntimeConfigResult {
        @Volatile
        private var parsed: ParsedConfig? = null

        /** Сколько заняла каждая часть сборки, одной строкой для журнала (не участвует в сравнении результатов). */
        @Volatile
        var phases: String = ""
            internal set

        /**
         * Сколько серверов и endpoint-ов этой сборки идут через вход WARP (0 без входа). Счёт ведёт сам сборщик в момент,
         * когда ставит `detour`: поиск по тексту готового конфига регулярным выражением стоил 2,5 с на эмуляторе и
         * 5,4 с на телефоне при 1448 серверах (замер 2026-11-26), а сборка всего конфига занимает 0,2 с.
         */
        @Volatile
        var hopChained: Int = 0
            internal set

        /**
         * Разобранный [json]. Сборщик уже держит это дерево и передаёт его сюда,
         * поэтому потребителям runtime JSON не нужен ещё один разбор; у `Ready`,
         * созданного вручную, дерево разбирается при первом обращении.
         */
        val config: ParsedConfig
            get() = parsed ?: ParsedConfig.parse(json).also { parsed = it }

        internal fun withConfig(config: ParsedConfig): Ready = apply { parsed = config }
    }
    data class Invalid(val message: String, val code: String? = null) : RuntimeConfigResult
}

/** What masking did to this runtime copy: how many servers changed and the notes per runtime tag. */
data class MaskingReport(val changed: Int, val notes: Map<String, List<String>>) {
    companion object {
        val NONE = MaskingReport(0, emptyMap())
    }
}

/**
 * Produces an in-memory service configuration. The stored profile is never rewritten here.
 * Android owns the per-app boundary; sing-box only routes traffic that Android admitted to TUN.
 */
object RuntimeConfigBuilder {
    fun build(
        raw: String,
        enableTrafficStats: Boolean = false,
        options: RuntimeConfigOptions = RuntimeConfigOptions(),
    ): RuntimeConfigResult {
        val config = try {
            ParsedConfig.parse(raw)
        } catch (_: Exception) {
            return invalid("JSON содержит синтаксическую ошибку.")
        }
        return build(config, enableTrafficStats, options)
    }

    /** Та же сборка по уже разобранному профилю: без повторного разбора JSON. */
    fun build(
        config: ParsedConfig,
        enableTrafficStats: Boolean = false,
        options: RuntimeConfigOptions = RuntimeConfigOptions(),
    ): RuntimeConfigResult {
        val phaseLog = StringBuilder()
        var phaseStart = System.nanoTime()
        fun phase(name: String) {
            val now = System.nanoTime()
            if (phaseLog.isNotEmpty()) phaseLog.append(", ")
            phaseLog.append(name).append(' ').append((now - phaseStart) / 1_000_000).append(" мс")
            phaseStart = now
        }
        val storedRoot = config.root
            ?: return invalid("Корень конфигурации должен быть JSON-объектом.")
        // Materialize Android endpoint defaults before hardening so the outer
        // TUN can be clamped to the effective userspace WireGuard MTU.
        val compatibleRoot = applyAndroidWireGuardCompatibility(storedRoot)
        val hardenedRoot = when (val hardened = VpnRuntimeHardening.apply(compatibleRoot, options.vpnHiding)) {
            is RuntimeHardeningResult.Ready -> hardened.root
            is RuntimeHardeningResult.Blocked -> return invalid(hardened.message)
        }
        // Серверы-заглушки провайдера и VLESS без защиты на публичный адрес Xray 26.11 не соберёт: они убираются из
        // рантайм-конфига, иначе запуск останавливается целиком. Если не остаётся ни одного сервера группы или убран
        // выбранный сервер, называется причина (CFG-121).
        val stripped = PlainTransportPolicy.strip(hardenedRoot)
        val root = stripped.root
        if (stripped.removed.isNotEmpty() &&
            (PlainTransportPolicy.hasEmptyGroup(root) || BootstrapConfig.selectedProxyTag(config) in stripped.removed)
        ) {
            return RuntimeConfigResult.Invalid(PlainTransportPolicy.RUNTIME_MESSAGE, PlainTransportPolicy.FAILURE_CODE)
        }

        phase("политика")
        findForbiddenField(root)?.let { field ->
            return invalid("Поле '$field' несовместимо с Android VPN и запрещено в MVP.")
        }
        // Отключённая проверка сертификата без отпечатка: сервер может подменить любой
        // посредник. Уже сохранённые профили и сырой JSON не запускаются (CFG-120).
        if (TlsVerificationPolicy.violatingTags(root).isNotEmpty()) {
            return RuntimeConfigResult.Invalid(TlsVerificationPolicy.RUNTIME_MESSAGE, TlsVerificationPolicy.FAILURE_CODE)
        }

        val inbounds = root["inbounds"] as? JsonArray
            ?: return invalid("Нужен ровно один TUN inbound.")
        val tunEntries = inbounds.mapIndexedNotNull { index, element ->
            (element as? JsonObject)
                ?.takeIf { it.string("type") == "tun" }
                ?.let { index to it }
        }
        if (tunEntries.size != 1) return invalid("Нужен ровно один TUN inbound.")

        val (tunIndex, tun) = tunEntries.single()
        if (tun.boolean("auto_route") != true) {
            return invalid("Для Android VPN требуется tun.auto_route=true.")
        }
        if (!hasDualStack(tun)) {
            return invalid("TUN должен иметь адреса IPv4 и IPv6.")
        }
        if (options.dnsMode in MANAGED_DNS_MODES && !hasManagedDnsIpv4(tun)) {
            return invalid("Для managed DNS нужен IPv4-адрес TUN с префиксом /30 или шире.")
        }
        if (!hasFullRoutes(tun)) {
            return invalid("TUN должен направлять полные IPv4 и IPv6 маршруты.")
        }
        if (hasRouteExclusions(tun)) {
            return invalid("Исключения TUN-маршрутов пока не поддерживаются.")
        }

        val includePresent = (tun["include_package"] as? JsonArray)?.isNotEmpty() == true
        val excludePresent = (tun["exclude_package"] as? JsonArray)?.isNotEmpty() == true
        if (includePresent && excludePresent) {
            return invalid("Нельзя одновременно задавать include_package и exclude_package.")
        }

        val route = root["route"] as? JsonObject
            ?: return invalid("В конфигурации отсутствует route.")
        if (route.boolean("auto_detect_interface") != true) {
            return invalid("Для защиты от VPN-цикла требуется route.auto_detect_interface=true.")
        }

        val runtimeTun = JsonObject(tun.filterKeys { it !in PACKAGE_FIELDS })
        val runtimeInbounds = JsonArray(inbounds.mapIndexed { index, value ->
            if (index == tunIndex) runtimeTun else value
        } + options.lanShare?.let(::lanShareInbounds).orEmpty())
        val storedOutbounds = root["outbounds"] as? JsonArray
        val managed = storedOutbounds?.any { element ->
            val outbound = element as? JsonObject
            outbound?.string("type") == "selector" &&
                outbound.string("tag") == ConfigAnalyzer.MANAGED_SELECTOR_TAG
        } == true
        val selectedProxyTag = BootstrapConfig.selectedProxyTag(config)
        if (options.dnsMode in PROXY_DNS_MODES && selectedProxyTag == null) {
            return invalid("Для управляемого DNS нужен выбранный proxy/selector outbound.")
        }
        if (options.updaterPackageName != null && selectedProxyTag == null) {
            return invalid("Для временного VPN-маршрута updater нужен выбранный proxy/selector outbound.")
        }
        if (options.updaterPackageName != null && !ANDROID_PACKAGE.matches(options.updaterPackageName)) {
            return invalid("Некорректный Android package временного updater-маршрута.")
        }
        if (options.healthCheckPackageName != null &&
            !ANDROID_PACKAGE.matches(options.healthCheckPackageName)
        ) {
            return invalid("Некорректный Android package health-check.")
        }
        val blockedPackages = options.blockedPackages.toSortedSet()
        if (blockedPackages.any { !ANDROID_PACKAGE.matches(it) }) {
            return invalid("Список заблокированных приложений содержит некорректный Android package.")
        }
        if (options.dnsMode in MANAGED_DNS_MODES && hasFakeIp(root)) {
            return invalid("FakeIP найден в JSON. Для него выберите режим «Из JSON».")
        }
        var runtimeOutbounds = storedOutbounds
            ?.let { QuietOutbounds.apply(it).outbounds }
            ?.let(::enableManagedInterrupt)
            ?.let(::applyDefaultUtls)
            ?.let(ServerGate::mark)
        var runtimeEndpoints = root["endpoints"] as? JsonArray
        options.bootstrapHost?.let { overlay ->
            val outboundMatch = runtimeOutbounds?.hasTaggedEntry(overlay.outboundTag) == true
            val endpointMatch = runtimeEndpoints?.hasTaggedEntry(overlay.outboundTag) == true
            if (outboundMatch == endpointMatch) {
                return invalid("Bootstrap target должен однозначно ссылаться на один outbound или endpoint.")
            }
            if (outboundMatch) {
                runtimeOutbounds = applyBootstrapResolver(checkNotNull(runtimeOutbounds), overlay)
            } else {
                runtimeEndpoints = applyBootstrapResolver(checkNotNull(runtimeEndpoints), overlay)
            }
        }
        if (runtimeOutbounds?.any { (it as? JsonObject)?.string("type") == NAIVE_TYPE } == true) {
            val path = options.naiveExecutablePath
                ?: return invalid(NAIVE_MISSING_MESSAGE)
            runtimeOutbounds = try {
                applyNaiveExecutable(checkNotNull(runtimeOutbounds), path)
            } catch (error: NaiveKeyException) {
                return invalid(error.message ?: NAIVE_MISSING_MESSAGE)
            }
        }
        phase("проверки и подготовка серверов")
        val slotRoutes = if (managed && selectedProxyTag != null && options.slotRoutes.isNotEmpty()) {
            val tags = runtimeOutbounds?.mapNotNull { (it as? JsonObject)?.string("tag") }?.toSet().orEmpty() +
                options.extraOutbounds.mapNotNull { it.string("tag") }
            SlotRoutes.usable(options.slotRoutes, tags - ConfigAnalyzer.MANAGED_SELECTOR_TAG)
        } else {
            emptyList()
        }
        if (slotRoutes.isNotEmpty()) {
            // A runtime copy fed back in already holds the slot selectors of the previous build: replace, never double.
            val withoutOld = runtimeOutbounds?.toList().orEmpty().filterNot {
                (it as? JsonObject)?.string("tag")?.startsWith(SlotSelectors.PREFIX) == true
            }
            val present = withoutOld.mapNotNull { (it as? JsonObject)?.string("tag") }.toSet()
            val used = slotRoutes.flatMap { it.members }.toSet()
            val extras = options.extraOutbounds.filter { it.string("tag").let { tag -> tag in used && tag !in present } }
            // A naive server of another profile joins the pool as an extra outbound: it needs the stock client's path as
            // well (the first pass above only saw the active profile), and a build without libnaive refuses it the same way.
            val naiveExtras = extras.any { it.string("type") == NAIVE_TYPE }
            val naivePath = options.naiveExecutablePath
            if (naiveExtras && naivePath == null) return invalid(NAIVE_MISSING_MESSAGE)
            val readyExtras = if (naiveExtras && naivePath != null) {
                try {
                    applyNaiveExecutable(JsonArray(extras), naivePath).map { it as JsonObject }
                } catch (error: NaiveKeyException) {
                    return invalid(error.message ?: NAIVE_MISSING_MESSAGE)
                }
            } else {
                extras
            }
            runtimeOutbounds = JsonArray(withoutOld + readyExtras + slotRoutes.map(SlotRoutes::selector))
        }
        phase("слоты")
        runtimeOutbounds = runtimeOutbounds?.let { list -> WsEarlyData.apply(list) { tag -> LineScopes.lineOf(tag) != null } }
        val maskingKey = { tag: String -> options.maskingServerKeys[tag] }
        val maskedOutbounds = runtimeOutbounds?.let { MaskingApplier.apply(it, options.masking, maskingKey) }
        val maskedEndpoints = runtimeEndpoints?.let { MaskingApplier.apply(it, options.masking, maskingKey) }
        maskedOutbounds?.let { runtimeOutbounds = it.entries }
        phase("маскировка")
        if (options.serverIpv6First) {
            val defaultResolver = ANDROID_DNS_TAG.takeIf { options.dnsMode in MANAGED_DNS_MODES }
            runtimeOutbounds = runtimeOutbounds?.let { ServerIpv6First.apply(it, defaultResolver) }
        }
        maskedEndpoints?.let { runtimeEndpoints = it.entries }
        if (options.serverIpv6First) {
            val defaultResolver = ANDROID_DNS_TAG.takeIf { options.dnsMode in MANAGED_DNS_MODES }
            runtimeEndpoints = runtimeEndpoints?.let { ServerIpv6First.applyEndpoints(it, defaultResolver) }
        }
        phase("IPv6 к серверу")
        var hopChained = 0
        options.entryHop?.let { hop ->
            // After masking and IPv6-first: those passes see the servers as they are, and the hop is only a detour on top.
            val resolver = ANDROID_DNS_TAG.takeIf { options.dnsMode in MANAGED_DNS_MODES }
            val chained = WarpEntryHop.apply(runtimeOutbounds, runtimeEndpoints, hop.profilePath, resolver, hop.extraEdges)
            runtimeOutbounds = chained.outbounds
            runtimeEndpoints = chained.endpoints
            hopChained = chained.chained
            phase("вход через WARP")
        }
        val maskingReport = MaskingReport(
            changed = (maskedOutbounds?.changed ?: 0) + (maskedEndpoints?.changed ?: 0),
            notes = maskedOutbounds?.notes.orEmpty() + maskedEndpoints?.notes.orEmpty(),
        )
        val storedLog = root["log"] as? JsonObject
        val runtimeLog = buildJsonObject {
            storedLog?.forEach { (key, value) ->
                if (key != "output" && key != "level") put(key, value)
            }
            put("level", runtimeLogLevel(storedLog?.string("level")))
        }

        val runtimeRoot = root.toMutableMap().apply {
                this["inbounds"] = runtimeInbounds
                this["log"] = runtimeLog
                runtimeOutbounds?.let { this["outbounds"] = it }
                runtimeEndpoints?.let { this["endpoints"] = it }
                if (managed) {
                    sanitizeManagedExperimental(root["experimental"])?.let {
                        this["experimental"] = it
                    } ?: remove("experimental")
                }
                if (enableTrafficStats) {
                    this["experimental"] = runtimeExperimental(this["experimental"])
                }
            }
        val standingUpdater = options.standingUpdaterPackageName
            ?.takeIf { selectedProxyTag != null && ANDROID_PACKAGE.matches(it) }
        val updaterRoot = (options.updaterPackageName ?: standingUpdater)?.let { packageName ->
            applyUpdaterRoute(
                root = JsonObject(runtimeRoot),
                packageName = packageName,
                proxyTag = checkNotNull(selectedProxyTag),
            )
        } ?: JsonObject(runtimeRoot)
        val dnsOverlay = applyDnsOverlay(
            root = updaterRoot,
            mode = options.dnsMode,
            proxyIpv4Only = options.proxyIpv4Only,
            dnsOverride = options.dnsOverride,
            selectedProxyTag = selectedProxyTag,
            bootstrapHost = options.bootstrapHost,
            healthCheckPackageName = options.healthCheckPackageName,
            blockedPackages = blockedPackages,
            androidDnsProxiedViaNode = options.androidDnsProxiedViaNode,
            privateDnsRoute = options.privateDnsRoute,
            blockQuic = options.blockQuic,
            ipv6Reject = options.ipv6Reject,
            ipv4ModeReady = options.ipv4ModeReady && !options.ipv6Reject && !options.proxyIpv4Only,
            ownFetchHosts = options.ownFetchHosts,
            slotRoutes = slotRoutes,
            appRoutes = options.appRoutes,
        )
        if (dnsOverlay is RuntimeConfigResult.Invalid) return dnsOverlay
        val ready = (dnsOverlay as RuntimeConfigResult.Ready).let { if (options.lanShare?.openPort == null) it else guardOpenShare(it) }
            .let { ready -> options.tailnet?.let { withTailnet(ready, it, selectedProxyTag) } ?: ready }
            .let(::withoutTorrents)
        phase("DNS и маршруты")
        if (options.entryHop != null) {
            // WARP is an entry only: it may be nothing but a server's detour. Never start a config that made it an exit.
            val misuse = ready.config.root?.let(WarpEntryHop::violations).orEmpty()
            if (misuse.isNotEmpty()) {
                return invalid("WARP может быть только входом к серверу, найдено другое использование: ${misuse.first()}.")
            }
        }
        if (options.entryHop != null) phase("проверка входа")
        val finished = if (maskingReport == MaskingReport.NONE) ready else ready.copy(masking = maskingReport).withConfig(ready.config)
        finished.phases = phaseLog.toString()
        finished.hopChained = hopChained
        return finished
    }

    /**
     * sing-box defaults to trace when log.level is absent. A VPN data plane must
     * never inherit that expensive default, including raw and endpoint-only
     * profiles. Preserve levels that are stricter than warn and clamp every
     * verbose level in the runtime copy without rewriting the stored JSON.
     */
    private fun runtimeLogLevel(storedLevel: String?): String = when (storedLevel?.lowercase()) {
        "panic", "fatal", "error" -> storedLevel.lowercase()
        else -> RUNTIME_LOG_LEVEL
    }

    /** Applies the conservative Amnezia MTU to Android's runtime copy only. */
    private fun applyAndroidWireGuardCompatibility(root: JsonObject): JsonObject {
        val endpoints = root["endpoints"] as? JsonArray ?: return root
        var changed = false
        val runtimeEndpoints = JsonArray(endpoints.map { element ->
            val endpoint = element as? JsonObject
            if (endpoint?.string("type") != "wireguard") return@map element
            val runtimeEndpoint = endpoint.toMutableMap()
            if ("mtu" !in endpoint) {
                runtimeEndpoint["mtu"] = JsonPrimitive(ANDROID_WIREGUARD_MTU)
                changed = true
            }
            JsonObject(runtimeEndpoint)
        })
        if (!changed) return root
        return JsonObject(root.toMutableMap().apply {
            this["endpoints"] = runtimeEndpoints
        })
    }

    /** Adds a process-scoped rule for the app's own Forgejo requests to the in-memory runtime copy. */
    private fun applyUpdaterRoute(
        root: JsonObject,
        packageName: String,
        proxyTag: String,
    ): JsonObject {
        val route = checkNotNull(root["route"] as? JsonObject).toMutableMap()
        val existingRules = (route["rules"] as? JsonArray).orEmpty()
        route["rules"] = JsonArray(listOf(updaterRouteRule(packageName, proxyTag)) + existingRules)
        return JsonObject(root.toMutableMap().apply { this["route"] = JsonObject(route) })
    }

    private fun updaterRouteRule(packageName: String, proxyTag: String): JsonObject = buildJsonObject {
        put("package_name", JsonArray(listOf(JsonPrimitive(packageName))))
        put("domain", JsonArray(UPDATER_DOMAINS.map(::JsonPrimitive)))
        put(
            "domain_suffix",
            JsonArray(UPDATER_DOMAIN_SUFFIXES.map(::JsonPrimitive)),
        )
        put("action", "route")
        put("outbound", proxyTag)
    }

    private fun applyDnsOverlay(
        root: JsonObject,
        mode: DnsMode,
        proxyIpv4Only: Boolean,
        dnsOverride: DnsOverride,
        selectedProxyTag: String?,
        bootstrapHost: BootstrapHostOverlay?,
        healthCheckPackageName: String?,
        blockedPackages: Set<String>,
        androidDnsProxiedViaNode: Boolean,
        privateDnsRoute: PrivateDnsRoute?,
        blockQuic: Boolean,
        ipv6Reject: Boolean = false,
        ipv4ModeReady: Boolean = false,
        ownFetchHosts: List<String> = emptyList(),
        slotRoutes: List<SlotRouteSpec> = emptyList(),
        appRoutes: List<AppRouteSpec> = emptyList(),
    ): RuntimeConfigResult {
        // «DNS Android» с выбранным proxy отправляет проксируемые имена к DNS узла;
        // без proxy (или с отключённым флагом) все имена остаются на системном DNS.
        val androidViaNode = mode == DnsMode.Android &&
            androidDnsProxiedViaNode &&
            selectedProxyTag != null
        // «DNS узла» (явный и этап «Автоматически»): доменная часть маршрута повторяется в DNS,
        // как описано в DNS_ARCHITECTURE.md. Имена direct (российские домены), LAN и имена
        // VPN-серверов разрешает системный DNS и не зависит от узла; проксируемые идут к DNS узла.
        // Без выбранного proxy делить нечего (такой запуск отклоняется раньше).
        val secureWithLocalDirect = mode == DnsMode.Secure && selectedProxyTag != null
        val next = root.toMutableMap()
        var dns = (root["dns"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        val profileServers = (dns["servers"] as? JsonArray)?.toList().orEmpty()
        var servers = if (mode in MANAGED_DNS_MODES) {
            profileServers.filterNot {
                val tag = (it as? JsonObject)?.string("tag")
                tag in GENERATED_DNS_SERVER_TAGS || SlotDns.isSlotDnsServer(tag)
            }
        } else {
            profileServers
        }
        val fromJsonNeedsAndroidFallback = mode == DnsMode.FromJson && profileServers.isEmpty()

        if (mode in MANAGED_DNS_MODES) {
            val normalizedOverride = if (dnsOverride.enabled) {
                DnsOverride.normalizedOrNull(
                    dnsOverride.hostname,
                    dnsOverride.ipv4Address,
                ) ?: return invalid("DNS-переопределение содержит неверный домен или IPv4-адрес.")
            } else {
                null
            }
            servers = servers + androidDnsServer()
            if (mode != DnsMode.Android || androidViaNode) {
                val proxy = checkNotNull(selectedProxyTag)
                servers = servers + secureDnsServers(proxy)
                // Раздельные серверы: имена слота разрешает DNS того узла, через который слот выходит.
                slotRoutes.forEach { servers = servers + slotDnsServers(it) }
            }
            normalizedOverride?.let { servers = servers + dnsOverrideServer(it) }
            // The apps' family is ONE general word, like on Windows: with `ipv4_only` the core also refuses every public IPv6
            // ([ipv6RejectRule]), so an AAAA answer would only cost an app a refused attempt, the sites the rules send direct
            // included. Server names keep both families ([DnsRuleStrategy.keepServerFamilies]).
            dns["strategy"] = JsonPrimitive(if (proxyIpv4Only) IPV4_ONLY_STRATEGY else "prefer_ipv4")
            dns["cache_capacity"] = JsonPrimitive(4096)
            // A name asked within the last day is answered at once with the address it had, and asked again behind. Replayed on one phone's journals
            // (8746 questions over the network): 70 % of them and 81 % of the waiting were for such names, half of the answers live under a minute, and
            // the new address was the old one or of the same network in 95 % of the cases. In the memory of the running core only. Windows: `StaleDns`.
            if (STALE_DNS && (dns["disable_cache"] as? JsonPrimitive)?.booleanOrNull != true && (dns["disable_expire"] as? JsonPrimitive)?.booleanOrNull != true) {
                dns["optimistic"] = buildJsonObject {
                    put("enabled", true)
                    put("timeout", STALE_DNS_TIMEOUT)
                }
            }
            dns["reverse_mapping"] = JsonPrimitive(true)

            val storedRules = (dns["rules"] as? JsonArray)?.toList().orEmpty()
            val existingRules = storedRules.filterIndexed { index, rule ->
                val following = storedRules.getOrNull(index + 1)
                !isGeneratedDnsRule(rule) &&
                    !(following != null && isGeneratedDnsRule(following) && DnsRuleStrategy.isTwinOf(rule, following))
            }
            val rejectRules = existingRules.filter(::isRejectRule)
            val otherRules = existingRules.filterNot(::isRejectRule)
            val generated = when (mode) {
                DnsMode.Android -> if (androidViaNode) {
                    androidTunnelDnsRules(
                        root,
                        checkNotNull(selectedProxyTag),
                        proxyIpv4Only,
                        bootstrapHost,
                    )
                } else {
                    androidDnsRules(root, selectedProxyTag, proxyIpv4Only)
                }
                DnsMode.Secure -> if (secureWithLocalDirect) {
                    androidTunnelDnsRules(
                        root,
                        checkNotNull(selectedProxyTag),
                        proxyIpv4Only,
                        bootstrapHost,
                    )
                } else {
                    listOf(catchAllDnsRule(SECURE_DNS_TAG, ipv4Only = proxyIpv4Only))
                }
                DnsMode.Automatic -> automaticDnsRules(
                    root,
                    checkNotNull(selectedProxyTag),
                    proxyIpv4Only,
                )
                DnsMode.FromJson -> emptyList()
            }
            val overrideRules = listOfNotNull(normalizedOverride?.let(::dnsOverrideRule))
            val slotDnsRules = if (mode != DnsMode.Android || androidViaNode) {
                SlotRoutes.dnsRules(slotRoutes, proxyIpv4Only)
            } else {
                emptyList()
            }
            // The generated tail is a catch-all (no matcher): everything after it is unreachable, so the user's own
            // rules go in front of it, after the specific generated ones.
            val generatedCatchAll = generated.takeLastWhile(::isCatchAllDnsRule)
            val generatedSpecific = generated.dropLast(generatedCatchAll.size)
            dns["rules"] = JsonArray(
                packageRejectRules(blockedPackages) +
                    rejectRules +
                    overrideRules +
                    slotDnsRules +
                    generatedSpecific +
                    otherRules +
                    generatedCatchAll,
            )
            dns["final"] = JsonPrimitive(
                when (mode) {
                    DnsMode.Android -> if (androidViaNode) {
                        automaticFinal(root, checkNotNull(selectedProxyTag))
                    } else {
                        ANDROID_DNS_TAG
                    }
                    DnsMode.Secure -> if (secureWithLocalDirect) {
                        automaticFinal(root, checkNotNull(selectedProxyTag))
                    } else {
                        SECURE_DNS_TAG
                    }
                    DnsMode.Automatic -> automaticFinal(root, checkNotNull(selectedProxyTag))
                    DnsMode.FromJson -> error("unreachable")
                },
            )
        } else if (fromJsonNeedsAndroidFallback) {
            // "From JSON" keeps a real profile DNS untouched. A generated/imported profile
            // with no DNS section has nothing to use, so fall back only then to Android DNS.
            servers = servers + androidDnsServer()
            dns["final"] = JsonPrimitive(ANDROID_DNS_TAG)
            // This DNS is ours, so the person's «IPv4 only for apps» speaks here too.
            if (proxyIpv4Only && "strategy" !in dns) dns["strategy"] = JsonPrimitive(IPV4_ONLY_STRATEGY)
        }
        if (mode !in MANAGED_DNS_MODES && blockedPackages.isNotEmpty()) {
            val existingRules = (dns["rules"] as? JsonArray)?.toList().orEmpty()
            dns["rules"] = JsonArray(packageRejectRules(blockedPackages) + existingRules)
        }

        bootstrapHost?.let { overlay ->
            servers = servers + buildJsonObject {
                put("type", "hosts")
                put("tag", BOOTSTRAP_DNS_TAG)
                put(
                    "predefined",
                    buildJsonObject {
                        put(
                            overlay.hostname,
                            JsonArray(overlay.addresses.distinct().map(::JsonPrimitive)),
                        )
                    },
                )
            }
        }
        if (
            mode in MANAGED_DNS_MODES ||
            fromJsonNeedsAndroidFallback ||
            bootstrapHost != null ||
            blockedPackages.isNotEmpty()
        ) {
            dns["servers"] = JsonArray(servers)
            next["dns"] = JsonObject(dns)
        }

        if (
            mode in MANAGED_DNS_MODES ||
            fromJsonNeedsAndroidFallback ||
            selectedProxyTag != null ||
            blockedPackages.isNotEmpty() ||
            privateDnsRoute != null ||
            blockQuic ||
            ipv6Reject ||
            ipv4ModeReady
        ) {
            val route = (root["route"] as? JsonObject)?.toMutableMap()
                ?: return invalid("В конфигурации отсутствует route.")
            val existingRules = (route["rules"] as? JsonArray)?.toList().orEmpty()
            val dnsSinkCidrs = tunSinkCidrs(root)
            val existing = (
                if (mode in MANAGED_DNS_MODES) {
                    existingRules.filterNot(::isGeneratedRouteRule)
                } else {
                    existingRules
                }
                ).filterNot {
                    isDnsSinkRejectRule(it, dnsSinkCidrs) ||
                        (it as? JsonObject)?.let(::isPrivateDnsRouteRule) == true
                }
            val generatedRouteRules = buildList {
                addAll(packageRejectRules(blockedPackages))
                if (mode in MANAGED_DNS_MODES || fromJsonNeedsAndroidFallback) {
                    add(hijackDnsRule())
                    dnsSinkRejectRule(dnsSinkCidrs)?.let(::add)
                }
                privateDnsRoute?.let { addAll(privateDnsRouteRules(it)) }
                selectedProxyTag?.let { proxyTag ->
                    healthCheckPackageName?.let { add(healthProbeSniffRule(it)) }
                    add(healthProbeRule(proxyTag, healthCheckPackageName))
                    healthCheckPackageName?.let { own -> ownFetchRule(proxyTag, own, ownFetchHosts)?.let(::add) }
                }
                // Отказ для QUIC обязан стоять выше правила по именам: то правило не ограничено сетью и иначе
                // увело бы UDP 443 к YouTube в туннель (поле 0.5.46: UDP-потоки к googlevideo жили 30-45 с, плеер ждал).
                if (blockQuic) add(quicRejectRule())
                if (ipv6Reject) add(ipv6RejectRule())
                if (ipv4ModeReady) add(AppsIpv4Mode.rejectRule(ipv6RejectRule()))
                // Слоты (приложения, затем имена, затем адреса) стоят выше общего правила имён и выше пользовательских:
                // выбранное приложение уходит на сервер своего слота. Само общее правило остаётся запасным.
                // Services on the main server or past the tunnel (the «Сервисы» tab): after the slots, before the forced names.
                // The person's own apps come last in both: a site with a ready service goes the way of that service in any browser.
                val (ownSlots, readySlots) = slotRoutes.partition { OwnApps.isOwn(it.slotId) }
                val (ownRoutes, readyRoutes) = appRoutes.partition { OwnApps.isOwn(it.serviceId) }
                addAll(SlotRoutes.rules(readySlots))
                addAll(AppRouteSpec.rules(readyRoutes, selectedProxyTag))
                addAll(SlotRoutes.rules(ownSlots))
                addAll(AppRouteSpec.rules(ownRoutes, selectedProxyTag))
                selectedProxyTag?.let { proxyTag ->
                    // Имена, которые блокируются и с российским адресом, идут через VPN раньше RU-direct.
                    add(ForcedProxyDomains.rule(proxyTag))
                    // ChatGPT, Claude and Gemini refuse a Russian address themselves (2026-12-22).
                    RegionLockedDomains.namesFor(root, existing, proxyTag).takeIf { it.isNotEmpty() }?.let { add(RegionLockedDomains.rule(it, proxyTag)) }
                }
            }
            route["rules"] = JsonArray(generatedRouteRules + existing)
            // sing-box >= 1.14 removed implicit domain resolution in dial fields:
            // a config that dials any domain must name route.default_domain_resolver.
            // Managed/fallback modes own the Android DNS; otherwise keep the
            // profile's valid resolver or point at one of its own DNS servers.
            val resolverTag = if (mode in MANAGED_DNS_MODES || fromJsonNeedsAndroidFallback) {
                ANDROID_DNS_TAG
            } else {
                resolveDefaultDomainResolverTag(servers, dns, route)
            }
            resolverTag?.let { route["default_domain_resolver"] = JsonPrimitive(it) }
            next["route"] = JsonObject(route)
            if (privateDnsRoute != null) {
                val outbounds = (root["outbounds"] as? JsonArray)?.toList().orEmpty()
                    .filterNot { (it as? JsonObject)?.string("tag") == PRIVATE_DNS_DIRECT_TAG }
                next["outbounds"] = JsonArray(
                    outbounds + buildJsonObject {
                        put("type", "direct")
                        put("tag", PRIVATE_DNS_DIRECT_TAG)
                    },
                )
            }
        }
        val nextObject = JsonObject(next).let {
            // «From JSON» keeps the DNS of a profile that has one word for word.
            val ours = mode in MANAGED_DNS_MODES || fromJsonNeedsAndroidFallback
            val ruled = if (ours) DnsRuleStrategy.apply(DnsRuleStrategy.keepServerFamilies(it)) else it
            if (ipv4ModeReady) AppsIpv4Mode.prepare(ruled, ours) else ruled
        }
        val json = JsonConfig.format(nextObject)
        return RuntimeConfigResult.Ready(json).withConfig(ParsedConfig.of(nextObject, json))
    }

    /** The port without a password answers the home network only. The rule stands first: nothing may route such a connection before it. */
    private fun guardOpenShare(ready: RuntimeConfigResult.Ready): RuntimeConfigResult.Ready {
        val root = ready.config.root ?: return ready
        val route = root["route"] as? JsonObject ?: return ready
        val rules = listOf(openShareGuardRule()) + (route["rules"] as? JsonArray).orEmpty()
        val guarded = JsonObject(root + ("route" to JsonObject(route + ("rules" to JsonArray(rules)))))
        val json = JsonConfig.format(guarded)
        return ready.copy(json = json).withConfig(ParsedConfig.of(guarded, json))
    }

    /** Last of all: the refusal of what comes from the tailnet has to stand before every other rule. */
    private fun withTailnet(ready: RuntimeConfigResult.Ready, tailnet: TailnetOptions, proxyTag: String?): RuntimeConfigResult.Ready {
        val root = TailscaleOverlay.apply(ready.config.root ?: return ready, tailnet, proxyTag)
        val json = JsonConfig.format(root)
        return ready.copy(json = json).withConfig(ParsedConfig.of(root, json))
    }

    /** The very last step: it reads which rules send traffic to a server, whoever made them. */
    private fun withoutTorrents(ready: RuntimeConfigResult.Ready): RuntimeConfigResult.Ready {
        val root = TorrentRefusal.apply(ready.config.root ?: return ready)
        val json = JsonConfig.format(root)
        return ready.copy(json = json).withConfig(ParsedConfig.of(root, json))
    }

    private fun packageRejectRules(packages: Set<String>): List<JsonObject> =
        if (packages.isEmpty()) {
            emptyList()
        } else {
            listOf(
                buildJsonObject {
                    put("package_name", JsonArray(packages.map(::JsonPrimitive)))
                    put("action", "reject")
                },
            )
        }

    private fun resolveDefaultDomainResolverTag(
        servers: List<JsonElement>,
        dns: Map<String, JsonElement>,
        route: Map<String, JsonElement>,
    ): String? {
        val dnsTags = servers.mapNotNull { server ->
            ((server as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        }
        if (dnsTags.isEmpty()) return null
        val current = resolverServerTag(route["default_domain_resolver"])
        if (current != null && current in dnsTags) return null
        val finalTag = resolverServerTag(dns["final"])
        return finalTag?.takeIf { it in dnsTags } ?: dnsTags.first()
    }

    private fun resolverServerTag(value: JsonElement?): String? = when (value) {
        is JsonPrimitive -> value.contentOrNull?.trim()?.takeIf(String::isNotBlank)
        is JsonObject -> (value["server"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
        else -> null
    }

    private fun androidDnsServer(): JsonObject = buildJsonObject {
        put("type", "local")
        put("tag", ANDROID_DNS_TAG)
    }

    private fun dnsOverrideServer(override: DnsOverride): JsonObject = buildJsonObject {
        put("type", "hosts")
        put("tag", DNS_OVERRIDE_TAG)
        put(
            "predefined",
            buildJsonObject {
                put(
                    override.hostname,
                    JsonArray(listOf(JsonPrimitive(override.ipv4Address))),
                )
            },
        )
    }

    private fun dnsOverrideRule(override: DnsOverride): JsonObject = buildJsonObject {
        put("domain", JsonArray(listOf(JsonPrimitive(override.hostname))))
        put("action", "route")
        put("server", DNS_OVERRIDE_TAG)
    }

    /**
     * Имена туннельного трафика обязан разрешать resolver узла, а не публичный
     * резолвер. Узел перенаправляет любой plaintext DNS туннеля на собственный
     * resolver и подменяет там адреса управляемых имён; зашифрованный запрос
     * (DoH/DoT) этого перехвата не видит и возвращает настоящий origin, после
     * чего соединение идёт с адреса узла и получает региональный отказ.
     *
     * Поэтому здесь именно `udp`/`tcp` на 53 через выбранный proxy outbound.
     * TCP — не «безопаснее», а страховка от потери UDP-датаграммы в туннеле.
     *
     * Пара идёт `parallel`, а не `sequential`: у `sequential` UDP получает ровно
     * половину общего бюджета (5 с из 10), и потерянный запрос стоит эти 5 с, прежде
     * чем начнётся TCP. Для YouTube это заметно: каждое видео открывает новые
     * имена `rrN---sn-….googlevideo.com`, и каждое ждало бы таймаут (диагностика
     * 0.5.33: `zapret-node-dns-udp: context deadline exceeded` через 5,0 с, затем
     * TCP отвечал за 0,8 с). Оба транспорта ведут к одному resolver'у узла, поэтому
     * гонка не смешивает политики: побеждает первый корректный ответ, проигравший
     * отменяется.
     */
    private fun secureDnsServers(proxyTag: String): List<JsonObject> = listOf(
        nodeDnsServer(NODE_DNS_UDP_TAG, "udp", proxyTag),
        nodeDnsServer(NODE_DNS_TCP_TAG, "tcp", proxyTag),
        buildJsonObject {
            put("type", "fallback")
            put("tag", SECURE_DNS_TAG)
            put(
                "servers",
                JsonArray(listOf(NODE_DNS_UDP_TAG, NODE_DNS_TCP_TAG).map(::JsonPrimitive)),
            )
            put("strategy", "parallel")
        },
    )

    /** The node DNS of one slot: the same race as [secureDnsServers], through the slot's own selector. */
    private fun slotDnsServers(spec: SlotRouteSpec): List<JsonObject> = listOf(
        nodeDnsServer(SlotDns.udpTag(spec.slotId), "udp", spec.selectorTag),
        nodeDnsServer(SlotDns.tcpTag(spec.slotId), "tcp", spec.selectorTag),
        buildJsonObject {
            put("type", "fallback")
            put("tag", SlotDns.tag(spec.slotId))
            put("servers", JsonArray(listOf(SlotDns.udpTag(spec.slotId), SlotDns.tcpTag(spec.slotId)).map(::JsonPrimitive)))
            put("strategy", "parallel")
        },
    )

    private fun nodeDnsServer(tag: String, transport: String, proxyTag: String) =
        buildJsonObject {
            put("type", transport)
            put("tag", tag)
            put("server", NODE_DNS_SENTINEL)
            put("server_port", 53)
            put("detour", proxyTag)
        }

    /**
     * Режим «DNS Android» при проксируемых именах через узел: тот же набор правил,
     * что в «Автоматически», но с явным правилом имён VPN-серверов и health-хостов.
     *
     * Имена серверов (outbound-ы, пиры WireGuard, bootstrap-хост) обязаны
     * разрешаться системным resolver Android: DNS узла живёт внутри туннеля, который
     * без адреса сервера не поднять. Обычно их и так разрешает
     * `route.default_domain_resolver`, но явное правило не даёт им уйти через detour
     * при любом пути разрешения.
     */
    private fun androidTunnelDnsRules(
        root: JsonObject,
        selectedProxyTag: String,
        proxyIpv4Only: Boolean,
        bootstrapHost: BootstrapHostOverlay?,
    ): List<JsonElement> {
        val serverNames = (
            BootstrapConfig.serverHostnames(root) +
                listOfNotNull(bootstrapHost?.hostname?.trim()?.trimEnd('.')?.lowercase()?.takeIf(String::isNotEmpty))
            ).toSortedSet()
        val result = mutableListOf<JsonElement>()
        if (serverNames.isNotEmpty()) {
            result += buildJsonObject {
                put("domain", JsonArray(serverNames.map(::JsonPrimitive)))
                put("action", "route")
                put("server", ANDROID_DNS_TAG)
            }
        }
        result += automaticDnsRules(root, selectedProxyTag, proxyIpv4Only, healthHostsViaNode = true)
        return result
    }

    private fun automaticDnsRules(
        root: JsonObject,
        selectedProxyTag: String,
        proxyIpv4Only: Boolean,
        healthHostsViaNode: Boolean = false,
    ): List<JsonElement> {
        val result = mutableListOf<JsonElement>()
        result += buildJsonObject {
            put("domain_regex", JsonArray(listOf(JsonPrimitive("^[^.]+$"))))
            put("action", "route")
            put("server", ANDROID_DNS_TAG)
        }
        result += buildJsonObject {
            put("domain", JsonArray(listOf(JsonPrimitive("home.arpa"))))
            put(
                "domain_suffix",
                JsonArray(listOf(".local", ".lan", ".home.arpa").map(::JsonPrimitive)),
            )
            put("action", "route")
            put("server", ANDROID_DNS_TAG)
        }
        // Names that always go through the VPN are resolved by the node as well: with `final = direct` (only selected
        // sites, "Russia through VPN") the catch-all would send them to the system resolver, which picks a cache
        // address for the phone's network while the video leaves through the node (review 2026-11-14).
        result += ForcedProxyDomains.dnsRule(SECURE_DNS_TAG, proxyIpv4Only)
        val profileRules = ((root["route"] as? JsonObject)?.get("rules") as? JsonArray).orEmpty().filterNot(::isGeneratedRouteRule)
        RegionLockedDomains.namesFor(root, profileRules, selectedProxyTag).takeIf { it.isNotEmpty() }
            ?.let { result += RegionLockedDomains.dnsRule(it, SECURE_DNS_TAG, proxyIpv4Only) }
        if (healthHostsViaNode) {
            // Health-хосты route-правилом идут через выбранный proxy, поэтому и имя
            // обязано разрешаться по пути пользователя (DNS узла), даже когда
            // route.final = direct и catch-all правило ведёт на системный DNS.
            result += buildJsonObject {
                put("domain", JsonArray(ManagedHealthProbe.hosts.map(::JsonPrimitive)))
                put("action", "route")
                put("server", SECURE_DNS_TAG)
                if (proxyIpv4Only) put("strategy", IPV4_ONLY_STRATEGY)
            }
        }
        val routeRules = ((root["route"] as? JsonObject)?.get("rules") as? JsonArray).orEmpty()
        routeRules.mapNotNullTo(result) { element ->
            val rule = element as? JsonObject ?: return@mapNotNullTo null
            // Сгенерированное прошлой сборкой health-правило (runtime-копия на входе) — не
            // пользовательская политика: его DNS-часть строится отдельно, дублей быть не должно.
            if (isGeneratedRouteRule(rule)) return@mapNotNullTo null
            if (rule.string("action") != "route") return@mapNotNullTo null
            val outbound = rule.string("outbound") ?: return@mapNotNullTo null
            val match = domainMatchForDns(root, rule)
            if (match.isEmpty()) return@mapNotNullTo null
            val server = if (outbound == "direct") ANDROID_DNS_TAG else {
                if (outbound == selectedProxyTag) SECURE_DNS_TAG else return@mapNotNullTo null
            }
            JsonObject(
                match + buildMap {
                    put("action", JsonPrimitive("route"))
                    put("server", JsonPrimitive(server))
                    if (proxyIpv4Only && server == SECURE_DNS_TAG) {
                        put("strategy", JsonPrimitive(IPV4_ONLY_STRATEGY))
                    }
                },
            )
        }
        if (proxyIpv4Only && automaticFinal(root, selectedProxyTag) == SECURE_DNS_TAG) {
            result += catchAllDnsRule(SECURE_DNS_TAG, ipv4Only = true)
        }
        return result
    }

    private fun androidDnsRules(
        root: JsonObject,
        selectedProxyTag: String?,
        proxyIpv4Only: Boolean,
    ): List<JsonElement> {
        if (!proxyIpv4Only || selectedProxyTag == null) {
            return listOf(catchAllDnsRule(ANDROID_DNS_TAG))
        }
        val result = mutableListOf<JsonElement>()
        result += buildJsonObject {
            put(
                "domain",
                JsonArray(ManagedHealthProbe.hosts.map(::JsonPrimitive)),
            )
            put("action", "route")
            put("server", ANDROID_DNS_TAG)
            put("strategy", IPV4_ONLY_STRATEGY)
        }
        val routeRules = ((root["route"] as? JsonObject)?.get("rules") as? JsonArray).orEmpty()
        routeRules.mapNotNullTo(result) { element ->
            val rule = element as? JsonObject ?: return@mapNotNullTo null
            if (rule.string("action") != "route") return@mapNotNullTo null
            val outbound = rule.string("outbound") ?: return@mapNotNullTo null
            if (outbound != selectedProxyTag && outbound != "direct") return@mapNotNullTo null
            val match = domainMatchForDns(root, rule)
            if (match.isEmpty()) return@mapNotNullTo null
            JsonObject(
                match + buildMap {
                    put("action", JsonPrimitive("route"))
                    put("server", JsonPrimitive(ANDROID_DNS_TAG))
                    if (outbound == selectedProxyTag) {
                        put("strategy", JsonPrimitive(IPV4_ONLY_STRATEGY))
                    }
                },
            )
        }
        val proxyFinal = automaticFinal(root, selectedProxyTag) == SECURE_DNS_TAG
        result += catchAllDnsRule(ANDROID_DNS_TAG, ipv4Only = proxyFinal)
        return result
    }

    private fun domainMatchForDns(root: JsonObject, rule: JsonObject): Map<String, JsonElement> {
        val match = rule.filterKeys(DOMAIN_MATCH_FIELDS::contains).toMutableMap()
        if (RoutingConfigEditor.isIpRuleSetRule(rule)) {
            match.remove("rule_set")
        } else {
            val domainTags = stringArray(match["rule_set"]).filter { tag ->
                isDomainCapableRuleSet(root, tag)
            }
            if (domainTags.isEmpty()) match.remove("rule_set")
            else match["rule_set"] = JsonArray(domainTags.map(::JsonPrimitive))
        }
        if (match.keys.none(DOMAIN_HEADLESS_FIELDS::contains) && "rule_set" !in match) return emptyMap()
        return match
    }

    private fun isDomainCapableRuleSet(root: JsonObject, tag: String): Boolean {
        if (tag == "zapret-ru-ip" || tag.startsWith("zapret-user-ipcidr-")) return false
        val route = root["route"] as? JsonObject ?: return true
        val definition = ((route["rule_set"] as? JsonArray).orEmpty())
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.string("tag") == tag } ?: return true
        if (definition.string("type") != "inline") return true
        return ((definition["rules"] as? JsonArray).orEmpty())
            .mapNotNull { it as? JsonObject }
            .any { headless -> headless.keys.any(DOMAIN_HEADLESS_FIELDS::contains) }
    }

    private fun automaticFinal(root: JsonObject, selectedProxyTag: String): String {
        val final = (root["route"] as? JsonObject)?.string("final")
        return if (final == "direct" && !routesAllAddressesThrough(root, selectedProxyTag)) {
            ANDROID_DNS_TAG
        } else if (final == selectedProxyTag || routesAllAddressesThrough(root, selectedProxyTag)) {
            SECURE_DNS_TAG
        } else {
            SECURE_DNS_TAG
        }
    }

    private fun routesAllAddressesThrough(root: JsonObject, tag: String): Boolean =
        (((root["route"] as? JsonObject)?.get("rules") as? JsonArray).orEmpty())
            .mapNotNull { it as? JsonObject }
            .filter { it.string("action") == "route" && it.string("outbound") == tag }
            .flatMap { stringArray(it["ip_cidr"]) }
            .any { it == "0.0.0.0/0" || it == "::/0" }

    private fun catchAllDnsRule(server: String, ipv4Only: Boolean = false): JsonObject = buildJsonObject {
        put("action", "route")
        put("server", server)
        if (ipv4Only) put("strategy", IPV4_ONLY_STRATEGY)
    }

    /** `reject` по умолчанию отвечает отказом сразу: QUIC-клиент не ждёт таймаут, а идёт по TCP. */
    private fun quicRejectRule(): JsonObject = buildJsonObject {
        put("network", "udp")
        put("port", 443)
        put("action", "reject")
        // Without it the core turns the refusal into silence after 50 of them in 30 s, and a browser with many tabs waits for each site.
        put("no_drop", true)
    }

    /** Public IPv6 refused at once (see [RuntimeConfigOptions.ipv6Reject]); the same rule as Windows 0.9.12 `NaiveIpv6.Rule`. */
    internal fun ipv6RejectRule(): JsonObject = buildJsonObject {
        put("type", "logical")
        put("mode", "and")
        put(
            "rules",
            JsonArray(
                listOf(
                    buildJsonObject { put("ip_version", 6) },
                    buildJsonObject {
                        put("ip_is_private", true)
                        put("invert", true)
                    },
                ),
            ),
        )
        put("action", "reject")
        put("no_drop", true)
    }

    private fun hijackDnsRule(): JsonObject = buildJsonObject {
        put("port", 53)
        put("action", "hijack-dns")
    }

    /**
     * Android получает адрес самого TUN как сетевой DNS, а мы перехватываем на
     * нём только порт 53. Приложения всё равно опрашивают этот приватный адрес
     * по DoH/DoT/mDNS на других портах (например :853). Без этого правила
     * политика «приватный IP → direct» набирает sink по физическому линку, где
     * адреса TUN не существует: приложение висит весь таймаут соединения, а
     * фейл отравляет диагностику ложной причиной. Правило идёт сразу за
     * hijack-dns — порт 53 уже перехвачен, а любой другой порт к sink получает
     * мгновенный reject, и клиент откатывается на plaintext 53.
     */
    private fun dnsSinkRejectRule(sinkCidrs: List<String>): JsonObject? {
        if (sinkCidrs.isEmpty()) return null
        return buildJsonObject {
            put("ip_cidr", JsonArray(sinkCidrs.map(::JsonPrimitive)))
            put("action", "reject")
        }
    }

    private fun isDnsSinkRejectRule(element: JsonElement, sinkCidrs: List<String>): Boolean {
        val rule = element as? JsonObject ?: return false
        if (rule.string("action") != "reject") return false
        val cidrs = stringArray(rule["ip_cidr"])
        return cidrs.isNotEmpty() && cidrs.toSet() == sinkCidrs.toSet()
    }

    private fun tunSinkCidrs(root: JsonObject): List<String> {
        val tun = (root["inbounds"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.string("type") == "tun" } ?: return emptyList()
        return (
            stringArray(tun["address"]) +
                stringArray(tun["inet4_address"]) +
                stringArray(tun["inet6_address"])
            ).filter { isIpv4Prefix(it) || isIpv6Prefix(it) }.distinct()
    }

    /**
     * Sniff only this application's short-lived TLS health probe. This makes the
     * following domain rule authoritative even for raw JSON without DNS reverse
     * mapping, without enabling global sniffing for selected user applications.
     */
    private fun healthProbeSniffRule(packageName: String): JsonObject = buildJsonObject {
        put("package_name", JsonArray(listOf(JsonPrimitive(packageName))))
        put("network", "tcp")
        put("port", 443)
        put("action", "sniff")
        put("sniffer", JsonArray(listOf(JsonPrimitive("tls"))))
        put("timeout", "2s")
    }

    /** This app's requests to its subscription hosts go to the VPN ([RuntimeConfigOptions.ownFetchHosts]); null without hosts. Same as Windows `OwnFetchRoute`. */
    internal fun ownFetchRule(proxyTag: String, packageName: String, hosts: List<String>): JsonObject? {
        val names = hosts.map { it.trim().lowercase().removePrefix("[").removeSuffix("]") }.filter(String::isNotEmpty).distinct().sorted()
        if (names.isEmpty()) return null
        val ips = names.filter { ':' in it || it.all { c -> c.isDigit() || c == '.' } }
        val domains = names - ips.toSet()
        return buildJsonObject {
            put("package_name", JsonArray(listOf(JsonPrimitive(packageName))))
            if (domains.isNotEmpty()) put("domain", JsonArray(domains.map(::JsonPrimitive)))
            if (ips.isNotEmpty()) put("ip_cidr", JsonArray(ips.map { JsonPrimitive(if (':' in it) "$it/128" else "$it/32") }))
            put("action", "route")
            put("outbound", proxyTag)
        }
    }

    private fun healthProbeRule(proxyTag: String, packageName: String?): JsonObject = buildJsonObject {
        packageName?.let {
            put("package_name", JsonArray(listOf(JsonPrimitive(it))))
        }
        put("network", "tcp")
        put("port", 443)
        put(
            "domain",
            JsonArray(ManagedHealthProbe.hosts.map(::JsonPrimitive)),
        )
        put("action", "route")
        put("outbound", proxyTag)
    }

    /**
     * Сначала адреса резолвера на 853 и 443 (DoH Android 13+ идёт по HTTP/3, поэтому
     * без ограничения network): правило по IP не требует sniff. DoH делит IP с
     * сервисами того же оператора (Cloudflare, Google): сайт на этом IP и порту 443
     * тоже пойдёт напрямую — приемлемая цена, другого признака DoH Android нет.
     * Затем DoT по SNI: адрес резолвера мог смениться после нашего резолва. Sniff
     * ограничен портом 853 — только DoT, глобальный sniff остаётся выключенным.
     */
    private fun privateDnsRouteRules(route: PrivateDnsRoute): List<JsonObject> = buildList {
        val cidrs = route.addresses.mapNotNull(::hostCidr).distinct()
        if (cidrs.isNotEmpty()) {
            add(
                buildJsonObject {
                    put("ip_cidr", JsonArray(cidrs.map(::JsonPrimitive)))
                    put("port", JsonArray(PRIVATE_DNS_PORTS.map(::JsonPrimitive)))
                    put("action", "route")
                    put("outbound", PRIVATE_DNS_DIRECT_TAG)
                },
            )
        }
        add(
            buildJsonObject {
                put("network", "tcp")
                put("port", PRIVATE_DNS_DOT_PORT)
                put("action", "sniff")
                put("sniffer", JsonArray(listOf(JsonPrimitive("tls"))))
                put("timeout", "1s")
            },
        )
        add(
            buildJsonObject {
                put("network", "tcp")
                put("port", PRIVATE_DNS_DOT_PORT)
                put("domain", JsonArray(listOf(JsonPrimitive(route.hostname.trim().trimEnd('.').lowercase()))))
                put("action", "route")
                put("outbound", PRIVATE_DNS_DIRECT_TAG)
            },
        )
    }

    private fun hostCidr(address: String): String? {
        val value = address.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        return when {
            value.isEmpty() -> null
            ':' in value -> "$value/128"
            value.split('.').let { parts -> parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 } } ->
                "$value/32"
            else -> null
        }
    }

    private fun isPrivateDnsRouteRule(rule: JsonObject): Boolean =
        rule.string("outbound") == PRIVATE_DNS_DIRECT_TAG ||
            rule.string("action") == "sniff" &&
            (rule["port"] as? JsonPrimitive)?.contentOrNull == PRIVATE_DNS_DOT_PORT.toString() &&
            rule.keys == setOf("network", "port", "action", "sniffer", "timeout")

    private fun isRejectRule(element: JsonElement): Boolean =
        (element as? JsonObject)?.string("action") == "reject"

    /** A `route` DNS rule without any matcher: it answers every query that reaches it. */
    private fun isCatchAllDnsRule(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        return rule.keys.all { it == "action" || it == "server" || it == "strategy" } && rule.string("action") == "route"
    }

    private fun isGeneratedDnsRule(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        return rule.string("server")?.startsWith("zapret-") == true || AppsIpv4Mode.isOwnRule(rule)
    }

    private fun isGeneratedRouteRule(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        if (isPrivateDnsRouteRule(rule)) return true
        if (AppsIpv4Mode.isOwnRule(rule)) return true
        if (ForcedProxyDomains.isForcedRule(rule)) return true
        if (RegionLockedDomains.isOwnRule(rule)) return true
        // Slot rules (docs/SERVICE_SLOTS.md) go to a `zapret-slot-<id>` selector; a rebuild replaces them.
        if (rule.string("action") == "route" && rule.string("outbound")?.startsWith(SlotSelectors.PREFIX) == true) return true
        return rule.string("action") == "hijack-dns" &&
            (rule["port"] as? JsonPrimitive)?.contentOrNull == "53"
            || rule.string("action") == "route" &&
            rule.string("outbound")?.startsWith("zapret-") == true &&
            (rule["domain"] as? JsonArray)?.any {
                (it as? JsonPrimitive)?.contentOrNull in ManagedHealthProbe.hosts
            } == true
    }

    private fun hasFakeIp(root: JsonObject): Boolean =
        (((root["dns"] as? JsonObject)?.get("servers") as? JsonArray).orEmpty()).any {
            (it as? JsonObject)?.string("type") == "fakeip"
        }

    private fun JsonArray.hasTaggedEntry(tag: String): Boolean = any { element ->
        (element as? JsonObject)?.string("tag") == tag
    }

    private fun applyBootstrapResolver(
        entries: JsonArray,
        overlay: BootstrapHostOverlay,
    ): JsonArray = JsonArray(entries.map { element ->
        val entry = element as? JsonObject ?: return@map element
        if (entry.string("tag") != overlay.outboundTag) return@map element
        JsonObject(entry.toMutableMap().apply {
            this["domain_resolver"] = JsonPrimitive(BOOTSTRAP_DNS_TAG)
        })
    })

    private fun hasDualStack(tun: JsonObject): Boolean {
        val addresses = stringArray(tun["address"])
        val legacyV4 = stringArray(tun["inet4_address"])
        val legacyV6 = stringArray(tun["inet6_address"])
        return (addresses + legacyV4).any(::isIpv4Prefix) &&
            (addresses + legacyV6).any(::isIpv6Prefix)
    }

    private fun hasManagedDnsIpv4(tun: JsonObject): Boolean {
        val addresses = stringArray(tun["address"]) + stringArray(tun["inet4_address"])
        return addresses.any { value ->
            if (!isIpv4Prefix(value)) return@any false
            value.substringAfterLast('/').toIntOrNull()?.let { it <= 30 } == true
        }
    }

    private fun hasFullRoutes(tun: JsonObject): Boolean {
        if (ROUTE_SET_FIELDS.any { key ->
                when (val value = tun[key]) {
                    is JsonArray -> value.isNotEmpty()
                    is JsonPrimitive -> value.contentOrNull?.isNotBlank() == true
                    else -> value != null
                }
            }
        ) {
            return false
        }
        val routes = stringArray(tun["route_address"])
        val legacyV4 = stringArray(tun["inet4_route_address"])
        val legacyV6 = stringArray(tun["inet6_route_address"])
        if (routes.isEmpty() && legacyV4.isEmpty() && legacyV6.isEmpty()) return true
        return (routes + legacyV4).any { it == "0.0.0.0/0" } &&
            (routes + legacyV6).any { it == "::/0" }
    }

    private fun hasRouteExclusions(tun: JsonObject): Boolean = ROUTE_EXCLUDE_FIELDS.any { key ->
        when (val value = tun[key]) {
            is JsonArray -> value.isNotEmpty()
            is JsonPrimitive -> value.contentOrNull?.isNotBlank() == true
            else -> value != null
        }
    }

    private fun enableManagedInterrupt(outbounds: JsonArray): JsonArray = JsonArray(
        outbounds.map { element ->
            val outbound = element as? JsonObject ?: return@map element
            if (outbound.string("type") != "selector" ||
                outbound.string("tag") != ConfigAnalyzer.MANAGED_SELECTOR_TAG
            ) {
                return@map element
            }
            JsonObject(outbound.toMutableMap().apply {
                this["interrupt_exist_connections"] = JsonPrimitive(true)
            })
        },
    )

    /**
     * TLS поверх TCP без uTLS отправляет ClientHello Go crypto/tls — по нему клиент
     * узнаётся среди браузеров. Где фингерпринт не задан, ставится Chrome; явный
     * блок utls (в том числе enabled=false) остаётся решением автора JSON. Список
     * типов закрытый: QUIC-протоколы и транспорт quic uTLS исполнить не могут.
     */
    /** The stock naive client's path goes into the runtime copy only (see [RuntimeConfigOptions.naiveExecutablePath]). */
    private fun applyNaiveExecutable(outbounds: JsonArray, path: String): JsonArray = JsonArray(
        outbounds.map { element ->
            val outbound = element as? JsonObject ?: return@map element
            if (outbound.string("type") != NAIVE_TYPE) return@map element
            NaiveRuntimeOutbound.of(outbound, path, takesPackets = outbound.string("tag")?.let(LineScopes::takesPackets) == true)
        },
    )

    private fun applyDefaultUtls(outbounds: JsonArray): JsonArray = JsonArray(
        outbounds.map { element ->
            val outbound = element as? JsonObject ?: return@map element
            val tls = outbound["tls"] as? JsonObject ?: return@map element
            val transport = (outbound["transport"] as? JsonObject)?.string("type")
            if (outbound.string("type") !in UTLS_CAPABLE_TYPES ||
                tls.boolean("enabled") != true ||
                "utls" in tls ||
                transport == "quic"
            ) {
                return@map element
            }
            val utls = buildJsonObject {
                put("enabled", true)
                put("fingerprint", DEFAULT_UTLS_FINGERPRINT)
            }
            JsonObject(outbound + ("tls" to JsonObject(tls + ("utls" to utls))))
        },
    )

    /** Enables the in-process traffic manager without opening a Clash HTTP controller. */
    private fun runtimeExperimental(stored: JsonElement?): JsonObject {
        val experimental = (stored as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        if (experimental["clash_api"] !is JsonObject) {
            experimental["clash_api"] = JsonObject(emptyMap())
        }
        return JsonObject(experimental)
    }

    /** Managed profiles never expose a Clash HTTP listener; the stored JSON remains untouched. */
    private fun sanitizeManagedExperimental(stored: JsonElement?): JsonObject? {
        val experimental = (stored as? JsonObject)?.toMutableMap() ?: return null
        val clash = experimental["clash_api"] as? JsonObject
        if (clash != null) {
            experimental["clash_api"] = JsonObject(clash.filterKeys { it !in CLASH_LISTENER_FIELDS })
        }
        return JsonObject(experimental)
    }

    private fun findForbiddenField(element: JsonElement): String? = when (element) {
        is JsonObject -> element.entries.firstNotNullOfOrNull { (key, value) ->
            key.takeIf(FORBIDDEN_FIELDS::contains) ?: findForbiddenField(value)
        }
        is JsonArray -> element.firstNotNullOfOrNull(::findForbiddenField)
        else -> null
    }

    private fun stringArray(element: JsonElement?): List<String> = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(element.contentOrNull)
        else -> emptyList()
    }

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun isIpv4Prefix(value: String): Boolean = ':' !in value && '/' in value
    private fun isIpv6Prefix(value: String): Boolean = ':' in value && '/' in value
    private fun invalid(message: String) = RuntimeConfigResult.Invalid(message)

    private const val NAIVE_TYPE = "naive"
    private const val NAIVE_MISSING_MESSAGE =
        "В профиле есть сервер NaiveProxy, а встроенного клиента naive в этой сборке приложения нет. " +
            "Переустановите приложение."

    private val PACKAGE_FIELDS = setOf("include_package", "exclude_package")
    private val ANDROID_PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    // The app's own site and report requests: zapret.moe and the zapret-links pool domains its mirrors and report
    // names live under (owner 2026-11-19); with the VPN up they go through it, whatever the user's routing says.
    private val UPDATER_DOMAINS = io.github.zapretkvn.android.updates.ForgejoHosts.TRUSTED_DOMAINS
    private val UPDATER_DOMAIN_SUFFIXES = UPDATER_DOMAINS.map { ".$it" }
    private val ROUTE_EXCLUDE_FIELDS = setOf(
        "route_exclude_address",
        "route_exclude_address_set",
        "inet4_route_exclude_address",
        "inet6_route_exclude_address",
    )
    private val ROUTE_SET_FIELDS = setOf(
        "route_address_set",
        "inet4_route_address_set",
        "inet6_route_address_set",
    )
    private val UTLS_CAPABLE_TYPES = setOf("vless", "vmess", "trojan", "anytls", "shadowtls", "http")
    private const val DEFAULT_UTLS_FINGERPRINT = "chrome"
    private val FORBIDDEN_FIELDS = setOf(
        "default_interface",
        "default_mark",
        "bind_interface",
        "inet4_bind_address",
        "inet6_bind_address",
        "bind_address_no_port",
        "routing_mark",
        "netns",
        "protect_path",
    )
    private val CLASH_LISTENER_FIELDS = setOf(
        "external_controller",
        "external_controller_tls",
        "secret",
        "external_ui",
        "external_ui_download_url",
        "external_ui_download_detour",
        "access_control_allow_origin",
        "access_control_allow_private_network",
    )
    private val MANAGED_DNS_MODES = setOf(DnsMode.Automatic, DnsMode.Android, DnsMode.Secure)
    private val PROXY_DNS_MODES = setOf(DnsMode.Automatic, DnsMode.Secure)
    private const val ANDROID_DNS_TAG = "zapret-android-dns"

    /** False turns the answers from the last day off as a whole. */
    private const val STALE_DNS = true
    private const val STALE_DNS_TIMEOUT = "24h"
    private const val PRIVATE_DNS_DIRECT_TAG = "zapret-private-dns"
    private const val PRIVATE_DNS_DOT_PORT = 853
    private val PRIVATE_DNS_PORTS = listOf(853, 443)
    private const val ANDROID_WIREGUARD_MTU = 1280
    private const val RUNTIME_LOG_LEVEL = "warn"
    private const val NODE_DNS_UDP_TAG = "zapret-node-dns-udp"
    private const val NODE_DNS_TCP_TAG = "zapret-node-dns-tcp"

    /**
     * Адрес-указатель, а не резолвер, которому доверяют: узел перенаправляет на
     * свой resolver любой DNS туннеля на порт 53. Канонические upstream самого
     * узла (1.1.1.1 и 1.0.0.1) из этого перенаправления исключены, поэтому
     * ставить их сюда нельзя — запрос ушёл бы к настоящему Cloudflare.
     */
    private const val NODE_DNS_SENTINEL = "8.8.8.8"
    private const val SECURE_DNS_TAG = "zapret-secure-dns"
    private const val BOOTSTRAP_DNS_TAG = "zapret-bootstrap-lkg"
    private const val DNS_OVERRIDE_TAG = "zapret-dns-override"
    private const val IPV4_ONLY_STRATEGY = "ipv4_only"
    private val GENERATED_DNS_SERVER_TAGS = setOf(
        ANDROID_DNS_TAG,
        NODE_DNS_UDP_TAG,
        NODE_DNS_TCP_TAG,
        SECURE_DNS_TAG,
        BOOTSTRAP_DNS_TAG,
        DNS_OVERRIDE_TAG,
        // Прежние теги managed DoH: рантайм-копия профиля, сохранённая старой
        // версией, обязана терять их при следующем запуске.
        "zapret-doh-1",
        "zapret-doh-2",
        "zapret-doh-3",
        "zapret-doh-4",
        "zapret-doh-5",
    )
    private val DOMAIN_MATCH_FIELDS = setOf(
        "domain",
        "domain_suffix",
        "domain_keyword",
        "domain_regex",
        "package_name",
        "rule_set",
        "rule_set_ip_cidr_match_source",
        "invert",
    )
    private val DOMAIN_HEADLESS_FIELDS = setOf(
        "domain",
        "domain_suffix",
        "domain_keyword",
        "domain_regex",
    )
}

/** The runtime inbounds of [LanShareOptions]: SOCKS5 and HTTP on one port with a required login, and the port without one when it is on. */
internal fun lanShareInbounds(share: LanShareOptions): List<JsonObject> = listOfNotNull(
    buildJsonObject {
        put("type", "mixed")
        put("tag", LanShareOptions.TAG)
        put("listen", share.listen)
        put("listen_port", share.port)
        put("users", buildJsonArray { add(buildJsonObject { put("username", share.username); put("password", share.password) }) })
    },
    share.openPort?.let { port ->
        buildJsonObject {
            put("type", "mixed")
            put("tag", LanShareOptions.OPEN_TAG)
            put("listen", share.listen)
            put("listen_port", port)
        }
    },
)

/** Refuses a connection to the open port from an address that is not private. "and" of two rules: `invert` turns a whole rule over, its inbound too. */
internal fun openShareGuardRule(): JsonObject = buildJsonObject {
    put("type", "logical")
    put("mode", "and")
    put("rules", buildJsonArray {
        add(buildJsonObject { put("inbound", buildJsonArray { add(JsonPrimitive(LanShareOptions.OPEN_TAG)) }) })
        add(buildJsonObject { put("source_ip_is_private", true); put("invert", true) })
    })
    put("action", "reject")
}
