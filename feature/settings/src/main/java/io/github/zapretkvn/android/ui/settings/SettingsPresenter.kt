package io.github.zapretkvn.android.ui.settings

import androidx.compose.runtime.Immutable
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.hardening.TunMtuMode
import io.github.zapretkvn.android.hardening.VpnHidingOptions
import io.github.zapretkvn.android.network.probes.services.ServiceCatalog
import io.github.zapretkvn.android.network.probes.services.ServiceId
import io.github.zapretkvn.android.network.NetworkAutomationSettings
import io.github.zapretkvn.android.ui.SubscriptionAutoUpdate
import io.github.zapretkvn.android.ui.ThemeMode
import io.github.zapretkvn.android.ui.UiSettings
import io.github.zapretkvn.android.updates.UpdateChannel
import io.github.zapretkvn.android.updates.UpdateState

/** Всё, что показывает главный список настроек. */
@Immutable
data class SettingsMainUi(
    val dnsSummary: String,
    val automationSummary: String,
    val slowServerSwitch: Boolean,
    val returnToPick: Boolean = true,
    val holdTraffic: Boolean = true,
    val connectOnLaunch: Boolean = false,
    val servicesSummary: String,
    val themeMode: ThemeMode,
    val themeSummary: String,
    val hideServerAddresses: Boolean,
    val dynamicColor: Boolean,
    val updateSummary: String,
    val aboutSummary: String,
    val advancedSummary: String,
    val subscriptionUpdateHours: Int = SubscriptionAutoUpdate.DEFAULT_HOURS,
    val maskingSummary: String = "Выключена",
    val shareSummary: String = "Раздача VPN выключена",
)

fun buildSettingsMain(
    settings: UiSettings,
    updateSummary: String,
    appVersion: String,
): SettingsMainUi = SettingsMainUi(
    dnsSummary = dnsSummary(settings.dnsMode, settings.proxyIpv4Only),
    automationSummary = automationSummary(settings.networkAutomation),
    slowServerSwitch = settings.slowServerSwitch,
    returnToPick = settings.returnToPick,
    holdTraffic = settings.holdTraffic,
    connectOnLaunch = settings.connectOnLaunch,
    servicesSummary = serviceChecksSummary(settings.serviceChecks),
    themeMode = settings.themeMode,
    themeSummary = "Тема: ${settings.themeMode.title()}",
    hideServerAddresses = settings.hideServerAddresses,
    dynamicColor = settings.dynamicColor,
    updateSummary = updateSummary,
    aboutSummary = "Zapret KVN $appVersion",
    advancedSummary = ADVANCED_SUMMARY,
    subscriptionUpdateHours = settings.subscriptionAutoUpdateHours,
    shareSummary = shareSummary(settings.lanShare, settings.lanShareOpen),
)

/** Подпись строки «Проверка сервисов»: короткий выбор — названиями, длинный — числом. */
fun serviceChecksSummary(selected: Set<ServiceId>): String {
    val chosen = ServiceCatalog.all.filter { it.id in selected }
    val total = ServiceCatalog.all.size
    return when {
        chosen.isEmpty() -> "Не выбрано"
        chosen.size <= 3 -> chosen.joinToString(", ") { it.id.title }
        else -> "${chosen.size} из $total"
    }
}

/** Адреса, которые проверка открывает для сервиса: показываются на странице выбора. */
fun serviceCheckHosts(id: ServiceId): String =
    ServiceCatalog.definition(id)?.endpoints?.map { it.host }?.distinct()?.joinToString(", ").orEmpty()

const val ADVANCED_SUMMARY = "Скрытие VPN, диагностика"

fun ThemeMode.title(): String = when (this) {
    ThemeMode.System -> "Как в системе"
    ThemeMode.Light -> "Светлая"
    ThemeMode.Dark -> "Тёмная"
    ThemeMode.Amoled -> "AMOLED (чёрная)"
}

fun ThemeMode.description(): String = when (this) {
    ThemeMode.System -> "Следует настройкам Android; на Android 12+ цвета берутся из обоев."
    ThemeMode.Light -> "Светлый фон в любое время суток."
    ThemeMode.Dark -> "Тёмно-серый фон."
    ThemeMode.Amoled -> "Полностью чёрный фон: меньше расход заряда на OLED-экранах."
}

fun UpdateChannel.title(): String = when (this) {
    UpdateChannel.Stable -> "Stable"
    UpdateChannel.Beta -> "Beta"
}

fun DnsMode.title(): String = when (this) {
    DnsMode.Automatic -> "Автоматически"
    DnsMode.Android -> "DNS Android"
    DnsMode.Secure -> "DNS узла через VPN"
    DnsMode.FromJson -> "Из JSON"
}

fun DnsMode.description(): String = when (this) {
    DnsMode.Automatic ->
        "Сначала DNS профиля, затем DNS сервера, в последнюю очередь DNS Android. " +
            "Переход происходит только при подключении, после подтверждённой ошибки DNS."
    DnsMode.Android ->
        "Адреса прямых сайтов и самих VPN-серверов определяет система: DNS и Private DNS вашего Android. " +
            "Адреса сайтов через VPN запрашиваются у DNS сервера внутри туннеля, а не у провайдера. " +
            "При строгом Private DNS все адреса остаются на системном DNS."
    DnsMode.Secure ->
        "Адреса сайтов через VPN определяет сам VPN-сервер: запросы идут внутри туннеля. " +
            "Адреса прямых сайтов (например, российских) и локальных имён определяет система, " +
            "поэтому они не зависят от сервера."
    DnsMode.FromJson -> "DNS из JSON профиля применяется как есть; если его там нет, используется DNS Android."
}

fun dnsSummary(mode: DnsMode, ipv4Only: Boolean): String = when (mode) {
    // Для «Из JSON» переключатель IPv4 не действует, не обещаем лишнего.
    DnsMode.FromJson -> mode.title()
    else -> "${mode.title()} · ${if (ipv4Only) "только IPv4" else "IPv4 и IPv6"}"
}

/** «Адреса для приложений» (V6, owner via main 2026-12-03): the three choices, the same as Windows. */
val APPS_FAMILY_CHOICES = listOf("auto" to "Авто (по серверу)", "v4" to "Только IPv4", "dual" to "IPv4 и IPv6")

/** Как сказано в DNS-режимах: что делает выбор адресов для приложений и когда он не работает. */
fun appsFamilyHint(mode: DnsMode, family: String): String = if (mode == DnsMode.FromJson) {
    "В режиме «Из JSON» не действует: DNS профиля применяется как есть."
} else {
    when (family) {
        "v4" -> "Приложения не получают IPv6-адресов сайтов, всё идёт по IPv4."
        "dual" -> "Приложения могут выбрать IPv6 на любом сервере. На сервере без IPv6 такие соединения не откроются."
        else -> "IPv6 только через серверы, которые его пропускают. На остальных всё идёт по IPv4, а IPv6 сразу отклоняется."
    }
}

fun dnsOverrideHint(mode: DnsMode): String = when (mode) {
    DnsMode.FromJson -> "Сохранено, но не применяется в режиме «Из JSON»."
    DnsMode.Automatic ->
        "Применяется только после автоматического перехода с DNS профиля на DNS сервера или DNS Android."
    else ->
        "Указанный сайт получает заданный IPv4-адрес до обращения к DNS. " +
            "Если приложение использует собственный защищённый DNS, правило может не сработать."
}

fun automationSummary(settings: NetworkAutomationSettings): String {
    if (!settings.enabled) return "Выключена"
    val enabled = buildList {
        if (settings.useVpnOnWifi) add("Wi‑Fi")
        if (settings.useVpnOnCellular) add("мобильная")
        if (settings.useVpnOnEthernet) add("Ethernet")
        if (settings.useVpnOnOther) add("другие")
    }
    val base = if (enabled.isEmpty()) "VPN везде на паузе" else "VPN: ${enabled.joinToString(", ")}"
    val trusted = if (
        settings.useVpnOnWifi &&
        settings.pauseOnTrustedWifi &&
        settings.trustedWifiSsids.isNotEmpty()
    ) {
        " · доверенных Wi‑Fi: ${settings.trustedWifiSsids.size}"
    } else {
        ""
    }
    return base + trusted
}

/** Строка про обновления в главном списке; зависит только от слова состояния. */
fun updateSummary(state: UpdateState, currentVersion: String): String = when (state) {
    is UpdateState.UpToDate -> "Версия $currentVersion · актуальна"
    is UpdateState.Available -> "Доступна версия ${state.candidate.metadata.versionName}"
    is UpdateState.Downloading -> "Загружается версия ${state.candidate.metadata.versionName}"
    is UpdateState.Ready -> "Версия ${state.candidate.metadata.versionName} готова к установке"
    is UpdateState.Installing -> "Устанавливается версия ${state.candidate.metadata.versionName}"
    is UpdateState.Checking -> "Версия $currentVersion · проверяем…"
    is UpdateState.Failure -> "Версия $currentVersion · не удалось проверить"
    UpdateState.Idle -> "Версия $currentVersion"
}

fun TunMtuMode.title(): String = when (this) {
    TunMtuMode.CoreDefault -> "По профилю"
    TunMtuMode.Normalize1500 -> "Нормализовать 1500"
}

fun TunMtuMode.description(): String = when (this) {
    TunMtuMode.CoreDefault ->
        "Используется MTU профиля; для WireGuard без tun.mtu — MTU сервера, " +
            "для остальных — значение по умолчанию у ядра."
    TunMtuMode.Normalize1500 ->
        "Включено по умолчанию: MTU туннеля ограничивается 1500. " +
            "Для WireGuard берётся меньшее из 1500 и MTU сервера. JSON профиля не меняется."
}

fun vpnHidingSummary(options: VpnHidingOptions): String = buildList {
    add(if (options.blockLocalEndpoints) "Локальные порты закрыты" else "Локальные порты открыты")
    add(if (options.tunMtuMode == TunMtuMode.Normalize1500) "MTU 1500" else "MTU по профилю")
    if (options.neutralSessionName) add("нейтральное имя")
}.joinToString(" · ")

/** Результат добавления доверенной сети: цвет сообщения зависит от вида, а не от текста. */
enum class WifiMessageKind { Success, Error }

data class WifiMessage(val kind: WifiMessageKind, val text: String) {
    companion object {
        fun added(ssid: String) = WifiMessage(WifiMessageKind.Success, "Сеть «$ssid» добавлена в доверенные.")

        fun nameUnavailable() = WifiMessage(
            WifiMessageKind.Error,
            "Android не показал имя текущей сети. Проверьте, что вы подключены к Wi‑Fi, " +
                "а доступ к точному местоположению и геолокация включены.",
        )

        fun permissionDenied() = WifiMessage(
            WifiMessageKind.Error,
            "Без доступа к местоположению Android не показывает имя сети. " +
                "Имя можно ввести вручную — правило для всех Wi‑Fi работает и без этого.",
        )
    }
}

const val LOCATION_PERMISSION_EXPLANATION =
    "Android разрешает читать имя Wi‑Fi только приложениям с доступом к местоположению. " +
        "Мы его нигде не сохраняем и не передаём."
