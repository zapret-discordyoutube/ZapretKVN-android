package io.github.zapretkvn.outage

/** What an attempt of THIS device said about a line. */
enum class LineSign {
    /** Traffic really went through it: a verified connection, a check that was answered. */
    Worked,

    /** A whole connection attempt failed because of the line. */
    ConnectFailed,

    /** A check of the line got no answer. */
    NoAnswer,
}

/**
 * Which lines do not connect from this device (owner 2026-12-22: the client puts the red mark itself, by its own attempts and
 * checks, never by an opinion of the service). Pure rules: no clock, no network, no file. The first success takes the mark away;
 * what was learned in another network does not count; and a line is never blamed for a dead internet: a failure counts only when
 * something else worked within two minutes of it, before or after. The Windows twin is `Kvn.Outage.LineMarks`; both are held to
 * the "marks" of shared/outage-cases.json. Not thread-safe: the owner locks.
 */
class LineMarks {
    data class Saved(val line: String, val weight: Int, val at: Long)

    private class Entry(var weight: Int = 0, var at: Long = 0, var waiting: Int = 0, var waitingAt: Long = 0)

    private val lines = LinkedHashMap<String, Entry>()
    private var proof: Long? = null

    /** The network the marks belong to; empty = not known yet. */
    var network: String = ""
        private set

    /**
     * Another network: everything learned in the last one is forgotten. True when the network really changed. An empty name is a
     * failed reading, not a change.
     */
    fun onNetwork(name: String): Boolean {
        if (name.isEmpty() || name == network) return false
        val first = network.isEmpty()
        network = name
        if (first) return false
        lines.clear()
        proof = null
        return true
    }

    fun note(line: String, sign: LineSign, now: Long) {
        if (sign == LineSign.Worked) {
            lines.remove(line)
            networkWorks(now)
            return
        }
        val entry = lines.getOrPut(line, ::Entry)
        val weight = if (sign == LineSign.ConnectFailed) MARK_AT else 1
        val proved = proof
        if (proved != null && now - proved <= PROOF_WINDOW_MILLIS) {
            entry.count(weight, now)
        } else {
            entry.waiting = maxOf(entry.waiting, weight)
            entry.waitingAt = now
        }
    }

    /**
     * The internet of this device works (any line answered, a site past the tunnel opened): the failures that waited for this
     * count now, older ones are dropped.
     */
    fun networkWorks(now: Long) {
        proof = now
        val each = lines.values.iterator()
        while (each.hasNext()) {
            val entry = each.next()
            if (entry.waiting > 0 && now - entry.waitingAt <= PROOF_WINDOW_MILLIS) entry.count(entry.waiting, entry.waitingAt)
            entry.waiting = 0
            if (entry.weight == 0) each.remove()
        }
    }

    private fun Entry.count(more: Int, time: Long) {
        if (time - at > KEEP_MILLIS) weight = 0
        weight = minOf(MARK_AT, weight + more)
        at = time
    }

    /** When the last failure of a marked line was; null = not marked. */
    fun markedSince(line: String, now: Long): Long? =
        lines[line]?.takeIf { it.weight >= MARK_AT && now - it.at <= KEEP_MILLIS }?.at

    fun save(now: Long): List<Saved> =
        lines.filterValues { it.weight > 0 && now - it.at <= KEEP_MILLIS }.map { (line, entry) -> Saved(line, entry.weight, entry.at) }

    fun load(network: String, saved: List<Saved>) {
        this.network = network
        proof = null
        lines.clear()
        saved.filter { it.weight > 0 }.forEach { lines[it.line] = Entry(minOf(MARK_AT, it.weight), it.at) }
    }

    companion object {
        /** One failed connection or two unanswered checks: a single lost check is no verdict. */
        const val MARK_AT = 2
        const val PROOF_WINDOW_MILLIS = 2 * 60_000L

        /** A mark nobody has checked again for a day is no longer news: automatic choice may try the line. */
        const val KEEP_MILLIS = 24 * 60 * 60_000L
    }
}
