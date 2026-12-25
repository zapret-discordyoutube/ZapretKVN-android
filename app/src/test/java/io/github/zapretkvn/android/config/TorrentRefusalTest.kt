package io.github.zapretkvn.android.config

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The runtime config the app really builds from the live subscription of the test person (owner 2026-12-25: a torrent never goes through the servers). */
class TorrentRefusalTest {
    private fun JsonObject.word(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun rules(root: JsonObject) = root.getValue("route").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
    private fun parts(rule: JsonObject) = rule.getValue("rules").jsonArray.map { it.jsonObject }

    private fun built(extra: List<String> = emptyList()): JsonObject {
        RealSubscription.requireIt()
        val stored = JsonConfig.parse(RealSubscription.vlessProfile).jsonObject
        val route = stored.getValue("route").jsonObject
        val own = extra.map { JsonConfig.parse(it) }
        val root = JsonObject(stored + ("route" to JsonObject(route + ("rules" to JsonArray(own + (route["rules"] as? JsonArray).orEmpty())))))
        val ready = RuntimeConfigBuilder.build(root.toString()) as RuntimeConfigResult.Ready
        System.getenv("KVN_TORRENT_OUT")?.let { File(it).writeText(ready.json) }
        return JsonConfig.parse(ready.json).jsonObject
    }

    @Test
    fun `what is left for the server is looked at and a torrent is refused`() {
        val all = rules(built())
        val (peek, refuse) = all.takeLast(2)
        assertEquals("sniff" to "reject", peek.word("action") to refuse.word("action"))
        assertEquals(listOf("tcp"), parts(peek).map { it.word("network") })
        assertEquals("bittorrent", parts(refuse).single().word("protocol"))
        assertEquals("UDP is never judged", "tcp", parts(refuse).single().word("network"))
    }

    @Test
    fun `a torrent program sent directly stays direct and one sent to the server is refused`() {
        val direct = """{"package_name":["org.proninyaroslav.libretorrent"],"action":"route","outbound":"direct"}"""
        val proxy = """{"package_name":["com.example.browser"],"port":[80,6881],"action":"route","outbound":"zapret-proxy","udp_timeout":"30s"}"""
        val names = """{"domain_suffix":["example.org"],"action":"route","outbound":"zapret-proxy"}"""
        val all = rules(built(listOf(direct, proxy, names)))
        val at = all.indexOfFirst { it == JsonConfig.parse(direct) }
        assertTrue(at >= 0)
        assertFalse("nothing is asked of a direct program", all.take(at).any { TorrentRefusal.isOwn(it) && it.word("action") != "route" })
        val to = all.indexOfFirst { it == JsonConfig.parse(proxy) }
        assertEquals(listOf("sniff", "reject"), all.subList(to - 2, to).map { it.word("action") })
        // The ports of the rule are not widened by the range, and what belongs to the action does not become a condition.
        assertEquals(JsonConfig.parse("""{"package_name":["com.example.browser"],"port":[80,6881]}"""), parts(all[to - 1]).first())
        val named = all.indexOfFirst { it == JsonConfig.parse(names) }
        assertFalse("a rule about names only cannot meet a peer", TorrentRefusal.isOwn(all[named - 1]))
    }

    @Test
    fun `the programs made for torrents go directly before any other road`() {
        val proxy = """{"package_name":["org.proninyaroslav.libretorrent"],"action":"route","outbound":"zapret-proxy"}"""
        val all = rules(built(listOf(proxy)))
        val first = all.first(TorrentRefusal::isOwn)
        assertEquals("direct", first.word("outbound"))
        assertEquals(TorrentRefusal.PROGRAMS, first.getValue("package_name").jsonArray.map { (it as JsonPrimitive).content })
        assertEquals("only once", 1, all.count { it == first })
        assertTrue(all.indexOf(first) < all.indexOf(JsonConfig.parse(proxy)))
    }

    @Test
    fun `a second pass changes nothing and a profile that goes directly is left alone`() {
        val once = built()
        assertEquals(once, TorrentRefusal.apply(once))
        val direct = JsonObject(once + ("route" to JsonObject(once.getValue("route").jsonObject + ("final" to JsonPrimitive("direct")) + ("rules" to JsonArray(emptyList())))))
        assertTrue(rules(TorrentRefusal.apply(direct)).isEmpty())
    }
}
