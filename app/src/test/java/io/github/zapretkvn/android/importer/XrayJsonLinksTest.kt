package io.github.zapretkvn.android.importer

import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.profiles.ProfileSource
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The Xray JSON bodies of the Windows app's subscription corpus with the servers the Windows importer reads from them
 * (next/tests/Kvn.Tests/corpus/bodies.golden.json): both platforms must read the same servers.
 */
class XrayJsonLinksTest {
    private val bodies = JsonConfig.parse(resource("xray_json_subscriptions.json")) as JsonArray
    private fun resource(name: String) = checkNotNull(javaClass.classLoader?.getResource(name)).readText()
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun parse(body: JsonElement) =
        ImportParser.parse(body.toString(), ProfileSource.Url, "Подписка") as ImportCandidate.Managed

    private fun servers(candidate: ImportCandidate.Managed) = candidate.servers.map {
        listOf(it.outbound.text("type"), it.displayName, it.outbound.text("server"), it.outbound.text("server_port"))
    }

    @Test
    fun `the xray bodies of the windows corpus give the same servers and count the skipped ones`() {
        for (label in listOf("xray-array", "xray-outbounds-doc")) {
            val record = bodies.map { it as JsonObject }.single { it.text("label") == label }
            // Not on Android: an HTTP proxy and WireGuard as a server of a list; VLESS without TLS to a public address (Xray refuses it).
            val expected = (record["nodes"] as JsonArray).map { it as JsonObject }.filter { it.text("scheme") in PLAIN_SCHEMES }
                .map { listOf(it.text("scheme"), it.text("name"), it.text("server"), it.text("port")) }
            val candidate = parse(record.getValue("body"))
            assertEquals(label, expected, servers(candidate).filter { it[0] in PLAIN_SCHEMES })
            assertTrue(label, candidate.importWarnings.any { it.startsWith("Пропущено серверов") })
        }
    }

    @Test
    fun `the flat form gives the same links as the nested one`() {
        val nested = bodies.first { (it as JsonObject).text("label") == "xray-array" } as JsonObject
        val flat = JsonArray((nested["body"] as JsonArray).map { flat(it as JsonObject) })
        val before = XrayJsonLinks.read(nested.getValue("body"))!!
        val after = XrayJsonLinks.read(flat)!!
        assertTrue(before.count { it.link != null } >= 12)
        assertEquals(before.map { it.link }, after.map { it.link })
    }

    @Test
    fun `a list of whole configs takes the names from remarks`() {
        val outbounds = (bodies.first { (it as JsonObject).text("label") == "xray-array" } as JsonObject)["body"] as JsonArray
        val trojans = outbounds.map { it as JsonObject }.filter { it.text("protocol") == "trojan" }
        val configs = JsonArray(trojans.mapIndexed { index, outbound ->
            JsonObject(mapOf(
                "remarks" to JsonPrimitive("Страна $index"),
                "outbounds" to JsonArray(listOf(
                    JsonObject(outbound + ("tag" to JsonPrimitive("proxy"))),
                    JsonObject(mapOf("protocol" to JsonPrimitive("freedom"), "tag" to JsonPrimitive("direct"))),
                )),
            ))
        })
        assertEquals(trojans.indices.map { "Страна $it" }, parse(configs).servers.map { it.displayName })
    }

    @Test
    fun `a sing box config is not taken for xray json`() {
        assertTrue(ImportParser.parse("""{"outbounds":[{"type":"direct","tag":"direct"}]}""", ProfileSource.File) is ImportCandidate.RawJson)
    }

    /**
     * Opt-in, on real servers: KVN_XRAY_JSON is a file with the outbounds the embedded core built from the links of the real test
     * subscription; the links read back are written next to it for the core to build again. Nothing is printed.
     */
    @Test
    fun `real outbounds of the core become links`() {
        val input = System.getenv("KVN_XRAY_JSON")?.let(::File)
        assumeTrue("set KVN_XRAY_JSON", input?.exists() == true)
        val entries = XrayJsonLinks.read(JsonConfig.parse(input!!.readText()))!!
        assertEquals(emptyList<String>(), entries.mapNotNull { it.refusal }.distinct())
        entries.forEachIndexed { index, entry -> ShareLinkParser.parse(entry.link!!, index) }
        File(input.path + ".links").writeText(entries.joinToString("\n") { it.link!! })
    }

    private fun flat(outbound: JsonObject): JsonObject {
        val settings = outbound["settings"] as? JsonObject ?: return outbound
        val server = ((settings["vnext"] ?: settings["servers"]) as? JsonArray)?.singleOrNull() as? JsonObject ?: return outbound
        val user = (server["users"] as? JsonArray)?.singleOrNull() as? JsonObject
        return JsonObject(outbound + ("settings" to JsonObject(server - "users" + user.orEmpty())))
    }

    private companion object {
        val PLAIN_SCHEMES = setOf("vmess", "trojan", "shadowsocks", "socks")
    }
}
