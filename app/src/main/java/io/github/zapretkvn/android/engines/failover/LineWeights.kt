package io.github.zapretkvn.android.engines.failover

import kotlin.math.ln
import kotlin.random.Random

/**
 * How much of the load the service wants on each of its lines (vpnbot 2026-12-25): an integer 0..100 in the line's entry of
 * `zapret-server-ids`. A quick latency check answers fast on an entry whose channel is full, so the choice by latency alone led
 * people exactly there. 0 = never taken by the app while another line works; among lines with a weight the choice is random in
 * proportion to it, so that all apps do not move to one entry at once; a line without the field is chosen as before. The choice
 * of the person is never touched. The same rules as Windows `LineWeights`.
 */
internal object LineWeights {
    /** Set once by the app container: the weight of a server tag, null = the service said nothing. */
    @Volatile
    var source: (String) -> Int? = { null }

    fun of(tag: String): Int? = runCatching { source(tag) }.getOrNull()
}

/** One draw over the candidates of one choice: keys for a comparator, smaller = earlier. */
internal class LineDraw(targets: Iterable<FailoverTarget>, random: () -> Double = { Random.nextDouble() }) {
    private val keys: Map<String, Double>

    init {
        val list = targets.toList()
        // Efraimidis–Spirakis: sorting by -ln(u)/w gives every line the first place with a chance of w / sum of w.
        keys = if (list.none { (it.weight ?: 0) > 0 }) emptyMap() else list.associate { target ->
            val weight = target.weight ?: ORDINARY
            target.id to if (weight <= 0) Double.MAX_VALUE else -ln(random().coerceIn(1e-12, 1.0)) / weight
        }
    }

    fun full(target: FailoverTarget): Boolean = target.weight == 0

    /** 0 for everybody while no line has a weight above 0: the older rules decide. */
    fun key(target: FailoverTarget): Double = keys[target.id] ?: 0.0

    private companion object {
        /** A line without the field beside lines with one. */
        const val ORDINARY = 100
    }
}
