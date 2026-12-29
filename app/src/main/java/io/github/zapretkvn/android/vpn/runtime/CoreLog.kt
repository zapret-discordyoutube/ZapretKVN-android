package io.github.zapretkvn.android.vpn.runtime

import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.HostLogHandler
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** One line of the core's log: its level (0 panic … 7 trace), the moment it was written and its text. */
internal class CoreLine(val level: Int, val epochMillis: Long, val message: String) {
    companion object {
        /** What the core gives with one call (`daemon.HostLog`): "<level> <unix ms> <text>" per line, "\n" and "\\" of a text are escaped. */
        fun parse(text: String): List<CoreLine> {
            if (text.isEmpty()) return emptyList()
            val lines = ArrayList<CoreLine>(text.length / 120 + 1)
            var from = 0
            while (from < text.length) {
                val end = text.indexOf('\n', from).let { if (it < 0) text.length else it }
                val first = text.indexOf(' ', from)
                val second = if (first in from until end) text.indexOf(' ', first + 1) else -1
                if (second in first + 1 until end) {
                    val level = text.substring(from, first).toIntOrNull()
                    val at = text.substring(first + 1, second).toLongOrNull()
                    if (level != null && at != null) lines += CoreLine(level, at, unescape(text.substring(second + 1, end)))
                }
                from = end + 1
            }
            return lines
        }

        private fun unescape(text: String): String {
            if ('\\' !in text) return text
            val out = StringBuilder(text.length)
            var index = 0
            while (index < text.length) {
                val char = text[index++]
                if (char == '\\' && index < text.length) out.append(if (text[index++] == 'n') '\n' else '\\') else out.append(char)
            }
            return out.toString()
        }
    }
}

/**
 * The log of the core comes in batches, by a direct call. The core tells at once only of a line that has to be acted on (a warning, an error, the
 * answer of a WireGuard server); the rest waits in it until somebody looks: with the screen on that is the sampling of the flows. Up to 0.7.41 every
 * line was a gRPC message and a call into Java, a quarter of the CPU of the program with the screen off.
 */
internal class CoreLogPump(private val core: CommandServer, private val accept: (List<CoreLine>) -> Unit) : AutoCloseable {
    private val thread = Executors.newSingleThreadExecutor { task -> Thread(task, "core-log").apply { isDaemon = true } }

    init {
        core.openHostLog(object : HostLogHandler {
            override fun logReady() {
                try {
                    thread.execute(::drain)
                } catch (_: RejectedExecutionException) {
                    // The session is closing: close() has taken the last lines itself.
                }
            }
        })
    }

    /** Fewer calls with the screen off; [eager]: the journal is open on the screen, every line is worth a call. */
    fun pace(screenOn: Boolean, eager: Boolean) = core.paceHostLog(if (screenOn) SCREEN_ON_GAP_MILLIS else SCREEN_OFF_GAP_MILLIS, eager)

    @Synchronized
    fun drain() {
        val lines = CoreLine.parse(runCatching { core.takeHostLog() }.getOrDefault(""))
        if (lines.isNotEmpty()) accept(lines)
    }

    override fun close() {
        drain()
        runCatching { core.closeHostLog() }
        thread.shutdown()
    }

    private companion object {
        const val SCREEN_ON_GAP_MILLIS = 250L
        const val SCREEN_OFF_GAP_MILLIS = 10_000L
    }
}

/** What the program does with the lines: raw messages are classified in memory only. */
internal class CoreLogLines(
    private val generation: Long,
    private val onLogs: (Long, List<String>) -> Unit,
    private val onEntry: (CoreLine) -> Unit,
    /** The same lines feed the journal of the diagnostics page while it is open. */
    private val diagnostics: DiagnosticLogTap? = null,
) {
    fun accept(lines: List<CoreLine>) {
        val batch = diagnostics?.newBatch()
        lines.chunked(CoreSession.MAX_FAILURE_LOG_BATCH_LINES) { part ->
            for (line in part) {
                batch?.add(line.level, line.message)
                onEntry(line)
            }
            onLogs(generation, part.map(CoreLine::message))
        }
        if (batch != null) diagnostics?.publish(batch)
    }
}
