package io.github.zapretkvn.android.clientreports

import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.string
import io.github.zapretkvn.clientreports.KeyFingerprint
import io.github.zapretkvn.clientreports.ReportChecks
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Reports v4 `key_fp`: the credential of the profile's outbound [tag] in the sing-box shape the importer writes
 * (`uuid` for VLESS/VMess, `password` for Trojan/Shadowsocks/Hysteria2, `username:password` for NaiveProxy) and its
 * fingerprint ([KeyFingerprint]). Empty when the line has none (WireGuard/AmneziaWG keys are not covered by the
 * agreement) or while the v4 fields are off. Same as Windows `KeyFingerprint.CredentialOf`.
 */
internal object KeyCredential {
    fun of(config: ParsedConfig, tag: String): String {
        val outbound = ((config.root?.get("outbounds") as? JsonArray)
            ?.firstOrNull { (it as? JsonObject)?.string("tag") == tag } as? JsonObject) ?: return ""
        val type = outbound.string("type")?.lowercase().orEmpty()
        if (type == "naive") {
            val user = outbound.string("username")?.trim().orEmpty()
            val pass = outbound.string("password")?.trim().orEmpty()
            return if (user.isNotEmpty() || pass.isNotEmpty()) "$user:$pass" else ""
        }
        return outbound.string("uuid")?.trim()?.takeIf(String::isNotEmpty) ?: outbound.string("password")?.trim().orEmpty()
    }

    fun fingerprint(config: ParsedConfig, tag: String): String = if (ReportChecks.v4Live) KeyFingerprint.of(of(config, tag)) else ""
}
