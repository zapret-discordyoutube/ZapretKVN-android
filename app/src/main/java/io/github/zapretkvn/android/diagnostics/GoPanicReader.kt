package io.github.zapretkvn.android.diagnostics

import io.github.zapretkvn.clientreports.GoPanic
import java.io.File

/** Why the core ended an earlier run, in its own words, and when. */
class GoPanicRecord(val atMillis: Long, val panic: GoPanic)

/**
 * The core (libbox) keeps the text of its fatal end in its working folder: `CrashReport-.log` of the last run, moved to
 * `crash_reports/<time>/go.log` when the core is set up again. Nobody read it until 0.7.29.
 */
object GoPanicReader {
    /**
     * The newest text of an earlier run, taken once, whenever it was: what older versions left is told too ([updatedAtMillis] = when this version
     * came). A text with something in it is always of an earlier run, this one is alive. The folder is emptied, because the core puts a copy of its configuration, with the keys of the
     * servers, beside every text and never removes it.
     */
    fun take(coreFolder: File, updatedAtMillis: Long = 0): GoPanicRecord? {
        val kept = File(coreFolder, "crash_reports").listFiles().orEmpty().filter(File::isDirectory)
        val texts = kept.map { File(it, "go.log") } + listOf("CrashReport-.log", "CrashReport-.log.old").map { File(coreFolder, it) }
        val newest = texts.filter { it.length() > 0 }.maxByOrNull(File::lastModified)
        val record = newest?.let { file ->
            val text = file.reader().use { reader ->
                val buffer = CharArray(GoPanic.MAX_CHARS)
                var length = 0
                while (length < buffer.size) {
                    val read = reader.read(buffer, length, buffer.size - length)
                    if (read < 0) break
                    length += read
                }
                String(buffer, 0, length)
            }
            val at = crashedAt(file)
            GoPanic.parse(text)?.let { GoPanicRecord(at, it.copy(beforeUpdate = at < updatedAtMillis)) }
        }
        texts.filter { it.length() > 0 }.forEach(File::delete)
        kept.forEach(File::deleteRecursively)
        return record
    }

    /** A moved text has the time of the move; the time of the crash is the name of its folder (UTC). */
    private fun crashedAt(file: File): Long = runCatching {
        val name = checkNotNull(file.parentFile).name.take(19)
        java.time.LocalDateTime.parse(name.take(10) + "T" + name.drop(11).replace('-', ':')).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
    }.getOrDefault(file.lastModified())
}
