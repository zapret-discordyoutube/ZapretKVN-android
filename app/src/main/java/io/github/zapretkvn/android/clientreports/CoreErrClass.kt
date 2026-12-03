package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.diagnostics.RuntimeErrors
import java.util.Locale

/**
 * Reports v4 `core_err`: the core's error class for the failed flow, from the error lines the core printed for this
 * attempt (the runtime error journal of its session). The newest line the shared runtime catalogue places on the
 * server's path wins. The catalogue puts EOF and a reset under one code (`TARGET_CONNECTION_CLOSED`); the agreement with
 * vpnbot separates them, so that code is split by the line's own words. `LOCAL_*` lines say nothing about the server.
 * Same mapping as Windows `CoreErrClass`.
 */
internal object CoreErrClass {
    fun of(lines: List<String>): String = lines.asReversed().firstNotNullOfOrNull { line -> ofLine(line).takeIf(String::isNotEmpty) }.orEmpty()

    fun ofLine(line: String): String {
        if (line.isBlank()) return ""
        val code = RuntimeErrors.classify(line).orEmpty()
        val text = line.lowercase(Locale.ROOT)
        return when (code) {
            "TARGET_NETWORK_TIMEOUT" -> "timeout"
            "TARGET_CONNECTION_REFUSED" -> "refused"
            "TARGET_AUTH_REJECTED", "TARGET_OBFS_REJECTED" -> "auth"
            "TARGET_TLS_INTERNAL", "TARGET_TLS_REJECTED", "TARGET_TLS_UNKNOWN_AUTHORITY", "TARGET_PIN_MISMATCH" -> "tls"
            "CORE_STREAM_CANCELED" -> "closed"
            "TARGET_CONNECTION_CLOSED" -> when {
                "reset" in text || "forcibly closed" in text -> "reset"
                "eof" in text -> "eof"
                else -> "closed"
            }
            "TARGET_DESTINATION_UNREACHABLE" -> if ("no such host" in text) "dns" else "other"
            else -> when {
                code.startsWith("LOCAL_") -> ""
                "no such host" in text || "server misbehaving" in text -> "dns"
                else -> ""
            }
        }
    }
}
