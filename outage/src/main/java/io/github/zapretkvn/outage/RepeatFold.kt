package io.github.zapretkvn.outage

/**
 * The same complaint of a core, again and again, is ONE event for a person: a dead server wrote up to 2700 lines a minute on
 * 2026-12-22 and pushed everything else out of the journal. The first lines of a kind pass, the rest of the minute is counted and
 * told in one line. Two lines are of one kind when they differ only in connection numbers, times, names and addresses. Only
 * complaints: any other line passes untouched. The Windows twin is `Kvn.Outage.RepeatFold`.
 */
class RepeatFold {
    data class Summary(val level: String, val source: String, val text: String)

    /** [write]: whether the line is written; [over]: the counts of the kinds whose minute has ended. */
    data class Verdict(val write: Boolean, val over: List<Summary>)

    private class Seen(var since: Long, val level: String, val source: String) {
        var passed = 0
        var held = 0
        var last = ""
    }

    private val kinds = HashMap<String, Seen>()
    private var nextSweep = Long.MAX_VALUE

    @Synchronized
    fun pass(level: String, source: String, text: String, now: Long): Verdict {
        val over = sweep(now)
        if (!complaint(level, text)) return Verdict(true, over)
        val seen = kinds.getOrPut(kind(source, text)) {
            nextSweep = minOf(nextSweep, now + WINDOW_MILLIS)
            Seen(now, level, source)
        }
        if (seen.passed < PASS_PER_WINDOW) {
            seen.passed++
            return Verdict(true, over)
        }
        seen.held++
        seen.last = text
        return Verdict(false, over)
    }

    private fun sweep(now: Long): List<Summary> {
        if (now < nextSweep) return emptyList()
        val told = ArrayList<Summary>()
        val iterator = kinds.values.iterator()
        nextSweep = Long.MAX_VALUE
        while (iterator.hasNext()) {
            val seen = iterator.next()
            if (now - seen.since >= WINDOW_MILLIS) {
                if (seen.held == 0) {
                    iterator.remove()
                    continue
                }
                // Still going on: the next minute is only counted.
                told += Summary(seen.level, seen.source, "ещё ${seen.held} таких же за минуту: ${seen.last}")
                seen.since = now
                seen.held = 0
            }
            nextSweep = minOf(nextSweep, seen.since + WINDOW_MILLIS)
        }
        return told
    }

    companion object {
        const val PASS_PER_WINDOW = 3
        const val WINDOW_MILLIS = 60_000L
        private const val KIND_CHARS = 400
        private val VARYING = Regex("""[\p{L}\p{N}_-]*[.:\p{N}][\p{L}\p{N}_.:-]*""")

        /** naive is Chromium and writes its errors under its own prefix (":ERROR:net…"), which the journal shows as an ordinary line. */
        fun complaint(level: String, text: String): Boolean =
            level == "ERROR" || level == "WARN" || text.contains(":ERROR:") || text.contains(":WARNING:")

        fun kind(source: String, text: String): String = source + "|" + VARYING.replace(text.take(KIND_CHARS), "#")
    }
}
