package io.github.zapretkvn.android.importer

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * A subscription written as Xray JSON (a config, a list of configs or a list of outbounds) read as share links.
 *
 * The app and the embedded core know a server by its share link, so each outbound is written as the link of its protocol and goes
 * through [ShareLinkParser] with every check a link has. Both forms of the settings are read: nested (`vnext` / `servers`) and flat
 * (Xray 26.12 knows only this one), and both names of the renamed fields (`network`/`method`, REALITY `publicKey`/`password`).
 *
 * What a link cannot carry: a field that changes encryption, trust or the look of the traffic refuses this server with its name, so
 * nothing is dropped behind the user's back; a field that only tunes the client becomes a note.
 * The Windows app reads the same subscriptions in `Kvn.Import/SubscriptionPayload.Json.cs`.
 */
internal object XrayJsonLinks {
    data class Entry(val link: String?, val refusal: String?, val notes: List<String>)

    /** The servers of [root], or null when it is not Xray JSON (a sing-box config, a list of links, anything else). */
    fun read(root: JsonElement): List<Entry>? {
        val documents = when (root) {
            is JsonArray -> root.map { it as? JsonObject ?: UNREADABLE }
            is JsonObject -> listOf(root)
            else -> return null
        }
        if (documents.isEmpty()) return null
        val lists = documents.map { document ->
            if (document.text("protocol") != null && document["settings"] is JsonObject) {
                listOf(document)
            } else {
                (document["outbounds"] as? JsonArray)?.map { it as? JsonObject ?: UNREADABLE } ?: listOf(UNREADABLE)
            }
        }
        // sing-box names the protocol in "type", so a text without a single "protocol" is not Xray's.
        if (lists.none { outbounds -> outbounds.any { it.text("protocol") != null } }) return null
        val servers = documents.zip(lists).flatMap { (document, outbounds) ->
            val proxies = outbounds.filterNot { it.text("protocol")?.lowercase() in SERVICE_PROTOCOLS }
            val title = document.text("remarks").takeIf { document["outbounds"] is JsonArray }
            proxies.map { outbound ->
                val tag = outbound.text("tag")
                // A list of whole configs names the server in "remarks"; every outbound there has the tag "proxy".
                outbound to when {
                    title == null -> tag
                    proxies.size == 1 || tag == null -> title
                    else -> "$title · $tag"
                }
            }
        }
        return servers.map { (outbound, name) ->
            val notes = mutableListOf<String>()
            try {
                Entry(link(outbound, name.orEmpty(), notes), null, notes)
            } catch (refused: ImportException) {
                Entry(null, refused.message, emptyList())
            }
        }
    }

    private fun link(outbound: JsonObject, name: String, notes: MutableList<String>): String {
        val protocol = outbound.text("protocol")?.lowercase()
            ?: throw ImportException("Xray JSON: у одной из записей нет protocol.")
        if ((outbound["proxySettings"] as? JsonObject)?.text("tag") != null) {
            throw ImportException("Xray JSON: сервер, который идёт через другой сервер (proxySettings), не поддерживается.")
        }
        val stream = outbound["streamSettings"] as? JsonObject ?: JsonObject(emptyMap())
        if (protocol == "hysteria") return hysteria(outbound, stream, name)
        val server = server(outbound, protocol)
        val label = LABELS[protocol] ?: throw ImportException("Xray JSON: протокол '$protocol' не поддерживается.")
        if ((outbound["mux"] as? JsonObject)?.flag("enabled") == true) notes += "$label: mux из Xray JSON не применён."
        return when (protocol) {
            "vless" -> {
                val query = stream(stream, label, notes)
                query["encryption"] = server.text("encryption") ?: "none"
                server.text("flow")?.let { query["flow"] = it }
                "vless://${encode(server.required("id", label))}@${authority(server, label)}${tail(query, name)}"
            }
            "trojan" -> "trojan://${encode(server.required("password", label))}@${authority(server, label)}" +
                tail(stream(stream, label, notes), name)
            "vmess" -> vmess(server, stream(stream, label, notes), name)
            "shadowsocks" -> {
                plain(stream, label)
                val credentials = "${server.required("method", label)}:${server.required("password", label)}"
                "ss://${base64(credentials)}@${authority(server, label)}${tail(emptyMap(), name)}"
            }
            else -> {
                plain(stream, label)
                val user = server.text("user")
                val credentials = if (user == null) "" else "${encode(user)}:${encode(server.text("pass").orEmpty())}@"
                "socks5://$credentials${authority(server, label)}${tail(emptyMap(), name)}"
            }
        }
    }

    /** The one server of an outbound as flat fields, whichever form it was written in. */
    private fun server(outbound: JsonObject, protocol: String): JsonObject {
        val settings = outbound["settings"] as? JsonObject ?: throw ImportException("Xray JSON: у сервера '$protocol' нет settings.")
        if (settings.text("address") != null) return settings
        val servers = (settings["vnext"] ?: settings["servers"]) as? JsonArray
        val server = servers?.singleOrNull() as? JsonObject
            ?: throw ImportException("Xray JSON: у '$protocol' должен быть ровно один сервер с адресом.")
        val users = (server["users"] as? JsonArray).orEmpty()
        if (users.size > 1) throw ImportException("Xray JSON: у '$protocol' должен быть ровно один пользователь.")
        return JsonObject(server - "users" + ((users.singleOrNull() as? JsonObject)?.minus(setOf("address", "port")).orEmpty()))
    }

    private fun vmess(server: JsonObject, query: Map<String, String>, name: String): String {
        val network = query.getValue("type")
        val payload = buildJsonObject {
            put("v", "2")
            put("ps", name)
            put("add", server.required("address", "VMess"))
            put("port", port(server, "VMess"))
            put("id", server.required("id", "VMess"))
            put("aid", server.number("alterId") ?: 0)
            put("scy", server.text("security") ?: "auto")
            put("net", network)
            // The link has one field for the header of tcp, the mode of xhttp and the multi mode of gRPC.
            query["mode"]?.let { put("type", it) }
            query["host"]?.let { put("host", it) }
            (query["path"] ?: query["serviceName"])?.let { put("path", it) }
            query["extra"]?.let { put("extra", it) }
            put("tls", query.getValue("security").takeUnless { it == "none" }.orEmpty())
            // Without a name in the link the core would take the one of the transport; Xray takes the address.
            if (query["security"] != "none" && "sni" !in query) put("sni", server.required("address", "VMess"))
            for (key in listOf("sni", "fp", "alpn", "pbk", "sid", "spx", "pcs", "vcn")) query[key]?.let { put(key, it) }
            if (query["allowInsecure"] == "1") put("allowInsecure", true)
        }
        return "vmess://${base64(payload.toString())}"
    }

    /** Transport and TLS as the query of a share link. */
    private fun stream(stream: JsonObject, label: String, notes: MutableList<String>): LinkedHashMap<String, String> {
        val query = linkedMapOf<String, String>()
        refuse(stream, label, "finalmask")
        val network = when (val raw = (stream.text("method") ?: stream.text("network") ?: "tcp").lowercase()) {
            "raw" -> "tcp"
            "splithttp" -> "xhttp"
            "websocket" -> "ws"
            else -> raw
        }
        query["type"] = network
        val transport = stream.section(*TRANSPORT_SECTIONS[network].orEmpty())
        when (network) {
            "tcp" -> (transport["header"] as? JsonObject)?.text("type")?.let { query["headerType"] = it }
            "ws", "httpupgrade" -> {
                val headers = transport["headers"] as? JsonObject
                val host = headers?.entries?.firstOrNull { it.key.equals("Host", ignoreCase = true) }?.value
                query["path"] = transport.text("path") ?: "/"
                (transport.text("host") ?: (host as? JsonPrimitive)?.contentOrNull)?.let { query["host"] = it }
                if (headers.orEmpty().keys.any { !it.equals("Host", ignoreCase = true) }) {
                    throw ImportException("$label: дополнительные заголовки $network из Xray JSON не поддерживаются.")
                }
            }
            "grpc" -> {
                transport.text("serviceName")?.let { query["serviceName"] = it }
                transport.text("authority")?.let { query["authority"] = it }
                if (transport.flag("multiMode")) query["mode"] = "multi"
            }
            "xhttp" -> {
                query["path"] = transport.text("path") ?: "/"
                transport.text("host")?.let { query["host"] = it }
                transport.text("mode")?.let { query["mode"] = it }
                // Xray takes everything but host, path and mode from "extra" when it is there, and from the section itself otherwise.
                val extra = transport["extra"] as? JsonObject
                    ?: JsonObject(transport.filter { it.key !in XHTTP_LINK_FIELDS && it.value !is JsonNull })
                if (extra.isNotEmpty()) query["extra"] = extra.toString()
            }
            // The link parser names the transports the core removed and refuses the ones it does not know.
        }
        val security = stream.text("security")?.lowercase() ?: "none"
        query["security"] = security
        when (security) {
            "tls" -> {
                val tls = stream.section("tlsSettings")
                refuse(tls, label, "echConfigList")
                refuse(tls, label, "certificates")
                common(tls, query)
                (tls["alpn"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotEmpty() }
                    ?.let { query["alpn"] = it.joinToString(",") } ?: tls.text("alpn")?.let { query["alpn"] = it }
                tls.text("pinnedPeerCertSha256")?.let { query["pcs"] = it }
                tls.text("verifyPeerCertByName")?.let { query["vcn"] = it }
                if (tls.flag("allowInsecure")) query["allowInsecure"] = "1"
            }
            "reality" -> {
                val reality = stream.section("realitySettings")
                common(reality, query)
                query["pbk"] = reality.text("password") ?: reality.text("publicKey")
                    ?: throw ImportException("$label: для REALITY нужен publicKey, а в Xray JSON его нет.")
                reality.text("shortId")?.let { query["sid"] = it }
                reality.text("spiderX")?.let { query["spx"] = it }
                reality.text("mldsa65Verify")?.let { query["pqv"] = it }
            }
        }
        val sockopt = stream["sockopt"] as? JsonObject
        if (sockopt?.text("dialerProxy") != null) notes += "$label: цепочка sockopt.dialerProxy из Xray JSON не применена."
        return query
    }

    private fun common(tls: JsonObject, query: MutableMap<String, String>) {
        tls.text("serverName")?.let { query["sni"] = it }
        tls.text("fingerprint")?.let { query["fp"] = it }
    }

    /** Xray's own Hysteria2 outbound for the official Hysteria core, which starts from an `hy2://` link. */
    private fun hysteria(outbound: JsonObject, stream: JsonObject, name: String): String {
        val label = "Hysteria2"
        val server = server(outbound, "hysteria")
        val own = stream.section("hysteriaSettings")
        val tls = stream.section("tlsSettings")
        val mask = stream["finalmask"] as? JsonObject ?: JsonObject(emptyMap())
        val quic = mask["quicParams"] as? JsonObject ?: JsonObject(emptyMap())
        if ((server.number("version") ?: own.number("version") ?: 2) != 2) throw ImportException("$label: поддерживается только version 2.")
        if (stream.text("security")?.lowercase() !in setOf(null, "tls")) throw ImportException("$label работает только поверх TLS.")
        for (key in listOf("echConfigList", "verifyPeerCertByName", "certificates")) refuse(tls, label, key)
        val query = linkedMapOf<String, String>()
        tls.text("serverName")?.let { query["sni"] = it }
        val pins = tls.text("pinnedPeerCertSha256")?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        if (pins.size > 1) throw ImportException("$label: несколько закреплённых сертификатов не поддерживаются.")
        // In Xray a pin replaces the check of the chain; the official client says the same as insecure=1 with pinSHA256.
        if (pins.isNotEmpty() || tls.flag("allowInsecure")) query["insecure"] = "1"
        pins.singleOrNull()?.let { query["pinSHA256"] = it.replace(":", "").lowercase() }
        val masks = (mask["udp"] as? JsonArray).orEmpty()
        if (masks.size > 1 || (mask["tcp"] as? JsonArray).orEmpty().isNotEmpty()) throw ImportException("$label: такая маскировка (finalmask) не поддерживается.")
        (masks.singleOrNull() as? JsonObject)?.let { one ->
            if (one.text("type")?.lowercase() != "salamander") throw ImportException("$label: маскировка '${one.text("type")}' не поддерживается.")
            query["obfs"] = "salamander"
            query["obfs-password"] = (one["settings"] as? JsonObject)?.text("password")
                ?: throw ImportException("$label: у salamander нет пароля.")
        }
        val congestion = quic.text("congestion")?.lowercase()
        if (congestion !in setOf(null, "bbr", "brutal")) throw ImportException("$label: congestion '$congestion' не поддерживается.")
        mbps(quic.text("brutalUp") ?: own.text("up"), label)?.let { query["up"] = it.toString() }
        mbps(quic.text("brutalDown") ?: own.text("down"), label)?.let { query["down"] = it.toString() }
        val hop = quic["udpHop"] as? JsonObject ?: own["udphop"] as? JsonObject
        val ports = hop?.text("ports")?.filterNot(Char::isWhitespace) ?: port(server, label).toString()
        if (',' in ports || '-' in ports) {
            ((hop?.get("interval") as? JsonObject)?.text("from") ?: hop?.text("interval"))?.substringBefore('-')?.trim()?.toIntOrNull()
                ?.takeIf { it > 0 }?.let { query["hop_interval"] = "${it}s" }
        }
        val auth = own.text("auth") ?: throw ImportException("$label: нет hysteriaSettings.auth.")
        return "hy2://${encode(auth)}@${host(server, label)}:$ports/${tail(query, name)}"
    }

    /** Xray's bandwidth ("100 mbps", "1g"; binary multiples of bits) as the whole Mbit/s of the link. */
    private fun mbps(value: String?, label: String): Int? {
        val text = value?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
        val number = text.takeWhile { it.isDigit() || it == '.' }
        val factor = when (text.drop(number.length).trim()) {
            "", "b", "bps" -> 1.0
            "k", "kb", "kbps" -> 1024.0
            "m", "mb", "mbps" -> 1024.0 * 1024
            "g", "gb", "gbps" -> 1024.0 * 1024 * 1024
            "t", "tb", "tbps" -> 1024.0 * 1024 * 1024 * 1024
            else -> null
        }
        val amount = number.toDoubleOrNull()
        if (factor == null || amount == null) throw ImportException("$label: непонятная скорость '$value'.")
        return (amount * factor / 1_000_000).takeIf { it > 0 }?.let { max(1, it.roundToInt()) }
    }

    /** Shadowsocks and SOCKS links describe a plain TCP server: any other transport would be silently lost. */
    private fun plain(stream: JsonObject, label: String) {
        refuse(stream, label, "finalmask")
        val network = (stream.text("method") ?: stream.text("network"))?.lowercase()
        val security = stream.text("security")?.lowercase()
        if (network !in setOf(null, "tcp", "raw") || security !in setOf(null, "none")) {
            throw ImportException("$label поверх ${listOfNotNull(network, security).joinToString(" и ")} не поддерживается.")
        }
    }

    private fun refuse(at: JsonObject, label: String, key: String) {
        val value = at[key] ?: return
        val empty = value is JsonNull || (value as? JsonArray)?.isEmpty() == true || (value as? JsonObject)?.isEmpty() == true ||
            (value as? JsonPrimitive)?.contentOrNull?.isBlank() == true
        if (!empty) throw ImportException("$label: настройка $key из Xray JSON не поддерживается.")
    }

    private fun authority(server: JsonObject, label: String): String = "${host(server, label)}:${port(server, label)}"

    private fun host(server: JsonObject, label: String): String {
        val address = server.required("address", label).removeSurrounding("[", "]")
        if (address.any { it.isWhitespace() || it in "/?#@" }) throw ImportException("$label: неверный адрес сервера.")
        return if (':' in address) "[$address]" else address
    }

    private fun port(server: JsonObject, label: String): Int =
        server.number("port")?.takeIf { it in 1..65535 } ?: throw ImportException("$label: в Xray JSON нет порта сервера.")

    private fun tail(query: Map<String, String>, name: String): String = buildString {
        if (query.isNotEmpty()) append(query.entries.joinToString("&", "?") { "${it.key}=${encode(it.value)}" })
        if (name.isNotEmpty()) append('#').append(encode(name))
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun base64(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray())

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)

    private fun JsonObject.required(key: String, label: String): String =
        text(key) ?: throw ImportException("$label: в Xray JSON нет поля $key.")

    private fun JsonObject.number(key: String): Int? = text(key)?.toIntOrNull()

    private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true

    private fun JsonObject.section(vararg names: String): JsonObject =
        names.firstNotNullOfOrNull { this[it] as? JsonObject } ?: JsonObject(emptyMap())

    /** Stands for an element that is not an object: it has no protocol, so it is refused and counted like any other. */
    private val UNREADABLE = JsonObject(emptyMap())
    private val SERVICE_PROTOCOLS = setOf("freedom", "blackhole", "dns", "loopback")
    private val LABELS = mapOf(
        "vless" to "VLESS", "vmess" to "VMess", "trojan" to "Trojan", "shadowsocks" to "Shadowsocks", "socks" to "SOCKS5",
    )
    private val TRANSPORT_SECTIONS = mapOf(
        "tcp" to arrayOf("rawSettings", "tcpSettings"),
        "ws" to arrayOf("wsSettings"),
        "httpupgrade" to arrayOf("httpupgradeSettings"),
        "grpc" to arrayOf("grpcSettings"),
        "xhttp" to arrayOf("xhttpSettings", "splithttpSettings"),
    )
    private val XHTTP_LINK_FIELDS = setOf("host", "path", "mode", "extra")
}
