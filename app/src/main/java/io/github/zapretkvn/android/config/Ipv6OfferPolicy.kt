package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.vpn.Ipv6OfferReason

/**
 * When a server that failed its start check over IPv4 deserves the hint «it has IPv6» (owner 2026-11-29). Nothing here
 * changes a setting: the hint is shown, and only the user's button turns «IPv6 к серверу первым» on.
 */
object Ipv6OfferPolicy {
    /**
     * @param settingOn the user's switch «IPv6 к серверу первым»
     * @param uplinkHasIpv6 the network has a native global IPv6 address and a default IPv6 route
     * @param serverHasIpv6Address the server's name resolves to an IPv6 address on the network the app dials from
     * @return null when IPv6 was already used (then it failed too) or the server has no IPv6 address
     */
    fun decide(settingOn: Boolean, uplinkHasIpv6: Boolean, serverHasIpv6Address: Boolean): Ipv6OfferReason? = when {
        !serverHasIpv6Address -> null
        !settingOn -> if (uplinkHasIpv6) Ipv6OfferReason.SETTING_OFF else Ipv6OfferReason.NETWORK_WITHOUT_IPV6
        !uplinkHasIpv6 -> Ipv6OfferReason.NETWORK_WITHOUT_IPV6
        else -> null
    }

    fun text(reason: Ipv6OfferReason, server: String): String = when (reason) {
        Ipv6OfferReason.SETTING_OFF ->
            "IPv4 до сервера «$server» не ответил. У сервера есть IPv6, а «IPv6 к серверу первым» выключено."
        Ipv6OfferReason.NETWORK_WITHOUT_IPV6 ->
            "IPv4 до сервера «$server» не ответил. У сети сейчас нет IPv6."
    }

    const val BUTTON = "Включить IPv6 к серверу первым"
}
