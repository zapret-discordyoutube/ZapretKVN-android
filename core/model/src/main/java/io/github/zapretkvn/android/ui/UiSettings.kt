package io.github.zapretkvn.android.ui

import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.DnsOverride
import io.github.zapretkvn.android.hardening.VpnHidingOptions
import io.github.zapretkvn.android.network.NetworkAutomationSettings
import io.github.zapretkvn.android.network.probes.services.ServiceCatalog
import io.github.zapretkvn.android.network.probes.services.ServiceId
import io.github.zapretkvn.android.updates.UpdateChannel

enum class ThemeMode {
    System,
    Light,
    Dark,
    Amoled,
}

data class UiSettings(
    val themeMode: ThemeMode = ThemeMode.System,
    val activeProfileId: String? = null,
    val rawEditorLineWrap: Boolean = false,
    val hideServerAddresses: Boolean = true,
    val dnsMode: DnsMode = DnsMode.FromJson,
    val proxyIpv4Only: Boolean = true,
    /**
     * «Адреса для приложений» (owner via main 2026-12-03, V6; the same three values as Windows): "auto" = IPv6 for apps only where the
     * selected server's row carries it (`zapret-row-caps`), "v4" = IPv4 only, "dual" = IPv4 and IPv6. An explicit choice always wins.
     */
    val appsFamily: String = "auto",
    /**
     * IPv6 к VPN-серверу первым (владелец 2026-11-22): если у сети телефона есть IPv6, соединение с сервером
     * начинается по IPv6, IPv4 подхватывает его быстро. IPv4 сервера часто блокируют по адресу, IPv6 того же сервера
     * проходит. Гонку делают ядра (sing-box, Hysteria), см. docs/ARCHITECTURE.md. Включено по умолчанию.
     */
    val serverIpv6First: Boolean = true,
    /**
     * Вход через Cloudflare WARP (владелец 2026-11-25): устройство -> WARP -> наш сервер. Провайдер видит только
     * Cloudflare. WARP только вход, выходом остаётся сервер. Выключено по умолчанию. См. `WarpEntryHop`.
     */
    val warpEntryHop: Boolean = false,
    /**
     * Отвечать отказом на UDP 443 (QUIC/HTTP3): приложения мгновенно уходят на TCP. QUIC внутри
     * датаграмм Hysteria2 это QUIC внутри QUIC: видео YouTube стартует и идёт заметно хуже, чем по
     * TCP (владелец 2026-11-08: включено по умолчанию).
     */
    val blockQuic: Boolean = true,
    /**
     * Сразу закрывать зависшие потоки YouTube (googlevideo.com: запрос ушёл, за 8 с почти ничего не пришло): плеер
     * открывает новое соединение, не дожидаясь своего долгого таймаута (владелец 2026-11-08).
     */
    val resetStalledFlows: Boolean = true,
    /**
     * Менять сервер, когда он плох именно для YouTube (видео голодает, а общая скорость нормальная): приложение пробует
     * другой сервер профиля и оставляет его, если видео там пошло. Выключено по умолчанию: смена сервера может сменить
     * страну выхода (владелец 2026-11-08: «по желанию»).
     */
    val youtubeSwitch: Boolean = false,
    /** After a failover away from the person's own server, check it now and then and go back once it answers (owner 2026-12-11). */
    val returnToPick: Boolean = true,
    /** While the app restarts the connection, the programs of the VPN wait instead of going straight (owner 2026-12-27). */
    val holdTraffic: Boolean = true,
    /**
     * Раздельные серверы (docs/SERVICE_SLOTS.md, владелец 2026-11-14): у YouTube, Telegram и ИИ-приложений свой
     * сервер из профиля. Выключено по умолчанию: работает один общий selector, как раньше. Читается при старте сессии.
     */
    val serviceSlots: Boolean = false,
    /** Серверы, закреплённые за слотами (id слота -> тег сервера); слот без записи выбирает сервер сам. */
    val slotPins: Map<String, String> = emptyMap(),
    /**
     * Сервисы вкладки «Сервисы» (владелец 2026-12-18: «как на виндовс»): `id=режим;…` (main / own / direct), null — ещё не сохранено
     * (тогда действует перенос со старого переключателя [serviceSlots]). Разбирает `ServiceModes`.
     */
    val serviceModes: String? = null,
    /** Страна сервиса со своим сервером (id сервиса -> флаг страны): «Авто» выбирает только серверы этой страны. */
    val slotCountries: Map<String, String> = emptyMap(),
    /** Apps the person added on the «Сервисы» tab (package -> its name), owner 2026-12-25. Their modes are in [serviceModes]. */
    val ownApps: Map<String, String> = emptyMap(),
    /** Раздача прокси в домашнюю сеть (владелец 2026-12-18): SOCKS5/HTTP на адресе устройства, только с логином. Выключено по умолчанию. */
    val lanShare: Boolean = false,
    val lanSharePort: Int = 10808,
    val lanShareUser: String = "",
    val lanSharePassword: String = "",
    /** Второй порт раздачи, без пароля и только для домашней сети (владелец 2026-12-21: телевизоры и приставки не умеют вводить пароль). */
    val lanShareOpen: Boolean = false,
    /** «Устройства» (owner 2026-12-22): a paired PC may command this phone. */
    val allowDeviceControl: Boolean = true,
    /** «Всегда доступен»: a permanent notification keeps this phone reachable for a paired PC while the VPN is off and the app is closed. */
    val deviceLinkAlways: Boolean = false,
    /** Tailscale inside the core (owner 2026-12-24, docs/TAILSCALE.md): the person's own devices open while the VPN is on. Off by default. */
    val tailscale: Boolean = false,
    /** The home network's own names: this domain is asked at this tailnet address. Both or none. */
    val tailscaleHomeDomain: String = "",
    val tailscaleHomeDns: String = "",
    /** The next start forgets the login (the person left Tailscale, or its files are damaged). */
    val tailscaleReset: Boolean = false,
    /** The login worked once: its end is worth one notice. */
    val tailscaleLoggedIn: Boolean = false,
    val dnsOverride: DnsOverride = DnsOverride(),
    val updateChannel: UpdateChannel = UpdateChannel.Stable,
    val vpnHiding: VpnHidingOptions = VpnHidingOptions(),
    val networkAutomation: NetworkAutomationSettings = NetworkAutomationSettings(),
    /** «Умная проверка»: переключать сервер при подтверждённой низкой скорости. */
    val slowServerSwitch: Boolean = true,
    /** Подключаться к активному профилю при открытии приложения (как «Подключаться при запуске» на ПК). */
    val connectOnLaunch: Boolean = false,
    /** Внешнее управление VPN из других приложений: выключено, приёмник отключён в манифесте. */
    val externalControl: ExternalControlSettings = ExternalControlSettings(),
    /** Цвета обоев (Material You). По умолчанию — фирменная яркая палитра. */
    val dynamicColor: Boolean = false,
    /** Какие сервисы проверяет карточка «Доступность сервисов»; по умолчанию — набор каталога. */
    val serviceChecks: Set<ServiceId> = ServiceCatalog.defaultIds,
    /** Избранные серверы всех профилей; читать через [FavoriteServers.of]. */
    val favoriteServers: Set<String> = emptySet(),
    /** Автообновление подписок: раз в столько часов; 0 — только вручную. */
    val subscriptionAutoUpdateHours: Int = SubscriptionAutoUpdate.DEFAULT_HOURS,
    /** Сортировка вкладки «Серверы» (имя варианта ServerSort); переживает перезапуск. */
    val serverSort: String = "Subscription",
    /** Группировка вкладки «Серверы»: «auto», «none» или уровни через «+» (country, server, protocol); переживает перезапуск. */
    val serverGrouping: String = "auto",
    /** Компактные строки на вкладке «Серверы»: одна строка с названием и задержкой, без протокола и адреса. */
    val compactServerRows: Boolean = false,
)

/** Как часто фоновое задание обновляет подписки. */
object SubscriptionAutoUpdate {
    const val DEFAULT_HOURS = 24
    val CHOICES = listOf(0, 6, 12, 24)

    /** Неизвестное значение (старая или испорченная запись) — по умолчанию, а не «никогда». */
    fun normalize(hours: Int?): Int = hours?.takeIf { it in CHOICES } ?: DEFAULT_HOURS

    fun title(hours: Int): String = when (hours) {
        0 -> "Только вручную"
        24 -> "Раз в сутки"
        else -> "Каждые $hours ч"
    }

    /** Подпись в шапке профиля: «автообновление раз в сутки». */
    fun shortLabel(hours: Int): String = when (hours) {
        0 -> "обновление вручную"
        24 -> "автообновление раз в сутки"
        else -> "автообновление каждые $hours ч"
    }
}

/**
 * Избранные серверы: «профиль + тег сервера». Тег — имя из подписки; когда подписка
 * переименовала тот же сервер, звёздочка переходит на новое имя ([renamed]).
 */
object FavoriteServers {
    /** Сколько звёздочек храним всего: настройка не должна расти без предела. */
    const val LIMIT = 500
    private const val SEPARATOR = '\u001F'

    fun token(profileId: String, tag: String): String = "$profileId$SEPARATOR$tag"

    /** Теги избранных серверов профиля. */
    fun of(tokens: Set<String>, profileId: String?): Set<String> {
        if (profileId == null) return emptySet()
        val prefix = "$profileId$SEPARATOR"
        return tokens.filter { it.startsWith(prefix) }.mapTo(LinkedHashSet()) { it.removePrefix(prefix) }
    }

    fun toggle(tokens: Set<String>, profileId: String, tag: String, favorite: Boolean): Set<String> {
        val token = token(profileId, tag)
        return if (favorite) (tokens - token + token).toList().takeLast(LIMIT).toSet() else tokens - token
    }

    fun renamed(tokens: Set<String>, profileId: String, names: Map<String, String>): Set<String> {
        val moved = names.entries.associate { (old, new) -> token(profileId, old) to token(profileId, new) }
        return tokens.mapTo(LinkedHashSet()) { moved[it] ?: it }
    }

    /** Звёздочки удалённых профилей не нужны. */
    fun retainProfiles(tokens: Set<String>, profileIds: Set<String>): Set<String> =
        tokens.filterTo(LinkedHashSet()) { it.substringBefore(SEPARATOR) in profileIds }
}

enum class NetworkTransportSetting {
    Wifi,
    Cellular,
    Ethernet,
    Other,
}

/** The port of the home share without a password: the next one after the port with a login. */
val UiSettings.lanShareOpenPort: Int get() = if (lanSharePort < 65535) lanSharePort + 1 else lanSharePort - 1
