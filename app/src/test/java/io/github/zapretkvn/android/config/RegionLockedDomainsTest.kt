package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.routing.InstalledRuleSets
import io.github.zapretkvn.android.routing.RoutingConfigEditor
import io.github.zapretkvn.android.routing.RoutingPreset
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The routing modes of the app applied by its own editor to the profile of the real subscription; the names are the ones the Gemini program asks (report of 2026-12-22). */
class RegionLockedDomainsTest {
    private val program = listOf(
        "geminiweb-pa.clients6.google.com", "daily-cloudcode-pa.googleapis.com", "proactivebackend-pa.googleapis.com",
        "alkalimining-pa.googleapis.com", "robinfrontend-pa.googleapis.com",
    )

    private fun runtime(preset: RoutingPreset): JsonObject {
        RealSubscription.requireIt()
        val sets = InstalledRuleSets(1, mapOf("zapret-ru-domains" to "/data/ru-domains.srs", "zapret-ru-ip" to "/data/ru-ip.srs"))
        val profile = RoutingConfigEditor.apply(RealSubscription.vlessProfile, preset, emptyList(), sets).json
        val built = RuntimeConfigBuilder.build(profile, options = RuntimeConfigOptions(dnsMode = DnsMode.Automatic)) as RuntimeConfigResult.Ready
        // A second build of the built config must not multiply the rule.
        val again = RuntimeConfigBuilder.build(built.json, options = RuntimeConfigOptions(dnsMode = DnsMode.Automatic)) as RuntimeConfigResult.Ready
        assertEquals(own(Json.parseToJsonElement(built.json) as JsonObject).size, own(Json.parseToJsonElement(again.json) as JsonObject).size)
        return Json.parseToJsonElement(built.json) as JsonObject
    }

    private fun rules(root: JsonObject, section: String) = ((root[section] as JsonObject)["rules"] as JsonArray).map { it as JsonObject }
    private fun own(root: JsonObject) = rules(root, "route").filter(RegionLockedDomains::isOwnRule)
    private fun JsonObject.covers(host: String) = (this["domain_suffix"] as? JsonArray).orEmpty().any { s -> (s as JsonPrimitive).content.let { host == it || host.endsWith(".$it") } }
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    @Test
    fun `with only the selected sites through the VPN the Gemini program and its DNS still go through it`() {
        for (preset in listOf(RoutingPreset.OnlySelectedSites, RoutingPreset.RussiaDirect, RoutingPreset.AllThroughVpn)) {
            val root = runtime(preset)
            for (host in program + listOf("chatgpt.com", "claude.ai")) {
                assertEquals("$preset $host", "zapret-proxy", rules(root, "route").first { it.covers(host) }.text("outbound"))
                assertEquals("$preset $host", "zapret-secure-dns", rules(root, "dns").first { it.covers(host) }.text("server"))
            }
            assertTrue("$preset: nothing else of Google moves", rules(root, "route").none { it.covers("drive.google.com") })
        }
    }

    @Test
    fun `a person abroad who takes only Russia through the VPN is left alone`() {
        assertTrue(own(runtime(RoutingPreset.RussiaVpn)).isEmpty())
    }

    @Test
    fun `the Kotlin lists are the shared file`() {
        val file = listOf(File("../shared/region-locked-domains.json"), File("shared/region-locked-domains.json")).first(File::isFile)
        val services = (Json.parseToJsonElement(file.readText(Charsets.UTF_8)) as JsonObject)["services"] as JsonObject
        fun names(id: String) = (services.getValue(id) as JsonArray).map { (it as JsonPrimitive).content }
        assertEquals(names("openai"), RegionLockedDomains.openai)
        assertEquals(names("anthropic"), RegionLockedDomains.anthropic)
        assertEquals(names("gemini"), RegionLockedDomains.gemini)
        assertEquals("no name twice", RegionLockedDomains.suffixes.size, RegionLockedDomains.suffixes.toSet().size)
    }
}
