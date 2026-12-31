package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.clientreports.LineNote
import io.github.zapretkvn.clientreports.ServerIdHeader
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** What the service says about where its lines lead ([ServerIdHeader.notes]) by server tag, kept like [LineWeightStore]: a new reply replaces its set. */
internal class LineNoteStore(private val file: File) {
    @Volatile
    private var byUrl: Map<String, Map<String, LineNote>>? = null

    @Synchronized
    fun update(url: String, serviceReply: Boolean, headerValue: String?) {
        val key = urlHash(url)
        val notes = LinkedHashMap<String, LineNote>()
        // Two names with one tag: the careful one, a line that is only for the person's hand must not become an ordinary one.
        if (serviceReply) ServerIdHeader.notes(headerValue).forEach { (name, note) -> notes.merge(ManagedProfileFactory.serverTag(name), note) { a, b -> (if (a.byHand) a else b).copy(packets = a.packets && b.packets, restartAt = maxOf(a.restartAt, b.restartAt), drops = a.drops && b.drops, fullAt = if (a.fullAt > 0 && b.fullAt > 0) maxOf(a.fullAt, b.fullAt) else 0, fullTo = if (a.fullAt > 0 && b.fullAt > 0) (if (a.fullAt >= b.fullAt) a else b).fullTo else emptyList()) } }
        val current = load()
        val next = if (notes.isEmpty()) current - key else current + (key to notes)
        if (next != current) save(next)
    }

    /** A repeated name («имя · 2») has the note of its name. */
    fun of(tag: String): LineNote? {
        val maps = load().values
        maps.mapNotNull { it[tag] }.maxByOrNull { it.byHand }?.let { return it }
        val base = DUPLICATE_SUFFIX.find(tag)?.let { tag.substring(0, it.range.first) } ?: return null
        return maps.mapNotNull { it[base] }.maxByOrNull { it.byHand }
    }

    @Synchronized
    private fun load(): Map<String, Map<String, LineNote>> {
        byUrl?.let { return it }
        val parsed = runCatching {
            (Json.parseToJsonElement(file.readText()) as JsonObject).mapValues { (_, tags) ->
                (tags as JsonObject).mapValues { (_, value) ->
                    val note = value as JsonObject
                    fun text(name: String) = (note[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    LineNote((note["by_hand"] as? JsonPrimitive)?.booleanOrNull == true, text("short"), text("full"), (note["udp"] as? JsonPrimitive)?.booleanOrNull == true, (note["restart_at"] as? JsonPrimitive)?.longOrNull ?: 0, (note["drops"] as? JsonPrimitive)?.booleanOrNull == true, (note["full_at"] as? JsonPrimitive)?.longOrNull ?: 0, text("full_to").split(' ').filter(String::isNotEmpty))
                }
            }
        }.getOrDefault(emptyMap())
        byUrl = parsed
        return parsed
    }

    private fun save(value: Map<String, Map<String, LineNote>>) {
        byUrl = value
        val json = buildJsonObject {
            value.forEach { (url, tags) ->
                put(url, buildJsonObject {
                    tags.forEach { (tag, note) -> put(tag, buildJsonObject { put("by_hand", note.byHand); put("short", note.short); put("full", note.full); if (note.packets) put("udp", true); if (note.restartAt > 0) put("restart_at", note.restartAt); if (note.drops) put("drops", true); if (note.fullAt > 0) { put("full_at", note.fullAt); put("full_to", note.fullTo.joinToString(" ")) } }) }
                })
            }
        }
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText(json.toString())
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    private fun urlHash(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.trim().toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        val DUPLICATE_SUFFIX = Regex(" · \\d+$")
    }
}
