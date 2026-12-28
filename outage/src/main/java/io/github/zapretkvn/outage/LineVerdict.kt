package io.github.zapretkvn.outage

/**
 * What a failed check of a running line means. An alarm only starts a check; the line is left, held back and told to the service on this verdict alone.
 *
 * Until 0.7.37 a failed check was the verdict. Two faults (found 2026-12-28 from the reports): the check did not look whether data came through the line
 * meanwhile (a full or lossy line answers a new request late, while a download goes on), and [SilentLine] starts it after 5 s of silence instead of 15 s,
 * so a line that was silent for 13-25 s was called dead. In 166 hours of real journals 43 of 206 alarms were such a pause: the data came back by itself
 * 12-30 s after the alarm. So now:
 *
 * - data that comes proves the line, whatever the check says ([Answer.Carries]), unless the alarm was that nothing NEW is answered beside an old
 *   download: then only a new connection that got an answer proves it (the line is left with its open connections kept, core patch 0054);
 * - an early alarm brings the check forward and not the verdict: the line is asked again until it has been silent for [EARLY_SILENCE_MILLIS]
 *   ([Answer.AskAgain]).
 *
 * Without fresh samples (the screen went off) nothing is known about the data and the checks decide alone. Pure, not thread-safe: the
 * runtime's actor owns it.
 */
class LineVerdict {
    enum class Answer { Carries, AskAgain, Dead }

    private data class Window(val from: Long, val to: Long, val bytes: Long)

    private val windows = ArrayDeque<Window>()
    private var lastAt = NEVER
    private var lastTotal = 0L
    private var lastCameAt = NEVER
    private var checkedFrom = NEVER
    private var checks = 0

    /** Another line, another network, the screen was off. */
    fun reset() {
        windows.clear()
        lastAt = NEVER
        lastCameAt = NEVER
    }

    /** [downlinkTotal]: what came through the proxy since the session began. */
    fun onSample(downlinkTotal: Long, now: Long) {
        if (lastAt != NEVER && (now < lastAt || now - lastAt > SilentLine.MAX_GAP_MILLIS || downlinkTotal < lastTotal)) reset()
        if (lastAt == NEVER) {
            lastCameAt = now
        } else {
            val bytes = downlinkTotal - lastTotal
            if (bytes >= SilentLine.NOISE_BYTES) lastCameAt = now
            windows.addLast(Window(lastAt, now, bytes))
            while (windows.isNotEmpty() && now - windows.first().to > KEEP_MILLIS) windows.removeFirst()
        }
        lastAt = now
        lastTotal = downlinkTotal
    }

    /** An alarm or a complaint of the core: the first check of the line begins. */
    fun checkBegins(now: Long) {
        checkedFrom = now
        checks = 0
    }

    /** [early]: the check was started by [SilentLine]. */
    fun afterFailedCheck(now: Long, early: Boolean): Answer {
        checks += 1
        if (lastAt == NEVER || now - lastAt > SilentLine.MAX_GAP_MILLIS) return if (early && checks < CHECKS_MIN) Answer.AskAgain else Answer.Dead
        // Only windows that began after the check did: what came before it says nothing about now.
        val since = maxOf(checkedFrom, now - RECENT_MILLIS)
        if (windows.filter { it.from >= since }.sumOf { it.bytes } >= CARRIES_BYTES) return Answer.Carries
        val patient = checks < CHECKS_MIN || (now - lastCameAt < EARLY_SILENCE_MILLIS && checks < CHECKS_MAX)
        return if (early && patient) Answer.AskAgain else Answer.Dead
    }

    /**
     * The same after an alarm «an old download goes on and nothing new is answered». [unansweredSince]: when the first of the connections without an
     * answer was opened; [newAnswered]: one that was opened later has got an answer by now.
     */
    fun afterFailedCheckBesideDownload(now: Long, unansweredSince: Long, newAnswered: Boolean): Answer {
        checks += 1
        return when {
            newAnswered -> Answer.Carries
            checks < CHECKS_MIN || now - unansweredSince < EARLY_SILENCE_MILLIS -> Answer.AskAgain
            else -> Answer.Dead
        }
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE
        private const val KEEP_MILLIS = 60_000L

        /** The last ten seconds, with room for one sample that comes late. */
        const val RECENT_MILLIS = 12_000L

        /** The same amount that takes «no connection» off the screen. */
        const val CARRIES_BYTES = 8 * 1024L

        /** What the verdict took before the early alarm (three windows of 5 s and a check of 8-12 s); a pause of 24.7 s that ended by itself is among the pieces of real journals. */
        const val EARLY_SILENCE_MILLIS = 25_000L

        /** The last check has to be a fresh one: a line that came back while a check was failing was left on the emulator. */
        const val CHECKS_MIN = 2

        /** A line that brings a few bytes now and then and answers no check is not asked for ever. */
        const val CHECKS_MAX = 12

        /** Between two checks of one alarm comes the next sample of the traffic (every 1.5-5 s); without samples the wait ends after this. */
        const val SAMPLE_WAIT_MILLIS = 5_000L
    }
}
