package io.github.zapretkvn.android.network

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * The address of this device in the home network: the one other devices type in. An operator gives a phone a private address too
 * (10.x on rmnet or ccmni), so a private address alone does not mean "home": the kind of the interface decides.
 */
object HomeNetworkAddress {
    data class Candidate(val name: String, val address: InetAddress)

    /** Wi-Fi, a cable, the phone's own hotspot, USB and Bluetooth tethering. */
    private val HOME = Regex("^(wlan|eth|swlan|softap|ap|usb|rndis|ncm|bt-pan|br|p2p)[-_0-9a-z]*$")

    /** Mobile data and virtual interfaces: never an address to share. */
    private val NEVER = Regex("^(r?_?rmnet|ccmni|ccemni|cc[0-9]|pdp|wwan|ppp|umts|clat|v4-|seth|tun|ipsec|dummy|lo|veth|sit|ip6)")

    /** [strict]: only an interface known to be a home one; otherwise an unknown name is taken when nothing better is up. */
    fun pick(candidates: List<Candidate>, strict: Boolean = false): InetAddress? {
        val usable = candidates.filter { it.address is Inet4Address && it.address.isSiteLocalAddress && !NEVER.containsMatchIn(it.name) }
        val home = usable.filter { HOME.matches(it.name) }.sortedBy { order(it.name) }
        return (home.firstOrNull() ?: usable.firstOrNull().takeUnless { strict })?.address
    }

    fun current(strict: Boolean = false): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { face -> face.inetAddresses.toList().map { Candidate(face.name, it) } }
    }.getOrNull()?.let { pick(it, strict) }

    private fun order(name: String): Int = when {
        name.startsWith("wlan") -> 0
        name.startsWith("eth") -> 1
        else -> 2
    }
}
