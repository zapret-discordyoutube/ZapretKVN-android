package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.config.DnsMode
import io.github.zapretkvn.android.config.DnsRuleStrategy
import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.config.ParsedConfig
import io.github.zapretkvn.android.config.RealSubscription
import io.github.zapretkvn.android.config.RuntimeConfigBuilder
import io.github.zapretkvn.android.config.RuntimeConfigOptions
import io.github.zapretkvn.android.config.RuntimeConfigResult
import io.github.zapretkvn.android.config.string
import io.github.zapretkvn.android.profiles.ProfileMetadata
import io.github.zapretkvn.android.profiles.ProfileServerCatalog
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.ui.services.buildServicesUi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A NaiveProxy server as a service slot's server (field report 2026-12-02: the Services tab listed the VLESS and the
 * Hysteria2 subscription but not the Naive one, and the pool dropped naive outbounds for the same reason).
 *
 * Real data only (owner rule 2026-11-25): the active profile is the real VLESS profile of the vpnbot test person, the
 * other profiles are its real Hysteria2 profile and the REAL NaiveProxy person's profile (two rows), all imported and
 * stored by the app's own code; the tab, the pool, the planner and the runtime builder are the real ones. Without the
 * files on the machine the tests skip (honest "unproven"). Nothing here prints a server name or address.
 */
class NaiveServiceSlotsTest {
    private val activeId = "a".repeat(32)
    private val hysteriaId = "b".repeat(32)
    private val naiveId = "c".repeat(32)
    private val libnaive = "/data/app/test/lib/arm64/libnaive.so"

    @Before
    fun realDataIsThere() {
        RealSubscription.requireIt()
        RealSubscription.naiveProfile
    }

    private fun profileServers(id: String, name: String, raw: String) =
        ProfileServers(id, name, (ParsedConfig.parse(raw).root as JsonObject))

    private val active by lazy { profileServers(activeId, "VLESS", RealSubscription.vlessProfile) }
    private val hysteria by lazy { profileServers(hysteriaId, "Hysteria", RealSubscription.hysteriaProfile) }
    private val naive by lazy { profileServers(naiveId, "Naive", RealSubscription.naiveProfile) }

    private fun JsonObject.outbounds() = (this["outbounds"] as JsonArray).map { it as JsonObject }

    private fun naiveTags(profile: ProfileServers) =
        profile.root.outbounds().filter { it.string("type") == "naive" }.map { it.string("tag")!! }

    @Test
    fun `the Services tab offers the servers of a naive profile next to the other protocols`() {
        val profiles = listOf(active, hysteria, naive).map { ProfileMetadata(it.profileId, it.profileName, ProfileSource.Subscription, 1L, 1L) }
        val summaries = listOf(active, hysteria, naive).associate {
            it.profileId to ProfileServerCatalog.summarize(JsonConfig.compact.encodeToString(JsonObject.serializer(), it.root))
        }
        val ui = buildServicesUi(
            enabled = true, connected = false, slots = emptyList(), profiles = profiles, summaries = summaries,
            activeProfileId = activeId, pins = emptyMap(), hide = false, mainServerTitle = null,
        )
        val naiveRealCount = naiveTags(naive).size
        assertTrue("the real naive person has servers", naiveRealCount >= 1)
        for (service in ui.services) {
            val listed = service.profiles.firstOrNull { it.name == "Naive" }
            assertNotNull("«${service.title}» lists the naive profile", listed)
            assertEquals(naiveRealCount, listed!!.servers.size)
            assertTrue(listed.servers.all { it.protocol == "NaiveProxy" })
            assertEquals(listOf("VLESS", "Hysteria", "Naive"), service.profiles.map { it.name })
        }
    }

    @Test
    fun `a naive server of another profile joins the pool, gets the client path and carries the slot's names over IPv4`() {
        val foreign = ForeignServers.collect(active, listOf(active, hysteria, naive))
        val naiveForeign = foreign.filter { it.outbound.string("type") == "naive" }
        assertEquals("every real naive row joins", naiveTags(naive).size, naiveForeign.size)

        val pins = mapOf("youtube" to naiveForeign.first().ref.encode())
        val runtimePins = ForeignServers.runtimePins(pins, activeId, foreign)
        assertEquals(mapOf("youtube" to naiveForeign.first().runtimeTag), runtimePins)

        val managed = SlotRoutes.managedServers(active.root)!!
        val naiveRuntimeTags = naiveForeign.map { it.runtimeTag }.toSet()
        val plan = SlotPlanner.plan(
            SlotCatalog.withPins(runtimePins),
            managed.tags + foreign.map { it.runtimeTag },
            managed.selected,
            ipv4OnlyServers = naiveRuntimeTags,
        )
        val youtube = plan.specs.single { it.slotId == "youtube" }
        assertEquals("the pinned naive server is where the slot starts", naiveForeign.first().runtimeTag, youtube.defaultMember)
        assertTrue("the slot asks for IPv4-only names while a naive line is in its pool", youtube.ipv4Only)

        val raw = JsonConfig.compact.encodeToString(JsonObject.serializer(), active.root)
        val built = RuntimeConfigBuilder.build(
            raw,
            options = RuntimeConfigOptions(
                dnsMode = DnsMode.Automatic,
                proxyIpv4Only = false,
                slotRoutes = plan.specs,
                extraOutbounds = foreign.map { it.outbound },
                naiveExecutablePath = libnaive,
            ),
        ) as RuntimeConfigResult.Ready
        val root = JsonConfig.parse(built.json) as JsonObject
        val byTag = root.outbounds().associateBy { it.string("tag") }

        val selector = byTag.getValue("zapret-slot-youtube")
        val members = (selector["outbounds"] as JsonArray).map { (it as JsonPrimitive).content }
        assertEquals(youtube.defaultMember, selector.string("default"))
        assertTrue("the naive servers are members of the slot's selector", members.containsAll(naiveRuntimeTags))
        for (tag in naiveRuntimeTags) {
            val outbound = byTag.getValue(tag)
            assertEquals("naive", outbound.string("type"))
            assertEquals("the stock client's path is set on a naive server that came from another profile", libnaive, outbound.string("executable_path"))
        }

        val dns = (root["dns"] as JsonObject)["rules"] as JsonArray
        val slotRules = dns.map { it as JsonObject }.filter { it.string("server") == SlotDns.tag("youtube") }
        assertTrue(slotRules.isNotEmpty())
        val telegramRules = dns.map { it as JsonObject }.filter { it.string("server") == SlotDns.tag("telegram") }
        assertTrue(telegramRules.isNotEmpty())
        // The apps keep IPv6, so the slots say it themselves: an empty AAAA answer right in front of each of their rules.
        for (rule in slotRules + telegramRules) {
            val twin = dns[dns.indexOf(rule) - 1]
            assertTrue("with a naive line in the pool every slot is IPv4-only", DnsRuleStrategy.isTwinOf(twin, rule))
            assertEquals("AAAA", ((twin as JsonObject)["query_type"] as JsonArray).single().let { (it as JsonPrimitive).content })
        }
        assertTrue("one rule with a strategy next to a query_type stops the core", dns.none { "strategy" in it as JsonObject })

        // The runtime copy fed back in: the same rules, and none of the pairs is left behind when IPv4 only becomes general.
        fun rebuilt(ipv4Only: Boolean) = ((JsonConfig.parse((RuntimeConfigBuilder.build(
            built.json,
            options = RuntimeConfigOptions(
                dnsMode = DnsMode.Automatic, proxyIpv4Only = ipv4Only, slotRoutes = plan.specs,
                extraOutbounds = foreign.map { it.outbound }, naiveExecutablePath = libnaive,
            ),
        ) as RuntimeConfigResult.Ready).json) as JsonObject)["dns"] as JsonObject)["rules"] as JsonArray
        assertEquals(dns, rebuilt(ipv4Only = false))
        assertTrue(rebuilt(ipv4Only = true).none { "query_type" in it as JsonObject || "strategy" in it })
    }

    @Test
    fun `a slot with no naive server in its pool keeps IPv6 answers`() {
        val foreign = ForeignServers.collect(active, listOf(active, hysteria))
        val managed = SlotRoutes.managedServers(active.root)!!
        val plan = SlotPlanner.plan(
            SlotCatalog.withPins(emptyMap()), managed.tags + foreign.map { it.runtimeTag }, managed.selected,
            ipv4OnlyServers = emptySet(),
        )
        assertEquals("the planner makes the three slots", 3, plan.specs.size)
        assertTrue(plan.specs.none { it.ipv4Only })
        val raw = JsonConfig.compact.encodeToString(JsonObject.serializer(), active.root)
        val built = RuntimeConfigBuilder.build(
            raw,
            options = RuntimeConfigOptions(dnsMode = DnsMode.Automatic, proxyIpv4Only = false, slotRoutes = plan.specs, extraOutbounds = foreign.map { it.outbound }),
        ) as RuntimeConfigResult.Ready
        val rules = ((JsonConfig.parse(built.json) as JsonObject)["dns"] as JsonObject)["rules"] as JsonArray
        val slotRules = rules.map { it as JsonObject }.filter { SlotDns.isSlotDnsServer(it.string("server")) }
        assertTrue("slot DNS rules exist (dns rules: ${rules.size})", slotRules.isNotEmpty())
        assertTrue(slotRules.none { it.string("strategy") == "ipv4_only" })
    }

    @Test
    fun `a build without the stock client refuses a naive server that only came in as a pool member`() {
        val foreign = ForeignServers.collect(active, listOf(active, naive))
        val managed = SlotRoutes.managedServers(active.root)!!
        val plan = SlotPlanner.plan(SlotCatalog.withPins(emptyMap()), managed.tags + foreign.map { it.runtimeTag }, managed.selected)
        val raw = JsonConfig.compact.encodeToString(JsonObject.serializer(), active.root)
        val built = RuntimeConfigBuilder.build(
            raw,
            options = RuntimeConfigOptions(dnsMode = DnsMode.Automatic, slotRoutes = plan.specs, extraOutbounds = foreign.map { it.outbound }),
        )
        assertTrue("an outbound without executable_path would fail inside the core", built is RuntimeConfigResult.Invalid)
        assertTrue((built as RuntimeConfigResult.Invalid).message.contains("naive"))
    }

    @Test
    fun `a pinned server of another profile joins even past the cap`() {
        // The real Hysteria2 profile, its real servers repeated on their own ports until the cap is passed.
        val servers = hysteria.root.outbounds().filter { it.string("server") != null && it.string("type") == "hysteria2" }
        assertTrue(servers.isNotEmpty())
        val many = (0 until ForeignServers.MAX_SERVERS * 2).map { index ->
            val source = servers[index % servers.size]
            JsonObject(source + mapOf("tag" to JsonPrimitive("copy-$index"), "server_port" to JsonPrimitive(20000 + index)))
        }
        val tags = many.map { it.string("tag")!! }
        val selector = JsonObject(
            mapOf(
                "type" to JsonPrimitive("selector"), "tag" to JsonPrimitive("zapret-proxy"),
                "outbounds" to JsonArray(tags.map(::JsonPrimitive)), "default" to JsonPrimitive(tags.first()),
            ),
        )
        val big = ProfileServers(hysteriaId, "Big", JsonObject(mapOf("outbounds" to JsonArray(many + selector))))
        val last = ServerRef(hysteriaId, tags.last())
        val without = ForeignServers.collect(active, listOf(big))
        assertEquals(ForeignServers.MAX_SERVERS, without.size)
        assertFalse("the last server is past the cap", without.any { it.ref == last })
        val with = ForeignServers.collect(active, listOf(big), pinned = setOf(last))
        assertEquals(ForeignServers.MAX_SERVERS + 1, with.size)
        assertTrue(with.any { it.ref == last })
    }
}
