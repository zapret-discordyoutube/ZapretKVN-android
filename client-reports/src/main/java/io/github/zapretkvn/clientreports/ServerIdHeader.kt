package io.github.zapretkvn.clientreports

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Inflater
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Заголовок `zapret-server-ids` ответа подписки сервиса (решение владельца 19.11.2026): id каталога
 * каждого сервера, не трогая сами ссылки для других клиентов. Значение — base64url без выравнивания от
 * сжатого zlib (RFC 1950) JSON `{"<имя из #фрагмента>": {"server_id": "...", "product": "..."}}`:
 * без сжатия карта большой подписки VLESS заняла бы ~111 КБ, сервер держит значение ≤ 14 336 знаков.
 *
 * Имя — фрагмент ссылки после percent-декодирования, то есть то, что приложение показывает и из чего
 * строит тег сервера. Сервер без записи (или с записью вне контракта) в отчёты не попадает:
 * приёмник отклонил бы весь пакет, а угадывать id по имени нельзя.
 */
/**
 * [byHand]: the line has a Russian exit without any bypass, only the person may choose it. [short] stands under the name, [full] on the page of the line.
 * [packets]: the exit of this NaiveProxy line takes UDP apart (`udp` = "uot2-own", 2026-12-29), so calls and games may go through it.
 * [restartAt]: when the entry of the line restarts, unix seconds, 0 = not planned (`state` = "reboot"). [drops]: the service sees that the line loses
 * the connection to a part of the sites from time to time (`state` = "drops"). [fullAt], [fullTo]: the server has no room since then, unix seconds, and these
 * server ids have (`state` = "full", agreed 2026-12-31); 0 and empty = there is room.
 */
data class LineNote(
    val byHand: Boolean,
    val short: String,
    val full: String,
    val packets: Boolean = false,
    val restartAt: Long = 0,
    val drops: Boolean = false,
    val fullAt: Long = 0,
    val fullTo: List<String> = emptyList(),
) {
    companion object {
        const val FULL = "full"
        const val FULL_TO_MOST = 3
        const val REBOOT = "reboot"
        const val DROPS = "drops"

        const val RUSSIA_ONLY = "ru_only"

        /**
         * UDP over TCP version 2 of sing, in a connection of its own. Any other word is a protocol this app does not know, and the line stays without UDP.
         * The word was "uot2" in 0.7.40, which leads the packets through the connection of the downloads, where a call waits for seconds: the service never
         * says it, so that version stays without UDP.
         */
        const val UDP_OVER_TCP = "uot2-own"
    }
}

object ServerIdHeader {
    const val NAME = "zapret-server-ids"

    /** Больше этого значение не читается: заголовок такой длины — не карта серверов. */
    const val MAX_VALUE_CHARS = 16 * 1024

    /**
     * The optional `weight` of a line, 0..100 (vpnbot 2026-12-25): how much of the load the service wants there, 0 = the app does
     * not take the line by itself while another works. Kept apart from [ServerRef]: it changes with the load, the server does not.
     */
    fun weights(value: String?): Map<String, Int> = root(value).orEmpty().mapNotNull { (name, entry) ->
        val fields = entry as? JsonObject ?: return@mapNotNull null
        val weight = (fields["weight"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return@mapNotNull null
        if (name.isBlank() || weight !in 0..100 || entryRef(fields) == null) null else name to weight
    }.toMap()

    /**
     * What the service says about where a line leads (vpnbot 2026-12-27): `egress_scope` = "ru_only" is a line with a Russian exit, and
     * `note` {code, short, full} are the words for the person. The app has no words of its own for it. `udp` says how the line takes packets.
     */
    fun notes(value: String?): Map<String, LineNote> = root(value).orEmpty().mapNotNull { (name, entry) ->
        val fields = entry as? JsonObject ?: return@mapNotNull null
        if (name.isBlank() || entryRef(fields) == null) return@mapNotNull null
        val said = fields["note"] as? JsonObject
        val state = fields["state"] as? JsonObject
        val word = state?.words("word", 40)   // a word this app does not know says nothing
        val at = (state?.get("at") as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 1L..32503679999L } ?: 0
        val restartAt = if (word == LineNote.REBOOT) at else 0
        val fullTo = if (word != LineNote.FULL || at == 0L) emptyList() else (state?.get("to") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(ClientReportContract::isServerId) }.distinct().take(LineNote.FULL_TO_MOST)
        val note = LineNote(
            byHand = fields.words("egress_scope", 40) == LineNote.RUSSIA_ONLY,
            short = said?.words("short", 120).orEmpty(),
            full = said?.words("full", 600).orEmpty(),
            packets = fields.words("udp", 40) == LineNote.UDP_OVER_TCP,
            restartAt = restartAt,
            drops = word == LineNote.DROPS,
            fullAt = if (fullTo.isEmpty()) 0 else at,
            fullTo = fullTo,
        )
        if (note.byHand || note.short.isNotEmpty() || note.packets || note.restartAt > 0 || note.drops || note.fullAt > 0) name to note else null
    }.toMap()

    private fun JsonObject.words(key: String, limit: Int): String {
        val text = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().split(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ")
        return if (text.length > limit) text.take(limit - 1).trimEnd() + "…" else text
    }

    private fun root(value: String?): JsonObject? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > MAX_VALUE_CHARS) return null
        val decoded = runCatching {
            String(inflate(Base64.getUrlDecoder().decode(raw.trimEnd('='))), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return runCatching { Json.parseToJsonElement(decoded) as? JsonObject }.getOrNull()
    }

    fun parse(value: String?): Map<String, ServerRef> {
        val root = root(value) ?: return emptyMap()
        val result = LinkedHashMap<String, ServerRef>()
        root.forEach { (name, entry) ->
            if (name.isBlank()) return@forEach
            val ref = (entry as? JsonObject)?.let(::entryRef) ?: return@forEach
            result[name] = ref
        }
        return result
    }

    /**
     * One header entry. A server's own line is `{"server_id", "product"}`; a line through a Russian
     * entry point is `{"relay_of", "product", "via"}` with no `server_id` (vpnbot, owner decision
     * 19.11.2026), so a parser that does not know `via` skips it instead of counting the relay attempt
     * against the target. Every other shape is skipped.
     */
    private fun entryRef(fields: JsonObject): ServerRef? {
        val product = fields.text("product") ?: return null
        if (!ClientReportContract.isProduct(product)) return null   // any product word: vpnbot checks it at ingest
        if ("server_id" in fields) {
            if ("relay_of" in fields || "via" in fields) return null
            val serverId = fields.text("server_id") ?: return null
            return serverId.takeIf(ClientReportContract::isServerId)?.let { ServerRef(it, product) }
        }
        val target = fields.text("relay_of")?.takeIf(ClientReportContract::isServerId) ?: return null
        val via = fields.text("via")?.takeIf(ClientReportContract::isRelayKey) ?: return null
        return ServerRef(target, product, via)
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Распаковка zlib с потолком: значение заголовка не должно раздуться в память. */
    private fun inflate(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(compressed)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) error("truncated")
                output.write(buffer, 0, count)
                check(output.size() <= MAX_INFLATED_BYTES) { "too large" }
            }
            return output.toByteArray()
        } finally {
            inflater.end()
        }
    }

    /** Больше этого карта не распаковывается: ~1000 серверов занимают ~110 КБ JSON. */
    const val MAX_INFLATED_BYTES = 512 * 1024

    /**
     * Продукт каталога, который может обслуживать outbound этого типа. Used only to choose between header entries when one
     * name exists in two subscriptions (VLESS and Hysteria 2 are different servers); a single entry is taken whatever its
     * product, so a product this map does not know still reports.
     */
    fun productsForOutboundType(type: String?): Set<String> = when (type?.lowercase()) {
        // Подписка продукта VLESS несёт и строки Trojan/Shadowsocks/VMess: их продукт тоже vless.
        "vless", "trojan", "shadowsocks", "vmess" -> setOf("vless")
        "hysteria2" -> setOf("hysteria2")
        "naive" -> setOf("naive")
        "wireguard", "awg", "amneziawg" -> setOf("wireguard", "awg")
        else -> emptySet()
    }

    /** The products [productsForOutboundType] can name; any other product word is passed through unchecked. */
    val MAPPED_PRODUCTS = setOf("vless", "hysteria2", "naive", "wireguard", "awg")
}
