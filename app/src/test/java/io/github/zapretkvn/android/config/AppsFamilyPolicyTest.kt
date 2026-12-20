package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.clientreports.RowCapsStore
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.clientreports.ServerRef
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** V6 (owner via main 2026-12-03): the same decision table as Windows `RowCapsTests`, on the real stored naive profile. */
class AppsFamilyPolicyTest {
    @Test
    fun `auto follows the row and an explicit choice always wins`() {
        assertFalse(AppsFamilyPolicy.ipv4For("auto", rowHasIpv6 = true, uplinkIpv6 = true))
        assertTrue(AppsFamilyPolicy.ipv4For("auto", rowHasIpv6 = false, uplinkIpv6 = true))
        assertTrue(AppsFamilyPolicy.ipv4For("v4", rowHasIpv6 = true, uplinkIpv6 = true))
        assertTrue(AppsFamilyPolicy.ipv4For("v4", rowHasIpv6 = false, uplinkIpv6 = true))
        assertFalse(AppsFamilyPolicy.ipv4For("dual", rowHasIpv6 = true, uplinkIpv6 = true))
        assertFalse(AppsFamilyPolicy.ipv4For("dual", rowHasIpv6 = false, uplinkIpv6 = true))
        // a row with IPv6 on a network without it: IPv4 only in "auto" (direct IPv6 would die after the TUN accepted it); an explicit "dual" still wins
        assertTrue(AppsFamilyPolicy.ipv4For("auto", rowHasIpv6 = true, uplinkIpv6 = false))
        assertTrue(AppsFamilyPolicy.ipv4For("auto", rowHasIpv6 = false, uplinkIpv6 = false))
        assertFalse(AppsFamilyPolicy.ipv4For("dual", rowHasIpv6 = true, uplinkIpv6 = false))
    }

    private val line = RealSubscription.naiveKeyLines?.firstOrNull()
        ?: "naive+https://k-7f3a:Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ@q417.ru1.example.com:443#Germany"
    private val root: JsonObject by lazy {
        val managed = ImportParser.parse(line, ProfileSource.Link) as ImportCandidate.Managed
        ParsedConfig.parse(ManagedProfileFactory.subscription(managed.servers)).root!!
    }
    private val serverTag: String by lazy {
        (root["outbounds"] as JsonArray).map { it as JsonObject }.single { it["type"]?.jsonPrimitive?.content == "naive" }["tag"]!!.jsonPrimitive.content
    }

    @Test
    fun `the selected server's row decides through its catalogue id and the row store`() {
        val dir = Files.createTempDirectory("rowcaps").toFile()
        try {
            val store = RowCapsStore(File(dir, "row-caps.json"))
            val ids: (String, String?) -> ServerRef? = { tag, _ -> if (tag == serverTag) ServerRef("srv-7", "naive") else null }
            val selected = BootstrapConfig.selectedProxyTag(ParsedConfig.parse(ManagedProfileFactory.subscription(
                (ImportParser.parse(line, ProfileSource.Link) as ImportCandidate.Managed).servers)))
            assertFalse("no header yet: IPv4 only", AppsFamilyPolicy.rowHasIpv6(root, selected, ids, store::hasIpv6))
            store.update("https://example.invalid/sub?token=x", serviceReply = true, headerValue = "srv-7=v4,v6; srv-8=v4")
            assertTrue(AppsFamilyPolicy.rowHasIpv6(root, selected, ids, store::hasIpv6))
            assertTrue("kept on disk", RowCapsStore(File(dir, "row-caps.json")).hasIpv6("srv-7"))
            store.update("https://example.invalid/sub?token=x", serviceReply = true, headerValue = null)
            assertFalse("a reply without the header takes IPv6 away", AppsFamilyPolicy.rowHasIpv6(root, selected, ids, store::hasIpv6))
            store.update("https://example.invalid/sub?token=x", serviceReply = false, headerValue = "srv-7=v4,v6")
            assertFalse("only the service's own reply counts", store.hasIpv6("srv-7"))
            assertEquals(false, AppsFamilyPolicy.rowHasIpv6(root, "no-such-tag", ids, store::hasIpv6))
        } finally {
            dir.deleteRecursively()
        }
    }
}
