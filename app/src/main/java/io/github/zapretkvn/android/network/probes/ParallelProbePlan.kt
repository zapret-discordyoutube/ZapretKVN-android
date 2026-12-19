package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import kotlin.random.Random

/**
 * How the mass check («Проверить все», a country, search results) walks the servers (owner 2026-12-19: «сделай пинг серверов
 * параллельным», «быстрее»). Until 0.6.119 the core walked one server at a time with a 10-20 s gap (patch 0002), so 158
 * servers took 42 minutes. Now the app starts [IN_FLIGHT] checks at once, each a one-server request to the core (a one-server
 * request has no gap in the core), the same number Windows uses for its checks inside a tunnel (PingService TunnelParallel).
 *
 * What stays from the rule «checks must not expose the servers» (2026-10-01): the order is random, not the list's; starts are
 * staggered by a random [stagger], never a burst of handshakes in one instant; and two checks never go to the same host at
 * once (a subscription repeats one entry under many names, and an entry limits connections per source address). The 10-minute
 * skip and the stop after a silent streak ([MassCheckPolicy]) are unchanged. Pure rules, the coordinator only executes them.
 */
internal object ParallelProbePlan {
    /** Checks in flight at the same time. */
    const val IN_FLIGHT = 4

    const val STAGGER_MIN_MILLIS = 250L
    const val STAGGER_MAX_MILLIS = 750L

    /** The servers in a random order. */
    fun order(items: List<RuntimeOutboundItem>, random: Random): List<RuntimeOutboundItem> = items.shuffled(random)

    /** Pause before the next start: random within [STAGGER_MIN_MILLIS]..[STAGGER_MAX_MILLIS], no steady rhythm. */
    fun stagger(random: Random): Long = random.nextLong(STAGGER_MIN_MILLIS, STAGGER_MAX_MILLIS + 1)

    /**
     * Index in [queue] of the first server that may start now: its host has no check in flight. A server without a known
     * endpoint never waits. -1: every waiting server shares a host with a running check.
     */
    fun nextStartable(queue: List<RuntimeOutboundItem>, busyHosts: Set<String>): Int =
        queue.indexOfFirst { item -> hostOf(item.endpoint)?.let { it !in busyHosts } ?: true }

    /** The host of `host:port`, `[v6]:port` or a bare host, lower case; null when there is none. */
    fun hostOf(endpoint: String?): String? {
        val value = endpoint?.trim().orEmpty()
        if (value.isEmpty()) return null
        val host = when {
            value.startsWith("[") -> value.substringAfter('[').substringBefore(']')
            value.count { it == ':' } == 1 -> value.substringBefore(':')
            else -> value
        }
        return host.lowercase().takeIf { it.isNotEmpty() }
    }
}
