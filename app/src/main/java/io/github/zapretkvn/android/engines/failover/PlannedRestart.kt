package io.github.zapretkvn.android.engines.failover

/**
 * The entry of a line is going to restart (`state` = {"word":"reboot","at":unix seconds} of a line in `zapret-server-ids`, agreed 2026-12-31).
 * The owner: a machine goes down only after people were led away, also the person who chose the line by hand. Between ten and five minutes
 * before it (every app at its own moment, so that one entry is not emptied in one second) new connections go to a spare line that answered a
 * check, the open ones live on where they are. The choice of the person is kept: the way back opens half an hour after the restart. The same
 * rules as Windows `PlannedRestart`.
 */
internal object PlannedRestart {
    const val EARLIEST_LEAD_MILLIS = 10L * 60 * 1000
    const val LATEST_LEAD_MILLIS = 5L * 60 * 1000
    const val STAY_MILLIS = 30L * 60 * 1000
    const val AHEAD_MILLIS = 60L * 60 * 1000

    /** Set once by the app container: when the entry of this server tag restarts, epoch millis; null = not planned. */
    @Volatile
    var source: (String) -> Long? = { null }

    fun of(tag: String): Long? = runCatching { source(tag) }.getOrNull()

    /** Time to go. [spread] 0..1 is the own moment of this app. */
    fun leaveNow(at: Long?, now: Long, spread: Double): Boolean =
        at != null && now < at + STAY_MILLIS &&
            now >= at - LATEST_LEAD_MILLIS - ((EARLIEST_LEAD_MILLIS - LATEST_LEAD_MILLIS) * spread.coerceIn(0.0, 1.0)).toLong()

    /** Not a place to go to: it restarts within the hour or has just restarted. */
    fun noSpare(at: Long?, now: Long): Boolean = at != null && now >= at - AHEAD_MILLIS && now < at + STAY_MILLIS

    /** When the way back to the line is open again; null = nothing is in the way. */
    fun closedUntil(at: Long?, now: Long): Long? = if (at != null && now >= at - EARLIEST_LEAD_MILLIS && now < at + STAY_MILLIS) at + STAY_MILLIS else null
}
