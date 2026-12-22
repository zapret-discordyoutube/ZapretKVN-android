package io.github.zapretkvn.android.profiles

import java.net.InetAddress
import java.net.URLDecoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A NaiveProxy server for the stock naive client (owner 2026-12-22: «полноценная поддержка naive»): every key that client can
 * run, not only the keys of our bot. Same rules as Windows `Kvn.Import/NaiveKey.cs`. Three ways to write one:
 *
 *  - the link `naive+https://user:password@host[:port][?insecure-concurrency=n][#name]`, user and password may be
 *    percent-encoded (the bot's `<client_id>:<secret>` is the narrow case of it and is read exactly as before);
 *  - naive's own `config.json` (its `proxy` field);
 *  - a sing-box outbound of `type: naive`. sing-box is not the core of this protocol here: the fields go to the stock client.
 *
 * What the client needs to connect but this app does not hand over (QUIC, a proxy chain, extra headers, another TLS name, an
 * own certificate) is refused with its reason; a parameter that changes nothing for the connection is ignored.
 * [clientId] and [secret] are decoded, [proxyUrl] encodes them again. Messages never contain the secret.
 */
class NaiveKeyException(message: String) : IllegalArgumentException(message)

data class NaiveKey(
    val clientId: String,
    val secret: String,
    val host: String,
    val port: Int,
    val concurrency: Int,
    val name: String,
) {
    /** What the stock client gets in `--proxy`: no query and no name. It decodes the percent-encoding itself. */
    val proxyUrl: String
        get() = "https://${encode(clientId)}:${encode(secret)}@${if (':' in host) "[$host]" else host}:$port"

    val concurrencyWarning: String?
        get() = if (concurrency > CONCURRENCY_WARN_ABOVE) {
            "В ключе NaiveProxy указано соединений: $concurrency. Разработчики naive не советуют больше " +
                "$CONCURRENCY_WARN_ABOVE: так трафик легче заметить."
        } else {
            null
        }

    companion object {
        const val SCHEME = "naive+https"
        const val SCHEME_QUIC = "naive+quic"
        const val CONCURRENCY_MAX = 99
        const val CONCURRENCY_WARN_ABOVE = 4
        private const val DEFAULT_PORT = 443
        private const val CREDENTIAL_MAX = 512
        private const val NAME_MAX = 200
        private const val QUIC_REFUSED =
            "Ключ NaiveProxy по QUIC (naive+quic://) не поддерживается: попросите у провайдера ключ naive+https://."
        private const val UNRESERVED = "-_.~"

        // At least two labels, the last one starts with a letter (so a broken IP address never passes for a name).
        private val HOST = Regex("^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        private val IPV4 = Regex("^(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(?:\\.(?!$)|$)){4}$")
        private val IPV6 = Regex("^[0-9a-f:.]*:[0-9a-f:.]*$")
        private val TRUE = setOf("1", "true")

        /** Percent-encoding of one URL component: everything outside the unreserved characters. */
        fun encode(value: String): String = buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val code = byte.toInt() and 0xFF
                val char = code.toChar()
                if (code < 128 && (char.isLetterOrDigit() || char in UNRESERVED)) append(char) else append("%%%02X".format(java.util.Locale.ROOT, code))
            }
        }

        fun parse(line: String): NaiveKey {
            val address = line.substringBefore('#')
            if (address.any(Char::isWhitespace) || line.any { it == '\r' || it == '\n' }) {
                throw NaiveKeyException("В ключе NaiveProxy не должно быть пробелов и переводов строки.")
            }
            if (line.startsWith("$SCHEME_QUIC://", ignoreCase = true)) throw NaiveKeyException(QUIC_REFUSED)
            if (!line.startsWith("$SCHEME://", ignoreCase = true)) throw NaiveKeyException("Ключ NaiveProxy начинается с naive+https://.")
            val body = address.substring(SCHEME.length + 3)
            val rawName = line.substringAfter('#', "")
            val rawQuery = body.substringAfter('?', "")
            val authority = body.substringBefore('?').substringBefore('/')
            val path = body.substringBefore('?').removePrefix(authority)
            if (path != "" && path != "/") throw NaiveKeyException("В ключе NaiveProxy не должно быть пути.")
            val at = authority.lastIndexOf('@')
            if (at < 0) throw NaiveKeyException("В ключе NaiveProxy нет имени и пароля.")
            val userInfo = authority.substring(0, at)
            val hostPort = authority.substring(at + 1)
            val bracket = if (hostPort.startsWith('[')) hostPort.indexOf(']') else -1
            val portAt = hostPort.indexOf(':', startIndex = maxOf(bracket, 0))
            val rawHost = if (portAt >= 0) hostPort.substring(0, portAt) else hostPort
            val host = rawHost.removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
            val port = if (portAt < 0) {
                DEFAULT_PORT
            } else {
                hostPort.substring(portAt + 1).takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }?.toIntOrNull()
                    ?: throw NaiveKeyException("В ключе NaiveProxy неверный порт.")
            }
            return key(
                user = decode(userInfo.substringBefore(':')),
                password = decode(userInfo.substringAfter(':', "")),
                host = host,
                port = port,
                concurrency = concurrencyOfQuery(rawQuery, host),
                name = decode(rawName),
            )
        }

        private fun concurrencyOfQuery(query: String, host: String): Int {
            var concurrency: Int? = null
            for (pair in query.split('&').filter(String::isNotEmpty)) {
                val field = decode(pair.substringBefore('='))
                val value = decode(pair.substringAfter('=', "")).trim()
                when (field.lowercase()) {
                    "insecure-concurrency" -> {
                        if (concurrency != null) throw NaiveKeyException("В ключе NaiveProxy параметр insecure-concurrency указан дважды.")
                        concurrency = concurrencyOf(value)
                    }
                    "extra-headers" -> if (value.isNotEmpty()) throw unsupported("extra-headers")
                    "sni", "peer", "host" -> if (value.isNotEmpty() && !sameHost(value, host)) {
                        throw NaiveKeyException("В ключе NaiveProxy другое имя TLS (sni): клиент naive берёт его только из адреса сервера.")
                    }
                    "insecure", "allowinsecure", "allow_insecure" -> if (value.lowercase() in TRUE) throw unsupported(field)
                }
            }
            return concurrency ?: 1
        }

        /** naive's own `config.json`: only `proxy` and `insecure-concurrency` belong to the server, the app sets the rest. */
        fun isClientConfig(json: JsonObject): Boolean =
            (json["proxy"] is JsonPrimitive || json["proxy"] is JsonArray) && json.keys.none { it == "type" || it == "protocol" || it == "outbounds" }

        fun fromClientConfig(json: JsonObject): NaiveKey {
            val proxy = text((json["proxy"] as? JsonArray)?.singleOrNull() ?: json["proxy"]).trim()
            if (proxy.isEmpty() || ',' in proxy) {
                throw NaiveKeyException("В конфиге naive должен быть один сервер в поле proxy: цепочка из нескольких не поддерживается.")
            }
            if (proxy.startsWith("quic://", ignoreCase = true)) throw NaiveKeyException(QUIC_REFUSED)
            if (!proxy.startsWith("https://", ignoreCase = true)) throw NaiveKeyException("В конфиге naive поле proxy должно начинаться с https://.")
            for (field in listOf("extra-headers", "host-resolver-rules")) if (text(json[field]).isNotBlank()) throw unsupported(field)
            val key = parse("naive+$proxy")
            val concurrency = text(json["insecure-concurrency"])
            return if (concurrency.isEmpty()) key else key.copy(concurrency = concurrencyOf(concurrency))
        }

        fun fromSingBox(outbound: JsonObject): NaiveKey {
            val host = text(outbound["server"]).trim().lowercase().trimEnd('.')
            if (truthy(outbound["quic"])) throw NaiveKeyException(QUIC_REFUSED)
            if (truthy(outbound["extra_headers"])) throw unsupported("extra_headers")
            (outbound["tls"] as? JsonObject)?.let { tls ->
                val name = text(tls["server_name"]).trim()
                if (name.isNotEmpty() && !sameHost(name, host)) {
                    throw NaiveKeyException("У сервера NaiveProxy другое имя TLS (server_name): клиент naive берёт его только из адреса сервера.")
                }
                for (field in listOf("insecure", "certificate", "certificate_path", "certificate_public_key_sha256")) {
                    if (truthy(tls[field])) throw unsupported("tls.$field")
                }
            }
            val port = text(outbound["server_port"]).let { if (it.isEmpty()) DEFAULT_PORT else it.toIntOrNull() ?: 0 }
            val concurrency = text(outbound["insecure_concurrency"]).let { if (it.isEmpty() || it == "0") 1 else concurrencyOf(it) }
            return key(text(outbound["username"]), text(outbound["password"]), host, port, concurrency, text(outbound["tag"]))
        }

        private fun key(user: String, password: String, host: String, port: Int, concurrency: Int, name: String): NaiveKey {
            if (!credential(user)) throw NaiveKeyException("В ключе NaiveProxy неверное имя пользователя.")
            if (!credential(password)) throw NaiveKeyException("В ключе NaiveProxy нет пароля или он неверный.")
            val address = when {
                IPV6.matches(host) -> shortIpv6(host)
                IPV4.matches(host) || (host.length in 1..253 && HOST.matches(host)) -> host
                else -> null
            } ?: throw NaiveKeyException("В ключе NaiveProxy неверный адрес сервера: нужно доменное имя или IP.")
            if (port !in 1..65535) throw NaiveKeyException("В ключе NaiveProxy порт вне диапазона 1-65535.")
            val shown = name.filterNot(Char::isISOControl).trim().take(NAME_MAX).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
            return NaiveKey(user, password, address, port, concurrency, shown)
        }

        /** Chromium writes an IPv6 address in its short form (RFC 5952), and the address rule of the core must match it. */
        private fun shortIpv6(host: String): String? {
            val bytes = runCatching { InetAddress.getByName(host) }.getOrNull()?.address?.takeIf { it.size == 16 } ?: return null
            val groups = List(8) { ((bytes[it * 2].toInt() and 0xFF) shl 8) or (bytes[it * 2 + 1].toInt() and 0xFF) }
            var best = -1
            var bestLength = 1
            var start = 0
            while (start < 8) {
                var end = start
                while (end < 8 && groups[end] == 0) end++
                if (end - start > bestLength) {
                    best = start
                    bestLength = end - start
                }
                start = maxOf(end, start + 1)
            }
            fun join(part: List<Int>) = part.joinToString(":") { it.toString(16) }
            return if (best < 0) join(groups) else join(groups.take(best)) + "::" + join(groups.drop(best + bestLength))
        }

        private fun credential(value: String) = value.length in 1..CREDENTIAL_MAX && value.none(Char::isISOControl)

        private fun sameHost(name: String, host: String) = name.trim().trimEnd('.').equals(host, ignoreCase = true)

        private fun concurrencyOf(value: String): Int =
            value.takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..CONCURRENCY_MAX }
                ?: throw NaiveKeyException("insecure-concurrency в ключе NaiveProxy должен быть от 1 до $CONCURRENCY_MAX.")

        private fun unsupported(field: String) =
            NaiveKeyException("В ключе NaiveProxy есть $field: программа этого не поддерживает, а без него сервер может не работать.")

        private fun decode(value: String): String =
            runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

        private fun text(value: JsonElement?): String = (value as? JsonPrimitive)?.contentOrNull.orEmpty()

        private fun truthy(value: JsonElement?): Boolean = when (value) {
            null, JsonNull -> false
            is JsonPrimitive -> value.content.isNotEmpty() && value.content != "false" && value.content != "0"
            is JsonArray -> value.isNotEmpty()
            is JsonObject -> value.isNotEmpty()
        }
    }
}
