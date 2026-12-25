package io.github.zapretkvn.core.uimodel

/**
 * What a line is, for its own place in the list (owner 2026-12-25: the protocol is not written into the name): «VLESS gRPC TLS»,
 * «VLESS WS TLS», «VLESS TCP Reality Vision», «Hysteria2 Gecko», «NaiveProxy». The same words as the column of the Windows program
 * (`ServerMapper.StreamLabel`). [type], [transport], [obfs]: as sing-box writes them.
 */
fun serverKindLabel(type: String, transport: String?, tls: Boolean, reality: Boolean, flow: String?, obfs: String?): String {
    val name = protocolLabel(type)
    return when (type.lowercase()) {
        "vless", "vmess", "trojan" -> listOfNotNull(
            name,
            when (val net = transport?.lowercase().orEmpty()) {
                "" -> "TCP"
                "ws" -> "WS"
                "grpc" -> "gRPC"
                "httpupgrade" -> "HTTPUpgrade"
                "http" -> "HTTP/2"
                "kcp", "mkcp" -> "mKCP"
                else -> net.uppercase()
            },
            if (reality) "Reality" else if (tls) "TLS" else null,
            "Vision".takeIf { flow?.contains("vision", ignoreCase = true) == true },
        ).joinToString(" ")
        "hysteria2" -> if (obfs.isNullOrBlank() || obfs.lowercase() in setOf("none", "plain")) name else "$name ${obfs.lowercase().replaceFirstChar(Char::uppercase)}"
        else -> name
    }
}

/** «VLESS gRPC TLS · Моя подписка»; a subscription named after its protocol is not said twice («vless · VLESS», seen by the owner 2026-12-25). */
fun kindAndSubscription(kind: String, subscription: String): List<String> =
    listOf(kind, subscription.takeUnless { it.isNotEmpty() && kind.startsWith(it, ignoreCase = true) }.orEmpty()).filter(String::isNotEmpty)
