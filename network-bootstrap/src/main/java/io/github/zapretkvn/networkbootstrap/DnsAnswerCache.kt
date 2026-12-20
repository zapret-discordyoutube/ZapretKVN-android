package io.github.zapretkvn.networkbootstrap

/**
 * DoH answers for the names of the group's servers, kept for a few minutes (2026-12-20; «name exists, no such record» added 2026-12-21).
 *
 * The core asks the app's DNS transport for a server name every time its own cache (60 s, the answer's TTL) lapses, and a mass check
 * of hundreds of servers (several names per machine, each check a new dial) asks again and again; every question is a Chromium
 * HTTPS request to a public DoH resolver. A name of a VPN server moves rarely, so the answer is reused for [ttlMillis]. A positive
 * answer is kept, and so is a genuine «the name has no such record» (rcode 0, no answers, the zone's SOA in the authority section):
 * most servers have no AAAA record, and the phone's 584-server check of 2026-12-20 asked those again every time (about 2100 DoH
 * requests for 584 names, 29 s of Chromium network-thread CPU). «No such name» and a failure are asked again at once. The cached
 * message gets the asker's transaction id.
 *
 * Counters tell the field (and the runtime log) how much of the traffic the cache took: [hits] and [misses].
 */
class DnsAnswerCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private class Entry(val answer: ByteArray, val expiresAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
    }

    @Volatile var hits = 0L; private set
    @Volatile var misses = 0L; private set

    /** The cached answer for this question with the question's own id, or null (and a miss is counted). */
    fun get(question: ByteArray, nowMillis: Long): ByteArray? {
        val key = keyOf(question)
        val found = key?.let {
            synchronized(entries) {
                val entry = entries[it]
                if (entry != null && entry.expiresAt <= nowMillis) { entries.remove(it); null } else entry
            }
        }
        if (found == null) { misses++; return null }
        hits++
        return found.answer.copyOf().also { it[0] = question[0]; it[1] = question[1] }
    }

    /** Remembers a positive answer (rcode 0 with at least one record) or a genuine NODATA (rcode 0, no records, SOA present) to this question. */
    fun put(question: ByteArray, answer: ByteArray, nowMillis: Long) {
        if (DnsWire.rcode(answer) != 0) return
        if (DnsWire.answerCount(answer) < 1 && DnsWire.authorityCount(answer) < 1) return
        val key = keyOf(question) ?: return
        synchronized(entries) { entries[key] = Entry(answer.copyOf(), nowMillis + ttlMillis) }
    }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }

    fun size(): Int = synchronized(entries) { entries.size }

    private fun keyOf(question: ByteArray): String? {
        val name = DnsWire.questionName(question) ?: return null
        val type = DnsWire.questionType(question) ?: return null
        return "$name/$type"
    }

    companion object {
        /** The one cache of the process; the group's names change with [ServerNameRegistry.replace], which empties it. */
        val shared = DnsAnswerCache()

        const val DEFAULT_TTL_MILLIS = 300_000L
        const val DEFAULT_MAX_ENTRIES = 2048
    }
}
