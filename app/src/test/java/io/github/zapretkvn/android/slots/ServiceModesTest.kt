package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.config.AppRouteSpec
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.ForcedProxyDomains
import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.config.RuntimeConfigBuilder
import io.github.zapretkvn.android.config.RuntimeConfigOptions
import io.github.zapretkvn.android.config.RuntimeConfigResult
import io.github.zapretkvn.android.config.string
import io.github.zapretkvn.core.uimodel.ServerName
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The «Сервисы» tab like Windows (owner 2026-12-18): every service has a mode; the old single switch moves to YouTube, Telegram and the
 * four AI services; own = a slot (with a country pool), main / direct = route rules. The runtime parts run on the REAL VLESS profile of
 * the vpnbot test person (skipped without it); nothing prints a server name or address.
 */
class ServiceModesTest {
    @Test
    fun `the old switch becomes YouTube, Telegram and the four AI services, and the AI pin goes to all four`() {
        assertEquals(emptyMap<String, ServiceMode>(), ServiceModes.decode(null, legacySlotsOn = false))
        val migrated = ServiceModes.decode(null, legacySlotsOn = true)
        assertEquals((listOf("youtube", "telegram") + ServiceCatalog.AI_SPLIT).toSet(), migrated.keys)
        assertTrue(migrated.values.all { it == ServiceMode.Own })
        val stored = ServiceModes.encode(mapOf("discord" to ServiceMode.Main, "openai" to ServiceMode.Own, "steam" to ServiceMode.Direct, "x" to ServiceMode.Own))
        assertEquals(mapOf("openai" to ServiceMode.Own, "discord" to ServiceMode.Main, "steam" to ServiceMode.Direct), ServiceModes.decode(stored, legacySlotsOn = true))
        assertEquals(emptyMap<String, ServiceMode>(), ServiceModes.decode("", legacySlotsOn = true))   // the person turned everything off
        val pins = ServiceModes.migratePins(mapOf("ai" to "B", "youtube" to "C", "gemini" to "D"))
        assertEquals(mapOf("youtube" to "C", "gemini" to "D", "openai" to "B", "anthropic" to "B", "otherai" to "B"), pins)
        // every name and app of the old AI slot is covered by the four
        val four = ServiceCatalog.AI_SPLIT.map { ServiceCatalog.byId(it)!! }
        assertTrue(io.github.zapretkvn.android.slots.ai.AiSlot.domains.all { d -> four.any { d in it.domainSuffixes } })
        assertTrue(io.github.zapretkvn.android.slots.ai.AiSlot.packages.all { p -> four.any { p in it.packages } })
    }

    @Test
    fun `on the real profile a country limits the service's pool and main or direct services get their own route rules`() {
        RealSubscription.requireIt()
        val root = ParsedConfig.parse(RealSubscription.vlessProfile).root as JsonObject
        val managed = SlotRoutes.managedServers(root)!!
        val flags = managed.tags.mapNotNull { ServerName.parse(it).flag }.groupingBy { it }.eachCount()
        val flag = flags.entries.filter { it.value >= 2 }.maxBy { it.value }.key
        val pool = managed.tags.filter { ServerName.parse(it).flag == flag }
        val plan = SlotPlanner.plan(SlotCatalog.forServices(listOf("openai", "youtube"), emptyMap(), mapOf("openai" to pool)), managed.tags, managed.selected)
        assertEquals(listOf("openai", "youtube"), plan.specs.map { it.slotId })
        val openai = plan.specs.single { it.slotId == "openai" }
        assertTrue("the AI service's servers are all of the chosen country", openai.members.all { ServerName.parse(it).flag == flag })
        assertTrue(openai.defaultMember in pool)

        val modes = mapOf("openai" to ServiceMode.Own, "youtube" to ServiceMode.Own, "discord" to ServiceMode.Main, "steam" to ServiceMode.Direct)
        val built = RuntimeConfigBuilder.build(
            JsonConfig.compact.encodeToString(JsonObject.serializer(), root),
            options = RuntimeConfigOptions(dnsMode = DnsMode.Automatic, slotRoutes = plan.specs, appRoutes = AppRouteSpec.of(modes, emptyList())),
        ) as RuntimeConfigResult.Ready
        val rules = ((JsonConfig.parse(built.json) as JsonObject)["route"] as JsonObject)["rules"] as JsonArray
        val list = rules.map { it as JsonObject }
        fun index(pred: (JsonObject) -> Boolean) = list.indexOfFirst(pred)
        fun has(rule: JsonObject, field: String, value: String) = (rule[field] as? JsonArray)?.any { (it as JsonPrimitive).content == value } == true
        val discord = index { has(it, "package_name", "com.discord") }
        val steam = index { has(it, "package_name", "com.valvesoftware.android.steam.community") }
        val openaiApp = index { has(it, "package_name", "com.openai.chatgpt") }
        assertTrue(discord >= 0 && steam >= 0 && openaiApp >= 0)
        assertEquals("discord goes through the main server", "zapret-proxy", list[discord].string("outbound"))
        assertEquals("steam goes straight past the tunnel", "direct", list[steam].string("outbound"))
        assertEquals(SlotSelectors.tag("openai"), list[openaiApp].string("outbound"))
        val forced = index { ForcedProxyDomains.isForcedRule(it) }
        assertTrue("the service rules stand before the forced names", discord < forced && steam < forced)
        assertTrue("names too", list.any { has(it, "domain_suffix", "discord.com") && it.string("outbound") == "zapret-proxy" })
    }
}
