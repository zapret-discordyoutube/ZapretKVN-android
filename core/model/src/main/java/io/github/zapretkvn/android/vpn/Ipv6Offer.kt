package io.github.zapretkvn.android.vpn

/**
 * Why a server that did not answer over IPv4 could be reached over IPv6 (owner 2026-11-29, after the Bebebebe row: its IPv4
 * address is cut for data from the owner's home line and MTS mobile, its IPv6 address works). The app never changes the
 * setting by itself: it tells the user and, when the setting is off, offers a button.
 */
enum class Ipv6OfferReason {
    /** The server has an IPv6 address, the network has IPv6, but «IPv6 к серверу первым» is off. */
    SETTING_OFF,

    /** The server has an IPv6 address, «IPv6 к серверу первым» is on, but the network has no IPv6 of its own. */
    NETWORK_WITHOUT_IPV6,
}

/** [server] is the name of the server as the screens show it. */
data class Ipv6Offer(val reason: Ipv6OfferReason, val server: String)
