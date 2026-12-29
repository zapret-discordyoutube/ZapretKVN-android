package io.github.zapretkvn.outage

/**
 * The exit of a line loses part of the new connections while the tunnel and what is open live on (an exit of 2026-12-29, attacks of five minutes every
 * 20-60: YouTube, 1.1.1.1 and 8.8.8.8 did not answer at all, 9.9.9.9 always did). [SilentLine] misses it: something new IS answered. An answer of the
 * DNS says nothing about the exit, a resolver of the server itself may give it.
 *
 * The sign: of the connections opened in the last [WINDOW_MILLIS] at least [UNANSWERED_MIN] to [SITES_MIN] different sites never got a byte, and they are
 * [SHARE] or more of those that can be judged. Replayed on 28 hours with the screen on (one phone, 22-30 November 2026): 7 alarms in a week, 4 of them
 * went on in the next minute, 1 had passed, 2 cannot be told. So an alarm only starts a check of its own: three sites asked at once through the line,
 * and the line is sick when two of them say nothing.
 *
 * Pure, the same snapshots as [SilentLine]. Not thread-safe.
 */
class SickExit {
    private val recent = LinkedHashMap<String, SilentLine.Flow>()
    private var lastAt = 0L
    private var alarmAt = 0L

    fun reset() {
        recent.clear()
        lastAt = 0L
    }

    fun observe(flows: List<SilentLine.Flow>, now: Long): SilentLine.Alarm? {
        if (now < lastAt || now - lastAt > SilentLine.MAX_GAP_MILLIS) reset()
        lastAt = now
        flows.forEach { recent[it.id] = it }
        recent.values.removeAll { now - it.createdAt > WINDOW_MILLIS }
        if (alarmAt != 0L && now - alarmAt in 0 until COOLDOWN_MILLIS) return null
        val waiting = recent.values.filter { it.downlink == 0L && it.uplink > 0 && (if (it.closedAt == 0L) now else it.closedAt) - it.createdAt >= SilentLine.WAIT_MILLIS }
        val answered = recent.values.count { it.downlink > 0 }
        val sites = waiting.distinctBy { siteOf(it.destination) }.size
        if (waiting.size < UNANSWERED_MIN || sites < SITES_MIN || waiting.size < SHARE * (waiting.size + answered)) return null
        alarmAt = now
        return SilentLine.Alarm(waiting.map { it.id }, sites, now - waiting.minOf { it.createdAt }, lineCarries = true)
    }

    companion object {
        /** False turns the rule off as a whole. */
        const val ENABLED = true
        const val WINDOW_MILLIS = 30_000L
        const val COOLDOWN_MILLIS = 10 * 60_000L
        const val UNANSWERED_MIN = 5
        const val SITES_MIN = 3
        const val SHARE = 0.6

        /** Attacks come back after 20-60 minutes: the lines of this exit are out for an hour. */
        const val OUT_MILLIS = 60 * 60_000L

        /** `i.ytimg.com:443` -> `ytimg.com`, `142.250.1.5:443` -> `142.250.1`: ten names of one site are one site. */
        fun siteOf(destination: String): String {
            val host = if (destination.count { it == ':' } == 1) destination.substringBefore(':') else destination
            val labels = host.trim('[', ']', '.').split('.')
            return if (labels.size == 4 && labels.all { label -> label.isNotEmpty() && label.all(Char::isDigit) }) labels.take(3).joinToString(".") else labels.takeLast(2).joinToString(".").lowercase()
        }
    }
}
