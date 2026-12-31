package io.github.zapretkvn.android.vpn.runtime

/**
 * Причина перезапуска (текст, который виден в журнале и приходит в `onRestart`)
 * -> стабильный триггер диагностической попытки и конца сессии в
 * `session_history`. Каждая известная причина имеет свой триггер: общий
 * `restart` остаётся только для текстов, которых здесь нет, и по нему
 * нельзя понять, что именно оборвало связь.
 */
internal object RestartTriggers {
    const val REPLACEMENT_REASON = "Переключение на резервный сервер"
    const val GENERIC = "restart"
    const val USER_REASON = "Перезапуск пользователем"
    const val WARP_ACCOUNT_REASON = "Аккаунт WARP зарегистрирован"
    const val SUBSCRIPTION_REASON = "Подписка обновлена пользователем"
    const val SUBSCRIPTION_GROUP_REASON = "Группа подписки обновлена пользователем"

    /** Not a setting of the person: the running connection works as it is, so the start waits for a quiet minute without a question. */
    val OWN_REASONS = setOf(WARP_ACCOUNT_REASON, SUBSCRIPTION_REASON, SUBSCRIPTION_GROUP_REASON)
    const val NAIVE_IPV4_REASON = "Смена IP-семейства DNS: naive-сервер"

    /** Все причины, которые приложение передаёт в перезапуск, и их триггеры. */
    val KNOWN: Map<String, String> = linkedMapOf(
        // Действия пользователя.
        "Перезапуск пользователем" to "user_restart",
        "Перезапуск из уведомления" to "notification_restart",
        "Перезапуск VPN" to "vpn_restart",
        "Подписка обновлена пользователем" to "subscription_refresh",
        "Группа подписки обновлена пользователем" to "subscription_group_refresh",
        "Изменение маршрутизации" to "routing_change",
        "Сброс DNS-состояния" to "dns_cache_clear",
        // Настройки, требующие нового запуска ядра.
        "Смена режима DNS" to "dns_mode_change",
        "Смена IP-стратегии DNS" to "dns_strategy_change",
        "Смена адресов для приложений" to "apps_family_change",
        "Смена блокировки QUIC" to "quic_block_change",
        "Смена «IPv6 к серверу первым»" to "server_ipv6_first_change",
        NAIVE_IPV4_REASON to "naive_ipv4_policy",
        "Смена «Вход через WARP»" to "warp_entry_hop_change",
        "Аккаунт WARP зарегистрирован" to "warp_account_registered",
        "Смена раздельных серверов" to "service_slots_change",
        "Раздача VPN в домашнюю сеть" to "lan_share_change",
        "Смена режима сервиса" to "service_mode_change",
        "Смена страны сервиса" to "service_country_change",
        "Своё приложение на вкладке «Сервисы»" to "own_app_added",
        "Приложение убрано с вкладки «Сервисы»" to "own_app_removed",
        "Новый логин раздачи VPN" to "lan_share_login",
        "Раздача без пароля в домашней сети" to "lan_share_open",
        "Смена Tailscale" to "tailscale_change",
        "Смена домашних имён Tailscale" to "tailscale_home_names",
        "Сброс входа в Tailscale" to "tailscale_reset",
        HOME_APPS_REASON to "tailscale_home_apps",
        "Смена DNS-переопределения" to "dns_override_change",
        "Смена защиты от localhost-чекеров" to "endpoint_policy_change",
        "Смена имени VPN-сессии" to "session_name_change",
        "Смена MTU для скрытия VPN" to "mtu_change",
        "Смена маскировки" to "masking_change",
        "Подбор маскировки" to "masking_tune",
        "Подбор маскировки завершён" to "masking_tune_end",
        // Маршрут для обновления приложения.
        "Временный маршрут updater" to "updater_route_on",
        "Завершение маршрута updater" to "updater_route_off",
        // Автоматика.
        "Смена сети Android" to "network_change",
        HOME_NETWORK_REASON to "home_network",
        "Автоматическое переподключение" to "auto_recovery",
        "Подключение до смены сети" to "network_resume_manual",
        "Автоматическое подключение по сети" to "network_resume_auto",
        "Перезапуск после сбоя управления ядром" to "core_control_failure",
        REPLACEMENT_REASON to "server_replacement",
    )

    fun fromReason(reason: String): String = KNOWN[reason] ?: GENERIC

    /** The home computer was left or returned to after a network change (owner 2026-12-17, [HomeLanPolicy]). */
    /** The list of the apps that enter the TUN for the home devices of Tailscale only. */
    const val HOME_APPS_REASON = "Смена приложений для домашних устройств"
    const val HOME_NETWORK_REASON = "Смена сети Android: другой профиль (домашний компьютер)"
}
