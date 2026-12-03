package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.clientreports.RowCapsHeader
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The rows of the service's subscriptions that carry IPv6 ([RowCapsHeader], owner order «IPv6 equal to IPv4», 2026-12-03).
 * Kept by the SHA-256 of the subscription address like [ServerIdStore] (the address with its token is never copied); a
 * new reply replaces its set, a reply without the header (or not the service's) removes it: absent = IPv4 only.
 */
internal class RowCapsStore(private val file: File) {
    @Volatile
    private var byUrl: Map<String, Set<String>>? = null

    @Synchronized
    fun update(url: String, serviceReply: Boolean, headerValue: String?) {
        val key = urlHash(url)
        val rows = if (serviceReply) RowCapsHeader.parse(headerValue) else emptySet()
        val current = load()
        val next = if (rows.isEmpty()) current - key else current + (key to rows)
        if (next != current) save(next)
    }

    /** The catalogue server [serverId] carries IPv6 in any subscription the service sent. */
    fun hasIpv6(serverId: String?): Boolean = serverId != null && load().values.any { serverId in it }

    @Synchronized
    private fun load(): Map<String, Set<String>> {
        byUrl?.let { return it }
        val parsed = runCatching {
            val root = Json.parseToJsonElement(file.readText()) as JsonObject
            root.mapValues { (_, ids) -> (ids as JsonArray).mapNotNull { (it as? JsonPrimitive)?.content }.toSet() }
        }.getOrDefault(emptyMap())
        byUrl = parsed
        return parsed
    }

    private fun save(value: Map<String, Set<String>>) {
        byUrl = value
        val json = buildJsonObject { value.forEach { (url, ids) -> put(url, JsonArray(ids.map(::JsonPrimitive))) } }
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
}
