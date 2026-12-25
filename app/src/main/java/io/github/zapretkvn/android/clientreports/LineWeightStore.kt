package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.clientreports.ServerIdHeader
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * The weights of the service's lines ([ServerIdHeader.weights]) by server tag, kept by the SHA-256 of the subscription address like
 * [ServerIdStore]. A new reply replaces its set; a reply without weights removes it, and the lines are chosen as before.
 */
internal class LineWeightStore(private val file: File) {
    @Volatile
    private var byUrl: Map<String, Map<String, Int>>? = null

    @Synchronized
    fun update(url: String, serviceReply: Boolean, headerValue: String?) {
        val key = urlHash(url)
        val weights = LinkedHashMap<String, Int>()
        // Two names with one tag: the kinder weight, the line is not shut out by a mistake.
        if (serviceReply) ServerIdHeader.weights(headerValue).forEach { (name, weight) -> weights.merge(ManagedProfileFactory.serverTag(name), weight, ::maxOf) }
        val current = load()
        val next = if (weights.isEmpty()) current - key else current + (key to weights)
        if (next != current) save(next)
    }

    /** The weight of the server [tag]; null = the service said nothing about it. A repeated name («имя · 2») has the weight of its name. */
    fun of(tag: String): Int? {
        val maps = load().values
        maps.mapNotNull { it[tag] }.maxOrNull()?.let { return it }
        val base = DUPLICATE_SUFFIX.find(tag)?.let { tag.substring(0, it.range.first) } ?: return null
        return maps.mapNotNull { it[base] }.maxOrNull()
    }

    @Synchronized
    private fun load(): Map<String, Map<String, Int>> {
        byUrl?.let { return it }
        val parsed = runCatching {
            (Json.parseToJsonElement(file.readText()) as JsonObject).mapValues { (_, tags) ->
                (tags as JsonObject).mapNotNull { (tag, weight) -> (weight as? JsonPrimitive)?.intOrNull?.let { tag to it } }.toMap()
            }
        }.getOrDefault(emptyMap())
        byUrl = parsed
        return parsed
    }

    private fun save(value: Map<String, Map<String, Int>>) {
        byUrl = value
        val json = buildJsonObject { value.forEach { (url, tags) -> put(url, buildJsonObject { tags.forEach { (tag, weight) -> put(tag, weight) } }) } }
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
