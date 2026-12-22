package io.github.zapretkvn.clientreports

/**
 * The journal made smaller for an upload without losing what happened (the same as JournalCompactor.cs of the Windows app): a line that
 * repeats one of the last [RECENT] different lines within a minute, with only numbers, addresses or names changed, is folded into it, and the
 * kept line ends with «×N (по HH:mm:ss)». Order and the minute of every event stay. Lines are `yyyy-MM-dd HH:mm:ss.SSS LEVEL source text`.
 */
object JournalCompactor {
    const val RECENT = 16
    const val WITHIN_SECONDS = 60
    private val stamp = Regex("""^(\d{4}-\d{2}-\d{2}) (\d{2}):(\d{2}):(\d{2})\.\d{3} """)

    private class Head(val line: String, val key: String, val day: String, val at: Int) {
        var count = 1
        var last = at
    }

    /** What a line says without its time and its changing parts. */
    fun key(line: String): String = ErrorSignatures.normalize(stamp.replaceFirst(line, ""))

    fun compact(lines: List<String>): List<String> {
        val kept = ArrayList<Head>(lines.size / 3 + 16)
        val recent = ArrayDeque<Head>()
        for (line in lines) {
            val time = stamp.find(line)
            val key = key(line)
            if (time == null || key.isEmpty()) {
                kept += Head(line, "", "", -1)
                continue
            }
            val (day, hours, minutes, seconds) = time.destructured
            val at = hours.toInt() * 3600 + minutes.toInt() * 60 + seconds.toInt()
            val same = recent.firstOrNull { it.key == key && it.day == day && at - it.at in 0..WITHIN_SECONDS }
            if (same != null) {
                same.count++
                same.last = at
                continue
            }
            val head = Head(line, key, day, at)
            kept += head
            recent.addLast(head)
            if (recent.size > RECENT) recent.removeFirst()
        }
        return kept.map { if (it.count > 1) "${it.line} ×${it.count} (по %02d:%02d:%02d)".format(it.last / 3600, it.last / 60 % 60, it.last % 60) else it.line }
    }
}
