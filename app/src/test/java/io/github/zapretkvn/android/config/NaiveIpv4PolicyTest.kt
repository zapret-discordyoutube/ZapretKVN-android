package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner decision 2026-11-29: while a naive line is the selected server, apps get IPv4 answers only (field log of
 * «Hiphopa · Bebepf»: 26 of 67 connections were IPv6 literals, exactly the 26 refused tunnels). Real data: the owner's
 * key when this machine has it (`KVN_TEST_NAIVE_KEY` or `/root/.config/kvn-test-naive-key-android`), the bot's contract line
 * otherwise; the profile is the one the app stores, and the DNS result comes from the real runtime builder.
 */
class NaiveIpv4PolicyTest {
    private val contract = "naive+https://k-7f3a:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ@q417.ru1.example.com:443#Germany"

    private val line: String by lazy { RealSubscription.naiveKeyLines?.firstOrNull() ?: contract }

    private val stored: String by lazy {
        val managed = ImportParser.parse(line, ProfileSource.Link) as ImportCandidate.Managed
        ManagedProfileFactory.subscription(managed.servers)
    }

    private val root: JsonObject by lazy { ParsedConfig.parse(stored).root!! }

    private val naiveHost: String by lazy {
        (root["outbounds"] as JsonArray).map { it as JsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "naive" }["server"]!!.jsonPrimitive.content.lowercase()
    }

    private val naiveTag: String by lazy {
        (root["outbounds"] as JsonArray).map { it as JsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "naive" }["tag"]!!.jsonPrimitive.content
    }

    private fun selectedTag() = BootstrapConfig.selectedProxyTag(ParsedConfig.parse(stored))

    @Test
    fun `the stored profile selects its naive server through the managed selector`() {
        val selected = selectedTag()
        assertNotNull(selected)
        assertEquals(naiveTag, NaiveIpv4Policy.concrete(root, selected)?.get("tag")?.jsonPrimitive?.content)
    }

    @Test
    fun `a selected naive line forces IPv4 answers`() {
        assertTrue(NaiveIpv4Policy.forced(root, selectedTag()))
        assertTrue("a plain tag of the server works too", NaiveIpv4Policy.forced(root, naiveTag))
    }

    @Test
    fun `a row whose public host the service lists as carrying IPv6 keeps IPv6`() {
        assertFalse(NaiveIpv4Policy.forced(root, selectedTag(), ipv6Hosts = setOf(naiveHost)))
        assertTrue("another host in the list changes nothing", NaiveIpv4Policy.forced(root, selectedTag(), setOf("other-row.example")))
    }

    @Test
    fun `nothing is forced for a non-server outbound, an unknown tag or no tag`() {
        assertFalse(NaiveIpv4Policy.forced(root, "direct"))
        assertFalse(NaiveIpv4Policy.forced(root, "no-such-tag"))
        assertFalse(NaiveIpv4Policy.forced(root, null))
        assertFalse(NaiveIpv4Policy.forced(null, selectedTag()))
    }

    @Test
    fun `the runtime builder answers IPv4 only exactly when the effective flag is on and never through a rule`() {
        fun dns(ipv4Only: Boolean): JsonObject {
            val result = RuntimeConfigBuilder.build(
                ParsedConfig.parse(stored),
                options = RuntimeConfigOptions(
                    naiveExecutablePath = "/data/app/lib/arm64/libnaive.so",
                    dnsMode = DnsMode.Secure,
                    proxyIpv4Only = ipv4Only,
                ),
            )
            val ready = result as? RuntimeConfigResult.Ready ?: error("expected a runtime config, got $result")
            return ParsedConfig.parse(ready.json).root!!["dns"] as JsonObject
        }
        for (ipv4Only in listOf(true, false)) {
            val dns = dns(ipv4Only)
            assertEquals(if (ipv4Only) "ipv4_only" else "prefer_ipv4", dns["strategy"]!!.jsonPrimitive.content)
            assertTrue("a rule with a strategy turns on the core's old DNS mode", (dns["rules"] as JsonArray).none { "strategy" in it as JsonObject })
        }
    }

    @Test
    fun `a naive line refuses public IPv6 in the core ahead of the user's rules and only when asked`() {
        fun routeRules(reject: Boolean): List<JsonObject> {
            val result = RuntimeConfigBuilder.build(
                ParsedConfig.parse(stored),
                options = RuntimeConfigOptions(
                    naiveExecutablePath = "/data/app/lib/arm64/libnaive.so",
                    dnsMode = DnsMode.Secure,
                    ipv6Reject = reject,
                ),
            )
            val ready = result as? RuntimeConfigResult.Ready ?: error("expected a runtime config, got $result")
            return ((ParsedConfig.parse(ready.json).root!!["route"] as JsonObject)["rules"] as JsonArray).map { it as JsonObject }
        }
        val rule = RuntimeConfigBuilder.ipv6RejectRule()
        val on = routeRules(true)
        val at = on.indexOf(rule)
        assertTrue("on: the IPv6 refusal is in the runtime config", at >= 0)
        val userRules = ((root["route"] as? JsonObject)?.get("rules") as? JsonArray)?.map { it as JsonObject }.orEmpty()
        userRules.firstOrNull()?.let { first -> assertTrue("it stands above the profile's own rules", at < on.indexOf(first)) }
        assertFalse("off: no refusal", rule in routeRules(false))
    }

    /** Owner 2026-12-31: a move to a server without IPv6 is no reason for a restart. */
    @Test
    fun `both forms stand in a session with both families and a rebuild of the runtime config keeps one of each`() {
        fun built(raw: String, ready: Boolean, mode: DnsMode = DnsMode.Secure) = ((RuntimeConfigBuilder.build(
            ParsedConfig.parse(raw),
            options = RuntimeConfigOptions(naiveExecutablePath = "/data/app/lib/arm64/libnaive.so", dnsMode = mode, proxyIpv4Only = false, ipv4ModeReady = ready),
        ) as RuntimeConfigResult.Ready).json)
        fun rules(json: String, part: String) = ((ParsedConfig.parse(json).root!![part] as? JsonObject)?.get("rules") as? JsonArray).orEmpty().toList()
        fun own(json: String) = listOf("dns", "route").map { part -> rules(json, part).count(AppsIpv4Mode::isOwnRule) }
        val json = built(stored, true)
        assertEquals(listOf(1, 1), own(json))
        assertTrue(AppsIpv4Mode.ready(ParsedConfig.parse(json).root))
        assertTrue("the question for AAAA is judged before any other rule", AppsIpv4Mode.isOwnRule(rules(json, "dns").first()))
        assertEquals("the same place as the refusal of a session without IPv6", listOf(1, 1), own(built(json, true)))
        assertEquals(listOf(0, 0), own(built(stored, false)))
        // the usual mode of people: a subscription brings no DNS and gets ours, with both halves; a DNS of the profile stays word for word, the route has its half
        assertEquals(listOf(1, 1), own(built(stored, true, DnsMode.FromJson)))
        val withDns = JsonObject(ParsedConfig.parse(stored).root!! + ("dns" to ParsedConfig.parse("""{"servers":[{"type":"local","tag":"mine"}],"rules":[{"domain_suffix":["lan"],"server":"mine"}]}""").root!!)).toString()
        val fromJson = built(withDns, true, DnsMode.FromJson)
        assertEquals(1, rules(fromJson, "dns").size)
        assertEquals(1, rules(fromJson, "route").count(AppsIpv4Mode::isOwnRule))
        assertTrue(AppsIpv4Mode.ready(ParsedConfig.parse(fromJson).root))
        // a profile with modes of its own keeps them for itself
        val theirs = ParsedConfig.parse(stored).root!!.let { root ->
            val route = root["route"] as JsonObject
            JsonObject(root + ("route" to JsonObject(route + ("rules" to JsonArray((route["rules"] as? JsonArray).orEmpty() + ParsedConfig.parse("""{"clash_mode":"Direct","action":"route","outbound":"direct"}""").root!!)))))
        }.toString()
        assertEquals(listOf(0, 0), own(built(theirs, true)))
        assertFalse(AppsIpv4Mode.ready(ParsedConfig.parse(built(theirs, true)).root))
    }
}
