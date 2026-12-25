package io.github.zapretkvn.clientreports

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One problem of the person's app: the same error is one entry with a counter ([ErrorSignatures.sig]), whatever changed in its numbers and names. */
data class Problem(
    val sig: String,
    val kind: ProblemKind,
    val source: String,
    val text: String,
    val count: Int,
    val firstMillis: Long,
    val lastMillis: Long,
)

/**
 * Errors and warnings kept apart from the big journal (owner 2026-12-26 «храним отдельно, чтобы сразу видеть»; Windows: `ProblemJournal.cs`):
 * at most [MAX_KEPT] for [MAX_AGE_MILLIS], over restarts. The texts come here already masked. [note] works from any thread and never touches
 * the disk; [save] does, off the main thread.
 */
class ProblemJournal(private val file: File?, private val now: () -> Long = System::currentTimeMillis) {
    private val all = LinkedHashMap<String, Problem>()
    private val urgent = HashMap<String, Long>()
    private val sent = ArrayDeque<Long>()
    private var loaded = file == null
    private var dirty = false

    /**
     * True = it should go to the service at once: an error of this kind has not been sent for a window and the budget of the hour is not
     * spent (an app that fails in a loop must not flood its own connection).
     */
    fun note(kind: ProblemKind, errorKind: String, source: String, text: String, atMillis: Long): Boolean = synchronized(all) {
        val sig = ErrorSignatures.sig(errorKind, source, "", ErrorSignatures.normalize(text), emptyList())
        val said = text.take(MAX_TEXT)
        val known = all[sig]
        all[sig] = known?.copy(
            count = known.count + 1,
            lastMillis = maxOf(known.lastMillis, atMillis),
            text = said,
            kind = if (kind.severity > known.kind.severity) kind else known.kind,
        ) ?: Problem(sig, kind, source, said, 1, atMillis, atMillis)
        if (all.size > MAX_KEPT) all.values.minWith(compareBy({ it.kind.severity }, { it.lastMillis })).let { all.remove(it.sig) }
        dirty = true
        val at = now()
        if (urgent[sig]?.let { at - it in 0 until ErrorSignatures.WINDOW_MILLIS } == true) return false
        while (sent.isNotEmpty() && at - sent.first() !in 0..HOUR_MILLIS) sent.removeFirst()
        if (sent.size >= URGENT_PER_HOUR) return false
        if (urgent.size > MAX_KEPT) urgent.clear()
        urgent[sig] = at
        sent.addLast(at)
        true
    }

    /** The worst first, then the newest. */
    fun snapshot(): List<Problem> = synchronized(all) { all.values.sortedWith(compareByDescending<Problem> { it.kind.severity }.thenByDescending { it.lastMillis }) }

    fun clear() = synchronized(all) {
        all.clear()
        dirty = true
    }

    /** What the earlier runs left joins what this one has noted already; a broken file is an empty one. */
    fun load() {
        val source = file?.takeUnless { loaded } ?: return
        val stored = runCatching {
            (Json.parseToJsonElement(source.readText()).jsonObject["problems"] as JsonArray).mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
                fun number(key: String) = (o[key] as? JsonPrimitive)?.longOrNull ?: 0
                val kind = ProblemKind(text("type"), text("title"), ProblemCatalog.severityOf(text("severity")))
                Problem(text("sig"), kind, text("source"), text("text"), number("count").toInt(), number("first"), number("last"))
                    .takeIf { it.sig.isNotEmpty() && now() - it.lastMillis < MAX_AGE_MILLIS }
            }
        }.getOrDefault(emptyList())
        synchronized(all) {
            stored.forEach { old ->
                val fresh = all[old.sig]
                all[old.sig] = fresh?.copy(count = fresh.count + old.count, firstMillis = minOf(fresh.firstMillis, old.firstMillis)) ?: old
            }
            loaded = true
        }
    }

    fun save() {
        val target = file ?: return
        load()
        val text = synchronized(all) {
            if (!dirty) return
            dirty = false
            buildJsonObject {
                put("schema", 1)
                put("problems", buildJsonArray {
                    all.values.forEach { p ->
                        add(buildJsonObject {
                            put("sig", p.sig)
                            put("severity", p.kind.severity.code)
                            put("type", p.kind.code)
                            put("title", p.kind.title)
                            put("source", p.source)
                            put("text", p.text)
                            put("count", p.count)
                            put("first", p.firstMillis)
                            put("last", p.lastMillis)
                        })
                    }
                })
            }.toString()
        }
        runCatching {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.writeText(text)
            if (!temp.renameTo(target)) {
                target.delete()
                temp.renameTo(target)
            }
        }
    }

    companion object {
        const val MAX_KEPT = 200
        const val URGENT_PER_HOUR = 20
        const val MAX_AGE_MILLIS = 14L * 24 * 60 * 60 * 1000
        private const val HOUR_MILLIS = 60L * 60 * 1000
        private const val MAX_TEXT = 1000
    }
}
