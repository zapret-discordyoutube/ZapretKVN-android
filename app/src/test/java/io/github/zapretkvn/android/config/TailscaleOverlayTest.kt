package io.github.zapretkvn.android.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tailscale inside the core (owner 2026-12-24) on the profile the app stores for the real subscription of the test person. */
class TailscaleOverlayTest {
    private val node = TailnetOptions(stateDirectory = "/data/user/0/io.github.zapretkvn.android/files/tailscale", hostname = "pixel-8-kvn")

    private fun build(tailnet: TailnetOptions?, mode: DnsMode = DnsMode.Automatic, share: LanShareOptions? = null): JsonObject {
        val result = RuntimeConfigBuilder.build(
            RealSubscription.vlessProfile,
            options = RuntimeConfigOptions(
                dnsMode = mode, blockQuic = true, ipv6Reject = true, blockedPackages = setOf("com.example.blocked"),
                healthCheckPackageName = "io.github.zapretkvn.android", tailnet = tailnet, lanShare = share,
            ),
        )
        return (result as RuntimeConfigResult.Ready).config.root!!
    }

    private fun JsonObject.items(section: String, key: String) = ((this[section] as JsonObject)[key] as JsonArray).map { it as JsonObject }
    private fun JsonObject.word(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.words(key: String) = (this[key] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty()

    @Test
    fun `without Tailscale the config has no trace of it`() {
        assertFalse("zapret-tailnet" in build(null).toString())
    }

    @Test
    fun `the refusal of what comes from the tailnet is the first route rule`() {
        for (share in listOf(null, LanShareOptions("192.168.1.40", 10808, "ab12cd34", "p4ssw0rdp4ssw0rd", openPort = 10809))) {
            val first = build(node, share = share).items("route", "rules").first()
            assertEquals(listOf(TailscaleOverlay.TAG), first.words("inbound"))
            assertEquals("reject", first.word("action"))
        }
    }

    @Test
    fun `tailnet addresses go to the node before the refusals of QUIC and IPv6 and before every server`() {
        for (mode in listOf(DnsMode.Automatic, DnsMode.Android, DnsMode.Secure)) {
            val rules = build(node, mode).items("route", "rules")
            val own = rules.indexOfFirst { it.word("outbound") == TailscaleOverlay.TAG }
            assertEquals(TailscaleOverlay.ADDRESSES, rules[own].words("ip_cidr"))
            // A name only finds its address: a domain of the home DNS may point into the Wi-Fi, where the node has no way.
            assertEquals(listOf(TailscaleOverlay.TAG), rules[own - 1].words("preferred_by"))
            assertEquals("resolve", rules[own - 1].word("action"))
            assertEquals(TailscaleOverlay.DNS_TAG, rules[own - 1].word("server"))
            assertEquals("$mode", 1, rules.count { it.word("outbound") == TailscaleOverlay.TAG })
            val otherOutbound = rules.indexOfFirst { it.word("action") == "route" && it.word("outbound") != TailscaleOverlay.TAG }
            // The next one: a home name with an address of the Wi-Fi goes straight, whatever the routing mode says about private addresses.
            assertEquals("$mode", own + 1, otherOutbound)
            assertEquals(TailscaleOverlay.LAN_TAG, rules[otherOutbound].word("outbound"))
            assertEquals("and", rules[otherOutbound].word("mode"))
            val quic = rules.indexOfFirst { it.word("action") == "reject" && "443" in (it["port"]?.toString().orEmpty()) }
            assertTrue("$mode", quic > own)
            // DNS questions still belong to the app's DNS, and an app without internet stays without it.
            assertTrue("$mode", rules.indexOfFirst { it.word("action") == "hijack-dns" } in 0 until own)
            assertTrue("$mode", rules.indexOfFirst { "com.example.blocked" in it.words("package_name") } in 0 until own)
        }
    }

    @Test
    fun `names of the tailnet are asked before the rules of the servers and after the refusals`() {
        for (mode in listOf(DnsMode.Automatic, DnsMode.Android, DnsMode.Secure)) {
            val rules = build(node.copy(homeDomain = "home.arpa", homeDns = "100.64.0.1"), mode).items("dns", "rules")
            val picks = rules.filterNot { it.word("action") == "reject" }
            assertEquals("$mode", listOf("home.arpa"), picks[0].words("domain"))
            assertEquals("$mode", TailscaleOverlay.HOME_DNS_TAG, picks[0].word("server"))
            // From the first second and never kept: before the node had its names, a public «no such name» stood for five minutes (2026-12-25).
            assertEquals("$mode", listOf(".ts.net"), picks[1].words("domain_suffix"))
            assertEquals("$mode", listOf(TailscaleOverlay.DNS_TAG), picks[2].words("preferred_by"))
            for (rule in picks.subList(1, 3)) { assertEquals("$mode", TailscaleOverlay.DNS_TAG, rule.word("server")); assertEquals("$mode", "true", rule.word("disable_cache")) }
            assertEquals("$mode", "reject", rules.first().word("action"))
        }
    }

    @Test
    fun `the node talks to Tailscale through the selected server and takes no files`() {
        val root = build(node)
        val endpoint = (root["endpoints"] as JsonArray).map { it as JsonObject }.single { it.word("tag") == TailscaleOverlay.TAG }
        assertEquals(BootstrapConfig.selectedProxyTag(ParsedConfig.of(root, root.toString())), endpoint.word("detour"))
        assertEquals("true", endpoint.word("taildrop_disabled"))
        assertFalse("listen_port" in endpoint)
        assertEquals("45678", (build(node.copy(listenPort = 45678))["endpoints"] as JsonArray).map { it as JsonObject }.single { it.word("tag") == TailscaleOverlay.TAG }.word("listen_port"))
        assertFalse("accept_routes" in endpoint)
        assertFalse("auth_key" in endpoint)
    }

    @Test
    fun `the node asks for IPv4 addresses only while the apps do`() {
        fun endpoint(strategy: String?): JsonObject {
            val plain = build(null)
            val dns = (plain["dns"] as JsonObject).let { if (strategy == null) JsonObject(it - "strategy") else JsonObject(it + ("strategy" to JsonPrimitive(strategy))) }
            return (TailscaleOverlay.apply(JsonObject(plain + ("dns" to dns)), node, "zapret-proxy")["endpoints"] as JsonArray).map { it as JsonObject }.single { it.word("tag") == TailscaleOverlay.TAG }
        }
        val resolver = endpoint("ipv4_only")["domain_resolver"] as JsonObject
        assertEquals("ipv4_only", resolver.word("strategy"))
        assertTrue(resolver.word("server") in (build(null).items("dns", "servers").map { it.word("tag") }))
        assertFalse("domain_resolver" in endpoint(null))
    }

    @Test
    fun `guests of the home share do not get into the tailnet`() {
        val rules = build(node, share = LanShareOptions("192.168.1.40", 10808, "ab12cd34", "p4ssw0rdp4ssw0rd")).items("route", "rules")
        val own = rules.indexOfFirst { it.word("outbound") == TailscaleOverlay.TAG }
        val guests = rules.take(own).filter { LanShareOptions.TAG in it.words("inbound") && it.word("action") == "reject" }
        assertEquals(2, guests.size)
    }

    @Test
    fun `an app that is here for the home only keeps its own internet`() {
        val apps = setOf("app.alextran.immich", "com.example.homepanel")
        for (mode in listOf(DnsMode.Automatic, DnsMode.Android, DnsMode.Secure)) {
            val root = build(node.copy(homeApps = apps), mode)
            val rules = root.items("route", "rules")
            val own = rules.indexOfFirst { it.words("package_name") == apps.sorted() }
            assertEquals("$mode", "route", rules[own].word("action"))
            assertEquals("$mode", TailscaleOverlay.LAN_TAG, rules[own].word("outbound"))
            // After the home devices, before the refusals of QUIC and IPv6 and before every server.
            assertTrue("$mode", own > rules.indexOfFirst { it.word("outbound") == TailscaleOverlay.TAG })
            assertTrue("$mode", rules.indexOfFirst { it.word("action") == "hijack-dns" } in 0 until own)
            assertTrue("$mode", rules.indexOfFirst { it.word("action") == "reject" && "443" in (it["port"]?.toString().orEmpty()) } > own)
            assertTrue("$mode", rules.drop(own + 1).none { it.words("package_name").any(apps::contains) })
            val questions = root.items("dns", "rules").filterNot { it.word("action") == "reject" }
            assertEquals("$mode", listOf(TailscaleOverlay.DNS_TAG), questions[1].words("preferred_by"))
            assertEquals("$mode", apps.sorted(), questions[2].words("package_name"))
            assertEquals("$mode", TailscaleOverlay.APPS_DNS_TAG, questions[2].word("server"))
            assertEquals("$mode", "local", root.items("dns", "servers").single { it.word("tag") == TailscaleOverlay.APPS_DNS_TAG }.word("type"))
        }
        assertFalse(TailscaleOverlay.APPS_DNS_TAG in build(node).toString())
    }
}
