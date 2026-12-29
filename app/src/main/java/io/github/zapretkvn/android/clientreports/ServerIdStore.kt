package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.clientreports.ServerIdHeader
import io.github.zapretkvn.clientreports.ServerRef
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Id каталога vpnbot для серверов подписок сервиса: из заголовка [ServerIdHeader.NAME] ответа подписки,
 * по тегу сервера (тег строится из того же имени фрагмента, [ManagedProfileFactory.serverTag]).
 * Хранится по SHA-256 адреса подписки (сам адрес с токеном во второй файл не копируется); новое
 * обновление подписки заменяет её карту целиком, ответ без заголовка карту удаляет.
 */
internal class ServerIdStore(private val file: File, private val legacy: File? = null) {
    @Volatile
    private var byUrl: Map<String, Map<String, ServerRef>>? = null

    @Synchronized
    fun update(url: String, serviceReply: Boolean, headerValue: String?) {
        val key = urlHash(url)
        val parsed = if (serviceReply) ServerIdHeader.parse(headerValue) else emptyMap()
        val byTag = LinkedHashMap<String, ServerRef>()
        val repeated = HashSet<String>()
        parsed.forEach { (fragment, ref) ->
            val tag = ManagedProfileFactory.serverTag(fragment)
            // Два имени дали один тег: какой из серверов выбран, уже не понять — оба без отчёта.
            if (byTag.put(tag, ref) != null) repeated += tag
        }
        repeated.forEach(byTag::remove)
        val current = load()
        val next = if (byTag.isEmpty()) current - key else current + (key to byTag)
        current[key]?.let { old -> before = before + old.filterKeys { it !in byTag } }
        if (next != current) save(next)
    }

    /**
     * The maps as they were when the running connection began. A refresh under a working VPN brings the new names of the lines, while the
     * connection keeps the old tags until it is made again (vpnbot renames its lines, 2026-12-27): without this our own line would go out
     * as somebody else's server.
     */
    @Volatile
    private var atStart: Map<String, Map<String, ServerRef>> = emptyMap()

    /** What the rows that left a subscription were, for the life of the process ([lineBefore]). */
    @Volatile
    private var before: Map<String, ServerRef> = emptyMap()

    /** The line of a row that is in the list or was there until the last refresh. */
    fun lineBefore(tag: String): ServerRef? = load().values.firstNotNullOfOrNull { it[tag] } ?: before[tag]

    /** A connection begins: its profile is read right after this. */
    fun sessionStarts() {
        atStart = load()
    }

    /** [lookup] for a tag of the running connection: first by the names it began with. */
    fun lookupRunning(tag: String, outboundType: String?): ServerRef? = lookup(atStart.values, tag, outboundType) ?: lookup(tag, outboundType)

    /** The present tag of the line that the running connection calls [tag]; [tag] itself when it is still a name or nothing is known. */
    fun tagNow(tag: String): String {
        val now = load().values
        val base = DUPLICATE_SUFFIX.find(tag)?.let { tag.substring(0, it.range.first) }
        if (now.any { tag in it || base != null && base in it }) return tag
        val began = atStart.values
        val ref = began.mapNotNull { it[tag] ?: base?.let(it::get) }.toSet().singleOrNull() ?: return tag
        return now.firstNotNullOfOrNull { names -> names.entries.firstOrNull { it.value == ref }?.key } ?: tag
    }

    /** Сервер каталога для выбранного тега и типа outbound; null — не сервер сервиса или неоднозначно. */
    fun lookup(tag: String, outboundType: String?): ServerRef? = lookup(load().values, tag, outboundType)

    private fun lookup(maps: Collection<Map<String, ServerRef>>, tag: String, outboundType: String?): ServerRef? {
        if (outboundType?.lowercase() in NOT_SERVERS) return null
        val exact = pick(maps.mapNotNull { it[tag] }.toSet(), outboundType)
        if (exact != null || maps.any { tag in it }) return exact
        // Повтор имени в подписке получил тег «имя · 2» (ManagedProfileFactory.stableTags); заголовок
        // называет такое имя один раз, и все его строки ведут на один сервер (vpnbot, 19.11.2026).
        val base = DUPLICATE_SUFFIX.find(tag)?.let { tag.substring(0, it.range.first) } ?: return null
        return pick(maps.mapNotNull { it[base] }.toSet(), outboundType)
    }

    /**
     * The header's entry for this name. An entry of a product the type map knows must fit the outbound type (one name in the
     * VLESS and the Hysteria 2 subscription is two servers); an entry of a product the app has never seen is taken as the
     * header names it (the app keeps no product list, vpnbot checks the word at ingest: a new product reports with no release).
     */
    private fun pick(found: Set<ServerRef>, outboundType: String?): ServerRef? {
        val fits = ServerIdHeader.productsForOutboundType(outboundType)
        return found.filter { it.product !in ServerIdHeader.MAPPED_PRODUCTS || it.product in fits }.singleOrNull()
    }

    fun mappedServers(): Int = load().values.sumOf { it.size }

    /** The subscription at [url] has a map of catalogue ids (its last service reply carried the header). */
    fun knows(url: String): Boolean = urlHash(url) in load()

    @Synchronized
    private fun load(): Map<String, Map<String, ServerRef>> {
        byUrl?.let { return it }
        // A map of an older format is not read: it is dropped once and learned again from the header.
        legacy?.takeIf { it.exists() }?.delete()
        val parsed = runCatching {
            val root = Json.parseToJsonElement(file.readText()) as JsonObject
            root.mapValues { (_, tags) ->
                (tags as JsonObject).mapNotNull { (tag, value) ->
                    val fields = value as? JsonObject ?: return@mapNotNull null
                    val id = (fields["server_id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                    val product = (fields["product"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                    val via = (fields["via"] as? JsonPrimitive)?.content.orEmpty()
                    tag to ServerRef(id, product, via)
                }.toMap()
            }
        }.getOrDefault(emptyMap())
        byUrl = parsed
        return parsed
    }

    private fun save(value: Map<String, Map<String, ServerRef>>) {
        byUrl = value
        val json = buildJsonObject {
            value.forEach { (url, tags) ->
                put(
                    url,
                    buildJsonObject {
                        tags.forEach { (tag, ref) ->
                            put(
                                tag,
                                buildJsonObject {
                                    put("server_id", ref.serverId)
                                    put("product", ref.product)
                                    if (ref.via.isNotEmpty()) put("via", ref.via)
                                },
                            )
                        }
                    },
                )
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

    private companion object {
        val DUPLICATE_SUFFIX = Regex(" · \\d+$")
        /** Outbounds that are never a server of a subscription line. */
        val NOT_SERVERS = setOf("selector", "urltest", "direct", "block", "dns")
    }

    private fun urlHash(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.trim().toByteArray()).joinToString("") { "%02x".format(it) }
}
