package io.github.zapretkvn.android.network.probes

import io.github.zapretkvn.android.vpn.RuntimeOutboundItem
import kotlin.random.Random

/**
 * How the mass check («Проверить все», a country, search results) walks the servers (owner 2026-12-19: «сделай пинг серверов
 * параллельным», «быстрее»). Until 0.6.119 the core walked one server at a time with a 10-20 s gap (patch 0002), so 158
 * servers took 42 minutes. Now the app starts [IN_FLIGHT] checks at once, each a one-server request to the core (a one-server
 * request has no gap in the core), the first release of the idea ran 4 (the number Windows uses for checks inside a tunnel), measured then raised to 8.
 *
 * What stays from the rule «checks must not expose the servers» (2026-10-01): the order is random, not the list's; starts are
 * staggered by a random [stagger], never a burst of handshakes in one instant; and two checks never go to the same host at
 * once (a subscription repeats one entry under many names, and an entry limits connections per source address). The 10-minute
 * skip ([MassCheckPolicy]) is unchanged; silent servers never end a round (owner 2026-12-25). Pure rules, the coordinator only executes them.
 */
internal object ParallelProbePlan {
    /**
     * Checks in flight at the same time. 0.6.120 ran 4 (about 1 server per second on the Pixel: 159 NaiveProxy servers in 2 min 20 s,
     * 389 of 580 VLESS in 445 s, a check lasts 3.5-4.5 s); 8 roughly doubles that. Every check goes to a different host, so no entry
     * ever sees more than one of them.
     */
    const val IN_FLIGHT = 8

    const val STAGGER_MIN_MILLIS = 150L
    const val STAGGER_MAX_MILLIS = 450L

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

    /**
     * How long results are gathered before one publish to the screen. Every publish copies the whole group (584 rows in the field), rebuilds the
     * list model and recomposes it; the 584-server check of 2026-12-20 showed the main thread at 50 s of CPU, the largest share, for results that
     * arrive about 1.4 a second. A small group keeps the quick 200 ms; a large one publishes every 4 ms per server of the run, up to 2 s
     * (584 servers: every 2 s, three times fewer rebuilds, the «Проверено N из M» line still moves).
     */
    fun publishWindowMillis(total: Int): Long = (total * 4L).coerceIn(200L, 2_000L)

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
