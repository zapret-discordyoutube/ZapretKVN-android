package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * ChatGPT, Claude and Gemini refuse a Russian address themselves: past the tunnel they never work, whatever the profile says about
 * "the rest". Report of 2026-12-22 (the Gemini program did not work while its site did): the site is in the blocked-sites list, the
 * names the program itself asks were in no list, so with `final = direct` only the program broke. Owner: «чтобы приложение всё чинило само».
 *
 * The rule lives in the runtime copy, right after [ForcedProxyDomains]. What the person said wins: the mode of the service on the
 * «Сервисы» tab (its rules stand above) or a rule of the profile that names the site ([namesFor]).
 * The names are `shared/region-locked-domains.json`, one file for both apps; the Windows module is `Kvn.Slots/RegionLocked.cs`.
 */
internal object RegionLockedDomains {
    val openai: List<String> = listOf(
        "openai.com",
        "chatgpt.com",
        "chat.com",
        "oaistatic.com",
        "oaistatsig.com",
        "oaiusercontent.com",
        "sora.com",
        "openai.com.cdn.cloudflare.net",
        "chatgpt.livekit.cloud",
        "host.livekit.cloud",
        "turn.livekit.cloud",
    )

    val anthropic: List<String> = listOf(
        "anthropic.com",
        "claude.ai",
        "claude.com",
        "claude.app",
        "claude.site",
        "claudeusercontent.com",
        "claudemcpclient.com",
        "claudemcpcontent.com",
    )

    val gemini: List<String> = listOf(
        "gemini.google.com",
        "gemini.google",
        "gemini.gstatic.com",
        "bard.google.com",
        "geminiweb-pa.clients.google.com",
        "geminiweb-pa.clients6.google.com",
        "robinfrontend-pa.googleapis.com",
        "proactivebackend-pa.googleapis.com",
        "geller-pa.googleapis.com",
        "generativelanguage.googleapis.com",
        "generativeai.google",
        "ai.google.dev",
        "ai.studio",
        "aistudio.google.com",
        "makersuite.google.com",
        "alkalicore-pa.clients.google.com",
        "alkalicore-pa.clients6.google.com",
        "alkalimakersuite-pa.clients.google.com",
        "alkalimakersuite-pa.clients6.google.com",
        "webchannel-alkalimakersuite-pa.clients.google.com",
        "webchannel-alkalimakersuite-pa.clients6.google.com",
        "alkalimining-pa.googleapis.com",
        "appsgenaiserver-pa.clients.google.com",
        "appsgenaiserver-pa.clients6.google.com",
        "appsgenaiserver-pa.googleapis.com",
        "cloudaicompanion.googleapis.com",
        "cloudcode-pa.googleapis.com",
        "daily-cloudcode-pa.googleapis.com",
        "aicode.clients.google.com",
        "aicode.clients6.google.com",
        "aicode.googleapis.com",
        "aida.googleapis.com",
        "antigravity.google",
        "antigravity-unleash.goog",
        "notebooklm.google.com",
        "notebooklm.google",
        "notebook.google.com",
        "notebook.google",
        "notebooklm.googleapis.com",
        "notebooklm-pa.googleapis.com",
        "labstailwind.pa.googleapis.com",
        "jules.google.com",
        "jules.google",
        "labs.google.com",
        "labs.google",
        "flow.google.com",
        "flow.google",
        "aisandbox-pa.googleapis.com",
        "opal.google.com",
        "opal.google",
    )

    val suffixes: List<String> = openai + anthropic + gemini
    private val known: Set<String> = suffixes.toSet()

    /**
     * The names to lead through the VPN with this profile: all but the ones a rule of the person sends elsewhere. None when the
     * profile takes only Russia through the VPN: that person is abroad on a Russian server, and there the VPN is what breaks them.
     */
    fun namesFor(root: JsonObject, profileRules: List<JsonElement>, proxyTag: String?): List<String> {
        val route = root["route"] as? JsonObject
        val rules = profileRules.mapNotNull { it as? JsonObject }
        if (route?.text("final") != proxyTag && rules.any { it.text("outbound") == proxyTag && it.names("rule_set").any { tag -> tag.startsWith(RUSSIAN_SETS) } }) return emptyList()
        val inline = (route?.get("rule_set") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associate { set ->
            set.text("tag") to (set["rules"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it.keys.all { key -> key in PLAIN_KEYS } }.flatMap { it.sites() }
        }
        val other = rules.filter { sendsElsewhere(it, proxyTag) }.flatMap { rule -> rule.sites() + rule.names("rule_set").flatMap { inline[it].orEmpty() } }
        return if (other.isEmpty()) suffixes else suffixes.filterNot { name -> other.any { name == it || name.endsWith(".$it") } }
    }

    fun rule(names: List<String>, proxyTag: String): JsonObject = buildJsonObject {
        put("domain_suffix", JsonArray(names.map(::JsonPrimitive)))
        put("action", "route")
        put("outbound", proxyTag)
    }

    fun dnsRule(names: List<String>, server: String, ipv4Only: Boolean): JsonObject = buildJsonObject {
        put("domain_suffix", JsonArray(names.map(::JsonPrimitive)))
        put("action", "route")
        put("server", server)
        if (ipv4Only) put("strategy", "ipv4_only")
    }

    /** Our own rule of an earlier build: it is replaced, not multiplied. */
    fun isOwnRule(element: JsonElement): Boolean {
        val rule = element as? JsonObject ?: return false
        if (rule.keys != setOf("domain_suffix", "action", "outbound") || rule.text("outbound")?.startsWith("zapret-") != true) return false
        val names = rule.names("domain_suffix")
        return names.isNotEmpty() && names.all { it in known }
    }

    /** A rule bound to an app, a port or a protocol as well speaks only of those, so it does not count. */
    private fun sendsElsewhere(rule: JsonObject, proxyTag: String?): Boolean {
        val action = rule.text("action") ?: "route"
        if (action != "reject" && !(action == "route" && rule.text("outbound") != proxyTag)) return false
        return rule.keys.all { it in PLAIN_KEYS }
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.names(key: String): List<String> = when (val value = this[key]) {
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(value.contentOrNull)
        else -> emptyList()
    }.map { it.trimStart('.') }

    private fun JsonObject.sites(): List<String> = names("domain") + names("domain_suffix")

    private const val RUSSIAN_SETS = "zapret-ru-"
    private val PLAIN_KEYS = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex", "rule_set", "ip_cidr", "ip_is_private", "action", "outbound", "method")
}
