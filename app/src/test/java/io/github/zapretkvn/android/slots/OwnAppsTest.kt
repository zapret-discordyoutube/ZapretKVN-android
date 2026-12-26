package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.config.AppRouteSpec
import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.config.RuntimeConfigBuilder
import io.github.zapretkvn.android.config.RuntimeConfigOptions
import io.github.zapretkvn.android.config.RuntimeConfigResult
import io.github.zapretkvn.android.config.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Добавить приложение» of the «Сервисы» tab. The runtime part runs on the REAL VLESS profile of the test person (skipped without it). */
class OwnAppsTest {
    private val chrome = OwnApps.idOf("com.android.chrome")
    private val maps = OwnApps.idOf("ru.yandex.yandexmaps")

    @Test
    fun `an added app is kept with its mode, stands after the ready services and is not offered twice`() {
        val modes = mapOf(chrome to ServiceMode.Own, "youtube" to ServiceMode.Own, maps to ServiceMode.Direct, "gone" to ServiceMode.Own)
        val back = ServiceModes.decode(ServiceModes.encode(modes), legacySlotsOn = false)
        assertEquals(modes - "gone", back)
        assertEquals(listOf("youtube", chrome), ServiceModes.own(back))
        val names = mapOf("com.android.chrome" to "Chrome", "ru.yandex.yandexmaps" to "Карты")
        assertEquals(listOf("youtube", chrome, SlotIds.DEFAULT), SlotCatalog.forServices(ServiceModes.own(back), emptyMap(), ownApps = names).map { it.id })
        assertEquals("Chrome", SlotCatalog.forServices(listOf(chrome), emptyMap(), ownApps = names).first().title)
        assertEquals(listOf("Chrome", "Карты"), OwnApps.catalog(names).takeLast(2).map { it.title })
        assertEquals(setOf("org.telegram.messenger", "org.zastogram.messenger.dev"), OwnApps.ready(listOf("org.telegram.messenger", "org.zastogram.messenger.dev", "com.android.chrome")))
        assertEquals("a torrent program never gets a server", setOf("com.utorrent.client"), OwnApps.ready(listOf("com.utorrent.client", "com.android.chrome")))
    }

    @Test
    fun `on the real profile an added browser leaves through its own server and YouTube in it through the YouTube service`() {
        RealSubscription.requireIt()
        val root = ParsedConfig.parse(RealSubscription.vlessProfile).root as JsonObject
        val managed = SlotRoutes.managedServers(root)!!
        val modes = mapOf(chrome to ServiceMode.Own, "youtube" to ServiceMode.Own, "discord" to ServiceMode.Main, maps to ServiceMode.Direct)
        val wanted = managed.tags.last { it != managed.selected }
        val definitions = SlotCatalog.forServices(ServiceModes.own(modes), mapOf(chrome to wanted))
        val plan = SlotPlanner.plan(definitions, managed.tags, managed.selected)
        assertEquals(wanted, plan.specs.single { it.slotId == chrome }.defaultMember)
        val built = RuntimeConfigBuilder.build(
            JsonConfig.compact.encodeToString(JsonObject.serializer(), root),
            options = RuntimeConfigOptions(dnsMode = DnsMode.Automatic, slotRoutes = plan.specs, appRoutes = AppRouteSpec.of(modes, emptyList())),
        ) as RuntimeConfigResult.Ready
        val config = JsonConfig.parse(built.json) as JsonObject
        fun rules(part: String) = ((config[part] as JsonObject)["rules"] as JsonArray).map { it as JsonObject }
        fun has(rule: JsonObject, field: String, value: String) = (rule[field] as? JsonArray)?.any { (it as JsonPrimitive).content == value } == true
        val route = rules("route")
        val browser = route.indexOfFirst { has(it, "package_name", "com.android.chrome") }
        assertEquals(SlotSelectors.tag(chrome), route[browser].string("outbound"))
        assertEquals("direct", route.first { has(it, "package_name", "ru.yandex.yandexmaps") }.string("outbound"))
        assertTrue("YouTube's names stand before the browser", route.indexOfFirst { has(it, "domain_suffix", "googlevideo.com") } in 0 until browser)
        assertTrue("a ready service on the main server too", route.indexOfFirst { has(it, "domain_suffix", "discord.com") } in 0 until browser)
        val dns = rules("dns")
        val browserDns = dns.indexOfFirst { has(it, "package_name", "com.android.chrome") }
        assertEquals(SlotDns.tag(chrome), dns[browserDns].string("server"))
        assertTrue(dns.indexOfFirst { has(it, "domain_suffix", "googlevideo.com") } in 0 until browserDns)
        // The traffic of the page is counted by the same order.
        val router = ServiceSlotRouter(plan.definitions)
        assertEquals("youtube", router.slotFor("com.android.chrome", "r1.googlevideo.com", null))
        assertEquals(chrome, router.slotFor("com.android.chrome", "example.org", "203.0.113.7"))
        assertEquals(SlotIds.DEFAULT, router.slotFor("com.example.other", "example.org", null))
    }
}
