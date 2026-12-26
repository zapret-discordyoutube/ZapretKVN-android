package io.github.zapretkvn.android.importer

import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ManagedServer
import io.github.zapretkvn.android.profiles.NaiveKey
import io.github.zapretkvn.android.profiles.NaiveKeyException
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.profiles.ProtocolOutboundBuilders
import io.github.zapretkvn.android.profiles.TlsSettings
import io.github.zapretkvn.android.profiles.TransportSettings
import io.github.zapretkvn.wireguardimport.WireGuardConfigParser
import io.github.zapretkvn.android.config.PlainTransportPolicy
import io.github.zapretkvn.android.config.TlsVerificationPolicy
import io.github.zapretkvn.wireguardimport.WireGuardImportException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigDecimal
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

sealed interface ImportCandidate {
    val suggestedName: String
    val source: ProfileSource

    data class RawJson(
        val json: String,
        override val suggestedName: String,
        override val source: ProfileSource,
    ) : ImportCandidate

    data class Managed(
        val servers: List<ManagedServer>,
        override val suggestedName: String,
        override val source: ProfileSource,
        val importWarnings: List<String> = emptyList(),
        /** Технические заметки: параметры ссылки, которые ядро не применяет. Работе не мешают. */
        val importNotes: List<String> = emptyList(),
    ) : ImportCandidate {
        fun buildJson(): String = if (servers.size == 1) {
            ManagedProfileFactory.single(servers.single())
        } else {
            ManagedProfileFactory.subscription(servers)
        }
    }

    data class WireGuard(
        val json: String,
        val protocolName: String,
        val endpointLabel: String?,
        override val suggestedName: String,
        override val source: ProfileSource,
    ) : ImportCandidate
}

open class ImportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Ни один маршрут не получил ответа сервера подписки. [vpnUntried] — маршрут через VPN не пробовали,
 * потому что VPN не подключён: подписку стоит запомнить и повторить, когда он появится.
 */
class SubscriptionUnreachableException(
    message: String,
    cause: Throwable? = null,
    val vpnUntried: Boolean = false,
) : ImportException(message, cause)

/** Сервер отключает проверку сертификата без отпечатка: одиночная ссылка отвергается, в подписке пропускается. */
class InsecureTlsImportException : ImportException(TlsVerificationPolicy.IMPORT_MESSAGE)

/** Больше предупреждений пользователь всё равно не прочитает перед подтверждением. */
private const val MAX_IMPORT_WARNINGS = 8
private const val HYSTERIA2_MAX_PACKET_SIZE = 2048
private val VLESS_REMOVED_TRANSPORTS = setOf("http", "h2")
private val XRAY_REMOVED_TRANSPORTS = setOf("http", "h2", "h3", "quic")
private const val XRAY_INSECURE_WARNING =
    "Ссылка просит отключить проверку сертификата, но Xray-core это больше не " +
        "поддерживает: без отпечатка (pcs) сертификат сервера проверяется как обычно. " +
        "Если сервер не подключится, попросите у провайдера ссылку с pcs."
private val HYSTERIA2_SUPPORTED_OBFS_TYPES = setOf("none", "plain", "salamander", "gecko")
private val HYSTERIA2_PASSWORD_OBFS_TYPES = setOf("salamander", "gecko")
private val HYSTERIA2_DURATION = Regex(
    "[-+]?(?:(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:ns|us|µs|μs|ms|s|m|h))+",
)
private val HYSTERIA2_DURATION_PART = Regex(
    "(\\d+(?:\\.\\d*)?|\\.\\d+)(ns|us|µs|μs|ms|s|m|h)",
)

object ImportParser {
    fun parse(
        input: String,
        source: ProfileSource,
        suggestedName: String = "Импортированный профиль",
    ): ImportCandidate {
        val text = input.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) throw ImportException("Источник импорта пуст.")
        if (URI_SCHEME_PATTERN.find(text)?.range?.first == 0 &&
            source in setOf(ProfileSource.Link, ProfileSource.Qr) &&
            text.any { it.isWhitespace() || it.isISOControl() }
        ) {
            throw ImportException("Ссылка содержит управляющий символ или пробел.")
        }
        if (WireGuardConfigParser.looksLikeConfig(text)) {
            val wireGuard = try {
                WireGuardConfigParser.parse(text)
            } catch (error: WireGuardImportException) {
                throw ImportException(error.message ?: "Не удалось преобразовать WireGuard .conf.", error)
            }
            return ImportCandidate.WireGuard(
                json = wireGuard.json,
                protocolName = wireGuard.protocolName,
                endpointLabel = wireGuard.endpointLabel,
                suggestedName = suggestedName,
                source = source,
            )
        }
        if (text.startsWith('{') || text.startsWith('[')) {
            val parsed = try {
                JsonConfig.parse(text)
            } catch (error: Exception) {
                throw ImportException("Файл не содержит корректный JSON.", error)
            }
            parseNaiveJson(parsed)?.let { server ->
                return ImportCandidate.Managed(
                    servers = listOf(server),
                    suggestedName = server.displayName,
                    source = if (source == ProfileSource.Url) source else ProfileSource.Link,
                    importWarnings = server.importWarnings,
                    importNotes = server.importNotes,
                )
            }
            parseXrayJson(parsed, source, suggestedName)?.let { return it }
            parseJsonCandidates(parsed, source, suggestedName)?.let { return it }
            if (parsed !is JsonObject) {
                throw ImportException("JSON-массив должен содержать ссылки конфигураций.")
            }
            return ImportCandidate.RawJson(
                json = JsonConfig.format(text),
                suggestedName = suggestedName,
                source = source,
            )
        }
        val direct = extractLinks(text)
        val extracted = if (direct.links.isNotEmpty()) {
            direct
        } else {
            if (direct.unsupportedSchemes.isNotEmpty()) throw noSupportedLinks(direct.unsupportedSchemes)
            val decoded = decodeSubscription(text)
            extractLinks(decoded).also {
                if (it.links.isEmpty()) throw noSupportedLinks(it.unsupportedSchemes)
            }
        }
        var insecureSkipped = 0
        var firstInsecure: InsecureTlsImportException? = null
        var brokenSkipped = 0
        var firstBroken: ImportException? = null
        val servers = extracted.links.mapIndexedNotNull { index, link ->
            try {
                ShareLinkParser.parse(link, index)
            } catch (insecure: InsecureTlsImportException) {
                // В подписке такой сервер пропускается, остальные добавляются;
                // одиночная ссылка отвергается целиком с объяснением.
                if (extracted.links.size == 1) throw insecure
                insecureSkipped += 1
                if (firstInsecure == null) firstInsecure = insecure
                null
            } catch (broken: ImportException) {
                // Одна испорченная ссылка не отменяет всю подписку (публичные списки
                // на сотни серверов почти всегда содержат пару битых строк), как на ПК.
                if (extracted.links.size == 1) throw broken
                brokenSkipped += 1
                if (firstBroken == null) firstBroken = broken
                null
            }
        }
        if (servers.isEmpty()) (firstInsecure ?: firstBroken)?.let { throw it }
        rejectProviderNotice(servers)
        return ImportCandidate.Managed(
            servers = servers,
            suggestedName = if (servers.size == 1) servers.single().displayName else suggestedName,
            source = if (servers.size == 1) {
                when (source) {
                    ProfileSource.Qr -> ProfileSource.Qr
                    ProfileSource.Url -> ProfileSource.Url
                    else -> ProfileSource.Link
                }
            } else {
                ProfileSource.Subscription
            },
            importWarnings = listOfNotNull(
                insecureSkipped.takeIf { it > 0 }?.let(TlsVerificationPolicy::skippedServersWarning),
                brokenSkipped.takeIf { it > 0 }?.let { count ->
                    "Пропущено ссылок, которые не удалось разобрать: $count" +
                        (firstBroken?.message?.let { " (например: $it)" } ?: "") + "."
                },
            ) + collectWarnings(servers, extracted.unsupportedSchemes),
            importNotes = collectNotes(servers),
        )
    }

    /**
     * Предупреждения серверов доходят до preview вместе с пропущенными схемами.
     * Одинаковые строки от сотни серверов подписки схлопываются: иначе список
     * вытеснит кнопки подтверждения и будет прокручен мимо.
     */
    private fun collectWarnings(
        servers: List<ManagedServer>,
        unsupportedSchemes: List<String> = emptyList(),
    ): List<String> {
        val schemes = unsupportedSchemes.takeIf(List<String>::isNotEmpty)?.let { list ->
            listOf("Пропущены неподдерживаемые схемы: ${list.joinToString { "$it://" }}.")
        }.orEmpty()
        return schemes + countedLines(servers.flatMap(ManagedServer::importWarnings))
    }

    /** Заметки серверов схлопываются так же, как предупреждения. */
    private fun collectNotes(servers: List<ManagedServer>): List<String> =
        countedLines(servers.flatMap(ManagedServer::importNotes))

    private fun countedLines(lines: List<String>): List<String> = lines
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedByDescending { it.value }
        .map { (line, count) -> if (count > 1) "$line (серверов: $count)" else line }
        .take(MAX_IMPORT_WARNINGS)

    /**
     * Панели (Remnawave и совместимые) сообщают об отозванной подписке, лимите
     * устройств или неподдерживаемом клиенте обычным HTTP 200: узлы указывают на
     * `0.0.0.0`, а текст для пользователя разбит по их именам. Такой ответ не
     * должен затирать рабочий список серверов. Одиночный информационный узел
     * рядом с настоящими серверами не мешает.
     *
     * Our own key service puts such rows at 127.0.0.1:1 or at a name in `.invalid` (a replaced link, no keys yet).
     * Port 1 only: a program of the person's own on this device is a real server.
     */
    private fun rejectProviderNotice(servers: List<ManagedServer>) {
        if (servers.isEmpty()) return
        val allStubs = servers.all { server ->
            val host = (server.outbound["server"] as? JsonPrimitive)?.contentOrNull?.trim()
            host == UNROUTABLE_SERVER ||
                host == "127.0.0.1" && (server.outbound["server_port"] as? JsonPrimitive)?.contentOrNull == "1" ||
                host?.endsWith(".invalid", ignoreCase = true) == true
        }
        if (!allStubs) return
        val text = servers
            .map { it.displayName.split(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ") }
            .filter(String::isNotEmpty)
            .joinToString(" ")
            .take(MAX_PROVIDER_NOTICE_LENGTH)
            .trim()
        throw ImportException(
            if (text.isEmpty()) {
                "Провайдер вернул только серверы-заглушки 0.0.0.0 вместо подписки."
            } else {
                "Провайдер сообщает: $text"
            },
        )
    }

    /** One NaiveProxy server written as JSON: the client's own config.json or a lone sing-box outbound; null for any other document. */
    private fun parseNaiveJson(root: JsonElement): ManagedServer? {
        val json = root as? JsonObject ?: return null
        return when {
            NaiveKey.isClientConfig(json) -> ShareLinkParser.naiveServer(0) { NaiveKey.fromClientConfig(json) }
            (json["type"] as? JsonPrimitive)?.contentOrNull == "naive" -> ShareLinkParser.naiveServer(0) { NaiveKey.fromSingBox(json) }
            else -> null
        }
    }

    /** Подписка в виде Xray JSON; сервер, который не читается, пропускается со счётом, как битая ссылка в списке. */
    private fun parseXrayJson(root: JsonElement, source: ProfileSource, suggestedName: String): ImportCandidate.Managed? {
        val entries = XrayJsonLinks.read(root) ?: return null
        if (entries.isEmpty()) throw ImportException("В Xray JSON нет ни одного сервера.")
        val refusals = mutableListOf<String>()
        val servers = entries.mapIndexedNotNull { index, entry ->
            try {
                val link = entry.link ?: throw ImportException(entry.refusal ?: "Xray JSON: сервер не прочитан.")
                val server = ShareLinkParser.parse(link, index)
                server.copy(importNotes = (server.importNotes + entry.notes).distinct())
            } catch (refused: ImportException) {
                if (entries.size == 1) throw refused
                refusals += refused.message.orEmpty()
                null
            }
        }
        if (servers.isEmpty()) throw ImportException(refusals.first())
        rejectProviderNotice(servers)
        return ImportCandidate.Managed(
            servers = servers,
            suggestedName = if (servers.size == 1) servers.single().displayName else suggestedName,
            source = if (servers.size == 1) source else ProfileSource.Subscription,
            importWarnings = listOfNotNull(
                refusals.size.takeIf { it > 0 }?.let { "Пропущено серверов, которые не удалось прочитать: $it (например: ${refusals.first()})." },
            ) + collectWarnings(servers),
            importNotes = collectNotes(servers),
        )
    }

    private fun parseJsonCandidates(
        root: JsonElement,
        source: ProfileSource,
        suggestedName: String,
    ): ImportCandidate.Managed? {
        val items = when (root) {
            is JsonArray -> root
            is JsonObject -> JSON_SUBSCRIPTION_KEYS
                .firstNotNullOfOrNull { key -> root[key] as? JsonArray }
                ?: return null
            else -> return null
        }
        if (items.isEmpty()) throw ImportException("JSON-подписка не содержит конфигураций.")
        val links = items.mapIndexed { index, item ->
            when (item) {
                is JsonPrimitive -> item.contentOrNull
                is JsonObject -> JSON_LINK_KEYS.firstNotNullOfOrNull { key ->
                    (item[key] as? JsonPrimitive)?.contentOrNull
                }
                else -> null
            }?.trim()?.takeIf(String::isNotEmpty)
                ?: throw ImportException(
                    "JSON-подписка: элемент №${index + 1} не содержит строковое поле link/url/uri.",
                )
        }
        val servers = links.mapIndexed { index, link -> ShareLinkParser.parse(link, index) }
        rejectProviderNotice(servers)
        return ImportCandidate.Managed(
            servers = servers,
            suggestedName = if (servers.size == 1) servers.single().displayName else suggestedName,
            source = if (servers.size == 1) source else ProfileSource.Subscription,
            importWarnings = collectWarnings(servers),
            importNotes = collectNotes(servers),
        )
    }

    private fun extractLinks(text: String): ExtractedLinks {
        // ONE Matcher walks the text once and only the start and the name of each scheme are kept. Kotlin's
        // Regex.findAll hands out a fresh Matcher per hit and on Android each of them copies the whole text
        // into ICU's native memory, so memory grew as hits x text size: a 1.2 MB list of 1 900 servers needed
        // about 3.5 GB and the system killed the app (measured 2026-12-01: 1 024 lines peaked at 1.1 GB, 1 550
        // were killed). The next-scheme lookup was also a scan from the start for every link.
        val starts = ArrayList<Int>()
        val schemes = ArrayList<String>()
        val matcher = URI_SCHEME_PATTERN.toPattern().matcher(text)
        while (matcher.find()) {
            val scheme = matcher.group(1)!!.lowercase()
            if (scheme in NON_CONFIG_SCHEMES) continue
            starts.add(matcher.start())
            schemes.add(scheme)
        }
        val links = ArrayList<String>()
        for (index in starts.indices) {
            if (schemes[index] !in SUPPORTED_SCHEME_NAMES) continue
            val nextSchemeStart = if (index + 1 < starts.size) starts[index + 1] else text.length
            var end = starts[index]
            while (end < nextSchemeStart && !text[end].isLinkBoundary()) {
                end += 1
            }
            links.add(
                text.substring(starts[index], end)
                    .trimEnd(*TRAILING_LINK_WRAPPERS)
                    .takeIf(String::isNotEmpty)
                    ?: throw ImportException("Обнаружена пустая ссылка."),
            )
        }
        val unsupportedSchemes = schemes
            .filterNot(SUPPORTED_SCHEME_NAMES::contains)
            .distinct()
        return ExtractedLinks(links, unsupportedSchemes)
    }

    private fun noSupportedLinks(unsupportedSchemes: List<String>): ImportException = ImportException(
        buildString {
            append("В подписке нет поддерживаемых ссылок.")
            if (unsupportedSchemes.isNotEmpty()) {
                append(" Неподдерживаемые схемы: ")
                append(unsupportedSchemes.joinToString { "$it://" })
                append('.')
            }
        },
    )

    private fun decodeSubscription(text: String): String =
        runCatching { decodeBase64(text.filterNot(Char::isWhitespace)) }.getOrElse {
            throw ImportException(SUPPORTED_MESSAGE, it)
        }

    private fun Char.isLinkBoundary(): Boolean =
        isWhitespace() || isISOControl() || this in LINK_BOUNDARIES

    private const val SUPPORTED_MESSAGE =
        "Поддерживаются JSON, WireGuard/AWG .conf, VLESS, VMess, Trojan, Shadowsocks, Hysteria2, TUIC, NaiveProxy и SOCKS5 (компьютер с Zapret KVN)."
    private val SUPPORTED_SCHEME_NAMES = setOf(
        "vless",
        "vmess",
        "trojan",
        "ss",
        "hysteria2",
        "hy2",
        "tuic",
        "naive+https",
        "naive+quic",
        "socks5",
        "socks",
    )
    private val NON_CONFIG_SCHEMES = setOf("http", "https", "tg")
    private val URI_SCHEME_PATTERN = Regex("(?i)\\b([a-z][a-z0-9+.-]*)://")
    private val LINK_BOUNDARIES = charArrayOf('"', '\'', '`', '<', '>', '\u200B')
    private val TRAILING_LINK_WRAPPERS = charArrayOf(',', ';', '.', ')', ']', '}')
    private val JSON_SUBSCRIPTION_KEYS = listOf("servers", "configs", "proxies", "nodes")
    private const val UNROUTABLE_SERVER = "0.0.0.0"
    private const val MAX_PROVIDER_NOTICE_LENGTH = 300
    private val JSON_LINK_KEYS = listOf("link", "url", "uri")

    private data class ExtractedLinks(
        val links: List<String>,
        val unsupportedSchemes: List<String>,
    )
}

object ShareLinkParser {
    fun parse(link: String, index: Int = 0): ManagedServer = try {
        parseUnchecked(link, index).also { server ->
            if (TlsVerificationPolicy.violates(server.outbound)) throw InsecureTlsImportException()
        }
    } catch (error: ImportException) {
        throw error
    } catch (error: Exception) {
        throw ImportException("Не удалось разобрать ссылку №${index + 1}.", error)
    }

    private fun parseUnchecked(link: String, index: Int): ManagedServer = try {
        when {
            link.startsWith("vless://", ignoreCase = true) -> parseVless(link, index)
            link.startsWith("vmess://", ignoreCase = true) -> parseVmess(link, index)
            link.startsWith("trojan://", ignoreCase = true) -> parseTrojan(link, index)
            link.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(link, index)
            link.startsWith("hysteria2://", ignoreCase = true) ||
                link.startsWith("hy2://", ignoreCase = true) -> parseHysteria2(link, index)
            link.startsWith("tuic://", ignoreCase = true) -> parseTuic(link, index)
            link.startsWith("naive+https://", ignoreCase = true) -> parseNaive(link, index)
            // Refused with its own words by the key parser: "not supported scheme" would not say what to ask the provider for.
            link.startsWith("naive+quic://", ignoreCase = true) -> parseNaive(link, index)
            link.startsWith("socks5://", ignoreCase = true) ||
                link.startsWith("socks://", ignoreCase = true) -> parseSocks(link, index)
            else -> throw ImportException("Неподдерживаемый тип ссылки.")
        }
    } catch (error: ImportException) {
        throw error
    } catch (error: Exception) {
        throw ImportException("Не удалось разобрать ссылку №${index + 1}.", error)
    }

    private fun parseNaive(link: String, index: Int): ManagedServer = naiveServer(index) { NaiveKey.parse(link) }

    /**
     * A NaiveProxy server (owner decision 2026-11-27: the stock naive client, not sing-box) from a link or from JSON: naive's own
     * config.json or a sing-box outbound. The secret never gets into an error text. A number of connections above the advised one is
     * a warning of the preview, the key runs as it was issued.
     */
    fun naiveServer(index: Int, read: () -> NaiveKey): ManagedServer {
        val key = try {
            read()
        } catch (error: NaiveKeyException) {
            throw ImportException(error.message ?: "Неверный ключ NaiveProxy.")
        }
        val named = if (key.name.isEmpty()) key.copy(name = "NaiveProxy ${index + 1}") else key
        return ProtocolOutboundBuilders.naive(named).withWarnings(listOfNotNull(key.concurrencyWarning))
    }

    private fun parseVless(original: String, index: Int): ManagedServer {
        val link = CoreLinkForms.transport(original)
        val uri = URI(link)
        val host = requireHost(uri)
        val query = query(uri)
        rejectHeaderObfuscation(query, "VLESS")
        val notes = classifyParameters(query, VLESS_QUERY_KEYS, "VLESS")
        val name = displayName(uri, "VLESS ${index + 1}")
        val uuid = decode(uri.rawUserInfo).takeIf(String::isNotBlank)
            ?: throw ImportException("В VLESS отсутствует UUID.")
        // VLESS работает на встроенном Xray-core, а он удалил HTTP/2-транспорт
        // (type=http/h2) в пользу XHTTP; ядро отвергло бы такой профиль при запуске.
        if (query["type"]?.lowercase() in VLESS_REMOVED_TRANSPORTS) {
            throw ImportException(
                "VLESS с транспортом '${query["type"]}' (HTTP/2) больше не поддерживается Xray-core. " +
                    "Попросите у провайдера ссылку с type=xhttp.",
            )
        }
        // Xray 26.11 не строит VLESS без TLS/Reality/шифрования на публичный адрес и остановил бы запуск всего профиля.
        // Заглушки провайдера (0.0.0.0) разбираются ниже как информационные узлы; в рантайм-конфиг они не попадают.
        if (host != "0.0.0.0" && PlainTransportPolicy.violatesLink(link)) {
            throw ImportException(PlainTransportPolicy.IMPORT_MESSAGE)
        }
        return ProtocolOutboundBuilders.vless(
            uri = link,
            displayName = name,
            server = host,
            serverPort = requirePort(uri, 443),
            uuid = uuid,
            encryption = query["encryption"]?.takeIf(String::isNotBlank) ?: "none",
            flow = normalizeVlessFlow(query["flow"]),
            tls = vlessTls(query, host),
            transport = transport(query),
        ).withWarnings(vlessCertificateWarning(query)).withNotes(notes)
    }

    /**
     * Xray-core удалил `allowInsecure` 1 июня 2026 года и отвергает конфигурацию,
     * где он включён. Замена — отпечаток сертификата `pcs` и список имён `vcn`:
     * с ними ядро само не проверяет цепочку, а сверяет отпечаток или имена, — это и
     * есть смысл ссылки `allowInsecure=1&pcs=…`. Без них сертификат проверяется
     * обычным образом. Поэтому у VLESS проверка не отключается никогда; исходная
     * ссылка с `pcs` и `vcn` уходит в ядро как есть.
     */
    private fun vlessTls(query: Map<String, String>, host: String): TlsSettings = xrayTls(query, host)

    /** TLS для протоколов Xray-core (VLESS, VMess, Trojan): проверка сертификата не отключается никогда. */
    private fun xrayTls(query: Map<String, String>, host: String, defaultEnabled: Boolean = false): TlsSettings {
        query["pcs"]?.takeIf(String::isNotBlank)?.let(::requireVlessCertificatePins)
        return tls(query, host, defaultEnabled).copy(insecure = false)
    }

    /** Xray-core удалил транспорт HTTP/2 (и QUIC) для всех протоколов; ядро отвергло бы такой профиль при запуске. */
    private fun rejectRemovedXrayTransport(type: String?, protocol: String) {
        if (type?.lowercase() in XRAY_REMOVED_TRANSPORTS) {
            throw ImportException(
                "$protocol с транспортом '$type' (HTTP/2 или QUIC) больше не поддерживается Xray-core. " +
                    "Попросите у провайдера ссылку с type=xhttp.",
            )
        }
    }

    private fun requireVlessCertificatePins(value: String) {
        val pins = value.split(',').map(String::trim).filter(String::isNotEmpty)
        val valid = pins.isNotEmpty() && pins.all { pin ->
            val hex = pin.replace(":", "")
            val hexOk = hex.length == 64 && hex.all { it in "0123456789abcdefABCDEF" }
            hexOk || runCatching { Base64.getDecoder().decode(pin) }
                .recoverCatching { Base64.getUrlDecoder().decode(pin) }
                .getOrNull()?.size == 32
        }
        if (!valid) {
            throw ImportException(
                "pcs должен содержать SHA-256 сертификата сервера " +
                    "(64 шестнадцатеричных знака, можно через двоеточия).",
            )
        }
    }

    private fun vlessCertificateWarning(query: Map<String, String>): List<String> = xrayCertificateWarning(query)

    private fun xrayCertificateWarning(query: Map<String, String>, tlsByDefault: Boolean = false): List<String> {
        val security = query["security"]?.lowercase()
        val tlsOn = security == "tls" || (tlsByDefault && security.isNullOrBlank())
        return if (query.boolean("insecure") && tlsOn && query["pcs"].isNullOrBlank() && query["vcn"].isNullOrBlank()) {
            listOf(XRAY_INSECURE_WARNING)
        } else {
            emptyList()
        }
    }

    private fun normalizeVlessFlow(flow: String?): String? = when (
        val normalized = flow?.trim()?.lowercase().orEmpty()
    ) {
        "" -> null
        "xtls-rprx-vision",
        "xtls-rprx-vision-udp443",
        -> "xtls-rprx-vision"
        else -> throw ImportException("VLESS flow '$normalized' пока не поддерживается.")
    }

    private fun parseTrojan(original: String, index: Int): ManagedServer {
        val link = CoreLinkForms.transport(original)
        val uri = URI(link)
        val host = requireHost(uri)
        val query = query(uri)
        rejectHeaderObfuscation(query, "Trojan")
        val notes = classifyParameters(query, TROJAN_QUERY_KEYS, "Trojan")
        val password = decode(uri.rawUserInfo).takeIf(String::isNotBlank)
            ?: throw ImportException("В Trojan отсутствует пароль.")
        rejectRemovedXrayTransport(query["type"], "Trojan")
        // Trojan, как и VLESS, исполняет Xray-core (решение владельца 2026-11-16): ссылка уходит в ядро как есть.
        return ProtocolOutboundBuilders.trojan(
            uri = link,
            displayName = displayName(uri, "Trojan ${index + 1}"),
            server = host,
            serverPort = requirePort(uri, 443),
            password = password,
            tls = xrayTls(query, host, defaultEnabled = true),
            transport = transport(query),
        ).withWarnings(xrayCertificateWarning(query, tlsByDefault = true)).withNotes(notes)
    }

    private fun parseVmess(link: String, index: Int): ManagedServer {
        val encoded = link.substringAfter("vmess://").substringBefore('#').trim()
        val data = JsonConfig.parse(decodeBase64(encoded)) as? JsonObject
            ?: throw ImportException("VMess payload должен быть JSON-объектом.")
        val host = data.text("add") ?: throw ImportException("В VMess отсутствует сервер.")
        val port = data.number("port") ?: 443
        val uuid = data.text("id") ?: throw ImportException("В VMess отсутствует UUID.")
        val notes = classifyFields(data, VMESS_FIELDS, "VMess")
        val network = data.text("net").orEmpty()
        rejectRemovedXrayTransport(network, "VMess")
        if ((data.number("aid") ?: 0) > 0) {
            throw ImportException(
                "VMess с alterId > 0 (старый протокол без AEAD) ядро Xray не поддерживает: нужен сервер с alterId=0.",
            )
        }
        val transport = when (network) {
            "", "tcp" -> null
            "ws", "httpupgrade" -> TransportSettings(
                type = network,
                path = data.text("path"),
                host = data.text("host"),
            )
            "grpc" -> TransportSettings(type = network, serviceName = data.text("path"))
            "xhttp" -> TransportSettings(
                type = network,
                path = data.text("path"),
                host = data.text("host"),
                mode = data.text("type")?.takeIf { it in XHTTP_MODES },
                xhttpOptions = XtlsXhttpExtraConverter.convert(
                    data.text("extra") ?: (data["extra"] as? JsonObject)?.toString(),
                ),
            )
            else -> throw ImportException("VMess transport '$network' пока не поддерживается.")
        }
        val tlsEnabled = data.text("tls")?.lowercase() in setOf("tls", "reality")
        // VMess, как и VLESS, исполняет Xray-core (решение владельца 2026-11-16): ссылка уходит в ядро как есть.
        return ProtocolOutboundBuilders.vmess(
            uri = link,
            displayName = data.text("ps") ?: "VMess ${index + 1}",
            server = host,
            serverPort = port,
            uuid = uuid,
            security = data.text("scy") ?: "auto",
            alterId = data.number("aid") ?: 0,
            tls = TlsSettings(
                enabled = tlsEnabled,
                serverName = data.text("sni") ?: host,
                insecure = false, // Xray 26.x не умеет отключать проверку сертификата
                utlsFingerprint = data.text("fp"),
                realityPublicKey = data.text("pbk"),
                realityShortId = data.text("sid"),
                alpn = data.text("alpn").orEmpty()
                    .split(',')
                    .map(String::trim)
                    .filter(String::isNotBlank),
            ),
            transport = transport,
        ).withWarnings(
            if (data.boolean("allowInsecure") && data.text("pcs").isNullOrBlank()) {
                listOf(XRAY_INSECURE_WARNING)
            } else {
                emptyList()
            },
        ).withNotes(notes)
    }

    private fun parseShadowsocks(link: String, index: Int): ManagedServer {
        val body = link.substringAfter("ss://")
        val fragment = body.substringAfter('#', "")
        val beforeFragment = body.substringBefore('#')
        val rawQuery = beforeFragment.substringAfter('?', "")
        val shadowQuery = rawQuery.split('&').filter(String::isNotBlank).associate { part ->
            canonicalKey(decode(part.substringBefore('='))) to decode(part.substringAfter('=', ""))
        }
        if ("plugin" in shadowQuery) {
            throw ImportException("Shadowsocks plugin в URI пока не поддерживается.")
        }
        rejectForeignTransport(shadowQuery, "Shadowsocks")
        val notes = classifyParameters(shadowQuery, SHADOWSOCKS_QUERY_KEYS, "Shadowsocks")
        val withoutFragment = beforeFragment.substringBefore('?')
        val expanded = if ('@' in withoutFragment) withoutFragment else decodeBase64(withoutFragment)
        val credentialPart = expanded.substringBeforeLast('@')
        val serverPart = expanded.substringAfterLast('@', "")
        if (serverPart.isBlank()) throw ImportException("В Shadowsocks отсутствует сервер.")
        val credentials = decodeCredentials(credentialPart)
        val method = CoreLinkForms.shadowsocksMethod(credentials.substringBefore(':'))
        val password = credentials.substringAfter(':', "")
        if (method.isBlank() || password.isBlank()) {
            throw ImportException("В Shadowsocks отсутствуют method или password.")
        }
        val serverUri = URI("ss://placeholder@$serverPart")
        return ProtocolOutboundBuilders.shadowsocks(
            displayName = decode(fragment).ifBlank { "Shadowsocks ${index + 1}" },
            server = requireHost(serverUri),
            serverPort = requirePort(serverUri, 8388),
            method = method,
            password = password,
        ).withNotes(notes)
    }

    /**
     * `socks5://login:password@host:port#name` from the QR code of Zapret KVN for Windows (a computer that shares its VPN with the phones of the
     * home, owner 2026-12-17), and the v2rayN form `socks://base64(login:password)@host:port#name`. Only SOCKS5: the computer's port is SOCKS5.
     */
    private fun parseSocks(link: String, index: Int): ManagedServer {
        val body = link.substringAfter("://")
        val fragment = body.substringAfter('#', "")
        val beforeFragment = body.substringBefore('#').substringBefore('?').trimEnd('/')
        val credentialPart = if ('@' in beforeFragment) beforeFragment.substringBeforeLast('@') else ""
        val serverPart = beforeFragment.substringAfterLast('@')
        if (serverPart.isBlank()) throw ImportException("В SOCKS5 отсутствует сервер.")
        val credentials = when {
            credentialPart.isEmpty() -> ""
            ':' in decode(credentialPart) -> decode(credentialPart)
            else -> decodeBase64(credentialPart)
        }
        if (credentialPart.isNotEmpty() && ':' !in credentials) throw ImportException("В SOCKS5 логин и пароль записаны неверно.")
        val serverUri = URI("socks://placeholder@$serverPart")
        return ProtocolOutboundBuilders.socks(
            displayName = decode(fragment).ifBlank { "SOCKS5 ${index + 1}" },
            server = requireHost(serverUri),
            serverPort = requirePort(serverUri, 1080),
            username = credentials.substringBefore(':', ""),
            password = credentials.substringAfter(':', ""),
        )
    }

    private fun parseHysteria2(link: String, index: Int): ManagedServer {
        val uri = parseHysteria2Uri(link)
        val host = uri.host
        val query = uri.query
        rejectImpossibleTlsOptOut(query, "Hysteria2")
        val notes = classifyPreservedHysteria2Parameters(query)
        val password = decodeHysteria2Component(uri.rawUserInfo, "authentication")
            .takeIf(String::isNotEmpty)
            ?: query["auth"]?.takeIf(String::isNotEmpty)
            ?: throw ImportException("В Hysteria2 отсутствует пароль.")
        val obfsType = query["obfs"]?.trim()?.lowercase()?.takeIf(String::isNotBlank)
        if (obfsType != null && obfsType !in HYSTERIA2_SUPPORTED_OBFS_TYPES) {
            throw ImportException(
                "Hysteria2 obfs '$obfsType' не поддерживается официальным встроенным ядром.",
            )
        }
        val obfsPassword = query["obfspassword"]
        if (obfsType in HYSTERIA2_PASSWORD_OBFS_TYPES && obfsPassword.isNullOrEmpty()) {
            // Без пароля Salamander/Gecko не согласуется: сервер отвергал бы каждый пакет.
            throw ImportException("Hysteria2 obfs '$obfsType' требует obfs-password.")
        }
        val certificatePin = query["pinsha256"]
            ?.takeIf(String::isNotEmpty)
            ?.let(::normalizeCertificatePin)
        val insecure = query.boolean("insecure")
        if (insecure && certificatePin == null) {
            throw ImportException("Hysteria2 запрещает insecure без точного pinSHA256.")
        }
        val hopInterval = normalizeHysteria2HopInterval(query["hopinterval"])
        val minPacketSize = parseHysteria2PacketSize(query["minpacketsize"])
        val maxPacketSize = parseHysteria2PacketSize(query["maxpacketsize"])
        if (minPacketSize != null && maxPacketSize != null && minPacketSize > maxPacketSize) {
            throw ImportException("Hysteria2 содержит некорректный диапазон размера пакета.")
        }
        if (maxPacketSize != null && maxPacketSize > HYSTERIA2_MAX_PACKET_SIZE) {
            throw ImportException("Hysteria2 maxPacketSize превышает 2048 байт.")
        }
        if ((minPacketSize != null || maxPacketSize != null) && obfsType != "gecko") {
            throw ImportException("Hysteria2 min/max packet size допустимы только для Gecko.")
        }
        return ProtocolOutboundBuilders.hysteria2(
            displayName = decodeHysteria2Component(uri.rawFragment, "display name")
                .ifBlank { "Hysteria2 ${index + 1}" },
            server = host,
            serverPort = uri.firstPort,
            password = password,
            uri = uri.rawUri,
            tls = TlsSettings(
                enabled = true,
                serverName = query["sni"]?.takeIf(String::isNotEmpty) ?: host,
                insecure = insecure,
                echConfigPem = query["ech"]?.takeIf(String::isNotEmpty)?.let(::echConfigPem),
            ),
            obfsPassword = obfsPassword.takeIf { obfsType in HYSTERIA2_PASSWORD_OBFS_TYPES },
            obfsType = obfsType.takeIf { it in HYSTERIA2_PASSWORD_OBFS_TYPES },
            upMbps = parseHysteria2Mbps(query["up"], "up"),
            downMbps = parseHysteria2Mbps(query["down"], "down"),
            serverPorts = uri.serverPorts,
            hopInterval = hopInterval,
            certificateSha256 = certificatePin,
            obfsMinPacketSize = minPacketSize,
            obfsMaxPacketSize = maxPacketSize,
        ).withWarnings(insecureWarning(query)).withNotes(notes)
    }

    private data class Hysteria2Uri(
        val rawUri: String,
        val rawUserInfo: String,
        val host: String,
        val firstPort: Int,
        val serverPorts: List<String>,
        val query: Map<String, String>,
        val rawFragment: String,
    )

    /** java.net.URI rejects the official port-union authority (443,2000-3000). */
    private fun parseHysteria2Uri(link: String): Hysteria2Uri {
        if (link.any { it.isWhitespace() || it.isISOControl() }) {
            throw ImportException("Hysteria2 URI содержит управляющий символ или пробел.")
        }
        val body = link.substringAfter("://", "")
        if (body.isBlank()) throw ImportException("Некорректная Hysteria2 ссылка.")
        val rawFragment = body.substringAfter('#', "")
        val beforeFragment = body.substringBefore('#')
        val rawQuery = beforeFragment.substringAfter('?', "")
        if (';' in rawQuery) throw ImportException("Hysteria2 URI содержит некорректный query separator.")
        val authority = beforeFragment.substringBefore('?').substringBefore('/').trim()
        val at = authority.lastIndexOf('@')
        val rawUserInfo = if (at >= 0) authority.substring(0, at) else ""
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val (host, portUnion) = if (hostPort.startsWith('[')) {
            val close = hostPort.indexOf(']')
            if (close <= 1) throw ImportException("В Hysteria2 отсутствует корректный IPv6-сервер.")
            val remainder = hostPort.substring(close + 1)
            if (remainder == ":" || remainder.isNotEmpty() && !remainder.startsWith(':')) {
                throw ImportException("Hysteria2 содержит некорректный IPv6-порт.")
            }
            hostPort.substring(1, close) to remainder.removePrefix(":").ifBlank { "443" }
        } else {
            val colon = hostPort.indexOf(':')
            if (colon < 0) {
                hostPort to "443"
            } else {
                if (colon == 0 || colon == hostPort.lastIndex) {
                    throw ImportException("В Hysteria2 отсутствует корректный сервер или порт.")
                }
                hostPort.substring(0, colon) to hostPort.substring(colon + 1)
            }
        }
        val decodedHost = decodeHysteria2Component(host, "server")
        if (decodedHost.isBlank()) throw ImportException("В Hysteria2 отсутствует сервер.")
        val ports = parseHysteria2Ports(portUnion)
        val parsedQuery = linkedMapOf<String, String>()
        rawQuery.split('&').filter(String::isNotBlank).forEach { part ->
            val key = canonicalKey(decodeHysteria2QueryComponent(part.substringBefore('='), "query key"))
            val value = decodeHysteria2QueryComponent(part.substringAfter('=', ""), "query value")
            if (key in HYSTERIA2_QUERY_KEYS && key in parsedQuery) {
                throw ImportException("Hysteria2 URI неоднозначно повторяет параметр '$key'.")
            }
            parsedQuery[key] = value
        }
        return Hysteria2Uri(
            rawUri = link,
            rawUserInfo = rawUserInfo,
            host = decodedHost,
            firstPort = ports.firstPort,
            serverPorts = ports.serverPorts,
            query = parsedQuery,
            rawFragment = rawFragment,
        )
    }

    private fun decodeHysteria2Component(value: String, field: String): String =
        decodeHysteria2(value, field, query = false)

    private fun decodeHysteria2QueryComponent(value: String, field: String): String =
        decodeHysteria2(value, field, query = true)

    private fun decodeHysteria2(value: String, field: String, query: Boolean): String =
        try {
            URLDecoder.decode(
                if (query) value else value.replace("+", "%2B"),
                StandardCharsets.UTF_8.name(),
            )
        } catch (error: IllegalArgumentException) {
            throw ImportException("Hysteria2 URI содержит некорректную кодировку в поле $field.", error)
        }.also { decoded ->
            if (decoded.any { it.isISOControl() }) {
                throw ImportException("Hysteria2 URI содержит управляющий символ в поле $field.")
            }
        }

    private data class Hysteria2Ports(val firstPort: Int, val serverPorts: List<String>)

    private fun parseHysteria2Ports(value: String): Hysteria2Ports {
        val normalized = value.ifBlank { "443" }.split(',').map { rawPart ->
            val part = rawPart.trim()
            if (part.isEmpty()) throw ImportException("Hysteria2 содержит пустой UDP-порт.")
            val separator = if (':' in part) ':' else '-'
            if (separator == ':' && part.count { it == ':' } != 1) {
                throw ImportException("IPv6-адрес Hysteria2 должен быть заключён в квадратные скобки.")
            }
            val bounds = part.split(separator).map(String::trim)
            if (bounds.size !in 1..2) {
                throw ImportException("Hysteria2 содержит некорректный диапазон портов '$part'.")
            }
            val start = bounds[0].toIntOrNull()?.takeIf { it in 1..65535 }
            val end = if (bounds.size == 2) {
                bounds[1].toIntOrNull()?.takeIf { it in 1..65535 }
            } else {
                start
            }
            if (start == null || end == null || start > end) {
                throw ImportException("Hysteria2 содержит некорректный диапазон портов '$part'.")
            }
            if (start == end) start.toString() else "$start-$end"
        }
        val firstPort = normalized.first().substringBefore('-').toInt()
        return Hysteria2Ports(
            firstPort,
            normalized.takeIf { it.size > 1 || '-' in it.single() }.orEmpty(),
        )
    }

    private fun parseHysteria2Mbps(value: String?, field: String): Int? {
        if (value == null || value.isEmpty()) return null
        if (value.isBlank()) throw ImportException("Hysteria2 содержит некорректную скорость $field.")
        val fields = value.trim().split(Regex("\\s+"))
        if (fields.size !in 1..2) throw ImportException("Hysteria2 содержит некорректную скорость $field.")
        val amount = fields[0].toLongOrNull()?.takeIf { it >= 0 }
            ?: throw ImportException("Hysteria2 содержит некорректную скорость $field.")
        val (factor, divisor) = when (fields.getOrElse(1) { "mbps" }.lowercase()) {
            "bps", "b/s" -> 1L to 1_000_000L
            "kbps", "kb/s" -> 1L to 1_000L
            "mbps", "mb/s" -> 1L to 1L
            "gbps", "gb/s" -> 1_000L to 1L
            "tbps", "tb/s" -> 1_000_000L to 1L
            else -> throw ImportException("Hysteria2 содержит неизвестную единицу скорости $field.")
        }
        if (amount > Int.MAX_VALUE.toLong() / factor) {
            throw ImportException("Hysteria2 содержит слишком большую скорость $field.")
        }
        return (amount * factor / divisor).toInt()
    }

    private fun normalizeHysteria2HopInterval(value: String?): String? {
        val interval = value?.takeIf(String::isNotEmpty) ?: return null
        interval.toLongOrNull()?.let { seconds ->
            if (seconds !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                throw ImportException("Hysteria2 hopInterval не помещается в общий Android ABI-контракт.")
            }
            return if (seconds == 0L) null else "${seconds}s"
        }
        if (!HYSTERIA2_DURATION.matches(interval)) {
            throw ImportException("Hysteria2 содержит некорректный hopInterval.")
        }
        val unsigned = interval.removePrefix("-").removePrefix("+")
        val nanoseconds = HYSTERIA2_DURATION_PART.findAll(unsigned).fold(BigDecimal.ZERO) { total, match ->
            val amount = match.groupValues[1].toBigDecimal()
            val multiplier = when (match.groupValues[2]) {
                "ns" -> BigDecimal.ONE
                "us", "µs", "μs" -> BigDecimal("1000")
                "ms" -> BigDecimal("1000000")
                "s" -> BigDecimal("1000000000")
                "m" -> BigDecimal("60000000000")
                "h" -> BigDecimal("3600000000000")
                else -> error("Duration regex and unit table diverged")
            }
            total + amount * multiplier
        }
        if (nanoseconds > BigDecimal(Long.MAX_VALUE)) {
            throw ImportException("Hysteria2 содержит слишком большой hopInterval.")
        }
        return interval.takeIf { nanoseconds >= BigDecimal.ONE }
    }

    private fun parseHysteria2PacketSize(value: String?): Int? {
        val text = value?.trim()?.takeIf(String::isNotBlank) ?: return null
        val size = text.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw ImportException("Hysteria2 содержит некорректный размер пакета.")
        return size.takeIf { it != 0 }
    }

    private fun normalizeCertificatePin(value: String): String {
        val normalized = value.trim().lowercase().replace(":", "").replace("-", "")
        if (normalized.length != 64 || normalized.any { it !in "0123456789abcdef" }) {
            throw ImportException("Hysteria2 pinSHA256 должен содержать ровно 32 байта SHA-256.")
        }
        return normalized
    }

    private fun echConfigPem(value: String): String {
        val compact = value.filterNot(Char::isWhitespace)
        val decoded = runCatching { Base64.getUrlDecoder().decode(compact) }
            .recoverCatching { Base64.getDecoder().decode(compact) }
            .getOrElse { throw ImportException("Hysteria2 ECH содержит некорректный base64.", it) }
        if (decoded.isEmpty()) throw ImportException("Hysteria2 ECH пуст.")
        val encoded = Base64.getEncoder().encodeToString(decoded)
        return "-----BEGIN ECH CONFIGS-----\n$encoded\n-----END ECH CONFIGS-----"
    }

    private fun parseTuic(link: String, index: Int): ManagedServer {
        val uri = URI(link)
        val host = requireHost(uri)
        val query = query(uri)
        rejectImpossibleTlsOptOut(query, "TUIC")
        val notes = classifyParameters(query, TUIC_QUERY_KEYS, "TUIC")
        val warnings = rejectCertificatePinning(query, "TUIC")
        val credentials = decode(uri.rawUserInfo)
        val uuid = credentials.substringBefore(':').takeIf(String::isNotBlank)
            ?: throw ImportException("В TUIC отсутствует UUID.")
        val password = credentials.substringAfter(':', "").takeIf(String::isNotBlank)
            ?: throw ImportException("В TUIC отсутствует пароль.")
        return ProtocolOutboundBuilders.tuic(
            displayName = displayName(uri, "TUIC ${index + 1}"),
            server = host,
            serverPort = requirePort(uri, 443),
            uuid = uuid,
            password = password,
            congestionControl = query["congestioncontrol"],
            udpRelayMode = query["udprelaymode"],
            zeroRttHandshake = query.boolean("zerortthandshake"),
            heartbeat = query["heartbeat"],
            tls = TlsSettings(
                enabled = true,
                serverName = query["sni"] ?: host,
                insecure = query.boolean("allow_insecure") ||
                    query.boolean("allowInsecure") ||
                    query.boolean("insecure"),
                alpn = query.csv("alpn"),
            ),
        ).withWarnings(warnings).withNotes(notes)
    }

    private fun decodeCredentials(value: String): String {
        val decoded = decode(value)
        return if (':' in decoded) decoded else decodeBase64(value)
    }

    private fun tls(
        query: Map<String, String>,
        host: String,
        defaultEnabled: Boolean = false,
    ): TlsSettings {
        val security = query["security"]?.lowercase()?.takeIf(String::isNotBlank)
        if (security != null && security !in KNOWN_SECURITY_MODES) {
            // Неизвестный режим иначе прочитался бы как «без TLS», и ссылка,
            // обещавшая шифрование, молча дала бы открытый канал.
            throw ImportException("Режим security '$security' не поддерживается.")
        }
        val enabled = defaultEnabled || security == "tls" || security == "reality"
        return TlsSettings(
            enabled = enabled,
            serverName = query["sni"] ?: if (enabled) host else null,
            insecure = query.boolean("insecure"),
            utlsFingerprint = query["fp"],
            realityPublicKey = query["pbk"],
            realityShortId = query["sid"],
            alpn = query.csv("alpn"),
        )
    }

    private fun transport(
        query: Map<String, String>,
    ): TransportSettings? = when (
        val type = query["type"]?.lowercase().orEmpty()
    ) {
        "", "tcp", "raw" -> null
        "ws", "http", "httpupgrade" -> TransportSettings(
            type = type,
            path = query["path"],
            host = query["host"],
        )
        "grpc" -> TransportSettings(
            type = type,
            serviceName = query["servicename"],
        )
        "xhttp", "splithttp" -> TransportSettings(
            type = "xhttp",
            path = query["path"],
            host = query["host"],
            mode = query["mode"],
            xhttpOptions = XtlsXhttpExtraConverter.convert(query["extra"]),
        )
        else -> throw ImportException("Transport '$type' пока не поддерживается.")
    }

    private fun query(uri: URI): Map<String, String> = uri.rawQuery
        .orEmpty()
        .split('&')
        .filter(String::isNotBlank)
        .associate { part ->
            val key = canonicalKey(decode(part.substringBefore('=')))
            val value = decode(part.substringAfter('=', ""))
            key to value
        }

    /**
     * Панели пишут одно и то же имя по-разному: `allowInsecure`, `allow_insecure`,
     * `skip-cert-verify`. Классифицировать нужно смысл, а не написание, поэтому имя
     * сводится к нижнему регистру без разделителей и затем к каноническому синониму.
     */
    private fun canonicalKey(raw: String): String {
        val normalized = raw.trim().lowercase().filterNot { it == '-' || it == '_' }
        return KEY_ALIASES[normalized] ?: normalized
    }

    /**
     * Вердикт по параметру определяет его класс, а не знакомство парсера с именем.
     *
     * Исполнимое переносится в конфигурацию, всё остальное теряется с поимённым
     * предупреждением в preview. Отказ остаётся за отдельными проверками: они
     * названы поимённо и срабатывают на параметр, который меняет шифрование,
     * доверие или вид трафика на проводе.
     *
     * Отказ по незнакомому имени пробовался и не работает: панели постоянно
     * добавляют собственные параметры (`spx`, `fm`), каждый из них
     * ломал импорт рабочей ссылки, а перечислить их заранее нельзя. Ни один
     * эталонный клиент так не делает, и спецификация Hysteria2 прямо разрешает
     * чужие параметры, требуя лишь не полагаться на них.
     */
    private fun classifyParameters(
        query: Map<String, String>,
        executable: Set<String>,
        protocol: String,
    ): List<String> {
        val dropped = query.keys.filterNot(executable::contains).sorted()
        return if (dropped.isEmpty()) {
            emptyList()
        } else {
            listOf(
                "$protocol: параметры не переносятся в sing-box и не применены — " +
                    "${dropped.joinToString()}.",
            )
        }
    }

    /**
     * Hysteria2 is different from the translating importers above: the exact
     * share URI is retained in the outbound and parsed again by the embedded
     * official core. Unknown parameters therefore remain available to newer
     * cores even when the current core does not interpret them.
     */
    private fun classifyPreservedHysteria2Parameters(
        query: Map<String, String>,
    ): List<String> {
        val unknown = query.keys.filterNot(HYSTERIA2_QUERY_KEYS::contains).sorted()
        return if (unknown.isEmpty()) {
            emptyList()
        } else {
            listOf(
                "Hysteria2: параметры сохранены в исходной URI; текущее ядро может их игнорировать — " +
                    "${unknown.joinToString()}.",
            )
        }
    }

    /**
     * Пиннинг сертификата перевести нельзя: hysteria2 закрепляет весь сертификат,
     * а sing-box — только публичный ключ.
     *
     * Когда пин стоит рядом с `insecure`, проверка сертификата отключена самой
     * ссылкой, и пин уже ничего не добавляет: отказ отнял бы у пользователя
     * рабочий сервер, ничего не защитив. Пин без `insecure` — другое дело: там он
     * единственная аутентификация сервера, и потерять его молча нельзя.
     */
    private fun rejectCertificatePinning(
        query: Map<String, String>,
        protocol: String,
    ): List<String> {
        if (query["pinsha256"].isNullOrBlank()) return emptyList()
        if (query.boolean("insecure")) {
            return listOf(
                "$protocol: закрепление сертификата (pinSHA256) не перенесено, " +
                    "проверка сертификата отключена самой ссылкой.",
            )
        }
        throw ImportException(
            "$protocol закрепляет сертификат (pinSHA256): sing-box закрепляет только " +
                "публичный ключ, поэтому ссылку нельзя перенести без потери проверки.",
        )
    }

    /**
     * VMess-payload — чужой формат, который переводится в sing-box, а не сохраняется
     * как есть, поэтому к его полям применяется то же правило классов, что и к query.
     */
    private fun classifyFields(
        data: JsonObject,
        executable: Set<String>,
        protocol: String,
    ): List<String> {
        val keys = data.keys.map { it.lowercase() }
        val dropped = keys.filterNot(executable::contains).sorted()
        return if (dropped.isEmpty()) {
            emptyList()
        } else {
            listOf(
                "$protocol: поля не переносятся в sing-box и не применены — " +
                    "${dropped.joinToString()}.",
            )
        }
    }

    private fun displayName(uri: URI, fallback: String): String =
        decode(uri.rawFragment.orEmpty()).ifBlank { fallback }

    /** Ссылка ослабляет проверку сертификата — это нельзя применить беззвучно. */
    private fun insecureWarning(query: Map<String, String>): List<String> =
        if (query.boolean("insecure")) {
            listOf("Ссылка отключает проверку сертификата сервера.")
        } else {
            emptyList()
        }

    /**
     * `headerType=none` — пустая операция, а любой другой тип меняет вид трафика
     * на проводе, и подключение с ним не встанет: sing-box такой обфускации не имеет.
     */
    private fun rejectHeaderObfuscation(query: Map<String, String>, protocol: String): List<String> {
        val header = query["headertype"]?.lowercase()?.takeIf(String::isNotBlank) ?: return emptyList()
        if (header == "none") return emptyList()
        throw ImportException("$protocol с обфускацией заголовком '$header' не поддерживается.")
    }

    /**
     * У QUIC-протоколов TLS обязателен, поэтому `security=tls` — тавтология и шум.
     * А `security=none` описывает соединение, которого не бывает: такую ссылку
     * молча импортировать нельзя — она обещает не то, что произойдёт.
     */
    private fun rejectImpossibleTlsOptOut(query: Map<String, String>, protocol: String) {
        val security = query["security"]?.lowercase()?.takeIf(String::isNotBlank) ?: return
        if (security == "tls") return
        throw ImportException(
            "$protocol работает только поверх TLS, а ссылка объявляет security='$security'.",
        )
    }

    /** У Shadowsocks `type` задаёт транспорт, а не косметику: чужой транспорт не молчим. */
    private fun rejectForeignTransport(query: Map<String, String>, protocol: String): List<String> {
        val type = query["type"]?.lowercase()?.takeIf(String::isNotBlank) ?: return emptyList()
        if (type == "tcp") return emptyList()
        throw ImportException("$protocol transport '$type' пока не поддерживается.")
    }

    private fun ManagedServer.withWarnings(warnings: List<String>): ManagedServer =
        if (warnings.isEmpty()) this else copy(importWarnings = (importWarnings + warnings).distinct())

    private fun ManagedServer.withNotes(notes: List<String>): ManagedServer =
        if (notes.isEmpty()) this else copy(importNotes = (importNotes + notes).distinct())

    private fun Map<String, String>.boolean(key: String): Boolean =
        this[key]?.trim()?.lowercase() in setOf("1", "true", "yes", "on")

    private fun Map<String, String>.csv(key: String): List<String> =
        this[key].orEmpty().split(',').map(String::trim).filter(String::isNotBlank)

    private fun requireHost(uri: URI): String = uri.host
        ?.takeIf(String::isNotBlank)
        ?.removeSurrounding("[", "]")
        ?: throw ImportException("В ссылке отсутствует сервер.")

    private fun requirePort(uri: URI, defaultPort: Int): Int = when {
        uri.port == -1 -> defaultPort
        uri.port in 1..65535 -> uri.port
        else -> throw ImportException("В ссылке отсутствует корректный порт.")
    }

    /** Генераторы пишут ключи VMess и `allowInsecure`, и `allowinsecure`. */
    private fun JsonObject.text(key: String): String? {
        val entry = this[key] ?: entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        return (entry as? JsonPrimitive)?.contentOrNull
    }

    /** Генераторы пишут флаги и строкой, и числом, и булевым литералом. */
    private fun JsonObject.boolean(key: String): Boolean =
        text(key)?.lowercase() in setOf("1", "true", "yes", "on")

    private fun JsonObject.number(key: String): Int? {
        val entry = this[key] ?: entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        val primitive = entry as? JsonPrimitive ?: return null
        return primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
    }

    private val XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")

    /** Синонимы приводятся к одному имени, чтобы класс не зависел от написания. */
    private val KEY_ALIASES = mapOf(
        "servername" to "sni",
        "peer" to "sni",
        "allowinsecure" to "insecure",
        "skipcertverify" to "insecure",
        "publickey" to "pbk",
        "shortid" to "sid",
        "fingerprint" to "fp",
        "spiderx" to "spx",
        "upmbps" to "up",
        "upbps" to "up",
        "downmbps" to "down",
        "downbps" to "down",
        "obfspassword" to "obfspassword",
        "congestioncontroller" to "congestioncontrol",
        "heartbeatinterval" to "heartbeat",
        "reducertt" to "zerortthandshake",
        "tcpfastopen" to "tfo",
        "fastopen" to "tfo",
        "mport" to "ports",
        "pinsha256" to "pinsha256",
        "pinnedpeercertsha256" to "pcs",
        "verifypeercertbyname" to "vcn",
    )

    private val KNOWN_SECURITY_MODES = setOf("none", "tls", "reality")
    private val TRANSPORT_QUERY_KEYS = setOf(
        "type", "path", "host", "servicename", "mode", "extra",
    )
    private val TLS_QUERY_KEYS = setOf(
        "security", "sni", "insecure", "fp", "pbk", "sid", "alpn",
    )

    private val VLESS_QUERY_KEYS = TRANSPORT_QUERY_KEYS + TLS_QUERY_KEYS +
        setOf("flow", "encryption", "headertype", "pcs", "vcn")
    private val TROJAN_QUERY_KEYS = TRANSPORT_QUERY_KEYS + TLS_QUERY_KEYS + setOf("headertype")
    private val SHADOWSOCKS_QUERY_KEYS = setOf("type")
    private val HYSTERIA2_QUERY_KEYS = setOf(
        "auth", "sni", "insecure", "obfs", "obfspassword", "up", "down",
        "pinsha256", "ech", "hopinterval", "minpacketsize", "maxpacketsize",
    )

    private val TUIC_QUERY_KEYS = setOf(
        "sni", "insecure", "alpn", "congestioncontrol", "udprelaymode",
        "zerortthandshake", "heartbeat",
    )
    private val VMESS_FIELDS = setOf(
        "v", "ps", "add", "port", "id", "aid", "scy", "net", "path", "host", "type",
        "extra", "tls", "sni", "allowinsecure", "fp", "alpn", "pbk", "sid",
    )

}

class AndroidImportReader(private val context: Context) {
    fun readDocument(uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw ImportException("Не удалось открыть выбранный файл.")
        return try {
            input.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_IMPORT_BYTES) {
                        throw ImportException("Файл больше 4 МБ.")
                    }
                    output.write(buffer, 0, count)
                }
                output.toString(StandardCharsets.UTF_8.name())
            }
        } catch (error: IOException) {
            throw ImportException("Ошибка чтения выбранного файла.", error)
        }
    }

    fun readClipboardAfterUserAction(): String {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
            ?: throw ImportException("Буфер обмена недоступен.")
        val clip = clipboard.primaryClip
            ?: throw ImportException("Буфер обмена пуст.")
        if (clip.itemCount == 0) throw ImportException("Буфер обмена пуст.")
        val text = buildList {
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).coerceToText(context)?.toString()
                    ?.takeIf(String::isNotBlank)
                    ?.let(::add)
            }
        }.joinToString("\n")
        if (text.isBlank()) throw ImportException("В буфере нет текста.")
        if (text.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES) {
            throw ImportException("Текст в буфере больше 4 МБ.")
        }
        return text
    }

    fun readSingleQrImage(uri: Uri): String {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = context.contentResolver.openInputStream(uri)
            ?: throw ImportException("Не удалось открыть выбранное изображение.")
        boundsStream.use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            throw ImportException("Выбранный файл не является изображением.")
        }
        var sample = 1
        while (options.outWidth / sample > MAX_QR_IMAGE_SIDE || options.outHeight / sample > MAX_QR_IMAGE_SIDE) {
            sample *= 2
        }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw ImportException("Не удалось декодировать изображение.")
        return try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val binary = BinaryBitmap(
                HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels)),
            )
            val values = runCatching { QRCodeMultiReader().decodeMultiple(binary).map { it.text.trim() } }
                .getOrDefault(emptyList())
                .filter(String::isNotBlank)
            when (values.size) {
                1 -> values.single()
                0 -> throw ImportException("На изображении не найден корректный QR-код.")
                else -> throw ImportException("На изображении должен быть ровно один QR-код.")
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun documentDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.take(MAX_DISPLAY_NAME_LENGTH)
        }
    }.getOrNull() ?: uri.lastPathSegment
        ?.substringAfterLast('/')
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.take(MAX_DISPLAY_NAME_LENGTH)

    private companion object {
        const val MAX_IMPORT_BYTES = 4 * 1024 * 1024
        const val MAX_DISPLAY_NAME_LENGTH = 160
        const val MAX_QR_IMAGE_SIDE = 2048
    }
}

internal fun decodeBase64(input: String): String {
    val compact = input.filterNot(Char::isWhitespace)
    val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
    val decoder = if ('-' in padded || '_' in padded) Base64.getUrlDecoder() else Base64.getDecoder()
    return String(decoder.decode(padded), Charsets.UTF_8)
}

private fun decode(value: String): String =
    URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
