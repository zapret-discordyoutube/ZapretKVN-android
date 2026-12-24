package io.github.zapretkvn.android.importer

/**
 * Names other clients write and our cores do not read. Only the spelling changes, never the meaning: a name with no counterpart is
 * left alone and the core refuses it with its own words. (Windows: `XraySettings.KnownTransport` and `ShadowsocksMethod`.)
 */
internal object CoreLinkForms {
    private val TRANSPORT = Regex("([?&]type=)(none|websocket)(?=&|$)", RegexOption.IGNORE_CASE)

    /** `type=none` is plain TCP for every client that writes it, Xray stops at «unknown transport protocol: none» (intake 2026-12-24). */
    fun transport(link: String): String {
        val end = link.indexOf('#').takeIf { it >= 0 } ?: link.length
        val known = TRANSPORT.replace(link.substring(0, end)) { match ->
            match.groupValues[1] + if (match.groupValues[2].equals("none", ignoreCase = true)) "tcp" else "ws"
        }
        return known + link.substring(end)
    }

    /** Xray's other names of the same ciphers; sing-box, which owns Shadowsocks here, knows only the `-ietf-` spelling. */
    fun shadowsocksMethod(method: String): String = when (val name = method.trim().lowercase()) {
        "aead_aes_128_gcm" -> "aes-128-gcm"
        "aead_aes_256_gcm" -> "aes-256-gcm"
        "chacha20-poly1305", "aead_chacha20_poly1305" -> "chacha20-ietf-poly1305"
        "xchacha20-poly1305", "aead_xchacha20_poly1305" -> "xchacha20-ietf-poly1305"
        "plain" -> "none"
        else -> name
    }
}
