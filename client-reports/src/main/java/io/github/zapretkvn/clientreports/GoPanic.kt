package io.github.zapretkvn.clientreports

/** One frame of a Go stack: `cronet-go.urlResponse.close`, and where in the source. */
data class GoFrame(val function: String, val source: String, val ownCode: Boolean)

/**
 * Why the core ended the whole app: the text the Go runtime writes before it aborts the process (the core keeps it in
 * `crash_reports/<time>/go.log`). The tombstone of such an end names only `runtime.raise`, the place where the process is ended, one for every
 * cause there is (4 of 5 installs of 2026-12-26). Taken are the first line, with addresses, names and numbers replaced, and the functions of the
 * goroutine that fell: never an argument, a value or another goroutine.
 */
data class GoPanic(val title: String, val frames: List<GoFrame>, val beforeUpdate: Boolean = false) {
    /** A text left by the version before the update is another signature: it says nothing about the version that sends it. */
    val text: String get() = if (beforeUpdate) "crash:go before the update: $title" else "crash:go $title"

    /** The modules' own functions first of all: `sync.WaitGroup.Add` on top says nothing about whose mistake it is. */
    val where: List<String>
        get() = (frames.filter(GoFrame::ownCode).ifEmpty { frames }).mapNotNull { AppErrors.frame(it.function, 0) }.distinct().take(AppErrors.MAX_FRAMES)

    val sample: String get() = text + ": " + frames.joinToString(" < ") { it.function + if (it.source.isEmpty()) "" else " " + it.source }

    companion object {
        const val MAX_CHARS = 512 * 1024
        private const val MAX_FRAMES = 12
        private val HEAD = Regex("^(?:panic: |fatal error: |SIG[A-Z]+: ).+")
        private val SOURCE = Regex("^\\t(?:.*/)?([^/]+:\\d+)(?: \\+0x[0-9a-f]+)?.*$")
        private val POINTER = Regex("\\.\\(\\*?([A-Za-z0-9_\\[\\].]+)\\)\\.")

        /** null = the core did not write why (an empty file: it did not end this way). */
        fun parse(log: String): GoPanic? {
            val lines = log.take(MAX_CHARS).lines()
            val head = lines.indexOfFirst(HEAD::matches)
            if (head < 0) return null
            val start = (head until lines.size).firstOrNull { lines[it].startsWith("goroutine ") } ?: return GoPanic(title(lines[head]), emptyList())
            val frames = ArrayList<GoFrame>()
            var index = start + 1
            while (index < lines.size && frames.size < MAX_FRAMES) {
                val line = lines[index++]
                if (line.isBlank()) break
                if (line.startsWith("\t")) continue
                val source = lines.getOrNull(index)?.let(SOURCE::matchEntire)?.groupValues?.get(1).orEmpty()
                frame(line, source)?.let(frames::add)
            }
            return GoPanic(title(lines[head]), frames)
        }

        private fun title(line: String) = ErrorSignatures.normalize(line).take(200)

        /** `github.com/x/cronet-go.(*urlResponse).close(0x17…, {0x73…})` without the path of the module and without the arguments. */
        private fun frame(line: String, source: String): GoFrame? {
            val full = line.removePrefix("created by ").substringBefore(" in goroutine ")
            val name = POINTER.replace(full.substringAfterLast('/').let { tail -> if (tail.startsWith("(")) full else tail }, ".$1.")
                .substringBefore('(').trim()
            if (name.isEmpty() || name == "panic" || name.startsWith("runtime.")) return null
            return GoFrame(name, source, ownCode = '/' in full.substringBefore('('))
        }
    }
}
