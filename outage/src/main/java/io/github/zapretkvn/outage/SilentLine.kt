package io.github.zapretkvn.outage

/**
 * The line does not answer while the programs only wait. Two cases of 2026-12-27 (one NaiveProxy line, half an hour apart), both missed by a rule
 * that asks for growing upload:
 *
 * 1. Nothing comes for anybody. A browser sent its requests once and waited, so nothing went up either and the line looked quiet. The sign:
 *    [WAITING_MIN] connections, or connections to [DESTINATIONS_MIN] sites, sent their first request and never got a byte, and in the same
 *    time not a byte came down at all.
 * 2. An old download still comes, slowly, and no new request is answered. The sign: [NEW_MIN] new connections to [DESTINATIONS_MIN] sites or more
 *    never got a byte, and no connection opened since the first of them did ([Alarm.lineCarries]).
 *
 * The first answer of a site is the TLS greeting, it takes a fraction of a second; a connection that has already been answered and waits (a push channel,
 * a long request) counts in neither. Replayed on 166 hours of real journals: 1.2 and 0.6 alarms an hour, and in a quarter of them the line came back by
 * itself within seconds. So an alarm only starts a check, and what follows must not hurt a line that is merely slow.
 *
 * Pure: the caller gives the connections of ONE line from the snapshot it takes anyway (a closed one once), and the time. Not thread-safe.
 */
class SilentLine(
    private val waitMillis: Long = WAIT_MILLIS,
    private val cooldownMillis: Long = COOLDOWN_MILLIS,
) {
    /** One TCP connection through the line. [closedAt] = 0 while it is open. */
    data class Flow(val id: String, val destination: String, val createdAt: Long, val closedAt: Long, val uplink: Long, val downlink: Long)

    /** [waiting]: ids of the connections without an answer. [lineCarries]: something else still comes through the line. */
    data class Alarm(val waiting: List<String>, val destinations: Int, val silentForMillis: Long, val lineCarries: Boolean)

    private val seen = HashMap<String, Long>()

    /** Opened in the last [NEW_MILLIS], also those that are closed by now. */
    private val recent = LinkedHashMap<String, Flow>()
    private var lastAt = 0L
    private var lastDownAt = 0L
    private var alarmAt = 0L

    /** When the newest connection that got an answer was opened: whether anything new is answered after an alarm ([LineVerdict]). */
    @Volatile var newestAnsweredAt = 0L
        private set

    /** Another line, another network, the screen was off: what was seen says nothing any more. The pause between alarms stays. */
    fun reset() {
        seen.clear()
        recent.clear()
        lastAt = 0L
    }

    fun observe(flows: List<Flow>, now: Long): Alarm? {
        if (now < lastAt || now - lastAt > MAX_GAP_MILLIS) reset()
        val first = lastAt == 0L
        val previousAt = lastAt
        lastAt = now
        val came = flows.sumOf { (it.downlink - (seen[it.id] ?: 0L)).coerceAtLeast(0L) }
        seen.clear()
        flows.forEach { if (it.closedAt == 0L) seen[it.id] = it.downlink }
        if (first || came >= NOISE_BYTES) lastDownAt = now
        flows.forEach {
            recent[it.id] = it
            if (it.downlink > 0 && it.createdAt > newestAnsweredAt) newestAnsweredAt = it.createdAt
        }
        recent.values.removeAll { now - it.createdAt > NEW_MILLIS }
        if (first || (alarmAt != 0L && now - alarmAt in 0 until cooldownMillis)) return null
        return (nothingComes(flows, previousAt, now) ?: nothingNewIsAnswered(now))?.also { alarmAt = now }
    }

    private fun nothingComes(flows: List<Flow>, previousAt: Long, now: Long): Alarm? {
        val silentFor = now - lastDownAt
        if (silentFor < waitMillis) return null
        val waiting = flows.filter { it.unanswered(now) && (it.closedAt == 0L || it.closedAt > previousAt) }
        val destinations = waiting.distinctBy { it.destination }.size
        // One site that does not answer is that site's trouble; a page opens several connections to one site at once.
        if (waiting.size < WAITING_MIN && destinations < DESTINATIONS_MIN) return null
        return Alarm(waiting.map { it.id }, destinations, silentFor, lineCarries = false)
    }

    private fun nothingNewIsAnswered(now: Long): Alarm? {
        val waiting = recent.values.filter { it.unanswered(now) }
        val destinations = waiting.distinctBy { it.destination }.size
        if (waiting.size < NEW_MIN || destinations < DESTINATIONS_MIN) return null
        val since = waiting.minOf { it.createdAt }
        if (recent.values.any { it.downlink > 0 && it.createdAt >= since }) return null
        return Alarm(waiting.map { it.id }, destinations, now - since, lineCarries = true)
    }

    private fun Flow.unanswered(now: Long): Boolean =
        downlink == 0L && uplink > 0 && (if (closedAt == 0L) now else closedAt) - createdAt >= waitMillis

    companion object {
        /** Five seconds; a snapshot «every 5 s» also comes after 4994 ms. */
        const val WAIT_MILLIS = 4_750L
        const val COOLDOWN_MILLIS = 60_000L

        /** Snapshots come every 1.5-5 s; a longer gap is a dark screen or a sleeping phone. */
        const val MAX_GAP_MILLIS = 12_000L
        const val WAITING_MIN = 3
        const val NEW_MIN = 4
        const val NEW_MILLIS = 20_000L
        const val DESTINATIONS_MIN = 2

        /** Less than this in one snapshot is a keep-alive, not an answer. */
        const val NOISE_BYTES = 512L
    }
}
