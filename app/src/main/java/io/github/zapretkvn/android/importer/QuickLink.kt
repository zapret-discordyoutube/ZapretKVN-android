package io.github.zapretkvn.android.importer

import java.net.URI
import java.net.URLDecoder

/**
 * What a tapped, scanned or pasted link asks the app to do (owner 2026-12-27: «zapretkvn:// и happ:// и другие клиенты добавь быстрые ссылки и
 * научим запрет квн быстрым командам»). Pure: it only reads the link. Any page can hold such a link, so nothing here is done without the
 * person: an import opens a filled form, a disconnect asks. The Windows twin is `Kvn.Services/QuickLink.cs`; both are held to
 * `shared/quick-links-cases.json`. The words for other programs: `docs/QUICK_LINKS.md`.
 */
sealed interface QuickLink {
    /** The address of a subscription; [name] = how to call it, when the link says. */
    data class Import(val url: String, val name: String? = null) : QuickLink {
        override fun toString() = "Import(name=${name != null})" // the address carries a personal key
    }

    /** A server, or a link of another client the importer of the app reads itself. */
    data class Raw(val text: String) : QuickLink {
        override fun toString() = "Raw"
    }

    data object Connect : QuickLink
    data object Disconnect : QuickLink
    data object Toggle : QuickLink

    /** Refresh every subscription. */
    data object Update : QuickLink
    data class Open(val page: String) : QuickLink
    data object Unknown : QuickLink

    companion object {
        const val OWN = "zapretkvn"
        val CLIENTS_RAW = setOf("happ", "incy", "v2raytun")
        val CLIENTS = setOf("v2rayng", "v2box", "hiddify", "sing-box", "streisand", "karing")
        val SERVERS = setOf("vless", "vmess", "trojan", "ss", "hysteria", "hysteria2", "hy2", "tuic", "naive+https")
        val PAGES = setOf("home", "subscriptions", "servers", "services", "routing", "devices", "masking", "diagnostics", "updates", "settings")
        private const val MAX_CHARS = 8192
        private const val MAX_NAME = 80
        private val PLAIN_ADDRESS = Regex("^url=([a-z][a-z0-9+.-]*://.*)$", RegexOption.IGNORE_CASE)
        private val ADDRESS_IN_PATH = Regex("https(?:://|%3a%2f%2f).*$", RegexOption.IGNORE_CASE)

        /** Is this a link the app answers to (the manifest names the same schemes)? */
        fun handles(link: String): Boolean = scheme(link).let { it == OWN || it in CLIENTS_RAW || it in CLIENTS || it in SERVERS }

        /** The link inside a text another app shared: the text itself, or its first word that is a link. */
        fun inText(text: String): String? = text.trim().split(Regex("\\s+")).firstOrNull { handles(it) || scheme(it) == "https" }

        fun parse(link: String): QuickLink {
            val text = link.trim()
            if (text.isEmpty() || text.length > MAX_CHARS || text.any { it.isWhitespace() || it.isISOControl() }) return Unknown
            val rest = text.substringAfter("://", "")
            return when (scheme(text)) {
                OWN -> own(rest)
                in CLIENTS_RAW, in SERVERS -> Raw(text)
                in CLIENTS -> client(rest)
                else -> Unknown
            }
        }

        private fun scheme(link: String): String = link.trim().substringBefore("://", "").lowercase()

        private fun own(rest: String): QuickLink {
            val query = rest.substringAfter('?', "")
            val path = rest.substringBefore('?').substringBefore('#').trim('/')
            return when (path.substringBefore('/').lowercase()) {
                "import", "add" -> import(query)
                "connect" -> Connect
                "disconnect" -> Disconnect
                "toggle" -> Toggle
                "update" -> Update
                "open" -> (parameters(query)["page"] ?: path.substringAfter('/', "")).lowercase().takeIf(PAGES::contains)?.let(::Open) ?: Unknown
                else -> Unknown
            }
        }

        private fun import(query: String): QuickLink {
            // An address pasted into the link as it is: its own «&» belong to it, only our name at the end does not.
            PLAIN_ADDRESS.find(query)?.let { match ->
                val whole = match.groupValues[1]
                return target(whole.substringBeforeLast("&name="), if ("&name=" in whole) decoded(whole.substringAfterLast("&name=")) else null)
            }
            val values = parameters(query)
            return target(values["url"] ?: return Unknown, values["name"])
        }

        private fun client(rest: String): QuickLink {
            val values = parameters(rest.substringAfter('?', ""))
            values["url"]?.let { return target(it, values["name"]) }
            return target(decoded(ADDRESS_IN_PATH.find(rest)?.value ?: return Unknown) ?: return Unknown, null)
        }

        private fun target(address: String, name: String?): QuickLink {
            val scheme = scheme(address)
            if (address.any { it.isWhitespace() || it.isISOControl() }) return Unknown
            if (scheme in SERVERS || scheme in CLIENTS_RAW) return Raw(address)
            if (scheme != "https") return Unknown
            val host = address.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            if ('@' in host || '.' !in host) return Unknown
            return Import(address, name?.map { if (it.isISOControl()) ' ' else it }?.joinToString("")?.trim()?.take(MAX_NAME)?.takeIf(String::isNotEmpty))
        }

        /** The first value of each parameter, decoded; a «+» stays a plus. */
        private fun parameters(query: String): Map<String, String> = query.substringBefore('#').split('&').mapNotNull { part ->
            if ('=' !in part) return@mapNotNull null
            part.substringBefore('=').lowercase() to (decoded(part.substringAfter('=')) ?: return@mapNotNull null)
        }.reversed().toMap()

        private fun decoded(value: String): String? = runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrNull()

        /** The site of a subscription address, to show the person whom they trust. */
        fun site(url: String): String = runCatching { URI(url.substringBefore('#').trim()).host }.getOrNull().orEmpty()
    }
}
