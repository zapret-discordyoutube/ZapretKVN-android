package io.github.zapretkvn.android.tailnet

import io.github.zapretkvn.android.config.TailscaleOverlay
import io.nekohasekai.libbox.TailscaleEndpointStatus
import io.nekohasekai.libbox.TailscaleEndpointStatusIterator
import io.nekohasekai.libbox.TailscalePeer

/** The core's answer about our node as [TailnetState]; null: the answer is about something else. */
internal object TailnetStatusReader {
    fun read(endpoints: TailscaleEndpointStatusIterator): TailnetState? {
        while (endpoints.hasNext()) {
            val status = endpoints.next()
            if (status.endpointTag == TailscaleOverlay.TAG) return of(status)
        }
        return null
    }

    private fun of(status: TailscaleEndpointStatus): TailnetState {
        val phase = TailnetState.phaseOf(status.backendState)
        val devices = buildList {
            val groups = status.userGroups()
            while (groups.hasNext()) {
                val peers = groups.next().peers()
                while (peers.hasNext()) add(peers.next().let { TailnetDevice(nameOf(it), addressOf(it), it.online) })
            }
        }
        return TailnetState(
            phase = phase,
            loginUrl = status.authURL.takeIf { phase == TailnetPhase.NeedsLogin && it.isNotBlank() },
            network = status.networkName.orEmpty(),
            selfName = status.self?.let(::nameOf).orEmpty(),
            selfAddress = status.self?.let(::addressOf).orEmpty(),
            devices = devices.sortedWith(compareByDescending<TailnetDevice> { it.online }.thenBy { it.name }),
        )
    }

    private fun nameOf(peer: TailscalePeer): String = peer.dnsName.orEmpty().trimEnd('.').ifEmpty { peer.hostName.orEmpty() }

    private fun addressOf(peer: TailscalePeer): String {
        val all = buildList { val addresses = peer.tailscaleIPs(); while (addresses.hasNext()) add(addresses.next()) }
        return all.firstOrNull { ':' !in it } ?: all.firstOrNull().orEmpty()
    }
}
