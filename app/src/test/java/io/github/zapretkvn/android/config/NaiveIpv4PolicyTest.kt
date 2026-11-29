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

    private val line: String by lazy {
        val file = File(System.getenv("KVN_TEST_NAIVE_KEY") ?: "/root/.config/kvn-test-naive-key-android")
        if (file.isFile) file.readText().trim() else contract
    }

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
    fun `the runtime builder writes IPv4-only DNS rules exactly when the effective flag is on`() {
        fun dnsStrategies(ipv4Only: Boolean): Set<String> {
            val result = RuntimeConfigBuilder.build(
                ParsedConfig.parse(stored),
                options = RuntimeConfigOptions(
                    naiveExecutablePath = "/data/app/lib/arm64/libnaive.so",
                    dnsMode = DnsMode.Secure,
                    proxyIpv4Only = ipv4Only,
                ),
            )
            val ready = result as? RuntimeConfigResult.Ready ?: error("expected a runtime config, got $result")
            val rules = ((ParsedConfig.parse(ready.json).root!!["dns"] as JsonObject)["rules"] as JsonArray)
            return rules.mapNotNull { (it as? JsonObject)?.get("strategy")?.jsonPrimitive?.content }.toSet()
        }
        assertTrue("on: a rule says ipv4_only", "ipv4_only" in dnsStrategies(true))
        assertFalse("off: no rule says ipv4_only", "ipv4_only" in dnsStrategies(false))
    }
}
