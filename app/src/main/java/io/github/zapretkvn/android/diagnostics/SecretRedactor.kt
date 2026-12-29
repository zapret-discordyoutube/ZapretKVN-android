package io.github.zapretkvn.android.diagnostics

import io.github.zapretkvn.android.config.JsonConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object SecretRedactor {
    const val MASK = "•••"

    fun redact(text: String): String {
        val first = text.firstOrNull { !it.isWhitespace() }
        val jsonRedacted = if (first == '{' || first == '[') {
            runCatching {
                JsonConfig.format(redactElement(JsonConfig.parse(text)))
            }.getOrNull()
        } else {
            null
        }
        return redactInline(jsonRedacted ?: text)
    }

    /**
     * Runs on the runtime-log writer thread for every line (2026-12-20: 10 s CPU in a 584-server check, eight regex passes per line).
     * Each pass is skipped when the line cannot contain what it looks for: a literal the pattern requires is missing. The result is the same
     * as [redactInlineUngated] (asserted line by line on a real phone log); the keyword gate is deliberately loose ("pin" also matches "ping").
     */
    fun redactInline(text: String): String {
        val lower = text.lowercase()
        if (SECRET_WORDS.none { lower.contains(it) } && !text.contains("://") && !text.contains("-----BEGIN") && !text.contains('@') && !mayHoldUuid(text)) {
            return text
        }
        var result = text
        if (result.contains("://")) result = URI.replace(result, MASK)
        if (result.contains('@')) result = EMAIL.replace(result, MASK)
        if (result.contains("-----BEGIN")) result = PEM_BLOCK.replace(result, MASK)
        val keyword = SECRET_WORDS.any { lower.contains(it) }
        if (keyword) {
            result = HEADER_SECRET.replace(result) { match -> "${match.groupValues[1]}${match.groupValues[2]}$MASK" }
        }
        if (lower.contains("bearer")) result = BEARER_SECRET.replace(result, "Bearer $MASK")
        if (keyword) {
            result = KEY_VALUE_SECRET.replace(result) { match -> "${match.groupValues[1]}$MASK" }
            result = INI_ASSIGNMENT.replace(result) { match ->
                if (normalizeKey(match.groupValues[1].substringBefore('=').trim()) in SECRET_KEYS) {
                    "${match.groupValues[1]}$MASK"
                } else match.value
            }
        }
        if (mayHoldUuid(result)) result = UUID.replace(result, MASK)
        if (keyword && result.contains('"')) {
            result = JSON_SECRET.replace(result) { match -> "${match.groupValues[1]}$MASK${match.groupValues[3]}" }
        }
        return result
    }

    /** The plain chain of every pass: the reference [redactInline] must equal. */
    internal fun redactInlineUngated(text: String): String {
        var result = text
        // A diagnostic must not retain a partially redacted URI.  Keeping the
        // scheme/host/fragment made Hysteria2 links identifiable and allowed a
        // credential-like fragment to survive the old query-only pass.
        result = URI.replace(result, MASK)
        result = EMAIL.replace(result, MASK)
        result = PEM_BLOCK.replace(result, MASK)
        result = HEADER_SECRET.replace(result) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$MASK"
        }
        result = BEARER_SECRET.replace(result, "Bearer $MASK")
        result = KEY_VALUE_SECRET.replace(result) { match -> "${match.groupValues[1]}$MASK" }
        result = INI_ASSIGNMENT.replace(result) { match ->
            if (normalizeKey(match.groupValues[1].substringBefore('=').trim()) in SECRET_KEYS) {
                "${match.groupValues[1]}$MASK"
            } else match.value
        }
        result = UUID.replace(result, MASK)
        result = JSON_SECRET.replace(result) { match ->
            "${match.groupValues[1]}$MASK${match.groupValues[3]}"
        }
        return result
    }

    private fun redactElement(element: JsonElement, key: String? = null): JsonElement {
        if (key != null && normalizeKey(key) in SECRET_KEYS) return JsonPrimitive(MASK)
        return when (element) {
            is JsonObject -> JsonObject(element.mapValues { (childKey, child) ->
                redactElement(child, childKey)
            })
            is JsonArray -> JsonArray(element.map { redactElement(it) })
            else -> element
        }
    }

    private fun normalizeKey(value: String): String = value
        .lowercase()
        .filter(Char::isLetterOrDigit)

    /** The four dashes of a UUID, 5 apart: names of servers and hosts are full of single ones. */
    private fun mayHoldUuid(text: String): Boolean {
        var dash = text.indexOf('-')
        while (dash >= 0 && dash + 15 < text.length) {
            if (dash >= 8 && text[dash + 5] == '-' && text[dash + 10] == '-' && text[dash + 15] == '-') return true
            dash = text.indexOf('-', dash + 1)
        }
        return false
    }

    /** Lower-case fragments every secret-bearing key name contains (see [SECRET_KEYS] and the key alternations of the patterns). */
    private val SECRET_WORDS = listOf("token", "password", "passwd", "secret", "auth", "uuid", "obfs", "pin", "cert", "ech", "key", "short")

    private val SECRET_KEYS = setOf(
        "uuid",
        "password",
        "token",
        "accesstoken",
        "authorization",
        "auth",
        "privatekey",
        "publickey",
        "secretkey",
        "clientsecret",
        "clientkey",
        "obfspassword",
        "presharedkey",
        "headerprotectionkey",
        "pinsha256",
        "pinsha",
        "certificatesha256",
        "certificatehash",
        "certificate",
        "certificatepath",
        "certificatechain",
        "cert",
        "clientcertificatepath",
        "clientkeypath",
        "ech",
        "echconfig",
        "echconfigpem",
        "echconfigpath",
        "shortid",
    )
    private val INI_ASSIGNMENT = Regex("(?m)^([ \\t]*[\\w-]+[ \\t]*=[ \\t]*)[^\\r\\n]+")
    private val URI = Regex(
        // Commas and semicolons are valid inside Hysteria2 port unions/query
        // values. Keep consuming them so no recognizable URI suffix survives.
        "(?i)\\b[a-z][a-z0-9+.-]*://[^\\s\\\"'<>\\\\}]+",
    )
    /** The node of Tailscale writes the account it is logged in with into every network map (a real archive, 2026-12-25). */
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
    private val PEM_BLOCK = Regex(
        "(?s)-----BEGIN [^-\\r\\n]+-----.*?-----END [^-\\r\\n]+-----",
    )
    private val HEADER_SECRET = Regex(
        "(?i)\\b(token|password|passwd|secret|authorization|auth|uuid|" +
            "obfs[-_]?password|pin[-_]?sha256|certificate(?:[-_]?(?:sha256|hash|path))?|" +
            "client[-_]?certificate[-_]?path|ech(?:[-_]?config)?(?:[-_]?path)?|" +
            "(?:private|public|secret|client|preshared)[-_]?key(?:[-_]?path)?|" +
            "short[-_]?id)(\\s*:\\s*)" +
            "(?:bearer\\s+)?[^\\s,;\\\"\\\\}]+",
    )
    private val BEARER_SECRET = Regex("(?i)\\bbearer\\s+[a-z0-9._~+/-]+=*")
    private val UUID = Regex("(?i)\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b")
    private val KEY_VALUE_SECRET = Regex(
        "(?i)((?:token|password|passwd|secret|authorization|auth|uuid|" +
            "obfs[-_]?password|pin[-_]?sha256|certificate(?:[-_]?(?:sha256|hash|path))?|" +
            "client[-_]?certificate[-_]?path|ech(?:[-_]?config)?(?:[-_]?path)?|" +
            "(?:private|public|secret|client|preshared)[-_]?key(?:[-_]?path)?|" +
            "short[-_]?id)=)" +
            "[^&\\s#\\\"\\\\},;]+",
    )
    private val JSON_SECRET = Regex(
        "(?is)(\\\"(?:uuid|password|token|access[_-]?token|authorization|auth|" +
            "private[-_]?key|public[-_]?key|secret[-_]?key|client[-_]?secret|" +
            "client[-_]?key|obfs[-_]?password|preshared[-_]?key|pin[-_]?sha256|" +
            "certificate(?:[-_]?(?:sha256|hash|path))?|client[-_]?certificate[-_]?path|" +
            "cert|ech(?:[-_]?config)?(?:[-_]?path)?|short[-_]?id)" +
            "\\\"\\s*:\\s*\\\")(.*?)(\\\")",
    )
}
