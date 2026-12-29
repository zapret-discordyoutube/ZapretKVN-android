package io.github.zapretkvn.android.importer

import java.net.URI
import java.util.Base64

/**
 * What a subscription reply says about the subscription itself (the de-facto standard that Happ, v2RayTun, 3x-ui and Remnawave use,
 * https://www.happ.su/main/dev-docs/app-management): traffic and paid-until date, a short notice from the provider, support and web
 * pages, and where the subscription moved. Each value comes from a reply header or, when the header is missing, from a `#name: value`
 * comment line at the top of the body (the answer's own headers win). Pure: no I/O, tested on real replies.
 */
data class SubscriptionProviderInfo(
    val uploadBytes: Long = 0,
    val downloadBytes: Long = 0,
    /** 0 = unlimited. */
    val totalBytes: Long = 0,
    /** Unix seconds; 0 = never expires / not sent. */
    val expireEpochSeconds: Long = 0,
    /** Plain text, at most [ANNOUNCE_LIMIT] characters; empty = none. */
    val announce: String = "",
    val supportUrl: String = "",
    val webPageUrl: String = "",
    /** The full new subscription link (`new-url`, or `new-domain` applied to the current link); empty = not moved. */
    val movedTo: String = "",
    /** A backup link to try when the main one fails (`fallback-url`); empty = none. */
    val fallbackUrl: String = "",
    /** All the names the subscription answers under now (`fallback-domains`, [SpareNames]); null = the reply did not say. */
    val spareNames: List<String>? = null,
    /** Whether the reply carried `subscription-userinfo` at all (an all-zero line still means "unlimited, never expires"). */
    val hasUsage: Boolean = false,
    /**
     * Whether that line carried a traffic counter (`upload`, `download` or `total`). Our vpnbot sends only `expire=` (it keeps no
     * per-person counter, 2026-12-15): then there is a date but no traffic, and «0 Б · без лимита» would be a made-up number.
     */
    val hasTraffic: Boolean = hasUsage,
    /** Set by the store, not by a reply: the host the subscription moved to by itself, shown for a few days. */
    val movedNotice: String = "",
    val movedAtMillis: Long = 0,
    /** Set by the store: when the service answered that the access ended; 0 = it did not. The next good answer clears it with the pages below. */
    val endedAtMillis: Long = 0,
    /** Where the person pays: the bot, and the cabinet for a phone without Telegram. */
    val renewUrl: String = "",
    val renewWebUrl: String = "",
) {
    val usedBytes: Long get() = uploadBytes.coerceAtLeast(0) + downloadBytes.coerceAtLeast(0)
    val isEmpty: Boolean get() = this == EMPTY

    companion object {
        val EMPTY = SubscriptionProviderInfo()
        const val ANNOUNCE_LIMIT = 200
        private val TRAFFIC_KEYS = listOf("upload", "download", "total", "totl")

        /** Header names this module reads; the transports keep only these values of a reply. */
        val HEADERS = setOf(
            "subscription-userinfo", "announce", "support-url", "profile-web-page-url",
            "new-url", "new-domain", "fallback-url", "moved-permanently-to", SpareNames.HEADER,
        )

        private val COMMENT = Regex("""^\s*(?://|#)\s*([A-Za-z][A-Za-z0-9-]*)\s*:\s*(.*?)\s*$""")

        /**
         * [headers]: lower-case name -> value of the reply; [body]: the reply text (only its first ten lines are looked at);
         * [currentUrl]: the link that was fetched (to apply `new-domain` and to ignore a "move" to the same link).
         */
        fun parse(headers: Map<String, String>, body: String, currentUrl: String): SubscriptionProviderInfo {
            val values = HashMap<String, String>()
            headers.forEach { (name, value) ->
                val key = name.trim().lowercase()
                if (key in HEADERS && value.isNotBlank()) values[key] = value.trim()
            }
            body.lineSequence().take(10).forEach { line ->
                val match = COMMENT.matchEntire(line) ?: return@forEach
                val key = match.groupValues[1].lowercase()
                if (key in HEADERS && match.groupValues[2].isNotBlank()) values.putIfAbsent(key, match.groupValues[2])
            }
            if (values.isEmpty()) return EMPTY
            val usage = values["subscription-userinfo"]?.let(::usage)
            return SubscriptionProviderInfo(
                uploadBytes = usage?.get("upload") ?: 0,
                downloadBytes = usage?.get("download") ?: 0,
                totalBytes = usage?.get("total") ?: usage?.get("totl") ?: 0,
                expireEpochSeconds = usage?.get("expire") ?: 0,
                announce = values["announce"]?.let(::announce).orEmpty(),
                supportUrl = values["support-url"]?.let(::webUrl).orEmpty(),
                webPageUrl = values["profile-web-page-url"]?.let(::webUrl).orEmpty(),
                movedTo = moved(values, currentUrl),
                fallbackUrl = values["fallback-url"]?.let(::subscriptionUrl)?.takeUnless { sameLink(it, currentUrl) }.orEmpty(),
                spareNames = SpareNames.parse(values[SpareNames.HEADER]),
                hasUsage = usage != null,
                hasTraffic = usage != null && TRAFFIC_KEYS.any(usage::containsKey),
            )
        }

        private fun usage(value: String): Map<String, Long>? {
            val parts = value.split(';').mapNotNull { part ->
                val pair = part.split('=', limit = 2)
                val number = pair.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null
                pair[0].trim().lowercase() to number.toLong().coerceAtLeast(0)
            }.toMap()
            return parts.takeIf { it.isNotEmpty() }
        }

        /** `base64:` prefix (or a bare Base64 string that decodes to valid UTF-8 text) or plain text; one line, capped. */
        private fun announce(raw: String): String {
            val text = raw.trim()
            val decoded = if (text.startsWith("base64:", ignoreCase = true)) {
                decodeBase64(text.substringAfter(':').trim()) ?: return ""
            } else {
                text
            }
            val oneLine = decoded.replace(Regex("""\s+"""), " ").trim()
            return if (oneLine.length > ANNOUNCE_LIMIT) oneLine.take(ANNOUNCE_LIMIT - 1).trimEnd() + "…" else oneLine
        }

        private fun decodeBase64(value: String): String? {
            val padded = value.replace('-', '+').replace('_', '/').let { it + "=".repeat((4 - it.length % 4) % 4) }
            val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
            val decoder = Charsets.UTF_8.newDecoder()
            return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
        }

        /** Support and web pages: http(s) or a Telegram link only (never `javascript:`, `intent:` or a file). */
        private fun webUrl(raw: String): String? {
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase()
            return when {
                scheme in setOf("http", "https") && !uri.host.isNullOrBlank() -> uri.toString()
                scheme == "tg" -> uri.toString()
                else -> null
            }
        }

        /** A subscription link the app may switch to: HTTPS only (an http:// link would show the token to the network). */
        private fun subscriptionUrl(raw: String): String? {
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
            return uri.takeIf { it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() }?.toString()
        }

        private fun moved(values: Map<String, String>, currentUrl: String): String {
            val full = (values["new-url"] ?: values["moved-permanently-to"])?.let(::subscriptionUrl)
            val target = full ?: values["new-domain"]?.let { domain -> withHost(currentUrl, domain) }
            return target?.takeUnless { sameLink(it, currentUrl) }.orEmpty()
        }

        /** The current link with only its host (and port, when given) replaced; null when the domain is not a plain host name. */
        private fun withHost(currentUrl: String, domain: String): String? {
            val current = runCatching { URI(currentUrl) }.getOrNull() ?: return null
            val clean = domain.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
            if (clean.isEmpty() || clean.any { it == '/' || it == '@' || it == '?' || it == '#' || it.isWhitespace() }) return null
            val host = clean.substringBefore(':')
            val port = clean.substringAfter(':', "").toIntOrNull() ?: -1
            if (host.isEmpty() || !host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
            // Built as text: the multi-argument URI constructors would quote the `%` of an already encoded path a second time.
            val text = buildString {
                append("https://")
                current.rawUserInfo?.let { append(it).append('@') }
                append(host)
                if (port > 0) append(':').append(port)
                append(current.rawPath.orEmpty())
                current.rawQuery?.let { append('?').append(it) }
            }
            return subscriptionUrl(text)
        }

        private fun sameLink(a: String, b: String): Boolean =
            a.trim().trimEnd('/').equals(b.trim().substringBefore('#').trimEnd('/'), ignoreCase = false)
    }
}
